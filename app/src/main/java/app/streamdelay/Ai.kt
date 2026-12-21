package app.streamdelay

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Three event curves at [ENV_HZ] (whistle, cheering/applause, crowd) and whether each has real activity. */
class AiCurves(val channels: Array<DoubleArray>, val live: BooleanArray, val raw: Array<DoubleArray>)

/**
 * Runs the YAMNet sound classifier (TensorFlow Lite) on 16 kHz audio and turns its scores
 * into event curves. Commentary is classified as speech and simply does not appear in the
 * curves, so only stadium events (referee whistle, cheering, crowd) are compared.
 * If the model files are missing, [available] is false and the app uses frequency analysis only.
 */
class SoundAi(context: Context) {
    private var interp: Interpreter? = null
    private var win = 15600
    private var outCount = 521
    private var groups: Array<IntArray> = emptyArray()

    val available: Boolean get() = interp != null

    init {
        try {
            val lines = context.assets.open("yamnet_class_map.csv").bufferedReader().readLines()
            val names = ArrayList<String>()
            for (l in lines) {
                val p = l.split(",", limit = 3)
                if (p.size == 3 && p[0].trim().toIntOrNull() != null) names.add(p[2].trim().trim('"'))
            }
            val bytes = context.assets.open("yamnet.tflite").use { it.readBytes() }
            val bb = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            bb.put(bytes)
            bb.rewind()
            val ip = Interpreter(bb)
            win = ip.getInputTensor(0).numElements()
            outCount = ip.getOutputTensor(0).numElements()
            if (outCount != names.size) {
                ip.close()
                throw IllegalStateException("label count mismatch")
            }
            fun idx(vararg w: String): IntArray =
                names.indices.filter { i -> w.any { x -> names[i].equals(x, ignoreCase = true) } }.toIntArray()
            groups = arrayOf(
                idx("Whistle", "Air horn, truck horn"),
                idx("Cheering", "Applause", "Clapping", "Shout", "Yell", "Whoop"),
                idx("Crowd", "Hubbub, speech noise, speech babble", "Chatter")
            )
            if (groups.all { it.isEmpty() }) {
                ip.close()
                throw IllegalStateException("no classes")
            }
            interp = ip
        } catch (e: Throwable) {
            interp = null
        }
    }

    /** [pcm] is mono audio at 16 kHz. Returns null when the model is unavailable or audio is too short/silent. */
    fun analyze(pcm: FloatArray): AiCurves? {
        val ip = interp ?: return null
        val n = pcm.size
        if (n < win + 16000) return null
        var sq = 0.0
        for (v in pcm) sq += v.toDouble() * v
        val rms = sqrt(sq / n)
        if (rms < 1e-6) return null
        val gain = min(0.1 / rms, 40.0).toFloat()

        val hop = 2400 // 0.15 s
        val frames = (n - win) / hop + 1
        val input = ByteBuffer.allocateDirect(win * 4).order(ByteOrder.nativeOrder())
        val output = ByteBuffer.allocateDirect(outCount * 4).order(ByteOrder.nativeOrder())
        val scores = Array(3) { DoubleArray(frames) }
        for (f in 0 until frames) {
            val start = f * hop
            input.clear()
            for (i in 0 until win) input.putFloat((pcm[start + i] * gain).coerceIn(-1f, 1f))
            input.rewind()
            output.clear()
            ip.run(input, output)
            output.rewind()
            val fb = output.asFloatBuffer()
            for (g in 0..2) {
                var m = 0.0
                for (c in groups[g]) m = max(m, fb.get(c).toDouble())
                scores[g][f] = m
            }
        }

        // Interpolate frame scores to the 100 Hz timeline used by the rest of the app.
        val len = n * ENV_HZ / 16000
        val c0 = (win / 2) * ENV_HZ / 16000.0
        val step = hop * ENV_HZ / 16000.0
        val channels = Array(3) { DoubleArray(len) }
        val live = BooleanArray(3)
        val raw = Array(3) { DoubleArray(0) }
        for (g in 0..2) {
            for (t in 0 until len) {
                val fpos = ((t - c0) / step).coerceIn(0.0, (frames - 1).toDouble())
                val i0 = fpos.toInt()
                val i1 = min(frames - 1, i0 + 1)
                val fr = fpos - i0
                channels[g][t] = scores[g][i0] * (1 - fr) + scores[g][i1] * fr
            }
            raw[g] = channels[g].copyOf()
            var sum = 0.0
            for (v in channels[g]) sum += v
            val mean = sum / max(1, len)
            var s2 = 0.0
            for (v in channels[g]) s2 += (v - mean) * (v - mean)
            val sd = sqrt(s2 / max(1, len))
            live[g] = sd >= 0.03
            for (t in 0 until len) channels[g][t] = if (live[g]) (channels[g][t] - mean) / sd else 0.0
        }
        return AiCurves(channels, live, raw)
    }
}
