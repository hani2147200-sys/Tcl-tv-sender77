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
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {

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
                videoSocket = Socket(targetIp, 8888).apply {
                    tcpNoDelay = true
                    sendBufferSize = 65536
                }
                val videoOut = DataOutputStream(videoSocket!!.getOutputStream())

                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = mgr.getMediaProjection(resultCode, data)

                val width = 960
                val height = 540
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 25)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                val surface = videoEncoder!!.createInputSurface()
                videoEncoder!!.start()

                virtualDisplay = mediaProjection!!.createVirtualDisplay(
                    "TCLCast", width, height, 140,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, null
                )

                startAudioCaptureThread(targetIp)
                startControlReceiverThread(targetIp)

                val bufferInfo = MediaCodec.BufferInfo()
                while (isRunning.get()) {
                    val outIndex = videoEncoder!!.dequeueOutputBuffer(bufferInfo, 20_000)
                    if (outIndex >= 0) {
                        val encodedData = videoEncoder!!.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            val bytes = ByteArray(bufferInfo.size)
                            encodedData.position(bufferInfo.offset)
                            encodedData.get(bytes)
                            videoOut.writeInt(bytes.size)
                            videoOut.writeLong(bufferInfo.presentationTimeUs)
                            videoOut.write(bytes)
                            videoOut.flush()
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
    private fun startAudioCaptureThread(targetIp: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || mediaProjection == null) return
        Thread {
            try {
                audioSocket = Socket(targetIp, 8889).apply { tcpNoDelay = true }
                val audioOut = DataOutputStream(audioSocket!!.getOutputStream())

                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .build()

                val sampleRate = 48000
                var channelMask = AudioFormat.CHANNEL_IN_STEREO
                var isMono = false
                var minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
                )

                var recorder = AudioRecord.Builder()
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

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    channelMask = AudioFormat.CHANNEL_IN_MONO
                    isMono = true
                    minBuf = AudioRecord.getMinBufferSize(
                        sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
                    )
                    recorder = AudioRecord.Builder()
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
                }

                audioRecord = recorder
                if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) return@Thread
                audioRecord?.startRecording()

                val pcmBuffer = ByteArray(minBuf)

                while (isRunning.get()) {
                    val read = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size) ?: -1
                    if (read > 0) {
                        if (!isMono) {
                            audioOut.writeInt(read)
                            audioOut.write(pcmBuffer, 0, read)
                        } else {
                            val stereoBuf = ByteArray(read * 2)
                            var i = 0
                            var j = 0
                            while (i + 1 < read) {
                                val b1 = pcmBuffer[i]
                                val b2 = pcmBuffer[i + 1]
                                stereoBuf[j] = b1
                                stereoBuf[j + 1] = b2
                                stereoBuf[j + 2] = b1
                                stereoBuf[j + 3] = b2
                                i += 2
                                j += 4
                            }
                            audioOut.writeInt(stereoBuf.size)
                            audioOut.write(stereoBuf, 0, stereoBuf.size)
                        }
                        audioOut.flush()
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun startControlReceiverThread(targetIp: String) {
        Thread {
            try {
                controlSocket = Socket(targetIp, 8890).apply { tcpNoDelay = true }
                val reader = BufferedReader(InputStreamReader(controlSocket!!.getInputStream()))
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
        try { videoSocket?.close(); audioSocket?.close(); controlSocket?.close() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }
}
