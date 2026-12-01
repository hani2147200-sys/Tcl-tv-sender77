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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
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
    private var videoEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var videoSocket: Socket? = null
    private var audioSocket: Socket? = null
    private var controlSocket: Socket? = null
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

        val targetIp = intent.getStringExtra("targetIp") ?: return START_NOT_STICKY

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
            .setContentTitle("TCL TV Sender")
            .setContentText("جاري البث والتحكم...")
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

        Thread {
            try {
                report("جاري الاتصال بالهاتف $targetIp ...")
                val vs = Socket()
                vs.connect(InetSocketAddress(targetIp, 8888), 5000)
                vs.tcpNoDelay = true
                vs.sendBufferSize = 65536
                videoSocket = vs
                val videoOut = DataOutputStream(vs.getOutputStream())

                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mgr.getMediaProjection(resultCode, data)
                mediaProjection = projection

                projection.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (isRunning.get()) {
                            report("أوقف النظام التقاط الشاشة")
                            stopStreaming()
                            stopSelf()
                        }
                    }
                }, Handler(Looper.getMainLooper()))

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

                report("الفيديو يُرسل... جاري تجهيز الصوت")
                startAudioCaptureThread(targetIp, projection)
                startControlReceiverThread(targetIp)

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
                if (isRunning.get()) {
                    report("⚠️ توقف البث: ${e.message ?: ""}".trim())
                }
            } finally {
                stopStreaming()
                stopSelf()
            }
        }.start()
    }

    private fun buildRecorder(config: AudioPlaybackCaptureConfiguration, channelMask: Int): AudioRecord? {
        return try {
            val sampleRate = 48000
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) {
                lastAudioError = "getMinBufferSize=$minBuf"
                return null
            }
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
            if (r.state == AudioRecord.STATE_INITIALIZED) {
                r
            } else {
                r.release()
                lastAudioError = "AudioRecord لم يُهيَّأ"
                null
            }
        } catch (e: Exception) {
            lastAudioError = "${e.javaClass.simpleName} ${e.message ?: ""}".trim()
            null
        }
    }

    private fun peakOf(buf: ByteArray, len: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < len) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    private fun startAudioCaptureThread(targetIp: String, projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        Thread {
            try {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    report("⚠️ صلاحية الميكروفون غير ممنوحة للتطبيق في التلفاز")
                    return@Thread
                }

                val sock = Socket()
                sock.connect(InetSocketAddress(targetIp, 8889), 5000)
                sock.tcpNoDelay = true
                audioSocket = sock
                val audioOut = DataOutputStream(sock.getOutputStream())

                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .build()

                var channelMask = AudioFormat.CHANNEL_IN_STEREO
                var recorder = buildRecorder(config, channelMask)
                if (recorder == null) {
                    channelMask = AudioFormat.CHANNEL_IN_MONO
                    recorder = buildRecorder(config, channelMask)
                }
                if (recorder == null) {
                    report("⚠️ تعذّر التقاط صوت التلفاز: $lastAudioError")
                    return@Thread
                }
                audioRecord = recorder
                recorder.startRecording()

                val isMono = channelMask == AudioFormat.CHANNEL_IN_MONO
                val pcmBuffer = ByteArray(2048)
                val startTime = System.currentTimeMillis()
                var audible = false
                var warned = false

                while (isRunning.get()) {
                    val read = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                    if (read < 0) break
                    if (read == 0) continue

                    if (isMono) {
                        val out = ByteArray(read * 2)
                        var i = 0
                        var j = 0
                        while (i + 1 < read) {
                            out[j] = pcmBuffer[i]
                            out[j + 1] = pcmBuffer[i + 1]
                            out[j + 2] = pcmBuffer[i]
                            out[j + 3] = pcmBuffer[i + 1]
                            i += 2
                            j += 4
                        }
                        audioOut.writeInt(j)
                        audioOut.write(out, 0, j)
                    } else {
                        audioOut.writeInt(read)
                        audioOut.write(pcmBuffer, 0, read)
                    }
                    audioOut.flush()

                    if (!audible) {
                        if (peakOf(pcmBuffer, read) > 200) {
                            audible = true
                            report("🔊 الصوت يُلتقط ويُرسل للهاتف")
                        } else if (!warned && System.currentTimeMillis() - startTime > 6000) {
                            warned = true
                            report("⚠️ الصوت الملتقط صامت (قد يمنع التطبيق الحالي التقاط الصوت)")
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    report("⚠️ خطأ في إرسال الصوت: ${e.message ?: ""}".trim())
                }
            }
        }.start()
    }

    private fun startControlReceiverThread(targetIp: String) {
        Thread {
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(targetIp, 8890), 5000)
                sock.tcpNoDelay = true
                controlSocket = sock
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                while (isRunning.get()) {
                    val cmd = reader.readLine() ?: break
                    TvRemoteService.executeCommand(cmd.trim())
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun stopStreaming() {
        isRunning.set(false)
        restoreTvSpeaker()
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { videoSocket?.close() } catch (_: Exception) {}
        try { audioSocket?.close() } catch (_: Exception) {}
        try { controlSocket?.close() } catch (_: Exception) {}
        audioRecord = null
        virtualDisplay = null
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
