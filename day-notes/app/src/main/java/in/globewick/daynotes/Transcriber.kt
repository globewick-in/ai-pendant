package `in`.globewick.daynotes

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import kotlin.concurrent.thread

/** Turns queued clips into text, oldest first, then hands the audio to [Audio], which keeps it for as long as the user chose. */
object Transcriber {
    private var rec: OfflineRecognizer? = null
    private var loadedKey = ""
    private var started = false
    /** Set while the summary model needs the memory; clips wait in the queue. */
    @Volatile var hold = false

    @Synchronized fun start(c: Context) {
        if (started) return
        started = true
        thread(name = "transcriber") { loop(c.applicationContext) }
    }

    private fun unload() { rec?.release(); rec = null; loadedKey = "" }

    private fun recognizer(model: String): OfflineRecognizer {
        val key = "$model|${Store.threads}"
        rec?.let { if (key == loadedKey) return it }
        unload()
        State.engine = "Loading $model"
        val d = File(Store.models, model)
        val tokens = File(d, "tokens.txt").path
        val mc = if (File(d, "model.onnx").exists()) OfflineModelConfig( // IndicConformer
            nemo = OfflineNemoEncDecCtcModelConfig(model = File(d, "model.onnx").path), tokens = tokens, numThreads = Store.threads)
        else OfflineModelConfig( // Hinglish Whisper; "en" makes it write Hinglish in English letters
            whisper = OfflineWhisperModelConfig(
                encoder = File(d, "encoder.onnx").path, decoder = File(d, "decoder.onnx").path,
                language = "en", task = "transcribe", tailPaddings = 1000),
            tokens = tokens, numThreads = Store.threads, modelType = "whisper")
        val r = OfflineRecognizer(null, OfflineRecognizerConfig(modelConfig = mc))
        rec = r; loadedKey = key
        return r
    }

    private fun loop(c: Context) {
        val wl = c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daynotes:asr")
        var idleSince = SystemClock.elapsedRealtime(); var purged = 0L
        while (true) {
            var f: File? = null
            try {
                if (purged == 0L || SystemClock.elapsedRealtime() - purged > 600_000) { purged = SystemClock.elapsedRealtime(); Audio.purge() }
                if (hold) { if (rec != null) unload(); Thread.sleep(300); continue }
                f = Store.pending().firstOrNull()
                val model = Store.model
                val wait = when {
                    f == null -> "Up to date"
                    model == null -> "No speech model installed"
                    else -> null
                }
                if (wait != null) {
                    State.engine = wait
                    if (rec != null && SystemClock.elapsedRealtime() - idleSince > 300_000) unload()
                    Thread.sleep(700); continue
                }
                wl.acquire(600_000)
                val tries = Store.attemptsOf(f!!)
                if (tries >= 2) { f.renameTo(File(Store.failed, f.name)); continue }
                // Count the attempt first, so a clip that crashes the engine cannot loop forever
                val cur = File(Store.queue, "${Store.startOf(f)}_${tries + 1}.clip")
                if (!f.renameTo(cur)) { Thread.sleep(1000); continue }
                f = cur
                val r = recognizer(model!!)
                State.engine = "Transcribing"
                val pcm = Store.readClip(cur)
                val t0 = SystemClock.elapsedRealtime()
                val lines = Voice.split(pcm).mapNotNull { pc ->
                    val s = r.createStream()
                    val part = if (pc.from == 0 && pc.to == pcm.size) pcm else pcm.copyOfRange(pc.from, pc.to)
                    val text = try { s.setOption("max_tokens_per_second", "25"); s.acceptWaveform(part, Store.RATE); r.decode(s); r.getResult(s).text.trim() } finally { s.release() }
                    // Whisper writes things like [Music] or (silence) for non-speech
                    if (text.any { it.isLetterOrDigit() } && !Regex("^[\\[(].*[\\])]$").matches(text))
                        Line(Store.startOf(cur) + pc.from * 1000L / Store.RATE, part.size * 1000L / Store.RATE, text, pc.who) else null
                }
                val took = (SystemClock.elapsedRealtime() - t0) / 1000f
                Log.i("DayNotes", "model=$model dur=%.2f took=%.2f who=${lines.joinToString("") { it.who }}".format(pcm.size / Store.RATE.toFloat(), took))
                lines.forEach { Store.append(it) }
                if (lines.isEmpty()) cur.delete() else Audio.keep(cur)
                idleSince = SystemClock.elapsedRealtime()
            } catch (e: Throwable) {
                Log.e("DayNotes", "transcribe failed", e)
                State.engine = "Error: ${e.message}"
                Thread.sleep(3000)
            } finally { if (wl.isHeld) wl.release() }
        }
    }
}
