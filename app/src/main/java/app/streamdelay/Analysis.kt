package app.streamdelay

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

fun movingAverage(e: DoubleArray, w: Int): DoubleArray {
    val prefix = DoubleArray(e.size + 1)
    for (i in e.indices) prefix[i + 1] = prefix[i] + e[i]
    return DoubleArray(e.size) { i ->
        val lo = max(0, i - w)
        val hi = min(e.size, i + w + 1)
        (prefix[hi] - prefix[lo]) / max(1, hi - lo)
    }
}

/** One analysis technique: its lag (if any), whether it "votes", and a short explanation. */
class Tech(val name: String, val lag: Double?, val vote: Boolean, val detail: String)

/** status: 0 = no number, 1 = preliminary (one clear event), 2 = confirmed. */
class Decision(val lag: Double?, val status: Int, val reason: String, val diag: String, val confidence: Int = 0)

class Ev(val g: Int, val t: Double, val p: Double)
class EvMatch(val lag: Double, val count: Int, val score: Double, val ambiguity: Double, val maxP: Double)
class GccResult(val lag: Double, val ratio: Double)

val EVENT_NAMES = arrayOf("صفارة", "هتاف", "جمهور")

// ---------------------------------------------------------------------------
// Spectral Flux: STFT magnitude change per frame in three bands (low / speech / high)
// ---------------------------------------------------------------------------

private fun fluxNormalize(x: DoubleArray): DoubleArray {
    val sm = movingAverage(x, 10)
    val base = movingAverage(x, 300)
    val d = DoubleArray(x.size) { sm[it] - base[it] }
    var sum = 0.0
    for (v in d) sum += v
    val mean = sum / max(1, d.size)
    var sq = 0.0
    for (i in d.indices) { d[i] -= mean; sq += d[i] * d[i] }
    val sd = sqrt(sq / max(1, d.size))
    if (sd < 1e-9) return DoubleArray(d.size)
    for (i in d.indices) d[i] /= sd
    return d
}

/** [pcm] is mono 16 kHz. Returns three curves at 100 Hz (0-300 Hz, 300-3500 Hz, 3.5-8 kHz). */
fun spectralFluxBands(pcm: FloatArray): Array<DoubleArray>? {
    val frame = 512
    val hop = 160
    if (pcm.size < frame + hop * 400) return null
    var sq = 0.0
    for (v in pcm) sq += v.toDouble() * v
    val rms = sqrt(sq / pcm.size)
    if (rms < 1e-6) return null
    val gain = min(0.1 / rms, 40.0)
    val frames = (pcm.size - frame) / hop + 1
    val win = DoubleArray(frame) { 0.5 - 0.5 * cos(2.0 * PI * it / (frame - 1)) }
    val re = DoubleArray(frame)
    val im = DoubleArray(frame)
    val prev = DoubleArray(frame / 2 + 1)
    val out = Array(3) { DoubleArray(frames) }
    for (f in 0 until frames) {
        val s = f * hop
        for (i in 0 until frame) { re[i] = pcm[s + i] * gain * win[i]; im[i] = 0.0 }
        fft(re, im, false)
        for (k in 0..frame / 2) {
            val m = ln(1.0 + 50.0 * sqrt(re[k] * re[k] + im[k] * im[k]))
            if (f > 0) {
                val d = m - prev[k]
                if (d > 0) {
                    when {
                        k in 1..9 -> out[0][f] += d
                        k in 10..112 -> out[1][f] += d
                        k >= 113 -> out[2][f] += d
                    }
                }
            }
            prev[k] = m
        }
    }
    return Array(3) { fluxNormalize(out[it]) }
}

// ---------------------------------------------------------------------------
// GCC-PHAT on the raw waveforms (8 kHz, 1-3.9 kHz band: whistles, claps, cheering)
// ---------------------------------------------------------------------------

/** [shift] is the start offset in 100 Hz samples (same convention as the envelopes). */
fun gccPhat(s16: FloatArray, m16: FloatArray, shift: Int, maxLagSec: Double): GccResult? {
    val r = 8000
    val skipS = if (shift > 0) shift * 160 else 0
    val skipM = if (shift < 0) -shift * 160 else 0
    if (skipS >= s16.size - 2 || skipM >= m16.size - 2) return null
    val nA = (s16.size - skipS) / 2
    val nB = (m16.size - skipM) / 2
    val n = min(nA, nB)
    if (n < r * 4) return null
    var size = 1
    while (size < 2 * n) size = size shl 1
    val ar = DoubleArray(size); val ai = DoubleArray(size)
    val br = DoubleArray(size); val bi = DoubleArray(size)
    for (i in 0 until n) {
        ar[i] = ((s16[skipS + 2 * i] + s16[skipS + 2 * i + 1]) / 2f).toDouble()
        br[i] = ((m16[skipM + 2 * i] + m16[skipM + 2 * i + 1]) / 2f).toDouble()
    }
    fft(ar, ai, false)
    fft(br, bi, false)
    for (k in 0 until size) {
        val gr = br[k] * ar[k] + bi[k] * ai[k]
        val gi = bi[k] * ar[k] - br[k] * ai[k]
        val kk = if (k <= size / 2) k else size - k
        val f = kk * r.toDouble() / size
        val w = if (f in 1000.0..3900.0) 1.0 / (sqrt(gr * gr + gi * gi) + 1e-12) else 0.0
        br[k] = gr * w
        bi[k] = gi * w
    }
    fft(br, bi, true)
    val limit = max(1, min((maxLagSec * r).toInt(), n - 2 * r))
    val vals = DoubleArray(2 * limit + 1)
    for (k in -limit..limit) {
        val idx = if (k >= 0) k else size + k
        vals[k + limit] = br[idx] / (n - abs(k))
    }
    var best = 0
    for (i in 1 until vals.size) if (vals[i] > vals[best]) best = i
    var second = Double.NEGATIVE_INFINITY
    val guard = r / 10
    for (i in vals.indices) if (abs(i - best) > guard && vals[i] > second) second = vals[i]
    val ratio = if (second > 1e-18) (vals[best] / second).coerceAtMost(99.0) else 99.0
    return GccResult((best - limit) / r.toDouble(), ratio)
}

// ---------------------------------------------------------------------------
// YAMNet events: whistle / cheering peaks with a confidence, then lag voting
// ---------------------------------------------------------------------------

/** [raw] are the unnormalized class-group probabilities at 100 Hz; [offsetSec] aligns the start times. */
fun detectEvents(raw: Array<DoubleArray>, offsetSec: Double): List<Ev> {
    val out = ArrayList<Ev>()
    for (g in 0..1) {
        val v = movingAverage(raw[g], 5)
        val thr = if (g == 0) 0.30 else 0.40
        val sep = 150
        for (i in v.indices) {
            val x = v[i]
            if (x < thr) continue
            var isMax = true
            val lo = max(0, i - sep)
            val hi = min(v.size - 1, i + sep)
            for (j in lo..hi) {
                if (v[j] > x || (v[j] == x && j < i)) { isMax = false; break }
            }
            if (!isMax) continue
            var j = i
            while (j > 0 && v[j] >= 0.5 * x) j--
            out.add(Ev(g, (j + 1) / 100.0 - offsetSec, x))
        }
    }
    return out.sortedByDescending { it.p }.take(12)
}

private class Cand(val d: Double, val p: Double, val si: Int)

private class Cluster(val count: Int, val score: Double, val lag: Double)

private fun clusterAround(c: List<Cand>, center: Double): Cluster {
    val members = c.filter { abs(it.d - center) <= 0.5 }
    val bySi = HashMap<Int, Double>()
    for (m in members) bySi[m.si] = max(bySi[m.si] ?: 0.0, m.p)
    var wsum = 0.0
    var dsum = 0.0
    for (m in members) { wsum += m.p; dsum += m.p * m.d }
    return Cluster(bySi.size, bySi.values.sum(), if (wsum > 0) dsum / wsum else center)
}

/** Pairs events of the same kind; every pair votes for a delay, and agreeing pairs form a cluster. */
fun matchEvents(s: List<Ev>, m: List<Ev>, maxLag: Double): EvMatch? {
    val c = ArrayList<Cand>()
    for (a in s.indices) for (b in m.indices) {
        if (s[a].g != m[b].g) continue
        val d = m[b].t - s[a].t
        if (abs(d) <= maxLag) c.add(Cand(d, min(s[a].p, m[b].p), a))
    }
    if (c.isEmpty()) return null
    var best: Cluster? = null
    for (x in c) {
        val cl = clusterAround(c, x.d)
        val b = best
        if (b == null || cl.count > b.count || (cl.count == b.count && cl.score > b.score)) best = cl
    }
    val b = best ?: return null
    val others = c.filter { abs(it.d - b.lag) > 1.0 }
    var second = 0.0
    for (x in others) second = max(second, clusterAround(others, x.d).score)
    val maxP = c.filter { abs(it.d - b.lag) <= 0.5 }.maxOfOrNull { it.p } ?: 0.0
    return EvMatch(b.lag, b.count, b.score, if (b.score > 0) second / b.score else 1.0, maxP)
}

// ---------------------------------------------------------------------------
// Decision: several independent techniques must agree before a number is shown
// ---------------------------------------------------------------------------

fun decide(techs: List<Tech>, gcc: GccResult?, diagLines: List<String>): Decision {
    val voters = techs.filter { it.vote && it.lag != null }
    fun members(center: Double, from: List<Tech>) = from.filter { abs(it.lag!! - center) <= 0.5 }
    var best: List<Tech> = emptyList()
    for (t in voters) {
        val m = members(t.lag!!, voters)
        if (m.size > best.size) best = m
    }
    val rest = voters.filter { it !in best }
    var second: List<Tech> = emptyList()
    for (t in rest) {
        val m = members(t.lag!!, rest)
        if (m.size > second.size) second = m
    }

    var lag: Double? = null
    var status = 0
    var conf = 0
    var reason: String
    if (best.isEmpty()) {
        reason = "لا يوجد حدث صوتي مشترك واضح (صفارة أو هتاف) بين البث والتلفزيون."
    } else if (second.size >= best.size) {
        reason = "التقنيات أعطت نتائج متضاربة، لذلك لم يُعرض رقم."
    } else {
        val sorted = best.map { it.lag!! }.sorted()
        var l = sorted[sorted.size / 2]
        var refined = false
        if (gcc != null && gcc.ratio >= 1.3 && abs(gcc.lag - l) <= 0.3) { l = gcc.lag; refined = true }
        lag = l
        // Confidence: grows with the number of agreeing techniques, +5 if GCC-PHAT confirms
        // the exact value, -15 if another group of techniques disagrees.
        conf = when (best.size) { 1 -> 40; 2 -> 70; 3 -> 85; else -> 95 } +
            (if (refined) 5 else 0) - (if (second.isNotEmpty()) 15 else 0)
        conf = conf.coerceIn(0, 99)
        val names = best.joinToString(" + ") { it.name }
        if (best.size >= 2) {
            status = 2
            reason = "اتفاق ${best.size} تقنيات: $names" + if (refined) " (دقة GCC-PHAT)" else ""
        } else {
            status = 1
            reason = "تقنية واحدة فقط: $names" + if (refined) " (دقة GCC-PHAT)" else ""
        }
    }
    val sb = StringBuilder()
    for (t in techs) {
        val lagText = if (t.lag == null) "—" else String.format(java.util.Locale.US, "%+.2f ث", t.lag)
        sb.append(if (t.vote) "✔ " else "✘ ").append(t.name).append(": ").append(lagText).append("\n   ").append(t.detail).append("\n")
    }
    if (gcc != null) {
        sb.append("• GCC-PHAT: ").append(String.format(java.util.Locale.US, "%+.3f ث", gcc.lag))
            .append(" · نسبة القمة ").append(String.format(java.util.Locale.US, "%.2f", gcc.ratio)).append("\n")
    } else {
        sb.append("• GCC-PHAT: غير متاح\n")
    }
    for (l in diagLines) sb.append(l).append("\n")
    if (lag != null) sb.append("\nنسبة الثقة: ").append(conf).append("%")
    sb.append("\nالنتيجة: ").append(reason)
    return Decision(lag, status, reason, sb.toString(), conf)
}
