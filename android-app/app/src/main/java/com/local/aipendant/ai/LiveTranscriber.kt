package com.local.aipendant.ai

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.local.aipendant.speakers.SpeakerRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

data class LiveLine(
    val id: Long,
    val startSec: Float,
    val endSec: Float,
    val speakerId: String,
    val text: String
)

data class LiveUiState(
    val enabled: Boolean = false,
    val status: String = "Off",
    val task: String = "transcribe",
    val language: String = "hinglish",
    val lines: List<LiveLine> = emptyList(),
    val speakerLabels: Map<String, String> = emptyMap(),
    val queuedCount: Int = 0
)

/**
 * Real-time offline transcription/translation + consistent speaker detection (Speaker 1..10).
 *
 * Non-blocking pipeline:
 *   BLE thread -> feed(short[320]) -> energy-gated utterance buffer
 *     (flushes on >= 750 ms pause OR >= 7.5 s max chunk)
 *     -> bounded Channel -> single worker coroutine:
 *        1. Peak-normalize + silence gate
 *        2. WeSpeaker ResNet34-LM embedding -> SpeakerRegistry (consistent Speaker 1..10)
 *        3. Warm Whisper Small INT8 -> clean hallucinations -> emit LiveLine
 */
class LiveTranscriber(private val context: Context) {

    private companion object {
        const val SAMPLE_RATE = 16000
        const val MIN_UTTERANCE_SAMPLES = 16000 * 12 / 10   // 1.2 s
        const val MAX_UTTERANCE_SAMPLES = 16000 * 75 / 10   // 7.5 s (keeps live updates snappy)
        const val SILENCE_FLUSH_MS = 750L
        const val FRAME_MS = 20L
        const val FRAME_SPEECH_RMS = 0.018f
        const val MAX_QUEUE_SIZE = 8
    }

    private data class Utterance(val startSec: Float, val endSec: Float, val samples: FloatArray)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<Utterance>(capacity = MAX_QUEUE_SIZE)

    private val _state = MutableStateFlow(LiveUiState())
    val state: StateFlow<LiveUiState> = _state

    // Audio accumulation state (guarded by bufferLock)
    private val bufferLock = Any()
    private val pcmBuf = FloatArray(MAX_UTTERANCE_SAMPLES + 1600)
    private var bufLen = 0
    private var silenceMs = 0L
    private var utteranceStartSec = 0f
    private var totalSamplesFed = 0L
    private var lineSeq = 1L

    // Models & registry (owned strictly by worker coroutine / modelLock)
    private val modelLock = Any()
    private var recognizer: OfflineRecognizer? = null
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var loadedTask = ""
    private var loadedLanguage = ""
    private var registry = SpeakerRegistry(maxSpeakers = 10, matchThreshold = 0.56f, centroidUpdateThreshold = 0.76f)

    @Volatile
    private var enabled = false

    @Volatile
    private var task = "transcribe"

    @Volatile
    private var language = "hinglish"

    init {
        scope.launch { workerLoop() }
    }

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        synchronized(bufferLock) {
            bufLen = 0
            silenceMs = 0L
        }
        if (!on) {
            _state.value = _state.value.copy(enabled = false, status = "Off", queuedCount = 0)
            scope.launch { releaseModels() }
        } else {
            _state.value = _state.value.copy(enabled = true, status = "Loading offline AI...")
            scope.launch { ensureModelsLoaded() }
        }
    }

    fun setConfig(newTask: String, newLanguage: String) {
        if (task == newTask && language == newLanguage) return
        task = newTask
        language = newLanguage
        _state.value = _state.value.copy(task = newTask, language = newLanguage)
        if (enabled) {
            _state.value = _state.value.copy(status = "Switching mode...")
            scope.launch { ensureModelsLoaded() }
        }
    }

    fun resetSession() {
        synchronized(bufferLock) {
            bufLen = 0
            silenceMs = 0L
            totalSamplesFed = 0L
            utteranceStartSec = 0f
        }
        synchronized(modelLock) {
            registry = SpeakerRegistry(maxSpeakers = 10, matchThreshold = 0.56f, centroidUpdateThreshold = 0.76f)
        }
        _state.value = _state.value.copy(lines = emptyList(), speakerLabels = emptyMap(), queuedCount = 0)
    }

    fun renameSpeaker(speakerId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        synchronized(modelLock) {
            registry.rename(speakerId, clean)
            val labels = registry.allProfiles().associate { it.id to it.label }
            _state.value = _state.value.copy(speakerLabels = labels)
        }
    }

    /**
     * Called from BLE callback for each decoded 20 ms frame (320 PCM16 samples).
     * Never blocks; drops oldest buffer on overflow so BLE reception stays real-time.
     */
    fun feed(pcmSamples: ShortArray) {
        if (!enabled) return
        var emit: Utterance? = null
        synchronized(bufferLock) {
            var sumSq = 0.0
            for (s in pcmSamples) {
                val f = s / 32768.0f
                sumSq += f * f
            }
            val rms = sqrt(sumSq / pcmSamples.size).toFloat()
            val isSpeech = rms >= FRAME_SPEECH_RMS

            if (bufLen == 0) {
                if (!isSpeech) {
                    totalSamplesFed += pcmSamples.size
                    return
                }
                utteranceStartSec = totalSamplesFed / SAMPLE_RATE.toFloat()
                silenceMs = 0L
            }

            val space = pcmBuf.size - bufLen
            val n = minOf(space, pcmSamples.size)
            for (i in 0 until n) {
                pcmBuf[bufLen + i] = pcmSamples[i] / 32768.0f
            }
            bufLen += n
            totalSamplesFed += pcmSamples.size

            if (isSpeech) {
                silenceMs = 0L
            } else {
                silenceMs += FRAME_MS
            }

            val shouldFlushPause = (silenceMs >= SILENCE_FLUSH_MS && bufLen >= MIN_UTTERANCE_SAMPLES)
            val shouldFlushMax = (bufLen >= MAX_UTTERANCE_SAMPLES)
            val dropShortSilence = (silenceMs >= SILENCE_FLUSH_MS && bufLen < MIN_UTTERANCE_SAMPLES)

            if (shouldFlushPause || shouldFlushMax) {
                val copy = pcmBuf.copyOfRange(0, bufLen)
                val endSec = totalSamplesFed / SAMPLE_RATE.toFloat()
                emit = Utterance(utteranceStartSec, endSec, copy)
                bufLen = 0
                silenceMs = 0L
            } else if (dropShortSilence) {
                bufLen = 0
                silenceMs = 0L
            }
        }
        emit?.let { utt ->
            if (queue.trySend(utt).isSuccess) {
                _state.value = _state.value.copy(queuedCount = _state.value.queuedCount + 1)
            }
        }
    }

    fun release() {
        enabled = false
        queue.close()
        releaseModels()
        scope.cancel()
    }

    private fun modelsDir(): File {
        val internal = File(context.filesDir, "models")
        if (internal.exists()) return internal
        return File(context.getExternalFilesDir(null), "models")
    }

    private fun modelsReady(): Boolean {
        val d = modelsDir()
        return listOf(
            "small-encoder.int8.onnx",
            "small-decoder.int8.onnx",
            "small-tokens.txt",
            "speaker-embed.onnx"
        ).all { File(d, it).exists() }
    }

    private fun ensureModelsLoaded(): Boolean {
        synchronized(modelLock) {
            if (!modelsReady()) {
                _state.value = _state.value.copy(status = "Models missing", enabled = false)
                enabled = false
                return false
            }
            val d = modelsDir()
            if (extractor == null) {
                extractor = SpeakerEmbeddingExtractor(
                    assetManager = null,
                    config = SpeakerEmbeddingExtractorConfig(
                        model = File(d, "speaker-embed.onnx").absolutePath,
                        numThreads = 4,
                        debug = false,
                        provider = "cpu"
                    )
                )
            }
            val whisperLang = if (language == "hinglish") "hi" else language
            if (recognizer == null || loadedTask != task || loadedLanguage != whisperLang) {
                recognizer?.release()
                recognizer = OfflineRecognizer(
                    assetManager = null,
                    config = OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            whisper = OfflineWhisperModelConfig(
                                encoder = File(d, "small-encoder.int8.onnx").absolutePath,
                                decoder = File(d, "small-decoder.int8.onnx").absolutePath,
                                language = whisperLang,
                                task = task,
                                tailPaddings = 1000
                            ),
                            tokens = File(d, "small-tokens.txt").absolutePath,
                            numThreads = 4,
                            debug = false,
                            provider = "cpu"
                        )
                    )
                )
                loadedTask = task
                loadedLanguage = whisperLang
            }
            if (enabled) {
                _state.value = _state.value.copy(status = "Listening live")
            }
            return true
        }
    }

    private fun releaseModels() {
        synchronized(modelLock) {
            recognizer?.release()
            recognizer = null
            extractor?.release()
            extractor = null
            loadedTask = ""
            loadedLanguage = ""
        }
    }

    private suspend fun workerLoop() {
        for (utt in queue) {
            _state.value = _state.value.copy(queuedCount = (_state.value.queuedCount - 1).coerceAtLeast(0))
            if (!enabled) continue
            try {
                if (!ensureModelsLoaded()) continue
                val clip = normalizeClip(utt.samples, targetPeak = 0.78f, maxGain = 4.5f)
                if (computeRms(clip) < 0.015f) continue

                _state.value = _state.value.copy(status = "Transcribing live...")

                val (speakerId, labels, text) = synchronized(modelLock) {
                    val rec = recognizer ?: return@synchronized Triple("", emptyMap<String, String>(), "")
                    val ext = extractor ?: return@synchronized Triple("", emptyMap<String, String>(), "")

                    // 1. Speaker embedding -> consistent Speaker 1..10
                    val durMs = ((utt.endSec - utt.startSec) * 1000f).toLong()
                    val embStream = ext.createStream()
                    val emb = try {
                        embStream.acceptWaveform(clip, SAMPLE_RATE)
                        embStream.inputFinished()
                        if (ext.isReady(embStream)) ext.compute(embStream) else null
                    } finally {
                        embStream.release()
                    }
                    val spkId = if (emb != null && emb.isNotEmpty()) {
                        registry.assign(emb, durMs, isOverlap = false)
                    } else {
                        "spk_01"
                    }
                    val lbls = registry.allProfiles().associate { it.id to it.label }

                    // 2. Whisper INT8 decode
                    val stream = rec.createStream()
                    val rawText = try {
                        stream.acceptWaveform(clip, SAMPLE_RATE)
                        rec.decode(stream)
                        rec.getResult(stream).text.trim()
                    } finally {
                        stream.release()
                    }
                    val cleaned = cleanText(rawText, loadedTask, loadedLanguage)
                    val finalText = if (loadedTask == "transcribe" && language == "hinglish") {
                        HinglishTransliterator.toHinglish(cleaned)
                    } else {
                        cleaned
                    }
                    Triple(spkId, lbls, finalText)
                }

                if (text.isNotEmpty()) {
                    val newLine = LiveLine(
                        id = lineSeq++,
                        startSec = utt.startSec,
                        endSec = utt.endSec,
                        speakerId = speakerId,
                        text = text
                    )
                    val cur = _state.value
                    val updated = (cur.lines + newLine).takeLast(100)
                    _state.value = cur.copy(
                        status = if (enabled) "Listening live" else "Off",
                        lines = updated,
                        speakerLabels = labels
                    )
                } else if (enabled) {
                    _state.value = _state.value.copy(status = "Listening live")
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(status = "Live AI error: ${e.message}")
            }
        }
    }

    private fun cleanText(raw: String, tsk: String, lang: String): String {
        var t = raw.trim()
        if (t.isEmpty()) return ""
        t = t.replace(Regex("^\\s*[(\\[](?:mumbling|music|laughter|laughing|sigh|sighs|cough|coughs|silence|blank_audio|applause|inaudible|noise|groan|breathing)[)\\]]\\s*$", RegexOption.IGNORE_CASE), "")
        t = t.replace(Regex("[(\\[](?:mumbling|music|laughter|sigh|cough|blank_audio|applause|inaudible)[)\\]]", RegexOption.IGNORE_CASE), "").trim()
        if (t.isEmpty()) return ""
        val low = t.lowercase()
        if (low in setOf("thank you for watching.", "thank you for watching", "thanks for watching.", "subscribe")) {
            return ""
        }
        if (tsk == "translate" || lang == "hi" || lang == "en") {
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
            if (badChars > 0 && badChars.toFloat() / t.length > 0.25f) return ""
        }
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
        if (words.size >= 5 && out.size <= 2) return ""
        return out.joinToString(" ").trim()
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
}
