package app.roomeq.android.capture

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import app.roomeq.android.ui.Pal
import app.roomeq.android.ui.spF

/** Live 1/3-octave bars, -100..0 dB, with a title, axis labels and frequency labels (v0.2.6). */
class RtaView(ctx: Context) : View(ctx) {
    private companion object {
        /** ISO nominal 1/3-octave labels for the 31 bands 20 Hz-20 kHz. */
        val NOMINAL = listOf("20", "25", "31.5", "40", "50", "63", "80", "100", "125", "160", "200", "250", "315", "400", "500", "630", "800",
            "1k", "1.25k", "1.6k", "2k", "2.5k", "3.15k", "4k", "5k", "6.3k", "8k", "10k", "12.5k", "16k", "20k")
    }
    var centers: DoubleArray = DoubleArray(0)
    var levels: DoubleArray = DoubleArray(0)
    var title = "Live spectrum (1/3 octave)"
    var yLabel = "Level (dBFS)"
    private val pal = Pal.of(ctx)
    private val d = ctx.resources.displayMetrics.density
    private fun px(v: Float) = v * d
    private val bar = Paint().apply { color = pal.accent }
    private val grid = Paint().apply { color = pal.grid; strokeWidth = px(1f) }
    private val bg = Paint().apply { color = pal.plotBg }
    private val tick = Paint().apply { isAntiAlias = true; color = pal.text2; textSize = ctx.spF(12) }
    private val axis = Paint().apply { isAntiAlias = true; color = pal.text2; textSize = ctx.spF(12); typeface = Typeface.DEFAULT_BOLD }
    private val titleP = Paint().apply { isAntiAlias = true; color = pal.text; textSize = ctx.spF(16); typeface = Typeface.DEFAULT_BOLD }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (px(26f + 220f + 42f)).toInt())
    }

    override fun onDraw(c: Canvas) {
        val left = px(52f); val top = px(30f); val w = width - left - px(8f); val h = px(220f)
        c.drawText(title, 0f, px(18f), titleP)
        c.drawRect(left, top, left + w, top + h, bg)
        for (db in -100..0 step 10) {
            val y = top + h * (-db / 100f)
            c.drawLine(left, y, left + w, y, grid)
            if (db % 20 == 0) { val t = "$db"; c.drawText(t, left - px(6f) - tick.measureText(t), y + tick.textSize * 0.35f, tick) }
        }
        val xl = "Frequency (Hz)"
        c.drawText(xl, left + (w - axis.measureText(xl)) / 2, top + h + px(36f), axis)
        c.save(); c.rotate(-90f, px(12f), top + h / 2); c.drawText(yLabel, px(12f) - axis.measureText(yLabel) / 2, top + h / 2, axis); c.restore()
        if (levels.isEmpty()) {
            val t = "Press Start to see the spectrum."
            c.drawText(t, left + (w - tick.measureText(t)) / 2, top + h / 2, tick); return
        }
        val bw = w / levels.size
        for (i in levels.indices) {
            val frac = ((levels[i] + 100.0) / 100.0).coerceIn(0.0, 1.0).toFloat()
            c.drawRect(left + i * bw + px(1f), top + h * (1 - frac), left + (i + 1) * bw - px(1f), top + h, bar)
            val f = centers.getOrNull(i) ?: continue
            if (i % 3 == 1) {
                val t = NOMINAL.getOrNull(i) ?: if (f >= 1000) "%.0fk".format(f / 1000) else "%.0f".format(f)
                c.drawText(t, left + i * bw + bw / 2 - tick.measureText(t) / 2, top + h + px(16f), tick)
            }
        }
    }
}
