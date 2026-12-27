package `in`.globewick.daynotes

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/** Speech clips kept for a while after they became text, so a line can be checked by ear. Encrypted like everything else, and never leaves the phone. */
object Audio {
    const val ALWAYS = -1
    val CHOICES = listOf(0, 24, 48, 72, ALWAYS) // hours; 0 = delete at once
    private const val LONG = 30 * 60_000L // a new recording begins after this long, even when nobody stops talking
    private const val LONGEST = 28_000L // ms, see RecorderService
    private lateinit var dir: File
    val hours: Int get() = Store.prefs.getInt("keepAudio", ALWAYS)

    fun init(c: Context) {
        dir = File(c.filesDir, "audio").apply { mkdirs() }
        // Version 0.15 did away with the 48 hour limit. Who wants one can choose it again.
        if (!Store.prefs.getBoolean("noLimit", false)) Store.prefs.edit().putBoolean("noLimit", true).apply { if (Store.prefs.getInt("keepAudio", 48) == 48) putInt("keepAudio", ALWAYS) }.commit()
        val js = c.getSystemService(JobScheduler::class.java)
        // Clips must also expire on days the app is never opened
        if (js.getPendingJob(1) == null) js.schedule(JobInfo.Builder(1, ComponentName(c, PurgeJob::class.java)).setPeriodic(3_600_000L).setPersisted(true).build())
    }
    fun choose(h: Int) { Store.prefs.edit().putInt("keepAudio", h).apply(); thread { purge() } }

    /** Takes over a clip that has been turned into text. */
    fun keep(clip: File) {
        if (hours == 0 || !clip.renameTo(File(dir, "${Store.startOf(clip)}_0.clip"))) clip.delete()
        State.version++
    }

    private fun clips(d: File) = d.listFiles { f -> f.name.endsWith(".clip") }?.sortedBy { Store.startOf(it) } ?: emptyList()
    private fun ms(f: File) = (f.length() - 28).coerceAtLeast(0) / 2 * 1000 / Store.RATE // 28 bytes are the encryption's own

    /** Deletes what is past its time, and the oldest clips early when storage runs low. Clips that could never be turned into text expire too. */
    @Synchronized fun purge(now: Long = System.currentTimeMillis()) {
        val old = if (hours == ALWAYS) emptyList() else (clips(dir) + clips(Store.failed)).filter { Store.startOf(it) + ms(it) <= now - hours * 3_600_000L }
        old.forEach { it.delete() }
        var n = old.size
        for (f in clips(dir)) { if (dir.usableSpace > 2_000_000_000L) break; f.delete(); n++ }
        if (n > 0) { Log.i("DayNotes", "deleted $n old clips"); State.version++ }
    }

    /** Also clips that began just before midnight. */
    fun deleteDay(day: String) = (clips(dir) + clips(Store.failed)).filter { Store.dayKey(Store.startOf(it)) == day || Store.dayKey(Store.startOf(it) + ms(it)) == day }.forEach { it.delete() }

    /** The clips there are, to look up many lines quickly. */
    class Shelf(private val l: List<File>) {
        private val starts = LongArray(l.size) { Store.startOf(l[it]) }
        fun find(x: Line): File? {
            val i = starts.binarySearch(x.time).let { if (it >= 0) it else -it - 2 }
            return l.getOrNull(i)?.takeIf { x.time - starts[i] < minOf(ms(it), LONGEST) }
        }
    }
    fun shelf() = Shelf(clips(dir))

    /** What was heard without a break of five minutes. Clips still waiting to become text are included. */
    class Recording(val clips: List<File>, val waiting: Int) {
        val start = Store.startOf(clips.first()); val end = Store.startOf(clips.last()) + ms(clips.last()); val speechMs = clips.sumOf { ms(it) }
    }
    fun recordings(): List<Recording> {
        val queued = Store.pending(); val all = (clips(dir) + clips(Store.failed) + queued).sortedBy { Store.startOf(it) }; val q = queued.map { it.name }.toSet()
        val out = mutableListOf<MutableList<File>>(); var end = 0L; val cuts = Store.cuts()
        for (f in all) { val t = Store.startOf(f); if (out.isEmpty() || t - end > Summarizer.GAP || t - Store.startOf(out.last().first()) > LONG || cuts.any { it > Store.startOf(out.last().last()) && it <= t }) out += mutableListOf(f) else out.last() += f; end = maxOf(end, t + ms(f)) }
        return out.map { l -> Recording(l, l.count { it.name in q }) }.reversed()
    }
    /** Writes a recording to Downloads as an ordinary WAV file, cleaned up or exactly as the mic sent it. That copy is not encrypted. Returns its name, or null. */
    fun save(c: Context, r: Recording, clean: Boolean): String? {
        val name = "Day Notes " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.ENGLISH).format(r.start) + (if (clean) "" else " original") + ".wav"
        val cr = c.contentResolver
        val u = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name); put(android.provider.MediaStore.Downloads.MIME_TYPE, "audio/x-wav"); put(android.provider.MediaStore.Downloads.IS_PENDING, 1) }) ?: return null
        try {
            val files = r.clips.mapNotNull { f -> listOf(f, File(dir, "${Store.startOf(f)}_0.clip")).firstOrNull { it.exists() } }
            val bytes = files.sumOf { (it.length() - 28).coerceAtLeast(0) }.toInt()
            cr.openOutputStream(u)!!.buffered().use { o ->
                o.write(java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                    .putInt(Store.RATE).putInt(Store.RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes).array())
                for (f in files) { val a = Store.readClip(f).let { if (clean) Clean.level(Clean.noise(it)) else it }; val b = java.nio.ByteBuffer.allocate(a.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN); for (x in a) b.putShort((x * 32768).toInt().coerceIn(-32768, 32767).toShort()); o.write(b.array()) }
            }
            cr.update(u, android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.IS_PENDING, 0) }, null, null); return name
        } catch (e: Exception) { Log.w("DayNotes", "could not save a copy", e); cr.delete(u, null, null); return null }
    }

    /** Start of the recording being played or paused, or 0. */
    @Volatile var playing = 0L; private set
    @Volatile var paused = false; private set
    /** Where it is, in ms of speech. */
    @Volatile var pos = 0L; private set
    private var current: Recording? = null
    @Volatile private var session = Any() // a new one ends whatever was playing before
    @Synchronized fun pause() { if (playing != 0L) { paused = true; session = Any() } }
    @Synchronized fun resume() { current?.let { if (playing != 0L) playAll(it, pos) } }
    @Synchronized fun seek(ms: Long) { val r = current ?: return; if (playing == 0L) return; val to = ms.coerceIn(0, r.speechMs); if (paused) pos = to else playAll(r, to) }
    /** Plays everything that was said, one clip after the other. */
    @Synchronized fun playAll(r: Recording, from: Long = 0) {
        stop(); val me = Any(); session = me; current = r; pos = from; paused = false; playing = r.start
        thread(name = "play") {
            val min = AudioTrack.getMinBufferSize(Store.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(Store.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, Store.RATE / 2)).build()
            fun at() = synchronized(this) { if (session === me) pos = minOf(from + t.playbackHeadPosition * 1000L / Store.RATE, r.speechMs) }
            try {
                t.play(); var sent = 0; var skip = from * Store.RATE / 1000
                for (f in r.clips) {
                    // A clip moves from the queue to the shelf once it is text
                    val now = listOf(f, File(dir, "${Store.startOf(f)}_0.clip")).firstOrNull { it.exists() } ?: continue
                    val n = (now.length() - 28).coerceAtLeast(0) / 2
                    if (skip >= n) { skip -= n; continue }
                    val a = try { Clean.forEars(Store.readClip(now)) } catch (_: Exception) { continue }
                    if (a.isEmpty()) continue
                    val pcm = ShortArray(a.size) { (a[it] * 32767).toInt().coerceIn(-32768, 32767).toShort() }
                    var o = skip.toInt(); skip = 0
                    while (o < pcm.size && session === me) { val k = t.write(pcm, o, minOf(2048, pcm.size - o)); if (k <= 0) break; o += k; sent += k; at() }
                    if (session !== me) break
                }
                while (session === me && t.playbackHeadPosition < sent) { at(); Thread.sleep(50) }
            } catch (e: Exception) { Log.w("DayNotes", "playing", e) } finally { t.pause(); t.flush(); t.release(); synchronized(this) { if (session === me) { playing = 0; pos = 0 } } }
        }
    }

    // Playing one line. The sound is only ever unlocked in memory.
    private var track: AudioTrack? = null
    @Synchronized fun stop() { session = Any(); playing = 0; paused = false; pos = 0; track?.let { try { it.pause(); it.release() } catch (_: IllegalStateException) {} }; track = null }
    @Synchronized fun play(x: Line): Boolean {
        stop()
        val f = shelf().find(x) ?: return false
        val all = try { Clean.forEars(Store.readClip(f)) } catch (e: Exception) { Log.w("DayNotes", "clip cannot be played", e); return false }
        val from = ((x.time - Store.startOf(f)) * Store.RATE / 1000).toInt().coerceIn(0, all.size); val to = (from + x.durMs * Store.RATE / 1000).toInt().coerceIn(from, all.size)
        if (to == from) return false
        val pcm = ShortArray(to - from) { (all[from + it] * 32767).toInt().coerceIn(-32768, 32767).toShort() }
        track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(Store.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().apply { write(pcm, 0, pcm.size); play() }
        return true
    }
}

class PurgeJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean { RecorderService.auto(this); thread { try { Audio.purge() } finally { jobFinished(p, false) } }; return true }
    override fun onStopJob(p: JobParameters) = false
}
