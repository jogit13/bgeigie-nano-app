package at.jogit.bgeigie

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/** Einfaches Liniendiagramm des CPM-Verlaufs. */
class CpmChart @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private var data: List<Int> = emptyList()
    private val d = resources.displayMetrics.density

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD23F.toInt(); style = Paint.Style.STROKE; strokeWidth = 2 * d
        strokeJoin = Paint.Join.ROUND
    }
    private val grid = Paint().apply { color = 0xFF2A333D.toInt(); strokeWidth = 1 * d }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8D9AA6.toInt(); textSize = 11 * d }
    private val path = Path()

    fun setData(values: List<Int>) { data = values; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val top = 14 * d
        val max = (maxOf(20, data.maxOrNull() ?: 0) * 1.15f)
        for (f in listOf(0.5f, 1f)) {
            val y = h - (h - top) * f
            c.drawLine(0f, y, w, y, grid)
            c.drawText((max * f).toInt().toString(), 4 * d, y + 12 * d, label)
        }
        if (data.size < 2) {
            c.drawText("Noch keine Daten", 4 * d, h - 6 * d, label); return
        }
        path.reset()
        data.forEachIndexed { i, v ->
            val x = i.toFloat() / (data.size - 1) * w
            val y = h - (h - top) * v / max
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, line)
    }
}
