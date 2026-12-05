package at.jogit.bgeigie

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import java.util.concurrent.Executors

/**
 * Position vom Handy über den Android-LocationManager (GPS und Netzwerk),
 * bewusst ohne Google-Dienste. Wird nur genutzt, wenn der Nano keinen Fix hat
 * oder für Punktmessungen.
 */
@SuppressLint("MissingPermission")
object PhoneLocation {
    @Volatile var last: Location? = null
        private set
    private var running = false
    private var lm: LocationManager? = null

    fun hasPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private val listener = LocationListener { loc -> accept(loc) }

    private fun accept(loc: Location) {
        val cur = last
        // neuere Position nehmen; bei gleich alten die genauere
        if (cur == null || loc.time > cur.time + 2000 || loc.accuracy < cur.accuracy) last = loc
    }

    /** Laufende Updates (alle 5 s) starten. */
    fun start(ctx: Context) {
        if (running || !hasPermission(ctx)) return
        val m = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm = m
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (m.isProviderEnabled(p)) {
                    m.requestLocationUpdates(p, 5000L, 0f, listener, Looper.getMainLooper())
                    m.getLastKnownLocation(p)?.let { accept(it) }
                }
            } catch (_: Exception) {}
        }
        running = true
    }

    fun stop() {
        if (!running) return
        try { lm?.removeUpdates(listener) } catch (_: Exception) {}
        running = false
    }

    /** Aktuelle Position, höchstens [maxAgeMs] alt. */
    fun fresh(maxAgeMs: Long = 30_000): Location? =
        last?.takeIf { System.currentTimeMillis() - it.time <= maxAgeMs }

    /** Einmalige Abfrage (für Punktmessungen). Antwort kommt im UI-Thread, ggf. mit null. */
    fun current(ctx: Context, done: (Location?) -> Unit) {
        if (!hasPermission(ctx)) { done(null); return }
        val m = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val main = ContextCompat.getMainExecutor(ctx)
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter {
            try { m.isProviderEnabled(it) } catch (_: Exception) { false }
        }
        if (providers.isEmpty()) { done(fresh(120_000)); return }
        var pending = providers.size
        var best: Location? = fresh(60_000)
        var finished = false
        val timeout = android.os.Handler(Looper.getMainLooper())
        fun finish() { if (!finished) { finished = true; done(best) } }
        timeout.postDelayed({ finish() }, 15_000)
        val worker = Executors.newSingleThreadExecutor()
        for (p in providers) {
            try {
                LocationManagerCompat.getCurrentLocation(m, p, null as android.os.CancellationSignal?, worker) { loc ->
                    main.execute {
                        if (loc != null && (best == null || loc.accuracy < best!!.accuracy)) best = loc
                        pending--
                        if (pending == 0) finish()
                    }
                }
            } catch (_: Exception) {
                main.execute { pending--; if (pending == 0) finish() }
            }
        }
    }
}
