package com.pratik.screenrecorder

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ScreenRecordService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "ACTION_TOGGLE_PAUSE"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_DATA = "EXTRA_DATA"
        private const val CHANNEL_ID = "screen_record_channel"
        private const val NOTIF_ID = 1001
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var mediaMuxer: MediaMuxer? = null

    private var internalAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null

    private var outputUri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null

    private val running = AtomicBoolean(false)
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val muxerLock = Any()
    private var hasAudio = false

    private var floatingView: View? = null
    private var tvTimer: TextView? = null
    private var btnPauseResume: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var elapsedSeconds = 0

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (RecorderPrefs.isRecording && !RecorderPrefs.isPaused) {
                elapsedSeconds++
                val mins = elapsedSeconds / 60
                val secs = elapsedSeconds % 60
                tvTimer?.text = String.format(Locale.US, "%02d:%02d", mins, secs)
            }
            if (RecorderPrefs.isRecording) {
                mainHandler.postDelayed(this, 1000)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }
                if (resultCode == Activity.RESULT_OK && data != null) {
                    startForeground(NOTIF_ID, createNotification())
                    if (RecorderPrefs.isCountdownEnabled(this)) {
                        runCountdownAndStart(resultCode, data, 3)
                    } else {
                        beginRecording(resultCode, data)
                    }
                } else {
                    stopSelf()
                }
            }
            ACTION_TOGGLE_PAUSE -> {
                RecorderPrefs.isPaused = !RecorderPrefs.isPaused
                btnPauseResume?.text = if (RecorderPrefs.isPaused) "▶" else "⏸"
            }
            ACTION_STOP -> {
                stopRecording()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun runCountdownAndStart(resultCode: Int, data: Intent, secondsLeft: Int) {
        if (secondsLeft <= 0) {
            beginRecording(resultCode, data)
            return
        }
        Toast.makeText(this, "Recording in $secondsLeft...", Toast.LENGTH_SHORT).show()
        mainHandler.postDelayed({
            runCountdownAndStart(resultCode, data, secondsLeft - 1)
        }, 1000)
    }

    @SuppressLint("MissingPermission")
    private fun beginRecording(resultCode: Int, data: Intent) {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        val isFullHd = RecorderPrefs.isFullHd(this)
        val targetShort = if (isFullHd) 1080 else 720
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val ratio = targetShort.toFloat() / minOf(screenW, screenH).toFloat()

        var recW = ((screenW * ratio).toInt() / 2) * 2
        var recH = ((screenH * ratio).toInt() / 2) * 2
        if (recW <= 0) recW = 1080
        if (recH <= 0) recH = 1920

        val fps = RecorderPrefs.getFps(this)
        val bitrate = when {
            isFullHd && fps == 60 -> 16_000_000
            isFullHd -> 12_000_000
            else -> 8_000_000
        }

        val soundMode = RecorderPrefs.getSoundMode(this)
        hasAudio = soundMode != RecorderPrefs.SOUND_NONE

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "ScreenRecording_${timestamp}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRecordings")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        val uri = outputUri ?: return
        pfd = contentResolver.openFileDescriptor(uri, "w")
        val fd = pfd?.fileDescriptor ?: return

        mediaMuxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, recW, recH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopRecording()
                stopSelf()
            }
        }, mainHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ScreenRecorderDisplay",
            recW,
            recH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            null
        )

        if (hasAudio) {
            setupAudio(soundMode)
        }

        running.set(true)
        RecorderPrefs.isRecording = true
        RecorderPrefs.isPaused = false
        elapsedSeconds = 0

        Thread { drainVideoEncoder() }.start()
        if (hasAudio) {
            Thread { pumpAndEncodeAudio(soundMode) }.start()
        }

        if (RecorderPrefs.isFloatingEnabled(this) && Settings.canDrawOverlays(this)) {
            showFloatingPill(windowManager)
        }
        mainHandler.postDelayed(timerRunnable, 1000)
        TileService.requestListeningState(this, ComponentName(this, RecorderTileService::class.java))
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio(soundMode: Int) {
        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding) * 2

        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        if (soundMode == RecorderPrefs.SOUND_MEDIA || soundMode == RecorderPrefs.SOUND_MEDIA_AND_MIC) {
            val proj = mediaProjection ?: return
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            internalAudioRecord = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
            internalAudioRecord?.startRecording()
        }

        if (soundMode == RecorderPrefs.SOUND_MIC || soundMode == RecorderPrefs.SOUND_MEDIA_AND_MIC) {
            micAudioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                encoding,
                minBuf
            )
            micAudioRecord?.startRecording()
        }
    }

    private fun drainVideoEncoder() {
        val bufferInfo = MediaCodec.BufferInfo()
        val enc = videoEncoder ?: return
        while (running.get()) {
            val outIndex = enc.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    videoTrackIndex = mediaMuxer!!.addTrack(enc.outputFormat)
                    if (!hasAudio || audioTrackIndex != -1) {
                        mediaMuxer!!.start()
                        muxerStarted = true
                    }
                }
            } else if (outIndex >= 0) {
                val encodedData = enc.getOutputBuffer(outIndex)
                if (encodedData != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    if (muxerStarted && !RecorderPrefs.isPaused) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        synchronized(muxerLock) {
                            mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                        }
                    }
                }
                enc.releaseOutputBuffer(outIndex, false)
            }
        }
    }

    private fun pumpAndEncodeAudio(soundMode: Int) {
        val enc = audioEncoder ?: return
        val bufferSize = 4096
        val bufInternal = ByteArray(bufferSize)
        val bufMic = ByteArray(bufferSize)
        val mixed = ByteArray(bufferSize)
        val bufferInfo = MediaCodec.BufferInfo()
        val startNs = System.nanoTime()

        while (running.get()) {
            val readInt = if (internalAudioRecord != null) internalAudioRecord!!.read(bufInternal, 0, bufferSize) else 0
            val readMic = if (micAudioRecord != null) micAudioRecord!!.read(bufMic, 0, bufferSize) else 0
            val bytesRead = maxOf(readInt, readMic)
            if (bytesRead > 0 && !RecorderPrefs.isPaused) {
                when (soundMode) {
                    RecorderPrefs.SOUND_MEDIA -> System.arraycopy(bufInternal, 0, mixed, 0, bytesRead)
                    RecorderPrefs.SOUND_MIC -> System.arraycopy(bufMic, 0, mixed, 0, bytesRead)
                    RecorderPrefs.SOUND_MEDIA_AND_MIC -> {
                        var i = 0
                        while (i + 1 < bytesRead) {
                            val s1 = ((bufInternal[i + 1].toInt() shl 8) or (bufInternal[i].toInt() and 0xFF)).toShort().toInt()
                            val s2 = ((bufMic[i + 1].toInt() shl 8) or (bufMic[i].toInt() and 0xFF)).toShort().toInt()
                            val sum = (s1 + s2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            mixed[i] = (sum and 0xFF).toByte()
                            mixed[i + 1] = ((sum shr 8) and 0xFF).toByte()
                            i += 2
                        }
                    }
                }
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf: ByteBuffer? = enc.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(mixed, 0, bytesRead)
                    val ptsUs = (System.nanoTime() - startNs) / 1000L
                    enc.queueInputBuffer(inIdx, 0, bytesRead, ptsUs, 0)
                }
            }

            var outIdx = enc.dequeueOutputBuffer(bufferInfo, 0)
            while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(muxerLock) {
                        audioTrackIndex = mediaMuxer!!.addTrack(enc.outputFormat)
                        if (videoTrackIndex != -1) {
                            mediaMuxer!!.start()
                            muxerStarted = true
                        }
                    }
                } else if (outIdx >= 0) {
                    val outBuf = enc.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (muxerStarted) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            synchronized(muxerLock) {
                                mediaMuxer?.writeSampleData(audioTrackIndex, outBuf, bufferInfo)
                            }
                        }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
                outIdx = enc.dequeueOutputBuffer(bufferInfo, 0)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showFloatingPill(windowManager: WindowManager) {
        val view = LayoutInflater.from(this).inflate(R.layout.floating_controls, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 200
        }

        tvTimer = view.findViewById(R.id.tvTimer)
        btnPauseResume = view.findViewById(R.id.btnPauseResume)
        btnPauseResume?.setOnClickListener {
            RecorderPrefs.isPaused = !RecorderPrefs.isPaused
            btnPauseResume?.text = if (RecorderPrefs.isPaused) "▶" else "⏸"
        }
        view.findViewById<View>(R.id.btnStopFloating).setOnClickListener {
            stopRecording()
            stopSelf()
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - touchX).toInt()
                    params.y = initialY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(view, params)
        floatingView = view
    }

    private fun stopRecording() {
        if (!RecorderPrefs.isRecording && !running.get()) return
        running.set(false)
        RecorderPrefs.isRecording = false
        RecorderPrefs.isPaused = false
        mainHandler.removeCallbacks(timerRunnable)

        floatingView?.let {
            try {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingView = null

        try { internalAudioRecord?.stop(); internalAudioRecord?.release() } catch (_: Exception) {}
        try { micAudioRecord?.stop(); micAudioRecord?.release() } catch (_: Exception) {}
        internalAudioRecord = null
        micAudioRecord = null

        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop(); audioEncoder?.release() } catch (_: Exception) {}
        try {
            if (muxerStarted) mediaMuxer?.stop()
            mediaMuxer?.release()
        } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}

        virtualDisplay = null
        videoEncoder = null
        audioEncoder = null
        mediaMuxer = null
        mediaProjection = null
        pfd = null
        muxerStarted = false
        videoTrackIndex = -1
        audioTrackIndex = -1

        outputUri?.let { uri ->
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            contentResolver.update(uri, values, null, null)
        }
        outputUri = null
        Toast.makeText(this, "Video Gallery mein save ho gayi!", Toast.LENGTH_SHORT).show()
        TileService.requestListeningState(this, ComponentName(this, RecorderTileService::class.java))
    }

    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }

    private fun createNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Screen Recording", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(channel)
        }

        val stopIntent = Intent(this, ScreenRecordService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val pauseIntent = Intent(this, ScreenRecordService::class.java).apply { action = ACTION_TOGGLE_PAUSE }
        val pausePending = PendingIntent.getService(this, 2, pauseIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording Screen (Full HD)")
            .setContentText("Saving directly to Gallery")
            .setSmallIcon(R.drawable.ic_screen_record)
            .setOngoing(true)
            .addAction(R.drawable.ic_screen_record, "Pause", pausePending)
            .addAction(R.drawable.ic_screen_record, "Stop", stopPending)
            .build()
    }
}
