package at.jogit.bgeigie

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Reading.factor = Prefs.cpmFactor
        applyTheme(Prefs.theme)
    }

    companion object {
        fun applyTheme(v: String) {
            AppCompatDelegate.setDefaultNightMode(
                when (v) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }

        fun applyLanguage(v: String) {
            AppCompatDelegate.setApplicationLocales(
                if (v == "system") LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(v)
            )
        }

        /** Context in der gewählten App-Sprache, z. B. für Texte des Service. */
        fun localized(ctx: Context): Context {
            val lang = Prefs.language
            if (lang == "system") return ctx
            val cfg = Configuration(ctx.resources.configuration)
            cfg.setLocale(Locale.forLanguageTag(lang))
            return ctx.createConfigurationContext(cfg)
        }
    }
}
