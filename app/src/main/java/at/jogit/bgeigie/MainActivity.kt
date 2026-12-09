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
import android.text.InputType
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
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
    private val loc: Locale get() = resources.configuration.locales[0]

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
    private var showPoints = false

    private val prefs get() = Prefs.raw

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.filterKeys { it != Manifest.permission.POST_NOTIFICATIONS }.values.all { it })
            BgeigieService.send(this, BgeigieService.ACTION_CONNECT)
        else toast(getString(R.string.no_bt_permission))
    }

    private val locPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Service neu in den Vordergrund holen, damit er den Standort-Typ bekommt
        if (PhoneLocation.hasPermission(this) && Live.connected) BgeigieService.send(this, BgeigieService.ACTION_REFRESH)
    }

    private fun askLocationOnce() {
        if (Prefs.phoneLocation != "fallback" || PhoneLocation.hasPermission(this)) return
        if (prefs.getBoolean("loc_asked", false)) return
        prefs.edit().putBoolean("loc_asked", true).apply()
        AlertDialog.Builder(this)
            .setTitle(R.string.loc_title)
            .setMessage(R.string.loc_msg)
            .setPositiveButton(R.string.loc_allow) { _, _ ->
                locPerm.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            .setNegativeButton(R.string.loc_later, null)
            .show()
    }

    private val saveCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val src = pendingSave ?: return@registerForActivityResult
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            toast(getString(R.string.saved))
        }
    }

    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val src = pendingSave ?: return@registerForActivityResult
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            toast(getString(R.string.saved))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Configuration.getInstance().userAgentValue = packageName
        Configuration.getInstance().osmdroidBasePath = File(cacheDir, "osmdroid")
        Configuration.getInstance().osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        setContentView(R.layout.activity_main)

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

        // Nach Sprach- oder Designwechsel wird die Activity neu erstellt: gewählten Tab wiederherstellen
        savedInstanceState?.getInt("tab")?.let { findViewById<BottomNavigationView>(R.id.nav).selectedItemId = it }

        if (hasPerms()) { BgeigieService.send(this, BgeigieService.ACTION_CONNECT); askLocationOnce() } else ensurePermsAndConnect()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", findViewById<BottomNavigationView>(R.id.nav).selectedItemId)
    }

    override fun onResume() {
        super.onResume(); map.onResume(); detMap.onResume()
        Live.addListener(listener); render(); renderSettings()
        if (findViewById<View>(R.id.tabRecs).visibility == View.VISIBLE && current == null) loadList()
    }

    override fun onPause() { Live.removeListener(listener); map.onPause(); detMap.onPause(); super.onPause() }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun col(id: Int) = ContextCompat.getColor(this, id)
    private fun fmt(pattern: String, vararg a: Any?) = String.format(loc, pattern, *a)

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
        findViewById<View>(R.id.rawHeader).setOnClickListener { rawExpanded = !rawExpanded; render() }
        findViewById<Button>(R.id.btnPoint).setOnClickListener {
            if (!Live.connected) toast(getString(R.string.pt_not_connected))
            else startActivity(Intent(this, PointActivity::class.java))
        }
    }

    private fun setupMap(m: MapView) {
        m.setTileSource(TileSourceFactory.MAPNIK)
        m.setMultiTouchControls(true)
        m.controller.setZoom(12.0)
        m.controller.setCenter(GeoPoint(48.2082, 16.3738))
    }

    private fun render() {
        findViewById<TextView>(R.id.status).text = Live.status
        findViewById<Button>(R.id.btnConnect).setText(if (Live.connected) R.string.disconnect else R.string.connect)
        val rec = findViewById<Button>(R.id.btnRec)
        rec.setText(if (Live.recording) R.string.stop else R.string.record)
        rec.backgroundTintList = ColorStateList.valueOf(col(if (Live.recording) R.color.rec else R.color.acc_fill))
        rec.setTextColor(col(if (Live.recording) android.R.color.white else R.color.on_acc))

        // Alarm und Warnungen
        val msgs = ArrayList<String>()
        if (Live.alarm) msgs += getString(R.string.alarm_active, Prefs.alarmUsvh)
        msgs += Live.warnings.values
        findViewById<TextView>(R.id.warnBox).apply {
            visibility = if (msgs.isEmpty()) View.GONE else View.VISIBLE
            text = msgs.joinToString("\n") { "⚠ $it" }
        }

        // Hauptwert
        val cpmMain = Prefs.mainValue == "cpm"
        findViewById<TextView>(R.id.bigALabel).setText(if (cpmMain) R.string.count_rate else R.string.dose_rate)
        findViewById<TextView>(R.id.bigAUnit).text = if (cpmMain) "CPM" else "µSv/h"
        findViewById<TextView>(R.id.bigBLabel).setText(if (cpmMain) R.string.dose_rate else R.string.count_rate)
        findViewById<TextView>(R.id.bigBUnit).text = if (cpmMain) "µSv/h" else "CPM"

        val r = Live.last
        val details = findViewById<TextView>(R.id.details)
        val battery = Live.batteryVolts?.let { v ->
            fmt("%.2f V", v) + (Live.batteryPercent?.let { " ($it %)" } ?: "")
        } ?: "–"
        if (r != null) {
            val usv = fmt("%.3f", r.usvh)
            findViewById<TextView>(R.id.bigA).text = if (cpmMain) r.cpm.toString() else usv
            findViewById<TextView>(R.id.bigB).text = if (cpmMain) usv else r.cpm.toString()
            val time = SimpleDateFormat("HH:mm:ss", loc).format(Date(Live.lastAt))
            details.text = buildString {
                append(getString(R.string.d_counts, r.cp5, r.total)).append('\n')
                append(getString(R.string.d_valid, getString(if (r.radValid) R.string.yes else R.string.no))).append('\n')
                append(getString(R.string.d_gps, getString(if (r.gpsValid) R.string.gps_fix else R.string.gps_nofix)))
                r.sats?.let { append("    ").append(getString(R.string.d_sats, it)) }
                if (r.gpsValid && r.hdopRaw != null && r.hdopRaw > 0) append(fmt("    HDOP %.2f", r.hdopRaw / 100.0))
                if (r.gpsValid && r.lat != null && r.lon != null)
                    append('\n').append(fmt("%.5f, %.5f · %.0f m", r.lat, r.lon, r.alt))
                append('\n').append(getString(R.string.d_battery, battery))
                Live.nanoDoseUsv?.let { d ->
                    val h = (Live.nanoDoseSeconds ?: 0L) / 3600.0
                    append('\n').append(getString(R.string.d_nano_dose, d, h))
                }
                append('\n').append(getString(R.string.d_device, r.deviceId, time))
                if (Live.recording) append('\n').append(getString(R.string.d_recording, Live.recCount, Live.recFix))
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
            details.text = getString(R.string.no_data) + "\n" + getString(R.string.d_battery, battery)
        }

        val now = System.currentTimeMillis()
        val hist = Live.history
        val from = if (windowMs > 0) now - windowMs else (hist.firstOrNull()?.t ?: now - 60_000)
        chart.setData(hist, from, now, keepSelection = true)
        map.invalidate()

        findViewById<TextView>(R.id.rawTitle).text = getString(R.string.raw_title, Live.checksumErrors)
        findViewById<TextView>(R.id.rawToggle).setText(if (rawExpanded) R.string.less else R.string.more)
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
            when (val item = parent.getItemAtPosition(pos)) {
                is Recording -> openDetail(item)
                is PointMeasurement -> startActivity(Intent(this, PointActivity::class.java).putExtra("id", item.id))
            }
        }
        findViewById<MaterialButtonToggleGroup>(R.id.recKind).addOnButtonCheckedListener { _, id, checked ->
            if (checked) { showPoints = id == R.id.kindPoints; loadList() }
        }
        findViewById<Button>(R.id.pointsCsv).setOnClickListener { v ->
            val pm = PopupMenu(this, v)
            pm.menu.add(0, 1, 0, R.string.csv_save)
            pm.menu.add(0, 2, 1, R.string.csv_share)
            pm.setOnMenuItemClickListener { item -> exportPointsCsv(save = item.itemId == 1); true }
            pm.show()
        }
        findViewById<Button>(R.id.detExport).setOnClickListener { v -> showExportMenu(v) }
        findViewById<Button>(R.id.detRename).setOnClickListener { renameCurrent() }
        findViewById<Button>(R.id.detDelete).setOnClickListener { deleteCurrent() }
        findViewById<View>(R.id.detSafecast).setOnClickListener {
            val id = current?.safecastId ?: 0
            if (id > 0) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Safecast.importUrl(id))))
        }
    }

    private class Row(val rec: Recording, val stats: Stats)

    private fun loadList() {
        findViewById<View>(R.id.pointsCsv).visibility = if (showPoints) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.recEmpty).setText(if (showPoints) R.string.points_empty else R.string.recs_empty)
        if (showPoints) {
            io.execute {
                val pts = PointMeasurement.list(this)
                runOnUiThread { if (showPoints) showPointList(pts) }
            }
            return
        }
        io.execute {
            val rows = Recording.list(this).map { Row(it, it.stats()) }
            runOnUiThread { if (!showPoints) showList(rows) }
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
                val sc = if (row.rec.safecastId > 0) "  ✓ Safecast" else ""
                v.findViewById<TextView>(R.id.itTitle).text =
                    row.rec.title + (if (active) "  ● " + getString(R.string.running) else "") + sc
                v.findViewById<TextView>(R.id.itSub).text = getString(
                    R.string.rec_sub, duration(s.durationMs), s.count, s.maxCpm, s.maxCpm / Reading.factor
                )
                v.findViewById<View>(R.id.itDot).setBackgroundColor(Reading.colorFor(s.maxCpm / Reading.factor))
                return v
            }
        }
    }

    private fun showPointList(pts: List<PointMeasurement>) {
        findViewById<View>(R.id.recEmpty).visibility = if (pts.isEmpty()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.pointsCsv).isEnabled = pts.isNotEmpty()
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm", loc)
        findViewById<ListView>(R.id.recList).adapter = object : ArrayAdapter<PointMeasurement>(this, 0, pts) {
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_rec, parent, false)
                val p = pts[pos]
                v.findViewById<TextView>(R.id.itTitle).text = p.name.ifBlank { getString(R.string.point) }
                val ratio = p.ratio()?.let { getString(R.string.c_ratio, it) } ?: ""
                v.findViewById<TextView>(R.id.itSub).text = listOf(df.format(Date(p.created)), ratio).filter { it.isNotBlank() }.joinToString(" · ")
                val r = p.ratio() ?: 1.0
                v.findViewById<View>(R.id.itDot).setBackgroundColor(
                    Reading.colorFor(when { r < 1.5 -> 0.1; r < 3 -> 0.3; r < 10 -> 0.7; else -> 2.0 }))
                return v
            }
        }
    }

    private fun exportPointsCsv(save: Boolean) {
        io.execute {
            val pts = PointMeasurement.list(this)
            val dir = File(cacheDir, "exports").apply { mkdirs() }
            val f = File(dir, getString(R.string.csv_file_name))
            f.writeText(PointMeasurement.CSV_HEADER + "\n" + pts.joinToString("\n") { it.csvRow() } + "\n")
            runOnUiThread {
                if (save) { pendingSave = f; saveCsv.launch(f.name) } else share(f, "text/csv")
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
        findViewById<TextView>(R.id.detStats).setText(R.string.loading)
        renderSafecastLink(rec)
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

    private fun renderSafecastLink(rec: Recording) {
        val tv = findViewById<TextView>(R.id.detSafecast)
        val id = rec.safecastId
        tv.visibility = if (id > 0) View.VISIBLE else View.GONE
        if (id > 0) tv.text = getString(R.string.sc_linked, id)
    }

    private fun showDetail(rec: Recording, s: Stats) {
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm", loc)
        findViewById<TextView>(R.id.detStats).text = if (s.count == 0) getString(R.string.no_valid) else listOf(
            getString(R.string.s_start, df.format(Date(s.start))),
            getString(R.string.s_duration, duration(s.durationMs)),
            getString(R.string.s_count, s.count, s.withGps),
            getString(R.string.s_distance, s.distanceKm),
            getString(R.string.s_mean, s.meanCpm, s.meanCpm / Reading.factor),
            getString(R.string.s_max, s.maxCpm, s.maxCpm / Reading.factor),
            getString(R.string.s_dose, s.doseUsv),
        ).joinToString("\n")
        val samples = currentSamples
        if (samples.isNotEmpty()) detChart.setData(samples, samples.first().t, samples.last().t)
        else detChart.setData(emptyList(), System.currentTimeMillis() - 60_000, System.currentTimeMillis())

        val pts = samples.filter { it.gps }.map { GeoPoint(it.lat!!, it.lon!!) }
        findViewById<TextView>(R.id.detMapHint).setText(if (pts.isEmpty()) R.string.no_gps_in_rec else R.string.legend)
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
        pm.menu.add(0, 5, 0, R.string.ex_safecast)
        pm.menu.add(0, 1, 1, R.string.ex_save_log)
        pm.menu.add(0, 2, 2, R.string.ex_share_log)
        pm.menu.add(0, 3, 3, R.string.ex_gpx)
        pm.menu.add(0, 4, 4, R.string.ex_kml)
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { pendingSave = rec.log; saveDoc.launch(rec.log.name) }
                2 -> share(rec.log, "text/plain")
                3 -> io.execute { val f = export(rec, "gpx", rec.toGpx()); runOnUiThread { share(f, "application/gpx+xml") } }
                4 -> io.execute { val f = export(rec, "kml", rec.toKml()); runOnUiThread { share(f, "application/vnd.google-earth.kml+xml") } }
                5 -> uploadDialog(rec)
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

    // ---------- Safecast-Upload ----------

    private fun uploadDialog(rec: Recording) {
        if (Prefs.apiKey.isBlank()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.sc_no_key_title)
                .setMessage(R.string.sc_no_key_msg)
                .setPositiveButton(R.string.to_settings) { _, _ ->
                    findViewById<BottomNavigationView>(R.id.nav).selectedItemId = R.id.nav_settings
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 8, 48, 0) }
        fun field(@StringRes label: Int, value: String, hint: Int? = null): EditText {
            box.addView(TextView(this).apply { setText(label); setPadding(0, 16, 0, 0) })
            return EditText(this).apply { setText(value); hint?.let { setHint(it) }; box.addView(this) }
        }
        val name = field(R.string.sc_name, rec.title)
        val desc = field(R.string.sc_desc, "", R.string.sc_desc_hint)
        val cities = field(R.string.sc_cities, Prefs.cities, R.string.sc_cities_hint)
        val credits = field(R.string.sc_credits, Prefs.credits, R.string.sc_credits_hint)
        box.addView(TextView(this).apply { setText(R.string.sc_upload_note); setPadding(0, 16, 0, 0); setTextColor(col(R.color.mute)) })
        AlertDialog.Builder(this)
            .setTitle(R.string.ex_safecast)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.upload) { _, _ ->
                Prefs.cities = cities.text.toString(); Prefs.credits = credits.text.toString()
                doUpload(rec, name.text.toString(), desc.text.toString(), cities.text.toString(), credits.text.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun doUpload(rec: Recording, name: String, desc: String, cities: String, credits: String) {
        val progress = AlertDialog.Builder(this).setMessage(R.string.uploading).setCancelable(false).show()
        io.execute {
            val result = try {
                Result.success(Safecast.upload(Prefs.apiKey, rec, name, desc, cities, credits))
            } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { id ->
                    rec.safecastId = id
                    if (current === rec) renderSafecastLink(rec)
                    AlertDialog.Builder(this)
                        .setTitle(R.string.sc_done_title)
                        .setMessage(getString(R.string.sc_done_msg, id))
                        .setPositiveButton(R.string.sc_open) { _, _ ->
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Safecast.importUrl(id))))
                        }
                        .setNegativeButton(R.string.close, null)
                        .show()
                }.onFailure { e ->
                    val msg = when {
                        e is Safecast.UploadException && (e.code == 401 || e.code == 403) -> getString(R.string.sc_err_key)
                        e is Safecast.UploadException -> getString(R.string.sc_err_http, e.code, e.message ?: "")
                        else -> getString(R.string.sc_err_net, e.message ?: e.javaClass.simpleName)
                    }
                    AlertDialog.Builder(this).setTitle(R.string.sc_err_title).setMessage(msg)
                        .setPositiveButton(R.string.close, null).show()
                }
            }
        }
    }

    private fun renameCurrent() {
        val rec = current ?: return
        val input = EditText(this).apply { setText(rec.title); setSelection(text.length) }
        val box = LinearLayout(this).apply { setPadding(48, 16, 48, 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                rec.rename(input.text.toString())
                findViewById<TextView>(R.id.detTitle).text = rec.title
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteCurrent() {
        val rec = current ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_msg, rec.title))
            .setPositiveButton(R.string.delete) { _, _ -> rec.delete(); closeDetail() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun duration(ms: Long): String {
        val m = ms / 60_000
        return if (m < 60) getString(R.string.dur_min, m) else getString(R.string.dur_h, m / 60, m % 60)
    }

    // ======================= Einstellungen =======================

    private val manualFields = listOf(
        "manual_fw" to (R.string.m_fw to "1.4.5"),
        "manual_pcb" to (R.string.m_pcb to "bGeigie Nano Kit v1.1r5a"),
        "manual_mcu" to (R.string.m_mcu to "Arduino Fio (ATmega328P, 3.3 V, 8 MHz)"),
        "manual_tube" to (R.string.m_tube to "LND 7317 (Pancake)"),
        "manual_gps" to (R.string.m_gps to "Adafruit Ultimate GPS v3, PA6H (MediaTek MT3339)"),
        "manual_logger" to (R.string.m_logger to "SparkFun OpenLog"),
        "manual_sd" to (R.string.m_sd to "Kingston microSDHC 8 GB, Class 4"),
        "manual_display" to (R.string.m_display to "SSD1306 OLED 1.3″, 128×64"),
        "manual_alarm" to (R.string.m_alarm to "150 CPM"),
        "manual_name" to (R.string.m_name to "Safecast"),
        "manual_display_unit" to (R.string.m_display_unit to "µSv/h (gm=0)"),
        "manual_bqmf" to (R.string.m_bqmf to "37 (Cs-137)"),
        "manual_battery" to (R.string.m_battery to "LiPo"),
        "manual_notes" to (R.string.m_notes to ""),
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
        buildPrefRows()
    }

    /** Ein Schalter-Eintrag. */
    private fun addSwitch(parent: LinearLayout, @StringRes title: Int, get: () -> Boolean, set: (Boolean) -> Unit) {
        val row = LayoutInflater.from(this).inflate(R.layout.row_pref, parent, false)
        row.findViewById<TextView>(R.id.prTitle).setText(title)
        row.findViewById<TextView>(R.id.prValue).visibility = View.GONE
        val sw = row.findViewById<MaterialSwitch>(R.id.prSwitch)
        sw.visibility = View.VISIBLE
        sw.isChecked = get()
        sw.setOnCheckedChangeListener { _, v -> set(v); afterPrefChange() }
        row.setOnClickListener { sw.toggle() }
        parent.addView(row)
    }

    /** Ein Eintrag mit Wert, Antippen öffnet einen Dialog. */
    private fun addValue(parent: LinearLayout, @StringRes title: Int, value: () -> String, onClick: (refresh: () -> Unit) -> Unit) {
        val row = LayoutInflater.from(this).inflate(R.layout.row_pref, parent, false)
        row.findViewById<TextView>(R.id.prTitle).setText(title)
        val tv = row.findViewById<TextView>(R.id.prValue)
        val refresh = { tv.text = value() }
        refresh()
        row.setOnClickListener { onClick(refresh) }
        parent.addView(row)
    }

    private fun afterPrefChange() {
        // Benachrichtigung neu aufbauen, falls der Service läuft
        if (Live.connected) BgeigieService.send(this, BgeigieService.ACTION_REFRESH)
        render()
    }

    private fun numberDialog(@StringRes title: Int, current: Double, decimals: Int, @StringRes msg: Int?, default: Double?, onSet: (Double) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(if (decimals == 0) current.toLong().toString() else String.format(Locale.ROOT, "%.${decimals}f", current))
            setSelection(text.length)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0)
            msg?.let { m -> addView(TextView(this@MainActivity).apply { setText(m); setTextColor(col(R.color.mute)); setPadding(0, 0, 0, 12) }) }
            addView(input)
        }
        val b = AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                input.text.toString().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 }?.let(onSet)
                    ?: toast(getString(R.string.invalid_number))
            }
            .setNegativeButton(R.string.cancel, null)
        if (default != null) b.setNeutralButton(R.string.reset_default) { _, _ -> onSet(default) }
        b.show()
    }

    private fun textDialog(@StringRes title: Int, current: String, @StringRes msg: Int?, onSet: (String) -> Unit) {
        val input = EditText(this).apply { setText(current); setSelection(text.length) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0)
            msg?.let { m -> addView(TextView(this@MainActivity).apply { setText(m); setTextColor(col(R.color.mute)); setPadding(0, 0, 0, 12) }) }
            addView(input)
        }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton(R.string.save) { _, _ -> onSet(input.text.toString()) }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun choiceDialog(@StringRes title: Int, labels: List<String>, values: List<String>, current: String, onSet: (String) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), values.indexOf(current).coerceAtLeast(0)) { d, i ->
                d.dismiss(); onSet(values[i])
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun buildPrefRows() {
        // Messung und Alarm
        val alarm = findViewById<LinearLayout>(R.id.prefAlarm)
        addSwitch(alarm, R.string.p_alarm, { Prefs.alarmOn }, { Prefs.alarmOn = it })
        addValue(alarm, R.string.p_alarm_level, {
            getString(R.string.v_alarm_level, Prefs.alarmUsvh, Math.round(Prefs.alarmUsvh * Reading.factor))
        }) { refresh ->
            numberDialog(R.string.p_alarm_level, Prefs.alarmUsvh, 3, R.string.p_alarm_level_msg, 0.45) {
                Prefs.alarmUsvh = it; refresh()
            }
        }
        addSwitch(alarm, R.string.p_alarm_sound, { Prefs.alarmSound }, { Prefs.alarmSound = it })
        addSwitch(alarm, R.string.p_alarm_vibrate, { Prefs.alarmVibrate }, { Prefs.alarmVibrate = it })
        addValue(alarm, R.string.p_factor, { getString(R.string.v_factor, Math.round(Prefs.cpmFactor)) }) { refresh ->
            numberDialog(R.string.p_factor, Prefs.cpmFactor, 0, R.string.p_factor_msg, Reading.DEFAULT_FACTOR) {
                Prefs.cpmFactor = it; refresh(); render()
            }
        }

        // Warnungen
        val warn = findViewById<LinearLayout>(R.id.prefWarn)
        addSwitch(warn, R.string.p_warn_gps, { Prefs.warnGps }, { Prefs.warnGps = it })
        addSwitch(warn, R.string.p_warn_conn, { Prefs.warnConn }, { Prefs.warnConn = it })
        addSwitch(warn, R.string.p_warn_battery, { Prefs.warnBattery }, { Prefs.warnBattery = it })
        addValue(warn, R.string.p_battery_low, { "${Prefs.batteryLowPercent} %" }) { refresh ->
            numberDialog(R.string.p_battery_low, Prefs.batteryLowPercent.toDouble(), 0, null, 20.0) {
                Prefs.batteryLowPercent = it.toInt().coerceIn(1, 99); refresh()
            }
        }

        // Aufzeichnung und Benachrichtigung
        val rec = findViewById<LinearLayout>(R.id.prefRec)
        addSwitch(rec, R.string.p_auto_record, { Prefs.autoRecord }, { Prefs.autoRecord = it })
        val plVals = listOf("fallback", "never")
        val plLabels = listOf(getString(R.string.o_phone_fallback), getString(R.string.o_phone_never))
        addValue(rec, R.string.p_phone_loc, { plLabels[plVals.indexOf(Prefs.phoneLocation).coerceAtLeast(0)] }) { refresh ->
            choiceDialog(R.string.p_phone_loc, plLabels, plVals, Prefs.phoneLocation) { v ->
                Prefs.phoneLocation = v; refresh()
                if (v == "fallback" && !PhoneLocation.hasPermission(this))
                    locPerm.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                if (v == "never") PhoneLocation.stop()
                afterPrefChange()
            }
        }
        addSwitch(rec, R.string.p_notif_values, { Prefs.notifValues }, { Prefs.notifValues = it })
        addSwitch(rec, R.string.p_notif_buttons, { Prefs.notifButtons }, { Prefs.notifButtons = it })

        // Anzeige
        val disp = findViewById<LinearLayout>(R.id.prefDisplay)
        val themeVals = listOf("system", "light", "dark")
        val themeLabels = listOf(getString(R.string.o_system), getString(R.string.o_light), getString(R.string.o_dark))
        addValue(disp, R.string.p_theme, { themeLabels[themeVals.indexOf(Prefs.theme).coerceAtLeast(0)] }) {
            choiceDialog(R.string.p_theme, themeLabels, themeVals, Prefs.theme) { v -> Prefs.theme = v; App.applyTheme(v) }
        }
        val langVals = listOf("system", "de", "en")
        val langLabels = listOf(getString(R.string.o_system), "Deutsch", "English")
        addValue(disp, R.string.p_language, { langLabels[langVals.indexOf(Prefs.language).coerceAtLeast(0)] }) {
            choiceDialog(R.string.p_language, langLabels, langVals, Prefs.language) { v -> Prefs.language = v; App.applyLanguage(v) }
        }
        val mainVals = listOf("usv", "cpm")
        val mainLabels = listOf(getString(R.string.o_usv), getString(R.string.o_cpm))
        addValue(disp, R.string.p_main_value, { mainLabels[mainVals.indexOf(Prefs.mainValue).coerceAtLeast(0)] }) { refresh ->
            choiceDialog(R.string.p_main_value, mainLabels, mainVals, Prefs.mainValue) { v ->
                Prefs.mainValue = v; refresh(); afterPrefChange()
            }
        }

        // Safecast
        val sc = findViewById<LinearLayout>(R.id.prefSafecast)
        addValue(sc, R.string.p_api_key, {
            val k = Prefs.apiKey
            if (k.isBlank()) getString(R.string.not_set) else "••••" + k.takeLast(4)
        }) { refresh -> textDialog(R.string.p_api_key, Prefs.apiKey, R.string.p_api_key_msg) { Prefs.apiKey = it; refresh() } }
        addValue(sc, R.string.p_credits, { Prefs.credits.ifBlank { getString(R.string.not_set) } }) { refresh ->
            textDialog(R.string.p_credits, Prefs.credits, R.string.sc_credits_hint) { Prefs.credits = it; refresh() }
        }
        addValue(sc, R.string.p_cities, { Prefs.cities.ifBlank { getString(R.string.not_set) } }) { refresh ->
            textDialog(R.string.p_cities, Prefs.cities, R.string.sc_cities_hint) { Prefs.cities = it; refresh() }
        }
        val link = TextView(this).apply {
            setText(R.string.sc_get_key); setTextColor(col(R.color.acc)); textSize = 15f
            minHeight = (40 * resources.displayMetrics.density).toInt(); gravity = android.view.Gravity.CENTER_VERTICAL
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Safecast.BASE + "/"))) }
        }
        sc.addView(link)
    }

    private fun renderSettings() {
        val keys = listOf(
            "nano_id" to R.string.i_nano_id, "nano_fw" to R.string.i_nano_fw, "bt_name" to R.string.i_bt_name, "bt_addr" to R.string.i_bt_addr,
            "manufacturer" to R.string.i_manufacturer, "model" to R.string.i_model,
            "ble_hw" to R.string.i_ble_hw, "ble_fw" to R.string.i_ble_fw,
        )
        findViewById<TextView>(R.id.setAuto).text = keys.joinToString("\n") { (k, label) -> "${getString(label)}: ${Live.deviceInfo[k] ?: "–"}" }
        findViewById<TextView>(R.id.setManual).text = manualFields.joinToString("\n") { (key, def) ->
            "${getString(def.first)}: ${prefs.getString(key, def.second).orEmpty().ifBlank { "–" }}"
        }
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        findViewById<TextView>(R.id.setVersion).text = getString(R.string.version, version)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        findViewById<Button>(R.id.btnBattery).visibility = if (ignoring) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.setBatteryHint).setText(if (ignoring) R.string.battery_opt_off else R.string.battery_opt_hint)
    }

    private fun editManual() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val inputs = manualFields.map { (key, def) ->
            box.addView(TextView(this).apply { setText(def.first); setPadding(0, 16, 0, 0) })
            EditText(this).apply { setText(prefs.getString(key, def.second)); box.addView(this) }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.sec_my_device)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.save) { _, _ ->
                val e = prefs.edit()
                manualFields.forEachIndexed { i, (key, _) -> e.putString(key, inputs[i].text.toString().trim()) }
                e.apply(); renderSettings()
            }
            .setNegativeButton(R.string.cancel, null)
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
            style = Paint.Style.STROKE; color = 0xFF2E7DFF.toInt(); strokeWidth = 5f
        }
        private val phoneRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f }
        private val pt = Point()

        override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
            if (shadow) return
            val proj = mapView.projection
            val rad = 5 * resources.displayMetrics.density
            for (p in source()) {
                if (!p.gps) continue
                proj.toPixels(GeoPoint(p.lat!!, p.lon!!), pt)
                if (p.phone) {
                    // Handy-Position: nur Ring in Dosisfarbe
                    phoneRing.color = Reading.colorFor(p.usvh)
                    c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, phoneRing)
                } else {
                    paint.color = Reading.colorFor(p.usvh)
                    c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, paint)
                    c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, ring)
                }
            }
            highlight()?.takeIf { it.gps }?.let { s ->
                proj.toPixels(GeoPoint(s.lat!!, s.lon!!), pt)
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad * 2.2f, hi)
            }
        }
    }
}
