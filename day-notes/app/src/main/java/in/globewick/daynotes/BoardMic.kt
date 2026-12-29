package `in`.globewick.daynotes

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** The wireless mic (firmware/DayNotesMic): pairing, staying connected while in use, and its sound. */
@SuppressLint("MissingPermission")
object BoardMic {
    private val SVC = UUID.fromString("c13bc353-7b37-42fc-80cb-75e17b674e79")
    private val AUDIO = UUID.fromString("44b33c6f-7ed8-4c7c-bfdd-8081ab402cb9")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    val PERMS = arrayOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT")

    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    fun init(c: Context) { app = c }

    val supported get() = Build.VERSION.SDK_INT >= 31 && app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    val allowed get() = PERMS.all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    private val adapter get() = app.getSystemService(BluetoothManager::class.java)?.adapter
    val bluetoothOn get() = adapter?.isEnabled == true
    private val address: String? get() = Store.prefs.getString("mic", null)
    val paired get() = address != null

    // Sound
    private val q = ArrayBlockingQueue<ShortArray>(500) // 10 s
    @Volatile private var heard = 0L
    private val lock = Any() // sound arrives on a Bluetooth thread, connecting happens on the main one
    private var next = -1; private var got = 0; private var lost = 0; private var dropped = 0
    private var part = ShortArray(0); private var at = 0 // the reader's own
    @Volatile private var round = 0; private var seen = 0 // round goes up with every connection
    /** True while sound is arriving. */
    val live get() = heard != 0L && SystemClock.elapsedRealtime() - heard < 3000

    // Battery, as told by the mic: in its advert when idle, between the sound packets when in use
    @Volatile private var told = 0L
    @Volatile var percent = 0; private set
    @Volatile var plugged = false; private set
    @Volatile var charging = false; private set
    /** True while the battery reading is fresh. */
    val batteryKnown get() = paired && told != 0L && SystemClock.elapsedRealtime() - told < 45_000
    private fun battery(b: ByteArray) {
        percent = (b[0].toInt() and 0xff).coerceAtMost(100); plugged = b[1].toInt() and 1 != 0; charging = b[1].toInt() and 2 != 0
        told = SystemClock.elapsedRealtime()
    }
    private var looking: ScanCallback? = null; private var lookedAt = 0L
    /** Called often while the app is on screen. Listens for the mic's advert, and starts over when nothing comes. */
    fun look() {
        val now = SystemClock.elapsedRealtime()
        if (now - lookedAt < 20_000 || (looking != null && now - told < 20_000)) return
        if (!supported || !paired || !allowed || !bluetoothOn) return
        stopLooking(); lookedAt = now
        val a = address ?: return
        val cb = object : ScanCallback() { override fun onScanResult(t: Int, r: ScanResult) { r.scanRecord?.getManufacturerSpecificData(0xFFFF)?.let { if (it.size == 2) battery(it) } } }
        try { adapter?.bluetoothLeScanner?.startScan(listOf(ScanFilter.Builder().setDeviceAddress(a).build()), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), cb); looking = cb } catch (e: Exception) { Log.w("DayNotes", "battery", e) }
    }
    fun stopLooking() { looking?.let { try { adapter?.bluetoothLeScanner?.stopScan(it) } catch (_: Exception) {} }; looking = null; lookedAt = 0 }

    /** Everything that is not live sound. */
    private fun extra(b: ByteArray): Boolean { when (b.size) { 2 -> battery(b); Saved.PAGE -> Saved.page(b); Saved.INFO -> Saved.info(b); else -> return false }; return true }

    /** Forgets everything about the last connection, so the next one starts counting afresh. */
    private fun reset() = synchronized(lock) {
        if (got > 0) Log.i("DayNotes", "wireless mic: connection ended after $got packets, $lost lost, $dropped dropped")
        q.clear(); next = -1; got = 0; lost = 0; dropped = 0; heard = 0; round++
    }

    /** When the reader falls behind, only the oldest 20 ms goes. */
    private fun add(s: ShortArray) { while (!q.offer(s)) { q.poll(); if (dropped++ == 0) Log.w("DayNotes", "wireless mic: sound is not being read fast enough, dropping the oldest") } }

    private fun packet(g: BluetoothGatt, b: ByteArray) = synchronized(lock) {
        if (g !== gatt) return // a late packet from an old connection must not set the counter
        linked = SystemClock.elapsedRealtime()
        // The mic does not send silence, only a sign of life every second
        if (b.size == Adpcm.EVENT) {
            heard = linked; lastSound = heard
            val ago = ((b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8)) * if (b[0].toInt() == Adpcm.MARK_S) 1000L else 1L
            val t = System.currentTimeMillis() - ago
            if (b[0].toInt() != 0 && State.recording) kotlin.concurrent.thread { Store.mark(t) }
            return
        }
        if (extra(b) || b.size != Adpcm.BYTES) return
        val n = Adpcm.number(b)
        val miss = if (next < 0) 0 else (n - next) and 0xffff
        if (miss in 1..25) repeat(miss) { add(ShortArray(Adpcm.SAMPLES)) } // keep short gaps the right length
        if (next >= 0) lost += miss
        next = (n + 1) and 0xffff
        add(Adpcm.decode(b))
        heard = SystemClock.elapsedRealtime(); lastSound = heard
        if (++got % 3000 == 0) Log.i("DayNotes", "wireless mic: $got packets, $lost lost, $dropped dropped, ${q.size} waiting")
    }

    /** Fills buf. False when nothing came for half a second: silence as long as the mic is [live]. Used by one thread at a time. */
    fun read(buf: ShortArray): Boolean {
        var o = 0
        while (o < buf.size) {
            if (seen != round) { seen = round; part = ShortArray(0) ; at = 0 } // the rest of a packet from before a reconnect
            if (at >= part.size) { part = q.poll(500, TimeUnit.MILLISECONDS) ?: run { part = ShortArray(0); at = 0; if (o == 0) return false; buf.fill(0, o); return true }; at = 0 }
            val k = minOf(buf.size - o, part.size - at)
            part.copyInto(buf, o, at, at + k); o += k; at += k
        }
        return true
    }

    // Connection
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var want = false
    @Volatile private var linked = 0L // last sign of life of a connection, 0 when there is none
    private var wasOn = true

    /** True when sound came from it since recording started, so it is keeping sound itself now that it is away. */
    val keeping get() = lastSound != 0L && !live && SystemClock.elapsedRealtime() - lastSound < 16 * 60_000
    @Volatile private var lastSound = 0L
    val leftAt get() = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - lastSound) - 5000
    fun begin(): Boolean {
        lastSound = 0
        if (!supported || !paired || !allowed) return false
        h.post { if (!want) { want = true; wasOn = bluetoothOn; connect(); h.postDelayed(watch, 5000) } }
        return true
    }
    fun end() { h.post { want = false; h.removeCallbacksAndMessages(null); close() } }
    fun waitLive(ms: Long): Boolean { val t = SystemClock.elapsedRealtime(); while (!live && SystemClock.elapsedRealtime() - t < ms) Thread.sleep(50); return live }

    private fun close() { try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}; gatt = null; linked = 0; reset() }
    private fun connect() {
        close(); if (!want || !bluetoothOn) return
        val a = address ?: return; val ad = adapter ?: return
        try { gatt = ad.getRemoteDevice(a).connectGatt(app, true, callback, BluetoothDevice.TRANSPORT_LE) } catch (e: Exception) { Log.w("DayNotes", "wireless mic", e) }
    }
    private fun again(ms: Long) = h.postDelayed({ if (want) connect() }, ms)
    /** Bluetooth being switched off and on ends the wait for the mic, so start it again. */
    private val watch = object : Runnable { override fun run() {
        if (!want) return
        val on = bluetoothOn
        if (on && !wasOn) connect() else if (!on) heard = 0
        else if (linked != 0L && SystemClock.elapsedRealtime() - linked > 30_000) { Log.w("DayNotes", "wireless mic: connected but silent, connecting again"); connect() }
        wasOn = on; h.postDelayed(this, 5000)
    } }

    private val callback = object : BluetoothGattCallback() {
        private fun mine(g: BluetoothGatt, f: () -> Unit) = h.post { if (g === gatt) f() }
        private fun retry(g: BluetoothGatt, why: String) = mine(g) { Log.i("DayNotes", "wireless mic: $why"); close(); again(2000) }
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, s: Int) {
            // The phone may be asleep: keep it awake until sound flows, or until the next try is under way
            app.getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "daynotes:connect").acquire(30_000)
            if (s == BluetoothProfile.STATE_CONNECTED) mine(g) { linked = SystemClock.elapsedRealtime(); if (!g.requestMtu(247)) retry(g, "mtu refused") } else if (s == BluetoothProfile.STATE_DISCONNECTED) retry(g, "disconnected $status")
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { mine(g) { if (mtu < Adpcm.BYTES + 3 || !g.discoverServices()) retry(g, "mtu $mtu") } }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { mine(g) {
            val c = g.getService(SVC)?.getCharacteristic(AUDIO); val d = c?.getDescriptor(CCCD)
            if (c == null || d == null) return@mine Unit.also { retry(g, "not our mic") }
            reset()
            g.setCharacteristicNotification(c, true)
            @Suppress("DEPRECATION") run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; if (!g.writeDescriptor(d)) retry(g, "subscribe refused") }
        } }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) retry(g, "subscribe failed $status") else Log.i("DayNotes", "wireless mic connected")
        }
        @Deprecated("Deprecated in Java") @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { c.value?.let { packet(g, it) } }
    }

    // Pairing. done gets null when paired, or what went wrong.
    private var stopPairing: (() -> Unit)? = null
    fun cancelPairing() { stopPairing?.invoke(); stopPairing = null }
    fun pair(found: () -> Unit, done: (String?) -> Unit) {
        cancelPairing()
        val ad = adapter; val sc = ad?.bluetoothLeScanner ?: return done("Bluetooth is off. Turn it on and try again.")
        var dev: BluetoothDevice? = null; var over = false
        lateinit var finish: (String?) -> Unit
        val scan = object : ScanCallback() {
            override fun onScanResult(t: Int, r: ScanResult) { h.post {
                if (dev != null || over) return@post
                dev = r.device; try { sc.stopScan(this) } catch (_: Exception) {}
                found()
                if (r.device.bondState == BluetoothDevice.BOND_BONDED) finish(null) else if (!r.device.createBond()) finish("Pairing could not start. Try again.")
            } }
            override fun onScanFailed(e: Int) { h.post { finish("Bluetooth search failed ($e). Try again.") } }
        }
        val bond = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
            @Suppress("DEPRECATION") val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            if (dev == null || d?.address != dev?.address) return
            val s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0); val was = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, 0)
            if (s == BluetoothDevice.BOND_BONDED) finish(null) else if (s == BluetoothDevice.BOND_NONE && was == BluetoothDevice.BOND_BONDING) finish("The PIN was wrong or pairing was cancelled.")
        } }
        val late = Runnable { finish(if (dev == null) "The wireless mic was not found. Check that it is plugged in and close by." else "Pairing took too long. Try again.") }
        val clean = { over = true; h.removeCallbacks(late); try { sc.stopScan(scan) } catch (_: Exception) {}; try { app.unregisterReceiver(bond) } catch (_: Exception) {} }
        finish = { e -> if (!over) { clean(); stopPairing = null; if (e == null) Store.prefs.edit().putString("mic", dev!!.address).apply(); done(e) } }
        stopPairing = { clean() }
        app.registerReceiver(bond, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED) // sent by the system only
        h.postDelayed(late, 60_000)
        sc.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC)).build()), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
    }
    /** Android has no official way to unpair, so this can fail. False when the user has to finish in Bluetooth settings. */
    fun forget(): Boolean {
        val a = address ?: return true
        end(); Store.prefs.edit().remove("mic").apply(); told = 0
        return try {
            val d = adapter?.getRemoteDevice(a) ?: return false
            d.bondState == BluetoothDevice.BOND_NONE || d.javaClass.getMethod("removeBond").invoke(d) == true
        } catch (e: Exception) { Log.i("DayNotes", "could not unpair", e); false }
    }
}
