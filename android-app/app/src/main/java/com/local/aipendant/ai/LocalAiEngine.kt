package com.local.aipendant.ai

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

data class TranscriptLine(
    val startSec: Float,
    val endSec: Float,
    val speakerId: String,
    val text: String,
    val isOverlap: Boolean = false
)

data class MeetingAnalysis(
    val wavName: String,
    val task: String,
    val language: String,
    val speakerLabels: Map<String, String>,
    val lines: List<TranscriptLine>
)

/**
 * 100% On-Device Diarization + Whisper Transcription/Translation Engine (sherpa-onnx v2.0.4).
 *
 * Key quality fixes for Hinglish/Hindi on mobile INT8 Whisper:
 *   1. Explicit language lock ("hi", "en", or "auto") — prevents short clips from being
 *      misclassified as Japanese/Urdu/Arabic.
 *   2. Gentle per-clip peak normalization + silence gate (RMS >= 0.008) — fixes quiet-mic
 *      hallucinations.
 *   3. Proper tailPaddings (1000 ms) so boundary tokens don't turn into random CJK characters.
 *   4. Repetition-loop & wrong-script cleanup guard.
 */
class LocalAiEngine(private val context: Context) {

    fun modelsDir(): File {
        val internal = File(context.filesDir, "models")
        if (internal.exists()) return internal
        return File(context.getExternalFilesDir(null), "models")
    }

    fun modelsReady(): Boolean {
        val d = modelsDir()
        return listOf(
            "small-encoder.int8.onnx",
            "small-decoder.int8.onnx",
            "small-tokens.txt",
            "pyannote-seg.onnx",
            "speaker-embed.onnx"
        ).all { File(d, it).exists() }
    }

    fun missingModels(): List<String> {
        val d = modelsDir()
        return listOf(
            "small-encoder.int8.onnx",
            "small-decoder.int8.onnx",
            "small-tokens.txt",
            "pyannote-seg.onnx",
            "speaker-embed.onnx"
        ).filter { !File(d, it).exists() }
    }

    fun analyze(
        wavFile: File,
        task: String = "translate",
        language: String = "hi",
        numSpeakersHint: Int = -1,
        onProgress: (String) -> Unit
    ): MeetingAnalysis {
        require(modelsReady()) { "Missing models in ${modelsDir().absolutePath}: ${missingModels()}" }
        val d = modelsDir()

        onProgress("Reading audio...")
        val samples = readWavPcm16Mono(wavFile)
        val durationSec = samples.size / 16000f
        if (samples.size < 4000) {
            return MeetingAnalysis(wavFile.name, task, language, emptyMap(), emptyList())
        }

        // Gentle global normalization helps pyannote & WeSpeaker on soft pendant audio
        val normAudio = normalizeClip(samples, targetPeak = 0.75f, maxGain = 6.0f)

        // Step 1: Global offline speaker diarization
        onProgress("Detecting speakers across %.1fs...".format(durationSec))
        val sdConfig = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                    model = File(d, "pyannote-seg.onnx").absolutePath,
                    windowShiftRatio = 0.1f
                ),
                numThreads = 4,
                debug = false,
                provider = "cpu"
            ),
            embedding = SpeakerEmbeddingExtractorConfig(
                model = File(d, "speaker-embed.onnx").absolutePath,
                numThreads = 4,
                debug = false,
                provider = "cpu"
            ),
            clustering = FastClusteringConfig(
                numClusters = if (numSpeakersHint > 0) numSpeakersHint else -1,
                threshold = 0.55f,
                computeConfidence = false
            ),
            minDurationOn = 0.5f,
            minDurationOff = 0.5f
        )

        val diarizer = OfflineSpeakerDiarization(assetManager = null, config = sdConfig)
        val rawSegments = try {
            diarizer.process(normAudio)
        } finally {
            diarizer.release()
        }

        data class Turn(val start: Float, val end: Float, val rawSpeaker: Int, val isOverlap: Boolean = false)
        val turnsRaw = if (rawSegments.isNotEmpty()) {
            rawSegments.sortedBy { it.start }.map { Turn(it.start, it.end, it.speaker) }
        } else {
            listOf(Turn(0f, durationSec, 0))
        }

        // Flag overlaps and measure how heavily each turn is drowned out by another louder speaker
        val flagged = turnsRaw.map { t ->
            val myDur = (t.end - t.start).coerceAtLeast(0.01f)
            var overlappedSec = 0f
            for (o in turnsRaw) {
                if (o === t || o.rawSpeaker == t.rawSpeaker) continue
                val ov = (minOf(t.end, o.end) - maxOf(t.start, o.start)).coerceAtLeast(0f)
                overlappedSec += ov
            }
            val isOv = overlappedSec >= 0.20f
            t.copy(isOverlap = isOv)
        }

        // Merge consecutive turns from same speaker (gives Whisper more context = far fewer wrong-language guesses!)
        val mergedTurns = mutableListOf<Turn>()
        for (t in flagged) {
            val prev = mergedTurns.lastOrNull()
            if (prev != null && prev.rawSpeaker == t.rawSpeaker && (t.start - prev.end) < 1.2f && (t.end - prev.start) <= 26.0f) {
                mergedTurns[mergedTurns.lastIndex] = Turn(prev.start, t.end, prev.rawSpeaker, prev.isOverlap || t.isOverlap)
            } else {
                var cur = t.start
                while (cur < t.end) {
                    val stop = minOf(cur + 26.0f, t.end)
                    if (stop - cur >= 0.9f) { // skip <0.9s sighs/tails that cause Whisper hallucinations
                        mergedTurns.add(Turn(cur, stop, t.rawSpeaker, t.isOverlap))
                    }
                    cur = stop
                }
            }
        }

        // Compute per-turn RMS so heavily overlapped quieter turns can be marked [crosstalk]
        // instead of duplicating the louder speaker's words into the quieter speaker's bubble
        val turnRms = mergedTurns.map { t ->
            val s0 = (t.start * 16000).toInt().coerceIn(0, normAudio.size)
            val s1 = (t.end * 16000).toInt().coerceIn(s0, normAudio.size)
            if (s1 > s0) computeRms(normAudio.copyOfRange(s0, s1)) else 0f
        }
        val skipBleed = BooleanArray(mergedTurns.size) { i ->
            val t = mergedTurns[i]
            val dur = (t.end - t.start).coerceAtLeast(0.01f)
            var coveredByLouder = 0f
            for (j in mergedTurns.indices) {
                if (i == j || mergedTurns[j].rawSpeaker == t.rawSpeaker) continue
                val ov = (minOf(t.end, mergedTurns[j].end) - maxOf(t.start, mergedTurns[j].start)).coerceAtLeast(0f)
                if (ov > 0f && turnRms[j] > turnRms[i] * 1.15f) {
                    coveredByLouder += ov
                }
            }
            (coveredByLouder / dur) >= 0.50f
        }

        // Deterministic mapping by first appearance -> Speaker 1, Speaker 2, Speaker 3...
        val rawToId = LinkedHashMap<Int, String>()
        val labels = LinkedHashMap<String, String>()
        for (t in mergedTurns) {
            if (!rawToId.containsKey(t.rawSpeaker)) {
                val n = rawToId.size + 1
                val id = "spk_%02d".format(n)
                rawToId[t.rawSpeaker] = id
                labels[id] = "Speaker $n"
            }
        }

        // Step 2: Whisper INT8 (default: transcribe in Hindi -> auto-converted to Roman Hinglish A-Z)
        val isHinglish = (task == "transcribe" && language == "hinglish")
        val whisperLang = if (isHinglish) "hi" else language
        val langLabel = when (language) {
            "hinglish" -> "Hinglish (A-Z)"
            "hi" -> "Hindi"
            "en" -> "English"
            else -> "Auto"
        }
        val modeLabel = if (task == "translate") "$langLabel → English" else "Transcribe ($langLabel)"
        onProgress("Loading Whisper ($modeLabel)...")

        val recConfig = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(d, "small-encoder.int8.onnx").absolutePath,
                    decoder = File(d, "small-decoder.int8.onnx").absolutePath,
                    language = whisperLang,
                    task = task,
                    tailPaddings = 1000 // prevents end-of-clip garbage tokens
                ),
                tokens = File(d, "small-tokens.txt").absolutePath,
                numThreads = 4,
                debug = false,
                provider = "cpu"
            )
        )

        val recognizer = OfflineRecognizer(assetManager = null, config = recConfig)
        val lines = mutableListOf<TranscriptLine>()
        try {
            mergedTurns.forEachIndexed { idx, turn ->
                onProgress("Processing ${idx + 1}/${mergedTurns.size} ($modeLabel)...")
                if (skipBleed[idx]) {
                    lines.add(
                        TranscriptLine(
                            startSec = turn.start,
                            endSec = turn.end,
                            speakerId = rawToId[turn.rawSpeaker] ?: "spk_01",
                            text = "[crosstalk — overlapping louder speaker; tap Play to hear]",
                            isOverlap = true
                        )
                    )
                    return@forEachIndexed
                }
                val startSample = ((turn.start - 0.12f).coerceAtLeast(0f) * 16000).toInt().coerceIn(0, normAudio.size)
                val endSample = ((turn.end + 0.12f).coerceAtMost(durationSec) * 16000).toInt().coerceIn(startSample, normAudio.size)
                if (endSample - startSample < 12800) return@forEachIndexed

                val rawClip = normAudio.copyOfRange(startSample, endSample)
                if (computeRms(rawClip) < 0.015f) return@forEachIndexed // skip near-silence
                val clip = normalizeClip(rawClip, targetPeak = 0.78f, maxGain = 4.0f)

                val stream = recognizer.createStream()
                try {
                    stream.acceptWaveform(clip, 16000)
                    recognizer.decode(stream)
                    val rawText = recognizer.getResult(stream).text.trim()
                    val cleaned = cleanHallucinations(rawText, task, whisperLang)
                    val finalText = if (isHinglish) HinglishTransliterator.toHinglish(cleaned) else cleaned
                    if (finalText.isNotEmpty()) {
                        lines.add(
                            TranscriptLine(
                                startSec = turn.start,
                                endSec = turn.end,
                                speakerId = rawToId[turn.rawSpeaker] ?: "spk_01",
                                text = finalText,
                                isOverlap = turn.isOverlap
                            )
                        )
                    }
                } finally {
                    stream.release()
                }
            }
        } finally {
            recognizer.release()
        }

        val analysis = MeetingAnalysis(wavFile.name, task, language, labels, lines)
        saveAnalysis(wavFile, analysis)
        return analysis
    }

    /**
     * Removes Whisper repetition loops (e.g. "तो तो तो तो..." / "आप आप आप...")
     * and drops obvious wrong-script hallucinations (e.g. CJK/Arabic when Hindi/English is locked).
     */
    private fun cleanHallucinations(text: String, task: String, language: String): String {
        var t = text.trim()
        if (t.isEmpty()) return ""

        // Strip Whisper non-speech sound tags like "(Mumbling)", "[Music]", "(sigh)", "(laughing)"
        t = t.replace(Regex("^\\s*[(\\[](?:mumbling|music|laughter|laughing|sigh|sighs|cough|coughs|silence|blank_audio|applause|inaudible|noise|groan|breathing)[)\\]]\\s*$", RegexOption.IGNORE_CASE), "")
        t = t.replace(Regex("[(\\[](?:mumbling|music|laughter|sigh|cough|blank_audio|applause|inaudible)[)\\]]", RegexOption.IGNORE_CASE), "").trim()
        if (t.isEmpty()) return ""

        // Drop classic Whisper YouTube/outro hallucinations
        val low = t.lowercase()
        if (low in setOf("thank you for watching.", "thank you for watching", "thanks for watching.", "subscribe")) {
            return ""
        }

        // If locked to Translate->EN or Hindi or English, reject stray CJK / Hangul / Arabic/Urdu script hallucinations
        if (task == "translate" || language == "hi" || language == "en") {
            val badChars = t.count { c ->
                val block = Character.UnicodeBlock.of(c)
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                    block == Character.UnicodeBlock.HIRAGANA ||
                    block == Character.UnicodeBlock.KATAKANA ||
                    block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
                    block == Character.UnicodeBlock.ARABIC ||
                    block == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A ||
                    block == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B ||
                    block == Character.UnicodeBlock.THAI ||
                    block == Character.UnicodeBlock.CYRILLIC
            }
            if (badChars > 0 && badChars.toFloat() / t.length > 0.25f) {
                return ""
            }
        }

        // Collapse 3+ consecutive identical words (classic Whisper INT8 loop)
        val words = t.split(Regex("\\s+"))
        val out = mutableListOf<String>()
        var repeatCount = 0
        for (w in words) {
            if (out.isNotEmpty() && w.equals(out.last(), ignoreCase = true)) {
                repeatCount++
                if (repeatCount >= 2) continue
            } else {
                repeatCount = 0
            }
            out.add(w)
        }
        val joined = out.joinToString(" ").trim()
        // If almost the entire output was a single repeated token, discard
        if (words.size >= 5 && out.size <= 2) return ""
        return joined
    }

    private fun computeRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) sumSq += s * s
        return sqrt(sumSq / samples.size).toFloat()
    }

    private fun normalizeClip(samples: FloatArray, targetPeak: Float, maxGain: Float): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        if (peak < 1e-4f) return samples
        val gain = (targetPeak / peak).coerceIn(0.5f, maxGain)
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-1f, 1f) }
    }

    fun analysisFileFor(wavFile: File): File =
        File(wavFile.parentFile, wavFile.nameWithoutExtension + ".json")

    fun saveAnalysis(wavFile: File, analysis: MeetingAnalysis) {
        val obj = JSONObject().apply {
            put("wavName", analysis.wavName)
            put("task", analysis.task)
            put("language", analysis.language)
            val spk = JSONObject()
            analysis.speakerLabels.forEach { (k, v) -> spk.put(k, v) }
            put("speakerLabels", spk)
            val arr = JSONArray()
            analysis.lines.forEach { line ->
                arr.put(JSONObject().apply {
                    put("startSec", line.startSec.toDouble())
                    put("endSec", line.endSec.toDouble())
                    put("speakerId", line.speakerId)
                    put("text", line.text)
                    put("isOverlap", line.isOverlap)
                })
            }
            put("lines", arr)
        }
        analysisFileFor(wavFile).writeText(obj.toString(2))
    }

    fun loadAnalysis(wavFile: File): MeetingAnalysis? {
        val f = analysisFileFor(wavFile)
        if (!f.exists()) return null
        return try {
            val obj = JSONObject(f.readText())
            val spkObj = obj.getJSONObject("speakerLabels")
            val labels = LinkedHashMap<String, String>()
            spkObj.keys().forEach { k -> labels[k] = spkObj.getString(k) }
            val arr = obj.getJSONArray("lines")
            val lines = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TranscriptLine(
                    startSec = o.getDouble("startSec").toFloat(),
                    endSec = o.getDouble("endSec").toFloat(),
                    speakerId = o.getString("speakerId"),
                    text = o.getString("text"),
                    isOverlap = o.optBoolean("isOverlap", false)
                )
            }
            MeetingAnalysis(
                obj.getString("wavName"),
                obj.optString("task", "translate"),
                obj.optString("language", "hi"),
                labels,
                lines
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun readWavPcm16Mono(file: File): FloatArray {
        val bytes = FileInputStream(file).use { it.readBytes() }
        if (bytes.size <= 44) return FloatArray(0)
        var offset = 44
        for (i in 12 until minOf(bytes.size - 8, 256)) {
            if (bytes[i] == 'd'.code.toByte() && bytes[i + 1] == 'a'.code.toByte() &&
                bytes[i + 2] == 't'.code.toByte() && bytes[i + 3] == 'a'.code.toByte()
            ) {
                offset = i + 8
                break
            }
        }
        val numSamples = (bytes.size - offset) / 2
        val bb = ByteBuffer.wrap(bytes, offset, numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(numSamples) { bb.short / 32768.0f }
    }
}
