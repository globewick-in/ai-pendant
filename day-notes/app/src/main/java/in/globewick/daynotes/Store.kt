package `in`.globewick.daynotes

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Line(val time: Long, val durMs: Long, val text: String, val who: String = "") {
    val name get() = when (who) { "m" -> "Me"; "" -> ""; else -> "Others" }
}

/** Everything on disk: queued speech clips, one transcript file per day, settings. */
object Store {
    const val RATE = 16000
    lateinit var queue: File; lateinit var failed: File; lateinit var days: File; lateinit var models: File; lateinit var notes: File
    lateinit var prefs: SharedPreferences

    fun init(c: Context) {
        queue = File(c.filesDir, "queue").apply { mkdirs() }
        failed = File(c.filesDir, "failed").apply { mkdirs() }
        days = File(c.filesDir, "days").apply { mkdirs() }
        models = File(c.filesDir, "models").apply { mkdirs() }
        notes = File(c.filesDir, "notes").apply { mkdirs() }
        prefs = c.getSharedPreferences("s", 0)
        for (d in listOf(queue, days, notes)) d.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
        for (n in listOf("prompt.txt", "llm.log", "bp.txt", "bs.json")) File(c.cacheDir, n).delete() // left by older versions
        encryptOld(c.filesDir)
    }

    /** Versions before 0.4 stored plain files. Runs before anything else touches them. */
    private fun encryptOld(root: File) {
        fun move(from: File, to: File, b: () -> ByteArray) { if (!to.exists()) Vault.save(to, b()); from.delete() }
        for (d in listOf(queue, failed)) d.listFiles { f -> f.name.endsWith(".wav") }?.forEach { f ->
            move(f, File(d, f.nameWithoutExtension + ".clip")) { Vault.seal(f.readBytes().let { it.copyOfRange(44, it.size) }, "clip:${startOf(f)}") } }
        days.listFiles { f -> f.name.endsWith(".tsv") }?.forEach { f ->
            move(f, File(days, f.nameWithoutExtension + ".day")) { f.readLines().filter { it.isNotBlank() }.joinToString("") { sealLine(f.nameWithoutExtension, it) }.toByteArray() } }
        notes.listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
            move(f, File(notes, f.nameWithoutExtension + ".sum")) { Vault.seal(f.readBytes(), "notes:${f.nameWithoutExtension}") } }
        File(root, "voiceprint.txt").let { f -> if (f.exists()) move(f, File(root, "voiceprint.bin")) { Vault.seal(f.readBytes(), "voice") } }
    }

    // One encrypted line per spoken line, so adding to a day never rewrites it. The newline in front keeps a half-written line apart.
    private fun sealLine(day: String, t: String) = "\n" + Base64.encodeToString(Vault.seal(t.toByteArray(), "day:$day"), Base64.NO_WRAP) + "\n"

    fun dayKey(t: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(t))

    /** Name is <start ms>_<attempts>.clip; 16-bit samples, encrypted. */
    fun enqueue(startMs: Long, s: FloatArray) {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in s) b.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        Vault.save(File(queue, "${startMs}_0.clip"), Vault.seal(b.array(), "clip:$startMs"))
    }

    // When recording was on, for sound that arrives later: whatever was said while paused or stopped is dropped
    /** Record by itself whenever the wireless mic is there. Pause and Stop turn it off, recording turns it on again. */
    var auto: Boolean get() = prefs.getBoolean("auto", true); set(v) { prefs.edit().putBoolean("auto", v).apply() }
    /** Take noise out when a recording is played. What is stored stays as it was. */
    var cleanSound: Boolean get() = prefs.getBoolean("clean", true); set(v) { prefs.edit().putBoolean("clean", v).apply() }
    /** Moments at which the user ended one recording and the next began. */
    @Synchronized fun cut(t: Long) { prefs.edit().putString("cuts", (cuts().filter { it > t - 4 * 86_400_000L } + t).joinToString(";")).apply(); State.version++ }
    fun cuts() = (prefs.getString("cuts", "") ?: "").split(';').mapNotNull { it.toLongOrNull() }
    @Synchronized fun recordingFrom(t: Long) { spans(spans().filter { it.second > t - 86_400_000 } + (t to Long.MAX_VALUE)) }
    @Synchronized fun recordingUntil(t: Long) { spans(spans().map { if (it.second == Long.MAX_VALUE) it.first to t else it }) }
    @Synchronized fun wasRecording(t: Long) = spans().any { t in it.first..it.second }
    private fun spans() = (prefs.getString("spans", "") ?: "").split(';').filter { it.isNotEmpty() }.map { it.split('-').let { p -> p[0].toLong() to p[1].toLong() } }
    private fun spans(l: List<Pair<Long, Long>>) { prefs.edit().putString("spans", l.joinToString(";") { "${it.first}-${it.second}" }).apply() }

    fun readClip(f: File): FloatArray {
        val sb = ByteBuffer.wrap(Vault.open(f.readBytes(), "clip:${startOf(f)}")).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(sb.remaining()) { sb.get(it) / 32768f }
    }

    fun pending(): List<File> = queue.listFiles { f -> f.name.endsWith(".clip") }?.sortedBy { startOf(it) } ?: emptyList()
    fun startOf(f: File) = f.name.substringBefore('_').toLongOrNull() ?: 0L
    fun attemptsOf(f: File) = f.nameWithoutExtension.substringAfter('_').toIntOrNull() ?: 0

    @Synchronized fun append(l: Line) {
        val clean = l.text.replace(Regex("[\\t\\r\\n]+"), " ").trim()
        RandomAccessFile(File(days, dayKey(l.time) + ".day"), "rw").use {
            it.seek(it.length()); it.write(sealLine(dayKey(l.time), "${l.time}\t${l.durMs}\t$clean\t${l.who}").toByteArray()); it.fd.sync()
        }
        State.version++
    }

    @Synchronized fun read(day: String): List<Line> {
        val f = File(days, "$day.day")
        if (!f.exists()) return emptyList()
        return f.readLines().filter { it.isNotEmpty() }.mapNotNull { e ->
            val p = (try { String(Vault.open(Base64.decode(e, Base64.NO_WRAP), "day:$day")) } catch (_: Exception) { return@mapNotNull null }).split('\t', limit = 4)
            val t = p[0].toLongOrNull()
            if (p.size >= 3 && t != null) Line(t, p[1].toLongOrNull() ?: 0, p[2], p.getOrElse(3) { "" }) else null
        }.sortedBy { it.time }
    }

    /** Bookmarked moments, one encrypted line each. */
    @Synchronized fun mark(t: Long) {
        val day = dayKey(t)
        File(days, "$day.marks").appendText("\n" + Base64.encodeToString(Vault.seal("$t".toByteArray(), "marks:$day"), Base64.NO_WRAP) + "\n")
        State.version++
    }
    @Synchronized fun marks(day: String): List<Long> = File(days, "$day.marks").takeIf { it.exists() }?.readLines()?.filter { it.isNotEmpty() }
        ?.mapNotNull { try { String(Vault.open(Base64.decode(it, Base64.NO_WRAP), "marks:$day")).toLong() } catch (_: Exception) { null } }?.sorted() ?: emptyList()

    fun allDays(): List<String> = days.listFiles { f -> f.name.endsWith(".day") }?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()
    fun search(q: String): List<Line> = allDays().reversed().flatMap { read(it) }.filter { it.text.contains(q, true) }.take(300)
    @Synchronized fun deleteDay(day: String) { File(days, "$day.day").delete(); File(days, "$day.marks").delete(); Audio.deleteDay(day); Notes.remove(day) }

    fun modelNames(): List<String> = models.listFiles { f -> f.isDirectory && f.name != "English" && File(f, "tokens.txt").exists() }?.map { it.name }?.sorted() ?: emptyList()
    val hasEnglish: Boolean get() = File(models, "English/tokens.txt").exists()
    val model: String? get() = modelNames().let { n -> prefs.getString("model", null)?.takeIf { it in n } ?: n.find { it == "Fast" } ?: n.firstOrNull() }
    val keepScreenOn: Boolean get() = prefs.getBoolean("screen", false)
    val llmThreads: Int get() = prefs.getInt("llmThreads", 2)
    val threads: Int get() = prefs.getInt("threads", 4)
}
