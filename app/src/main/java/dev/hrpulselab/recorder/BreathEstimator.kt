package dev.hrpulselab.recorder

import kotlin.math.abs
import kotlin.math.max

data class BreathEstimates(
    val rsaPeakBrpm: Double? = null,
    val zeroCrossBrpm: Double? = null,
    val autoCorrBrpm: Double? = null
)

/**
 * Pure Kotlin helper for:
 *  1) Relative rubber-cord stretch (ΔR around a slow auto-adjusting baseline) —
 *     strictly ignores raw Ohm magnitude and open-circuit spikes (>50k or <100).
 *  2) Three independent Polar H10 R-R/ECG-derived breathing rate estimators (4..40 BRPM):
 *       - rsaPeakBrpm   : RSA peak-to-peak count
 *       - zeroCrossBrpm : detrended R-R upward zero crossings
 *       - autoCorrBrpm  : dominant autocorrelation lag (1.5..15.0 s)
 */
class BreathEstimator {
    private val lock = Any()

    // Relative stretch wave (~15 s at 10 Hz = 150 points)
    private var fastEma: Double? = null
    private var baseEma: Double? = null
    private var lastWavePushMs: Long = 0L
    private val relWave = ArrayDeque<Double>(180)

    // Rolling R-R buffer: (wallMs, rrMs) over last 45 s
    private val rrHistory = ArrayDeque<Pair<Long, Double>>(128)

    fun reset() = synchronized(lock) {
        fastEma = null
        baseEma = null
        lastWavePushMs = 0L
        relWave.clear()
        rrHistory.clear()
    }

    fun onPicoRaw(values: DoubleArray, nowWallMs: Long) = synchronized(lock) {
        for (v in values) {
            // Ignore open-circuit or shorted glitches so baseline never jumps
            if (v < 100.0 || v > 50000.0 || !v.isFinite()) continue
            val f = fastEma
            val b = baseEma
            if (f == null || b == null) {
                fastEma = v
                baseEma = v
            } else {
                // Fast smooth (~0.5 Hz) vs very slow auto-baseline (~0.025 Hz)
                fastEma = 0.08 * v + 0.92 * f
                baseEma = 0.0025 * v + 0.9975 * b
            }
        }
        val f = fastEma ?: return@synchronized
        val b = baseEma ?: return@synchronized
        // Downsample relative curve to ~10 Hz (every 100 ms)
        if (nowWallMs - lastWavePushMs >= 95L) {
            lastWavePushMs = nowWallMs
            val rel = f - b
            if (relWave.size >= 150) relWave.removeFirst()
            relWave.addLast(rel)
        }
    }

    fun getRelativeWave(): List<Double> = synchronized(lock) {
        relWave.toList()
    }

    fun onRrIntervals(rrs: List<Double>, nowWallMs: Long) = synchronized(lock) {
        if (rrs.isEmpty()) return@synchronized
        var t = nowWallMs
        for (i in rrs.indices.reversed()) {
            val rr = rrs[i]
            if (rr in 300.0..2000.0) {
                rrHistory.addLast(t to rr)
            }
            t -= rr.toLong()
        }
        // Keep sorted loosely and prune > 45 s old
        val cutoff = nowWallMs - 45_000L
        while (rrHistory.isNotEmpty() && rrHistory.first().first < cutoff) {
            rrHistory.removeFirst()
        }
    }

    fun estimateFromRr(nowWallMs: Long): BreathEstimates = synchronized(lock) {
        val cutoff = nowWallMs - 45_000L
        while (rrHistory.isNotEmpty() && rrHistory.first().first < cutoff) {
            rrHistory.removeFirst()
        }
        if (rrHistory.size < 12) return@synchronized BreathEstimates()

        val pts = rrHistory.toList()
        val t0 = pts.first().first
        val tEnd = pts.last().first
        val spanSec = (tEnd - t0) / 1000.0
        if (spanSec < 12.0) return@synchronized BreathEstimates()

        // Resample to uniform 2 Hz grid using linear interpolation
        val dtMs = 500.0
        val n = ((tEnd - t0) / dtMs).toInt() + 1
        if (n < 24) return@synchronized BreathEstimates()
        val grid = DoubleArray(n)
        var j = 0
        for (i in 0 until n) {
            val tg = t0 + i * dtMs
            while (j + 1 < pts.size && pts[j + 1].first < tg) j++
            if (j + 1 >= pts.size) {
                grid[i] = pts.last().second
            } else {
                val (ta, ra) = pts[j]
                val (tb, rb) = pts[j + 1]
                val frac = if (tb > ta) ((tg - ta) / (tb - ta)).coerceIn(0.0, 1.0) else 0.0
                grid[i] = ra + frac * (rb - ra)
            }
        }

        // Detrend with mean and smooth lightly (3-point moving avg)
        val mean = grid.average()
        val dt = DoubleArray(n) { grid[it] - mean }
        val sm = DoubleArray(n) { i ->
            val a = dt[max(0, i - 1)]
            val b = dt[i]
            val c = dt[if (i + 1 < n) i + 1 else i]
            (a + 2.0 * b + c) / 4.0
        }

        val maxAbs = sm.maxOfOrNull { abs(it) } ?: 0.0
        if (maxAbs < 8.0) return@synchronized BreathEstimates()

        // 1. RSA Peak-to-Peak BRPM (minimum peak distance 1.5 s = 3 samples, prominence >= 20% max)
        val peakThresh = max(8.0, maxAbs * 0.20)
        val peaks = mutableListOf<Int>()
        for (i in 1 until n - 1) {
            if (sm[i] > sm[i - 1] && sm[i] >= sm[i + 1] && sm[i] >= peakThresh) {
                if (peaks.isEmpty() || (i - peaks.last()) >= 3) {
                    peaks.add(i)
                } else if (sm[i] > sm[peaks.last()]) {
                    peaks[peaks.lastIndex] = i
                }
            }
        }
        val rsaPeak = if (peaks.size >= 2) {
            val avgPeriodSec = ((peaks.last() - peaks.first()) * 0.5) / (peaks.size - 1)
            val brpm = 60.0 / avgPeriodSec
            if (brpm in 4.0..40.0) brpm else null
        } else null

        // 2. Zero-Crossing BRPM (upward crossings of 0 with slight hysteresis)
        val zcThresh = max(4.0, maxAbs * 0.12)
        var armed = sm[0] < -zcThresh
        val crossings = mutableListOf<Int>()
        for (i in 1 until n) {
            if (sm[i] < -zcThresh) {
                armed = true
            } else if (armed && sm[i] >= zcThresh) {
                crossings.add(i)
                armed = false
            }
        }
        val zeroCross = if (crossings.size >= 2) {
            val avgPeriodSec = ((crossings.last() - crossings.first()) * 0.5) / (crossings.size - 1)
            val brpm = 60.0 / avgPeriodSec
            if (brpm in 4.0..40.0) brpm else null
        } else null

        // 3. Autocorrelation dominant lag (1.5 s .. 15.0 s -> lags 3 .. 30 at 2 Hz)
        val minLag = 3
        val maxLag = minOf(30, n / 2)
        var bestLag = -1
        var bestCorr = 0.0
        val norm0 = sm.sumOf { it * it }
        if (norm0 > 1.0 && maxLag >= minLag) {
            for (lag in minLag..maxLag) {
                var num = 0.0
                for (i in 0 until (n - lag)) {
                    num += sm[i] * sm[i + lag]
                }
                val corr = num / norm0
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = lag
                }
            }
        }
        val autoCorr = if (bestLag in minLag..maxLag && bestCorr >= 0.20) {
            val brpm = 60.0 / (bestLag * 0.5)
            if (brpm in 4.0..40.0) brpm else null
        } else null

        BreathEstimates(rsaPeak, zeroCross, autoCorr)
    }
}
