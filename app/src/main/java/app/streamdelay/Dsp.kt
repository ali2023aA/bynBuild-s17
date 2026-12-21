package app.streamdelay

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

const val ENV_HZ = 100

/**
 * Builds three envelopes at 100 Hz that target stadium sound (crowd rumble, whistles,
 * cheering) rather than the commentator's voice:
 *  - low  : below ~300 Hz (crowd rumble, drums)
 *  - mid  : ~1.5-4.5 kHz (whistles, cheering)
 *  - high : above ~4.5 kHz (crowd hiss, cheering noise)
 * Commentary is different on the TV and on the radio, so the envelopes are smoothed
 * and only sustained surges (crowd roars, whistles, goals) are kept; see [normalize].
 */
class EnvBuilder(private val sampleRate: Int, private val keepPcm: Boolean = false) {
    private val blockSize = sampleRate / ENV_HZ.toDouble()
    private var pos = 0.0
    private var count = 0
    private var lowSum = 0.0
    private var midSum = 0.0
    private var highSum = 0.0
    private var lowLp = 0.0
    private var midLp = 0.0
    private var hiLp = 0.0
    private var totalSq = 0.0
    private var totalN = 0L
    private val alphaLow = 1.0 - kotlin.math.exp(-2.0 * PI * 300.0 / sampleRate)
    private val alphaMid = 1.0 - kotlin.math.exp(-2.0 * PI * 1500.0 / sampleRate)
    private val alphaHi = 1.0 - kotlin.math.exp(-2.0 * PI * 4500.0 / sampleRate)
    private var low = DoubleArray(4096)
    private var mid = DoubleArray(4096)
    private var high = DoubleArray(4096)
    private var n = 0

    // Optional copy of the audio resampled to 16 kHz (for the sound-classification model).
    private val outBlock = sampleRate / 16000.0
    private var rsPos = 0.0
    private var rsSum = 0.0
    private var rsCnt = 0
    private var pcm = FloatArray(1 shl 16)
    private var pcmN = 0

    @Synchronized fun pcm16(): FloatArray = pcm.copyOf(pcmN)

    var startNs = 0L
        private set

    @Synchronized fun markStart(ns: Long) { if (startNs == 0L) startNs = ns }

    @Synchronized fun feedMono(buf: FloatArray, len: Int) {
        for (i in 0 until len) {
            val x = buf[i].toDouble()
            totalSq += x * x
            totalN++
            if (keepPcm) {
                rsSum += x
                rsCnt++
                rsPos += 1.0
                if (rsPos >= outBlock) {
                    rsPos -= outBlock
                    if (pcmN == pcm.size) pcm = pcm.copyOf(pcm.size * 2)
                    pcm[pcmN++] = (rsSum / rsCnt).toFloat()
                    rsSum = 0.0
                    rsCnt = 0
                }
            }
            lowLp += alphaLow * (x - lowLp)
            midLp += alphaMid * (x - midLp)
            hiLp += alphaHi * (x - hiLp)
            val lo = lowLp
            val mi = hiLp - midLp
            val hi = x - hiLp
            lowSum += lo * lo
            midSum += mi * mi
            highSum += hi * hi
            count++
            pos += 1.0
            if (pos >= blockSize) {
                pos -= blockSize
                push((lowSum / count).pow(0.25), (midSum / count).pow(0.25), (highSum / count).pow(0.25))
                lowSum = 0.0; midSum = 0.0; highSum = 0.0; count = 0
            }
        }
    }

    private fun push(l: Double, m: Double, h: Double) {
        if (n == low.size) { low = low.copyOf(n * 2); mid = mid.copyOf(n * 2); high = high.copyOf(n * 2) }
        low[n] = l; mid[n] = m; high[n] = h; n++
    }

    @Synchronized fun overallRms(): Double = if (totalN == 0L) 0.0 else sqrt(totalSq / totalN)

    /** Frequency fingerprints normalized independently to reduce loudness and EQ differences. */
    @Synchronized fun finishBands(): Array<DoubleArray> = arrayOf(normalize(low.copyOf(n)), normalize(mid.copyOf(n)), normalize(high.copyOf(n)))

    @Synchronized fun finish(): DoubleArray {
        val bands = finishBands()
        val out = DoubleArray(bands[0].size) { i -> (bands[0][i] + bands[1][i] + bands[2][i]) / 3.0 }
        return normalize(out)
    }

    private fun movAvg(e: DoubleArray, w: Int): DoubleArray {
        val prefix = DoubleArray(e.size + 1)
        for (i in e.indices) prefix[i + 1] = prefix[i] + e[i]
        return DoubleArray(e.size) { i ->
            val lo = max(0, i - w); val hi = min(e.size, i + w + 1)
            (prefix[hi] - prefix[lo]) / max(1, hi - lo)
        }
    }

    /**
     * Onset / flux features: instead of the sound level we keep how fast it changes.
     * The envelope is lightly smoothed (removes the syllable rhythm of speech), then the
     * change over +-0.3 s is taken. Sudden rises (goal, whistle, roar) get full weight and
     * drops half weight, so the curve looks alike on both sources even if the language differs.
     */
    private fun normalize(e: DoubleArray): DoubleArray {
        val n = e.size
        val x = movAvg(e, ENV_HZ / 10)
        val h = ENV_HZ * 3 / 10
        val raw = DoubleArray(n)
        for (i in 0 until n) {
            val v = x[min(n - 1, i + h)] - x[max(0, i - h)]
            raw[i] = if (v > 0) v else 0.5 * v
        }
        val d = movAvg(raw, ENV_HZ / 20)
        var sum = 0.0
        for (i in 0 until n) sum += d[i]
        val mean = sum / max(1, n)
        var sq = 0.0
        for (i in 0 until n) { d[i] -= mean; sq += d[i] * d[i] }
        val sd = sqrt(sq / max(1, n)).coerceAtLeast(1e-9)
        for (i in 0 until n) d[i] /= sd
        return d
    }
}

fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
        j = j xor bit
        if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
    }
    var len = 2
    while (len <= n) {
        val ang = 2 * PI / len * (if (inverse) 1 else -1)
        val wr = cos(ang); val wi = sin(ang)
        var i = 0
        while (i < n) {
            var cr = 1.0; var ci = 0.0
            for (k in 0 until len / 2) {
                val a = i + k; val b = i + k + len / 2
                val xr = re[b] * cr - im[b] * ci; val xi = re[b] * ci + im[b] * cr
                re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi
                val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
            }
            i += len
        }
        len = len shl 1
    }
}

class DelayResult(val lag: Double, val rho: Double, val ratio: Double, val bandAgreement: Double = 1.0, val consistency: Double = 1.0)

/** FFT cross-correlation; positive lag means the internet stream occurs before the satellite audio. */
fun estimateDelay(a: DoubleArray, b: DoubleArray, maxLagSec: Double): DelayResult? {
    val n = min(a.size, b.size)
    // Five-second captures must be usable. Keep at least two seconds of overlap
    // so short captures can still estimate a useful delay without accepting
    // extremely weak one-window matches.
    if (n < 3 * ENV_HZ) return null
    var size = 1
    while (size < 2 * n) size = size shl 1
    val ar = DoubleArray(size); val ai = DoubleArray(size)
    val br = DoubleArray(size); val bi = DoubleArray(size)
    for (i in 0 until n) { ar[i] = a[i]; br[i] = b[i] }
    fft(ar, ai, false); fft(br, bi, false)
    val rr = DoubleArray(size); val ri = DoubleArray(size)
    for (k in 0 until size) { rr[k] = br[k] * ar[k] + bi[k] * ai[k]; ri[k] = bi[k] * ar[k] - br[k] * ai[k] }
    fft(rr, ri, true)
    val maxL = (maxLagSec * ENV_HZ).toInt()
    val limit = max(1, min(maxL, n - 2 * ENV_HZ))
    val vals = DoubleArray(2 * limit + 1)
    for (k in -limit..limit) {
        val idx = if (k >= 0) k else size + k
        vals[k + limit] = rr[idx] / size / (n - abs(k))
    }
    var best = 0
    for (i in 1 until vals.size) if (vals[i] > vals[best]) best = i
    var second = Double.NEGATIVE_INFINITY
    val guard = ENV_HZ
    for (i in vals.indices) if (abs(i - best) > guard && vals[i] > second) second = vals[i]
    var delta = 0.0
    if (best > 0 && best < vals.size - 1) {
        val y0 = vals[best - 1]; val y1 = vals[best]; val y2 = vals[best + 1]
        val den = y0 - 2 * y1 + y2
        if (abs(den) > 1e-12) delta = (0.5 * (y0 - y2) / den).coerceIn(-1.0, 1.0)
    }
    val rho = vals[best]
    val ratio = if (second > 1e-9) rho / second else 99.0
    return DelayResult((best - limit + delta) / ENV_HZ, rho, ratio)
}

/** Speech suppression: the mid band (where the commentator's voice lives) counts much less. */
val BAND_WEIGHTS = doubleArrayOf(1.0, 0.35, 1.0)

/** Cross-correlation of two normalized envelopes for lags -limit..limit (index = lag + limit). */
fun correlationCurve(a: DoubleArray, b: DoubleArray, n: Int, limit: Int): DoubleArray {
    var size = 1
    while (size < 2 * n) size = size shl 1
    val ar = DoubleArray(size); val ai = DoubleArray(size)
    val br = DoubleArray(size); val bi = DoubleArray(size)
    for (i in 0 until n) { ar[i] = a[i]; br[i] = b[i] }
    fft(ar, ai, false); fft(br, bi, false)
    val rr = DoubleArray(size); val ri = DoubleArray(size)
    for (k in 0 until size) { rr[k] = br[k] * ar[k] + bi[k] * ai[k]; ri[k] = bi[k] * ar[k] - br[k] * ai[k] }
    fft(rr, ri, true)
    val vals = DoubleArray(2 * limit + 1)
    for (k in -limit..limit) {
        val idx = if (k >= 0) k else size + k
        vals[k + limit] = rr[idx] / size / (n - abs(k))
    }
    return vals
}

/** Weighted correlation of the three bands over samples [i0, i1) at shift k. */
private fun weightedDot(a: Array<DoubleArray>, b: Array<DoubleArray>, i0: Int, i1: Int, k: Int, w: DoubleArray): Double {
    var v = 0.0
    var wsum = 0.0
    for (j in 0..2) {
        val x = a[j]; val y = b[j]
        var d = 0.0
        for (i in i0 until i1) d += x[i] * y[i + k]
        v += w[j] * d
        wsum += w[j]
    }
    return if (wsum <= 0.0) 0.0 else v / (wsum * (i1 - i0))
}

/**
 * Multi-window voting: the overlap is split into three separate time segments. Each one
 * must, on its own, (1) find its best match within +-1.5 s of [k0] at the same delay
 * (+-0.3 s) and (2) correlate positively at [k0]. Returns the fraction of segments that
 * agree; the result is trusted only when all of them do.
 */
fun segmentConsistency(a: Array<DoubleArray>, b: Array<DoubleArray>, k0: Int, n: Int, w: DoubleArray, tolSec: Double): Double {
    val h = (1.5 * ENV_HZ).toInt()
    val lo = max(0, -(k0 - h))
    val hi = min(n, n - (k0 + h))
    if (hi - lo < 3 * ENV_HZ) return 0.0
    val segs = 3
    val len = (hi - lo) / segs
    var good = 0
    for (s in 0 until segs) {
        val i0 = lo + s * len
        val i1 = i0 + len
        var bestK = k0 - h
        var bestV = Double.NEGATIVE_INFINITY
        for (k in (k0 - h)..(k0 + h)) {
            val v = weightedDot(a, b, i0, i1, k, w)
            if (v > bestV) { bestV = v; bestK = k }
        }
        val atK0 = weightedDot(a, b, i0, i1, k0, w)
        if (abs(bestK - k0) <= (tolSec * ENV_HZ).toInt() && atK0 > 0.1) good++
    }
    return good.toDouble() / segs
}

/**
 * Crowd/stadium delay estimate from onset features of three bands (speech band down-weighted).
 * Positive lag means the internet stream occurs before the satellite audio.
 */
fun estimateDelay(
    stream: Array<DoubleArray>,
    satellite: Array<DoubleArray>,
    maxLagSec: Double,
    weights: DoubleArray = BAND_WEIGHTS,
    tolSec: Double = 0.3
): DelayResult? {
    if (stream.size != 3 || satellite.size != 3) return null
    var n = Int.MAX_VALUE
    for (j in 0..2) n = min(n, min(stream[j].size, satellite[j].size))
    if (n < 3 * ENV_HZ) return null
    val limit = max(1, min((maxLagSec * ENV_HZ).toInt(), n - 2 * ENV_HZ))
    val curves = Array(3) { correlationCurve(stream[it], satellite[it], n, limit) }
    val wsum = weights.sum()
    if (wsum <= 0.0) return null
    val vals = DoubleArray(2 * limit + 1) { i ->
        (weights[0] * curves[0][i] + weights[1] * curves[1][i] + weights[2] * curves[2][i]) / wsum
    }
    var best = 0
    for (i in 1 until vals.size) if (vals[i] > vals[best]) best = i
    var second = Double.NEGATIVE_INFINITY
    for (i in vals.indices) if (abs(i - best) > ENV_HZ && vals[i] > second) second = vals[i]
    var delta = 0.0
    if (best > 0 && best < vals.size - 1) {
        val y0 = vals[best - 1]; val y1 = vals[best]; val y2 = vals[best + 1]
        val den = y0 - 2 * y1 + y2
        if (abs(den) > 1e-12) delta = (0.5 * (y0 - y2) / den).coerceIn(-1.0, 1.0)
    }
    val rho = vals[best]
    val ratio = if (second > 1e-9) (rho / second).coerceAtMost(99.0) else 99.0
    val k0 = best - limit
    val consistency = segmentConsistency(stream, satellite, k0, n, weights, tolSec)
    return DelayResult((k0 + delta) / ENV_HZ, rho, ratio, 1.0, consistency)
}
