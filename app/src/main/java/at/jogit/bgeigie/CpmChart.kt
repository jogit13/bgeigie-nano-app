package at.jogit.bgeigie

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * CPM-Verlauf mit echter Zeitachse. Lücken (> 30 s ohne Messung) werden
 * als Unterbrechung gezeichnet. Antippen/Wischen wählt einen Messpunkt aus.
 */
class CpmChart @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private var data: List<Sample> = emptyList()
    private var from = 0L
    private var to = 0L
    private var selected: Int = -1

    /** Wird beim Antippen mit dem gewählten Punkt aufgerufen. */
    var onSelect: ((Sample?) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private fun col(id: Int) = androidx.core.content.ContextCompat.getColor(context, id)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = col(R.color.acc); style = Paint.Style.STROKE; strokeWidth = 2 * d
        strokeJoin = Paint.Join.ROUND
    }
    private val grid = Paint().apply { color = col(R.color.line); strokeWidth = 1 * d }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col(R.color.mute); textSize = 11 * d }
    private val selLine = Paint().apply { color = col(R.color.ink); strokeWidth = 1 * d }
    private val selDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col(R.color.ink) }
    private val selText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col(R.color.ink); textSize = 12 * d; isFakeBoldText = true }
    private val path = Path()
    private val hhmm = SimpleDateFormat("HH:mm", Locale.ROOT)
    private val hhmmss = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    /** Daten im Zeitfenster [fromT, toT] anzeigen. */
    fun setData(samples: List<Sample>, fromT: Long, toT: Long, keepSelection: Boolean = false) {
        data = samples.filter { it.t in fromT..toT }
        from = fromT; to = maxOf(toT, fromT + 60_000)
        if (!keepSelection || selected >= data.size) selected = -1
        invalidate()
    }

    fun clearSelection() { selected = -1; invalidate() }

    private val padL get() = 34 * d
    private val padB get() = 18 * d
    private val padT get() = 18 * d

    private fun xOf(t: Long) = padL + (width - padL - 4 * d) * (t - from).toFloat() / (to - from).toFloat()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val plotH = h - padB - padT
        val max = maxOf(20, data.maxOfOrNull { it.cpm } ?: 0) * 1.15f
        fun yOf(v: Int) = padT + plotH * (1 - v / max)

        // Y-Gitter
        for (f in listOf(0f, 0.5f, 1f)) {
            val y = padT + plotH * (1 - f)
            c.drawLine(padL, y, w, y, grid)
            c.drawText((max * f).toInt().toString(), 2 * d, y + 4 * d, label)
        }
        // X-Achse mit Uhrzeiten
        val span = to - from
        val step = listOf(1, 2, 5, 10, 15, 30, 60, 120, 180, 360, 720, 1440).map { it * 60_000L }
            .firstOrNull { span / it <= 5 } ?: (1440 * 60_000L)
        val cal = Calendar.getInstance().apply { timeInMillis = from }
        val offset = cal.get(Calendar.ZONE_OFFSET) + cal.get(Calendar.DST_OFFSET)
        var t = ((from + offset) / step + 1) * step - offset
        while (t < to) {
            val x = xOf(t)
            c.drawLine(x, padT, x, h - padB, grid)
            val txt = hhmm.format(Date(t))
            c.drawText(txt, x - label.measureText(txt) / 2, h - 4 * d, label)
            t += step
        }

        if (data.isEmpty()) {
            c.drawText(context.getString(R.string.chart_empty), padL + 6 * d, padT + plotH / 2, label); return
        }
        path.reset()
        var prev: Sample? = null
        for (s in data) {
            val x = xOf(s.t); val y = yOf(s.cpm)
            if (prev == null || s.t - prev.t > 30_000) path.moveTo(x, y) else path.lineTo(x, y)
            prev = s
        }
        c.drawPath(path, line)
        if (data.size == 1) c.drawCircle(xOf(data[0].t), yOf(data[0].cpm), 3 * d, selDot)

        if (selected in data.indices) {
            val s = data[selected]
            val x = xOf(s.t)
            c.drawLine(x, padT, x, h - padB, selLine)
            c.drawCircle(x, yOf(s.cpm), 4 * d, selDot)
            val txt = String.format(Locale.ROOT, "%s · %d CPM · %.3f µSv/h", hhmmss.format(Date(s.t)), s.cpm, s.usvh)
            val tw = selText.measureText(txt)
            c.drawText(txt, (x - tw / 2).coerceIn(padL, w - tw), 13 * d, selText)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (data.isEmpty()) return false
        when (e.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val tx = from + ((e.x - padL) / (width - padL - 4 * d) * (to - from)).toLong()
                selected = data.indices.minByOrNull { kotlin.math.abs(data[it].t - tx) } ?: -1
                invalidate()
                onSelect?.invoke(data.getOrNull(selected))
                return true
            }
        }
        return true
    }
}
