package ua.c1333.monitor.camera

/** Параметры камеры, которыми можно управлять с монитора. */
enum class CamProp(val title: String) {
    ISO("ISO"),
    SHUTTER("Выдержка"),
    APERTURE("Диафрагма"),
    WB("Баланс белого"),
    KELVIN("Цветовая температура"),
}

/** Текущее значение и список допустимых значений (id в формате источника). */
data class PropValue(val current: String?, val options: List<String>)

class CamSnapshot(val props: Map<CamProp, PropValue>, val recording: Boolean)

/** Источник картинки: USB-C (PTP), Wi-Fi (CCAPI) или демо. */
interface FrameSource {
    val title: String
    val supportsControl: Boolean

    fun start(listener: Listener)
    fun stop()

    fun setProperty(prop: CamProp, id: String) {}
    fun setRecording(on: Boolean) {}

    /** Повторить подключение после ошибки (по нажатию пользователя). */
    fun retry() {}

    /** Человекочитаемая подпись для значения. */
    fun label(prop: CamProp, id: String): String = id

    interface Listener {
        /** JPEG-кадр live view. Вызывается из рабочего потока источника. */
        fun onJpeg(data: ByteArray, offset: Int, length: Int)
        fun onStatus(text: String, live: Boolean)
        fun onCamState(state: CamSnapshot)
    }
}

/** Потокобезопасное хранилище состояния камеры. */
class CamStateHolder {
    private val props = HashMap<CamProp, PropValue>()

    @Volatile
    var recording = false

    @Synchronized
    fun setCurrent(p: CamProp, v: String) {
        props[p] = PropValue(v, props[p]?.options ?: emptyList())
    }

    @Synchronized
    fun setOptions(p: CamProp, opts: List<String>) {
        props[p] = PropValue(props[p]?.current, opts)
    }

    @Synchronized
    fun current(p: CamProp): String? = props[p]?.current

    @Synchronized
    fun snapshot() = CamSnapshot(HashMap(props), recording)
}

internal fun u16(b: ByteArray, o: Int): Int =
    (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

internal fun u32(b: ByteArray, o: Int): Int =
    (b[o].toInt() and 0xFF) or
        ((b[o + 1].toInt() and 0xFF) shl 8) or
        ((b[o + 2].toInt() and 0xFF) shl 16) or
        ((b[o + 3].toInt() and 0xFF) shl 24)

internal fun putU16(b: ByteArray, o: Int, v: Int) {
    b[o] = (v and 0xFF).toByte()
    b[o + 1] = ((v shr 8) and 0xFF).toByte()
}

internal fun putU32(b: ByteArray, o: Int, v: Int) {
    b[o] = (v and 0xFF).toByte()
    b[o + 1] = ((v shr 8) and 0xFF).toByte()
    b[o + 2] = ((v shr 16) and 0xFF).toByte()
    b[o + 3] = ((v shr 24) and 0xFF).toByte()
}

internal fun sleepQuiet(ms: Long) {
    try {
        Thread.sleep(ms)
    } catch (_: InterruptedException) {
    }
}
