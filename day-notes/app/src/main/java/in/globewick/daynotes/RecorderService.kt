package `in`.globewick.daynotes

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** Listens, keeps only speech, and queues it. The notification stays up the whole time. */
class RecorderService : Service() {
    companion object {
        const val START = "start"; const val PAUSE = "pause"; const val STOP = "stop"; const val NOTES = "notes"; const val CANCEL = "cancel"; const val MARK = "mark"
        /** Records whenever the wireless mic is there, and never uses the phone's own mic. */
        const val AUTO = "auto"
        /** Saves the current recording and goes straight on with the next. */
        const val NEXT = "next"
        /** The phone's own mic is only for people without a wireless one. Otherwise nobody could tell which of the two was heard. */
        val phoneToo get() = !BoardMic.paired
        /** Called when the app opens, after a restart of the phone or an update, and every hour. */
        fun auto(c: Context) {
            if (!Store.auto || State.active || State.working.isNotEmpty() || !BoardMic.supported || !BoardMic.paired || !BoardMic.allowed) return
            try { send(c, AUTO) } catch (e: Exception) { Log.w("DayNotes", "could not start by itself", e) }
        }
        fun send(c: Context, a: String) = c.startForegroundService(Intent(c, RecorderService::class.java).setAction(a))
    }
    @Volatile private var run = false
    @Volatile private var cut = false
    private var worker: Thread? = null

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val a = i?.action ?: AUTO // the system restarted us
        if (a == MARK) {
            if (State.recording) Store.mark(System.currentTimeMillis()) else if (!State.active && State.working.isEmpty()) stopSelf()
            return if (State.recording && BoardMic.paired) START_STICKY else START_NOT_STICKY // the last answer counts, so recording must still come back by itself
        }
        val go = a == START || a == AUTO || a == NEXT
        if (a == NEXT) cut = true
        if (go) State.recordNote = ""
        if (a == START) Store.auto = true else if (a == PAUSE || a == STOP) { Store.auto = false; if (State.active) MicLog.stop() }
        val mic = go || a == PAUSE
        if (go && worker?.isAlive != true) State.waiting = !phoneToo && !BoardMic.live
        startForeground(1, if (mic) note(go) else busy(), if (mic) micType() else summaryType())
        if (mic) State.active = true
        when (a) {
            START, AUTO, NEXT -> if (worker?.isAlive != true) { run = true; State.recording = true; State.since = SystemClock.elapsedRealtime(); worker = thread(name = "recorder") { capture() }; early() }
            PAUSE -> halt()
            STOP -> { halt(); State.active = false; State.recordedMs = 0; summarise() }
            NOTES -> summarise()
            CANCEL -> { Summarizer.cancel(); if (summary?.isAlive != true) finish() }
        }
        return if (a == STOP || a == NOTES) START_REDELIVER_INTENT else if (go && BoardMic.paired) START_STICKY else START_NOT_STICKY // finish the summary even if the system restarts us
    }

    /** Android refuses connectedDevice unless the app may use Bluetooth, so it is only added when there is a wireless mic. */
    private fun micType() = if (BoardMic.supported && BoardMic.paired && BoardMic.allowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    /** Summaries run with the mic off and are no kind of data transfer. Before Android 14 a service could do without a type. */
    private fun summaryType() = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

    @Volatile private var summary: Thread? = null
    private var helper: Thread? = null

    /** Summarises finished parts during the day, when the phone is cool and has power to spare. */
    private fun early() {
        if (helper?.isAlive == true) return
        helper = thread(name = "early") {
            val pm = getSystemService(PowerManager::class.java); val bm = getSystemService(BatteryManager::class.java)
            var fails = 0
            try {
                while (State.active && fails < 3) {
                    Thread.sleep(4_000)
                    if (!State.active) break
                    val cool = pm.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE
                    if (!cool || !(bm.isCharging || bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) > 25)) continue
                    val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daynotes:early"); wl.acquire(30 * 60_000L)
                    try { Summarizer.early(this) } catch (_: Throwable) { fails++ } finally { if (wl.isHeld) wl.release() }
                }
            } catch (_: InterruptedException) {}
        }
    }

    private fun summarise() {
        if (summary?.isAlive == true) return
        State.working = "Getting ready"
        summary = thread(name = "summary") {
            val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daynotes:llm").apply { setReferenceCounted(false) }
            // Every step renews it. A step is stopped after 10 minutes, so it only runs out when something is stuck.
            val err = try { Summarizer.run(this) { wl.acquire(15 * 60_000L) } } finally { if (wl.isHeld) wl.release() }
            State.recordNote = if (err != null) "Could not finish the summary: $err" else ""
            Handler(Looper.getMainLooper()).post {
                if (!State.active) {
                    finish()
                    if (!Summarizer.cancelled) getSystemService(NotificationManager::class.java).notify(2, builder()
                        .setSmallIcon(R.drawable.ic_note).setContentTitle(if (err == null) "Your day is ready" else "Summary not finished").setAutoCancel(true)
                        .setContentText(if (err == null) "Open to see your to-dos and summaries" else "Open Day Notes to try again").build())
                }
            }
        }
    }
    private fun finish() { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    private fun builder(): Notification.Builder {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "rec").setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
    }
    private fun busy() = builder().setSmallIcon(R.drawable.ic_note).setOngoing(true).setContentTitle("Preparing your day").setContentText("The microphone is off").setProgress(0, 0, true).build()

    private fun halt() { run = false; worker?.join(3000); bank(); State.recording = false; State.waiting = false; State.level = 0f; State.speech = false }
    override fun onDestroy() { halt(); State.active = false; State.recordedMs = 0; helper?.interrupt(); Summarizer.cancel(); super.onDestroy() }

    /** Adds the current stretch to the time shown. */
    private fun bank() { if (State.recording && !State.waiting) State.recordedMs += SystemClock.elapsedRealtime() - State.since; State.since = SystemClock.elapsedRealtime() }

    private fun note(on: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_LOW))
        fun act(a: String, n: Int) = PendingIntent.getForegroundService(this, n, Intent(this, RecorderService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "rec").setSmallIcon(R.drawable.ic_stat).setOngoing(true).setContentIntent(open)
            .setContentTitle(if (on && State.waiting) "Waiting for the wireless mic" else if (on) "Recording conversations" else "Recording paused")
            .setContentText(if (on && State.waiting) "Recording starts by itself when it is in range" else if (on) "Speech is turned into text on this phone" else State.recordNote.ifEmpty { "The microphone is off" })
            .setForegroundServiceBehavior2()
            .addAction(Notification.Action.Builder(null, if (on) "Pause" else "Resume", act(if (on) PAUSE else START, 1)).build())
            .apply { if (on) addAction(Notification.Action.Builder(null, "Bookmark", PendingIntent.getService(this@RecorderService, 4, Intent(this@RecorderService, RecorderService::class.java).setAction(MARK), PendingIntent.FLAG_IMMUTABLE)).build()) }
            .addAction(Notification.Action.Builder(null, if (phoneToo) "Stop" else "Save and start new", act(if (phoneToo) STOP else NEXT, if (phoneToo) 2 else 3)).build()).build()
    }
    private fun Notification.Builder.setForegroundServiceBehavior2() = apply {
        if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
    }

    @SuppressLint("MissingPermission", "WakelockTimeout")
    private fun capture() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) // a summary may be running at the same time
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daynotes:rec").apply { setReferenceCounted(false) }
        val am = getSystemService(AudioManager::class.java)
        var ar: AudioRecord? = null; var vad: Vad? = null
        var base = 0L
        // Recent audio, so each clip can start a little early: the detector tends to cut the first word
        val ring = FloatArray(60 * Store.RATE); var total = 0L; var lastEnd = 0L
        val pre = Store.RATE * 4 / 10; val post = Store.RATE * 2 / 10
        fun drain(v: Vad) {
            while (!v.empty()) {
                val s = v.front(); v.pop()
                val from = maxOf(s.start - pre, lastEnd, total - ring.size, 0L)
                val to = minOf(s.start + s.samples.size + post, total)
                lastEnd = to
                // Whisper takes at most 30 s at a time
                var o = from
                while (o < to) {
                    val e = minOf(o + 28L * Store.RATE, to)
                    val at = o
                    if (e - o > Store.RATE / 4) Store.enqueue(base + o * 1000L / Store.RATE, FloatArray((e - o).toInt()) { ring[((at + it) % ring.size).toInt()] })
                    o = e
                }
            }
        }
        try {
            wl.acquire()
            vad = Vad(null, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(
                model = File(Store.models, "silero_vad.onnx").path, threshold = 0.45f, minSilenceDuration = 0.4f,
                minSpeechDuration = 0.3f, windowSize = 512, maxSpeechDuration = 20f), sampleRate = Store.RATE, numThreads = 1))
            BoardMic.begin()
            fun phoneMic(): AudioRecord {
            val min = AudioRecord.getMinBufferSize(Store.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Store.RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, Store.RATE * 4))
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); error("microphone unavailable") }
            r.startRecording(); return r
            }
            base = System.currentTimeMillis(); Store.recordingUntil(base); Store.recordingFrom(base)
            val buf = ShortArray(512); var n = 0; var away = 0L; var day = Store.dayKey(base); var same = 0; var before: Short = 0; var quiet = 0
            fun wireless() = "Wireless mic" + Saved.progress.let { if (it < 0) "" else ", getting saved sound $it%" }
            fun everySecond() {
                MicLog.beat()
                Store.dayKey(System.currentTimeMillis()).let { if (it != day) { day = it; State.recordedMs = 0; State.since = SystemClock.elapsedRealtime() } }
                check(filesDir.usableSpace > 1_000_000_000L) { "less than 1 GB of storage left" }
            }
            if (!phoneToo) { MicLog.begin(); if (!State.waiting) MicLog.on() }
            while (run) {
                val wait = !phoneToo && !BoardMic.live
                if (wait != State.waiting) {
                    bank(); State.waiting = wait
                    if (wait) { vad.flush(); drain(vad); State.level = 0f; State.speech = false } // what was being said when it left
                    if (!phoneToo) { if (wait) MicLog.off() else MicLog.on() }
                    getSystemService(NotificationManager::class.java).notify(1, note(true))
                }
                if (wait) {
                    ar?.let { it.stop(); it.release() }; ar = null
                    // Nothing to do until it is back, so let the phone sleep. A connection wakes it.
                    val now = SystemClock.elapsedRealtime(); if (away == 0L) away = now
                    if (now - away > 120_000 && wl.isHeld) wl.release()
                    MicLog.away(); if (n++ % 40 == 0) MicLog.beat()
                    Thread.sleep(250); continue
                }
                if (cut) { cut = false; vad.flush(); drain(vad); Store.cut(System.currentTimeMillis()); State.recordedMs = 0; State.since = SystemClock.elapsedRealtime() }
                if (away != 0L) { away = 0; wl.acquire() }
                // The wireless mic when its sound is arriving, otherwise a mic on the phone
                val phone = if (BoardMic.live) { ar?.let { it.stop(); it.release() }; ar = null; null } else ar ?: phoneMic().also { ar = it }
                if (phone == null) {
                    if (!BoardMic.read(buf)) { // silence, which the mic does not send
                        if (++quiet == 2) { vad.flush(); drain(vad); State.speech = false } // nothing may wait for the next sound, it could be an hour away
                        State.level = 0f
                        if (BoardMic.live && quiet % 2 == 0) { State.source = wireless(); everySecond() }
                        continue
                    }
                    quiet = 0
                }
                else { var got = 0; while (got < 512) { val k = phone.read(buf, got, 512 - got); check(k > 0) { "microphone read error $k" }; got += k } }
                if (phone == null) { // a working mic always has some noise in it
                    if (buf.all { it == before }) { if (++same == 30 * Store.RATE / 512) MicLog.flat() } else same = 0
                    before = buf[511]
                }
                val f = FloatArray(512) { buf[it] / 32768f }
                var e = 0f; for (x in f) e += x * x
                State.level = sqrt(e / 512)
                for (x in f) ring[(total++ % ring.size).toInt()] = x
                vad.acceptWaveform(f)
                State.speech = vad.isSpeechDetected()
                drain(vad)
                // Mics differ slightly in speed and gaps can occur, so keep the clock right between sentences
                if (!State.speech) base = System.currentTimeMillis() - total * 1000L / Store.RATE
                if (n++ % 30 == 0) { // about once a second
                    everySecond()
                    if (phone == null) State.source = wireless() else {
                    val ext = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type in listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE) }
                    if (phone.preferredDevice?.id != ext?.id) phone.preferredDevice = ext
                    val muted = phone.activeRecordingConfiguration?.isClientSilenced == true
                    State.source = when (phone.routedDevice?.type) {
                        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Clip-on mic (3.5 mm)"
                        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB mic"
                        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone mic"
                        else -> "Other mic"
                    } + if (muted) " (muted by a call or another app)" else if (BoardMic.keeping) " (wireless mic is away and saving)" else if (BoardMic.paired) " (wireless mic not connected)" else ""
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e("DayNotes", "recording stopped", e)
            State.recordNote = "Stopped: ${e.message}"
        } finally {
            try { vad?.let { it.flush(); drain(it) } } catch (e: Throwable) { Log.e("DayNotes", "flush", e) }
            BoardMic.end(); Store.recordingUntil(System.currentTimeMillis())
            try { ar?.stop() } catch (_: Throwable) {}
            ar?.release(); vad?.release(); if (wl.isHeld) wl.release()
            State.level = 0f; State.speech = false
            if (run) { run = false; bank(); State.recording = false; State.waiting = false
                Handler(Looper.getMainLooper()).postDelayed({ if (Store.auto && State.active && !State.recording && BoardMic.paired) send(this, AUTO) }, 60_000) // try again
                getSystemService(NotificationManager::class.java).notify(1, note(false)) }
        }
    }
}

/** After a restart of the phone or an update of the app. */
class Restart : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) RecorderService.auto(c) }
}
