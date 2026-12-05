package ua.c1333.monitor.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Демо-источник: рисует «плоскую» лог-подобную тестовую сцену и отдаёт её JPEG-кадрами,
 * как настоящая камера. ISO/выдержка/диафрагма/баланс реально меняют картинку.
 */
class DemoSource : FrameSource {

    override val title = "Демо"
    override val supportsControl = true

    private val state = CamStateHolder()

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var listener: FrameSource.Listener? = null

    init {
        state.setOptions(CamProp.ISO, CanonValues.ISO.keys.filter { it in 0x48..0x90 }.map { it.toString() })
        state.setOptions(CamProp.SHUTTER, CanonValues.SHUTTER.keys.filter { it in 0x60..0x98 }.map { it.toString() })
        state.setOptions(CamProp.APERTURE, CanonValues.APERTURE.keys.filter { it in 0x10..0x50 }.map { it.toString() })
        state.setOptions(CamProp.WB, CanonValues.WB.keys.map { it.toString() })
        state.setOptions(CamProp.KELVIN, (2500..10000 step 100).map { it.toString() })
        state.setCurrent(CamProp.ISO, 0x58.toString())
        state.setCurrent(CamProp.SHUTTER, 0x65.toString())
        state.setCurrent(CamProp.APERTURE, 0x28.toString())
        state.setCurrent(CamProp.WB, CanonValues.WB_KELVIN.toString())
        state.setCurrent(CamProp.KELVIN, "5600")
    }

    override fun label(prop: CamProp, id: String) = CanonValues.label(prop, id.toIntOrNull() ?: -1)

    override fun start(listener: FrameSource.Listener) {
        this.listener = listener
        running = true
        listener.onCamState(state.snapshot())
        thread = Thread({ loop() }, "demo").also { it.start() }
    }

    override fun stop() {
        running = false
        thread?.join(1000)
        thread = null
    }

    override fun setProperty(prop: CamProp, id: String) {
        state.setCurrent(prop, id)
        listener?.onCamState(state.snapshot())
    }

    override fun setRecording(on: Boolean) {
        state.recording = on
        listener?.onCamState(state.snapshot())
    }

    private fun loop() {
        val l = listener ?: return
        l.onStatus("Демо-режим", true)
        val w = 960
        val h = 540
        val scene = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sc = Canvas(scene)
        val oc = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val gain = Paint(Paint.FILTER_BITMAP_FLAG)
        val bos = ByteArrayOutputStream(200_000)
        val t0 = SystemClock.uptimeMillis()

        while (running) {
            val start = SystemClock.uptimeMillis()
            val t = (start - t0) / 1000f
            drawScene(sc, p, w, h, t)

            gain.colorFilter = ColorMatrixColorFilter(exposureMatrix())
            oc.drawBitmap(scene, 0f, 0f, gain)

            bos.reset()
            out.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            val bytes = bos.toByteArray()
            l.onJpeg(bytes, 0, bytes.size)

            val spent = SystemClock.uptimeMillis() - start
            sleepQuiet((33 - spent).coerceAtLeast(2))
        }
        scene.recycle()
        out.recycle()
    }

    private fun stops(prop: CamProp, ref: Int): Float {
        val v = state.current(prop)?.toIntOrNull() ?: ref
        return (v - ref) / 8f
    }

    private fun exposureMatrix(): ColorMatrix {
        val ev = stops(CamProp.ISO, 0x58) - stops(CamProp.SHUTTER, 0x65) - stops(CamProp.APERTURE, 0x28)
        // В лог-кривой 1 стоп ≈ 0.08 по коду: сдвигаем уровни, а не умножаем.
        val shift = (ev * 0.08f * 255f)
        val k = state.current(CamProp.KELVIN)?.toFloatOrNull() ?: 5600f
        val wbOn = state.current(CamProp.WB) == CanonValues.WB_KELVIN.toString()
        val warm = if (wbOn) (k / 5600f).pow(0.8f) else 1f
        val rs = warm.coerceIn(0.6f, 1.5f)
        val bs = (1f / warm).coerceIn(0.6f, 1.5f)
        return ColorMatrix(
            floatArrayOf(
                rs, 0f, 0f, 0f, shift,
                0f, 1f, 0f, 0f, shift,
                0f, 0f, bs, 0f, shift,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
    }

    private fun drawScene(c: Canvas, p: Paint, w: Int, h: Int, t: Float) {
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.rgb(118, 120, 124), Color.rgb(78, 76, 74), Shader.TileMode.CLAMP)
        p.style = Paint.Style.FILL
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null

        // Приглушённые цветные полосы (как лог-картинка до LUT).
        val bars = intArrayOf(
            Color.rgb(150, 150, 150), Color.rgb(150, 146, 98), Color.rgb(100, 140, 142), Color.rgb(98, 138, 96),
            Color.rgb(140, 96, 136), Color.rgb(140, 94, 92), Color.rgb(96, 98, 140),
        )
        val bw = w * 0.6f / bars.size
        for (i in bars.indices) {
            p.color = bars[i]
            c.drawRect(40f + i * bw, 40f, 40f + (i + 1) * bw - 4f, 230f, p)
        }

        // Шкала серого 11 ступеней (последняя — клип).
        val steps = 11
        val sw = (w - 80f) / steps
        for (i in 0 until steps) {
            val v = (20 + i * 23).coerceAtMost(255)
            p.color = Color.rgb(v, v, v)
            c.drawRect(40f + i * sw, h - 110f, 40f + (i + 1) * sw - 3f, h - 40f, p)
        }

        // «Кожа» — для проверки false color.
        p.color = Color.rgb(160, 132, 116)
        c.drawCircle(w * 0.78f, 135f, 70f, p)

        // Движущийся пересвеченный шар — для зебры и пикинга.
        val bx = w * 0.5f + cos(t * 0.9f) * w * 0.3f
        val by = h * 0.55f + sin(t * 1.3f) * 60f
        p.shader = RadialGradient(bx - 18f, by - 18f, 70f, Color.WHITE, Color.rgb(120, 118, 112), Shader.TileMode.CLAMP)
        c.drawCircle(bx, by, 62f, p)
        p.shader = null

        p.color = Color.rgb(210, 210, 205)
        p.textSize = 30f
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        c.drawText("1333 MONITOR · DEMO", 40f, h * 0.55f - 70f, p)
        p.typeface = Typeface.MONOSPACE
        p.textSize = 22f
        val frames = (t * 25).toInt()
        val tc = "%02d:%02d:%02d:%02d".format(frames / 90000, (frames / 1500) % 60, (frames / 25) % 60, frames % 25)
        c.drawText(tc, 40f, h * 0.55f - 36f, p)
    }
}
