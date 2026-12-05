package at.jogit.bgeigie

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var map: MapView
    private lateinit var chart: CpmChart
    private lateinit var follow: CheckBox
    private val listener: () -> Unit = { render() }
    private var zoomedIn = false

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) BgeigieService.send(this, BgeigieService.ACTION_CONNECT)
        else Toast.makeText(this, "Ohne Bluetooth-Berechtigung kann die App den Nano nicht erreichen.", Toast.LENGTH_LONG).show()
    }

    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val src = lastLog() ?: return@registerForActivityResult
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            Toast.makeText(this, "Gespeichert", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().userAgentValue = packageName
        Configuration.getInstance().osmdroidBasePath = File(cacheDir, "osmdroid")
        Configuration.getInstance().osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        setContentView(R.layout.activity_main)

        val d = resources.displayMetrics.density
        for (id in listOf(R.id.card1, R.id.card2, R.id.card3, R.id.card4, R.id.card5)) {
            findViewById<View>(id).background = GradientDrawable().apply {
                setColor(0xFF192027.toInt()); cornerRadius = 14 * d; setStroke((1 * d).toInt(), 0xFF2A333D.toInt())
            }
        }

        chart = findViewById(R.id.chart)
        follow = findViewById(R.id.follow)
        map = findViewById(R.id.map)
        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)
        map.controller.setZoom(12.0)
        map.controller.setCenter(GeoPoint(48.2082, 16.3738))
        map.overlays.add(TrackOverlay())
        // Karte im ScrollView verschiebbar machen
        map.setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            if (Live.connected) BgeigieService.send(this, BgeigieService.ACTION_STOP) else ensurePermsAndConnect()
        }
        findViewById<Button>(R.id.btnRec).setOnClickListener {
            BgeigieService.send(this, if (Live.recording) BgeigieService.ACTION_REC_STOP else BgeigieService.ACTION_REC_START)
        }
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val f = lastLog() ?: return@setOnClickListener toast("Noch keine Aufzeichnung")
            saveDoc.launch(f.name)
        }
        findViewById<Button>(R.id.btnShare).setOnClickListener { share() }
        findViewById<Button>(R.id.btnDemo).setOnClickListener {
            if (hasPerms()) BgeigieService.send(this, BgeigieService.ACTION_DEMO) else ensurePermsAndConnect()
        }
        findViewById<Button>(R.id.btnForget).setOnClickListener {
            if (hasPerms()) BgeigieService.send(this, BgeigieService.ACTION_FORGET) else ensurePermsAndConnect()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            BgeigieService.send(this, BgeigieService.ACTION_STOP)
        }

        // Beim Start automatisch verbinden, wenn die Berechtigungen schon da sind
        if (hasPerms()) BgeigieService.send(this, BgeigieService.ACTION_CONNECT) else ensurePermsAndConnect()
    }

    override fun onResume() { super.onResume(); map.onResume(); Live.addListener(listener); render() }
    override fun onPause() { Live.removeListener(listener); map.onPause(); super.onPause() }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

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

    private fun lastLog(): File? =
        File(filesDir, "logs").listFiles()?.filter { it.name.endsWith(".LOG") }?.maxByOrNull { it.lastModified() }

    private fun share() {
        val f = lastLog() ?: return toast("Noch keine Aufzeichnung")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val i = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, f.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "LOG-Datei teilen"))
    }

    private fun render() {
        findViewById<TextView>(R.id.status).text = Live.status
        findViewById<Button>(R.id.btnConnect).text = if (Live.connected) "Trennen" else "Verbinden"
        val rec = findViewById<Button>(R.id.btnRec)
        rec.text = if (Live.recording) "Stopp" else "Aufzeichnen"
        rec.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (Live.recording) 0xFFFF5A5F.toInt() else 0xFF2A333D.toInt()
        )

        val r = Live.last
        val usv = findViewById<TextView>(R.id.usv)
        val cpm = findViewById<TextView>(R.id.cpm)
        val details = findViewById<TextView>(R.id.details)
        if (r != null) {
            usv.text = String.format(Locale.GERMAN, "%.3f", r.usvh)
            cpm.text = r.cpm.toString()
            val time = SimpleDateFormat("HH:mm:ss", Locale.GERMAN).format(Date(Live.lastAt))
            details.text = buildString {
                append("Impulse / 5 s: ${r.cp5}    gesamt: ${r.total}\n")
                append("Messung gültig: ${if (r.radValid) "ja" else "nein"}\n")
                append("GPS: ${if (r.gpsValid) "Fix" else "kein Fix"}")
                r.sats?.let { append("    Satelliten: $it") }
                if (r.gpsValid && r.lat != null && r.lon != null)
                    append(String.format(Locale.ROOT, "\n%.5f, %.5f · %.0f m", r.lat, r.lon, r.alt))
                append("\nGerät ${r.deviceId} · letzte Messung $time")
            }
            val level = findViewById<View>(R.id.level)
            val full = (level.parent as View).width - (level.parent as View).paddingLeft - (level.parent as View).paddingRight
            level.layoutParams = level.layoutParams.apply { width = (full * minOf(1.0, r.usvh)).toInt().coerceAtLeast(4) }
            level.setBackgroundColor(Reading.colorFor(r.usvh))

            if (r.gpsValid && r.lat != null && r.lon != null && follow.isChecked) {
                if (!zoomedIn) { map.controller.setZoom(16.0); zoomedIn = true }
                map.controller.animateTo(GeoPoint(r.lat, r.lon))
            }
        } else {
            details.text = "Noch keine Daten"
        }
        chart.setData(Live.history.toList())
        map.invalidate()

        findViewById<TextView>(R.id.recinfo).text = when {
            Live.recording -> "Läuft: ${Live.recCount} Messungen, ${Live.recFix} mit GPS · ${Live.recFile?.name}"
            lastLog() != null -> "Letzte Aufzeichnung: ${lastLog()?.name}"
            else -> "Noch keine Aufzeichnung"
        }
        findViewById<TextView>(R.id.rawTitle).text =
            "Rohdaten · ${Live.checksumErrors} Prüfsummenfehler"
        findViewById<TextView>(R.id.raw).text = Live.rawLines.joinToString("\n")
    }

    /** Zeichnet die aufgezeichneten Messpunkte als farbige Kreise. */
    private inner class TrackOverlay : Overlay() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFF101418.toInt(); strokeWidth = 2f
        }
        private val pt = Point()

        override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
            if (shadow) return
            val proj = mapView.projection
            val rad = 5 * resources.displayMetrics.density
            for (p in Live.track) {
                proj.toPixels(GeoPoint(p.lat, p.lon), pt)
                paint.color = Reading.colorFor(p.usvh)
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, paint)
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, ring)
            }
        }
    }
}
