package ru.bosepulse.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Calendar
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

data class BeatPoint(val timeMs: Long, val energy: Float, val isSubBass: Boolean)
data class TrackWaveformData(val peaks: List<Float>, val beatNormalizedPositions: List<Float>, val durationMs: Long)

class PulseService : Service(), SensorEventListener {
    companion object {
        const val ACTION_STANDBY = "ru.bosepulse.STANDBY"
        const val ACTION_START = "ru.bosepulse.START"
        const val ACTION_INCOMING_CALL = "ru.bosepulse.INCOMING_CALL"
        const val ACTION_STOP_PLAYBACK = "ru.bosepulse.STOP_PLAYBACK"

        private const val CHANNEL = "bosepulse_playback"
        private const val NOTIFICATION_ID = 2101

        private val _liveBeatIntensity = MutableStateFlow(0f)
        val liveBeatIntensity = _liveBeatIntensity.asStateFlow()

        private val _isTestPlaying = MutableStateFlow(false)
        val isTestPlaying = _isTestPlaying.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private val generationCounter = AtomicInteger(0)
    private var analysisJob: Job? = null

    private var player: MediaPlayer? = null
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null

    private var beatPoints: List<BeatPoint> = emptyList()
    private var trackDurationMs: Long = 0L
    private var beatIndex = 0
    private var isPlayingNow = false
    private var silentClockStartMs = 0L
    private var isSilentVibrateOnly = false
    private var playbackStartedAtMs = 0L

    private var currentConfig = BosePulseConfig()
    private var cameraId: String? = null
    private var torchOn = false
    private var lastPulseAt = 0L
    private var lastFlashAt = 0L
    private var fallbackMode = false

    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var isDeviceCovered = false

    private val tick = object : Runnable {
        override fun run() {
            if (!isPlayingNow) return

            val offsetMs = currentConfig.startOffsetSec * 1000L
            val elapsedTotal = SystemClock.elapsedRealtime() - playbackStartedAtMs

            if (!isSilentVibrateOnly && currentConfig.fadeInEnabled) {
                val p = player
                if (p != null && p.isPlaying) {
                    val vol = (0.20f + 0.80f * (elapsedTotal.coerceAtLeast(0L) / 2500f)).coerceIn(0.20f, 1.0f)
                    try {
                        p.setVolume(vol, vol)
                    } catch (_: Exception) {
                    }
                }
            }

            val position: Long = if (isSilentVibrateOnly) {
                val effectiveDur = (trackDurationMs - offsetMs).coerceAtLeast(1000L)
                val looped = offsetMs + (elapsedTotal.coerceAtLeast(0L) % effectiveDur)
                if (looped <= offsetMs + 45L && beatIndex > 0) {
                    beatIndex = findStartBeatIndex(beatPoints, offsetMs)
                }
                looped
            } else {
                val p = player ?: return
                if (!p.isPlaying) {
                    handler.postDelayed(this, 30)
                    return
                }
                val pos = p.currentPosition.toLong()
                if (pos <= offsetMs + 45L && beatIndex > 0) {
                    beatIndex = findStartBeatIndex(beatPoints, offsetMs)
                }
                pos
            }

            while (beatIndex < beatPoints.size && beatPoints[beatIndex].timeMs <= position + 25L) {
                val bp = beatPoints[beatIndex]
                if (bp.timeMs >= position - 130L) {
                    firePulse(bp, elapsedTotal)
                }
                beatIndex++
            }

            if (fallbackMode && abs(position - lastPulseAt) >= 560L) {
                firePulse(BeatPoint(position, 0.7f, true), elapsedTotal)
            }
            handler.postDelayed(this, 8)
        }
    }

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_STANDBY
        currentConfig = PulsePrefs.load(this)

        when (action) {
            "STOP" -> {
                stopPlayback()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_PLAYBACK -> {
                stopPlayback()
                startAsForeground("Ожидание звонка • Профиль: ${currentConfig.activeProfile}")
                return START_STICKY
            }
            ACTION_STANDBY -> {
                if (!isPlayingNow) {
                    startAsForeground("Ожидание звонка • Профиль: ${currentConfig.activeProfile}")
                }
                return START_STICKY
            }
            ACTION_START -> startEngine(isIncomingCall = false)
            ACTION_INCOMING_CALL -> startEngine(isIncomingCall = true)
        }
        return START_STICKY
    }

    private fun startEngine(isIncomingCall: Boolean) {
        val myGen = generationCounter.incrementAndGet()
        stopPlaybackInternal(incrementGen = false)

        val cfg = PulsePrefs.load(this)
        currentConfig = cfg
        val path = cfg.currentAudioPath
        if (path.isEmpty() || !File(path).exists()) return

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ringerMode = audioManager.ringerMode
        val deviceIsSilentOrVibrate = (ringerMode == AudioManager.RINGER_MODE_VIBRATE || ringerMode == AudioManager.RINGER_MODE_SILENT)

        if (isIncomingCall && deviceIsSilentOrVibrate && !cfg.silentVibrateSync) return

        isSilentVibrateOnly = isIncomingCall && deviceIsSilentOrVibrate && cfg.silentVibrateSync
        if (!isIncomingCall) {
            _isTestPlaying.value = true
        }

        if (cfg.smartPocketGuard && proximitySensor != null) {
            isDeviceCovered = false
            sensorManager?.registerListener(this, proximitySensor, SensorManager.SENSOR_DELAY_NORMAL)
        }

        startAsForeground(
            if (isSilentVibrateOnly) "Беззвучный такт: вибрация и вспышка"
            else "Играет: ${cfg.currentTrackName}"
        )

        val fileUri = Uri.fromFile(File(path))
        analysisJob = serviceScope.launch {
            val result = BeatAnalyzer.analyze(
                this@PulseService,
                fileUri,
                cfg.sensitivity,
                cfg.bassOnly
            )
            handler.post {
                if (myGen != generationCounter.get()) return@post

                beatPoints = result.beats
                trackDurationMs = result.durationMs
                val offsetMs = cfg.startOffsetSec * 1000L
                beatIndex = findStartBeatIndex(beatPoints, offsetMs)
                fallbackMode = beatPoints.isEmpty()
                lastPulseAt = 0L
                lastFlashAt = 0L
                playbackStartedAtMs = SystemClock.elapsedRealtime()

                if (isSilentVibrateOnly) {
                    silentClockStartMs = SystemClock.elapsedRealtime()
                    isPlayingNow = true
                    handler.removeCallbacks(tick)
                    handler.post(tick)
                } else {
                    startPlayer(fileUri, cfg, loop = isIncomingCall, offsetMs = offsetMs, myGen = myGen)
                }
            }
        }
    }

    private fun findStartBeatIndex(list: List<BeatPoint>, offsetMs: Long): Int {
        val idx = list.indexOfFirst { it.timeMs >= offsetMs }
        return if (idx >= 0) idx else 0
    }

    private fun startAsForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (currentConfig.flashEnabled) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            try {
                startForeground(NOTIFICATION_ID, notification, types)
            } catch (_: Exception) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startPlayer(uri: Uri, cfg: BosePulseConfig, loop: Boolean, offsetMs: Long, myGen: Int) {
        if (myGen != generationCounter.get()) return
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(if (loop) AudioAttributes.USAGE_NOTIFICATION_RINGTONE else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setDataSource(this, uri)
            mp.isLooping = loop
            mp.setOnCompletionListener {
                if (!loop && myGen == generationCounter.get()) {
                    stopPlayback()
                    startAsForeground("Ожидание звонка • Профиль: ${currentConfig.activeProfile}")
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                if (myGen == generationCounter.get()) stopPlayback()
                true
            }
            mp.prepare()
            if (myGen != generationCounter.get()) {
                mp.release()
                return
            }

            if (trackDurationMs <= 0L) trackDurationMs = mp.duration.toLong()
            if (offsetMs in 1 until (trackDurationMs - 1000L)) {
                mp.seekTo(offsetMs.toInt())
            }
            if (cfg.fadeInEnabled) {
                mp.setVolume(0.20f, 0.20f)
            }
            player = mp

            try {
                bassBoost?.release()
                if (cfg.bose21Enabled) {
                    bassBoost = BassBoost(0, mp.audioSessionId).apply {
                        if (strengthSupported) setStrength(cfg.bassBoost.coerceIn(0, 1000).toShort())
                        enabled = true
                    }
                }
            } catch (_: Exception) {
                bassBoost = null
            }

            try {
                equalizer?.release()
                equalizer = Equalizer(0, mp.audioSessionId).apply {
                    enabled = true
                    applyFiveBandCurve(cfg.eqBands)
                }
            } catch (_: Exception) {
                equalizer?.release()
                equalizer = null
            }

            isPlayingNow = true
            mp.start()
            handler.removeCallbacks(tick)
            handler.post(tick)
        } catch (_: Exception) {
            stopPlayback()
        }
    }

    private fun Equalizer.applyFiveBandCurve(gains: IntArray) {
        val centers = intArrayOf(60, 230, 910, 3600, 14000)
        val range = bandLevelRange
        val minLevel = range[0].toInt()
        val maxLevel = range[1].toInt()
        for (band in 0 until numberOfBands.toInt()) {
            val frequency = getCenterFreq(band.toShort()) / 1000
            var nearest = 0
            var distance = Int.MAX_VALUE
            for (i in centers.indices) {
                val d = abs(centers[i] - frequency)
                if (d < distance) {
                    distance = d
                    nearest = i
                }
            }
            val level = (gains.getOrElse(nearest) { 0 } * 100).coerceIn(minLevel, maxLevel)
            setBandLevel(band.toShort(), level.toShort())
        }
    }

    private fun isNightHoursActive(): Boolean {
        if (!currentConfig.nightScheduleEnabled) return false
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour >= 23 || hour < 7
    }

    private fun isChargingOrCarConnected(): Boolean {
        if (!currentConfig.boostOnChargeOrCar) return false
        val batteryStatus = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = batteryStatus?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: 0
        if (plugged > 0) return true

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    private fun getBatteryPercent(): Int {
        val batteryStatus = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 100
        val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: 100
        return if (level >= 0 && scale > 0) (level * 100) / scale else 100
    }

    @Suppress("DEPRECATION")
    private fun firePulse(bp: BeatPoint, elapsedCallMs: Long) {
        val isNight = isNightHoursActive()
        val isBoosted = isChargingOrCarConnected()

        var baseStrength = currentConfig.strength.coerceIn(0.08f, 1f)
        if (isNight) baseStrength *= 0.45f
        if (isBoosted) baseStrength = 1.0f

        val energyScale = (0.45f + 0.55f * bp.energy.coerceIn(0f, 1f))
        val finalStrength = (baseStrength * energyScale).coerceIn(0.10f, 1f)

        _liveBeatIntensity.value = finalStrength
        handler.postDelayed({ _liveBeatIntensity.value = 0f }, 95L)

        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
        if (vibrator.hasVibrator()) {
            val peakAmp = (finalStrength * 255f).toInt().coerceIn(1, 255)
            val baseDuration = currentConfig.pulseMs.coerceIn(18, 220).toLong()
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    if (currentConfig.waveformSubBass && bp.isSubBass) {
                        val attack = (baseDuration * 0.35f).toLong().coerceAtLeast(12L)
                        val sustain = (baseDuration * 0.45f).toLong().coerceAtLeast(15L)
                        val release = (baseDuration * 0.45f).toLong().coerceAtLeast(15L)
                        val timings = longArrayOf(attack, sustain, release)
                        val amps = intArrayOf(
                            (peakAmp * 0.65f).toInt().coerceIn(1, 255),
                            peakAmp,
                            (peakAmp * 0.30f).toInt().coerceIn(1, 255)
                        )
                        vibrator.vibrate(VibrationEffect.createWaveform(timings, amps, -1))
                    } else {
                        val snapDur = if (bp.isSubBass) baseDuration else (baseDuration * 0.45f).toLong().coerceIn(16L, 45L)
                        vibrator.vibrate(VibrationEffect.createOneShot(snapDur, peakAmp))
                    }
                } else {
                    vibrator.vibrate(baseDuration)
                }
            } catch (_: Exception) {
            }
        }

        lastPulseAt = if (isSilentVibrateOnly) {
            (SystemClock.elapsedRealtime() - silentClockStartMs) % (trackDurationMs.coerceAtLeast(1L))
        } else {
            player?.currentPosition?.toLong() ?: SystemClock.elapsedRealtime()
        }

        if (shouldAllowFlash(bp.energy, elapsedCallMs, isNight)) {
            triggerFlashPattern(elapsedCallMs)
        }
    }

    private fun shouldAllowFlash(beatEnergy: Float, elapsedCallMs: Long, isNight: Boolean): Boolean {
        if (!currentConfig.flashEnabled || isNight) return false
        if (currentConfig.smartPocketGuard && isDeviceCovered) return false
        if (elapsedCallMs > 30_000L || getBatteryPercent() < 15) return false

        if (currentConfig.respectDndAndHeadset) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return false
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val hasHeadset = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (hasHeadset) return false
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastFlashAt < 230L) return false
        if (beatEnergy < 0.48f) return false

        lastFlashAt = now
        return true
    }

    private fun triggerFlashPattern(elapsedCallMs: Long) {
        val pattern = currentConfig.flashPattern
        if (pattern == "Двойной строб" || (pattern == "Маяк (после 15с)" && elapsedCallMs > 15_000L)) {
            setTorchState(true)
            handler.postDelayed({ setTorchState(false) }, 35L)
            handler.postDelayed({ if (isPlayingNow) setTorchState(true) }, 95L)
            handler.postDelayed({ setTorchState(false) }, 135L)
        } else {
            setTorchState(true)
            handler.postDelayed({ setTorchState(false) }, 70L)
        }
    }

    private fun setTorchState(on: Boolean) {
        try {
            val manager = getSystemService(CAMERA_SERVICE) as CameraManager
            if (cameraId == null) {
                cameraId = manager.cameraIdList.firstOrNull { id ->
                    val c = manager.getCameraCharacteristics(id)
                    c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                }
            }
            val id = cameraId ?: return
            manager.setTorchMode(id, on)
            torchOn = on
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "BosePulse 2.1 Синхронизация", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PulseService::class.java).apply { action = ACTION_STOP_PLAYBACK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setContentTitle("BosePulse 2.1 • POCO F9 Ultra")
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Стоп", stopIntent)
            .build()
    }

    fun stopPlayback() {
        stopPlaybackInternal(incrementGen = true)
    }

    private fun stopPlaybackInternal(incrementGen: Boolean) {
        if (incrementGen) {
            generationCounter.incrementAndGet()
        }
        analysisJob?.cancel()
        analysisJob = null
        isPlayingNow = false
        _isTestPlaying.value = false
        _liveBeatIntensity.value = 0f

        sensorManager?.unregisterListener(this)
        handler.removeCallbacksAndMessages(null)

        try { player?.stop() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        player = null
        try { equalizer?.release() } catch (_: Exception) { }
        equalizer = null
        try { bassBoost?.release() } catch (_: Exception) { }
        bassBoost = null

        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
        try { vibrator.cancel() } catch (_: Exception) { }

        if (torchOn) setTorchState(false)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_PROXIMITY) {
            val maxRange = proximitySensor?.maximumRange ?: 5f
            isDeviceCovered = event.values[0] < maxRange
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        stopPlayback()
        stopForeground(STOP_FOREGROUND_REMOVE)
        serviceScope.cancel()
        super.onDestroy()
    }
}

private data class AnalysisResult(val beats: List<BeatPoint>, val durationMs: Long)

object BeatAnalyzer {
    fun buildWaveformPreview(context: Context, uri: Uri, sensitivity: Float, bassOnly: Boolean): TrackWaveformData {
        val res = analyze(context, uri, sensitivity, bassOnly)
        val dur = res.durationMs.coerceAtLeast(1L)
        val normalizedBeats = res.beats.map { (it.timeMs.toFloat() / dur).coerceIn(0f, 1f) }
        val bins = 56
        val bars = MutableList(bins) { 0.15f }
        for (bp in res.beats) {
            val idx = ((bp.timeMs.toFloat() / dur) * bins).toInt().coerceIn(0, bins - 1)
            bars[idx] = max(bars[idx], bp.energy)
        }
        return TrackWaveformData(bars, normalizedBeats, res.durationMs)
    }

    fun analyze(context: Context, uri: Uri, sensitivity: Float, bassOnly: Boolean): AnalysisResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            var sourceFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    sourceFormat = f
                    break
                }
            }
            if (track < 0 || sourceFormat == null) return AnalysisResult(emptyList(), 0L)
            val durationUs = if (sourceFormat.containsKey(MediaFormat.KEY_DURATION)) sourceFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            extractor.selectTrack(track)
            codec = MediaCodec.createDecoderByType(sourceFormat.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(sourceFormat, null, null, 0)
            codec.start()

            var sampleRate = sourceFormat.getIntegerOr(MediaFormat.KEY_SAMPLE_RATE, 44100)
            var channels = sourceFormat.getIntegerOr(MediaFormat.KEY_CHANNEL_COUNT, 2).coerceAtLeast(1)
            val windowSize = (sampleRate * 0.025).toInt().coerceAtLeast(256) * channels
            var bassSum = 0.0
            var highSum = 0.0
            var count = 0
            var windowStartMs = 0L
            var bassLowPass = 0.0
            val bassAlpha = 1.0 - exp(-2.0 * Math.PI * 150.0 / (sampleRate * channels).toDouble())

            data class FrameData(val timeMs: Long, val totalRms: Double, val bassRatio: Double)
            val frames = ArrayList<FrameData>()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex) ?: continue
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val info = MediaCodec.BufferInfo()
                val outputIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFormat = codec.outputFormat
                    sampleRate = outFormat.getIntegerOr(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                    channels = outFormat.getIntegerOr(MediaFormat.KEY_CHANNEL_COUNT, channels).coerceAtLeast(1)
                } else if (outputIndex >= 0) {
                    val output = codec.getOutputBuffer(outputIndex)
                    if (output != null && info.size > 0) {
                        val pcm = output.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        pcm.position(info.offset)
                        pcm.limit(info.offset + info.size)
                        val isFloat = Build.VERSION.SDK_INT >= 24 &&
                            codec.outputFormat.getIntegerOr(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        val bytesPerSample = if (isFloat) 4 else 2
                        val samplesInBuffer = pcm.remaining() / bytesPerSample
                        for (sampleIndex in 0 until samplesInBuffer) {
                            val value = if (isFloat) pcm.getFloat().toDouble().coerceIn(-1.0, 1.0) else pcm.short.toInt() / 32768.0
                            if (count == 0) windowStartMs = info.presentationTimeUs / 1000L + (sampleIndex.toLong() * 1000L / (sampleRate * channels))
                            bassLowPass += bassAlpha * (value - bassLowPass)
                            val highVal = value - bassLowPass
                            bassSum += bassLowPass * bassLowPass
                            highSum += highVal * highVal
                            count++
                            if (count >= windowSize) {
                                val bRms = sqrt(bassSum / count)
                                val hRms = sqrt(highSum / count)
                                val measured = if (bassOnly) bRms else (bRms * 0.72 + hRms * 0.28)
                                val ratio = if ((bRms + hRms) > 0.0) bRms / (bRms + hRms) else 0.5
                                frames.add(FrameData(windowStartMs, measured, ratio))
                                bassSum = 0.0
                                highSum = 0.0
                                count = 0
                            }
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    codec.releaseOutputBuffer(outputIndex, false)
                }
            }
            if (frames.size < 5) return AnalysisResult(emptyList(), durationUs / 1000L)

            val rawPeaks = ArrayList<Triple<Long, Double, Boolean>>()
            val minGap = if (bassOnly) 220L else 140L
            var lastPeak = -minGap
            val sensitivityFactor = 1.10 + (1f - sensitivity.coerceIn(0f, 1f)) * 0.95
            var maxPeakVal = 0.01

            for (i in 2 until frames.size - 2) {
                val value = frames[i].totalRms
                var baseline = 0.0
                var n = 0
                val from = (i - 20).coerceAtLeast(0)
                val to = (i + 20).coerceAtMost(frames.lastIndex)
                for (j in from..to) {
                    if (j !in (i - 1)..(i + 1)) {
                        baseline += frames[j].totalRms
                        n++
                    }
                }
                baseline = if (n > 0) baseline / n else 0.0
                val threshold = max(0.006, baseline * sensitivityFactor)
                val isPeak = value >= frames[i - 1].totalRms && value >= frames[i + 1].totalRms &&
                    value > threshold && frames[i].timeMs - lastPeak >= minGap
                if (isPeak) {
                    val isSub = frames[i].bassRatio >= 0.52
                    rawPeaks.add(Triple(frames[i].timeMs, value, isSub))
                    if (value > maxPeakVal) maxPeakVal = value
                    lastPeak = frames[i].timeMs
                }
            }

            val normalizedBeats = rawPeaks.map { (time, mag, isSub) ->
                BeatPoint(time, (mag / maxPeakVal).toFloat().coerceIn(0.18f, 1.0f), isSub)
            }
            return AnalysisResult(normalizedBeats, durationUs / 1000L)
        } catch (_: Exception) {
            return AnalysisResult(emptyList(), 0L)
        } finally {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            try { extractor.release() } catch (_: Exception) { }
        }
    }

    private fun MediaFormat.getIntegerOr(key: String, fallback: Int): Int =
        try { if (containsKey(key)) getInteger(key) else fallback } catch (_: Exception) { fallback }
}
