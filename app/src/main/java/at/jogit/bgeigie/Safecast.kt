package at.jogit.bgeigie

import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Upload einer LOG-Datei an die Safecast-API (api.safecast.org).
 * Entspricht dem Formular „Upload bGeigie log“: POST /bgeigie_imports.json mit api_key.
 * Danach verarbeitet Safecast die Datei; eingereicht („Submit for approval“) wird auf der Webseite.
 */
object Safecast {
    const val BASE = "https://api.safecast.org"

    class UploadException(val code: Int, message: String) : Exception(message)

    fun importUrl(id: Long) = "$BASE/bgeigie_imports/$id"

    /** Gibt die Import-Nummer zurück. Läuft blockierend, nicht im UI-Thread aufrufen. */
    fun upload(
        apiKey: String,
        rec: Recording,
        name: String,
        description: String,
        cities: String,
        credits: String,
    ): Long {
        val boundary = "----bGeigieLive" + System.currentTimeMillis()
        val url = URL("$BASE/bgeigie_imports.json?api_key=" + URLEncoder.encode(apiKey, "UTF-8"))
        val con = url.openConnection() as HttpURLConnection
        con.requestMethod = "POST"
        con.doOutput = true
        con.connectTimeout = 20_000
        con.readTimeout = 60_000
        con.setRequestProperty("Accept", "application/json")
        con.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        DataOutputStream(con.outputStream).use { out ->
            fun field(key: String, value: String) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"bgeigie_import[$key]\"\r\n")
                out.writeBytes("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
                out.write(value.toByteArray(Charsets.UTF_8))
                out.writeBytes("\r\n")
            }
            if (name.isNotBlank()) field("name", name)
            if (description.isNotBlank()) field("description", description)
            if (cities.isNotBlank()) field("cities", cities)
            if (credits.isNotBlank()) field("credits", credits)
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"bgeigie_import[source]\"; filename=\"${rec.log.name}\"\r\n")
            out.writeBytes("Content-Type: text/plain\r\n\r\n")
            rec.log.inputStream().use { it.copyTo(out) }
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        val code = con.responseCode
        val body = (if (code in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.readText().orEmpty()
        con.disconnect()
        if (code !in 200..299) throw UploadException(code, body.take(300))
        val id = try { JSONObject(body).optLong("id", 0) } catch (_: Exception) { 0L }
        if (id == 0L) throw UploadException(code, body.take(300))
        return id
    }
}
