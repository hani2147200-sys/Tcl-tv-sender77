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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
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
            } catch (e: Exception) {
                Log.e("TCLCast", "video thread failed: ${e.javaClass.simpleName} ${e.message}", e)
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
                Thread.sleep(800)

                // ملاحظة: لا نطلب Audio Focus هنا — طلب MAY_DUCK كان يخفض صوت
                // التلفاز نفسه، أي يخفض الصوت الذي نحاول التقاطه.
                // ولا نكتم التلفاز: كتم الصوت / وضع الصوت على 0 يجعل
                // AudioPlaybackCapture يلتقط صمتا (المزيج الملتقط يتبع مستوى الصوت).

                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager

                audioSocket = Socket(targetIp, 8889).apply { tcpNoDelay = true }
                val audioOut = DataOutputStream(audioSocket!!.getOutputStream())

                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val sampleRate = 44100
                val channelMask = AudioFormat.CHANNEL_IN_MONO
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
                )

                val recorder = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 4)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    val msg = "AudioRecord NOT initialized (state=${recorder.state})"
                    Log.e("TCLCast", "$msg - تحقق من إذن الميكروفون RECORD_AUDIO")
                    showAudioError("خطأ الصوت: $msg")
                    recorder.release()
                    return@Thread
                }

                audioRecord = recorder
                try {
                    audioRecord?.startRecording()
                } catch (e: Exception) {
                    val msg = "startRecording failed: ${e.javaClass.simpleName} ${e.message}"
                    Log.e("TCLCast", msg, e)
                    showAudioError("خطأ الصوت: $msg")
                    return@Thread
                }
                if (audioRecord?.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    val msg = "startRecording did not start (state=${audioRecord?.recordingState}) - النظام يمنع الالتقاط"
                    Log.e("TCLCast", msg)
                    showAudioError("خطأ الصوت: $msg")
                    return@Thread
                }
                Log.i("TCLCast", "AudioRecord started - بدأ التقاط الصوت")

                val pcmBuffer = ByteArray(minBuf)
                var logCounter = 0
                var silentStreak = 0
                var silenceReported = false
                var emptyStreak = 0
                var noDataReported = false
                while (isRunning.get()) {
                    // قراءة غير حاجبة: إذا كان النظام لا يغذي الالتقاط بأي
                    // بيانات، read() الحاجبة تبقى معلقة للأبد بدون خطأ —
                    // ولهذا لم تظهر أي رسالة. هنا نكتشف ذلك ونبلغ به.
                    val read = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_NON_BLOCKING) ?: -1
                    if (read > 0) {
                        emptyStreak = 0
                        if (noDataReported) {
                            noDataReported = false
                            try { errorToastRunnable?.let { errorHandler.removeCallbacks(it) }; errorToastRunnable = null } catch (_: Exception) {}
                        }
                        // قياس أعلى قيمة في العينة: إذا بقي 0 دائما فالتلفاز
                        // يرسل صمتا (مصدر HDMI، أو التلفاز مكتوم، أو التطبيق
                        // يمنع الالتقاط) — تشخيص يظهر في logcat.
                        var peak = 0
                        var i = 0
                        while (i + 1 < read) {
                            val sample = (pcmBuffer[i].toInt() and 0xFF) or (pcmBuffer[i + 1].toInt() shl 8)
                            val abs = kotlin.math.abs(sample)
                            if (abs > peak) peak = abs
                            i += 2
                        }
                        if (++logCounter % 50 == 0) {
                            Log.d("TCLCast", "audio peak=$peak (0 = silence / صمت)")
                        }
                        if (peak == 0) {
                            // صمت مستمر ~4 ثوانٍ مع صوت التلفاز مرفوع =
                            // الالتقاط شغال لكن النظام يعطيه صمتا. نبلغ به
                            // برسالة على الشاشة حتى يظهر بدون logcat.
                            silentStreak++
                            if (!silenceReported && silentStreak >= 100) {
                                val vol = try { am.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (_: Exception) { 0 }
                                if (vol > 0) {
                                    silenceReported = true
                                    val msg = "الصوت الملتقط صامت رغم أن صوت التلفاز مرفوع - النظام يمنع الالتقاط"
                                    Log.w("TCLCast", msg)
                                    showAudioError(msg)
                                } else {
                                    silentStreak = 0
                                }
                            }
                        } else {
                            silentStreak = 0
                            if (silenceReported) {
                                silenceReported = false
                                try { errorToastRunnable?.let { errorHandler.removeCallbacks(it) }; errorToastRunnable = null } catch (_: Exception) {}
                            }
                        }
                        val outBytes = convert44kMonoTo48kStereo(pcmBuffer, read)
                        if (outBytes.isNotEmpty()) {
                            audioOut.writeInt(outBytes.size)
                            audioOut.write(outBytes, 0, outBytes.size)
                            audioOut.flush()
                        }
                    } else if (read == 0) {
                        // لا تصل أي بيانات صوتية أصلا (~4 ثوانٍ متتالية):
                        // النظام لا يغذي الالتقاط — نبلغ به برسالة.
                        emptyStreak++
                        if (!noDataReported && emptyStreak >= 200) {
                            noDataReported = true
                            val msg = "لا تصل أي بيانات صوتية من النظام - الالتقاط متوقف"
                            Log.w("TCLCast", msg)
                            showAudioError(msg)
                        }
                        try { Thread.sleep(20) } catch (_: Exception) {}
                    } else if (read < 0) {
                        Log.e("TCLCast", "AudioRecord.read error=$read")
                    }
                }
            } catch (e: Exception) {
                val msg = "audio thread failed: ${e.javaClass.simpleName} ${e.message}"
                Log.e("TCLCast", msg, e)
                showAudioError("خطأ الصوت: $msg")
            }
        }.start()
    }

    // يعرض خطأ الصوت على شاشة التلفاز مباشرة (Toast) حتى يظهر
    // سبب الفشل بدون الحاجة إلى logcat. الرسالة تتكرر كل 5 ثوانٍ
    // طالما البث شغال، لأنها تظهر داخل الصورة المبثوثة نفسها
    // فيشوفها المستخدم على الهاتف بدون ما يخرج من أي تطبيق.
    private val errorHandler = Handler(Looper.getMainLooper())
    private var errorToastRunnable: Runnable? = null

    private fun showAudioError(msg: String) {
        try {
            errorToastRunnable?.let { errorHandler.removeCallbacks(it) }
            val r = object : Runnable {
                override fun run() {
                    if (!isRunning.get()) return
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
                    errorHandler.postDelayed(this, 5000)
                }
            }
            errorToastRunnable = r
            errorHandler.post(r)
        } catch (_: Exception) {}
    }

    private fun convert44kMonoTo48kStereo(input: ByteArray, length: Int): ByteArray {
        val sampleCount = length / 2
        if (sampleCount <= 0) return ByteArray(0)
        val ratio = 48000.0 / 44100.0
        val outSamples = (sampleCount * ratio).toInt()
        val out = ByteArray(outSamples * 4)

        for (i in 0 until outSamples) {
            val srcIdx = (i / ratio).toInt().coerceIn(0, sampleCount - 1)
            val byteOffset = srcIdx * 2
            val b1 = input[byteOffset]
            val b2 = input[byteOffset + 1]

            val outOffset = i * 4
            out[outOffset] = b1
            out[outOffset + 1] = b2
            out[outOffset + 2] = b1
            out[outOffset + 3] = b2
        }
        return out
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
            } catch (e: Exception) {
                Log.e("TCLCast", "control thread failed: ${e.javaClass.simpleName} ${e.message}", e)
            }
        }.start()
    }

    private fun stopStreaming() {
        isRunning.set(false)
        try { errorToastRunnable?.let { errorHandler.removeCallbacks(it) } } catch (_: Exception) {}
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
