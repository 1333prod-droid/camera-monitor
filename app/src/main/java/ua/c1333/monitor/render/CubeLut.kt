package ua.c1333.monitor.render

import android.util.Half
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** 3D LUT в формате .cube (Adobe/Resolve). Порядок данных: R меняется быстрее всего. */
class CubeLut(
    val name: String,
    val size: Int,
    val data: FloatArray,
    val domMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domMax: FloatArray = floatArrayOf(1f, 1f, 1f),
) {
    fun halfRgba(): ShortBuffer {
        val n = size * size * size
        val buf = ByteBuffer.allocateDirect(n * 4 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        val one = Half.toHalf(1f)
        for (i in 0 until n) {
            buf.put(Half.toHalf(data[i * 3]))
            buf.put(Half.toHalf(data[i * 3 + 1]))
            buf.put(Half.toHalf(data[i * 3 + 2]))
            buf.put(one)
        }
        buf.position(0)
        return buf
    }

    /** Трилинейная интерполяция на CPU (для гистограммы и вейвформа). */
    fun apply(r: Float, g: Float, b: Float, out: FloatArray) {
        val s = size - 1
        val x = norm(r, 0) * s
        val y = norm(g, 1) * s
        val z = norm(b, 2) * s
        val x0 = min(x.toInt(), s - 1)
        val y0 = min(y.toInt(), s - 1)
        val z0 = min(z.toInt(), s - 1)
        val fx = x - x0
        val fy = y - y0
        val fz = z - z0
        for (c in 0 until 3) {
            val c000 = at(x0, y0, z0, c)
            val c100 = at(x0 + 1, y0, z0, c)
            val c010 = at(x0, y0 + 1, z0, c)
            val c110 = at(x0 + 1, y0 + 1, z0, c)
            val c001 = at(x0, y0, z0 + 1, c)
            val c101 = at(x0 + 1, y0, z0 + 1, c)
            val c011 = at(x0, y0 + 1, z0 + 1, c)
            val c111 = at(x0 + 1, y0 + 1, z0 + 1, c)
            val c00 = c000 + (c100 - c000) * fx
            val c10 = c010 + (c110 - c010) * fx
            val c01 = c001 + (c101 - c001) * fx
            val c11 = c011 + (c111 - c011) * fx
            val c0 = c00 + (c10 - c00) * fy
            val c1 = c01 + (c11 - c01) * fy
            out[c] = c0 + (c1 - c0) * fz
        }
    }

    private fun norm(v: Float, ch: Int): Float =
        ((v - domMin[ch]) / (domMax[ch] - domMin[ch])).coerceIn(0f, 1f)

    private fun at(x: Int, y: Int, z: Int, c: Int) = data[((z * size + y) * size + x) * 3 + c]

    companion object {
        const val BUILTIN_CLOG3 = "@clog3"

        fun identity(size: Int = 2): CubeLut {
            val d = FloatArray(size * size * size * 3)
            var i = 0
            for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                d[i++] = r / (size - 1f)
                d[i++] = g / (size - 1f)
                d[i++] = b / (size - 1f)
            }
            return CubeLut("identity", size, d)
        }

        fun parse(name: String, input: InputStream): CubeLut {
            var size = 0
            var data = FloatArray(0)
            var count = 0
            val dmin = floatArrayOf(0f, 0f, 0f)
            val dmax = floatArrayOf(1f, 1f, 1f)
            val ws = Regex("\\s+")
            input.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) continue
                    val parts = line.split(ws)
                    val key = parts[0].uppercase()
                    when {
                        key == "TITLE" -> Unit
                        key == "LUT_1D_SIZE" -> throw IOException("1D LUT не поддерживается — нужен 3D .cube")
                        key == "LUT_3D_SIZE" -> {
                            size = parts.getOrNull(1)?.toIntOrNull() ?: 0
                            if (size !in 2..129) throw IOException("Неподдерживаемый размер LUT: $size")
                            data = FloatArray(size * size * size * 3)
                        }
                        key == "DOMAIN_MIN" && parts.size >= 4 -> {
                            for (i in 0..2) dmin[i] = parts[i + 1].toFloat()
                        }
                        key == "DOMAIN_MAX" && parts.size >= 4 -> {
                            for (i in 0..2) dmax[i] = parts[i + 1].toFloat()
                        }
                        key == "LUT_3D_INPUT_RANGE" && parts.size >= 3 -> {
                            val a = parts[1].toFloat()
                            val b = parts[2].toFloat()
                            for (i in 0..2) {
                                dmin[i] = a
                                dmax[i] = b
                            }
                        }
                        else -> {
                            if (size == 0 || parts.size < 3) continue
                            val r = parts[0].toFloatOrNull() ?: continue
                            val g = parts[1].toFloatOrNull() ?: continue
                            val b = parts[2].toFloatOrNull() ?: continue
                            if (count + 3 <= data.size) {
                                data[count++] = r
                                data[count++] = g
                                data[count++] = b
                            }
                        }
                    }
                }
            }
            if (size == 0) throw IOException("В файле нет LUT_3D_SIZE")
            if (count != data.size) throw IOException("Файл повреждён: ${count / 3} из ${data.size / 3} точек")
            for (i in 0..2) if (dmax[i] <= dmin[i]) dmax[i] = dmin[i] + 1f
            return CubeLut(name, size, data, dmin, dmax)
        }

        /**
         * Встроенный приближённый LUT Canon Log 3 → Rec.709 для предпросмотра.
         * Формула декодирования C-Log3 — из спецификации Canon; тон-маппинг — мягкий Рейнхард.
         */
        fun clog3ToRec709(size: Int = 33): CubeLut {
            val d = FloatArray(size * size * size * 3)
            var i = 0
            val tmp = DoubleArray(3)
            for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                tmp[0] = tone(decodeClog3(r / (size - 1.0)))
                tmp[1] = tone(decodeClog3(g / (size - 1.0)))
                tmp[2] = tone(decodeClog3(b / (size - 1.0)))
                val y = 0.2126 * tmp[0] + 0.7152 * tmp[1] + 0.0722 * tmp[2]
                for (c in 0..2) {
                    d[i++] = (y + (tmp[c] - y) * 1.25).coerceIn(0.0, 1.0).toFloat()
                }
            }
            return CubeLut("C-Log3 → Rec.709", size, d)
        }

        private fun decodeClog3(x: Double): Double = when {
            x < 0.097465473 -> -(10.0.pow((0.12512219 - x) / 0.42889912) - 1.0) / 14.98325
            x <= 0.15277891 -> (x - 0.12512219) / 1.9754798
            else -> (10.0.pow((x - 0.12240537) / 0.42889912) - 1.0) / 14.98325
        }

        private fun tone(lin: Double): Double {
            val l = max(0.0, lin) * 1.15
            val t = l * (1.0 + l / 16.0) / (1.0 + l)
            return min(1.0, t).pow(1.0 / 2.4)
        }
    }
}
