package com.dz.tclsender

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null
    private val isRunning = AtomicBoolean(false)
    private var previousVolume = -1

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
        muteTvSpeaker()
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
            .setContentText("جاري بث الشاشة والصوت إلى الهاتف...")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(1, notification)
    }

    private fun muteTvSpeaker() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            previousVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        } catch (_: Exception) {}
    }

    private fun restoreTvSpeaker() {
        try {
            if (previousVolume >= 0) {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousVolume, 0)
                previousVolume = -1
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startStreaming(resultCode: Int, data: Intent, targetIp: String) {
        if (isRunning.getAndSet(true)) return

        Thread {
            try {
                socket = Socket(targetIp, 8888).apply { tcpNoDelay = true }
                outStream = DataOutputStream(socket!!.getOutputStream())

                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = mgr.getMediaProjection(resultCode, data)

                val width = 1280
                val height = 720
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                val surface = videoEncoder!!.createInputSurface()
                videoEncoder!!.start()

                virtualDisplay = mediaProjection!!.createVirtualDisplay(
                    "TCLCast", width, height, 160,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, null
                )

                startAudioCaptureThread()

                val bufferInfo = MediaCodec.BufferInfo()
                while (isRunning.get()) {
                    val outIndex = videoEncoder!!.dequeueOutputBuffer(bufferInfo, 10_000)
                    if (outIndex >= 0) {
                        val encodedData = videoEncoder!!.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            val bytes = ByteArray(bufferInfo.size)
                            encodedData.position(bufferInfo.offset)
                            encodedData.get(bytes)
                            synchronized(outStream!!) {
                                outStream!!.writeByte(1)
                                outStream!!.writeInt(bytes.size)
                                outStream!!.write(bytes)
                                outStream!!.flush()
                            }
                        }
                        videoEncoder!!.releaseOutputBuffer(outIndex, false)
                    }
                }
            } catch (_: Exception) {
            } finally {
                stopStreaming()
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCaptureThread() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || mediaProjection == null) return
        Thread {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .build()

                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(44100)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    44100, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
                )

                audioRecord = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                audioRecord?.startRecording()
                val pcmBuffer = ByteArray(minBuf)

                while (isRunning.get()) {
                    val read = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size) ?: -1
                    if (read > 0 && outStream != null) {
                        synchronized(outStream!!) {
                            outStream!!.writeByte(2)
                            outStream!!.writeInt(read)
                            outStream!!.write(pcmBuffer, 0, read)
                            outStream!!.flush()
                        }
                    }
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
        try { outStream?.close(); socket?.close() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }
}
