package ua.c1333.monitor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import ua.c1333.monitor.Tools
import ua.c1333.monitor.render.ScopeData

/** Поверх видео: рамки кадра, сетка, рамка записи, легенда false color, гистограмма и вейвформ. */
class OverlayView(ctx: Context) : View(ctx) {

    var frameW = 0
    var frameH = 0
    var recording = false
        set(v) {
            field = v
            invalidate()
        }
    var insetLeft = 0
    var insetRight = 0

    private var scopes: ScopeData? = null
    private var waveBmp: Bitmap? = null

    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * d
        color = 0xB4FFFFFF.toInt()
    }
    private val dim = Paint().apply { color = 0x99000000.toInt() }
    private val rec = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * d
        color = Ui.ACCENT
    }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xA6000000.toInt() }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDDFFFFFF.toInt()
        textSize = 10f * d
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val add = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = Path()

    fun setScopes(s: ScopeData) {
        scopes = s
        var b = waveBmp
        if (b == null || b.width != s.waveW || b.height != s.waveH) {
            b = Bitmap.createBitmap(s.waveW, s.waveH, Bitmap.Config.ARGB_8888)
            waveBmp = b
        }
        b.setPixels(s.wave, 0, s.waveW, 0, 0, s.waveW, s.waveH)
        invalidate()
    }

    fun imageRect(): RectF {
        val r = Geometry.fit(width, height, frameW, frameH, Tools.squeeze)
        return RectF(r)
    }

    override fun onDraw(c: Canvas) {
        if (frameW == 0) return
        val img = imageRect()

        // Рамка кадра под формат (Reels 9:16 и т.д.) с затемнением снаружи.
        var target = RectF(img)
        val ratio = Tools.FRAME_RATIOS[Tools.frame.coerceIn(0, Tools.FRAME_RATIOS.size - 1)]
        if (ratio > 0f) {
            val ia = img.width() / img.height()
            target = if (ratio < ia) {
                val w = img.height() * ratio
                RectF(img.centerX() - w / 2, img.top, img.centerX() + w / 2, img.bottom)
            } else {
                val h = img.width() / ratio
                RectF(img.left, img.centerY() - h / 2, img.right, img.centerY() + h / 2)
            }
            c.drawRect(img.left, img.top, img.right, target.top, dim)
            c.drawRect(img.left, target.bottom, img.right, img.bottom, dim)
            c.drawRect(img.left, target.top, target.left, target.bottom, dim)
            c.drawRect(target.right, target.top, img.right, target.bottom, dim)
            c.drawRect(target, line)
            c.drawText(Tools.FRAME_NAMES[Tools.frame], target.left + 6 * d, target.top + 14 * d, label)
        }

        // Сетка.
        if (Tools.grid >= 1) {
            for (i in 1..2) {
                val x = target.left + target.width() * i / 3f
                val y = target.top + target.height() * i / 3f
                c.drawLine(x, target.top, x, target.bottom, line)
                c.drawLine(target.left, y, target.right, y, line)
            }
        }
        if (Tools.grid >= 2) {
            val cx = target.centerX()
            val cy = target.centerY()
            val s = 12 * d
            c.drawLine(cx - s, cy, cx + s, cy, line)
            c.drawLine(cx, cy - s, cx, cy + s, line)
        }
        if (Tools.grid >= 3) {
            val a = RectF(target)
            a.inset(target.width() * 0.05f, target.height() * 0.05f)
            c.drawRect(a, line)
            val t = RectF(target)
            t.inset(target.width() * 0.1f, target.height() * 0.1f)
            c.drawRect(t, line)
        }

        if (recording) c.drawRect(img, rec)

        if (Tools.falseColor) drawFalseLegend(c, img)

        val s = scopes
        val bw = 200 * d
        val bh = 104 * d
        val margin = 10 * d
        val bottom = height - margin
        if (s != null && Tools.hist) {
            val r = RectF(insetLeft + margin, bottom - bh, insetLeft + margin + bw, bottom)
            drawHistogram(c, r, s)
        }
        val wb = waveBmp
        if (s != null && wb != null && Tools.wave) {
            val r = RectF(width - insetRight - margin - bw, bottom - bh, width - insetRight - margin, bottom)
            drawWaveform(c, r, wb)
        }
    }

    private fun drawHistogram(c: Canvas, r: RectF, s: ScopeData) {
        c.drawRoundRect(r, 8 * d, 8 * d, box)
        val inner = RectF(r.left + 6 * d, r.top + 6 * d, r.right - 6 * d, r.bottom - 6 * d)
        var max = 1
        for (i in 2..253) {
            max = maxOf(max, s.histR[i], s.histG[i], s.histB[i])
            max = maxOf(max, s.histY[i])
        }
        val chans = arrayOf(
            s.histR to 0x90FF3030.toInt(),
            s.histG to 0x9030FF50.toInt(),
            s.histB to 0x903070FF.toInt(),
        )
        for ((h, color) in chans) {
            add.color = color
            buildPath(h, max, inner)
            c.drawPath(path, add)
        }
        fill.color = 0x55FFFFFF
        buildPath(s.histY, max, inner)
        c.drawPath(path, fill)
        // Клиппинг по краям.
        if (s.histY[255] > 0 || s.histR[255] > 0 || s.histG[255] > 0 || s.histB[255] > 0) {
            fill.color = Ui.ACCENT
            c.drawRect(inner.right - 3 * d, inner.top, inner.right, inner.bottom, fill)
        }
        if (s.histY[0] > 0) {
            fill.color = 0xFF3070FF.toInt()
            c.drawRect(inner.left, inner.top, inner.left + 3 * d, inner.bottom, fill)
        }
    }

    private fun buildPath(h: IntArray, max: Int, r: RectF) {
        path.reset()
        path.moveTo(r.left, r.bottom)
        for (i in 0..255) {
            val x = r.left + r.width() * i / 255f
            val y = r.bottom - r.height() * (h[i].toFloat() / max).coerceAtMost(1f)
            path.lineTo(x, y)
        }
        path.lineTo(r.right, r.bottom)
        path.close()
    }

    private fun drawWaveform(c: Canvas, r: RectF, bmp: Bitmap) {
        c.drawRoundRect(r, 8 * d, 8 * d, box)
        val inner = RectF(r.left + 22 * d, r.top + 6 * d, r.right - 6 * d, r.bottom - 6 * d)
        c.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), inner, bmpPaint)
        val grid = Paint(line).apply {
            strokeWidth = 0.8f * d
            color = 0x40FFFFFF
        }
        for (ire in intArrayOf(0, 25, 50, 75, 100)) {
            val y = inner.bottom - inner.height() * ire / 100f
            c.drawLine(inner.left, y, inner.right, y, grid)
            c.drawText(ire.toString(), r.left + 4 * d, y + 3.5f * d, label)
        }
    }

    private fun drawFalseLegend(c: Canvas, img: RectF) {
        val items = arrayOf(
            0xFF730099.toInt() to "0", 0xFF0033FF.toInt() to "2.5", 0xFF4099FF.toInt() to "10",
            0xFF00CC33.toInt() to "40", 0xFFFF73B3.toInt() to "55", 0xFFFFE600.toInt() to "93",
            0xFFFF0000.toInt() to "99",
        )
        val cw = 34 * d
        val ch = 16 * d
        val total = cw * items.size
        var x = img.centerX() - total / 2
        val y = img.top + 8 * d
        val tp = Paint(label).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
        }
        for ((color, text) in items) {
            fill.color = color
            c.drawRect(x, y, x + cw - 2 * d, y + ch, fill)
            c.drawText(text, x + cw / 2 - d, y + ch - 4 * d, tp)
            x += cw
        }
    }
}
