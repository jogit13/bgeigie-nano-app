package at.jogit.bgeigie

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButtonToggleGroup
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private val listener: () -> Unit = { render() }

    // Live
    private lateinit var map: MapView
    private lateinit var chart: CpmChart
    private var follow = true
    private var zoomedIn = false
    private var windowMs: Long = 10 * 60_000L
    private var rawExpanded = false

    // Aufzeichnungen
    private lateinit var detMap: MapView
    private lateinit var detChart: CpmChart
    private var current: Recording? = null
    private var currentSamples: List<Sample> = emptyList()
    private var detSelected: Sample? = null
    private var pendingSave: File? = null

    private val prefs by lazy { getSharedPreferences("bgeigie", MODE_PRIVATE) }

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.filterKeys { it != Manifest.permission.POST_NOTIFICATIONS }.values.all { it })
            BgeigieService.send(this, BgeigieService.ACTION_CONNECT)
        else toast("Ohne Bluetooth-Berechtigung kann die App den Nano nicht erreichen.")
    }

    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val src = pendingSave ?: return@registerForActivityResult
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            toast("Gespeichert")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().userAgentValue = packageName
        Configuration.getInstance().osmdroidBasePath = File(cacheDir, "osmdroid")
        Configuration.getInstance().osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        setContentView(R.layout.activity_main)

        // gespeicherte Geräteinfos laden
        for ((k, v) in prefs.all) if (k.startsWith("info_") && v is String) Live.deviceInfo.putIfAbsent(k.removePrefix("info_"), v)

        setupNav()
        setupLive()
        setupRecs()
        setupSettings()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val nav = findViewById<BottomNavigationView>(R.id.nav)
                when {
                    current != null -> closeDetail()
                    nav.selectedItemId != R.id.nav_live -> nav.selectedItemId = R.id.nav_live
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        if (hasPerms()) BgeigieService.send(this, BgeigieService.ACTION_CONNECT) else ensurePermsAndConnect()
    }

    override fun onResume() {
        super.onResume(); map.onResume(); detMap.onResume()
        Live.addListener(listener); render(); renderSettings()
    }

    override fun onPause() { Live.removeListener(listener); map.onPause(); detMap.onPause(); super.onPause() }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ======================= Navigation =======================

    private fun setupNav() {
        val nav = findViewById<BottomNavigationView>(R.id.nav)
        nav.setOnItemSelectedListener { item ->
            findViewById<View>(R.id.tabLive).visibility = if (item.itemId == R.id.nav_live) View.VISIBLE else View.GONE
            findViewById<View>(R.id.tabRecs).visibility = if (item.itemId == R.id.nav_recs) View.VISIBLE else View.GONE
            findViewById<View>(R.id.tabSettings).visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            when (item.itemId) {
                R.id.nav_recs -> if (current == null) loadList()
                R.id.nav_settings -> renderSettings()
            }
            true
        }
    }

    // ======================= Berechtigungen =======================

    private fun neededPerms(): Array<String> {
        val p = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            p += Manifest.permission.BLUETOOTH_SCAN; p += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            p += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }

    private fun hasPerms() = neededPerms()
        .filter { it != Manifest.permission.POST_NOTIFICATIONS }
        .all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun ensurePermsAndConnect() {
        if (hasPerms()) BgeigieService.send(this, BgeigieService.ACTION_CONNECT)
        else requestPerms.launch(neededPerms())
    }

    // ======================= Live =======================

    @SuppressLint("ClickableViewAccessibility")
    private fun setupLive() {
        chart = findViewById(R.id.chart)
        map = findViewById(R.id.map)
        setupMap(map)
        map.overlays.add(PointsOverlay(source = { Live.history }))
        map.setOnTouchListener { v, e ->
            v.parent.requestDisallowInterceptTouchEvent(true)
            if (e.action == MotionEvent.ACTION_MOVE && follow) {
                follow = false
                findViewById<View>(R.id.btnRecenter).visibility = View.VISIBLE
            }
            false
        }
        findViewById<Button>(R.id.btnRecenter).setOnClickListener {
            follow = true; it.visibility = View.GONE; render()
        }

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            if (Live.connected) BgeigieService.send(this, BgeigieService.ACTION_STOP) else ensurePermsAndConnect()
        }
        findViewById<Button>(R.id.btnRec).setOnClickListener {
            BgeigieService.send(this, if (Live.recording) BgeigieService.ACTION_REC_STOP else BgeigieService.ACTION_REC_START)
        }
        findViewById<MaterialButtonToggleGroup>(R.id.window).addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            windowMs = when (id) { R.id.w10 -> 10 * 60_000L; R.id.w60 -> 60 * 60_000L; else -> 0L }
            chart.clearSelection(); render()
        }
        val toggleRaw = View.OnClickListener { rawExpanded = !rawExpanded; render() }
        findViewById<View>(R.id.rawHeader).setOnClickListener(toggleRaw)
    }

    private fun setupMap(m: MapView) {
        m.setTileSource(TileSourceFactory.MAPNIK)
        m.setMultiTouchControls(true)
        m.controller.setZoom(12.0)
        m.controller.setCenter(GeoPoint(48.2082, 16.3738))
    }

    private fun render() {
        findViewById<TextView>(R.id.status).text = Live.status
        findViewById<Button>(R.id.btnConnect).text = if (Live.connected) "Trennen" else "Verbinden"
        val rec = findViewById<Button>(R.id.btnRec)
        rec.text = if (Live.recording) "Stopp" else "Aufzeichnen"
        rec.backgroundTintList = ColorStateList.valueOf(getColor(if (Live.recording) R.color.rec else R.color.acc))

        val r = Live.last
        val details = findViewById<TextView>(R.id.details)
        val battery = Live.batteryVolts?.let { v ->
            String.format(Locale.GERMAN, "%.2f V", v) + (Live.batteryPercent?.let { " ($it %)" } ?: "")
        } ?: "–"
        if (r != null) {
            findViewById<TextView>(R.id.usv).text = String.format(Locale.GERMAN, "%.3f", r.usvh)
            findViewById<TextView>(R.id.cpm).text = r.cpm.toString()
            val time = SimpleDateFormat("HH:mm:ss", Locale.GERMAN).format(Date(Live.lastAt))
            details.text = buildString {
                append("Impulse / 5 s: ${r.cp5}    gesamt: ${r.total}\n")
                append("Messung gültig: ${if (r.radValid) "ja" else "nein"}\n")
                append("GPS: ${if (r.gpsValid) "Fix" else "kein Fix"}")
                r.sats?.let { append("    Satelliten: $it") }
                if (r.gpsValid && r.lat != null && r.lon != null)
                    append(String.format(Locale.GERMAN, "\n%.5f, %.5f · %.0f m", r.lat, r.lon, r.alt))
                append("\nAkku Nano: $battery")
                append("\nGerät ${r.deviceId} · letzte Messung $time")
                if (Live.recording) append("\nAufzeichnung: ${Live.recCount} Messungen, ${Live.recFix} mit GPS")
            }
            val track = findViewById<View>(R.id.levelTrack)
            val level = findViewById<View>(R.id.level)
            level.layoutParams = level.layoutParams.apply {
                width = (track.width * minOf(1.0, r.usvh)).toInt().coerceAtLeast(4)
            }
            level.setBackgroundColor(Reading.colorFor(r.usvh))

            if (follow && r.gpsValid && r.lat != null && r.lon != null) {
                if (!zoomedIn) { map.controller.setZoom(16.0); zoomedIn = true }
                map.controller.animateTo(GeoPoint(r.lat, r.lon))
            }
        } else {
            details.text = "Noch keine Daten\nAkku Nano: $battery"
        }

        val now = System.currentTimeMillis()
        val hist = Live.history
        val from = if (windowMs > 0) now - windowMs else (hist.firstOrNull()?.t ?: now - 60_000)
        chart.setData(hist, from, now, keepSelection = true)
        map.invalidate()

        findViewById<TextView>(R.id.rawTitle).text = "Rohdaten · ${Live.checksumErrors} Prüfsummenfehler"
        findViewById<TextView>(R.id.rawToggle).text = if (rawExpanded) "Weniger ▴" else "Mehr ▾"
        findViewById<TextView>(R.id.raw).text = Live.rawLines.take(if (rawExpanded) 30 else 3).joinToString("\n")
    }

    // ======================= Aufzeichnungen =======================

    private fun setupRecs() {
        detMap = findViewById(R.id.detMap)
        detChart = findViewById(R.id.detChart)
        setupMap(detMap)
        detMap.overlays.add(PointsOverlay({ currentSamples }, { detSelected }))
        detMap.setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
        detChart.onSelect = { s ->
            detSelected = s
            if (s?.gps == true) detMap.controller.animateTo(GeoPoint(s.lat!!, s.lon!!))
            detMap.invalidate()
        }
        findViewById<View>(R.id.detBack).setOnClickListener { closeDetail() }
        findViewById<ListView>(R.id.recList).setOnItemClickListener { parent, _, pos, _ ->
            openDetail(parent.getItemAtPosition(pos) as Recording)
        }
        findViewById<Button>(R.id.detExport).setOnClickListener { v -> showExportMenu(v) }
        findViewById<Button>(R.id.detRename).setOnClickListener { renameCurrent() }
        findViewById<Button>(R.id.detDelete).setOnClickListener { deleteCurrent() }
    }

    private class Row(val rec: Recording, val stats: Stats)

    private fun loadList() {
        io.execute {
            val rows = Recording.list(this).map { Row(it, it.stats()) }
            runOnUiThread { showList(rows) }
        }
    }

    private fun showList(rows: List<Row>) {
        findViewById<View>(R.id.recEmpty).visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        val list = findViewById<ListView>(R.id.recList)
        list.adapter = object : ArrayAdapter<Recording>(this, 0, rows.map { it.rec }) {
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_rec, parent, false)
                val row = rows[pos]
                val s = row.stats
                val active = Live.recording && Live.recFile?.name == row.rec.log.name
                v.findViewById<TextView>(R.id.itTitle).text = row.rec.title + if (active) "  ● läuft" else ""
                v.findViewById<TextView>(R.id.itSub).text = String.format(Locale.GERMAN,
                    "%s · %d Messungen · max. %d CPM (%.3f µSv/h)",
                    duration(s.durationMs), s.count, s.maxCpm, s.maxCpm / Reading.CPM_PER_USVH)
                v.findViewById<View>(R.id.itDot).setBackgroundColor(Reading.colorFor(s.maxCpm / Reading.CPM_PER_USVH))
                return v
            }
        }
    }

    private fun openDetail(rec: Recording) {
        current = rec
        detSelected = null
        findViewById<View>(R.id.recListBox).visibility = View.GONE
        findViewById<View>(R.id.recDetail).visibility = View.VISIBLE
        findViewById<TextView>(R.id.detTitle).text = rec.title
        findViewById<TextView>(R.id.detFile).text = rec.log.name
        findViewById<TextView>(R.id.detStats).text = "Lade …"
        io.execute {
            val samples = rec.samples()
            val stats = Recording.compute(samples)
            runOnUiThread {
                if (current !== rec) return@runOnUiThread
                currentSamples = samples
                showDetail(rec, stats)
            }
        }
    }

    private fun showDetail(rec: Recording, s: Stats) {
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMAN)
        findViewById<TextView>(R.id.detStats).text = if (s.count == 0) "Keine gültigen Messungen" else buildString {
            append("Beginn: ${df.format(Date(s.start))}\n")
            append("Dauer: ${duration(s.durationMs)}\n")
            append("Messungen: ${s.count}, davon ${s.withGps} mit GPS\n")
            append(String.format(Locale.GERMAN, "Strecke: %.2f km\n", s.distanceKm))
            append(String.format(Locale.GERMAN, "Mittelwert: %.0f CPM (%.3f µSv/h)\n", s.meanCpm, s.meanCpm / Reading.CPM_PER_USVH))
            append(String.format(Locale.GERMAN, "Maximum: %d CPM (%.3f µSv/h)\n", s.maxCpm, s.maxCpm / Reading.CPM_PER_USVH))
            append(String.format(Locale.GERMAN, "Dosis: %.4f µSv", s.doseUsv))
        }
        val samples = currentSamples
        if (samples.isNotEmpty()) detChart.setData(samples, samples.first().t, samples.last().t)
        else detChart.setData(emptyList(), System.currentTimeMillis() - 60_000, System.currentTimeMillis())

        val pts = samples.filter { it.gps }.map { GeoPoint(it.lat!!, it.lon!!) }
        findViewById<TextView>(R.id.detMapHint).text = if (pts.isEmpty())
            "Keine Messungen mit GPS-Fix in dieser Aufzeichnung." else "Grün < 0,2 · Gelb < 0,5 · Orange < 1 · Rot ≥ 1 µSv/h"
        detMap.post {
            when {
                pts.size >= 2 -> {
                    val box = BoundingBox.fromGeoPoints(pts)
                    if (box.latitudeSpan < 0.0005 && box.longitudeSpanWithDateLine < 0.0005) {
                        detMap.controller.setZoom(17.0); detMap.controller.setCenter(box.centerWithDateLine)
                    } else detMap.zoomToBoundingBox(box.increaseByScale(1.2f), false)
                }
                pts.size == 1 -> { detMap.controller.setZoom(16.0); detMap.controller.setCenter(pts[0]) }
            }
            detMap.invalidate()
        }
        val active = Live.recording && Live.recFile?.name == rec.log.name
        findViewById<Button>(R.id.detDelete).isEnabled = !active
    }

    private fun closeDetail() {
        current = null
        currentSamples = emptyList()
        findViewById<View>(R.id.recDetail).visibility = View.GONE
        findViewById<View>(R.id.recListBox).visibility = View.VISIBLE
        loadList()
    }

    private fun showExportMenu(anchor: View) {
        val rec = current ?: return
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "LOG-Datei speichern")
        pm.menu.add(0, 2, 1, "LOG-Datei teilen")
        pm.menu.add(0, 3, 2, "GPX teilen (Track)")
        pm.menu.add(0, 4, 3, "KML teilen (Google Earth)")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { pendingSave = rec.log; saveDoc.launch(rec.log.name) }
                2 -> share(rec.log, "text/plain")
                3 -> io.execute { val f = export(rec, "gpx", rec.toGpx()); runOnUiThread { share(f, "application/gpx+xml") } }
                4 -> io.execute { val f = export(rec, "kml", rec.toKml()); runOnUiThread { share(f, "application/vnd.google-earth.kml+xml") } }
            }
            true
        }
        pm.show()
    }

    private fun export(rec: Recording, ext: String, content: String): File {
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        val safe = rec.title.replace(Regex("[^\\p{L}\\p{N} ._-]"), "").trim().ifBlank { rec.base }
        return File(dir, "$safe.$ext").apply { writeText(content) }
    }

    private fun share(f: File, mime: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val i = Intent(Intent.ACTION_SEND).setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, f.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, f.name))
    }

    private fun renameCurrent() {
        val rec = current ?: return
        val input = EditText(this).apply { setText(rec.title); setSelection(text.length) }
        val box = LinearLayout(this).apply { setPadding(48, 16, 48, 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle("Aufzeichnung umbenennen")
            .setView(box)
            .setPositiveButton("Speichern") { _, _ ->
                rec.rename(input.text.toString())
                findViewById<TextView>(R.id.detTitle).text = rec.title
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun deleteCurrent() {
        val rec = current ?: return
        AlertDialog.Builder(this)
            .setTitle("Aufzeichnung löschen?")
            .setMessage("„${rec.title}“ wird endgültig gelöscht.")
            .setPositiveButton("Löschen") { _, _ -> rec.delete(); closeDetail() }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun duration(ms: Long): String {
        val m = ms / 60_000
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }

    // ======================= Einstellungen =======================

    private val manualFields = listOf(
        "manual_fw" to ("Nano-Firmware" to "1.4.5"),
        "manual_pcb" to ("Platine" to "bGeigie Nano Kit v1.1r5a"),
        "manual_mcu" to ("Mikrocontroller" to "Arduino Fio (ATmega328P, 3,3 V, 8 MHz)"),
        "manual_tube" to ("Zählrohr" to "LND 7317 (Pancake)"),
        "manual_gps" to ("GPS" to "Adafruit Ultimate GPS v3, PA6H (MediaTek MT3339)"),
        "manual_logger" to ("SD-Logger" to "SparkFun OpenLog"),
        "manual_sd" to ("SD-Karte" to "Kingston microSDHC 8 GB, Class 4"),
        "manual_display" to ("Display" to "SSD1306 OLED 1,3\u2033, 128×64"),
        "manual_alarm" to ("Alarm am Nano" to "150 CPM"),
        "manual_battery" to ("Akku" to "LiPo"),
        "manual_notes" to ("Notizen" to ""),
    )

    private fun setupSettings() {
        findViewById<Button>(R.id.btnForget).setOnClickListener {
            if (hasPerms()) BgeigieService.send(this, BgeigieService.ACTION_FORGET) else ensurePermsAndConnect()
        }
        findViewById<Button>(R.id.btnDemo).setOnClickListener {
            if (hasPerms()) {
                BgeigieService.send(this, BgeigieService.ACTION_DEMO)
                findViewById<BottomNavigationView>(R.id.nav).selectedItemId = R.id.nav_live
            } else ensurePermsAndConnect()
        }
        findViewById<Button>(R.id.btnEditManual).setOnClickListener { editManual() }
        findViewById<View>(R.id.setRepo).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/jogit13/bgeigie-nano-app")))
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            try {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                startActivity(i)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun renderSettings() {
        val keys = listOf("Nano-ID", "Bluetooth-Name", "Bluetooth-Adresse", "Hersteller", "Modell", "BLEBee Hardware", "BLEBee Firmware")
        findViewById<TextView>(R.id.setAuto).text = keys.joinToString("\n") { "$it: ${Live.deviceInfo[it] ?: "–"}" }
        findViewById<TextView>(R.id.setManual).text = manualFields.joinToString("\n") { (key, def) ->
            "${def.first}: ${prefs.getString(key, def.second).orEmpty().ifBlank { "–" }}"
        }
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) { "?" }
        findViewById<TextView>(R.id.setVersion).text = "Version $version"
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        findViewById<Button>(R.id.btnBattery).visibility = if (ignoring) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.setBatteryHint).text = if (ignoring)
            "Akku-Optimierung ist für die App ausgeschaltet. Gut für lange Aufzeichnungen."
        else "Damit Android die App bei langen Aufzeichnungen nicht beendet."
    }

    private fun editManual() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val inputs = manualFields.map { (key, def) ->
            box.addView(TextView(this).apply { text = def.first; setPadding(0, 16, 0, 0) })
            EditText(this).apply { setText(prefs.getString(key, def.second)); box.addView(this) }
        }
        val scroll = android.widget.ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle("Mein Gerät")
            .setView(scroll)
            .setPositiveButton("Speichern") { _, _ ->
                val e = prefs.edit()
                manualFields.forEachIndexed { i, (key, _) -> e.putString(key, inputs[i].text.toString().trim()) }
                e.apply(); renderSettings()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ======================= Kartenebene =======================

    /** Zeichnet Messpunkte als farbige Kreise, optional einen hervorgehobenen Punkt. */
    private inner class PointsOverlay(
        private val source: () -> List<Sample>,
        private val highlight: () -> Sample? = { null },
    ) : Overlay() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFF101418.toInt(); strokeWidth = 2f
        }
        private val hi = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFFFFFFFF.toInt(); strokeWidth = 4f
        }
        private val pt = Point()

        override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
            if (shadow) return
            val proj = mapView.projection
            val rad = 5 * resources.displayMetrics.density
            for (p in source()) {
                if (!p.gps) continue
                proj.toPixels(GeoPoint(p.lat!!, p.lon!!), pt)
                paint.color = Reading.colorFor(p.usvh)
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, paint)
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, ring)
            }
            highlight()?.takeIf { it.gps }?.let { s ->
                proj.toPixels(GeoPoint(s.lat!!, s.lon!!), pt)
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad * 2.2f, hi)
            }
        }
    }
}
