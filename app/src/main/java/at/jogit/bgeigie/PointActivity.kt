package at.jogit.bgeigie

import android.Manifest
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Geführte Punktmessung: Hintergrund, Fenster offen, mit Papier, mit Abschirmung.
 * Gezählt werden die Impulse pro 5 s des Nano (nicht der 60-s-Mittelwert).
 * Mit Extra "id" wird eine gespeicherte Messung angezeigt.
 */
class PointActivity : AppCompatActivity() {

    private lateinit var pm: PointMeasurement
    private var viewMode = false
    private var paperStage = true
    private var order = listOf<String>()
    private var idx = 0
    private var running = false
    private var settle = false
    private var counts = 0L
    private var seconds = 0
    private var target = 120
    private var pausedRecording = false
    private var photoTaken = false

    private val loc: Locale get() = resources.configuration.locales[0]
    private fun fmt(p: String, vararg a: Any?) = String.format(loc, p, *a)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private val readingListener: (Reading) -> Unit = { r -> onReading(r) }

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) { photoTaken = true; showPhoto() }
    }

    private val locPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        fetchLocation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_point)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val id = intent.getStringExtra("id")
        if (id != null) {
            pm = PointMeasurement.load(this, id) ?: run { finish(); return }
            viewMode = true
            showSaved()
        } else {
            pm = PointMeasurement(PointMeasurement.newId())
            pm.shieldMaterial = Prefs.shieldMaterial
            pm.shieldMm = Prefs.shieldMm
            setupForm()
            if (Live.recording) askPauseRecording()
        }

        findViewById<View>(R.id.ptBack).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!viewMode && (running || pm.stages.isNotEmpty())) {
                    AlertDialog.Builder(this@PointActivity)
                        .setMessage(R.string.pt_discard_q)
                        .setPositiveButton(R.string.pt_discard) { _, _ -> discard() }
                        .setNegativeButton(R.string.cancel, null).show()
                } else { if (!viewMode) resumeRecordingPrompt(); finishSafely() }
            }
        })
    }

    override fun onResume() { super.onResume(); Live.readingListeners.add(readingListener); updateStatus() }
    override fun onPause() { Live.readingListeners.remove(readingListener); super.onPause() }

    private fun finishSafely() { if (!isFinishing) finish() }

    private fun updateStatus() {
        findViewById<TextView>(R.id.ptStatus).text = if (viewMode) "" else
            if (Live.connected) Live.status else getString(R.string.pt_not_connected)
    }

    // ---------------- Vorbereitung ----------------

    private fun askPauseRecording() {
        AlertDialog.Builder(this)
            .setTitle(R.string.pt_rec_running_title)
            .setMessage(R.string.pt_rec_running_msg)
            .setCancelable(false)
            .setPositiveButton(R.string.pt_rec_stop) { _, _ ->
                BgeigieService.send(this, BgeigieService.ACTION_REC_STOP); pausedRecording = true
            }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .show()
    }

    private fun resumeRecordingPrompt() {
        if (!pausedRecording) return
        pausedRecording = false
        // Hinweis per Toast; Aufzeichnung wird auf Wunsch über den Live-Tab neu gestartet
        BgeigieService.send(this, BgeigieService.ACTION_REC_START)
        toast(getString(R.string.pt_rec_resumed))
    }

    private fun setupForm() {
        val group = findViewById<MaterialButtonToggleGroup>(R.id.ptDur)
        group.check(when (Prefs.pointMinutes) { 1 -> R.id.ptD1; 5 -> R.id.ptD5; else -> R.id.ptD2 })
        group.addOnButtonCheckedListener { _, bid, checked ->
            if (checked) Prefs.pointMinutes = when (bid) { R.id.ptD1 -> 1; R.id.ptD5 -> 5; else -> 2 }
        }
        buildSetupRows()
        findViewById<Button>(R.id.ptStart).setOnClickListener { begin() }
    }

    private fun buildSetupRows() {
        val box = findViewById<LinearLayout>(R.id.ptPrefs)
        box.removeAllViews()
        fun row(title: Int): View = LayoutInflater.from(this).inflate(R.layout.row_pref, box, false).also {
            it.findViewById<TextView>(R.id.prTitle).setText(title); box.addView(it)
        }
        // Papier-Stufe
        row(R.string.pt_paper_stage).apply {
            findViewById<TextView>(R.id.prValue).setText(R.string.pt_paper_stage_sub)
            val sw = findViewById<MaterialSwitch>(R.id.prSwitch)
            sw.visibility = View.VISIBLE; sw.isChecked = paperStage
            sw.setOnCheckedChangeListener { _, v -> paperStage = v }
            setOnClickListener { sw.toggle() }
        }
        // Abschirmung
        row(R.string.pt_shield).apply {
            findViewById<TextView>(R.id.prValue).text = shieldLabel()
            setOnClickListener { chooseShield() }
        }
        findViewById<TextView>(R.id.ptShieldNote).text = shieldNote() ?: ""
    }

    private fun shieldLabel() = fmt("%s, %.1f mm (%.2f g/cm²)",
        getString(Shield.byKey(pm.shieldMaterial).nameRes), pm.shieldMm, pm.areal)

    /** Hinweis, wenn die Abschirmung nicht alle Betas abhält. */
    private fun shieldNote(): String? = when {
        pm.shieldMaterial == "lead" -> getString(R.string.pt_note_lead)
        pm.areal < Shield.URANIUM_GLASS -> getString(R.string.pt_note_thin)
        pm.areal < Shield.FULL -> getString(R.string.pt_note_medium)
        else -> null
    }

    private fun chooseShield() {
        val mats = Shield.materials
        val labels = mats.map { getString(it.nameRes) + fmt(" (%.2f g/cm³)", it.density) }.toTypedArray()
        AlertDialog.Builder(this).setTitle(R.string.pt_shield)
            .setSingleChoiceItems(labels, mats.indexOfFirst { it.key == pm.shieldMaterial }) { d, i ->
                d.dismiss()
                pm.shieldMaterial = mats[i].key
                if (mats[i].key == "case") { pm.shieldMm = 2.0; saveShield(); buildSetupRows() } else askThickness()
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun askThickness() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.ROOT, "%.1f", pm.shieldMm)); setSelection(text.length)
        }
        val box = LinearLayout(this).apply { setPadding(48, 16, 48, 0); addView(input) }
        AlertDialog.Builder(this).setTitle(R.string.pt_thickness).setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                input.text.toString().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 }?.let { pm.shieldMm = it }
                saveShield(); buildSetupRows()
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun saveShield() { Prefs.shieldMaterial = pm.shieldMaterial; Prefs.shieldMm = pm.shieldMm }

    // ---------------- Messstufen ----------------

    private fun begin() {
        if (!Live.connected) { toast(getString(R.string.pt_not_connected)); return }
        target = Prefs.pointMinutes * 60
        order = listOfNotNull(PointMeasurement.BG, PointMeasurement.OPEN,
            if (paperStage) PointMeasurement.PAPER else null, PointMeasurement.SHIELD)
        idx = 0
        findViewById<View>(R.id.ptSetup).visibility = View.GONE
        findViewById<View>(R.id.ptStep).visibility = View.VISIBLE
        findViewById<Button>(R.id.ptGo).setOnClickListener { onGo() }
        findViewById<Button>(R.id.ptSkip).setOnClickListener { onSkip() }
        showStep()
    }

    private fun stepText(key: String): String = when (key) {
        PointMeasurement.BG -> getString(R.string.pt_i_bg)
        PointMeasurement.OPEN -> getString(R.string.pt_i_open)
        PointMeasurement.PAPER -> getString(R.string.pt_i_paper)
        else -> if (pm.shieldMaterial == "case") getString(R.string.pt_i_case)
        else getString(R.string.pt_i_shield, getString(Shield.byKey(pm.shieldMaterial).nameRes), pm.shieldMm)
    }

    private fun stepName(key: String): String = getString(when (key) {
        PointMeasurement.BG -> R.string.pt_s_bg
        PointMeasurement.OPEN -> R.string.pt_s_open
        PointMeasurement.PAPER -> R.string.pt_s_paper
        else -> R.string.pt_s_shield
    })

    private fun showStep() {
        val key = order[idx]
        running = false
        findViewById<TextView>(R.id.ptStepTitle).text = getString(R.string.pt_step_of, idx + 1, order.size, stepName(key))
        findViewById<TextView>(R.id.ptStepText).text = stepText(key)
        findViewById<Button>(R.id.ptGo).setText(R.string.pt_measure)
        findViewById<Button>(R.id.ptSkip).setText(if (key == PointMeasurement.OPEN) R.string.cancel else R.string.pt_skip)
        findViewById<TextView>(R.id.ptLive).text = "–"
        findViewById<TextView>(R.id.ptLiveSub).text = getString(R.string.pt_ready, target / 60)
        findViewById<LinearProgressIndicator>(R.id.ptProgress).progress = 0
        renderDone()
    }

    private fun onGo() {
        if (running) return
        if (!Live.connected) { toast(getString(R.string.pt_not_connected)); return }
        counts = 0; seconds = 0; settle = true; running = true
        findViewById<Button>(R.id.ptGo).setText(R.string.pt_running)
        findViewById<TextView>(R.id.ptLiveSub).text = getString(R.string.pt_settling)
    }

    private fun onSkip() {
        val key = order[idx]
        if (key == PointMeasurement.OPEN) { discard(); return } // ohne offene Messung keine Auswertung
        running = false
        pm.stages.remove(key)
        next()
    }

    private fun onReading(r: Reading) {
        if (!running) return
        if (settle) { settle = false; return } // erstes Paket kann Impulse von vor dem Start enthalten
        counts += r.cp5; seconds += 5
        if (pm.deviceId.isBlank()) pm.deviceId = r.deviceId
        val cpm = counts * 60.0 / seconds
        findViewById<TextView>(R.id.ptLive).text = fmt("%.1f CPM", cpm)
        findViewById<TextView>(R.id.ptLiveSub).text = getString(R.string.pt_progress, counts, seconds, target)
        findViewById<LinearProgressIndicator>(R.id.ptProgress).progress = (seconds * 1000 / target).coerceAtMost(1000)
        if (seconds >= target) {
            running = false
            pm.stages[order[idx]] = Stage(counts, seconds)
            vibrateShort()
            next()
        }
    }

    private fun next() {
        idx++
        if (idx >= order.size) showResultEntry() else showStep()
    }

    private fun renderDone() {
        findViewById<TextView>(R.id.ptDone).text = pm.stages.entries.joinToString("\n") { (k, s) ->
            "✓ " + stepName(k) + fmt(": %.1f ± %.1f CPM", s.cpm, s.sigma)
        }
    }

    private fun vibrateShort() {
        try {
            val v = getSystemService(android.os.Vibrator::class.java)
            v?.vibrate(android.os.VibrationEffect.createOneShot(250, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    // ---------------- Ergebnis ----------------

    private fun showResultEntry() {
        running = false
        findViewById<View>(R.id.ptStep).visibility = View.GONE
        findViewById<View>(R.id.ptResult).visibility = View.VISIBLE
        findViewById<View>(R.id.ptMeta).visibility = View.VISIBLE
        renderResult()
        findViewById<Button>(R.id.ptPhotoBtn).setOnClickListener { capturePhoto() }
        findViewById<Button>(R.id.ptPrimary).setText(R.string.save)
        findViewById<Button>(R.id.ptPrimary).setOnClickListener { saveNew() }
        findViewById<Button>(R.id.ptSecondary).setText(R.string.pt_discard)
        findViewById<Button>(R.id.ptSecondary).setOnClickListener { discard() }
        findViewById<EditText>(R.id.ptName).setText(getString(R.string.pt_default_name,
            SimpleDateFormat("dd.MM.yyyy HH:mm", loc).format(Date(pm.created))))
        // Position: Nano-Fix bevorzugt, sonst Handy
        val r = Live.last
        if (r != null && r.gpsValid && r.lat != null && r.lon != null && System.currentTimeMillis() - Live.lastAt < 30_000) {
            pm.lat = r.lat; pm.lon = r.lon; pm.accuracy = null; pm.locSource = "nano"; renderLocation()
        } else if (PhoneLocation.hasPermission(this)) fetchLocation()
        else locPerm.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun fetchLocation() {
        findViewById<TextView>(R.id.ptLoc).setText(R.string.pt_loc_searching)
        PhoneLocation.current(this) { l ->
            if (l != null) { pm.lat = l.latitude; pm.lon = l.longitude; pm.accuracy = l.accuracy.toDouble(); pm.locSource = "phone" }
            renderLocation()
        }
    }

    private fun renderLocation() {
        val tv = findViewById<TextView>(R.id.ptLoc)
        val link = findViewById<TextView>(R.id.ptLocLink)
        val la = pm.lat; val lo = pm.lon
        if (la == null || lo == null) {
            tv.setText(R.string.pt_loc_none); link.visibility = View.GONE; return
        }
        val src = getString(if (pm.locSource == "nano") R.string.pt_src_nano else R.string.pt_src_phone)
        tv.text = fmt("%.5f, %.5f", la, lo) + (pm.accuracy?.let { fmt(" · ± %.0f m", it) } ?: "") + " · " + src
        link.visibility = View.VISIBLE
        link.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(
                String.format(Locale.ROOT, "https://www.openstreetmap.org/?mlat=%.6f&mlon=%.6f#map=17/%.6f/%.6f", la, lo, la, lo))))
        }
    }

    /** Ergebnistext für Anzeige und Teilen. */
    private fun resultText(): String {
        val sb = StringBuilder()
        val comps = pm.components()
        val names = mapOf("alpha" to R.string.c_alpha, "beta" to R.string.c_beta, "alphabeta" to R.string.c_alphabeta,
            "gamma" to R.string.c_gamma, "total" to R.string.c_total)
        for (c in comps) {
            sb.append(getString(names[c.key] ?: R.string.c_total)).append(": ")
            if (c.detected) {
                sb.append(fmt("%.1f ± %.1f CPM", c.net, c.sigma))
                if (c.key == "gamma") sb.append(fmt("  (≈ %.3f µSv/h)", c.net / pm.factor))
            } else sb.append(getString(R.string.c_not_detected, 2 * c.sigma))
            sb.append('\n')
        }
        pm.ratio()?.let { sb.append(getString(R.string.c_ratio, it)).append('\n') }
        sb.append('\n').append(getString(R.string.c_stages)).append('\n')
        pm.stages.forEach { (k, s) -> sb.append("  ").append(stepName(k)).append(fmt(": %.1f ± %.1f CPM (%d %s, %d s)\n", s.cpm, s.sigma, s.counts, getString(R.string.c_counts), s.seconds)) }
        sb.append('\n').append(getString(R.string.pt_shield)).append(": ").append(shieldLabel())
        return sb.toString().trim()
    }

    private fun renderResult() {
        findViewById<TextView>(R.id.ptResultText).text = resultText()
        val notes = ArrayList<String>()
        if (pm.stages[PointMeasurement.SHIELD] != null) shieldNote()?.let { notes += it }
        notes += getString(R.string.pt_note_efficiency)
        findViewById<TextView>(R.id.ptResultNotes).text = notes.joinToString("\n\n")
    }

    private fun capturePhoto() {
        val f = pm.photo(this)
        f.parentFile?.mkdirs()
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        try { takePhoto.launch(uri) } catch (_: Exception) { toast(getString(R.string.pt_no_camera)) }
    }

    private fun showPhoto() {
        val f = pm.photo(this)
        val iv = findViewById<ImageView>(R.id.ptPhoto)
        if (!f.exists()) { iv.visibility = View.GONE; return }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, opts)
        var sample = 1
        while (opts.outWidth / sample > 1600) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
        if (bmp != null) { iv.setImageBitmap(bmp); iv.visibility = View.VISIBLE }
        findViewById<Button>(R.id.ptPhotoBtn).setText(R.string.pt_retake_photo)
    }

    private fun saveNew() {
        pm.name = findViewById<EditText>(R.id.ptName).text.toString().trim()
        pm.notes = findViewById<EditText>(R.id.ptNotes).text.toString().trim()
        pm.factor = Reading.factor
        pm.save(this)
        toast(getString(R.string.saved))
        resumeRecordingPrompt()
        viewMode = true
        showSaved()
    }

    private fun discard() {
        running = false
        if (!viewMode) pm.photo(this).delete()
        resumeRecordingPrompt()
        finish()
    }

    // ---------------- Anzeige einer gespeicherten Messung ----------------

    private fun showSaved() {
        findViewById<View>(R.id.ptSetup).visibility = View.GONE
        findViewById<View>(R.id.ptStep).visibility = View.GONE
        findViewById<View>(R.id.ptResult).visibility = View.VISIBLE
        findViewById<View>(R.id.ptMeta).visibility = View.VISIBLE
        findViewById<TextView>(R.id.ptTitle).text = pm.name.ifBlank { getString(R.string.point) }
        findViewById<TextView>(R.id.ptStatus).text =
            SimpleDateFormat("dd.MM.yyyy HH:mm", loc).format(Date(pm.created)) + (if (pm.deviceId.isNotBlank()) " · Nano ${pm.deviceId}" else "")
        renderResult()
        renderLocation()
        showPhoto()
        findViewById<EditText>(R.id.ptName).setText(pm.name)
        findViewById<EditText>(R.id.ptNotes).setText(pm.notes)
        findViewById<Button>(R.id.ptPhotoBtn).setOnClickListener { capturePhoto() }
        findViewById<Button>(R.id.ptPrimary).setText(R.string.save)
        findViewById<Button>(R.id.ptPrimary).setOnClickListener {
            pm.name = findViewById<EditText>(R.id.ptName).text.toString().trim()
            pm.notes = findViewById<EditText>(R.id.ptNotes).text.toString().trim()
            pm.save(this); toast(getString(R.string.saved))
            findViewById<TextView>(R.id.ptTitle).text = pm.name.ifBlank { getString(R.string.point) }
        }
        findViewById<Button>(R.id.ptSecondary).setText(R.string.delete)
        findViewById<Button>(R.id.ptSecondary).setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.pt_delete_q)
                .setPositiveButton(R.string.delete) { _, _ -> pm.delete(this); finish() }
                .setNegativeButton(R.string.cancel, null).show()
        }
        findViewById<Button>(R.id.ptShare).apply { visibility = View.VISIBLE; setOnClickListener { shareText() } }
    }

    private fun shareText() {
        val text = buildString {
            append(pm.name.ifBlank { getString(R.string.point) }).append('\n')
            append(SimpleDateFormat("dd.MM.yyyy HH:mm", loc).format(Date(pm.created))).append("\n\n")
            if (pm.notes.isNotBlank()) append(pm.notes).append("\n\n")
            append(resultText())
            val la = pm.lat; val lo = pm.lon
            if (la != null && lo != null) append('\n').append(String.format(Locale.ROOT,
                "\nhttps://www.openstreetmap.org/?mlat=%.6f&mlon=%.6f", la, lo))
        }
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val f = pm.photo(this)
        if (f.exists()) {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            i.setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, getString(R.string.pt_share)))
    }
}
