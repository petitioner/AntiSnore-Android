package com.antisnore.app

import android.app.*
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
import kotlinx.coroutines.*
import kotlinx.coroutines.isActive
import kotlin.math.*
import java.util.ArrayDeque

class SnoreMonitorService : Service() {
    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recorder: AudioRecord? = null
    private var lastVibrationAt = 0L
    private var eventCount = 0
    private var totalMonitorSeconds = 0
    private val recentEvents = ArrayDeque<Long>()

    override fun onCreate() { super.onCreate(); createChannel() }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) { ACTION_STOP -> stopMonitoring(); else -> startMonitoring() }
        return START_STICKY
    }
    private fun startMonitoring() {
        if (job?.isActive == true) return
        isRunning = true
        startForeground(NOTIFICATION_ID, notification("正在本地分析环境声音"))
        job = scope.launch { monitorLoop() }
    }
    private suspend fun monitorLoop() {
        val sampleRate = 16000
        val frameSize = 2048
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferSize = max(minBuffer, frameSize * 4)
        val audio = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize)
        recorder = audio
        if (audio.state != AudioRecord.STATE_INITIALIZED) { stopMonitoring(); return }
        val samples = ShortArray(frameSize)
        var snoreStart = 0L
        var activeFrames = 0
        var eventMaxDb = -120.0
        var lastSecond = System.currentTimeMillis()
        try {
            audio.startRecording()
            while (currentCoroutineContext().isActive) {
                val read = audio.read(samples, 0, frameSize)
                if (read <= 0) continue
                val metrics = AudioFeatures.analyze(samples, read, sampleRate)
                val prefs = getSharedPreferences("antisnore", MODE_PRIVATE)
                val thresholdDb = prefs.getFloat("volume", -32f)
                val isSnoreLike = metrics.dbfs >= thresholdDb && metrics.lowBandRatio >= 0.48 && metrics.dbfs < -2.0
                val now = System.currentTimeMillis()
                if (isSnoreLike) {
                    if (snoreStart == 0L) snoreStart = now
                    activeFrames++
                    eventMaxDb = max(eventMaxDb, metrics.dbfs)
                } else if (snoreStart != 0L) {
                    val durationSec = (now - snoreStart) / 1000.0
                    if (durationSec >= 0.45) {
                        recentEvents.addLast(now)
                        while (recentEvents.isNotEmpty() && now - recentEvents.first() > 60_000) recentEvents.removeFirst()
                        val minDuration = prefs.getFloat("duration", 3f)
                        val minFrequency = prefs.getFloat("frequency", 3f)
                        val durationOk = durationSec >= minDuration
                        val volumeOk = eventMaxDb >= thresholdDb
                        val frequencyOk = recentEvents.size >= minFrequency.toInt()
                        val mode = prefs.getString("mode", "AND") ?: "AND"
                        val trigger = if (mode == "OR") durationOk || volumeOk || frequencyOk else durationOk && volumeOk && frequencyOk
                        if (trigger) triggerVibration(prefs.getFloat("vibration", 1f), prefs.getFloat("cooldown", 10f))
                        eventCount++
                        prefs.edit().putInt("events", eventCount).apply()
                    }
                    snoreStart = 0L; activeFrames = 0; eventMaxDb = -120.0
                }
                if (now - lastSecond >= 60_000) { totalMonitorSeconds += 60; prefs.edit().putInt("totalSecs", totalMonitorSeconds).apply(); lastSecond = now }
            }
        } catch (_: Exception) { }
        finally { try { audio.stop() } catch (_: Exception) {}; audio.release(); recorder = null }
    }
    private fun triggerVibration(seconds: Float, cooldown: Float) {
        val now = System.currentTimeMillis()
        if (now - lastVibrationAt < cooldown * 1000) return
        lastVibrationAt = now
        val millis = (seconds * 1000).toLong().coerceIn(200, 5000)
        val vibrator = getDefaultVibrator()
        if (vibrator.hasVibrator()) vibrator.vibrate(VibrationEffect.createOneShot(millis, VibrationEffect.DEFAULT_AMPLITUDE))
    }
    @Suppress("DEPRECATION")
    private fun getDefaultVibrator(): Vibrator = if (Build.VERSION.SDK_INT >= 31) (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator else (getSystemService(VIBRATOR_SERVICE) as Vibrator)

    private fun stopMonitoring() {
        isRunning = false
        job?.cancel(); job = null
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release(); recorder = null
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) { val channel = NotificationChannel(CHANNEL_ID, "AntiSnore 夜间监测", NotificationManager.IMPORTANCE_LOW); getSystemService(NotificationManager::class.java).createNotificationChannel(channel) }
    }
    private fun notification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID).setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle("AntiSnore 正在运行").setContentText(text).setOngoing(true).build()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { stopMonitoring(); scope.cancel(); super.onDestroy() }
    companion object { const val ACTION_START = "com.antisnore.START"; const val ACTION_STOP = "com.antisnore.STOP"; const val CHANNEL_ID = "antisnore_monitor"; const val NOTIFICATION_ID = 4102; @Volatile var isRunning = false }
}

private data class FeatureResult(val dbfs: Double, val lowBandRatio: Double)
private object AudioFeatures {
    // Hamming-windowed radix-2 FFT; low-band energy ratio is used as a lightweight snore cue.
    fun analyze(input: ShortArray, count: Int, sampleRate: Int): FeatureResult {
        val n = Integer.highestOneBit(count).coerceAtLeast(2)
        val re = DoubleArray(n); val im = DoubleArray(n)
        var sum = 0.0
        for (i in 0 until n) {
            val x = input[i].toDouble() / 32768.0
            sum += x * x
            val w = 0.54 - 0.46 * cos(2.0 * Math.PI * i / (n - 1))
            re[i] = x * w
        }
        val rms = sqrt(sum / n).coerceAtLeast(1e-9)
        val dbfs = 20.0 * log10(rms)
        fft(re, im)
        var total = 0.0; var low = 0.0
        for (k in 1 until n / 2) {
            val hz = k.toDouble() * sampleRate / n
            val e = re[k] * re[k] + im[k] * im[k]
            total += e
            if (hz in 80.0..1500.0) low += e
        }
        return FeatureResult(dbfs, low / total.coerceAtLeast(1e-12))
    }
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size; var j = 0
        for (i in 1 until n) { var bit = n shr 1; while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }; j = j xor bit; if (i < j) { val tr = re[i]; re[i] = re[j]; re[j] = tr; val ti = im[i]; im[i] = im[j]; im[j] = ti } }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * Math.PI / len; val wLenR = cos(angle); val wLenI = sin(angle)
            var i = 0
            while (i < n) { var wr = 1.0; var wi = 0.0
                for (k in 0 until len / 2) { val uR = re[i + k]; val uI = im[i + k]; val vR = re[i + k + len / 2] * wr - im[i + k + len / 2] * wi; val vI = re[i + k + len / 2] * wi + im[i + k + len / 2] * wr
                    re[i + k] = uR + vR; im[i + k] = uI + vI; re[i + k + len / 2] = uR - vR; im[i + k + len / 2] = uI - vI
                    val nextWr = wr * wLenR - wi * wLenI; wi = wr * wLenI + wi * wLenR; wr = nextWr
                }; i += len
            }; len = len shl 1
        }
    }
}
