package `in`.globewick.daynotes

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class Todo(val task: String, var mine: Boolean, val due: String, val quote: String, val time: Long, var done: Boolean = false)
/** Notes on one stretch of a conversation. client: everyone named in it. level: how many times stretches were joined into this one. */
class Talk(val start: Long, val end: Long, val client: String, val title: String, val me: List<String>, val others: List<String>, val todos: List<Todo>, val level: Int = 0)

/** Summaries and to-dos, one JSON file per day. */
object Notes {
    private fun file(day: String) = File(Store.notes, "$day.sum")

    @Synchronized fun read(day: String): List<Talk> = try {
        val f = file(day)
        if (!f.exists()) emptyList() else JSONArray(String(Vault.open(f.readBytes(), "notes:$day"))).objects().map { o ->
            fun list(k: String) = o.optJSONArray(k)?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            Talk(o.getLong("start"), o.getLong("end"), o.getString("client"), o.getString("title"), list("me"), list("others"),
                o.getJSONArray("todos").objects().map { Todo(it.getString("task"), it.getBoolean("mine"), it.getString("due"), it.getString("quote"), it.getLong("time"), it.getBoolean("done")) }, o.optInt("level"))
        }
    } catch (e: Exception) { Log.e("DayNotes", "bad notes file $day", e); emptyList() }

    @Synchronized private fun write(day: String, l: List<Talk>) {
        val a = JSONArray(l.sortedBy { it.start }.map { t ->
            JSONObject().put("start", t.start).put("end", t.end).put("client", t.client).put("title", t.title)
                .put("me", JSONArray(t.me)).put("others", JSONArray(t.others)).put("level", t.level)
                .put("todos", JSONArray(t.todos.map { JSONObject().put("task", it.task).put("mine", it.mine).put("due", it.due).put("quote", it.quote).put("time", it.time).put("done", it.done) }))
        })
        Vault.save(file(day), Vault.seal(a.toString().toByteArray(), "notes:$day"))
        State.version++
    }

    /** Adds a summary, replacing an older one of the same conversation but keeping its ticks. */
    @Synchronized fun put(day: String, t: Talk) {
        val (old, rest) = read(day).partition { it.start <= t.end && it.end >= t.start }
        val ticked = old.flatMap { it.todos }.filter { it.done }.map { it.time to it.task }.toSet()
        t.todos.forEach { if ((it.time to it.task) in ticked) it.done = true }
        write(day, rest + t)
    }

    @Synchronized fun edit(day: String, time: Long, task: String, change: (Todo) -> Unit) {
        val l = read(day)
        l.flatMap { it.todos }.filter { it.time == time && it.task == task }.forEach(change)
        write(day, l)
    }

    /** Names belong to the whole conversation, so they are kept on its first stretch. */
    @Synchronized fun rename(day: String, starts: List<Long>, names: String) = write(day, read(day).map { if (it.start in starts) Talk(it.start, it.end, if (it.start == starts.first()) names else "", it.title, it.me, it.others, it.todos, it.level) else it })

    /** Joins stretches into one, unless one of them changed meanwhile. To-dos and names are carried over as they are. */
    @Synchronized fun join(day: String, parts: List<Talk>, title: String, me: List<String>, others: List<String>) {
        val now = read(day); val same = parts.map { p -> now.find { it.start == p.start && it.end == p.end } ?: return }
        write(day, now - same.toSet() + Talk(same.first().start, same.last().end, Names.join(same.map { it.client }), title, me, others, same.flatMap { it.todos }, same.maxOf { it.level } + 1))
    }

    /** Stretches with less than five minutes between them are one conversation. */
    fun conversations(l: List<Talk>): List<List<Talk>> {
        val out = mutableListOf<MutableList<Talk>>()
        for (t in l.sortedBy { it.start }) if (out.isNotEmpty() && t.start - out.last().last().end <= Summarizer.GAP) out.last() += t else out += mutableListOf(t)
        return out
    }

    @Synchronized fun remove(day: String) { file(day).delete(); State.version++ }
    fun days(): List<String> = Store.notes.listFiles { f -> f.name.endsWith(".sum") }?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()
}

fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

/**
 * Has the language model on this phone write up conversations. Short stretches are written up while people are still talking,
 * so only the last one is left when recording stops. Stretches of one conversation are then joined into one summary.
 */
object Summarizer {
    const val GAP = 5 * 60_000L
    private const val PART = 1500 // characters per stretch, about 2 minutes of talk
    @Volatile private var proc: Process? = null
    @Volatile var cancelled = false
    private val turn = Any() // one at a time

    private class Job(val day: String, val lines: List<Line>, val closed: Boolean)

    /** Lines not written up yet, cut at five-minute breaks, and at the biggest pause when they get long. */
    private fun jobs(day: String): List<Job> {
        val done = Notes.read(day)
        val out = mutableListOf<Pair<List<Line>, Boolean>>(); var cur = mutableListOf<Line>(); var follows = false // follows: continues a stretch already written up
        fun gap(l: List<Line>, i: Int) = l[i].time - (l[i - 1].time + l[i - 1].durMs)
        fun flush(next: Boolean) { if (cur.isNotEmpty()) out += cur.toList() to follows; cur = mutableListOf(); follows = next }
        val all = Store.read(day)
        for (l in all) {
            if (done.any { l.time in it.start..it.end }) { flush(true); continue }
            if (cur.isEmpty() && follows && done.none { l.time - it.end in 0..GAP }) follows = false
            cur += l
            if (cur.size > 1 && gap(cur, cur.size - 1) > GAP) { val x = cur.removeAt(cur.size - 1); flush(false); cur += x }
            else if (cur.size > 1 && cur.sumOf { it.text.length } > PART) {
                val at = (maxOf(1, cur.size / 2) until cur.size).maxByOrNull { gap(cur, it) }!!
                val rest = cur.drop(at); cur = cur.take(at).toMutableList(); flush(true); cur += rest
            }
        }
        val tail = cur.isNotEmpty(); flush(false)
        val over = System.currentTimeMillis() - (all.lastOrNull()?.let { it.time + it.durMs } ?: 0) > GAP && Store.pending().isEmpty()
        return out.mapIndexed { i, (t, f) -> Job(day, t, !tail || i < out.size - 1 || over) to f }
            .filter { (j, f) -> j.lines.sumOf { it.text.split(' ').size } >= if (f) 4 else 8 }.map { it.first } // skip stray words
    }

    private fun todo(): List<Job> = Store.allDays().takeLast(7).flatMap { jobs(it) }
    fun pending(): Int = Store.allDays().takeLast(7).sumOf { d -> val j = jobs(d); (1 until j.size).count { j[it].lines.first().time - j[it - 1].lines.last().time > GAP } + if (j.isEmpty()) 0 else 1 }

    /** Joining keeps long talks short but can blur who said what, so it only happens when there is much to read. */
    private fun joinable(final: Boolean): Pair<String, List<Talk>>? {
        for (d in Store.allDays().takeLast(7)) for (c in Notes.conversations(Notes.read(d))) {
            for (i in 0..c.size - 4) if (c.subList(i, i + 4).all { it.level == c[i].level }) return d to c.subList(i, i + 4)
            if (final && c.size > 1 && c.sumOf { it.me.size + it.others.size } > 14) return d to c.takeLast(4)
        }
        return null
    }

    fun cancel() { cancelled = true; proc?.destroyForcibly() }

    private inline fun <T> work(f: () -> T): T { Transcriber.hold = Store.model != "Fast"; try { return f() } finally { Transcriber.hold = false } } // the big speech model does not fit next to this one

    /** Called often while recording: writes up one finished stretch, or joins some. */
    fun early(c: Context) {
        if (Store.pending().size > 3) return // speech comes first
        synchronized(turn) {
            if (!State.active) return
            cancelled = false
            try {
                val j = Saved.waitFrom.let { w -> todo().firstOrNull { it.closed && it.lines.last().let { l -> l.time + l.durMs } < w } }
                if (j != null) work { Notes.put(j.day, summarise(c, j.lines)) } else joinable(false)?.let { (d, p) -> work { join(c, d, p) } }
            } catch (e: Throwable) { if (!cancelled) Log.e("DayNotes", "early summary failed", e); throw e }
        }
    }

    /** Blocks until finished. Everything is saved as soon as it is ready. Calls step whenever it gets further. Returns an error message, or null. */
    fun run(c: Context, step: () -> Unit): String? {
        cancelled = false; val t0 = System.currentTimeMillis()
        try {
            step(); var before = Int.MAX_VALUE
            while (true) {
                val left = Store.pending().size
                if (left == 0) break
                if (cancelled) return null
                if (left < before) { before = left; step() }
                State.working = "Writing down the last $left clips"
                Thread.sleep(200)
            }
            State.working = "Writing your summary"
            synchronized(turn) {
                val jobs = todo()
                jobs.forEachIndexed { i, j ->
                    if (cancelled) return null
                    State.working = "Writing your summary" + if (jobs.size > 1) ", part ${i + 1} of ${jobs.size}" else ""
                    step()
                    work { Notes.put(j.day, summarise(c, j.lines)) }
                }
                Log.i("DayNotes", "summary ready ${(System.currentTimeMillis() - t0) / 1000}s after stop, ${jobs.size} parts were left")
                while (true) {
                    if (cancelled) return null
                    val (d, p) = joinable(true) ?: break
                    State.working = "Your summary is ready. Making it shorter"
                    step()
                    work { join(c, d, p) }
                }
                Log.i("DayNotes", "all done ${(System.currentTimeMillis() - t0) / 1000}s after stop")
            }
            return null
        } catch (e: Throwable) {
            if (cancelled) return null
            Log.e("DayNotes", "summary failed", e)
            return e.message ?: "unknown error"
        } finally { State.working = ""; State.version++ }
    }

    private fun points(o: JSONObject, k: String) = o.getJSONArray(k).let { a -> List(a.length()) { a.getString(it).trim().replaceFirstChar { c -> c.uppercase() } } }.filter { it.isNotEmpty() }.distinct()
    private fun need(g: String, k: String) = g.replace("\n$k ::= (points)?", "\n$k ::= points") // never leave out what someone said

    private fun summarise(c: Context, lines: List<Line>): Talk {
        val hints = Names.likely(lines); val sure = Names.sure(lines)
        val text = lines.mapIndexed { i, l -> "[${i + 1}] ${if (l.who == "m") "Me" else "Other"}: ${l.text}" }.joinToString("\n") +
            if (hints.isEmpty()) "" else "\n\nThese words sound like names (line, word): " + hints.joinToString(", ") { "(${it.first}, ${it.second})" } + ". Include each one that is a person."
        var g = asset(c, "notes.gbnf")
        if (lines.any { it.who == "m" }) g = need(g, "me")
        if (lines.any { it.who != "m" }) g = need(g, "others")
        if (sure.isNotEmpty()) g = g.replace("names ::= \"none\" | ", "names ::= ")
        val o = ask(c, asset(c, "notes.txt") + text + "\n", g)
        val todos = o.getJSONArray("todos").objects().mapNotNull { t ->
            val src = lines.getOrNull(t.getInt("line") - 1) ?: return@mapNotNull null // must point at a real line
            // A promise belongs to the speaker, a request to the other side
            val promise = Cues.promise(src.text) ?: (t.getString("kind") == "promise")
            Todo(t.getString("task").trim().replaceFirstChar { it.uppercase() }, if (src.who == "m" || src.who == "") promise else !promise, t.getString("due").trim(), src.text, src.time)
        }
        // Only names that were really said, plus well-known ones the model skipped
        val names = Names.join(o.getString("names").split(',').map { it.trim() }.filter { it != "none" && Names.heard(it, lines) } + sure)
        return Talk(lines.first().time, lines.last().let { it.time + it.durMs }, names, o.getString("title").trim(), points(o, "me"), points(o, "others"), todos.distinctBy { it.time to it.task })
    }

    private fun join(c: Context, day: String, parts: List<Talk>) {
        val text = parts.mapIndexed { i, t -> "Part ${i + 1}: ${t.title}\n" + (t.me.map { "Me: $it" } + t.others.map { "Others: $it" }).joinToString("\n") }.joinToString("\n\n")
        var g = asset(c, "merge.gbnf")
        for ((k, any) in listOf("me" to parts.any { it.me.isNotEmpty() }, "others" to parts.any { it.others.isNotEmpty() })) if (any) g = need(g, k)
        val o = ask(c, asset(c, "merge.txt") + text + "\n", g)
        Notes.join(day, parts, o.getString("title").trim(), points(o, "me"), points(o, "others"))
    }

    private val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 63)
    private val all = ((1L shl cores) - 1).toString(16)
    /** The fastest cores as a bit mask. Left alone, Android often runs background work on the slow ones. */
    private val fast by lazy {
        val f = (0 until cores).map { try { File("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq").readText().trim().toInt() } catch (_: Exception) { 0 } }
        val top = f.indices.filter { f[it] == f.max() }
        if (top.size >= 2) top.sumOf { 1L shl it }.toString(16) else all
    }
    private fun asset(c: Context, n: String) = c.assets.open(n).reader().use { it.readText() }

    private fun ask(c: Context, prompt: String, grammar: String): JSONObject {
        val lib = c.applicationInfo.nativeLibraryDir
        val format = File(c.cacheDir, "out.gbnf") // forces compact JSON
        try {
            format.writeText(grammar)
            val t0 = System.currentTimeMillis()
            // The conversation goes in through a pipe and the program's log is thrown away, so neither is ever written to storage
            val p = ProcessBuilder("$lib/libllama-completion.so", "-m", File(Store.models, "Notes/model.gguf").path, "-f", "/dev/stdin",
                "--jinja", "-cnv", "-st", "-rea", "off", "--grammar-file", format.path, "-n", "1000", "-c", "4096", "-t", "${minOf(Store.llmThreads, cores)}", "-tb", "${(cores - 2).coerceIn(1, 8)}", "-C", fast, "--cpu-strict", "1", "-Cb", all,
                "--temp", "0", "--no-display-prompt", "--simple-io", "--no-perf", "--no-warmup")
                .redirectError(File("/dev/null"))
                .apply { environment()["LD_LIBRARY_PATH"] = lib; environment()["HOME"] = c.cacheDir.path; directory(c.cacheDir) }.start()
            proc = p
            if (cancelled) p.destroyForcibly()
            // Written on its own thread: were both pipes to fill up, writing first and reading later would wait forever
            Thread { try { p.outputStream.use { it.write(prompt.toByteArray()) } } catch (_: java.io.IOException) {} }.start() // it stopped early; the exit code says so
            val killer = Thread { try { if (!p.waitFor(10, TimeUnit.MINUTES)) p.destroyForcibly() } catch (_: InterruptedException) {} }.apply { start() }
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor(); killer.interrupt()
            Log.i("DayNotes", "llm exit=$code took=${(System.currentTimeMillis() - t0) / 1000}s in=${prompt.length} out=${out.length}")
            val a = out.indexOf('{'); val b = out.lastIndexOf('}')
            if (code != 0 || a < 0 || b <= a) throw IllegalStateException("The summary model stopped early (code $code)")
            return JSONObject(out.substring(a, b + 1))
        } finally { proc = null }
    }
}
