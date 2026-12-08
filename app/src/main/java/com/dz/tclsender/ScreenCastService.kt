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
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {

    companion object {
        private const val TAG = "TCLCast"
        @Volatile var lastStatus: String = ""
        @Volatile var statusListener: ((String) -> Unit)? = null

        fun report(msg: String) {
            lastStatus = msg
            Log.i(TAG, msg)
            statusListener?.invoke(msg)
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var httpVirtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var audioRecord: AudioRecord? = null
    private var videoSocket: Socket? = null
    private var audioSocket: Socket? = null
    private var controlSocket: Socket? = null
    private var httpServerSocket: ServerSocket? = null
    private val httpClients = CopyOnWriteArrayList<OutputStream>()
    @Volatile private var latestJpegFrame: ByteArray? = null

    private val isRunning = AtomicBoolean(false)
    private var previousVolume = -1
    private var tvMuted = false
    @Volatile private var lastAudioError: String = ""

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

        val targetIp = intent.getStringExtra("targetIp")?.trim() ?: ""

        startForegroundNotification()
        startStreaming(resultCode, data, targetIp)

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
            .setContentText("خادم البث المباشر يعمل على المنفذ 8080...")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(1, notification)
    }

    private fun muteTvSpeakerSafely() {
        if (tvMuted) return
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            previousVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            tvMuted = true
        } catch (_: Exception) {}
    }

    private fun restoreTvSpeaker() {
        try {
            if (tvMuted && previousVolume >= 0) {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousVolume, 0)
                previousVolume = -1
                tvMuted = false
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startStreaming(resultCode: Int, data: Intent, targetIp: String) {
        if (isRunning.getAndSet(true)) return

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data)
        mediaProjection = projection

        // 1. تشغيل خادم البث المباشر HTTP (MJPEG) على المنفذ 8080 ليعمل مع مرسال والمتصفح
        startHttpMjpegServer(projection)

        // 2. إذا تم إدخال IP مستقبِل مباشر، يتم الاتصال به أيضاً كما في النسخة السابقة
        if (targetIp.isNotEmpty()) {
            startDirectTcpStream(targetIp, projection)
        }
    }

    private fun startHttpMjpegServer(projection: MediaProjection) {
        val width = 960
        val height = 540

        imageThread = HandlerThread("MjpegCaptureThread").apply { start() }
        val handler = Handler(imageThread!!.looper)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        httpVirtualDisplay = projection.createVirtualDisplay(
            "TCLHttpCast", width, height, 140,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, handler
        )

        var lastFrameTime = 0L
        imageReader!!.setOnImageAvailableListener({ reader ->
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrameTime < 40) return@setOnImageAvailableListener // ~25 FPS
                lastFrameTime = now

                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * width

                val bitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                val croppedBitmap = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                bitmap.recycle()

                val baos = ByteArrayOutputStream()
                croppedBitmap.compress(Bitmap.CompressFormat.JPEG, 70, baos)
                croppedBitmap.recycle()
                latestJpegFrame = baos.toByteArray()
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, handler)

        // خادم HTTP على المنفذ 8080
        Thread {
            try {
                httpServerSocket = ServerSocket(8080)
                report("خادم البث جاهز على المنفذ 8080")
                while (isRunning.get()) {
                    val client = httpServerSocket?.accept() ?: break
                    Thread {
                        handleHttpClient(client)
                    }.start()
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
                val q = requestLine.substringAfter("?", "").substringBefore(" ")
                val x = q.substringAfter("x=", "").substringBefore("&").toFloatOrNull()
                val y = q.substringAfter("y=", "").substringBefore("&").toFloatOrNull()
                if (x != null && y != null) {


                    
                    
                                val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
                val realMetrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(realMetrics)
                TvRemoteService.instance?.performTap(x * realMetrics.widthPixels, y * realMetrics.heightPixels)
                
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                out.flush(); return
            }
            if (requestLine.contains("/action")) {
                val t = requestLine.substringAfter("type=", "").substringBefore(" ").substringBefore("&")
                if (t.isNotEmpty()) TvRemoteService.executeCommand(t)
                out.write("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                out.flush(); return
            }
            if (requestLine.contains("/audio")) {
                // مسار الصوت المباشر بصيغة WAV Stream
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

                var channelMask = AudioFormat.CHANNEL_IN_STEREO
                var recorder = buildRecorder(config, channelMask)
                if (recorder == null) {
                    channelMask = AudioFormat.CHANNEL_IN_MONO
                    recorder = buildRecorder(config, channelMask)
                }
                if (recorder == null) { client.close(); return }

                val wavHeader = createStreamingWavHeader(48000, 2, 16)
                val headers = (
                    "HTTP/1.1 200 OK\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Content-Type: audio/wav\r\n\r\n"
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
                            var i = 0; var j = 0
                            while (i + 1 < read) {
                                stereo[j] = pcm[i]; stereo[j + 1] = pcm[i + 1]
                                stereo[j + 2] = pcm[i]; stereo[j + 3] = pcm[i + 1]
                                i += 2; j += 4
                            }
                            out.write(stereo, 0, j)
                        } else {
                            out.write(pcm, 0, read)
                        }
                        out.flush()
                    }
                } finally {
                    try { recorder.stop(); recorder.release() } catch (_: Exception) {}
                }
            } else if (requestLine.contains("/stream")) {
                // مسار الفيديو MJPEG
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
                // الصفحة الرئيسية تجمع الفيديو والصوت معاً
val html = """
                    <!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
                    <style>body{margin:0;background:#000;display:flex;flex-direction:column;justify-content:center;align-items:center;height:100vh;overflow:hidden}
                    #tv{width:100%;height:85vh;object-fit:contain;touch-action:none}.c{display:flex;gap:10px;margin-top:8px}
                    button{padding:8px 16px;border-radius:20px;background:#222;color:#fff;border:1px solid #555}</style></head>
                    <body><img id="tv" src="/stream"/><div class="c">
                    <button onclick="fetch('/action?type=BACK')">◀ رجوع</button>
                    <button onclick="fetch('/action?type=HOME')">⌂ الرئيسية</button>
                    <audio src="/audio" controls style="height:32px"></audio></div>
                    <script>const img=document.getElementById('tv');img.onclick=function(e){const r=img.getBoundingClientRect();const natRatio=img.naturalWidth/img.naturalHeight||16/9;const boxRatio=r.width/r.height;let rw=r.width,rh=r.height,ox=0,oy=0;if(boxRatio>natRatio){rw=r.height*natRatio;ox=(r.width-rw)/2;}else{rh=r.width/natRatio;oy=(r.height-rh)/2;}const nx=(e.clientX-r.left-ox)/rw;const ny=(e.clientY-r.top-oy)/rh;if(nx>=0&&nx<=1&&ny>=0&&ny<=1)fetch('/tap?x='+nx.toFixed(4)+'&y='+ny.toFixed(4));};</script>
                    
                    
                """.trimIndent().toByteArray(Charsets.UTF_8)
                val resp = (
                    "HTTP/1.1 200 OK\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${html.size}\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
                out.write(resp)
                out.write(html)
                out.flush()
            }
        } catch (e: Exception) {
        } finally {
            try { client.close() } catch (e: Exception) {}
        }
        }

    private fun createStreamingWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = 0x7FFFFFF0 // بث مستمر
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

    private fun buildRecorder(config: AudioPlaybackCaptureConfiguration, channelMask: Int): AudioRecord? {
        return try {
            val sampleRate = 48000
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return null
            @SuppressLint("MissingPermission")
            val r = AudioRecord.Builder()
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
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        } catch (_: Exception) { null }
    }
 
    

    private fun startDirectTcpStream(targetIp: String, projection: MediaProjection) {
        Thread {
            try {
                report("جاري الاتصال بالهاتف $targetIp ...")
                val vs = Socket()
                vs.connect(InetSocketAddress(targetIp, 8888), 5000)
                vs.tcpNoDelay = true
                vs.sendBufferSize = 65536
                videoSocket = vs
                val videoOut = DataOutputStream(vs.getOutputStream())

                val width = 960
                val height = 540
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 25)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                }

                val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                videoEncoder = encoder
                val surface = encoder.createInputSurface()
                encoder.start()

                virtualDisplay = projection.createVirtualDisplay(
                    "TCLCast", width, height, 140,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, null
                )

                val bufferInfo = MediaCodec.BufferInfo()
                while (isRunning.get()) {
                    val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 20_000)
                    if (outIndex >= 0) {
                        val encodedData = encoder.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            val bytes = ByteArray(bufferInfo.size)
                            encodedData.position(bufferInfo.offset)
                            encodedData.get(bytes)
                            videoOut.writeInt(bytes.size)
                            videoOut.writeLong(bufferInfo.presentationTimeUs)
                            videoOut.write(bytes)
                            videoOut.flush()
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                    }
                }
            } catch (e: Exception) {
                if (isRunning.get()) Log.w(TAG, "Direct TCP stream ended: ${e.message}")
            }
        }.start()
    }

    private fun stopStreaming() {
        isRunning.set(false)
        restoreTvSpeaker()
        try { httpServerSocket?.close() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { imageThread?.quitSafely() } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { httpVirtualDisplay?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { videoSocket?.close() } catch (_: Exception) {}
        try { audioSocket?.close() } catch (_: Exception) {}
        try { controlSocket?.close() } catch (_: Exception) {}
        httpServerSocket = null
        imageReader = null
        imageThread = null
        audioRecord = null
        virtualDisplay = null
        httpVirtualDisplay = null
        videoEncoder = null
        mediaProjection = null
        videoSocket = null
        audioSocket = null
        controlSocket = null
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }
}
