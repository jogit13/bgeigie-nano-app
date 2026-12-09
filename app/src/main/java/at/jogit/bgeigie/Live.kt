package at.jogit.bgeigie

import android.os.Handler
import android.os.Looper
import java.io.File

/** Eine Messzeile des bGeigie Nano ($BNRDD). */
data class Reading(
    val raw: String,
    val deviceId: String,
    val time: String,
    val cpm: Int,
    val cp5: Int,
    val total: Long,
    val radValid: Boolean,
    val lat: Double?,
    val lon: Double?,
    val alt: Double,
    val gpsValid: Boolean,
    /** Anzahl Satelliten (Feld 14 der $BNRDD-Zeile) */
    val sats: Int?,
    /** HDOP x 100, wie TinyGPS es liefert (Feld 15) */
    val hdopRaw: Int?,
) {
    val usvh: Double get() = cpm / factor

    companion object {
        /** Standard für LND 7317 (Cs-137-kalibriert), änderbar in den Einstellungen. */
        const val DEFAULT_FACTOR = 334.0
        @Volatile var factor: Double = DEFAULT_FACTOR

        /** XOR aller Zeichen zwischen '$' und '*'. */
        fun checksumOk(line: String): Boolean {
            if (!line.startsWith("$")) return false
            val star = line.lastIndexOf('*')
            if (star < 1 || star + 3 > line.length) return false
            val expected = line.substring(star + 1, star + 3).toIntOrNull(16) ?: return false
            var x = 0
            for (i in 1 until star) x = x xor line[i].code
            return x == expected
        }

        private fun nmeaToDeg(v: String, hem: String): Double? {
            val n = v.toDoubleOrNull() ?: return null
            if (n == 0.0) return null
            val d = Math.floor(n / 100)
            val r = d + (n - d * 100) / 60.0
            return if (hem == "S" || hem == "W") -r else r
        }

        fun parse(line: String): Reading? {
            val p = line.substringBefore('*').split(',')
            if (p.size < 13 || p[0] != "\$BNRDD") return null
            return Reading(
                raw = line,
                deviceId = p[1],
                time = p[2],
                cpm = p[3].toIntOrNull() ?: return null,
                cp5 = p[4].toIntOrNull() ?: 0,
                total = p[5].toLongOrNull() ?: 0,
                radValid = p[6] == "A",
                lat = nmeaToDeg(p[7], p[8]),
                lon = nmeaToDeg(p[9], p[10]),
                alt = p[11].toDoubleOrNull() ?: 0.0,
                gpsValid = p[12] == "A",
                sats = p.getOrNull(13)?.toIntOrNull(),
                hdopRaw = p.getOrNull(14)?.toIntOrNull(),
            )
        }

        /** Statuszeile der Firmware 1.4.5+1: "$BNBAT,<Volt>,<Prozent>,<Gesamtdosis µSv>,<Messzeit s>*CS" */
        data class Status(val volts: Double, val percent: Int?, val doseUsv: Double?, val doseSeconds: Long?)

        fun parseStatus(line: String): Status? {
            val p = line.substringBefore('*').split(',')
            if (p.size < 2 || p[0] != "\$BNBAT") return null
            val v = p[1].toDoubleOrNull() ?: return null
            return Status(v, p.getOrNull(2)?.toIntOrNull(), p.getOrNull(3)?.toDoubleOrNull(), p.getOrNull(4)?.toLongOrNull())
        }

        /** Versionszeile beim Start: "$BNVER,<Version>,<Geräte-ID>*CS" → (Version, ID) */
        fun parseVersion(line: String): Pair<String, String?>? {
            val p = line.substringBefore('*').split(',')
            if (p.size < 2 || p[0] != "\$BNVER" || p[1].isBlank()) return null
            return p[1] to p.getOrNull(2)
        }

        fun colorFor(usvh: Double): Int = when {
            usvh < 0.2 -> 0xFF3ECF8E.toInt()
            usvh < 0.5 -> 0xFFFFD23F.toInt()
            usvh < 1.0 -> 0xFFFFA630.toInt()
            else -> 0xFFFF5A5F.toInt()
        }
    }
}

/** Ein Messpunkt mit Zeitstempel des Handys (ms). */
data class Sample(
    val t: Long,
    val cpm: Int,
    val lat: Double?,
    val lon: Double?,
    val alt: Double,
    val gps: Boolean,
    /** true = Position stammt vom Handy, weil der Nano keinen Fix hatte */
    val phone: Boolean = false,
    /** Impulse in diesen 5 s (für Punktmessungen) */
    val cp5: Int = 0,
) {
    val usvh: Double get() = cpm / Reading.factor
}

/** Gemeinsamer Zustand zwischen Service und Oberfläche. */
object Live {
    var status: String = "Nicht verbunden"
    var connected = false
    var last: Reading? = null
    var lastAt: Long = 0
    val history = ArrayList<Sample>()       // Verlauf der Sitzung, max. 12 h
    val rawLines = ArrayDeque<String>()
    var checksumErrors = 0

    /** Akkustand vom Nano, null solange die Firmware nichts schickt. */
    var batteryVolts: Double? = null
    var batteryPercent: Int? = null

    /** Gesamtdosis laut Nano (seit dem letzten Zurücksetzen am Gerät), null ohne neue Firmware */
    var nanoDoseUsv: Double? = null
    var nanoDoseSeconds: Long? = null

    /** Ausgelesene Geräteinfos (Device Information Service des BLEBee). */
    val deviceInfo = LinkedHashMap<String, String>()

    var recording = false
    var recFile: File? = null
    var recCount = 0
    var recFix = 0
    val recSamples = ArrayList<Sample>()   // Punkte der laufenden Aufzeichnung

    /** Alarm aktiv (Schwelle überschritten). */
    var alarm = false
    /** Aktive Warnungen (Texte), werden auch in der Live-Ansicht gezeigt. */
    val warnings = LinkedHashMap<String, String>()

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    fun changed() { main.post { listeners.toList().forEach { it() } } }

    /** Wird bei jeder neuen Messzeile aufgerufen (UI-Thread), z. B. von der Punktmessung. */
    val readingListeners = LinkedHashSet<(Reading) -> Unit>()

    fun push(r: Reading, now: Long, phoneLat: Double? = null, phoneLon: Double? = null) {
        last = r
        lastAt = now
        val nanoFix = r.gpsValid && r.lat != null && r.lon != null
        val s = if (nanoFix || phoneLat == null || phoneLon == null)
            Sample(now, r.cpm, r.lat, r.lon, r.alt, nanoFix, cp5 = r.cp5)
        else Sample(now, r.cpm, phoneLat, phoneLon, 0.0, true, phone = true, cp5 = r.cp5)
        history.add(s)
        if (history.size > 8640) history.subList(0, history.size - 8640).clear()
        rawLines.addFirst(r.raw)
        while (rawLines.size > 30) rawLines.removeLast()
        if (recording) recSamples.add(s)
        readingListeners.toList().forEach { it(r) }
    }
}
