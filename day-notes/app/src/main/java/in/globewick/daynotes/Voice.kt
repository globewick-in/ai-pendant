package `in`.globewick.daynotes

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** One stretch of a clip spoken by one side. who: "m" me, "o" others, "" no voiceprint yet. */
class Piece(val from: Int, val to: Int, val who: String)

/** Tells the owner's voice from everyone else's. Only the owner's voiceprint is ever saved. */
object Voice {
    const val NEED = 20 // seconds of speech to learn from
    private const val WIN = 24000; private const val HOP = 8000
    // How alike a clip and the voiceprint must be to count as "me". Chosen on phone and clip-on mic recordings, not yet tuned for the XIAO mic.
    private const val ME = 0.38f; private const val ME_SHORT = 0.35f
    private var ex: SpeakerEmbeddingExtractor? = null
    @Volatile private var me: List<FloatArray> = emptyList() // one voiceprint per mic it was taught on
    @Volatile var stop = false

    private val file get() = File(Store.models.parentFile, "voiceprint.bin")
    fun load() { me = try { file.takeIf { it.exists() }?.let { String(Vault.open(it.readBytes(), "voice")) }?.lines()?.map { l -> l.split(' ').map { it.toFloat() }.toFloatArray() } ?: emptyList() } catch (_: Exception) { emptyList() } }
    val known: Boolean get() = me.isNotEmpty()
    val available: Boolean get() = File(Store.models, "voice.onnx").exists()
    fun forget() { file.delete(); me = emptyList(); State.version++ }

    @Synchronized private fun embed(a: FloatArray): FloatArray {
        val x = ex ?: SpeakerEmbeddingExtractor(null, SpeakerEmbeddingExtractorConfig(File(Store.models, "voice.onnx").path, 2, false, "cpu")).also { ex = it }
        val s = x.createStream()
        try { s.acceptWaveform(a, Store.RATE); s.inputFinished(); return unit(x.compute(s)) } finally { s.release() }
    }
    private fun unit(v: FloatArray): FloatArray { val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat(); return FloatArray(v.size) { v[it] / n } }
    private fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }

    private fun match(v: FloatArray) = me.maxOf { dot(v, it) }
    /** Always one or the other: "m" me, "o" others. Short clips carry less of a voice, so they pass a little lower. */
    private fun label(score: Float, samples: Int) = if (score >= (if (samples < Store.RATE * 3 / 2) ME_SHORT else ME)) "m" else "o"

    /** Labels a clip, cutting it where the speaker clearly changes. */
    fun split(a: FloatArray): List<Piece> {
        if (!known || !available) return listOf(Piece(0, a.size, ""))
        val cuts = mutableListOf(0)
        if (a.size >= 48000) {
            val v = FloatArray((a.size - WIN) / HOP + 1) { match(embed(a.copyOfRange(it * HOP, it * HOP + WIN))) }
            for (i in 1 until v.size) {
                if ((v[i] >= 0.40f) == (v[i - 1] >= 0.40f)) continue
                val left = v.slice(maxOf(0, i - 3) until i).average(); val right = v.slice(i until minOf(v.size, i + 3)).average()
                if (abs(left - right) <= 0.2) continue
                val cut = quietest(a, ((2 * i - 1) * HOP + WIN) / 2)
                if (cut - cuts.last() >= 12800 && a.size - cut >= 12800) cuts += cut
            }
        }
        cuts += a.size
        val out = mutableListOf<Piece>()
        for (k in 0 until cuts.size - 1) {
            val n = cuts[k + 1] - cuts[k]
            val who = label(match(embed(a.copyOfRange(cuts[k], cuts[k + 1]))), n)
            val prev = out.lastOrNull()
            if (prev != null && prev.who == who) out[out.size - 1] = Piece(prev.from, cuts[k + 1], who) else out += Piece(cuts[k], cuts[k + 1], who)
        }
        return out
    }

    /** The quietest 100 ms within 0.6 s of a point, so words are not cut in half. */
    private fun quietest(a: FloatArray, mid: Int): Int {
        val w = 1600; var best = mid; var low = Float.MAX_VALUE
        var i = maxOf(0, mid - 9600)
        while (i + w <= minOf(a.size, mid + 9600)) { var e = 0f; for (k in i until i + w) e += a[k] * a[k]; if (e < low) { low = e; best = i + w / 2 }; i += 320 }
        return best
    }

    /** Listens until it has enough speech. Returns an error message, or null when learned. The audio is never saved. */
    @SuppressLint("MissingPermission")
    fun learn(progress: (Float) -> Unit): String? {
        stop = false
        val parts = mutableListOf<FloatArray>(); var got = 0
        var ar: AudioRecord? = null; var vad: Vad? = null
        try {
            vad = Vad(null, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = File(Store.models, "silero_vad.onnx").path,
                threshold = 0.5f, minSilenceDuration = 0.3f, minSpeechDuration = 0.3f, windowSize = 512, maxSpeechDuration = 5f), sampleRate = Store.RATE, numThreads = 1))
            val wireless = BoardMic.begin() && BoardMic.waitLive(8000)
            if (!wireless) { BoardMic.end()
            ar = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Store.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Store.RATE * 4)
            if (ar.state != AudioRecord.STATE_INITIALIZED) return "The microphone is not available."
            ar.startRecording() }
            val buf = ShortArray(512); val began = System.currentTimeMillis()
            while (got < NEED * Store.RATE) {
                if (stop) return ""
                if (System.currentTimeMillis() - began > 120_000) return "I did not hear enough speech. Check the mic and try again."
                var n = 0
                if (wireless) { if (!BoardMic.read(buf)) { if (!BoardMic.live) return "The wireless mic stopped."; continue } }
                else while (n < 512) { val k = ar!!.read(buf, n, 512 - n); if (k <= 0) return "The microphone stopped."; n += k }
                vad.acceptWaveform(FloatArray(512) { buf[it] / 32768f })
                while (!vad.empty()) { val s = vad.front().samples; vad.pop(); parts += s; got += s.size }
                progress((got.toFloat() / (NEED * Store.RATE)).coerceAtMost(1f))
            }
        } catch (e: Exception) { return "Something went wrong: ${e.message}" }
        finally { BoardMic.end(); try { ar?.stop() } catch (_: Exception) {}; ar?.release(); vad?.release() }
        return save(parts)
    }

    fun save(parts: List<FloatArray>): String? {
        val all = FloatArray(parts.sumOf { it.size }); var o = 0
        for (p in parts) { p.copyInto(all, o); o += p.size }
        val whole = embed(all)
        // Every stretch should sound like the same person
        val odd = all.toList().chunked(Store.RATE * 4).filter { it.size >= Store.RATE * 2 }.count { dot(embed(it.toFloatArray()), whole) < 0.5f }
        if (odd > 0) return "That did not sound like one clear voice. Try again somewhere quiet, with only you talking."
        try { Vault.save(file, Vault.seal((me + whole).joinToString("\n") { it.joinToString(" ") }.toByteArray(), "voice")) } catch (_: Exception) { return "Could not save your voiceprint." }
        me = me + whole; State.version++
        return null
    }
}
