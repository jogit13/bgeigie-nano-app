package at.jogit.bgeigie

import android.content.Context
import android.content.SharedPreferences

/** Alle Einstellungen der App mit Standardwerten. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) sp = ctx.applicationContext.getSharedPreferences("bgeigie", Context.MODE_PRIVATE)
    }

    val raw: SharedPreferences get() = sp

    // Messung
    var cpmFactor: Double
        get() = sp.getFloat("cpm_factor", 334f).toDouble()
        set(v) { sp.edit().putFloat("cpm_factor", v.toFloat()).apply(); Reading.factor = v }

    // Alarm
    var alarmOn: Boolean
        get() = sp.getBoolean("alarm_on", true)
        set(v) = sp.edit().putBoolean("alarm_on", v).apply()
    var alarmUsvh: Double
        get() = sp.getFloat("alarm_usvh", 0.45f).toDouble()
        set(v) = sp.edit().putFloat("alarm_usvh", v.toFloat()).apply()
    var alarmSound: Boolean
        get() = sp.getBoolean("alarm_sound", true)
        set(v) = sp.edit().putBoolean("alarm_sound", v).apply()
    var alarmVibrate: Boolean
        get() = sp.getBoolean("alarm_vibrate", true)
        set(v) = sp.edit().putBoolean("alarm_vibrate", v).apply()

    // Warnungen
    var warnGps: Boolean
        get() = sp.getBoolean("warn_gps", true)
        set(v) = sp.edit().putBoolean("warn_gps", v).apply()
    var warnConn: Boolean
        get() = sp.getBoolean("warn_conn", true)
        set(v) = sp.edit().putBoolean("warn_conn", v).apply()
    var warnBattery: Boolean
        get() = sp.getBoolean("warn_battery", true)
        set(v) = sp.edit().putBoolean("warn_battery", v).apply()
    var batteryLowPercent: Int
        get() = sp.getInt("battery_low", 20)
        set(v) = sp.edit().putInt("battery_low", v).apply()

    // Aufzeichnung und Benachrichtigung
    var autoRecord: Boolean
        get() = sp.getBoolean("auto_record", false)
        set(v) = sp.edit().putBoolean("auto_record", v).apply()
    var notifValues: Boolean
        get() = sp.getBoolean("notif_values", true)
        set(v) = sp.edit().putBoolean("notif_values", v).apply()
    var notifButtons: Boolean
        get() = sp.getBoolean("notif_buttons", true)
        set(v) = sp.edit().putBoolean("notif_buttons", v).apply()

    // Anzeige: "system" | "light" | "dark"
    var theme: String
        get() = sp.getString("theme", "system") ?: "system"
        set(v) = sp.edit().putString("theme", v).apply()
    // "system" | "de" | "en"
    var language: String
        get() = sp.getString("language", "system") ?: "system"
        set(v) = sp.edit().putString("language", v).apply()
    // "usv" | "cpm"
    var mainValue: String
        get() = sp.getString("main_value", "usv") ?: "usv"
        set(v) = sp.edit().putString("main_value", v).apply()

    // Handy-Position: "never" | "fallback"
    var phoneLocation: String
        get() = sp.getString("phone_loc", "fallback") ?: "fallback"
        set(v) = sp.edit().putString("phone_loc", v).apply()

    // Punktmessung: Abschirmung (Material-Schlüssel und Dicke in mm), Dauer je Stufe in Minuten
    var shieldMaterial: String
        get() = sp.getString("shield_mat", "case") ?: "case"
        set(v) = sp.edit().putString("shield_mat", v).apply()
    var shieldMm: Double
        get() = sp.getFloat("shield_mm", 2f).toDouble()
        set(v) = sp.edit().putFloat("shield_mm", v.toFloat()).apply()
    var pointMinutes: Int
        get() = sp.getInt("point_min", 2)
        set(v) = sp.edit().putInt("point_min", v).apply()

    // Safecast
    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()
    var credits: String
        get() = sp.getString("sc_credits", "") ?: ""
        set(v) = sp.edit().putString("sc_credits", v.trim()).apply()
    var cities: String
        get() = sp.getString("sc_cities", "") ?: ""
        set(v) = sp.edit().putString("sc_cities", v.trim()).apply()
}
