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
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.StringRes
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
 * Prüft außerdem Alarm und Warnungen.
 */
@SuppressLint("MissingPermission")
class BgeigieService : Service() {

    companion object {
        val SVC: UUID = UUID.fromString("ef080d8c-c3be-41ff-bd3f-05a5f4795d7f")
        val RX: UUID = UUID.fromString("a1e8f5b1-696b-4e4c-87c6-69dfe0b0093b")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val DIS: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        /** Device Information Service: Kennung -> Schlüssel der Geräteinfo */
        private val DIS_CHARS = linkedMapOf(
            "00002a29-0000-1000-8000-00805f9b34fb" to "manufacturer",
            "00002a24-0000-1000-8000-00805f9b34fb" to "model",
            "00002a27-0000-1000-8000-00805f9b34fb" to "ble_hw",
            "00002a26-0000-1000-8000-00805f9b34fb" to "ble_fw",
        )

        const val ACTION_CONNECT = "connect"
        const val ACTION_FORGET = "forget"
        const val ACTION_STOP = "stop"
        const val ACTION_REC_START = "rec_start"
        const val ACTION_REC_STOP = "rec_stop"
        const val ACTION_DEMO = "demo"
        const val ACTION_REFRESH = "refresh"

        private const val CHANNEL = "bgeigie"
        private const val CHANNEL_ALARM = "alarm"
        private const val CHANNEL_WARN = "warn"
        private const val NOTIF_ID = 1
        private const val NOTIF_ALARM = 2
        private const val NOTIF_WARN_BASE = 10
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
    private var phoneWriter: BufferedWriter? = null
    private var noFixSince = 0L
    private var announcedId: String? = null
    private val readQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var demoTotal = 0L
    private var demoLat = 48.2082
    private var demoLon = 16.3738

    // Warnungen
    private var lastFixAt = 0L
    private var recStartedAt = 0L
    private var lostAt = 0L
    private var autoRecordDone = false

    private val btManager by lazy { getSystemService(BLUETOOTH_SERVICE) as BluetoothManager }
    private val prefs get() = Prefs.raw
    private val nm by lazy { getSystemService(NOTIFICATION_SERVICE) as NotificationManager }

    /** Texte in der gewählten App-Sprache. */
    private fun t(@StringRes id: Int, vararg args: Any): String = App.localized(this).getString(id, *args)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        main.postDelayed(watchdog, 10_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_REC_START -> startRecording()
            ACTION_REC_STOP -> stopRecording()
            ACTION_FORGET -> { prefs.edit().remove(KEY_MAC).apply(); disconnect(); connect() }
            ACTION_DEMO -> toggleDemo()
            ACTION_REFRESH -> refreshNotification()
            else -> if (gatt == null && !scanning && !demo) connect()
        }
        return START_STICKY
    }

    // ---------------- Benachrichtigungen ----------------

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, t(R.string.ch_measure), NotificationManager.IMPORTANCE_LOW))
        if (nm.getNotificationChannel(CHANNEL_ALARM) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ALARM, t(R.string.ch_alarm), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null); enableVibration(false) // Ton und Vibration spielt die App selbst, je nach Einstellung
            })
        if (nm.getNotificationChannel(CHANNEL_WARN) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_WARN, t(R.string.ch_warn), NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun startInForeground() {
        createChannels()
        var type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        // Standort-Typ nur, wenn die Berechtigung da ist (sonst lehnt Android 14 den Start ab)
        if (Build.VERSION.SDK_INT >= 29 && Prefs.phoneLocation == "fallback" && PhoneLocation.hasPermission(this))
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (e: Exception) {
            // Standort-Typ darf aus dem Hintergrund nicht immer gestartet werden: ohne ihn erneut versuchen
            try {
                val base = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), base)
            } catch (e2: Exception) {
                setStatus(t(R.string.st_no_permission), false)
                stopSelf()
            }
        }
    }

    private fun pending(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, BgeigieService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun valueText(r: Reading): String =
        if (Prefs.mainValue == "cpm") String.format(Locale.ROOT, "%d CPM · %.3f µSv/h", r.cpm, r.usvh)
        else String.format(Locale.ROOT, "%.3f µSv/h · %d CPM", r.usvh, r.cpm)

    private fun buildNotification(): Notification {
        val r = Live.last
        val text = if (r != null && Live.connected && Prefs.notifValues) valueText(r) else Live.status
        val title = if (Live.recording) t(R.string.n_recording, Live.recCount) else t(R.string.app_name)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
        if (Prefs.notifButtons && Live.connected) {
            if (Live.recording) b.addAction(0, t(R.string.n_rec_stop), pending(ACTION_REC_STOP, 2))
            else b.addAction(0, t(R.string.n_rec_start), pending(ACTION_REC_START, 3))
        }
        b.addAction(0, t(R.string.n_quit), pending(ACTION_STOP, 1))
        return b.build()
    }

    private fun refreshNotification() {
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

    // ---------------- Alarm und Warnungen ----------------

    private fun checkAlarm(r: Reading) {
        if (!Prefs.alarmOn) { if (Live.alarm) { Live.alarm = false; nm.cancel(NOTIF_ALARM) }; return }
        val limit = Prefs.alarmUsvh
        if (!Live.alarm && r.usvh >= limit) {
            Live.alarm = true
            val text = String.format(Locale.ROOT, "%.3f µSv/h (%d CPM) ≥ %.3f µSv/h", r.usvh, r.cpm, limit)
            val n = NotificationCompat.Builder(this, CHANNEL_ALARM)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(t(R.string.n_alarm_title))
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build()
            try { nm.notify(NOTIF_ALARM, n) } catch (_: SecurityException) {}
            if (Prefs.alarmSound) playSound()
            if (Prefs.alarmVibrate) vibrate(longArrayOf(0, 400, 200, 400, 200, 800))
        } else if (Live.alarm && r.usvh < limit * 0.9) {
            // erst unter 90 % der Schwelle wieder scharf, damit es nicht ständig auslöst
            Live.alarm = false
        }
    }

    private fun playSound() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ring = RingtoneManager.getRingtone(this, uri) ?: return
            ring.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            ring.play()
            main.postDelayed({ try { ring.stop() } catch (_: Exception) {} }, 3000)
        } catch (_: Exception) {}
    }

    private fun vibrate(pattern: LongArray) {
        try {
            val v = if (Build.VERSION.SDK_INT >= 31)
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") (getSystemService(VIBRATOR_SERVICE) as Vibrator)
            v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) {}
    }

    /** Warnung setzen oder aufheben. Neue Warnungen erzeugen eine Benachrichtigung. */
    private fun setWarning(key: String, idx: Int, text: String?) {
        val had = Live.warnings.containsKey(key)
        if (text == null) {
            if (had) { Live.warnings.remove(key); nm.cancel(NOTIF_WARN_BASE + idx); Live.changed() }
            return
        }
        Live.warnings[key] = text
        if (!had) {
            val n = NotificationCompat.Builder(this, CHANNEL_WARN)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(t(R.string.n_warn_title))
                .setContentText(text)
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build()
            try { nm.notify(NOTIF_WARN_BASE + idx, n) } catch (_: SecurityException) {}
            vibrate(longArrayOf(0, 200))
            Live.changed()
        }
    }

    /** Prüft alle 10 s die Warnbedingungen. */
    private val watchdog = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            // kein GPS-Fix während der Aufzeichnung (nach 60 s Karenz)
            val gpsBad = Prefs.warnGps && Live.recording && Live.connected &&
                now - maxOf(lastFixAt, recStartedAt) > 60_000
            setWarning("gps", 0, if (gpsBad) t(R.string.w_gps) else null)
            // Verbindung länger als 30 s weg
            val connBad = Prefs.warnConn && !stopping && lostAt > 0 && now - lostAt > 30_000
            setWarning("conn", 1, if (connBad) t(R.string.w_conn) else null)
            // Nano-Akku niedrig (sobald die Firmware den Wert schickt)
            val pct = Live.batteryPercent
            val batBad = Prefs.warnBattery && pct != null && pct <= Prefs.batteryLowPercent
            setWarning("battery", 2, if (batBad) t(R.string.w_battery, pct ?: 0) else null)
            main.postDelayed(this, 10_000)
        }
    }

    // ---------------- Verbindung ----------------

    private fun connect() {
        stopping = false
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            setStatus(t(R.string.st_bt_off), false); return
        }
        val mac = prefs.getString(KEY_MAC, null)
        if (mac != null) {
            setStatus(t(R.string.st_connecting_saved), false)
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
            setStatus(t(R.string.st_scan_failed, errorCode), false)
        }
    }

    private fun scan() {
        val scanner = btManager.adapter?.bluetoothLeScanner ?: return
        scanning = true
        setStatus(t(R.string.st_scanning), false)
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        main.postDelayed({
            if (scanning) { stopScan(); setStatus(t(R.string.st_not_found), false) }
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
        announcedId = null
        lostAt = 0
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        setStatus(t(R.string.st_disconnected), false)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setStatus(t(R.string.st_reading_services), true)
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                if (gatt == g) gatt = null
                announcedId = null
                if (!stopping) {
                    main.post { if (lostAt == 0L) lostAt = System.currentTimeMillis() }
                    setStatus(t(R.string.st_lost), false)
                    main.postDelayed({ if (!stopping && gatt == null) connect() }, 3000)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val ch = g.getService(SVC)?.getCharacteristic(RX)
            if (ch == null) {
                setStatus(t(R.string.st_wrong_service), false); return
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
            val btName = g.device.name ?: g.device.address
            val btAddr = g.device.address
            main.post {
                putInfo("bt_name", btName); putInfo("bt_addr", btAddr)
                lostAt = 0
                setWarning("conn", 1, null)
            }
            readQueue.clear()
            g.getService(DIS)?.let { dis ->
                DIS_CHARS.keys.forEach { k -> dis.getCharacteristic(UUID.fromString(k))?.let { readQueue.add(it) } }
            }
            val nanoId = Live.deviceInfo["nano_id"]
            setStatus(if (nanoId != null) t(R.string.st_connected_nano, nanoId) else t(R.string.st_connected, btName), true)
            announcedId = nanoId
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
        val key = DIS_CHARS[ch.uuid.toString()] ?: return
        val text = String(value, Charsets.UTF_8).trim { it <= ' ' }
        main.post { putInfo(key, text); Live.changed() }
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
        Reading.parseStatus(line)?.let { st ->
            Live.batteryVolts = st.volts; Live.batteryPercent = st.percent
            if (st.doseUsv != null) Live.nanoDoseUsv = st.doseUsv
            if (st.doseSeconds != null) Live.nanoDoseSeconds = st.doseSeconds
            Live.changed(); refreshNotification(); return
        }
        Reading.parseVersion(line)?.let { (ver, id) ->
            putInfo("nano_fw", ver)
            if (!id.isNullOrBlank()) putInfo("nano_id", id)
            Live.changed(); return
        }
        val r = Reading.parse(line) ?: return
        val now = System.currentTimeMillis()
        if (Live.deviceInfo["nano_id"] != r.deviceId) putInfo("nano_id", r.deviceId)
        // sobald die Geräte-ID bekannt ist, die Statuszeile damit beschriften
        if (!demo && Live.connected && announcedId != r.deviceId) {
            announcedId = r.deviceId
            setStatus(t(R.string.st_connected_nano, r.deviceId), true)
        }
        if (r.gpsValid) lastFixAt = now
        // Handy-Position als Ersatz, wenn der Nano länger als 15 s keinen Fix hat
        val phone: android.location.Location? = if (r.gpsValid || Prefs.phoneLocation != "fallback") {
            noFixSince = 0; PhoneLocation.stop(); null
        } else {
            if (noFixSince == 0L) noFixSince = now
            if (now - noFixSince > 15_000) { PhoneLocation.start(this); PhoneLocation.fresh() } else null
        }
        Live.push(r, now, phone?.latitude, phone?.longitude)
        if (!Live.recording && Prefs.autoRecord && !autoRecordDone) { autoRecordDone = true; startRecording() }
        if (Live.recording) {
            try {
                writer?.apply { write(line); write("\r\n"); flush() }
                timesWriter?.apply { write(now.toString()); write("\n"); flush() }
                if (phone != null) phoneWriter?.apply {
                    write(String.format(Locale.ROOT, "%d,%d,%.7f,%.7f,%.0f\n", Live.recCount, now, phone.latitude, phone.longitude, phone.accuracy))
                    flush()
                }
                Live.recCount++
                if (r.gpsValid) Live.recFix++
            } catch (_: Exception) {}
        }
        checkAlarm(r)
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
        phoneWriter = BufferedWriter(FileWriter(File(dir, "${f.nameWithoutExtension}.phone"), true))
        Live.recFile = f
        Live.recCount = 0
        Live.recFix = 0
        Live.recSamples.clear()
        Live.recording = true
        recStartedAt = System.currentTimeMillis()
        Live.changed()
        refreshNotification()
    }

    private fun stopRecording() {
        Live.recording = false
        try { writer?.close() } catch (_: Exception) {}
        try { timesWriter?.close() } catch (_: Exception) {}
        try { phoneWriter?.close() } catch (_: Exception) {}
        writer = null
        timesWriter = null
        phoneWriter = null
        setWarning("gps", 0, null)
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
            setStatus(t(R.string.st_demo), true)
            main.post(demoTick)
        } else {
            main.removeCallbacks(demoTick)
            setStatus(t(R.string.st_disconnected), false)
        }
    }

    private fun shutdown() {
        demo = false
        main.removeCallbacks(demoTick)
        stopRecording()
        disconnect()
        Live.warnings.clear()
        PhoneLocation.stop()
        nm.cancel(NOTIF_ALARM)
        for (i in 0..2) nm.cancel(NOTIF_WARN_BASE + i)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        main.removeCallbacksAndMessages(null)
        try { writer?.close() } catch (_: Exception) {}
        try { timesWriter?.close() } catch (_: Exception) {}
        try { phoneWriter?.close() } catch (_: Exception) {}
        PhoneLocation.stop()
        gatt?.close()
        super.onDestroy()
    }
}
