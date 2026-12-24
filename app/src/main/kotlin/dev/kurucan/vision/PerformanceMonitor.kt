package dev.kurucan.vision

import android.os.Process
import android.os.SystemClock
import java.io.File

/** Low-frequency process/GPU telemetry. Poll from a worker thread, never from the GL thread. */
class PerformanceMonitor {
    @Volatile var cpuPercent: Int? = null
        private set
    @Volatile var gpuPercent: Int? = null
        private set

    private var lastCpuMs = 0L
    private var lastWallMs = 0L
    private var lastGpu: Pair<Long, Long>? = null

    fun sample() {
        val wall = SystemClock.elapsedRealtime()
        val cpu = Process.getElapsedCpuTime()
        if (lastWallMs != 0L && wall > lastWallMs) {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            cpuPercent = (((cpu - lastCpuMs).coerceAtLeast(0L) * 100.0) /
                ((wall - lastWallMs) * cores)).toInt().coerceIn(0, 100)
        }
        lastCpuMs = cpu
        lastWallMs = wall

        // Qualcomm KGSL reports cumulative GPU busy/total microseconds on many Adreno devices.
        val busy = readGpuBusy() ?: run { gpuPercent = null; return }
        val previous = lastGpu
        if (previous != null) {
            val busyDelta = busy.first - previous.first
            val totalDelta = busy.second - previous.second
            gpuPercent = if (busyDelta >= 0 && totalDelta > 0)
                (busyDelta * 100L / totalDelta).toInt().coerceIn(0, 100) else null
        }
        lastGpu = busy
    }

    private fun readGpuBusy(): Pair<Long, Long>? {
        val paths = arrayOf(
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/devices/platform/kgsl-3d0.0/kgsl/kgsl-3d0/gpubusy",
        )
        for (path in paths) {
            val value = runCatching { File(path).readText().trim().split(Regex("\\s+")) }.getOrNull() ?: continue
            if (value.size >= 2) {
                val busy = value[0].toLongOrNull()
                val total = value[1].toLongOrNull()
                if (busy != null && total != null) return busy to total
            }
        }
        return null
    }
}
