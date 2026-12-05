package ua.c1333.monitor

import android.content.Context
import android.graphics.Color
import ua.c1333.monitor.render.CubeLut

/** Состояние инструментов монитора. Читается из GL- и decoder-потоков. */
object Tools {
    @Volatile var lutOn = false
    @Volatile var measureOnLut = true
    @Volatile var zebra = false
    @Volatile var zebraLevel = 0.95f
    @Volatile var falseColor = false
    @Volatile var peaking = false
    @Volatile var peakThresh = 0.25f
    @Volatile var peakColor = 0
    @Volatile var mono = false
    @Volatile var hist = false
    @Volatile var wave = false
    @Volatile var grid = 0
    @Volatile var frame = 0
    @Volatile var squeezeIdx = 0
    @Volatile var cpuLut: CubeLut? = null
    var lutName = ""

    val PEAK_COLORS = intArrayOf(Color.rgb(255, 40, 40), Color.rgb(40, 255, 80), Color.rgb(60, 140, 255), Color.YELLOW, Color.WHITE)
    val PEAK_NAMES = arrayOf("Красный", "Зелёный", "Синий", "Жёлтый", "Белый")
    val SQUEEZE = floatArrayOf(1f, 1.33f, 1.5f, 1.8f, 2f)
    val FRAME_NAMES = arrayOf("Off", "9:16", "4:5", "1:1", "1.85", "2.39")
    val FRAME_RATIOS = floatArrayOf(0f, 9f / 16f, 4f / 5f, 1f, 1.85f, 2.39f)
    val GRID_NAMES = arrayOf("Off", "3×3", "3×3 +", "Safe")

    val squeeze: Float get() = SQUEEZE[squeezeIdx.coerceIn(0, SQUEEZE.size - 1)]

    /** Чувствительность пикинга 1..10 ⇄ порог градиента. */
    var peakSensitivity: Int
        get() = ((0.6f - peakThresh) / 0.05f).toInt().coerceIn(1, 10)
        set(v) {
            peakThresh = 0.6f - v.coerceIn(1, 10) * 0.05f
        }

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("tools", Context.MODE_PRIVATE)
        lutOn = p.getBoolean("lutOn", false)
        measureOnLut = p.getBoolean("measureOnLut", true)
        zebra = p.getBoolean("zebra", false)
        zebraLevel = p.getFloat("zebraLevel", 0.95f)
        falseColor = p.getBoolean("falseColor", false)
        peaking = p.getBoolean("peaking", false)
        peakThresh = p.getFloat("peakThresh", 0.25f)
        peakColor = p.getInt("peakColor", 0)
        mono = p.getBoolean("mono", false)
        hist = p.getBoolean("hist", false)
        wave = p.getBoolean("wave", false)
        grid = p.getInt("grid", 0)
        frame = p.getInt("frame", 0)
        squeezeIdx = p.getInt("squeezeIdx", 0)
        lutName = p.getString("lutName", "") ?: ""
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences("tools", Context.MODE_PRIVATE).edit()
            .putBoolean("lutOn", lutOn)
            .putBoolean("measureOnLut", measureOnLut)
            .putBoolean("zebra", zebra)
            .putFloat("zebraLevel", zebraLevel)
            .putBoolean("falseColor", falseColor)
            .putBoolean("peaking", peaking)
            .putFloat("peakThresh", peakThresh)
            .putInt("peakColor", peakColor)
            .putBoolean("mono", mono)
            .putBoolean("hist", hist)
            .putBoolean("wave", wave)
            .putInt("grid", grid)
            .putInt("frame", frame)
            .putInt("squeezeIdx", squeezeIdx)
            .putString("lutName", lutName)
            .apply()
    }
}
