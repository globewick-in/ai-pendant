package `in`.globewick.daynotes

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Sound the wireless mic kept while it was out of range. It arrives in 120 ms pages (firmware/DayNotesMic/saved.h) next to the live
 * sound, is unpacked here and queued as speech clips with the time it was really said.
 */
object Saved {
    const val INFO = 14; const val PAGE = 244
    private const val PAGE_MS = 120L; private const val FRAME = 120

    private class Stretch(val id: Int, val pages: Int, val start: Long) {
        @Volatile var next = 0
        val q = LinkedBlockingQueue<ByteArray>()
        val worker = thread(name = "saved") { try { unpack(this) } catch (e: Throwable) { Log.e("DayNotes", "saved sound", e) } finally { if (cur === this) cur = null } }
    }
    @Volatile private var cur: Stretch? = null
    private val none = ByteArray(0); private val done = java.util.concurrent.ConcurrentLinkedDeque<Int>()
    @Volatile private var heard = 0L
    /** 0..100 while saved sound is arriving, otherwise -1. */
    val progress: Int get() = cur?.let { if (SystemClock.elapsedRealtime() - heard < 3000) it.next * 100 / it.pages.coerceAtLeast(1) else -1 } ?: -1

    /** Speech from this moment on may still arrive late, so summaries wait for it. */
    val waitFrom: Long get() = cur?.start ?: if (BoardMic.keeping) BoardMic.leftAt else Long.MAX_VALUE

    fun info(b: ByteArray) {
        val x = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        if (x.get().toInt() != 1) return
        val id = x.int; val pages = x.short.toInt() and 0xffff; val from = x.short.toInt() and 0xffff; val age = x.int.toLong() and 0xffffffffL
        heard = SystemClock.elapsedRealtime()
        cur?.let { if (it.id == id) return; it.q.add(none) } // the same one goes on after a broken link
        if (from >= pages || id in done) return
        Log.i("DayNotes", "wireless mic saved ${pages * PAGE_MS / 1000} s, from ${age / 1000} s ago, starting at page $from")
        cur = Stretch(id, pages, System.currentTimeMillis() - age).apply { next = from }
    }

    fun page(b: ByteArray) {
        val s = cur ?: return
        if (b[0] != s.id.toByte()) return
        val n = (b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)
        heard = SystemClock.elapsedRealtime()
        if (n < s.next) return // sent twice after a broken link
        s.next = n + 1; s.q.add(b)
        if (n + 1 >= s.pages) { done.addLast(s.id); if (done.size > 20) done.removeFirst(); s.q.add(none) }
    }

    private fun decoder() = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(16000).putShort(0).put(0)
        fun ns() = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).also { it.flip() }
        head.flip()
        configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 1).apply { setByteBuffer("csd-0", head); setByteBuffer("csd-1", ns()); setByteBuffer("csd-2", ns()) }, null, null, 0)
        start()
    }

    private fun unpack(s: Stretch) {
        val base = s.start
        val vad = Vad(null, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = File(Store.models, "silero_vad.onnx").path, threshold = 0.45f,
            minSilenceDuration = 0.4f, minSpeechDuration = 0.3f, windowSize = 512, maxSpeechDuration = 20f), sampleRate = Store.RATE, numThreads = 1))
        val dec = decoder(); val info = MediaCodec.BufferInfo()
        val clips = Clips(vad) { at, pcm -> val t = base + at * 1000L / Store.RATE; if (Store.wasRecording(t)) Store.enqueue(t, pcm) }
        var rate = 48000; var ch = 1; var fed = 0L; var expect = -1
        var sum = 0f; var k = 0; val win = FloatArray(512); var w = 0
        fun sample(v: Float) { win[w++] = v; if (w == 512) { clips.add(win.copyOf()); w = 0 } }
        fun out(wait: Long): Boolean {
            val i = dec.dequeueOutputBuffer(info, wait)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { rate = dec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT); return true }
            if (i < 0) return false
            val b = dec.getOutputBuffer(i)!!.order(ByteOrder.nativeOrder()); b.position(info.offset); b.limit(info.offset + info.size); val p = b.asShortBuffer()
            val per = rate / Store.RATE // the sound has nothing above 8 kHz, so averaging is enough
            while (p.remaining() >= ch) { sum += p.get() / 32768f; repeat(ch - 1) { p.get() }; if (++k == per) { sample(sum / per); sum = 0f; k = 0 } }
            dec.releaseOutputBuffer(i, false)
            return true
        }
        fun feed(d: ByteArray, off: Int, len: Int, flags: Int = 0) {
            while (true) {
                val i = dec.dequeueInputBuffer(20_000)
                if (i >= 0) { dec.getInputBuffer(i)!!.apply { clear(); put(d, off, len) }; dec.queueInputBuffer(i, 0, len, fed * 60_000, flags); if (len > 0) fed++; break }
                while (out(0)) {}
            }
            while (out(0)) {}
        }
        try {
            while (true) {
                val b = s.q.poll(30, TimeUnit.MINUTES) ?: break
                if (b.isEmpty()) break
                val n = (b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)
                if (expect < 0) { expect = n; clips.skip(n * PAGE_MS * Store.RATE / 1000) }
                while (expect < n && n - expect < 50) { feed(b, 4, FRAME); feed(b, 4, FRAME); expect++ } // a page the mic could not read: keep the clock right
                feed(b, 4, FRAME); feed(b, 4 + FRAME, FRAME); expect = n + 1
            }
            feed(none, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val t = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - t < 5000) { val got = out(50_000); if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break; if (!got && fed == 0L) break }
            if (w > 0) { win.fill(0f, w); clips.add(win.copyOf()) }
        } finally { clips.finish(); vad.release(); try { dec.stop() } catch (_: Exception) {}; dec.release() }
        Log.i("DayNotes", "wireless mic: saved sound unpacked, $fed frames, ${clips.count} clips")
    }
}

/** Cuts speech out of a stream of sound. Clips start a little early, because the detector tends to cut the first word. */
class Clips(private val vad: Vad, private val out: (Long, FloatArray) -> Unit) {
    private val ring = FloatArray(60 * Store.RATE); private var total = 0L; private var lastEnd = 0L; private var before = 0L
    private val pre = Store.RATE * 4 / 10; private val post = Store.RATE * 2 / 10
    var count = 0; private set
    /** Sound that comes before the first sample. */
    fun skip(n: Long) { before = n }
    /** Takes 512 samples. */
    fun add(f: FloatArray) { for (x in f) ring[(total++ % ring.size).toInt()] = x; vad.acceptWaveform(f); drain() }
    fun finish() { vad.flush(); drain() }
    private fun drain() { while (!vad.empty()) {
        val s = vad.front(); vad.pop()
        val from = maxOf(s.start - pre, lastEnd, total - ring.size, 0L); val to = minOf(s.start + s.samples.size + post, total)
        lastEnd = to
        var o = from
        while (o < to) { // the speech model takes at most 30 s at a time
            val e = minOf(o + 28L * Store.RATE, to); val at = o
            if (e - o > Store.RATE / 4) { count++; out(before + o, FloatArray((e - o).toInt()) { ring[((at + it) % ring.size).toInt()] }) }
            o = e
        }
    } }
}
