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
    val CHOICES = listOf(0, 24, 48, 72) // hours; 0 = delete at once
    private const val LONGEST = 28_000L // ms, see RecorderService
    private lateinit var dir: File
    val hours: Int get() = Store.prefs.getInt("keepAudio", 48)

    fun init(c: Context) {
        dir = File(c.filesDir, "audio").apply { mkdirs() }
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
        val old = (clips(dir) + clips(Store.failed)).filter { Store.startOf(it) + ms(it) <= now - hours * 3_600_000L }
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

    // Playing one line. The sound is only ever unlocked in memory.
    private var track: AudioTrack? = null
    @Synchronized fun stop() { track?.let { try { it.pause(); it.release() } catch (_: IllegalStateException) {} }; track = null }
    @Synchronized fun play(x: Line): Boolean {
        stop()
        val f = shelf().find(x) ?: return false
        val all = try { Store.readClip(f) } catch (e: Exception) { Log.w("DayNotes", "clip cannot be played", e); return false }
        val from = ((x.time - Store.startOf(f)) * Store.RATE / 1000).toInt().coerceIn(0, all.size); val to = (from + x.durMs * Store.RATE / 1000).toInt().coerceIn(from, all.size)
        if (to == from) return false
        // Quiet voices are made louder, up to eight times
        val gain = (0.8f / (from until to).maxOf { kotlin.math.abs(all[it]) }.coerceAtLeast(0.001f)).coerceIn(1f, 8f)
        val pcm = ShortArray(to - from) { (all[from + it] * gain * 32767).toInt().coerceIn(-32768, 32767).toShort() }
        track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(Store.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().apply { write(pcm, 0, pcm.size); play() }
        return true
    }
}

class PurgeJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean { thread { try { Audio.purge() } finally { jobFinished(p, false) } }; return true }
    override fun onStopJob(p: JobParameters) = false
}
