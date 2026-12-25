package `in`.globewick.daynotes
import android.content.*
import android.util.Log
import java.io.File
/** Debug builds only: puts a made-up conversation on a day and shows what the summary makes of it. */
class TestHook : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val day = i.getStringExtra("day")!!; val t0 = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").parse("$day 11:00")!!.time
        when (i.getStringExtra("do")) {
            "add" -> { var t = Store.read(day).lastOrNull()?.let { it.time + it.durMs + 1000 } ?: t0
                File(c.cacheDir, i.getStringExtra("file") ?: "test.txt").readLines().filter { it.isNotBlank() }.forEach { l -> Store.append(Line(t, 4000, l.substringAfter(": "), if (l.startsWith("Me")) "m" else "o")); t += 5000 } }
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
