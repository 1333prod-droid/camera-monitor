package ua.c1333.monitor.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import ua.c1333.monitor.Tools
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

class ScopeData(
    val histR: IntArray,
    val histG: IntArray,
    val histB: IntArray,
    val histY: IntArray,
    val wave: IntArray,
    val waveW: Int,
    val waveH: Int,
)

/**
 * Декодирует JPEG-кадры в отдельном потоке (всегда берёт самый свежий кадр),
 * считает гистограмму/вейвформ и передаёт картинку в рендер.
 */
class FramePipeline(
    private val renderer: MonitorRenderer,
    private val pool: ConcurrentLinkedQueue<Bitmap>,
    private val cb: Callback,
) {
    interface Callback {
        fun onFrameSize(w: Int, h: Int)
        fun onScopes(s: ScopeData)
        fun onFps(fps: Float)
    }

    private class Jpeg(val d: ByteArray, val off: Int, val len: Int)

    private val queue = ArrayBlockingQueue<Jpeg>(1)

    @Volatile
    private var running = false
    private var thread: Thread? = null

    private var lastW = 0
    private var lastH = 0
    private var lastScope = 0L
    private var fpsStart = 0L
    private var fpsCount = 0

    private var small: Bitmap? = null
    private var smallCanvas: Canvas? = null
    private var px = IntArray(0)
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()

    fun start() {
        if (running) return
        running = true
        lastW = 0
        lastH = 0
        thread = Thread({ loop() }, "decoder").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.join(1000)
        thread = null
        queue.clear()
    }

    fun submit(d: ByteArray, off: Int, len: Int) {
        val j = Jpeg(d, off, len)
        if (!queue.offer(j)) {
            queue.clear()
            queue.offer(j)
        }
    }

    private fun loop() {
        val opts = BitmapFactory.Options()
        fpsStart = SystemClock.uptimeMillis()
        while (running) {
            val j = try {
                queue.poll(250, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue

            opts.inMutable = true
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888
            opts.inBitmap = pool.poll()
            val bmp = try {
                BitmapFactory.decodeByteArray(j.d, j.off, j.len, opts)
            } catch (e: IllegalArgumentException) {
                opts.inBitmap = null
                try {
                    BitmapFactory.decodeByteArray(j.d, j.off, j.len, opts)
                } catch (_: Exception) {
                    null
                }
            } ?: continue

            if (bmp.width != lastW || bmp.height != lastH) {
                lastW = bmp.width
                lastH = bmp.height
                cb.onFrameSize(lastW, lastH)
            }

            val now = SystemClock.uptimeMillis()
            if ((Tools.hist || Tools.wave) && now - lastScope >= 66) {
                lastScope = now
                cb.onScopes(computeScopes(bmp))
            }

            renderer.submit(bmp)?.let { pool.offer(it) }

            fpsCount++
            if (now - fpsStart >= 1000) {
                cb.onFps(fpsCount * 1000f / (now - fpsStart))
                fpsCount = 0
                fpsStart = now
            }
        }
    }

    private fun computeScopes(src: Bitmap): ScopeData {
        val sw = 256
        val sh = (256f * src.height / src.width).toInt().coerceIn(16, 256)
        var sb = small
        if (sb == null || sb.width != sw || sb.height != sh) {
            sb = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            small = sb
            smallCanvas = Canvas(sb)
            px = IntArray(sw * sh)
        }
        dst.set(0, 0, sw, sh)
        smallCanvas!!.drawBitmap(src, null, dst, scalePaint)
        sb.getPixels(px, 0, sw, 0, 0, sw, sh)

        val lut = if (Tools.lutOn && Tools.measureOnLut) Tools.cpuLut else null
        val tmp = FloatArray(3)
        val hr = IntArray(256)
        val hg = IntArray(256)
        val hb = IntArray(256)
        val hy = IntArray(256)
        val wh = 128
        val counts = IntArray(sw * wh)

        for (yy in 0 until sh) {
            for (x in 0 until sw) {
                val c = px[yy * sw + x]
                var r = (c shr 16) and 255
                var g = (c shr 8) and 255
                var b = c and 255
                if (lut != null) {
                    lut.apply(r / 255f, g / 255f, b / 255f, tmp)
                    r = (tmp[0] * 255f).toInt().coerceIn(0, 255)
                    g = (tmp[1] * 255f).toInt().coerceIn(0, 255)
                    b = (tmp[2] * 255f).toInt().coerceIn(0, 255)
                }
                val l = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
                hr[r]++
                hg[g]++
                hb[b]++
                hy[l]++
                val row = wh - 1 - l * (wh - 1) / 255
                counts[row * sw + x]++
            }
        }

        val wave = IntArray(sw * wh)
        val k = 10f / sh
        for (i in counts.indices) {
            val n = counts[i]
            if (n == 0) continue
            val v = (40f + 215f * (n * k).coerceAtMost(1f)).toInt()
            wave[i] = Color.argb(235, (v * 0.8f).toInt(), v, (v * 0.85f).toInt())
        }
        return ScopeData(hr, hg, hb, hy, wave, sw, wh)
    }
}
