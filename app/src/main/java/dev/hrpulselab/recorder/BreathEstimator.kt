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

    // Rolling EDR beat features extracted from 130 Hz raw ECG: (wallMs, qrsAmpUv, rsSlopeUvPerSample)
    private val edrHistory = ArrayDeque<Triple<Long, Double, Double>>(128)
    private var ecgBaseEma: Double? = null
    private var ecgAbsPeakEma: Double = 600.0
    private val ecgWin = ArrayDeque<Int>(48) // last ~370 ms of raw ECG
    private var ecgSampleIdx: Long = 0L
    private var lastRPeakIdx: Long = -1000L

    fun reset() = synchronized(lock) {
        fastEma = null
        baseEma = null
        lastWavePushMs = 0L
        relWave.clear()
        rrHistory.clear()
        edrHistory.clear()
        ecgBaseEma = null
        ecgAbsPeakEma = 600.0
        ecgWin.clear()
        ecgSampleIdx = 0L
        lastRPeakIdx = -1000L
    }

    /**
     * Extract per-beat QRS amplitude and R->S slope from 130 Hz Polar H10 ECG packets
     * (runs in both READY and RECORDING modes for live web-side Charlton EDR estimation).
     */
    fun onEcgBatch(batchUv: IntArray, nowWallMs: Long) = synchronized(lock) {
        if (batchUv.isEmpty()) return@synchronized
        val dtMs = 1000.0 / 130.0
        val winSize = 26 // ~200 ms lookback window centered on candidate R-peak
        val mid = 12     // candidate index inside window (12 samples before/after for Q & S)

        for (i in batchUv.indices) {
            val raw = batchUv[i].toDouble()
            val base = ecgBaseEma
            val hp = if (base == null) {
                ecgBaseEma = raw
                0.0
            } else {
                val nb = 0.02 * raw + 0.98 * base
                ecgBaseEma = nb
                raw - nb
            }

            if (ecgWin.size >= winSize) ecgWin.removeFirst()
            ecgWin.addLast(hp.toInt())
            ecgSampleIdx++

            if (ecgWin.size == winSize) {
                val arr = ecgWin.toIntArray()
                val cand = arr[mid]
                val absCand = abs(cand).toDouble()
                val thresh = max(250.0, ecgAbsPeakEma * 0.45)

                if (absCand >= thresh && (ecgSampleIdx - lastRPeakIdx) >= 39) { // >= 300 ms refractory
                    // Confirm local extremum (handles inverted electrode polarity automatically)
                    val isPos = cand >= 0
                    var isExtremum = true
                    for (k in (mid - 4)..(mid + 4)) {
                        if (k == mid) continue
                        if ((isPos && arr[k] > cand) || (!isPos && arr[k] < cand)) {
                            isExtremum = false
                            break
                        }
                    }
                    if (isExtremum) {
                        lastRPeakIdx = ecgSampleIdx
                        ecgAbsPeakEma = 0.85 * ecgAbsPeakEma + 0.15 * absCand

                        // Find Q (before peak) and S (after peak) within +/- 10 samples (~77 ms)
                        var qVal = cand
                        var sVal = cand
                        var sIdx = mid
                        for (k in (mid - 10) until mid) {
                            if (isPos && arr[k] < qVal) qVal = arr[k]
                            if (!isPos && arr[k] > qVal) qVal = arr[k]
                        }
                        for (k in (mid + 1)..(mid + 10)) {
                            if (isPos && arr[k] < sVal) { sVal = arr[k]; sIdx = k }
                            if (!isPos && arr[k] > sVal) { sVal = arr[k]; sIdx = k }
                        }

                        val qrsAmp = abs(cand - sVal).toDouble().coerceAtLeast(abs(cand - qVal).toDouble())
                        val ds = max(1, sIdx - mid)
                        val rsSlope = abs(cand - sVal).toDouble() / ds.toDouble()

                        val offsetSamples = (batchUv.size - 1 - i) + (winSize - 1 - mid)
                        val beatWallMs = nowWallMs - (offsetSamples * dtMs).toLong()
                        edrHistory.addLast(Triple(beatWallMs, qrsAmp, rsSlope))
                    }
                }
            }
        }
        val cutoff = nowWallMs - 45_000L
        while (edrHistory.isNotEmpty() && edrHistory.first().first < cutoff) {
            edrHistory.removeFirst()
        }
    }

    fun getEdrHistory(nowWallMs: Long = System.currentTimeMillis()): List<Triple<Long, Double, Double>> = synchronized(lock) {
        val cutoff = nowWallMs - 45_000L
        while (edrHistory.isNotEmpty() && edrHistory.first().first < cutoff) {
            edrHistory.removeFirst()
        }
        edrHistory.toList()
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

    fun getRrHistory(nowWallMs: Long = System.currentTimeMillis()): List<Pair<Long, Double>> = synchronized(lock) {
        val cutoff = nowWallMs - 45_000L
        while (rrHistory.isNotEmpty() && rrHistory.first().first < cutoff) {
            rrHistory.removeFirst()
        }
        rrHistory.toList()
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

        // Remove slow HR drift with a centered ~12s moving-average high-pass (25 samples @ 2 Hz)
        val hpWin = 12 // +/- 6 s
        val dt = DoubleArray(n) { i ->
            val lo = max(0, i - hpWin)
            val hi = minOf(n - 1, i + hpWin)
            var sum = 0.0
            for (k in lo..hi) sum += grid[k]
            grid[i] - sum / (hi - lo + 1)
        }
        // Smooth lightly (5-point triangular filter) to suppress single-beat jitter
        val sm = DoubleArray(n) { i ->
            val a = dt[max(0, i - 2)]
            val b = dt[max(0, i - 1)]
            val c = dt[i]
            val d = dt[minOf(n - 1, i + 1)]
            val e = dt[minOf(n - 1, i + 2)]
            (a + 2.0 * b + 3.0 * c + 2.0 * d + e) / 9.0
        }

        val maxAbs = sm.maxOfOrNull { abs(it) } ?: 0.0
        if (maxAbs < 6.0) return@synchronized BreathEstimates()

        // 1. RSA Peak-to-Peak BRPM (min peak distance 1.5 s = 3 samples, >= 18% max)
        val peakThresh = max(6.0, maxAbs * 0.18)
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
        val zcThresh = max(3.0, maxAbs * 0.10)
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

        // 3. Autocorrelation: find strongest LOCAL MAXIMUM lag (1.5..15.0 s -> lags 3..30 @ 2 Hz)
        // Never pick the monotonically falling slope at minLag (which previously pinned to 40.0).
        val minLag = 3
        val maxLag = minOf(30, n / 2)
        val norm0 = sm.sumOf { it * it }
        var bestLag = -1
        var bestCorr = 0.0
        if (norm0 > 1.0 && maxLag > minLag + 1) {
            val corrArr = DoubleArray(maxLag + 1)
            for (lag in 1..maxLag) {
                var num = 0.0
                for (i in 0 until (n - lag)) {
                    num += sm[i] * sm[i + lag]
                }
                corrArr[lag] = num / (norm0 * ((n - lag).toDouble() / n.toDouble()))
            }
            var seenDip = false
            for (lag in minLag until maxLag) {
                if (corrArr[lag] <= 0.0 || corrArr[lag] < corrArr[lag - 1]) seenDip = true
                if (seenDip && corrArr[lag] > corrArr[lag - 1] && corrArr[lag] >= corrArr[lag + 1]) {
                    if (corrArr[lag] > bestCorr) {
                        bestCorr = corrArr[lag]
                        bestLag = lag
                    }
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
