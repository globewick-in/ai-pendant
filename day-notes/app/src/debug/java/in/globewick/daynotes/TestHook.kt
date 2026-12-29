package `in`.globewick.daynotes
import android.content.*
import android.util.Log
import java.io.File
/** Debug builds only: puts a made-up conversation on a day and shows what the summary makes of it. */
class TestHook : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val day = i.getStringExtra("day")!!; val t0 = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").parse("$day 11:00")!!.time
        when (i.getStringExtra("do")) {
            // Shows a made-up wireless mic battery: --ei pct 66 --ei flags 3 (1 = USB power, 2 = charging)
            "battery" -> { Store.prefs.edit().putString("mic", "00:11:22:33:44:55").commit()
                BoardMic.javaClass.getDeclaredMethod("extra", ByteArray::class.java).apply { isAccessible = true }.invoke(BoardMic, byteArrayOf(i.getIntExtra("pct", 0).toByte(), i.getIntExtra("flags", 0).toByte())) }
            "add" -> { var t = Store.read(day).lastOrNull()?.let { it.time + it.durMs + 1000 } ?: t0
                File(c.cacheDir, i.getStringExtra("file") ?: "test.txt").readLines().filter { it.isNotBlank() }.forEach { l -> Store.append(Line(t, 4000, l.substringAfter(": "), if (l.startsWith("Me")) "m" else "o")); t += 5000 } }
            // Plays cache/saved.bin (240-byte pages) as if the mic had kept it, --ei ago seconds ago, with a break and repeats in the middle
            "saved" -> Thread { val d = File(c.cacheDir, "saved.bin").readBytes(); val n = d.size / 240; val ago = i.getIntExtra("ago", 600); val at = System.currentTimeMillis() - ago * 1000L
                Store.recordingFrom(at - 5000); val skip = i.getIntExtra("stop", 0); if (skip > 0) Store.recordingUntil(at + skip * 1000L)
                val pk = BoardMic.javaClass.getDeclaredMethod("extra", ByteArray::class.java).apply { isAccessible = true }
                val id = (System.nanoTime() and 0x7fffffff).toInt()
                fun info(from: Int) { val b = java.nio.ByteBuffer.allocate(14).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(1).putInt(id).putShort(n.toShort()).putShort(from.toShort()).putInt((System.currentTimeMillis() - at).toInt()).array(); pk.invoke(BoardMic, b) }
                fun page(k: Int) { pk.invoke(BoardMic, byteArrayOf(id.toByte(), k.toByte(), (k shr 8).toByte(), 0) + d.copyOfRange(k * 240, k * 240 + 240)) }
                info(0); for (k in 0 until n / 2) page(k); Thread.sleep(500); info(n / 2 - 10); for (k in n / 2 - 10 until n) page(k); Thread.sleep(2000); info(n - 10); for (k in n - 10 until n) page(k)
                Log.i("DayNotes", "SAVEDTEST sent $n pages, first at $at") }.start()
            // Plays cache/live.bin as if the wireless mic were sending it live, --ei secs, starting at --ei from
            "stream" -> Thread { val d = File(c.cacheDir, "live.bin").readBytes(); val from = i.getIntExtra("from", 0) * 50; val n = i.getIntExtra("secs", 10) * 50
                val pk = BoardMic.javaClass.declaredMethods.first { it.name == "packet" }.apply { isAccessible = true }; val g = BoardMic.javaClass.getDeclaredField("gatt").apply { isAccessible = true }
                val t = android.os.SystemClock.elapsedRealtime(); for (k in 0 until n) { val o = (from + k) * 165; if (o + 165 > d.size) break; pk.invoke(BoardMic, g.get(BoardMic), d.copyOfRange(o, o + 165)); val w = t + k * 20L - android.os.SystemClock.elapsedRealtime(); if (w > 0) Thread.sleep(w) }
                Log.i("DayNotes", "STREAMTEST done") }.start()
            // The wireless mic hears nothing for --ei secs: only its sign of life. --ei kind 1 or 2 --ei ago 5 first sends a bookmark (firmware/DayNotesMic)
            "quiet" -> Thread { val pk = BoardMic.javaClass.declaredMethods.first { it.name == "packet" }.apply { isAccessible = true }; val g = BoardMic.javaClass.getDeclaredField("gatt").apply { isAccessible = true }
                fun event(k: Int, ago: Int) { pk.invoke(BoardMic, g.get(BoardMic), byteArrayOf(k.toByte(), ago.toByte(), (ago shr 8).toByte())) }
                i.getIntExtra("kind", 0).let { if (it > 0) event(it, i.getIntExtra("ago", 0)) }
                repeat(i.getIntExtra("secs", 10)) { event(0, 0); Thread.sleep(1000) }
                Log.i("DayNotes", "QUIETTEST done live=${BoardMic.live} waiting=${State.waiting} speech=${State.speech} queue=${Store.pending().size} marks=${Store.marks(Store.dayKey(System.currentTimeMillis()))}") }.start()
            // cache/lang.txt: ms <tab> what the Hindi model heard <tab> what the English one heard
            "lang" -> File(c.cacheDir, "lang.txt").readLines().forEach { l -> val p = l.split("\t"); Log.i("DayNotes", "LANG " + (if (Lang.isEnglish(p[1], p[2], p[0].toLong())) "ENGLISH | " + p[2] else Lang.write(p[1]).let { if (it == p[1]) "HINDI | " + it else "HINGLISH | " + it }) + (if (Lang.maybeEnglish(p[1])) "  (asked)" else "")) }
            // Two made-up summaries over the lines of the day
            "talks" -> { val l = Store.read(day); val m = l.size / 2; for ((k, x) in listOf(l.take(m), l.drop(m)).withIndex()) if (x.isNotEmpty()) Notes.put(day, Talk(x.first().time, x.last().time + 1000, if (k == 0) "" else "Asha", if (k == 0) "Test talk one" else "Test talk two", listOf("First point", "Second point"), listOf("Third point"), emptyList())) }
            "lines" -> { Log.i("DayNotes", "LINES queue=${Store.pending().size}"); Store.read(day).forEach { Log.i("DayNotes", "LINE ${it.time} ${it.text}") } }
            "early" -> Thread { State.active = true; try { Summarizer.early(c) } finally { State.active = false }; Log.i("DayNotes", "EARLYDONE left=${Summarizer.pending()}") }.start()
            "run" -> RecorderService.send(c, RecorderService.NOTES)
            "show" -> Notes.conversations(Notes.read(day)).forEach { k -> Log.i("DayNotes", "CARD ${k.size} stretches | ${Names.join(k.map { it.client })}"); k.forEach { t -> Log.i("DayNotes", "  L${t.level} ${t.title} | ME ${t.me} | OTHERS ${t.others}"); t.todos.forEach { Log.i("DayNotes", "    ${if (it.mine) "me" else "them"}: ${it.task} | ${it.due}") } } }
            "live" -> { RecorderService.send(c, RecorderService.PAUSE); Thread { Thread.sleep(1500); val wl = c.getSystemService(android.os.PowerManager::class.java).newWakeLock(1, "daynotes:test"); wl.acquire(300_000)
                while (State.active) { Summarizer.early(c); Log.i("DayNotes", "LIVE left=${Summarizer.pending()}"); Thread.sleep(3000) }; wl.release() }.start() }
            "stop" -> RecorderService.send(c, RecorderService.STOP)
            "again" -> { Notes.remove(day); RecorderService.send(c, RecorderService.NOTES) }
            "delete" -> Store.deleteDay(day)
        }
    }
}
