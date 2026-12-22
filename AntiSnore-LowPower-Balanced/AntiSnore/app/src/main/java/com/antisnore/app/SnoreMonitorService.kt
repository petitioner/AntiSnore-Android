package com.antisnore.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import kotlin.math.max

/**
 * Overnight microphone monitor.
 *
 * Power-oriented changes:
 * - 8 kHz mono capture (the detector's useful band is 80-1500 Hz).
 * - 2048-sample blocking frames (~256 ms at 8 kHz).
 * - RMS is calculated first; FFT is skipped for frames below the configured level.
 * - FFT buffers, bit-reversal indices, Hamming window and twiddle factors are reused.
 * - Preferences are refreshed periodically rather than on every audio frame.
 * - Statistics are written in batches rather than on every event.
 */
class SnoreMonitorService : Service() {
    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var recorder: AudioRecord? = null
    private var lastVibrationAt = 0L
    private var eventCount = 0
    private var totalMonitorSeconds = 0
    private val recentEvents = ArrayDeque<Long>()

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopMonitoring()
            else -> startMonitoring()
        }
        return START_STICKY
    }

    private fun startMonitoring() {
        if (job?.isActive == true) return
        isRunning = true
        startForeground(NOTIFICATION_ID, notification("正在本地分析环境声音"))
        job = scope.launch { monitorLoop() }
    }

    private suspend fun monitorLoop() {
        var sampleRate = SAMPLE_RATE
        val frameSize = FRAME_SIZE
        var minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) minBuffer = -1

        // Prefer 8 kHz for lower processing cost; fall back to 16 kHz on devices
        // whose audio HAL does not initialize an 8 kHz MIC recorder.
        var audio: AudioRecord? = null
        if (minBuffer > 0) {
            audio = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuffer, frameSize * 2)
            )
        }
        if (audio == null || audio.state != AudioRecord.STATE_INITIALIZED) {
            audio?.release()
            sampleRate = FALLBACK_SAMPLE_RATE
            minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer > 0) {
                audio = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    max(minBuffer, frameSize * 2)
                )
            } else {
                audio = null
            }
        }
        if (audio == null || audio.state != AudioRecord.STATE_INITIALIZED) {
            audio?.release()
            stopMonitoring()
            return
        }
        recorder = audio

        val samples = ShortArray(frameSize)
        val features = AudioFeatures(frameSize, sampleRate)
        val prefs = getSharedPreferences("antisnore", MODE_PRIVATE)

        // Load persisted counters once. The UI and preference keys remain unchanged.
        eventCount = prefs.getInt("events", eventCount)
        totalMonitorSeconds = prefs.getInt("totalSecs", totalMonitorSeconds)

        var thresholdDb = prefs.getFloat("volume", -32f).toDouble()
        var minDuration = prefs.getFloat("duration", 3f).toDouble()
        var minFrequency = prefs.getFloat("frequency", 3f).toInt()
        var vibrationSeconds = prefs.getFloat("vibration", 1f)
        var cooldownSeconds = prefs.getFloat("cooldown", 10f)
        var mode = prefs.getString("mode", "AND") ?: "AND"

        var nextPreferenceRefresh = System.currentTimeMillis() + PREFERENCE_REFRESH_MS
        var snoreStart = 0L
        var eventMaxDb = -120.0
        var lastSecond = System.currentTimeMillis()
        var lastStatsPersist = lastSecond
        var dirtyStats = false
        var stopServiceAfterFailure = false

        try {
            audio.startRecording()
            while (currentCoroutineContext().isActive) {
                // Fill one complete frame; this also handles short AudioRecord reads safely.
                var offset = 0
                while (offset < frameSize && currentCoroutineContext().isActive) {
                    val read = audio.read(
                        samples,
                        offset,
                        frameSize - offset,
                        AudioRecord.READ_BLOCKING
                    )
                    if (read <= 0) throw IllegalStateException("AudioRecord read failed: $read")
                    offset += read
                }
                if (!currentCoroutineContext().isActive) break
                if (offset != frameSize) continue

                val now = System.currentTimeMillis()

                // Settings can still be changed from the existing UI while monitoring.
                if (now >= nextPreferenceRefresh) {
                    thresholdDb = prefs.getFloat("volume", -32f).toDouble()
                    minDuration = prefs.getFloat("duration", 3f).toDouble()
                    minFrequency = prefs.getFloat("frequency", 3f).toInt()
                    vibrationSeconds = prefs.getFloat("vibration", 1f)
                    cooldownSeconds = prefs.getFloat("cooldown", 10f)
                    mode = prefs.getString("mode", "AND") ?: "AND"
                    nextPreferenceRefresh = now + PREFERENCE_REFRESH_MS
                }

                // Cheap time-domain gate. Quiet frames never allocate or run an FFT.
                val dbfs = features.rmsDbfs(samples)
                val isSnoreLike = if (dbfs >= thresholdDb && dbfs < MAX_ACCEPTED_DBFS) {
                    features.lowBandEnergyRatio(samples) >= LOW_BAND_RATIO_THRESHOLD
                } else {
                    false
                }

                if (isSnoreLike) {
                    if (snoreStart == 0L) snoreStart = now
                    if (dbfs > eventMaxDb) eventMaxDb = dbfs
                } else if (snoreStart != 0L) {
                    val durationSec = (now - snoreStart) / 1000.0
                    if (durationSec >= MIN_EVENT_SEGMENT_SECONDS) {
                        recentEvents.addLast(now)
                        while (recentEvents.isNotEmpty() && now - recentEvents.first() > 60_000L) {
                            recentEvents.removeFirst()
                        }
                        val durationOk = durationSec >= minDuration
                        val volumeOk = eventMaxDb >= thresholdDb
                        val frequencyOk = recentEvents.size >= minFrequency
                        val trigger = if (mode == "OR") {
                            durationOk || volumeOk || frequencyOk
                        } else {
                            durationOk && volumeOk && frequencyOk
                        }
                        if (trigger) triggerVibration(vibrationSeconds, cooldownSeconds)
                        eventCount++
                        dirtyStats = true
                    }
                    snoreStart = 0L
                    eventMaxDb = -120.0
                }

                if (now - lastSecond >= 60_000L) {
                    val elapsedMinutes = ((now - lastSecond) / 60_000L).toInt().coerceAtLeast(1)
                    totalMonitorSeconds += elapsedMinutes * 60
                    lastSecond += elapsedMinutes * 60_000L
                    dirtyStats = true
                }

                // Persist counters at most once per 30 seconds, not once per detected event.
                if (dirtyStats && now - lastStatsPersist >= STATS_PERSIST_INTERVAL_MS) {
                    prefs.edit()
                        .putInt("events", eventCount)
                        .putInt("totalSecs", totalMonitorSeconds)
                        .apply()
                    dirtyStats = false
                    lastStatsPersist = now
                }
            }
        } catch (_: CancellationException) {
            // Normal service shutdown.
        } catch (_: SecurityException) {
            // Microphone permission may have been revoked while monitoring.
            stopServiceAfterFailure = true
        } catch (_: Exception) {
            // Stop cleanly if a device-specific recorder error occurs.
            stopServiceAfterFailure = true
        } finally {
            if (dirtyStats) {
                prefs.edit()
                    .putInt("events", eventCount)
                    .putInt("totalSecs", totalMonitorSeconds)
                    .apply()
            }
            try {
                if (audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) audio.stop()
            } catch (_: Exception) {
            }
            audio.release()
            if (recorder === audio) recorder = null
            if (stopServiceAfterFailure) {
                isRunning = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun triggerVibration(seconds: Float, cooldown: Float) {
        val now = System.currentTimeMillis()
        if (now - lastVibrationAt < cooldown * 1000L) return
        lastVibrationAt = now
        val millis = (seconds * 1000L).toLong().coerceIn(200L, 5000L)
        val vibrator = getDefaultVibrator()
        if (vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createOneShot(millis, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    @Suppress("DEPRECATION")
    private fun getDefaultVibrator(): Vibrator = if (Build.VERSION.SDK_INT >= 31) {
        (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        getSystemService(VIBRATOR_SERVICE) as Vibrator
    }

    private fun stopMonitoring() {
        isRunning = false
        job?.cancel()
        job = null
        val activeRecorder = recorder
        recorder = null
        try {
            if (activeRecorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) activeRecorder.stop()
        } catch (_: Exception) {
        }
        // AudioRecord is released by monitorLoop's finally block to avoid double release.
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AntiSnore 夜间监测",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun notification(text: String): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setContentTitle("AntiSnore 正在运行")
        .setContentText(text)
        .setOngoing(true)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopMonitoring()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.antisnore.START"
        const val ACTION_STOP = "com.antisnore.STOP"
        const val CHANNEL_ID = "antisnore_monitor"
        const val NOTIFICATION_ID = 4102
        const val SAMPLE_RATE = 8_000
        private const val FALLBACK_SAMPLE_RATE = 16_000
        const val FRAME_SIZE = 2_048

        private const val LOW_BAND_RATIO_THRESHOLD = 0.48
        private const val MAX_ACCEPTED_DBFS = -2.0
        private const val MIN_EVENT_SEGMENT_SECONDS = 0.45
        private const val PREFERENCE_REFRESH_MS = 2_000L
        private const val STATS_PERSIST_INTERVAL_MS = 30_000L

        @Volatile var isRunning = false
    }
}

/** Reusable FFT feature extractor. All working arrays and FFT coefficients are precomputed once. */
private class AudioFeatures(
    private val size: Int,
    private val sampleRate: Int
) {
    private val window = DoubleArray(size)
    private val real = DoubleArray(size)
    private val imag = DoubleArray(size)
    private val bitReversal = IntArray(size)
    private val stageCos: Array<DoubleArray>
    private val stageSin: Array<DoubleArray>
    private val firstLowBin: Int = kotlin.math.ceil(80.0 * size / sampleRate).toInt().coerceAtLeast(1)
    private val lastLowBin: Int = kotlin.math.floor(1500.0 * size / sampleRate).toInt().coerceAtMost(size / 2 - 1)

    init {
        for (i in 0 until size) {
            window[i] = 0.54 - 0.46 * kotlin.math.cos(2.0 * Math.PI * i / (size - 1))
        }

        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) {
            var value = i
            var reversed = 0
            repeat(bits) {
                reversed = (reversed shl 1) or (value and 1)
                value = value shr 1
            }
            bitReversal[i] = reversed
        }

        val stages = bits
        stageCos = Array(stages) { stage ->
            val half = 1 shl stage
            DoubleArray(half) { k -> kotlin.math.cos(-2.0 * Math.PI * k / (half * 2)) }
        }
        stageSin = Array(stages) { stage ->
            val half = 1 shl stage
            DoubleArray(half) { k -> kotlin.math.sin(-2.0 * Math.PI * k / (half * 2)) }
        }
    }

    fun rmsDbfs(input: ShortArray): Double {
        var sum = 0.0
        for (i in 0 until size) {
            val value = input[i].toDouble() / 32768.0
            sum += value * value
        }
        val rms = kotlin.math.sqrt(sum / size).coerceAtLeast(1e-9)
        return 20.0 * kotlin.math.log10(rms)
    }

    fun lowBandEnergyRatio(input: ShortArray): Double {
        for (i in 0 until size) {
            real[i] = (input[i].toDouble() / 32768.0) * window[i]
            imag[i] = 0.0
        }
        fftInPlace()

        var totalEnergy = 0.0
        var lowEnergy = 0.0
        for (bin in 1 until size / 2) {
            val r = real[bin]
            val im = imag[bin]
            val energy = r * r + im * im
            totalEnergy += energy
            if (bin in firstLowBin..lastLowBin) lowEnergy += energy
        }
        return lowEnergy / totalEnergy.coerceAtLeast(1e-12)
    }

    private fun fftInPlace() {
        for (i in 0 until size) {
            val j = bitReversal[i]
            if (i < j) {
                val tempReal = real[i]
                real[i] = real[j]
                real[j] = tempReal
                val tempImag = imag[i]
                imag[i] = imag[j]
                imag[j] = tempImag
            }
        }

        var stage = 0
        var length = 2
        while (length <= size) {
            val half = length / 2
            val cosTable = stageCos[stage]
            val sinTable = stageSin[stage]
            var block = 0
            while (block < size) {
                for (k in 0 until half) {
                    val even = block + k
                    val odd = even + half
                    val oddReal = real[odd] * cosTable[k] - imag[odd] * sinTable[k]
                    val oddImag = real[odd] * sinTable[k] + imag[odd] * cosTable[k]
                    val evenReal = real[even]
                    val evenImag = imag[even]
                    real[even] = evenReal + oddReal
                    imag[even] = evenImag + oddImag
                    real[odd] = evenReal - oddReal
                    imag[odd] = evenImag - oddImag
                }
                block += length
            }
            stage++
            length = length shl 1
        }
    }
}
