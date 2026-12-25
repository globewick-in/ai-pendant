package com.local.aipendant.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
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
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import androidx.core.app.NotificationCompat
import com.local.aipendant.ai.LiveTranscriber
import com.local.aipendant.ai.LiveUiState
import com.local.aipendant.audio.AdpcmDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class PendantState(
    val status: String = "Idle",
    val connected: Boolean = false,
    val mode: Char = 'A',
    val packetsReceived: Long = 0,
    val packetsDropped: Long = 0,
    val currentFile: String? = null,
    val bookmarksCount: Int = 0,
    val noiseFloor: Int = 0
)

/**
 * Always-on Foreground BLE Service.
 *   - Auto-scans for AI-Pendant (19b10000-...)
 *   - Auto-reconnects on drop with exponential backoff
 *   - Chains CCCD descriptor writes properly (Audio -> Status -> initial mode)
 *   - Supports both legacy and API 33+ BluetoothGatt callbacks
 *   - Periodically updates WAV header so recordings remain playable even if killed
 *   - Zero network / zero cloud (app does not request INTERNET permission)
 */
@SuppressLint("MissingPermission")
class PendantBleService : Service() {

    companion object {
        val SVC_UUID: UUID = UUID.fromString("19b10000-e8f2-537e-4f6c-d104768a1214")
        val AUDIO_UUID: UUID = UUID.fromString("19b10001-e8f2-537e-4f6c-d104768a1214")
        val CTRL_UUID: UUID = UUID.fromString("19b10002-e8f2-537e-4f6c-d104768a1214")
        val STATUS_UUID: UUID = UUID.fromString("19b10003-e8f2-537e-4f6c-d104768a1214")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val CHANNEL_ID = "ai_pendant_ble"
        private const val NOTIF_ID = 1001
    }

    inner class LocalBinder : Binder() {
        fun service(): PendantBleService = this@PendantBleService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(PendantState())
    val state: StateFlow<PendantState> = _state

    private lateinit var liveTranscriber: LiveTranscriber
    val liveState: StateFlow<LiveUiState> get() = liveTranscriber.state

    private var gatt: BluetoothGatt? = null
    private var ctrlChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var wavWriter: RandomAccessFile? = null
    private var wavDataBytes: Long = 0
    private var lastSeq: Int? = null
    private var retryDelayMs = 1500L
    private var isStopping = false
    private var scanning = false

    override fun onCreate() {
        super.onCreate()
        liveTranscriber = LiveTranscriber(applicationContext)
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                buildNotification("Scanning for AI-Pendant..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_ID, buildNotification("Scanning for AI-Pendant..."))
        }
        startScan()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        isStopping = true
        stopScan()
        closeSession()
        liveTranscriber.release()
        gatt?.close()
        gatt = null
        scope.cancel()
        super.onDestroy()
    }

    fun sendMode(cmd: Char) {
        val g = gatt ?: return
        val c = ctrlChar ?: return
        val payload = byteArrayOf(cmd.code.toByte())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            c.value = payload
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
        if (cmd != 'B') {
            _state.value = _state.value.copy(mode = cmd)
        }
    }

    fun setLiveEnabled(on: Boolean) = liveTranscriber.setEnabled(on)
    fun setLiveConfig(task: String, language: String) = liveTranscriber.setConfig(task, language)
    fun renameLiveSpeaker(speakerId: String, name: String) = liveTranscriber.renameSpeaker(speakerId, name)
    fun clearLiveTranscript() = liveTranscriber.resetSession()

    fun startNewRecordingFile() {
        synchronized(this) {
            openNewSession()
        }
    }

    fun recordingsDir(): File = File(filesDir, "recordings").apply { mkdirs() }

    private fun startScan() {
        if (isStopping || scanning) return
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        val scanner = adapter.bluetoothLeScanner ?: run {
            _state.value = _state.value.copy(status = "Turn on Bluetooth")
            return
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC_UUID)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        _state.value = _state.value.copy(status = "Scanning for AI-Pendant...", connected = false)
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        try {
            adapter.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            stopScan()
            _state.value = _state.value.copy(status = "Connecting...")
            gatt = result.device.connectGatt(this@PendantBleService, false, gattCallback)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            _state.value = _state.value.copy(status = "Scan failed ($errorCode) — retrying")
            scheduleReconnect()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                retryDelayMs = 1500L
                _state.value = _state.value.copy(status = "Connected — discovering...", connected = true)
                updateNotification("Connected to AI-Pendant (Local only)")
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(this@PendantBleService) { closeSession() }
                g.close()
                if (gatt === g) gatt = null
                ctrlChar = null
                statusChar = null
                _state.value = _state.value.copy(status = "Disconnected — retrying", connected = false)
                updateNotification("Reconnecting to AI-Pendant...")
                scheduleReconnect()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(SVC_UUID) ?: run {
                _state.value = _state.value.copy(status = "Service not found")
                return
            }
            ctrlChar = svc.getCharacteristic(CTRL_UUID)
            statusChar = svc.getCharacteristic(STATUS_UUID)
            val audio = svc.getCharacteristic(AUDIO_UUID)
            if (audio != null) {
                enableNotify(g, audio)
            } else if (statusChar != null) {
                enableNotify(g, statusChar!!)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val charUuid = descriptor.characteristic.uuid
            if (charUuid == AUDIO_UUID) {
                val stCh = statusChar
                if (stCh != null) {
                    enableNotify(g, stCh)
                    return
                }
            }
            // All notifications enabled — start session & sync mode
            synchronized(this@PendantBleService) { openNewSession() }
            _state.value = _state.value.copy(status = "Listening (Auto-VAD)")
            updateNotification("AI-Pendant: Listening (Local only)")
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            dispatchCharacteristicValue(characteristic.uuid, value)
        }

        @Deprecated("Legacy API < 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: return
            dispatchCharacteristicValue(characteristic.uuid, bytes)
        }
    }

    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(CCCD_UUID) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    private fun dispatchCharacteristicValue(uuid: UUID, bytes: ByteArray) {
        if (uuid == AUDIO_UUID) {
            handleAudioPacket(bytes)
        } else if (uuid == STATUS_UUID && bytes.isNotEmpty()) {
            val stText = when (bytes[0].toInt().toChar()) {
                'S' -> "Speech (Recording)"
                'C' -> "Continuous Recording"
                'P' -> "Paused"
                else -> "Listening (Auto-VAD)"
            }
            val nf = if (bytes.size >= 6) {
                (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8)
            } else {
                _state.value.noiseFloor
            }
            _state.value = _state.value.copy(status = stText, noiseFloor = nf)
            updateNotification("AI-Pendant: $stText")
        }
    }

    private fun handleAudioPacket(bytes: ByteArray) {
        val decoded = AdpcmDecoder.decodePacket(bytes) ?: return
        val prev = lastSeq
        var dropDelta = 0L
        if (prev != null) {
            val gap = (decoded.seq - prev) and 0xFF
            if (gap > 1) dropDelta = (gap - 1).toLong()
        }
        lastSeq = decoded.seq

        // Feed real-time offline transcriber + speaker detection (non-blocking)
        liveTranscriber.feed(decoded.pcmSamples)

        val curCount: Long
        synchronized(this) {
            val w = wavWriter ?: return
            w.seek(44 + wavDataBytes)
            w.write(decoded.pcmBytesLE)
            wavDataBytes += decoded.pcmBytesLE.size
            curCount = _state.value.packetsReceived + 1
            // Periodically patch header every 1s (50 pkts) so clip stays playable even if killed
            if (curCount % 50L == 0L) {
                writeWavHeader(w, wavDataBytes, AdpcmDecoder.SAMPLE_RATE, 1, 16)
            }
        }

        val cur = _state.value
        _state.value = cur.copy(
            packetsReceived = curCount,
            packetsDropped = cur.packetsDropped + dropDelta,
            bookmarksCount = cur.bookmarksCount + if (decoded.isBookmarked) 1 else 0
        )
    }

    private fun openNewSession() {
        closeSession()
        val ts = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val file = File(recordingsDir(), "pendant_$ts.wav")
        val raf = RandomAccessFile(file, "rw")
        raf.write(ByteArray(44))
        wavWriter = raf
        wavDataBytes = 0
        lastSeq = null
        _state.value = _state.value.copy(
            currentFile = file.name,
            packetsReceived = 0,
            packetsDropped = 0,
            bookmarksCount = 0
        )
    }

    private fun closeSession() {
        val w = wavWriter ?: return
        wavWriter = null
        try {
            writeWavHeader(w, wavDataBytes, AdpcmDecoder.SAMPLE_RATE, 1, 16)
            w.close()
        } catch (_: Exception) {
        }
    }

    private fun writeWavHeader(raf: RandomAccessFile, dataLen: Long, sampleRate: Int, channels: Int, bits: Int) {
        val byteRate = sampleRate * channels * bits / 8
        val blockAlign = (channels * bits / 8).toShort()
        val totalLen = dataLen + 36
        raf.seek(0)
        raf.writeBytes("RIFF")
        raf.writeInt(Integer.reverseBytes(totalLen.toInt()))
        raf.writeBytes("WAVEfmt ")
        raf.writeInt(Integer.reverseBytes(16))
        raf.writeShort(java.lang.Short.reverseBytes(1.toShort()).toInt())
        raf.writeShort(java.lang.Short.reverseBytes(channels.toShort()).toInt())
        raf.writeInt(Integer.reverseBytes(sampleRate))
        raf.writeInt(Integer.reverseBytes(byteRate))
        raf.writeShort(java.lang.Short.reverseBytes(blockAlign).toInt())
        raf.writeShort(java.lang.Short.reverseBytes(bits.toShort()).toInt())
        raf.writeBytes("data")
        raf.writeInt(Integer.reverseBytes(dataLen.toInt()))
    }

    private fun scheduleReconnect() {
        if (isStopping) return
        val delayMs = retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(15000L)
        scope.launch {
            delay(delayMs)
            startScan()
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AI Pendant BLE", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AI Pendant (Local Only)")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }
}
