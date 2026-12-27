package `in`.globewick.daynotes

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File

/** Every time the wireless mic came, went or fell silent, so nobody has to guess whether it really recorded. No speech in here. */
object MicLog {
    private lateinit var app: Context
    private lateinit var f: File
    private var alerted = false; private var lostAt = 0L
    fun init(c: Context) { app = c; f = File(c.filesDir, "mic.log") }

    /** on = sound arrives, off = no sound arrives, stop = turned off by the user, dead = the app itself was not running, flat = connected but no sound in it */
    class Event(val time: Long, val kind: String, val more: Long)
    @Synchronized fun read(): List<Event> = if (!f.exists()) emptyList() else f.readLines().mapNotNull { l -> l.split(' ').let { p -> if (p.size == 3) Event(p[0].toLongOrNull() ?: 0, p[1], p[2].toLongOrNull() ?: 0) else null } }
    @Synchronized private fun add(kind: String, t: Long = System.currentTimeMillis(), more: Long = 0) {
        val old = if (f.length() > 200_000) f.readLines().takeLast(2000).joinToString("\n", postfix = "\n") else null
        if (old != null) f.writeText(old)
        f.appendText("$t $kind $more\n"); Log.i("DayNotes", "mic log: $kind"); State.version++
    }

    /** The recorder began. If it did not end properly last time, the phone had closed it. */
    fun begin() {
        val last = read().lastOrNull(); val now = System.currentTimeMillis(); val beat = Store.prefs.getLong("beat", 0)
        if (last != null && last.kind != "stop" && beat > 0 && now - beat > 5_000) add("dead", beat, now)
        beat(); lostAt = 0; alerted = false
    }
    fun beat() = Store.prefs.edit().putLong("beat", System.currentTimeMillis()).apply()
    fun on() { add("on"); if (alerted) { val s = (System.currentTimeMillis() - lostAt) / 1000; tell("Wireless mic is back", "It was away for ${if (s < 60) "$s seconds" else "${s / 60} min ${s % 60} sec"}", false) }; alerted = false; lostAt = 0 }
    fun off() { lostAt = System.currentTimeMillis(); add("off") }
    fun stop() { if (read().lastOrNull()?.kind != "stop") add("stop"); lostAt = 0; alerted = false; app.getSystemService(NotificationManager::class.java).cancel(3) }
    fun flat() { add("flat"); tell("Wireless mic sends no sound", "It is connected, but only silence arrives. Restart the mic.", true) }
    /** Called again and again while the mic is away. */
    fun away() { if (lostAt != 0L && !alerted && System.currentTimeMillis() - lostAt > 20_000) { alerted = true
        tell("Wireless mic lost", "No sound since ${java.text.SimpleDateFormat("h:mm a", java.util.Locale.ENGLISH).format(lostAt)}. The phone's own mic is not used.", true) } }

    private fun tell(title: String, body: String, loud: Boolean) {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("mic", "Wireless mic problems", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) })
        nm.notify(3, Notification.Builder(app, if (loud) "mic" else "rec").setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
    }

    class Day(val onMs: Long, val gaps: List<Triple<Long, Long, String>>)
    /** How long sound arrived on a day, and every gap between the first and the last sound. An open gap ends now. */
    fun day(from: Long, to: Long): Day {
        val now = minOf(System.currentTimeMillis(), to); var onMs = 0L; val gaps = mutableListOf<Triple<Long, Long, String>>()
        var on = 0L; var off = 0L; var why = ""
        fun close(t: Long) { if (on != 0L) { onMs += maxOf(0, minOf(t, now) - maxOf(on, from)); on = 0 } }
        fun gap(t: Long) { if (off != 0L && t > from && off < now) gaps += Triple(maxOf(off, from), minOf(t, now), why); off = 0 }
        for (e in read()) { if (e.time >= to) break
            when (e.kind) {
                "on" -> { gap(e.time); close(e.time); on = e.time }
                "off" -> { close(e.time); off = e.time; why = "mic away" }
                "dead" -> { close(e.time); if (off == 0L) off = e.time; why = "app was closed" }
                "stop" -> { close(e.time); gap(e.time) }
                "flat" -> if (e.time >= from) gaps += Triple(e.time, e.time, "only silence")
            } }
        close(now); gap(now); return Day(onMs, gaps)
    }
}
