package dev.kurucan.vision

import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Low-frequency process/GPU telemetry. Poll from a worker thread, never from the GL thread. */
class PerformanceMonitor {
    @Volatile var cpuPercent: Int? = null
        private set
    @Volatile var gpuPercent: Int? = null
        private set
    @Volatile var gpuStatus: String = "warming"
        private set
    @Volatile var gpuIntervalMs: Long? = null
        private set

    private var lastCpuMs = 0L
    private var lastWallMs = 0L
    private var lastGpu: GpuSample? = null

    private data class GpuSample(val busy: Long, val total: Long, val wallMs: Long)
    private data class GpuRead(val counters: Pair<Long, Long>?, val status: String)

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

        // Qualcomm KGSL exposes cumulative GPU busy/total microseconds on many Adreno devices.
        val read = readGpuBusy()
        val counters = read.counters
        if (counters == null) {
            gpuPercent = null
            gpuIntervalMs = null
            gpuStatus = read.status
            // Do not calculate a later percentage across a gap in readable samples.
            lastGpu = null
            return
        }

        val previous = lastGpu
        lastGpu = GpuSample(counters.first, counters.second, wall)
        if (previous == null) {
            gpuPercent = null
            gpuIntervalMs = null
            gpuStatus = "warming"
            return
        }

        val interval = wall - previous.wallMs
        val busyDelta = counters.first - previous.busy
        val totalDelta = counters.second - previous.total
        gpuIntervalMs = interval.takeIf { it > 0L }
        if (interval <= 0L || busyDelta < 0L || totalDelta <= 0L || busyDelta > totalDelta) {
            gpuPercent = null
            gpuStatus = "reset"
            return
        }

        gpuPercent = (busyDelta * 100L / totalDelta).toInt().coerceIn(0, 100)
        gpuStatus = "ok"
    }

    private fun readGpuBusy(): GpuRead {
        val paths = arrayOf(
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/devices/platform/kgsl-3d0.0/kgsl/kgsl-3d0/gpubusy",
        )
        var sawDenied = false
        var sawReadError = false
        var sawInvalid = false
        for (path in paths) {
            val raw = try {
                File(path).readText().trim()
            } catch (_: SecurityException) {
                sawDenied = true
                continue
            } catch (_: FileNotFoundException) {
                continue
            } catch (_: IOException) {
                sawReadError = true
                continue
            } catch (_: Exception) {
                sawReadError = true
                continue
            }

            val fields = raw.split(Regex("\\s+"))
            if (fields.size < 2) {
                sawInvalid = true
                continue
            }
            val busy = fields[0].toLongOrNull()
            val total = fields[1].toLongOrNull()
            if (busy == null || total == null || busy < 0L || total < 0L) {
                sawInvalid = true
                continue
            }
            return GpuRead(busy to total, "ok")
        }
        val status = when {
            sawDenied -> "denied"
            sawReadError -> "read err"
            sawInvalid -> "bad data"
            else -> "missing"
        }
        return GpuRead(null, status)
    }
}
