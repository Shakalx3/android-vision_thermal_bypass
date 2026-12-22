package dev.kurucan.vision

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper

/**
 * Battery-only thermal protection.
 *
 * The app deliberately ignores PowerManager thermal status and CPU/GPU thermal zones:
 * all level transitions are calculated exclusively from ACTION_BATTERY_CHANGED.
 */
class ThermalGuard(private val context: Context, private val onChange: (Level) -> Unit) {
    enum class Level { COOL, WARM, HOT, CRITICAL }

    @Volatile var batteryTemp = 0f; private set
    @Volatile var batteryPercent = -1; private set
    @Volatile var level = Level.COOL; private set

    private var started = false
    private val handler = Handler(Looper.getMainLooper())

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent) = readBattery(i)
    }

    // Re-read Android's latest sticky battery snapshot every 30 seconds as a fallback.
    private val pollBattery = object : Runnable {
        override fun run() {
            if (!started) return
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::readBattery)
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        // ACTION_BATTERY_CHANGED is sticky, so registerReceiver also supplies the current reading.
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::readBattery)
        handler.removeCallbacks(pollBattery)
        handler.postDelayed(pollBattery, POLL_INTERVAL_MS)
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(pollBattery)
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun readBattery(i: Intent) {
        val rawTemperature = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        // Android reports battery temperature in tenths of a degree Celsius.
        batteryTemp = if (rawTemperature > 0) rawTemperature / 10f else 0f
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val levelNow = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        batteryPercent = if (levelNow >= 0) (levelNow * 100 / scale).coerceIn(0, 100) else -1
        evaluate()
    }

    private fun evaluate() {
        val next = classify(batteryTemp, level)
        if (next != level) {
            level = next
            onChange(next)
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 30_000L

        /**
         * Battery temperature thresholds in °C.
         * [current] provides 1.5 °C hysteresis when cooling down.
         */
        fun classify(temp: Float, current: Level): Level {
            fun over(limit: Float, target: Level) =
                temp >= if (current >= target) limit - 1.5f else limit

            return when {
                over(47f, Level.CRITICAL) -> Level.CRITICAL
                over(43f, Level.HOT) -> Level.HOT
                over(39f, Level.WARM) -> Level.WARM
                else -> Level.COOL
            }
        }
    }
}
