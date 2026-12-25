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
    private var next = -1; private var got = 0; private var lost = 0
    private var part = ShortArray(0); private var at = 0
    /** True while sound is arriving. */
    val live get() = heard != 0L && SystemClock.elapsedRealtime() - heard < 3000

    private fun packet(b: ByteArray) {
        if (b.size != Adpcm.BYTES) return
        val n = Adpcm.number(b)
        val miss = if (next < 0) 0 else (n - next) and 0xffff
        if (miss in 1..25) repeat(miss) { q.offer(ShortArray(Adpcm.SAMPLES)) } // keep short gaps the right length
        if (next >= 0) lost += miss
        next = (n + 1) and 0xffff
        if (!q.offer(Adpcm.decode(b))) { q.clear(); q.offer(Adpcm.decode(b)) }
        heard = SystemClock.elapsedRealtime()
        if (++got % 3000 == 0) Log.i("DayNotes", "wireless mic: $got packets, $lost lost, ${q.size} waiting")
    }

    /** Fills buf. False when nothing came for 3 seconds. Used by one thread at a time. */
    fun read(buf: ShortArray): Boolean {
        var o = 0
        while (o < buf.size) {
            if (at >= part.size) { part = q.poll(3, TimeUnit.SECONDS) ?: return false; at = 0 }
            val k = minOf(buf.size - o, part.size - at)
            part.copyInto(buf, o, at, at + k); o += k; at += k
        }
        return true
    }

    // Connection
    private var gatt: BluetoothGatt? = null
    @Volatile private var want = false
    private var wasOn = true

    fun begin(): Boolean {
        if (!supported || !paired || !allowed) return false
        h.post { if (!want) { want = true; wasOn = bluetoothOn; connect(); h.postDelayed(watch, 5000) } }
        return true
    }
    fun end() { h.post { want = false; h.removeCallbacksAndMessages(null); close() } }
    fun waitLive(ms: Long): Boolean { val t = SystemClock.elapsedRealtime(); while (!live && SystemClock.elapsedRealtime() - t < ms) Thread.sleep(50); return live }

    private fun close() { try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}; gatt = null; heard = 0 }
    private fun connect() {
        close(); if (!want || !bluetoothOn) return
        val a = address ?: return
        try { gatt = adapter!!.getRemoteDevice(a).connectGatt(app, true, callback, BluetoothDevice.TRANSPORT_LE) } catch (e: Exception) { Log.w("DayNotes", "wireless mic", e) }
    }
    private fun again(ms: Long) = h.postDelayed({ if (want) connect() }, ms)
    /** Bluetooth being switched off and on ends the wait for the mic, so start it again. */
    private val watch = object : Runnable { override fun run() {
        if (!want) return
        val on = bluetoothOn
        if (on && !wasOn) connect() else if (!on) heard = 0
        wasOn = on; h.postDelayed(this, 5000)
    } }

    private val callback = object : BluetoothGattCallback() {
        private fun mine(g: BluetoothGatt, f: () -> Unit) = h.post { if (g === gatt) f() }
        private fun retry(g: BluetoothGatt, why: String) = mine(g) { Log.i("DayNotes", "wireless mic: $why"); close(); again(2000) }
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, s: Int) {
            if (s == BluetoothProfile.STATE_CONNECTED) mine(g) { if (!g.requestMtu(247)) retry(g, "mtu refused") } else if (s == BluetoothProfile.STATE_DISCONNECTED) retry(g, "disconnected $status")
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { mine(g) { if (mtu < Adpcm.BYTES + 3 || !g.discoverServices()) retry(g, "mtu $mtu") } }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { mine(g) {
            val c = g.getService(SVC)?.getCharacteristic(AUDIO); val d = c?.getDescriptor(CCCD)
            if (c == null || d == null) return@mine Unit.also { retry(g, "not our mic") }
            q.clear(); next = -1; got = 0; lost = 0
            g.setCharacteristicNotification(c, true)
            @Suppress("DEPRECATION") run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; if (!g.writeDescriptor(d)) retry(g, "subscribe refused") }
        } }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) retry(g, "subscribe failed $status") else Log.i("DayNotes", "wireless mic connected")
        }
        @Deprecated("Deprecated in Java") @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { if (g === gatt) packet(c.value) }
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
    fun forget() {
        val a = address ?: return
        end(); Store.prefs.edit().remove("mic").apply()
        try { val d = adapter!!.getRemoteDevice(a); d.javaClass.getMethod("removeBond").invoke(d) } catch (e: Exception) { Log.i("DayNotes", "unpair in Bluetooth settings", e) }
    }
}
