package at.jogit.bgeigie

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.random.Random

/**
 * Hält die Bluetooth-Verbindung zum BLEBee als Vordergrund-Service,
 * damit auch bei ausgeschaltetem Bildschirm weiter aufgezeichnet wird.
 */
@SuppressLint("MissingPermission")
class BgeigieService : Service() {

    companion object {
        val SVC: UUID = UUID.fromString("ef080d8c-c3be-41ff-bd3f-05a5f4795d7f")
        val RX: UUID = UUID.fromString("a1e8f5b1-696b-4e4c-87c6-69dfe0b0093b")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val DIS: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        /** Device Information Service: Kennung -> Anzeigename */
        private val DIS_CHARS = linkedMapOf(
            "00002a29-0000-1000-8000-00805f9b34fb" to "Hersteller",
            "00002a24-0000-1000-8000-00805f9b34fb" to "Modell",
            "00002a27-0000-1000-8000-00805f9b34fb" to "BLEBee Hardware",
            "00002a26-0000-1000-8000-00805f9b34fb" to "BLEBee Firmware",
        )

        const val ACTION_CONNECT = "connect"
        const val ACTION_FORGET = "forget"
        const val ACTION_STOP = "stop"
        const val ACTION_REC_START = "rec_start"
        const val ACTION_REC_STOP = "rec_stop"
        const val ACTION_DEMO = "demo"

        private const val CHANNEL = "bgeigie"
        private const val NOTIF_ID = 1
        private const val PREFS = "bgeigie"
        private const val KEY_MAC = "mac"

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, BgeigieService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var stopping = false
    private var demo = false
    private val buf = StringBuilder()
    private var writer: BufferedWriter? = null
    private var timesWriter: BufferedWriter? = null
    private val readQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var demoTotal = 0L
    private var demoLat = 48.2082
    private var demoLon = 16.3738

    private val btManager by lazy { getSystemService(BLUETOOTH_SERVICE) as BluetoothManager }
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_REC_START -> startRecording()
            ACTION_REC_STOP -> stopRecording()
            ACTION_FORGET -> { prefs.edit().remove(KEY_MAC).apply(); disconnect(); connect() }
            ACTION_DEMO -> toggleDemo()
            else -> if (gatt == null && !scanning && !demo) connect()
        }
        return START_STICKY
    }

    // ---------------- Vordergrund-Benachrichtigung ----------------

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Messung", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (e: Exception) {
            // z. B. fehlende Bluetooth-Berechtigung: Service sauber beenden
            setStatus("Bluetooth-Berechtigung fehlt", false)
            stopSelf()
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BgeigieService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val r = Live.last
        val text = if (r != null && Live.connected)
            String.format(Locale.GERMAN, "%d CPM · %.3f µSv/h", r.cpm, r.usvh) else Live.status
        val title = if (Live.recording) "Aufzeichnung läuft · ${Live.recCount} Messungen" else "bGeigie Live"
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Beenden", stop)
            .build()
    }

    private fun refreshNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        try { nm.notify(NOTIF_ID, buildNotification()) } catch (_: SecurityException) {}
    }

    private fun setStatus(s: String, connected: Boolean = Live.connected) {
        main.post {
            Live.status = s
            Live.connected = connected
            Live.changed()
            refreshNotification()
        }
    }

    // ---------------- Verbindung ----------------

    private fun connect() {
        stopping = false
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            setStatus("Bluetooth ist ausgeschaltet", false); return
        }
        val mac = prefs.getString(KEY_MAC, null)
        if (mac != null) {
            setStatus("Verbinde mit gespeichertem Gerät …", false)
            connectTo(adapter.getRemoteDevice(mac), autoConnect = true)
        } else {
            scan()
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: ""
            val hasSvc = result.scanRecord?.serviceUuids?.contains(ParcelUuid(SVC)) == true
            if (hasSvc || name.startsWith("BLEBee", true) || name.startsWith("bGeigie", true)) {
                stopScan()
                prefs.edit().putString(KEY_MAC, result.device.address).apply()
                connectTo(result.device, autoConnect = false)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            setStatus("Suche fehlgeschlagen (Fehler $errorCode)", false)
        }
    }

    private fun scan() {
        val scanner = btManager.adapter?.bluetoothLeScanner ?: return
        scanning = true
        setStatus("Suche bGeigie … (Nano einschalten)", false)
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        main.postDelayed({
            if (scanning) { stopScan(); setStatus("Kein bGeigie gefunden. Nochmal „Verbinden“ tippen.", false) }
        }, 20_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { btManager.adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
    }

    private fun connectTo(device: BluetoothDevice, autoConnect: Boolean) {
        gatt?.close()
        gatt = device.connectGatt(this, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun disconnect() {
        stopping = true
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        setStatus("Nicht verbunden", false)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setStatus("Verbunden, lese Dienste …", true)
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                if (gatt == g) gatt = null
                if (!stopping) {
                    setStatus("Verbindung verloren, verbinde neu …", false)
                    main.postDelayed({ if (!stopping && gatt == null) connect() }, 3000)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val ch = g.getService(SVC)?.getCharacteristic(RX)
            if (ch == null) {
                setStatus("Gerät hat nicht den erwarteten Dienst", false); return
            }
            g.setCharacteristicNotification(ch, true)
            val d = ch.getDescriptor(CCCD) ?: return
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, value)
            } else {
                @Suppress("DEPRECATION")
                d.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(d)
            }
            val btName = g.device.name ?: "–"
            val btAddr = g.device.address
            main.post { putInfo("Bluetooth-Name", btName); putInfo("Bluetooth-Adresse", btAddr) }
            readQueue.clear()
            g.getService(DIS)?.let { dis ->
                DIS_CHARS.keys.forEach { k -> dis.getCharacteristic(UUID.fromString(k))?.let { readQueue.add(it) } }
            }
            setStatus("Verbunden: ${g.device.name ?: g.device.address}", true)
        }

        // Nach dem Einschalten der Benachrichtigungen die Geräteinfos nacheinander lesen
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { readNext(g) }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            storeInfo(ch, value); readNext(g)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            storeInfo(ch, ch.value ?: ByteArray(0)); readNext(g)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            val text = String(value, Charsets.US_ASCII)
            main.post { onChunk(text) }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val text = String(ch.value ?: return, Charsets.US_ASCII)
            main.post { onChunk(text) }
        }
    }

    private fun readNext(g: BluetoothGatt) {
        val ch = readQueue.removeFirstOrNull() ?: return
        if (!g.readCharacteristic(ch)) readNext(g)
    }

    private fun storeInfo(ch: BluetoothGattCharacteristic, value: ByteArray) {
        val name = DIS_CHARS[ch.uuid.toString()] ?: return
        val text = String(value, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
        main.post { putInfo(name, text); Live.changed() }
    }

    /** Geräteinfo merken, damit sie auch ohne Verbindung unter „Über“ sichtbar ist. */
    private fun putInfo(key: String, value: String) {
        Live.deviceInfo[key] = value
        prefs.edit().putString("info_$key", value).apply()
    }

    // ---------------- Daten ----------------

    /** Der BLEBee schickt jede Zeile in Stücken von 5–6 Bytes – hier wieder zusammensetzen. */
    private fun onChunk(text: String) {
        buf.append(text)
        while (true) {
            val i = buf.indexOf("\n")
            if (i < 0) break
            val line = buf.substring(0, i).trim()
            buf.delete(0, i + 1)
            if (line.isNotEmpty()) handleLine(line)
        }
        if (buf.length > 400) buf.setLength(0)
    }

    private fun handleLine(line: String) {
        if (!line.startsWith("$")) return
        if (!Reading.checksumOk(line)) {
            Live.checksumErrors++; Live.changed(); return
        }
        Reading.parseBattery(line)?.let { (v, pct) ->
            Live.batteryVolts = v; Live.batteryPercent = pct; Live.changed(); return
        }
        val r = Reading.parse(line) ?: return
        val now = System.currentTimeMillis()
        if (Live.deviceInfo["Nano-ID"] != r.deviceId) putInfo("Nano-ID", r.deviceId)
        Live.push(r, now)
        if (Live.recording) {
            try {
                writer?.apply { write(line); write("\r\n"); flush() }
                timesWriter?.apply { write(now.toString()); write("\n"); flush() }
                Live.recCount++
                if (r.gpsValid) Live.recFix++
            } catch (_: Exception) {}
        }
        Live.changed()
        refreshNotification()
    }

    // ---------------- Aufzeichnung ----------------

    private fun startRecording() {
        if (Live.recording) return
        val dir = File(filesDir, "logs").apply { mkdirs() }
        val name = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date()) + ".LOG"
        val f = File(dir, name)
        writer = BufferedWriter(FileWriter(f, true)).apply {
            write("# NEW LOG\r\n# format=1.4.5nano\r\n"); flush()
        }
        timesWriter = BufferedWriter(FileWriter(File(dir, "${f.nameWithoutExtension}.times"), true))
        Live.recFile = f
        Live.recCount = 0
        Live.recFix = 0
        Live.recSamples.clear()
        Live.recording = true
        Live.changed()
        refreshNotification()
    }

    private fun stopRecording() {
        Live.recording = false
        try { writer?.close() } catch (_: Exception) {}
        try { timesWriter?.close() } catch (_: Exception) {}
        writer = null
        timesWriter = null
        Live.changed()
        refreshNotification()
    }

    // ---------------- Demo ----------------

    private val demoTick = object : Runnable {
        override fun run() {
            if (!demo) return
            val cpm = 30 + Random.nextInt(25) + if (Random.nextInt(20) == 0) 120 else 0
            val c5 = cpm / 12
            demoTotal += c5
            demoLat += (Random.nextDouble() - 0.3) * 0.0006
            demoLon += (Random.nextDouble() - 0.3) * 0.0009
            fun dm(v: Double, w: Int): String {
                val d = Math.floor(v).toInt()
                return d.toString().padStart(w, '0') + String.format(Locale.ROOT, "%07.4f", (v - d) * 60)
            }
            val t = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
            val body = "BNRDD,9999,$t,$cpm,$c5,$demoTotal,A,${dm(demoLat, 2)},N,${dm(demoLon, 3)},E,180.00,A,8,95"
            var x = 0
            for (ch in body) x = x xor ch.code
            val line = "$" + body + "*" + String.format(Locale.ROOT, "%02X", x) + "\r\n"
            line.chunked(5).forEach { onChunk(it) }
            main.postDelayed(this, 5000)
        }
    }

    private fun toggleDemo() {
        demo = !demo
        if (demo) {
            disconnect()
            stopping = false
            setStatus("Demo-Modus (simulierte Daten)", true)
            main.post(demoTick)
        } else {
            main.removeCallbacks(demoTick)
            setStatus("Nicht verbunden", false)
        }
    }

    private fun shutdown() {
        demo = false
        main.removeCallbacks(demoTick)
        stopRecording()
        disconnect()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        main.removeCallbacksAndMessages(null)
        try { writer?.close() } catch (_: Exception) {}
        try { timesWriter?.close() } catch (_: Exception) {}
        gatt?.close()
        super.onDestroy()
    }
}
