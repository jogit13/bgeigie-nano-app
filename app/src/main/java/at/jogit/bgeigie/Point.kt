package at.jogit.bgeigie

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

/** Abschirm-Materialien für die Gamma-Stufe der Punktmessung (Dichte in g/cm³). */
object Shield {
    data class Material(val key: String, val density: Double, val nameRes: Int)

    val materials = listOf(
        Material("case", 1.20, R.string.mat_case),
        Material("aluminium", 2.70, R.string.mat_aluminium),
        Material("acrylic", 1.18, R.string.mat_acrylic),
        Material("glass", 2.50, R.string.mat_glass),
        Material("steel", 7.85, R.string.mat_steel),
        Material("copper", 8.96, R.string.mat_copper),
        Material("lead", 11.34, R.string.mat_lead),
    )

    fun byKey(k: String) = materials.firstOrNull { it.key == k } ?: materials[0]

    /** Flächendichte in g/cm² (Dicke in mm). */
    fun areal(key: String, mm: Double) = byKey(key).density * mm / 10.0

    /** Ab dieser Flächendichte gelten alle Betas (auch Bi-214) als abgehalten. */
    const val FULL = 1.6
    /** Ab hier reicht es für Uranglas (Pa-234m). */
    const val URANIUM_GLASS = 1.1
}

/** Eine Messstufe: Impulse über eine Zeit. */
data class Stage(val counts: Long, val seconds: Int) {
    val cpm: Double get() = counts * 60.0 / seconds
    /** Poisson-Unsicherheit (1 σ) in CPM */
    val sigma: Double get() = sqrt(counts.toDouble().coerceAtLeast(1.0)) * 60.0 / seconds
}

/** Ergebnis einer Komponente (Netto-CPM). */
data class Component(val key: String, val net: Double, val sigma: Double) {
    /** Nachweisbar, wenn größer als die zweifache Unsicherheit. */
    val detected: Boolean get() = net > 2 * sigma
}

class PointMeasurement(val id: String) {
    var name: String = ""
    var notes: String = ""
    var created: Long = System.currentTimeMillis()
    var deviceId: String = ""
    var factor: Double = Reading.factor
    var shieldMaterial: String = "case"
    var shieldMm: Double = 2.0
    val stages = LinkedHashMap<String, Stage>() // bg, open, paper, shield
    var lat: Double? = null
    var lon: Double? = null
    var accuracy: Double? = null
    var locSource: String = "" // "phone" | "nano"

    val areal: Double get() = Shield.areal(shieldMaterial, shieldMm)

    fun components(): List<Component> {
        val bg = stages[BG]; val open = stages[OPEN]; val paper = stages[PAPER]; val shield = stages[SHIELD]
        fun diff(key: String, a: Stage?, b: Stage?) =
            if (a != null && b != null) Component(key, a.cpm - b.cpm, sqrt(a.sigma * a.sigma + b.sigma * b.sigma)) else null
        val out = ArrayList<Component>()
        diff("alpha", open, paper)?.let { out += it }
        if (paper != null) diff("beta", paper, shield)?.let { out += it }
        else diff("alphabeta", open, shield)?.let { out += it }
        diff("gamma", shield, bg)?.let { out += it }
        diff("total", open, bg)?.let { out += it }
        return out
    }

    /** Wie viel mal höher als der Hintergrund (offen gegen Hintergrund). */
    fun ratio(): Double? {
        val bg = stages[BG] ?: return null; val open = stages[OPEN] ?: return null
        return if (bg.cpm > 0) open.cpm / bg.cpm else null
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("notes", notes); put("created", created)
        put("device", deviceId); put("factor", factor)
        put("shield_material", shieldMaterial); put("shield_mm", shieldMm)
        put("stages", JSONObject().apply {
            stages.forEach { (k, s) -> put(k, JSONObject().apply { put("counts", s.counts); put("seconds", s.seconds) }) }
        })
        lat?.let { put("lat", it) }; lon?.let { put("lon", it) }; accuracy?.let { put("accuracy", it) }
        put("loc_source", locSource)
    }

    fun photo(ctx: Context) = File(dir(ctx), "$id.jpg")

    fun save(ctx: Context) { File(dir(ctx), "$id.json").writeText(toJson().toString()) }

    fun delete(ctx: Context) { File(dir(ctx), "$id.json").delete(); photo(ctx).delete() }

    fun csvRow(): String {
        val c = components().associateBy { it.key }
        fun v(k: String) = c[k]?.let { String.format(Locale.ROOT, "%.1f;%.1f", it.net, it.sigma) } ?: ";"
        fun st(k: String) = stages[k]?.let { String.format(Locale.ROOT, "%.1f", it.cpm) } ?: ""
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(created))
        return listOf(
            date, csv(name), csv(notes), st(BG), st(OPEN), st(PAPER), st(SHIELD),
            v("alpha"), v("beta"), v("gamma"),
            c["gamma"]?.let { String.format(Locale.ROOT, "%.4f", it.net / factor) } ?: "",
            shieldMaterial, String.format(Locale.ROOT, "%.1f", shieldMm),
            lat?.let { String.format(Locale.ROOT, "%.6f", it) } ?: "", lon?.let { String.format(Locale.ROOT, "%.6f", it) } ?: "",
            accuracy?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "", locSource, deviceId,
        ).joinToString(";")
    }

    private fun csv(s: String) = "\"" + s.replace("\"", "\"\"").replace("\n", " ") + "\""

    companion object {
        const val BG = "bg"; const val OPEN = "open"; const val PAPER = "paper"; const val SHIELD = "shield"
        const val CSV_HEADER = "date;name;notes;bg_cpm;open_cpm;paper_cpm;shield_cpm;alpha_net;alpha_sigma;beta_net;beta_sigma;gamma_net;gamma_sigma;gamma_usvh;shield_material;shield_mm;lat;lon;accuracy_m;location_source;device"

        fun dir(ctx: Context) = File(ctx.filesDir, "points").apply { mkdirs() }

        fun newId(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())

        fun load(ctx: Context, id: String): PointMeasurement? = try {
            val j = JSONObject(File(dir(ctx), "$id.json").readText())
            PointMeasurement(id).apply {
                name = j.optString("name"); notes = j.optString("notes"); created = j.optLong("created")
                deviceId = j.optString("device"); factor = j.optDouble("factor", Reading.DEFAULT_FACTOR)
                shieldMaterial = j.optString("shield_material", "case"); shieldMm = j.optDouble("shield_mm", 2.0)
                j.optJSONObject("stages")?.let { st ->
                    st.keys().forEach { k -> st.optJSONObject(k)?.let { stages[k] = Stage(it.optLong("counts"), it.optInt("seconds", 1)) } }
                }
                if (j.has("lat")) lat = j.optDouble("lat"); if (j.has("lon")) lon = j.optDouble("lon")
                if (j.has("accuracy")) accuracy = j.optDouble("accuracy")
                locSource = j.optString("loc_source")
            }
        } catch (_: Exception) { null }

        fun list(ctx: Context): List<PointMeasurement> =
            dir(ctx).listFiles()?.filter { it.name.endsWith(".json") }?.sortedByDescending { it.name }
                ?.mapNotNull { load(ctx, it.nameWithoutExtension) } ?: emptyList()
    }
}
