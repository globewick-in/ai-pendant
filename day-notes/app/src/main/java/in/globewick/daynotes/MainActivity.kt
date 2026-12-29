package `in`.globewick.daynotes

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** Dark heads-up-display colours. */
class Palette {
    val bg = Color.parseColor("#05090D")
    val card = Color.parseColor("#0B141B")
    val text = Color.parseColor("#E8F6FA")
    val sub = Color.parseColor("#7F9AA6")
    val line = Color.parseColor("#1C3440")
    val accent = Color.parseColor("#4FD8F5")
    val live = Color.parseColor("#FFB454")
    val green = Color.parseColor("#34C759")
    val red = Color.parseColor("#FF7A6B")
}

/** The one big control: rotating rings with a voice meter around the centre. Cyan when idle, amber when live. */
class RecordButton(c: Context, private val p: Palette) : View(c) {
    private var on = false; private var busy = false; private var level = 0f; private var turn = 0f; private var then = 0L
    private val bars = FloatArray(72); private var head = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.BUTT }
    private val box = RectF(); private var glow: RadialGradient? = null; private var glowKey = 0
    private val moves = ValueAnimator.areAnimatorsEnabled() // respects the phone's "remove animations" setting

    fun update(recording: Boolean, working: Boolean, rms: Float) {
        contentDescription = if (recording) "Stop and prepare my day" else "Start live recording"
        on = recording; busy = working
        val target = if (!on || rms <= 0f) 0f else ((20 * log10(rms) + 60) / 45).coerceIn(0f, 1f)
        level += (target - level) * 0.5f
        head = (head + 1) % 36; bars[head] = level; bars[71 - head] = level
        invalidate()
    }
    private fun ring(c: Canvas, x: Float, y: Float, r: Float, w: Float, color: Int, alpha: Int, start: Float, vararg sweeps: Float) {
        paint.style = Paint.Style.STROKE; paint.strokeWidth = w; paint.color = color; paint.alpha = alpha
        box.set(x - r, y - r, x + r, y + r)
        var a = start; for (k in sweeps.indices) { if (k % 2 == 0) c.drawArc(box, a, sweeps[k], false, paint); a += sweeps[k] }
    }
    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        if (moves && then != 0L) turn = (turn + (now - then).coerceAtMost(60) * (if (on || busy) 0.03f else 0.008f)) % 3600f
        then = now
        val x = width / 2f; val y = height / 2f; val r = minOf(x, y); val u = resources.displayMetrics.density
        val col = if (on) p.live else p.accent
        if (glow == null || glowKey != col) { glowKey = col; glow = RadialGradient(x, y, r * 0.75f, intArrayOf(col and 0x00FFFFFF or 0x40000000, col and 0x00FFFFFF), null, Shader.TileMode.CLAMP) }
        paint.style = Paint.Style.FILL; paint.color = Color.WHITE; paint.alpha = (150 + 105 * level).toInt(); paint.shader = glow; c.drawCircle(x, y, r * 0.75f, paint); paint.shader = null
        ring(c, x, y, r * 0.97f, 1f * u, col, 70, 0f, 360f)
        ring(c, x, y, r * 0.97f, 3f * u, col, 230, turn, 46f, 74f, 18f, 102f, 46f)
        ring(c, x, y, r * 0.87f, 1.5f * u, col, 130, -turn * 1.6f, 120f, 30f, 60f, 40f, 80f)
        // voice meter
        paint.strokeWidth = 2f * u; paint.color = col
        for (k in 0 until 72) {
            val a = Math.toRadians(k * 5.0 - 90); val cs = cos(a).toFloat(); val sn = sin(a).toFloat()
            val r0 = r * 0.62f; val r1 = r0 + r * (0.03f + 0.17f * bars[k])
            paint.alpha = (80 + 175 * bars[k]).toInt(); c.drawLine(x + cs * r0, y + sn * r0, x + cs * r1, y + sn * r1, paint)
        }
        ring(c, x, y, r * 0.52f, 1.5f * u, col, 200, turn * 2.2f, 150f, 30f, 150f)
        paint.style = Paint.Style.FILL; paint.color = col; paint.alpha = 255
        if (on) { val s = r * 0.12f; c.drawRoundRect(x - s, y - s, x + s, y + s, s * 0.25f, s * 0.25f, paint) } else c.drawCircle(x, y, r * 0.12f, paint)
    }
}

/** The wireless mic's battery, drawn like a laptop's: green with a bolt on USB power, red when low. */
class BatteryView(c: Context, private val p: Palette) : View(c) {
    private var pct = -1; private var plugged = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG); private val box = RectF(); private val bolt = Path()
    private val u = resources.displayMetrics.density
    private val size = 14f * u * resources.configuration.fontScale.coerceAtMost(1.3f)
    fun update(known: Boolean, percent: Int, usb: Boolean, charging: Boolean) {
        val v = if (known) VISIBLE else GONE; if (visibility != v) visibility = v
        if (!known) return
        contentDescription = "Wireless mic battery $percent percent" + if (charging) ", charging" else if (usb) ", plugged in" else ""
        if (percent != pct || usb != plugged) { pct = percent; plugged = usb; invalidate() }
    }
    override fun onMeasure(w: Int, hh: Int) { paint.textSize = size; setMeasuredDimension((paint.measureText("100%") + 48 * u).toInt(), (48 * u).toInt()) }
    override fun onDraw(c: Canvas) {
        val y = height / 2f; val r = width - 8 * u; val l = r - 28 * u; val top = y - 7 * u; val bot = y + 7 * u
        val col = if (plugged) p.green else if (pct <= 20) p.red else p.text
        paint.style = Paint.Style.FILL; paint.color = p.text; paint.textSize = size; paint.textAlign = Paint.Align.RIGHT
        c.drawText("$pct%", l - 7 * u, y - (paint.ascent() + paint.descent()) / 2, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.3f * u; paint.color = p.sub
        box.set(l, top, r, bot); c.drawRoundRect(box, 4 * u, 4 * u, paint)
        paint.style = Paint.Style.FILL
        box.set(r + 1.6f * u, y - 2.5f * u, r + 3.6f * u, y + 2.5f * u); c.drawRoundRect(box, u, u, paint)
        paint.color = col; box.set(l + 2 * u, top + 2 * u, l + 2 * u + (24 * u * pct / 100f).coerceAtLeast(2 * u), bot - 2 * u); c.drawRoundRect(box, 2 * u, 2 * u, paint)
        if (!plugged) return
        val x = (l + r) / 2
        bolt.rewind(); bolt.moveTo(x + 2 * u, y - 9 * u); bolt.lineTo(x - 5 * u, y + 1.5f * u); bolt.lineTo(x - 0.5f * u, y + 1.5f * u)
        bolt.lineTo(x - 2 * u, y + 9 * u); bolt.lineTo(x + 5 * u, y - 1.5f * u); bolt.lineTo(x + 0.5f * u, y - 1.5f * u); bolt.close()
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 3 * u; paint.strokeJoin = Paint.Join.ROUND; paint.color = p.bg; c.drawPath(bolt, paint)
        paint.style = Paint.Style.FILL; paint.color = p.text; c.drawPath(bolt, paint)
    }
}

/** Round tick box. */
class Tick(c: Context, private val p: Palette, private val done: Boolean) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val x = width / 2f; val y = height / 2f; val u = resources.displayMetrics.density
        paint.strokeWidth = 1.8f * u; paint.style = if (done) Paint.Style.FILL else Paint.Style.STROKE
        paint.color = if (done) p.accent else p.sub; c.drawCircle(x, y, 10 * u, paint)
        if (done) { paint.style = Paint.Style.STROKE; paint.color = p.bg; paint.strokeWidth = 2f * u
            c.drawLine(x - 4.5f * u, y, x - 1.2f * u, y + 3.6f * u, paint); c.drawLine(x - 1.2f * u, y + 3.6f * u, x + 4.8f * u, y - 3.4f * u, paint) }
    }
}

class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var p: Palette
    private var tab = 0
    private var day = Store.dayKey(System.currentTimeMillis()); private var today = day
    private var shown = ""
    private val open = mutableSetOf<Long>() // conversations showing their summary
    private val told = mutableSetOf<Long>() // and those showing their transcript
    private var jump = 0L; private var jumpTo: View? = null // the conversation to bring back into view
    private lateinit var body: FrameLayout; private lateinit var title: TextView; private lateinit var nav: LinearLayout
    private lateinit var micBattery: BatteryView
    // Record page
    private lateinit var recordPage: View; private lateinit var rec: RecordButton; private lateinit var timer: TextView
    private lateinit var status: TextView; private lateinit var pause: TextView; private lateinit var mark: TextView; private lateinit var battery: TextView; private lateinit var teach: TextView
    private var progress: TextView? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(t: String, size: Float, color: Int = p.text, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun ripple(color: Int, radius: Int) = RippleDrawable(ColorStateList.valueOf(p.line), shape(color, radius), shape(Color.WHITE, radius))
    private fun outlined(radius: Int) = RippleDrawable(ColorStateList.valueOf(p.line), shape(p.card, radius).apply { setStroke(dp(1), p.line) }, shape(Color.WHITE, radius))
    private fun link(t: String, color: Int = p.accent, f: () -> Unit) = text(t, 15f, color, true).apply {
        gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(20), dp(10), dp(20), dp(10)); background = ripple(Color.TRANSPARENT, 24); setOnClickListener { f() }
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun lp(w: Int, hh: Int, weight: Float = 0f, top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(w, hh, weight).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun fmt(f: String, t: Long): String = SimpleDateFormat(f, Locale.ENGLISH).format(Date(t))
    private fun dayMs(d: String) = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(d)!!.time
    private fun dayName(d: String) = if (d == today) "Today" else fmt("EEE d MMM", dayMs(d))

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        actionBar?.hide()
        // Hides the app from screenshots, screen recording and the recent-apps preview
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        p = Palette(); tab = b?.getInt("tab") ?: 0
        window.statusBarColor = p.bg; window.navigationBarColor = p.bg
        title = text("", 24f).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) }
        body = FrameLayout(this); nav = LinearLayout(this)
        val more = text("\u22EF", 24f, p.sub).apply { gravity = Gravity.CENTER; contentDescription = "More options"; background = ripple(Color.TRANSPARENT, 24); setOnClickListener { menu(this) } }
        micBattery = BatteryView(this, p).apply { visibility = View.GONE; setOnClickListener { Toast.makeText(context, contentDescription, Toast.LENGTH_SHORT).show() } }
        recordPage = recordPage()
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(p.bg); fitsSystemWindows = true; filterTouchesWhenObscured = true
            addView(column().apply {
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL; setPadding(dp(24), dp(20), dp(12), dp(8))
                    addView(title, lp(0, WRAP, 1f)); addView(micBattery, lp(WRAP, WRAP)); addView(more, lp(dp(48), dp(48)))
                })
                addView(body, lp(MATCH, 0, 1f)); addView(nav, lp(MATCH, dp(64)))
            })
        })
    }
    override fun onSaveInstanceState(b: Bundle) { b.putInt("tab", tab); super.onSaveInstanceState(b) }

    private fun recordPage(): View {
        rec = RecordButton(this, p).apply { contentDescription = "Start live recording"; setOnClickListener { if (State.active && !State.waiting) stopDay() else start() } }
        timer = text("", 36f).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); gravity = Gravity.CENTER; fontFeatureSettings = "tnum" }
        status = text("", 15f, p.accent).apply { gravity = Gravity.CENTER }
        pause = link("Pause") { if (State.waiting) RecorderService.send(this, RecorderService.STOP) else if (State.recording) RecorderService.send(this, RecorderService.PAUSE) else start() }
        mark = link("Bookmark") { Store.mark(System.currentTimeMillis()); Toast.makeText(this, "Bookmarked. You will find it in the summary.", Toast.LENGTH_SHORT).show() }
        battery = link("Allow it to run all day", p.accent) { askBattery() }
        teach = link("Teach it my voice") { voice() }
        return column().apply {
            gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(32), 0, dp(32), dp(12))
            addView(Space(context), lp(1, 0, 1f)); addView(timer, lp(MATCH, WRAP)); addView(status, lp(MATCH, WRAP, top = 6))
            addView(rec, lp(dp(280), dp(280), top = 28, bottom = 12)); addView(LinearLayout(context).apply { addView(pause); addView(mark) }, lp(WRAP, WRAP))
            addView(Space(context), lp(1, 0, 1f)); addView(teach, lp(WRAP, WRAP)); addView(battery, lp(WRAP, WRAP))
        }
    }

    private val tick = object : Runnable { override fun run() { refresh(); screen(); h.postDelayed(this, if (dim) 1000 else if (tab == 0) 33 else 200) } }
    override fun onResume() {
        super.onResume(); shown = ""; touched = SystemClock.elapsedRealtime()
        h.removeCallbacks(tick); h.post(tick); RecorderService.auto(this)
    }
    // Optional: hold the screen on while there is work, dimmed when nobody is touching it
    private var dim = false; private var touched = 0L
    override fun onUserInteraction() { touched = SystemClock.elapsedRealtime(); if (dim) screen() }
    private fun screen() {
        val on = Store.keepScreenOn && ((State.recording && !State.waiting) || State.working.isNotEmpty())
        val f = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on != heldOn) { heldOn = on; if (on) window.addFlags(f) else window.clearFlags(f) }
        val d = on && SystemClock.elapsedRealtime() - touched > 30_000
        if (d != dim) { dim = d; window.attributes = window.attributes.apply { screenBrightness = if (d) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE } }
    }
    private var heldOn = false

    override fun onPause() { Voice.stop = true; Audio.stop(); h.removeCallbacks(tick); BoardMic.stopLooking(); super.onPause() }

    private fun start() {
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (checkSelfPermission(need[0]) != PackageManager.PERMISSION_GRANTED) {
            if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
            return requestPermissions(need.toTypedArray(), 1)
        }
        Audio.stop()
        if (State.waiting) return Toast.makeText(this, "Recording starts by itself when the wireless mic is in range", Toast.LENGTH_LONG).show()
        if (BoardMic.paired && !BoardMic.allowed) return requestPermissions(BoardMic.PERMS, 3)
        RecorderService.send(this, RecorderService.START)
    }
    override fun onRequestPermissionsResult(c: Int, a: Array<out String>, r: IntArray) {
        if (c == 3) { if (BoardMic.allowed) wireless() else Toast.makeText(this, "Allow Nearby devices to use the wireless mic", Toast.LENGTH_LONG).show(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { if (c == 2) voice() else start() }
        else Toast.makeText(this, "Day Notes needs the microphone to record", Toast.LENGTH_LONG).show()
    }
    private fun voice(again: Boolean = false) {
        if (Voice.known && !again) { AlertDialog.Builder(this).setTitle("Day Notes knows your voice")
            .setItems(arrayOf("Also learn it on this mic", "Forget it and learn again", "Delete my voiceprint")) { _, i -> if (i > 0) Voice.forget(); if (i < 2) voice(true) }.setNegativeButton("Close", null).show(); return }
        if (!Voice.available) return Toast.makeText(this, "The voice model is not installed", Toast.LENGTH_LONG).show()
        if (State.active) return Toast.makeText(this, "Stop recording first", Toast.LENGTH_LONG).show()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progressTintList = ColorStateList.valueOf(p.accent) }
        val v = column().apply {
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(text("Use the mic you will record with, and talk normally for about ${Voice.NEED} seconds. Only you should be speaking. You can read this aloud:", 15f, p.sub))
            addView(text("Aaj subah maine chai pi aur phir kaam shuru kiya. Pehle client ko call kiya, unko nayi website ka design pasand aaya. Uske baad team ke saath meeting thi, jisme humne agle mahine ka plan banaya. Shaam ko main thoda walk karne jaata hoon, aur raat ko ghar par sabke saath khaana khaata hoon.", 18f).apply { setLineSpacing(0f, 1.3f) }, lp(MATCH, WRAP, top = 14, bottom = 18))
            addView(bar, lp(MATCH, WRAP))
        }
        val d = AlertDialog.Builder(this).setTitle("Listening to your voice").setView(ScrollView(this).apply { addView(v) }).setNegativeButton("Cancel") { _, _ -> Voice.stop = true }.setCancelable(false).show()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        kotlin.concurrent.thread(name = "voice") {
            val err = Voice.learn { f -> runOnUiThread { bar.progress = (f * 100).toInt() } }
            runOnUiThread {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@runOnUiThread
                d.dismiss()
                if (err != "") AlertDialog.Builder(this).setTitle(if (err == null) "Got it" else "Not saved").setMessage(err ?: "From now on your lines are marked Me and everyone else is marked Others.").setPositiveButton("OK", null).show()
            }
        }
    }
    private fun wireless() {
        if (BoardMic.paired) { AlertDialog.Builder(this).setTitle("Wireless mic").setMessage("Paired. Day Notes records by itself whenever this mic is in range, also in the background. The round button saves the recording and starts a new one. Pause turns recording off until you tap record again.\n\nThe phone's own mic is never used while this one is paired. You get an alert when it is lost, and Wireless mic log in the menu lists every gap.\n\nVoices sound different on each mic, so use Teach it my voice again after changing mics.")
            .setPositiveButton("Close", null).setNegativeButton("Forget this mic") { _, _ -> if (State.active && !RecorderService.phoneToo) RecorderService.send(this, RecorderService.STOP); if (!BoardMic.forget()) unpair() }.show(); return }
        if (!BoardMic.allowed) return requestPermissions(BoardMic.PERMS, 3)
        if (!BoardMic.bluetoothOn) return Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_LONG).show()
        val note = text("Looking for the wireless mic", 15f, p.sub).apply { setPadding(dp(24), dp(12), dp(24), 0) }
        val d = AlertDialog.Builder(this).setTitle("Wireless mic").setView(note).setNegativeButton("Cancel") { _, _ -> BoardMic.cancelPairing() }.setCancelable(false).show()
        BoardMic.pair({ note.text = "Found it. Enter its PIN when your phone asks. If you see no question, look in your notifications." }) { err ->
            if (isDestroyed) return@pair
            d.dismiss()
            if (err == null && State.recording) { BoardMic.begin(); RecorderService.send(this, RecorderService.START) } // already recording: this only updates the service type
            else if (err == null) { Store.auto = true; RecorderService.auto(this) }
            AlertDialog.Builder(this).setTitle(if (err == null) "Wireless mic paired" else "Not paired").setMessage(err ?: "Day Notes now records by itself whenever it is in range. A blue light on the mic shows when it is listening.").setPositiveButton("OK", null).show()
        }
    }
    private fun unpair() = AlertDialog.Builder(this).setTitle("One more step").setMessage("Day Notes no longer uses this mic, but your phone is still paired with it. In Bluetooth settings, open Day Notes Mic and tap Forget or Unpair.")
        .setPositiveButton("Open Bluetooth settings") { _, _ -> try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: android.content.ActivityNotFoundException) {} }.setNegativeButton("Later", null).show()
    private fun stopDay() {
        // With the wireless mic it never stops listening: this recording is saved and the next one begins. Pause turns it off.
        if (!RecorderService.phoneToo && State.recording) { RecorderService.send(this, RecorderService.NEXT); Toast.makeText(this, "Saved. A new recording has started.", Toast.LENGTH_LONG).show(); return }
        RecorderService.send(this, RecorderService.STOP); today(); go(2) }
    private fun today() { day = Store.dayKey(System.currentTimeMillis()) }
    private fun go(t: Int) { if (t != tab) Audio.stop(); tab = t; shown = "" ; refresh() }

    private fun refresh() {
        val now = Store.dayKey(System.currentTimeMillis())
        if (now != today) { if (day == today) day = now; today = now }
        val key = "$tab|$day|$today|${State.version}|${State.recording}|${State.waiting}|${State.active}|${State.working.isNotEmpty()}|${State.recordNote}|$open|$told|${Audio.playing}|${Audio.paused}|${if (tab == 3) Store.pending().size else 0}"
        if (key != shown && !dragging) { shown = key; rebuild() }
        if (!dragging) seek?.let { it.progress = Audio.pos.toInt(); seekAt?.text = clock(Audio.pos) }
        progress?.text = State.working
        BoardMic.look(); micBattery.update(BoardMic.batteryKnown, BoardMic.percent, BoardMic.plugged, BoardMic.charging)
        if (tab != 0) return
        val on = State.recording && !State.waiting
        rec.update(on, State.working.isNotEmpty(), State.level); status.setTextColor(if (on) p.live else p.accent)
        val ms = State.recordedMs + if (on) SystemClock.elapsedRealtime() - State.since else 0
        timer.text = if (State.active) "%d:%02d:%02d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60) else greeting()
        status.text = when {
            State.waiting -> if (BoardMic.keeping) "Wireless mic is away and saving" else "Waiting for the wireless mic"
            on -> (if (State.speech) "Hearing speech" else "Listening") + if (State.source.isEmpty()) "" else "  \u00B7  ${State.source}"
            State.active -> State.recordNote.ifEmpty { "Paused" }
            State.working.isNotEmpty() -> State.working
            else -> State.recordNote.ifEmpty { if (BoardMic.paired && !Store.auto) "Off. Tap to record whenever the mic is near" else "Ready for live recording" }
        }
        pause.text = if (State.waiting) "Turn off" else if (on) "Pause" else "Resume"; rec.contentDescription = if (on && BoardMic.paired) "Save and start a new recording" else if (on) "Stop recording" else if (State.waiting) "Waiting for the wireless mic" else "Start live recording"; pause.visibility = if (State.active) View.VISIBLE else View.INVISIBLE
        mark.visibility = if (on || State.waiting && BoardMic.keeping) View.VISIBLE else View.GONE
    }

    private fun greeting() = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) { in 5..11 -> "Good morning"; in 12..16 -> "Good afternoon"; else -> "Good evening" }

    private fun rebuild() {
        progress = null; seek = null; seekAt = null
        title.text = listOf(fmt("EEE, d MMMM", System.currentTimeMillis()), "To do", "Summaries", "Recordings")[tab]
        nav.removeAllViews()
        listOf("Record", "To do", "Summaries", "Recordings").forEachIndexed { i, t ->
            nav.addView(text(t, 14f, if (i == tab) p.text else p.sub, i == tab).apply { gravity = Gravity.CENTER; isSelected = i == tab; background = ripple(Color.TRANSPARENT, 0); setOnClickListener { go(i) } }, lp(0, MATCH, 1f))
        }
        val old = (body.getChildAt(0) as? ScrollView)?.takeIf { it.tag == tab }?.scrollY ?: 0
        body.removeAllViews()
        if (tab == 0) {
            body.addView(recordPage)
            teach.visibility = if (Voice.known || State.active || !Voice.available) View.GONE else View.VISIBLE
            battery.visibility = if (getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE
            return
        }
        val list = column().apply { setPadding(dp(20), dp(4), dp(20), dp(24)) }
        when (tab) { 1 -> todoPage(list); 2 -> summaryPage(list); else -> recordingsPage(list) }
        val sv = ScrollView(this).apply { tag = tab; isFillViewport = true; addView(list) }
        val to = jumpTo; jumpTo = null; body.addView(sv); sv.post { sv.scrollTo(0, to?.top ?: old) }
    }

    private fun empty(list: LinearLayout, t: String) = list.addView(text(t, 16f, p.sub).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f); setPadding(dp(24), 0, dp(24), dp(60)) }, lp(MATCH, 0, 1f))
    private fun showProgress(list: LinearLayout) {
        if (State.working.isEmpty()) return
        progress = text(State.working, 15f, p.sub)
        list.addView(column().apply {
            background = outlined(14); setPadding(dp(20), dp(18), dp(20), dp(8))
            addView(progress); addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(p.accent) }, lp(MATCH, WRAP, top = 6))
            addView(link("Cancel", p.sub) { RecorderService.send(this@MainActivity, RecorderService.CANCEL) }, lp(WRAP, WRAP))
        }, lp(MATCH, WRAP, bottom = 14))
    }

    private fun todoPage(list: LinearLayout) {
        showProgress(list)
        val all = Notes.days().flatMap { d -> Notes.read(d).flatMap { t -> t.todos.map { Triple(d, t, it) } } }
            .filter { !it.third.done || it.first == today }.sortedWith(compareBy({ it.third.done }, { -it.third.time }))
        if (all.isEmpty()) return empty(list, "Nothing to do yet.\nPromises from your conversations show up here after you tap Stop.")
        for ((name, mine) in listOf("For me" to true, "Waiting on others" to false)) {
            val part = all.filter { it.third.mine == mine }
            if (part.isEmpty()) continue
            list.addView(text(name, 14f, p.sub, true), lp(MATCH, WRAP, top = 10, bottom = 8))
            for ((d, talk, t) in part) list.addView(LinearLayout(this).apply {
                background = outlined(12); setPadding(dp(6), dp(8), dp(18), dp(8)); gravity = Gravity.CENTER_VERTICAL
                addView(Tick(context, p, t.done).apply {
                    contentDescription = if (t.done) "Mark as not done" else "Mark as done"
                    setOnClickListener { Notes.edit(d, t.time, t.task) { it.done = !it.done } }
                }, lp(dp(48), dp(48)))
                addView(column().apply {
                    addView(text(t.task, 16f, if (t.done) p.sub else p.text).apply { if (t.done) paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG })
                    val said = if (d == today) "" else "said ${dayName(d)}"
                    val sub = listOf(talk.client, t.due, said).filter { it.isNotEmpty() }.joinToString("  \u00B7  ")
                    if (sub.isNotEmpty()) addView(text(sub, 13f, p.sub), lp(MATCH, WRAP, top = 2))
                }, lp(0, WRAP, 1f))
                setOnClickListener { AlertDialog.Builder(context).setTitle("Said at ${fmt("h:mm a, d MMM", t.time)}").setView(ScrollView(context).apply { addView(quote(d, t)) }).setPositiveButton("Close", null)
                    .setNeutralButton(if (t.mine) "Not mine, waiting on others" else "This is for me") { _, _ -> Notes.edit(d, t.time, t.task) { it.mine = !it.mine } }.show() }
            }, lp(MATCH, WRAP, bottom = 8))
        }
    }

    private fun length(ms: Long) = (ms / 1000).let { if (it < 60) "$it sec" else if (it < 3600) "${it / 60} min ${it % 60} sec" else "${it / 3600} h ${it / 60 % 60} min" }
    private var seek: SeekBar? = null; private var seekAt: TextView? = null; private var dragging = false
    private fun clock(ms: Long) = (ms / 1000).let { if (it < 3600) "%d:%02d".format(it / 60, it % 60) else "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) }
    private fun recordingsPage(list: LinearLayout) {
        val all = Audio.recordings()
        if (State.recording && !State.waiting) list.addView(text("\u25CF  Recording now", 15f, p.live, true), lp(MATCH, WRAP, bottom = 10))
        if (all.isEmpty()) return empty(list, if (Audio.hours == 0) "Audio is not kept. Turn on Keep audio in the menu to see recordings here." else "No recordings yet.\nThey show up here as soon as someone speaks while Day Notes is recording.")
        list.addView(text((if (all.size == 1) "1 recording" else "${all.size} recordings") + "  \u00B7  " + if (Audio.hours == Audio.ALWAYS) "kept until you delete them" else "kept for ${kept(Audio.hours).lowercase()}", 14f, p.sub), lp(MATCH, WRAP, bottom = 10))
        var d = ""
        for (x in all) {
            val k = Store.dayKey(x.start)
            if (k != d) { d = k; list.addView(text(dayName(k), 14f, p.sub, true), lp(MATCH, WRAP, top = 10, bottom = 8)) }
            val mine = Audio.playing == x.start; val on = mine && !Audio.paused
            val row = LinearLayout(this).apply {
                setPadding(dp(8), dp(10), dp(18), dp(10)); gravity = Gravity.CENTER_VERTICAL; background = ripple(Color.TRANSPARENT, 12)
                contentDescription = (if (on) "Pause" else "Play") + " recording from ${fmt("h:mm a", x.start)}"
                addView(text(if (on) "\u275A\u275A" else "\u25B6", if (on) 15f else 20f, if (on) p.live else p.accent).apply { gravity = Gravity.CENTER }, lp(dp(48), dp(48)))
                addView(column().apply {
                    addView(text("${fmt("h:mm a", x.start)} \u2013 ${fmt("h:mm a", x.end)}", 16f, bold = true))
                    addView(text("${length(x.speechMs)} of speech" + if (x.waiting > 0) "  \u00B7  writing text" else "", 13f, p.sub), lp(MATCH, WRAP, top = 2))
                    Store.read(k).firstOrNull { it.time >= x.start - 1000 && it.time <= x.end }?.let { addView(text(it.text, 13f, p.sub).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, lp(MATCH, WRAP, top = 2)) }
                }, lp(0, WRAP, 1f))
                setOnClickListener {
                    if (on) Audio.pause() else if (State.recording && !State.waiting && !BoardMic.live) Toast.makeText(context, "Pause recording first, or the phone will record its own speaker", Toast.LENGTH_LONG).show()
                    else if (mine) Audio.resume() else Audio.playAll(x)
                    refresh()
                }
            }
            list.addView(column().apply {
                background = outlined(12); addView(row, lp(MATCH, WRAP))
                if (mine) addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), 0, dp(18), dp(10))
                    val t = text(clock(Audio.pos), 13f, p.sub).apply { fontFeatureSettings = "tnum" }; seekAt = t
                    addView(t)
                    addView(SeekBar(context).apply {
                        max = x.speechMs.toInt(); progress = Audio.pos.toInt(); contentDescription = "Position in the recording"
                        progressTintList = ColorStateList.valueOf(p.accent); thumbTintList = progressTintList; seek = this
                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(b: SeekBar, v: Int, user: Boolean) { if (user) { t.text = clock(v.toLong()); if (!dragging) Audio.seek(v.toLong()) } }
                            override fun onStartTrackingTouch(b: SeekBar) { dragging = true }
                            override fun onStopTrackingTouch(b: SeekBar) { dragging = false; Audio.seek(b.progress.toLong()) }
                        })
                    }, lp(0, dp(44), 1f))
                    addView(text(clock(x.speechMs), 13f, p.sub).apply { fontFeatureSettings = "tnum" })
                }, lp(MATCH, WRAP))
                if (mine) addView(link("Save a copy") { saveCopy(x) }, lp(WRAP, WRAP, bottom = 6))
            }, lp(MATCH, WRAP, bottom = 8))
        }
    }

    private fun saveCopy(x: Audio.Recording) = AlertDialog.Builder(this).setTitle("Save a copy?").setMessage("It goes to Downloads as a normal audio file that other apps can open. Unlike the recording in here, the copy is not encrypted.")
        .setPositiveButton("Save cleaned") { _, _ -> save(x, true) }.setNeutralButton("Save original") { _, _ -> save(x, false) }.setNegativeButton("Cancel", null).show()
    private fun save(x: Audio.Recording, clean: Boolean) { kotlin.concurrent.thread { val n = Audio.save(applicationContext, x, clean); runOnUiThread { Toast.makeText(this, if (n == null) "It could not be saved" else "Saved in Downloads: $n", Toast.LENGTH_LONG).show() } } }
    private fun summaryPage(list: LinearLayout) {
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(link("\u2039", p.text) { move(-1) }.apply { textSize = 24f; contentDescription = "Previous day" }); addView(text(dayName(day), 16f, bold = true).apply { gravity = Gravity.CENTER }, lp(0, WRAP, 1f))
            addView(link("\u203A", if (day < today) p.text else p.line) { move(1) }.apply { textSize = 24f; contentDescription = "Next day" })
        }, lp(MATCH, WRAP, bottom = 8))
        showProgress(list)
        val talks = Notes.read(day); val marks = Store.marks(day)
        val waiting = if (State.working.isEmpty() && !State.active) Summarizer.pending() else 0
        if (State.recordNote.isNotEmpty() && !State.active) list.addView(text(State.recordNote, 14f, p.red), lp(MATCH, WRAP, bottom = 8))
        if (waiting > 0) list.addView(link(if (waiting == 1) "Summarise 1 conversation" else "Summarise $waiting conversations") { RecorderService.send(this, RecorderService.NOTES) }.apply { background = ripple(p.card, 24) }, lp(MATCH, WRAP, bottom = 14))
        if (talks.isEmpty()) { if (State.working.isEmpty() && waiting == 0) empty(list, if (State.active && Store.auto && BoardMic.paired) "Each conversation shows up here a while after it ends." else if (State.active) "Tap Stop at the end of the day to get your summaries." else "No conversations on this day."); return }
        val lines = Store.read(day); val shelf = Audio.shelf()
        for (k in Notes.conversations(talks)) list.addView(column().apply {
            background = outlined(14); setPadding(dp(20), dp(18), dp(20), dp(18))
            val from = k.first().start; val to = k.last().end; val who = Names.join(k.map { it.client }); val title = k.maxByOrNull { it.end - it.start }!!.title
            val shown = from in open
            if (jump == from) { jump = 0; jumpTo = this }
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(48)
                contentDescription = if (shown) "Close summary from ${fmt("h:mm a", from)}" else "Open summary from ${fmt("h:mm a", from)}"
                addView(column().apply {
                    addView(text("${fmt("h:mm", from)} \u2013 ${fmt("h:mm a", to)}", 13f, p.sub))
                    addView(text(who.ifEmpty { title }, 20f, bold = true), lp(MATCH, WRAP, top = 4))
                    if (who.isNotEmpty()) addView(text(title, 15f, p.sub), lp(MATCH, WRAP, top = 2))
                }, lp(0, WRAP, 1f))
                addView(text(if (shown) "\u25B2" else "\u25BC", 16f, p.accent).apply { gravity = Gravity.CENTER }, lp(dp(44), dp(44)))
                setOnClickListener { if (open.remove(from)) { if (told.remove(from)) Audio.stop() } else open += from; refresh() }
            }, lp(MATCH, WRAP))
            if (!shown) return@apply
            val at = marks.filter { it in from..to + 60_000 }.map { m -> m to lines.lastOrNull { it.time <= m && m - it.time < 60_000 } }.distinctBy { it.second?.time ?: it.first }
            if (at.isNotEmpty()) addView(text("Bookmarked", 14f, p.accent, true), lp(MATCH, WRAP, top = 14))
            for ((m, l) in at) addView(text("${fmt("h:mm a", m)}  Nothing was said just before this", 16f).apply { if (l != null) { text = playable("${fmt("h:mm a", m)}  ${if (l.name.isEmpty()) "" else l.name + ": "}${l.text}", l, shelf); selectable() } }, lp(MATCH, WRAP, top = 6))
            val labelled = k.any { it.me.isNotEmpty() }
            for ((head, pts, color) in listOf(Triple("You said", k.flatMap { it.me }, p.accent), Triple(if (labelled) "Others said" else "What was said", k.flatMap { it.others }, p.live))) {
                if (pts.isEmpty()) continue
                addView(text(head, 14f, color, true), lp(MATCH, WRAP, top = 14))
                for (pt in pts) addView(LinearLayout(context).apply { addView(text("\u2022", 16f, color), lp(dp(16), WRAP)); addView(text(pt, 16f).apply { setLineSpacing(0f, 1.15f) }, lp(0, WRAP, 1f)) }, lp(MATCH, WRAP, top = 6))
            }
            val n = k.flatMap { it.todos }.count { !it.done }
            if (n > 0) addView(text(if (n == 1) "1 to-do" else "$n to-dos", 14f, p.accent, true).apply { minHeight = dp(40); gravity = Gravity.CENTER_VERTICAL; setOnClickListener { go(1) } }, lp(WRAP, WRAP, top = 6))
            val full = from in told
            fun hide(t: String, up: Boolean) = addView(link(t) { if (told.remove(from)) { Audio.stop(); if (up) jump = from } else told += from; refresh() }.apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, 0) }, lp(MATCH, dp(48), top = 6))
            hide(if (full) "Hide transcript  \u25B2" else "Show transcript  \u25BC", false)
            if (full) {
                for (l in lines.filter { it.time in from..to }) addView(text("", 14f, if (l.who == "m") p.accent else p.sub).apply { text = playable("${fmt("h:mm", l.time)}  ${if (l.name.isEmpty()) "" else l.name + ": "}${l.text}", l, shelf); selectable() }, lp(MATCH, WRAP, top = 8))
                hide("Hide transcript  \u25B2", true)
            }
            addView(link(if (who.isEmpty()) "Add names" else "Change names", p.sub) { names(k, who) }.apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, 0) }, lp(MATCH, dp(48)))
        }, lp(MATCH, WRAP, bottom = 12))
    }

    private fun names(k: List<Talk>, who: String) {
        val d = day
        val e = EditText(this).apply { setText(who); hint = "Names, separated by commas"; setSingleLine(); imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING }
        AlertDialog.Builder(this).setTitle("Who was in this conversation?").setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(e) }).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> Notes.rename(d, k.map { it.start }, e.text.toString().trim()) }.show()
    }

    private fun move(n: Int) {
        val c = Calendar.getInstance().apply { timeInMillis = dayMs(day); add(Calendar.DATE, n) }
        val d = Store.dayKey(c.timeInMillis)
        if (d <= today) { day = d; refresh() }
    }

    private fun menu(v: View) = PopupMenu(this, v).apply {
        val items = listOfNotNull(if (BoardMic.supported) (if (BoardMic.paired) "Wireless mic: paired" else "Connect wireless mic") to { wireless() } else null, "Full transcript" to { transcript() }, "Search" to { search() }, (if (Voice.known) "My voice" else "Teach it my voice") to { voice() }, "Share ${dayName(day).lowercase()}" to { share() },
            "Reduce noise in playback: ${if (Store.cleanSound) "on" else "off"}" to { Store.cleanSound = !Store.cleanSound; if (Audio.playing != 0L && !Audio.paused) Audio.resume() }, "Wireless mic log" to { micLog() }, "Speech model: ${Store.model ?: "none"}" to { pickModel() }, "Keep audio: ${kept(Audio.hours).lowercase()}" to { keepAudio() }, "Keep screen on: ${if (Store.keepScreenOn) "on" else "off"}" to { keepScreen() }, "Delete ${dayName(day).lowercase()}" to { delete() })
        items.forEachIndexed { i, x -> menu.add(0, i, i, x.first) }
        setOnMenuItemClickListener { items[it.itemId].second(); true }
    }.show()

    /** Puts "Play" in front of a line whose sound is still there. */
    private fun playable(s: String, l: Line, shelf: Audio.Shelf): CharSequence = if (shelf.find(l) == null) s else android.text.SpannableStringBuilder("\u25B6 Play  ").apply {
        setSpan(object : android.text.style.ClickableSpan() {
            override fun onClick(v: View) = play(l)
            override fun updateDrawState(d: android.text.TextPaint) { d.color = p.live }
        }, 0, 6, 0); append(s)
    }
    private fun play(l: Line) {
        // The mic would hear it and write it down again
        if (State.recording && !State.waiting) Toast.makeText(this, "Pause recording first, or it would be recorded again", Toast.LENGTH_LONG).show()
        else if (!Audio.play(l)) Toast.makeText(this, "The audio of this line is no longer there", Toast.LENGTH_SHORT).show()
    }
    private fun TextView.selectable() {
        setTextIsSelectable(true)
        movementMethod = object : android.text.method.ArrowKeyMovementMethod() { // the usual one for links switches selecting off
            override fun onTouchEvent(w: TextView, t: android.text.Spannable, e: android.view.MotionEvent): Boolean {
                if (e.action == android.view.MotionEvent.ACTION_UP && e.eventTime - e.downTime < 400) {
                    val i = w.getOffsetForPosition(e.x, e.y)
                    t.getSpans(i, i, android.text.style.ClickableSpan::class.java).firstOrNull { i < t.getSpanEnd(it) }?.let { it.onClick(w); return true }
                }
                return super.onTouchEvent(w, t, e)
            }
        }
    }
    private fun quote(d: String, t: Todo) = text("", 16f).apply {
        val l = Store.read(d).find { it.time == t.time }
        text = if (l == null) t.quote else playable(t.quote, l, Audio.shelf()); selectable(); setPadding(dp(24), dp(12), dp(24), dp(12))
    }
    private fun said(lines: List<Line>, f: String, none: String): CharSequence {
        if (lines.isEmpty()) return none
        val shelf = Audio.shelf()
        return android.text.SpannableStringBuilder().apply { lines.forEachIndexed { i, l -> if (i > 0) append("\n\n"); append(playable("${fmt(f, l.time)}  ${l.name}\n${l.text}", l, shelf)) } }
    }
    private fun micLog() {
        val from = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).parse(day)!!.time; val d = MicLog.day(from, from + 86_400_000)
        val b = StringBuilder("Sound arrived for ${length(d.onMs)}\n")
        b.append(if (d.gaps.isEmpty()) "No gaps" else "${d.gaps.size} ${if (d.gaps.size == 1) "gap" else "gaps"}, ${length(d.gaps.sumOf { it.second - it.first })} in total").append("\n")
        d.gaps.reversed().forEach { (a, z, why) -> b.append("\n${fmt("h:mm:ss a", a)}").append(if (a == z) "" else " \u2013 ${fmt("h:mm:ss a", z)}  (${length(z - a)})").append("\n$why\n") }
        textDialog("Wireless mic, ${dayName(day)}", if (d.onMs == 0L && d.gaps.isEmpty()) "Nothing from the wireless mic on this day." else b.toString())
    }
    private fun kept(h: Int) = if (h == Audio.ALWAYS) "Until I delete it" else if (h == 0) "Delete at once" else "$h hours"
    private fun keepAudio() {
        AlertDialog.Builder(this).setTitle("Keep audio to check lines by ear?").setSingleChoiceItems(Audio.CHOICES.map { kept(it) }.toTypedArray(), Audio.CHOICES.indexOf(Audio.hours)) { d, i -> Audio.choose(Audio.CHOICES[i]); d.dismiss()
            Toast.makeText(this, if (i == 0) "Audio is deleted once it is text. What was kept is gone too." else "Audio stays on this phone, encrypted, " + if (Audio.CHOICES[i] == Audio.ALWAYS) "until you delete it" else "for ${kept(Audio.CHOICES[i])}", Toast.LENGTH_LONG).show() }.setNegativeButton("Cancel", null).show()
    }

    private fun textDialog(t: String, body: CharSequence) {
        val tv = text("", 15f).apply { text = body; selectable(); setPadding(dp(24), dp(12), dp(24), dp(12)); setLineSpacing(0f, 1.2f) }
        AlertDialog.Builder(this).setTitle(t).setView(ScrollView(this).apply { addView(tv) }).setPositiveButton("Close", null).show()
    }
    private fun transcript() = textDialog("Transcript, ${dayName(day)}", said(Store.read(day), "h:mm a", "Nothing recorded on this day."))
    private fun search() {
        val e = EditText(this).apply { hint = "Word or name"; setSingleLine(); imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING }
        AlertDialog.Builder(this).setTitle("Search all transcripts").setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(e) }).setNegativeButton("Cancel", null)
            .setPositiveButton("Search") { _, _ ->
                val q = e.text.toString().trim()
                if (q.isNotEmpty()) textDialog(q, said(Store.search(q), "d MMM, h:mm a", "No matches. Transcripts are in Hindi script when the Fast model is used."))
            }.show()
    }
    private fun pickModel() {
        val n = Store.modelNames().toTypedArray()
        val about = n.map { when (it) { "Fast" -> if (Store.hasEnglish) "Fast: live, writes Hindi, Hinglish and English" else "Fast: live, Hindi script"; "Accurate" -> "Accurate: slow, Hinglish in English letters"; else -> it } }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Speech model").setItems(about) { _, i -> Store.prefs.edit().putString("model", n[i]).apply() }.show()
    }
    private fun keepScreen() {
        if (Store.keepScreenOn) { Store.prefs.edit().putBoolean("screen", false).apply(); return }
        AlertDialog.Builder(this).setTitle("Keep the screen on?").setMessage("Recording and summaries already keep running with the screen off.\n\nWith this on, the screen stays lit (dimmed) while Day Notes is open and working. It uses more battery, and the phone will not lock itself during that time.")
            .setPositiveButton("Keep it on") { _, _ -> Store.prefs.edit().putBoolean("screen", true).apply() }.setNegativeButton("Cancel", null).show()
    }
    private fun share() {
        val t = Notes.conversations(Notes.read(day)).joinToString("\n\n") { k ->
            fun part(h: String, l: List<String>) = if (l.isEmpty()) "" else "\n$h:\n" + l.joinToString("\n") { "- $it" }
            "${fmt("h:mm a", k.first().start)}  ${Names.join(k.map { it.client }).ifEmpty { k.first().title }}" + part("Me", k.flatMap { it.me }) + part("Others", k.flatMap { it.others }) +
                k.flatMap { it.todos }.joinToString("") { "\n[${if (it.done) "x" else " "}] ${if (it.mine) "Me" else "Them"}: ${it.task}${if (it.due.isEmpty()) "" else " (${it.due})"}" }
        }
        if (t.isEmpty()) return Toast.makeText(this, "No summaries for this day yet", Toast.LENGTH_SHORT).show()
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Day Notes $day").putExtra(Intent.EXTRA_TEXT, t), "Share"))
    }
    private fun delete() {
        val d = day
        AlertDialog.Builder(this).setTitle("Delete ${dayName(d).lowercase()}?").setMessage("This removes the transcript, audio, summaries and to-dos for $d. It cannot be undone.")
            .setPositiveButton("Delete") { _, _ -> Store.deleteDay(d) }.setNegativeButton("Cancel", null).show()
    }
    @SuppressLint("BatteryLife")
    private fun askBattery() = startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
}
