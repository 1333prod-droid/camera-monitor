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
 * Canon EOS через PTP — по USB-C ([device]) или по Wi-Fi в режиме «EOS Utility» ([host], PTP/IP).
 * Live view (GetViewFinderData), события (GetEvent), управление свойствами (SetDevicePropValueEx), запись.
 * Камера параллельно пишет на свою карту.
 */
class CanonPtpSource private constructor(
    private val ctx: Context,
    private val device: UsbDevice?,
    private val host: String?,
) : FrameSource {

    companion object {
        fun usb(ctx: Context, device: UsbDevice) = CanonPtpSource(ctx, device, null)
        fun wifi(ctx: Context, host: String) = CanonPtpSource(ctx, null, host)

        const val OP_GET_DEVICE_INFO = 0x1001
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
        const val REC_ACTIVE = 4
        const val MAX_AUTO_RECONNECT = 5

        val PROP_CODES = mapOf(
            CamProp.APERTURE to 0xD101,
            CamProp.SHUTTER to 0xD102,
            CamProp.ISO to 0xD103,
            CamProp.WB to 0xD109,
            CamProp.KELVIN to 0xD10A,
        )
        val PROP_BY_CODE: Map<Int, CamProp> = PROP_CODES.entries.associate { it.value to it.key }
    }

    override val title: String =
        if (device != null) "USB-C · " + (device.productName ?: "Canon") else "Wi-Fi EOS Utility · $host"
    override val supportsControl = true

    private val state = CamStateHolder()
    private val commands = LinkedBlockingQueue<(PtpTransport) -> Unit>()

    @Volatile
    private var running = false

    @Volatile
    private var thread: Thread? = null
    private var listener: FrameSource.Listener? = null
    private val retrySignal = Semaphore(0)

    @Volatile
    private var gotLive = false

    @Volatile
    private var currentIp: PtpIp? = null

    override fun start(listener: FrameSource.Listener) {
        this.listener = listener
        running = true
        // Поле thread присваиваем ДО старта: поток проверяет, что он «текущий».
        val t = Thread({ loop() }, "ptp-canon")
        thread = t
        t.start()
    }

    override fun retry() {
        retrySignal.release()
    }

    /** Мгновенный выход: не ждём камеру в UI-потоке. Старый рабочий поток сам закроет сессию и завершится. */
    override fun stop() {
        running = false
        thread = null
        retrySignal.release()
        if (device == null) {
            val ip = currentIp
            Thread { sleepQuiet(1500); ip?.close() }.start()
        }
    }

    private fun alive() = running && Thread.currentThread() === thread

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
            if (setProp(ptp, PROP_REC, if (on) REC_ACTIVE else 0)) {
                state.recording = on
                listener?.onCamState(state.snapshot())
            }
        }
    }

    private fun loop() {
        val l = listener ?: return
        var failures = 0
        while (alive()) {
            gotLive = false
            try {
                if (device != null) usbSession(l, device) else wifiSession(l, host ?: "")
            } catch (e: Throwable) {
                if (!alive()) break
                if (gotLive) failures = 0
                failures++
                val msg = e.message ?: e.javaClass.simpleName
                // По Wi-Fi переподключаемся сами: камера помнит телефон, подтверждать заново не нужно.
                if (device == null && failures <= MAX_AUTO_RECONNECT) {
                    l.onStatus("Связь прервалась — переподключаюсь ($failures/$MAX_AUTO_RECONNECT)…", false)
                    retrySignal.drainPermits()
                    try {
                        retrySignal.tryAcquire(3, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                l.onStatus("Нет связи: $msg — нажми сюда, чтобы повторить", false)
                // Дальше — только по нажатию на надпись.
                retrySignal.drainPermits()
                try {
                    retrySignal.acquire()
                } catch (_: InterruptedException) {
                    break
                }
                failures = 0
                if (alive()) sleepQuiet(300)
            }
        }
    }

    // ---------------- Wi-Fi (EOS Utility, PTP/IP) ----------------

    private fun wifiSession(l: FrameSource.Listener, host: String) {
        if (host.isBlank()) throw IOException("не указан IP камеры")
        l.onStatus("Подключаюсь к $host…", false)
        EosNet.touchUpnp(ctx, host)
        val ptp = PtpIp(host, EosNet.guid(ctx), "1333 Monitor", EosNet.wifiNetwork(ctx))
        currentIp = ptp
        try {
            ptp.connect(90_000) { l.onStatus("Подтверди подключение на экране камеры (если спросит)…", false) }
            l.onStatus("Открываю сессию…", false)
            // Порядок как у EOS Utility: GetDeviceInfo → OpenSession, обе с ID транзакции 0.
            ptp.resetTransactionId()
            ptp.transaction(OP_GET_DEVICE_INFO)
            ptp.resetTransactionId()
            val open = ptp.transaction(OP_OPEN_SESSION, intArrayOf(0x41))
            if (open.code != RC_OK && open.code != RC_SESSION_OPEN) throw IOException("OpenSession 0x%04X".format(open.code))
            // По Wi-Fi EOS Utility включает удалённый режим значением 5; если камера не примет — пробуем 1.
            if (ptp.transaction(OP_SET_REMOTE_MODE, intArrayOf(5)).code != RC_OK) {
                ptp.transaction(OP_SET_REMOTE_MODE, intArrayOf(1))
            }
            runCanon(ptp, l, 250)
        } finally {
            ptp.close()
            if (currentIp === ptp) currentIp = null
        }
    }

    // ---------------- USB-C ----------------

    private fun findInterface(dev: UsbDevice): UsbInterface? {
        for (i in 0 until dev.interfaceCount) {
            val itf = dev.getInterface(i)
            if (itf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) return itf
        }
        return if (dev.interfaceCount > 0) dev.getInterface(0) else null
    }

    private fun usbSession(l: FrameSource.Listener, dev: UsbDevice) {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!mgr.hasPermission(dev)) throw IOException("нет разрешения на USB")
        val itf = findInterface(dev) ?: throw IOException("PTP-интерфейс не найден")
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until itf.endpointCount) {
            val e = itf.getEndpoint(i)
            if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (e.direction == UsbConstants.USB_DIR_IN) epIn = e else epOut = e
            }
        }
        if (epIn == null || epOut == null) throw IOException("нет bulk-каналов")

        val conn = mgr.openDevice(dev) ?: throw IOException("камера недоступна")
        // Сначала занимаем интерфейс «вежливо»: если не выходит — его держит другое приложение (на Samsung это MTP Host).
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
            var opened = false
            var lastError: Exception? = null
            for (attempt in 0 until 2) {
                try {
                    ptp.resetTransactionId()
                    ptp.transaction(OP_GET_DEVICE_INFO)
                    ptp.resetTransactionId()
                    val r = ptp.transaction(OP_OPEN_SESSION, intArrayOf(1))
                    if (r.code == RC_OK || r.code == RC_SESSION_OPEN) {
                        opened = true
                        break
                    }
                    lastError = IOException("OpenSession 0x%04X".format(r.code))
                } catch (e: IOException) {
                    lastError = e
                }
                if (attempt == 0) {
                    l.onStatus("Повторная попытка…", false)
                    sleepQuiet(500)
                    ptp.clearHalts()
                    ptp.drain()
                }
            }
            if (!opened) {
                if (busy) {
                    throw IOException(
                        "камеру держит системное приложение MTP Host. Настройки → Приложения → системные → " +
                            "MTP Host → Остановить, затем переподключи кабель · $diag",
                    )
                }
                throw IOException("${lastError?.message ?: "нет ответа"} · $diag")
            }
            ptp.transaction(OP_SET_REMOTE_MODE, intArrayOf(1))
            runCanon(ptp, l, 300)
        } finally {
            try {
                conn.releaseInterface(itf)
            } catch (_: Exception) {
            }
            conn.close()
        }
    }

    // ---------------- Общий цикл Canon ----------------

    private fun runCanon(ptp: PtpTransport, l: FrameSource.Listener, eventEveryMs: Long) {
        ptp.transaction(OP_SET_EVENT_MODE, intArrayOf(1))
        repeat(3) { pollEvents(ptp) }
        setProp(ptp, PROP_EVF_MODE, 1)
        setProp(ptp, PROP_EVF_OUTPUT, 2)
        l.onStatus("Жду картинку…", false)

        var lastEvents = 0L
        var misses = 0
        var live = false
        try {
            while (alive()) {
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
                        gotLive = true
                        l.onStatus("Live", true)
                    }
                    misses = 0
                    l.onJpeg(d, jpeg.first, jpeg.second)
                } else {
                    misses++
                    if (misses == 20) {
                        live = false
                        l.onStatus("Камера не отдаёт картинку — открыто меню или не видеорежим. Жду…", false)
                    }
                    if (misses % 100 == 0) setProp(ptp, PROP_EVF_OUTPUT, 2)
                    sleepQuiet(40)
                }

                val now = SystemClock.uptimeMillis()
                if (now - lastEvents > eventEveryMs) {
                    pollEvents(ptp)
                    lastEvents = now
                }
            }
        } finally {
            // Возвращаем картинку на экран камеры и закрываем сессию.
            try {
                setProp(ptp, PROP_EVF_OUTPUT, 1)
                ptp.transaction(OP_SET_REMOTE_MODE, intArrayOf(0))
                ptp.transaction(OP_CLOSE_SESSION)
            } catch (_: Exception) {
            }
        }
    }

    private fun setProp(ptp: PtpTransport, code: Int, value: Int): Boolean {
        val b = ByteArray(12)
        putU32(b, 0, 12)
        putU32(b, 4, code)
        putU32(b, 8, value)
        return ptp.transaction(OP_SET_PROP_EX, dataOut = b).code == RC_OK
    }

    private fun pollEvents(ptp: PtpTransport) {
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
                        // 0xD1B8: 4 = идёт запись; другие ненулевые значения — ожидание/готовность.
                        val rec = v == REC_ACTIVE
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

    /** JPEG в ответе GetViewFinderData: блоки [u32 len][u32 type][data], JPEG — в блоке 1 или 11. */
    private fun findJpeg(d: ByteArray): Pair<Int, Int>? {
        var off = 0
        while (off + 10 <= d.size) {
            val len = u32(d, off)
            val type = u32(d, off + 4)
            if (len < 8 || off + len > d.size) break
            if ((type == 1 || type == 11) && len > 10 && d[off + 8] == 0xFF.toByte() && d[off + 9] == 0xD8.toByte()) {
                return Pair(off + 8, len - 8)
            }
            off += len
        }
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
}
