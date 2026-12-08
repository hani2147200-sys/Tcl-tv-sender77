package com.dz.tclsender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File


class ScreenCastService : Service() {

    companion object {
        private const val TAG = "ScreenCastService"
        @Volatile var lastStatus: String = "جاهز"
        var statusListener: ((String) -> Unit)? = null

        fun report(msg: String) {
            lastStatus = msg
            Log.i(TAG, msg)
            statusListener?.invoke(msg)
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var httpServerSocket: ServerSocket? = null

    @Volatile private var latestJpegFrame: ByteArray? = null
    private val isRunning = AtomicBoolean(false)
    @Volatile private var localAdb: Dadb? = null

        private fun getOrCreateKeyPair(): AdbKeyPair {
        val priv = File(filesDir, "adbkey")
        val pub = File(filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) {
            AdbKeyPair.generate(priv, pub)
        }
        return AdbKeyPair.read(priv, pub)
    }

    private fun runAdbShell(cmd: String) {
        Thread {
            try {
                if (localAdb == null) {
                    localAdb = Dadb.create("127.0.0.1", 5555, getOrCreateKeyPair())
                }
                localAdb?.shell(cmd)
            } catch (e: Exception) {
                localAdb = null
                try {
                    localAdb = Dadb.create("127.0.0.1", 5555, getOrCreateKeyPair())
                    localAdb?.shell(cmd)
                } catch (_: Exception) {}
            }
        }.start()
    
    }

    

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopStreaming()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data: Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("data")
        } ?: return START_NOT_STICKY

        startForegroundNotification()
        startStreaming(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "tcl_cast_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "TCL Screen Cast", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("TCL TV Sender & HTTP Stream")
            .setContentText("خادم البث المباشر يعمل على المنفذ 8080")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(1, notification)
    }
        private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private fun startStreaming(resultCode: Int, data: Intent) {
        if (isRunning.getAndSet(true)) return

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TclSender::CastWake")
            wakeLock?.acquire()
            val wmWifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wmWifi.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TclSender::CastWifi")
            wifiLock?.acquire()
        } catch (_: Exception) {}

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val width = 640
        val height = 360
        val density = metrics.densityDpi

        imageThread = HandlerThread("ScreenCaptureThread").apply { start() }
        val handler = Handler(imageThread!!.looper)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "TCLCastDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width

                val bitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                if (cropped != bitmap) bitmap.recycle()

                val baos = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 50, baos)
                                cropped.recycle()
                latestJpegFrame = baos.toByteArray()
            } catch (e: Exception) {
                Log.e(TAG, "Frame error: ${e.message}")
            } finally {
                
                image.close()
            }
        }, handler)

        Thread {
            try {
                httpServerSocket = ServerSocket(8080)
                report("خادم البث جاهز على المنفذ 8080")
                while (isRunning.get()) {
                    val client = httpServerSocket?.accept() ?: break
                    Thread { handleHttpClient(client) }.start()
                }
            } catch (e: Exception) {
                if (isRunning.get()) Log.e(TAG, "HTTP Server error: ${e.message}")
            }
        }.start()
    }

    private fun handleHttpClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val requestLine = reader.readLine() ?: ""
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) break
            }

                                    val out = client.getOutputStream()

            if (requestLine.contains("/tap")) {
                val q = requestLine.substringAfter("?").substringBefore(" ")
                val x = q.substringAfter("x=").substringBefore("&").toFloatOrNull()
                val y = q.substringAfter("y=").substringBefore("&").toFloatOrNull()
                if (x != null && y != null) {
                    val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val realMetrics = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay.getRealMetrics(realMetrics)
                    val px = (x * realMetrics.widthPixels).toInt()
                    val py = (y * realMetrics.heightPixels).toInt()
                    runAdbShell("input swipe $px $py $px $py 70")
                }
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                out.flush()
                return
            }

            if (requestLine.contains("/swipe")) {
                val q = requestLine.substringAfter("?").substringBefore(" ")
                val x1 = q.substringAfter("x1=").substringBefore("&").toFloatOrNull()
                val y1 = q.substringAfter("y1=").substringBefore("&").toFloatOrNull()
                val x2 = q.substringAfter("x2=").substringBefore("&").toFloatOrNull()
                val y2 = q.substringAfter("y2=").substringBefore("&").toFloatOrNull()
                if (x1 != null && y1 != null && x2 != null && y2 != null) {
                    val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val realMetrics = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay.getRealMetrics(realMetrics)
                    val px1 = (x1 * realMetrics.widthPixels).toInt()
                    val py1 = (y1 * realMetrics.heightPixels).toInt()
                    val px2 = (x2 * realMetrics.widthPixels).toInt()
                    val py2 = (y2 * realMetrics.heightPixels).toInt()
                    runAdbShell("input swipe $px1 $py1 $px2 $py2 220")
                }
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                out.flush()
                return
           
            }

            if (requestLine.contains("/action")) {
                val t = requestLine.substringAfter("type=").substringBefore(" ").substringBefore("&")
                val keyCode = when (t) {
                    "BACK" -> 4
                    "HOME" -> 3
                    "RECENTS" -> 187
                    "UP" -> 19
                    "DOWN" -> 20
                    "LEFT" -> 21
                    "RIGHT" -> 22
                    "OK" -> 23
                    else -> 0
                }
                if (keyCode != 0) runAdbShell("input keyevent $keyCode")
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                out.flush()
                return
            }

                        if (requestLine.contains("/audio")) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                        
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                ) {
                    client.close()
                    return
                }
                val proj = mediaProjection ?: run { client.close(); return }
                val config = AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                var recorder = buildRecorder(config, AudioFormat.CHANNEL_IN_STEREO)
                var channelMask = AudioFormat.CHANNEL_IN_STEREO
                if (recorder == null) {
                    recorder = buildRecorder(config, AudioFormat.CHANNEL_IN_MONO)
                    channelMask = AudioFormat.CHANNEL_IN_MONO
                }
                if (recorder == null) {
                    client.close()
                    return
                }

                val wavHeader = createStreamingWavHeader(48000, 2, 16)
                val headers = (
                    "HTTP/1.1 200 OK\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Content-Type: audio/wav\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)

                out.write(headers)
                out.write(wavHeader)
                out.flush()

                recorder.startRecording()
                val isMono = channelMask == AudioFormat.CHANNEL_IN_MONO
                val pcm = ByteArray(2048)
                try {
                    while (isRunning.get() && !client.isClosed) {
                        val read = recorder.read(pcm, 0, pcm.size)
                        if (read <= 0) continue
                        if (isMono) {
                            val stereo = ByteArray(read * 2)
                            var i = 0
                            var j = 0
                            while (i + 1 < read) {
                                stereo[j] = pcm[i]
                                stereo[j + 1] = pcm[i + 1]
                                stereo[j + 2] = pcm[i]
                                stereo[j + 3] = pcm[i + 1]
                                i += 2
                                j += 4
                            }
                            out.write(stereo, 0, j)
                        } else {
                            out.write(pcm, 0, read)
                        }
                        out.flush()
                    }
                } finally {
                    try {
                        recorder.stop()
                        recorder.release()
                    } catch (e: Exception) {}
                }
            } else if (requestLine.contains("/stream")) {
                val headers = (
                    "HTTP/1.1 200 OK\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
                out.write(headers)
                out.flush()

                var lastSent: ByteArray? = null
                while (isRunning.get() && !client.isClosed) {
                    val frame = latestJpegFrame
                    if (frame != null && frame !== lastSent) {
                        lastSent = frame
                        val partHeader = (
                            "--frame\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frame.size}\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                        out.write(partHeader)
                        out.write(frame)
                        out.write("\r\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    Thread.sleep(35)
                }
            } else {
                            val pageHtml = "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">" +
                "<style>body{margin:0;background:#0a0a0f;display:flex;flex-direction:column;align-items:center;height:100vh;overflow:hidden;font-family:sans-serif;color:#fff}" +
                "#box{position:relative;width:100%;height:56vh;background:#000;display:flex;align-items:center;justify-content:center}" +
                "#tv{width:100%;height:100%;object-fit:contain}" +
                "#cursor{position:absolute;width:34px;height:34px;pointer-events:none;left:50%;top:50%;transform:translate(-4px,-3px);z-index:10;filter:drop-shadow(0 0 4px #000)}" +
                ".bar{display:flex;gap:8px;padding:8px;width:100%;box-sizing:border-box;justify-content:center;background:#14141f;border-top:1px solid #2a2a3d}" +
                "button{padding:8px 14px;border-radius:10px;background:#222233;color:#fff;border:1px solid #3a3a52;font-size:13px;font-weight:bold}button:active{background:#0a84ff}" +
                "#padModal{display:flex;flex-direction:column;width:96%;height:34vh;margin-top:6px;background:#000;border:1px solid #333;border-radius:14px;overflow:hidden}" +
                ".padTop{display:flex;justify-content:space-between;align-items:center;padding:4px 10px;background:#111;border-bottom:1px solid #222;font-size:12px;color:#aaa}" +
                "#pad{flex:1;width:100%;background:#000;touch-action:none;display:flex;align-items:center;justify-content:center;color:#555;font-size:13px;user-select:none;text-align:center;padding:0 10px}</style></head>" +
                "<body><div id=\"box\"><img id=\"tv\" src=\"/stream\" onerror=\"setTimeout(()=>this.src='/stream?'+Date.now(),1000)\"/>" +
                "<svg id=\"cursor\" viewBox=\"0 0 24 24\"><path fill=\"#fff\" stroke=\"#000\" stroke-width=\"1.6\" d=\"M4,2 L4,20 L9,15 L13,22 L16,20.5 L12,13.5 L19,13.5 Z\"/></svg></div>" +
                "<div class=\"bar\">" +
                "<button onclick=\"togglePad()\" style=\"background:#005bb5\">🖱️ تحكم</button>" +
                "<button onclick=\"send('/action?type=BACK')\">رجوع</button>" +
                "<button onclick=\"send('/action?type=HOME')\">الرئيسية</button>" +
                "<button onclick=\"send('/action?type=RECENTS')\">التطبيقات</button></div>" +
                "<div id=\"padModal\"><div class=\"padTop\"><span>لوحة الماوس والتمرير</span><button onclick=\"togglePad()\" style=\"padding:2px 8px;background:#300\">×</button></div>" +
                "<div id=\"pad\">إصبع واحد: تحريك السهم ونقر • إصبعان: تمرير يمين/يسار/فوق/تحت</div></div>" +
                "<script>function send(u){fetch(u,{keepalive:true}).catch(()=>{})}" +
                "const padModal=document.getElementById('padModal'),pad=document.getElementById('pad'),cur=document.getElementById('cursor'),img=document.getElementById('tv');" +
                "function togglePad(){padModal.style.display=padModal.style.display==='none'?'flex':'none'}" +
                "let cx=0.5,cy=0.5,lx=0,ly=0,moved=false,sx=0,sy=0,twoFingers=false;" +
                "function updateCur(){const r=img.getBoundingClientRect();" +
                "const nr=(img.naturalWidth||16)/(img.naturalHeight||9),br=r.width/r.height;let rw=r.width,rh=r.height,ox=0,oy=0;" +
                "if(br>nr){rw=r.height*nr;ox=(r.width-rw)/2}else{rh=r.width/nr;oy=(r.height-rh)/2}" +
                "cur.style.left=(ox+cx*rw)+'px';cur.style.top=(oy+cy*rh)+'px'}" +
                "pad.addEventListener('touchstart',e=>{if(e.touches.length>=2){twoFingers=true;sx=e.touches[0].clientX;sy=e.touches[0].clientY;return}" +
                "twoFingers=false;const t=e.touches[0];lx=sx=t.clientX;ly=sy=t.clientY;moved=false},{passive:false});" +
                "pad.addEventListener('touchmove',e=>{e.preventDefault();if(twoFingers)return;const t=e.touches[0];const dx=t.clientX-lx,dy=t.clientY-ly;" +
                "if(Math.hypot(t.clientX-sx,t.clientY-sy)>22)moved=true;lx=t.clientX;ly=t.clientY;" +
                "cx=Math.max(0,Math.min(1,cx+dx/200));cy=Math.max(0,Math.min(1,cy+dy/130));updateCur()},{passive:false});" +
                "pad.addEventListener('touchend',e=>{if(twoFingers){if(e.touches.length===0){const t=e.changedTouches[0];const dx=(t.clientX-sx)/300,dy=(t.clientY-sy)/200;" +
                "if(Math.abs(dx)>0.05||Math.abs(dy)>0.05){const x2=Math.max(0.05,Math.min(0.95,cx+dx)),y2=Math.max(0.05,Math.min(0.95,cy+dy));" +
                "send('/swipe?x1='+cx.toFixed(3)+'&y1='+cy.toFixed(3)+'&x2='+x2.toFixed(3)+'&y2='+y2.toFixed(3))}}return}" +
                "if(!moved)send('/tap?x='+cx.toFixed(4)+'&y='+cy.toFixed(4))});" +
                "setTimeout(updateCur,500);</script></body></html>"
                            
                    
          

                val htmlBytes = pageHtml.toByteArray(Charsets.UTF_8)
                val resp = (
                    "HTTP/1.1 200 OK\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${htmlBytes.size}\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
                out.write(resp)
                out.write(htmlBytes)
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Client error: ${e.message}")
        } finally {
            try { client.close() } catch (e: Exception) {}
        }
    }

    private fun createStreamingWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = 0x7FFFFFF0
        val totalSize = dataSize + 36
        return byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            (totalSize and 0xff).toByte(), ((totalSize shr 8) and 0xff).toByte(),
            ((totalSize shr 16) and 0xff).toByte(), ((totalSize shr 24) and 0xff).toByte(),
            'W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte(),
            'f'.code.toByte(), 'm'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(),
            16, 0, 0, 0, 1, 0, channels.toByte(), 0,
            (sampleRate and 0xff).toByte(), ((sampleRate shr 8) and 0xff).toByte(),
            ((sampleRate shr 16) and 0xff).toByte(), ((sampleRate shr 24) and 0xff).toByte(),
            (byteRate and 0xff).toByte(), ((byteRate shr 8) and 0xff).toByte(),
            ((byteRate shr 16) and 0xff).toByte(), ((byteRate shr 24) and 0xff).toByte(),
            (channels * bitsPerSample / 8).toByte(), 0, bitsPerSample.toByte(), 0,
            'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(),
            (dataSize and 0xff).toByte(), ((dataSize shr 8) and 0xff).toByte(),
            ((dataSize shr 16) and 0xff).toByte(), ((dataSize shr 24) and 0xff).toByte()
        )
    }

    @SuppressLint("MissingPermission")
    private fun buildRecorder(config: AudioPlaybackCaptureConfiguration, channelMask: Int): AudioRecord? {
        return try {
            val sampleRate = 48000
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return null
            val recorder = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (recorder.state == AudioRecord.STATE_INITIALIZED) recorder else {
                recorder.release()
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun stopStreaming() {
        isRunning.set(false)
        try { httpServerSocket?.close() } catch (e: Exception) {}
        try { virtualDisplay?.release() } catch (e: Exception) {}
        try { imageReader?.close() } catch (e: Exception) {}
        try { mediaProjection?.stop() } catch (e: Exception) {}
        try { imageThread?.quitSafely() } catch (e: Exception) {}
        report("متوقف")
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }
}
