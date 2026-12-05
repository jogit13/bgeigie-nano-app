package at.jogit.bgeigie

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Stats(
    val count: Int,
    val withGps: Int,
    val start: Long,
    val end: Long,
    val meanCpm: Double,
    val maxCpm: Int,
    val doseUsv: Double,
    val distanceKm: Double,
) {
    val durationMs: Long get() = (end - start).coerceAtLeast(0)
}

/**
 * Eine Aufzeichnung besteht aus bis zu drei Dateien im Ordner logs/:
 *  - <name>.LOG   Originalzeilen des Nano (Safecast-Format, unverändert)
 *  - <name>.times Handy-Zeitstempel (ms) je Messzeile, für Diagramm und Statistik
 *  - <name>.json  Titel und zwischengespeicherte Statistik
 */
class Recording(val log: File) {
    val base: String = log.nameWithoutExtension
    private val dir: File = log.parentFile!!
    val timesFile = File(dir, "$base.times")
    val metaFile = File(dir, "$base.json")
    val phoneFile = File(dir, "$base.phone")

    private fun meta(): JSONObject =
        try { if (metaFile.exists()) JSONObject(metaFile.readText()) else JSONObject() } catch (_: Exception) { JSONObject() }

    var title: String
        get() = meta().optString("title").ifBlank { defaultTitle() }
        set(v) { val m = meta(); m.put("title", v.trim()); metaFile.writeText(m.toString()) }

    private fun defaultTitle(): String = try {
        val d = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).parse(base)!!
        SimpleDateFormat("dd.MM.yyyy, HH:mm", Locale.ROOT).format(d)
    } catch (_: Exception) { base }

    /** Messpunkte laden. Ohne .times-Datei werden 5-s-Abstände angenommen. */
    fun samples(): List<Sample> {
        val lines = log.readLines().filter { it.startsWith("\$BNRDD") && Reading.checksumOk(it) }
        val times = if (timesFile.exists()) timesFile.readLines().mapNotNull { it.trim().toLongOrNull() } else emptyList()
        val fallbackEnd = log.lastModified()
        // Handy-Positionen: Index der Messzeile -> (lat, lon)
        val phone = HashMap<Int, Pair<Double, Double>>()
        if (phoneFile.exists()) phoneFile.readLines().forEach { ln ->
            val p = ln.split(',')
            val i = p.getOrNull(0)?.toIntOrNull(); val la = p.getOrNull(2)?.toDoubleOrNull(); val lo = p.getOrNull(3)?.toDoubleOrNull()
            if (i != null && la != null && lo != null) phone[i] = la to lo
        }
        return lines.mapIndexedNotNull { i, l ->
            val r = Reading.parse(l) ?: return@mapIndexedNotNull null
            val t = times.getOrNull(i) ?: (fallbackEnd - (lines.size - 1 - i) * 5000L)
            val fix = r.gpsValid && r.lat != null && r.lon != null
            val ph = phone[i]
            if (!fix && ph != null) Sample(t, r.cpm, ph.first, ph.second, 0.0, true, phone = true, cp5 = r.cp5)
            else Sample(t, r.cpm, r.lat, r.lon, r.alt, fix, cp5 = r.cp5)
        }
    }

    /** Statistik, zwischengespeichert in der .json-Datei. */
    fun stats(): Stats {
        val m = meta()
        val c = m.optJSONObject("stats")
        if (c != null && c.optLong("logModified") == log.lastModified() && c.optDouble("factor") == Reading.factor) {
            return Stats(c.getInt("count"), c.getInt("gps"), c.getLong("start"), c.getLong("end"),
                c.getDouble("mean"), c.getInt("max"), c.getDouble("dose"), c.getDouble("km"))
        }
        val s = compute(samples())
        m.put("stats", JSONObject().apply {
            put("logModified", log.lastModified()); put("factor", Reading.factor); put("count", s.count); put("gps", s.withGps)
            put("start", s.start); put("end", s.end); put("mean", s.meanCpm); put("max", s.maxCpm)
            put("dose", s.doseUsv); put("km", s.distanceKm)
        })
        try { metaFile.writeText(m.toString()) } catch (_: Exception) {}
        return s
    }

    fun rename(newTitle: String) { title = newTitle }

    /** Safecast-Import-Nummer nach erfolgreichem Upload. */
    var safecastId: Long
        get() = meta().optLong("safecast_id", 0)
        set(v) { val m = meta(); m.put("safecast_id", v); metaFile.writeText(m.toString()) }

    fun delete() { log.delete(); timesFile.delete(); metaFile.delete(); phoneFile.delete() }

    // ---------------- Export ----------------

    fun toGpx(): String {
        val iso = isoFormat()
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"bGeigie Live\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("<trk><name>").append(xml(title)).append("</name><trkseg>\n")
        for (p in samples()) if (p.gps) {
            sb.append(String.format(Locale.ROOT, "<trkpt lat=\"%.7f\" lon=\"%.7f\"><ele>%.1f</ele><time>%s</time>", p.lat, p.lon, p.alt, iso.format(Date(p.t))))
            sb.append(String.format(Locale.ROOT, "<desc>%d CPM, %.3f µSv/h%s</desc></trkpt>\n", p.cpm, p.usvh, if (p.phone) " (phone position)" else ""))
        }
        sb.append("</trkseg></trk>\n</gpx>\n")
        return sb.toString()
    }

    fun toKml(): String {
        val iso = isoFormat()
        val styles = listOf("g" to "ff8ecf3e", "y" to "ff3fd2ff", "o" to "ff30a6ff", "r" to "ff5f5aff") // aabbggrr
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document>\n")
        sb.append("<name>").append(xml(title)).append("</name>\n")
        for ((id, col) in styles) {
            sb.append("<Style id=\"$id\"><IconStyle><color>$col</color><scale>0.6</scale><Icon><href>http://maps.google.com/mapfiles/kml/shapes/shaded_dot.png</href></Icon></IconStyle><LabelStyle><scale>0</scale></LabelStyle></Style>\n")
        }
        for (p in samples()) if (p.gps) {
            val st = when { p.usvh < 0.2 -> "g"; p.usvh < 0.5 -> "y"; p.usvh < 1.0 -> "o"; else -> "r" }
            sb.append(String.format(Locale.ROOT,
                "<Placemark><name>%d CPM</name><description>%.3f µSv/h%s</description><TimeStamp><when>%s</when></TimeStamp><styleUrl>#%s</styleUrl><Point><coordinates>%.7f,%.7f,%.1f</coordinates></Point></Placemark>\n",
                p.cpm, p.usvh, if (p.phone) " (phone position)" else "", iso.format(Date(p.t)), st, p.lon, p.lat, p.alt))
        }
        sb.append("</Document></kml>\n")
        return sb.toString()
    }

    private fun isoFormat() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        fun dir(ctx: Context) = File(ctx.filesDir, "logs").apply { mkdirs() }

        fun list(ctx: Context): List<Recording> =
            dir(ctx).listFiles()?.filter { it.name.endsWith(".LOG") }
                ?.sortedByDescending { it.name }?.map { Recording(it) } ?: emptyList()

        fun compute(s: List<Sample>): Stats {
            if (s.isEmpty()) return Stats(0, 0, 0, 0, 0.0, 0, 0.0, 0.0)
            var dose = 0.0
            for (i in s.indices) {
                // Zeitanteil je Messung, gedeckelt auf 60 s, damit Lücken nicht als Dosis zählen
                val dt = if (i == 0) 5000L else (s[i].t - s[i - 1].t).coerceIn(0L, 60_000L)
                dose += s[i].usvh * dt / 3_600_000.0
            }
            var km = 0.0
            var prev: Sample? = null
            for (p in s) if (p.gps) {
                prev?.let { a ->
                    val d = haversine(a.lat!!, a.lon!!, p.lat!!, p.lon!!)
                    if (d < 2.0) km += d // Sprünge über 2 km zwischen zwei Punkten ignorieren
                }
                prev = p
            }
            return Stats(
                count = s.size, withGps = s.count { it.gps }, start = s.first().t, end = s.last().t,
                meanCpm = s.sumOf { it.cpm }.toDouble() / s.size, maxCpm = s.maxOf { it.cpm },
                doseUsv = dose, distanceKm = km,
            )
        }

        private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371.0
            val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * r * atan2(sqrt(a), sqrt(1 - a))
        }
    }
}
