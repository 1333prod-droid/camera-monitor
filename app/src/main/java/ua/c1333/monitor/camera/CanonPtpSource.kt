package ua.c1333.monitor.camera

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Canon EOS по USB-C через PTP: live view (GetViewFinderData), события (GetEvent)
 * и управление свойствами (SetDevicePropValueEx). Камера параллельно пишет на свою карту.
 */
class CanonPtpSource(private val ctx: Context, private val device: UsbDevice) : FrameSource {

    override val title: String = "USB-C · " + (device.productName ?: "Canon")
    override val supportsControl = true

    private val state = CamStateHolder()
    private val commands = LinkedBlockingQueue<(PtpUsb) -> Unit>()

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var listener: FrameSource.Listener? = null
    private val retrySignal = Semaphore(0)

    override fun start(listener: FrameSource.Listener) {
        this.listener = listener
        running = true
        thread = Thread({ loop() }, "ptp-canon").also { it.start() }
    }

    override fun retry() {
        retrySignal.release()
    }

    override fun stop() {
        running = false
        retrySignal.release()
        thread?.join(2500)
        thread = null
    }

    override fun label(prop: CamProp, id: String) = CanonValues.label(prop, id.toIntOrNull() ?: -1)

    override fun setProperty(prop: CamProp, id: String) {
        val code = PROP_CODES[prop] ?: return
        val v = id.toIntOrNull() ?: return
        commands.offer { ptp ->
            if (setProp(ptp, code, v)) {
                state.setCurrent(prop, id)
                listener?.onCamState(state.snapshot())
            }
        }
    }

    override fun setRecording(on: Boolean) {
        commands.offer { ptp ->
            if (setProp(ptp, PROP_REC, if (on) 4 else 0)) {
                state.recording = on
                listener?.onCamState(state.snapshot())
            }
        }
    }

    private fun loop() {
        val l = listener ?: return
        while (running) {
            try {
                session(l)
            } catch (e: Throwable) {
                if (!running) break
                l.onStatus("Нет связи: ${e.message ?: e.javaClass.simpleName} — нажми сюда, чтобы повторить", false)
                // Никаких автоповторов: камера не любит, когда её дёргают по кругу. Ждём нажатия.
                retrySignal.drainPermits()
                try {
                    retrySignal.acquire()
                } catch (_: InterruptedException) {
                    break
                }
                if (running) sleepQuiet(300)
            }
        }
    }

    private fun findInterface(): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val itf = device.getInterface(i)
            if (itf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) return itf
        }
        return if (device.interfaceCount > 0) device.getInterface(0) else null
    }

    private fun session(l: FrameSource.Listener) {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!mgr.hasPermission(device)) throw IOException("нет разрешения на USB")
        val itf = findInterface() ?: throw IOException("PTP-интерфейс не найден")
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until itf.endpointCount) {
            val e = itf.getEndpoint(i)
            if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (e.direction == UsbConstants.USB_DIR_IN) epIn = e else epOut = e
            }
        }
        if (epIn == null || epOut == null) throw IOException("нет bulk-каналов")

        val conn = mgr.openDevice(device) ?: throw IOException("камера недоступна")
        // Сначала пробуем занять интерфейс «вежливо»: если не выходит — его держит другое приложение (на Samsung это MTP Host).
        val busy = !conn.claimInterface(itf, false)
        val diag = "if %d cls %d, in 0x%02X out 0x%02X, %s".format(
            itf.id, itf.interfaceClass, epIn.address, epOut.address, if (busy) "занят" else "свободен",
        )
        try {
            if (busy && !conn.claimInterface(itf, true)) throw IOException("USB-интерфейс занят другим приложением")
            conn.setInterface(itf)
            val ptp = PtpUsb(conn, epIn, epOut)
            ptp.clearHalts()

            l.onStatus("Открываю сессию…", false)
            var open: PtpUsb.Response? = null
            var lastError: Exception? = null
            for (attempt in 0 until 2) {
                try {
                    ptp.resetTransactionId()
                    val r = ptp.transaction(OP_OPEN_SESSION, intArrayOf(1))
                    if (r.code == RC_OK || r.code == RC_SESSION_OPEN) {
                        open = r
                        break
                    }
                    lastError = IOException("OpenSession 0x%04X".format(r.code))
                } catch (e: IOException) {
                    lastError = e
                }
                if (attempt == 0) {
                    // Один мягкий повтор: снять STALL с каналов и вычитать хвосты. Без сброса камеры.
                    l.onStatus("Повторная попытка…", false)
                    sleepQuiet(500)
                    ptp.clearHalts()
                    ptp.drain()
                }
            }
            if (open == null) {
                if (busy) {
                    throw IOException(
                        "камеру держит системное приложение MTP Host. Настройки → Приложения → системные → " +
                            "MTP Host → Остановить, затем переподключи кабель · $diag",
                    )
                }
                throw IOException("${lastError?.message ?: "нет ответа"} · $diag")
            }

            ptp.transaction(OP_SET_REMOTE_MODE, intArrayOf(1))
            ptp.transaction(OP_SET_EVENT_MODE, intArrayOf(1))
            repeat(3) { pollEvents(ptp) }

            setProp(ptp, PROP_EVF_MODE, 1)
            setProp(ptp, PROP_EVF_OUTPUT, 2)
            l.onStatus("Жду картинку…", false)

            var lastEvents = 0L
            var misses = 0
            var live = false
            while (running) {
                while (true) {
                    val c = commands.poll() ?: break
                    c(ptp)
                    lastEvents = 0L
                }

                val r = ptp.transaction(OP_GET_VIEWFINDER, intArrayOf(0x00200000, 0, 0))
                val d = r.data
                val jpeg = if (r.code == RC_OK && d != null) findJpeg(d) else null
                if (d != null && jpeg != null) {
                    if (!live) {
                        live = true
                        l.onStatus("Live", true)
                    }
                    misses = 0
                    l.onJpeg(d, jpeg.first, jpeg.second)
                } else {
                    misses++
                    if (misses % 60 == 0) {
                        live = false
                        l.onStatus("Нет картинки — включи видеорежим на камере", false)
                        setProp(ptp, PROP_EVF_OUTPUT, 2)
                    }
                    sleepQuiet(20)
                }

                val now = SystemClock.uptimeMillis()
                if (now - lastEvents > 300) {
                    pollEvents(ptp)
                    lastEvents = now
                }
            }

            try {
                setProp(ptp, PROP_EVF_OUTPUT, 1)
                ptp.transaction(OP_SET_REMOTE_MODE, intArrayOf(0))
                ptp.transaction(OP_CLOSE_SESSION)
            } catch (_: Exception) {
            }
        } finally {
            try {
                conn.releaseInterface(itf)
            } catch (_: Exception) {
            }
            conn.close()
        }
    }

    private fun setProp(ptp: PtpUsb, code: Int, value: Int): Boolean {
        val b = ByteArray(12)
        putU32(b, 0, 12)
        putU32(b, 4, code)
        putU32(b, 8, value)
        return ptp.transaction(OP_SET_PROP_EX, dataOut = b).code == RC_OK
    }

    private fun pollEvents(ptp: PtpUsb) {
        val d = ptp.transaction(OP_GET_EVENT).data ?: return
        var changed = false
        var off = 0
        while (off + 8 <= d.size) {
            val size = u32(d, off)
            val type = u32(d, off + 4)
            if (size < 8 || type == 0 || off + size > d.size) break
            when (type) {
                EV_PROP_CHANGED -> if (size >= 16) {
                    val code = u32(d, off + 8)
                    val v = u32(d, off + 12)
                    if (code == PROP_REC) {
                        val rec = v != 0
                        if (rec != state.recording) {
                            state.recording = rec
                            changed = true
                        }
                    } else {
                        PROP_BY_CODE[code]?.let {
                            state.setCurrent(it, v.toString())
                            changed = true
                        }
                    }
                }
                EV_AVAIL_CHANGED -> if (size >= 20) {
                    val code = u32(d, off + 8)
                    val n = u32(d, off + 16)
                    val p = PROP_BY_CODE[code]
                    if (p != null && n in 0..512 && 20 + 4 * n <= size) {
                        state.setOptions(p, List(n) { u32(d, off + 20 + 4 * it).toString() })
                        changed = true
                    }
                }
            }
            off += size
        }
        if (changed) listener?.onCamState(state.snapshot())
    }

    /** Ищет JPEG внутри ответа GetViewFinderData: блоки [u32 len][u32 type][data], type 1 = JPEG. */
    private fun findJpeg(d: ByteArray): Pair<Int, Int>? {
        var off = 0
        while (off + 10 <= d.size) {
            val len = u32(d, off)
            val type = u32(d, off + 4)
            if (len < 8 || off + len > d.size) break
            if (type == 1 && len > 10 && d[off + 8] == 0xFF.toByte() && d[off + 9] == 0xD8.toByte()) {
                return Pair(off + 8, len - 8)
            }
            off += len
        }
        // Запасной вариант: ищем маркеры SOI/EOI.
        var soi = -1
        for (i in 0 until minOf(d.size - 1, 4096)) {
            if (d[i] == 0xFF.toByte() && d[i + 1] == 0xD8.toByte()) {
                soi = i
                break
            }
        }
        if (soi < 0) return null
        var eoi = d.size - 2
        while (eoi > soi) {
            if (d[eoi] == 0xFF.toByte() && d[eoi + 1] == 0xD9.toByte()) return Pair(soi, eoi + 2 - soi)
            eoi--
        }
        return null
    }

    companion object {
        const val OP_OPEN_SESSION = 0x1002
        const val OP_CLOSE_SESSION = 0x1003
        const val OP_SET_PROP_EX = 0x9110
        const val OP_SET_REMOTE_MODE = 0x9114
        const val OP_SET_EVENT_MODE = 0x9115
        const val OP_GET_EVENT = 0x9116
        const val OP_GET_VIEWFINDER = 0x9153

        const val RC_OK = 0x2001
        const val RC_SESSION_OPEN = 0x201E

        const val EV_PROP_CHANGED = 0xC189
        const val EV_AVAIL_CHANGED = 0xC18A

        const val PROP_EVF_OUTPUT = 0xD1B0
        const val PROP_EVF_MODE = 0xD1B3
        const val PROP_REC = 0xD1B8

        val PROP_CODES = mapOf(
            CamProp.APERTURE to 0xD101,
            CamProp.SHUTTER to 0xD102,
            CamProp.ISO to 0xD103,
            CamProp.WB to 0xD109,
            CamProp.KELVIN to 0xD10A,
        )
        val PROP_BY_CODE: Map<Int, CamProp> = PROP_CODES.entries.associate { it.value to it.key }
    }
}
