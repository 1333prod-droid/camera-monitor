package ua.c1333.monitor.camera

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Минимальная реализация PTP (ISO 15740) поверх USB bulk-эндпоинтов.
 * Контейнер: u32 length, u16 type (1=command 2=data 3=response 4=event), u16 code, u32 transactionId, payload.
 */
class PtpUsb(
    private val conn: UsbDeviceConnection,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) {
    class Response(val code: Int, val params: IntArray, val data: ByteArray?)

    private var transId = 0
    private var buf = ByteArray(2 * 1024 * 1024)
    private val chunk = if (Build.VERSION.SDK_INT >= 28) 256 * 1024 else 16 * 1024
    private val inPacket = epIn.maxPacketSize.coerceAtLeast(64)
    private val outPacket = epOut.maxPacketSize.coerceAtLeast(64)
    var timeoutMs = 3000

    /** Следующая транзакция получит ID 0 — так требует спецификация для OpenSession. */
    fun resetTransactionId() {
        transId = -1
    }

    /** Снимает «залипание» (STALL) с эндпоинта: CLEAR_FEATURE(ENDPOINT_HALT). */
    fun clearHalt(ep: UsbEndpoint): Int = conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)

    fun clearHalts() {
        clearHalt(epIn)
        clearHalt(epOut)
    }

    /** PTP class request «Device Reset» (0x66): камера сбрасывает зависшую сессию. */
    fun deviceReset(interfaceId: Int): Int = conn.controlTransfer(0x21, 0x66, 0, interfaceId, null, 0, 2000)

    /** Пытается вычитать «хвосты» прошлой сессии из входного канала. */
    fun drain() {
        val tmp = ByteArray(chunk)
        for (i in 0 until 4) {
            if (conn.bulkTransfer(epIn, tmp, tmp.size, 150) <= 0) break
        }
    }

    @Synchronized
    fun transaction(code: Int, params: IntArray = IntArray(0), dataOut: ByteArray? = null): Response {
        val tid = ++transId
        val cmd = ByteArray(12 + 4 * params.size)
        putHeader(cmd, 1, code, tid)
        for (i in params.indices) putU32(cmd, 12 + 4 * i, params[i])
        write(cmd)

        if (dataOut != null) {
            val pkt = ByteArray(12 + dataOut.size)
            putHeader(pkt, 2, code, tid)
            System.arraycopy(dataOut, 0, pkt, 12, dataOut.size)
            write(pkt)
        }

        var data: ByteArray? = null
        for (attempt in 0 until 4) {
            val len = readContainer()
            when (u16(buf, 4)) {
                2 -> data = buf.copyOfRange(12, len)
                3 -> {
                    val n = ((len - 12) / 4).coerceIn(0, 5)
                    return Response(u16(buf, 6), IntArray(n) { u32(buf, 12 + 4 * it) }, data)
                }
                else -> Unit // событие на bulk-канале — пропускаем
            }
        }
        throw IOException("PTP: нет ответа на 0x%04X".format(code))
    }

    private fun putHeader(b: ByteArray, type: Int, code: Int, tid: Int) {
        putU32(b, 0, b.size)
        putU16(b, 4, type)
        putU16(b, 6, code)
        putU32(b, 8, tid)
    }

    private fun write(b: ByteArray) {
        var off = 0
        while (off < b.size) {
            val n = minOf(chunk, b.size - off)
            var r = if (off == 0) conn.bulkTransfer(epOut, b, n, timeoutMs) else conn.bulkTransfer(epOut, b, off, n, timeoutMs)
            if (r < 0 && writeAsync(b, off, n)) r = n
            if (r < 0) throw IOException("ошибка записи USB (ep 0x%02X)".format(epOut.address))
            off += r
        }
        // Если длина кратна размеру пакета — нужен пакет нулевой длины.
        if (b.size % outPacket == 0) conn.bulkTransfer(epOut, b, 0, 0, timeoutMs)
    }

    /** Запасной способ записи через асинхронный UsbRequest — на части устройств он работает, когда bulkTransfer нет. */
    private fun writeAsync(b: ByteArray, off: Int, n: Int): Boolean {
        val req = UsbRequest()
        if (!req.initialize(conn, epOut)) return false
        try {
            val bb = ByteBuffer.allocateDirect(n)
            bb.put(b, off, n)
            bb.flip()
            if (!req.queue(bb)) return false
            val done = try {
                conn.requestWait(timeoutMs.toLong())
            } catch (e: Exception) {
                req.cancel()
                null
            }
            return done === req && bb.position() == n
        } finally {
            req.close()
        }
    }

    /** Читает один контейнер целиком в [buf], возвращает его длину. */
    private fun readContainer(): Int {
        var r = 0
        for (i in 0 until 5) {
            r = conn.bulkTransfer(epIn, buf, chunk, timeoutMs)
            if (r != 0) break
        }
        if (r < 12) throw IOException("ошибка чтения USB ($r, ep 0x%02X)".format(epIn.address))
        val len = u32(buf, 0)
        if (len < 12 || len > 64 * 1024 * 1024) throw IOException("неверная длина PTP-пакета $len")
        if (len + chunk > buf.size) buf = buf.copyOf(len + chunk)

        var got = r
        var zeros = 0
        while (got < len) {
            var want = minOf(chunk, len - got)
            want = ((want + inPacket - 1) / inPacket) * inPacket
            val n = conn.bulkTransfer(epIn, buf, got, want, timeoutMs)
            if (n < 0) throw IOException("обрыв чтения USB")
            if (n == 0) {
                if (++zeros > 5) throw IOException("камера перестала отвечать")
                continue
            }
            got += n
        }
        return len
    }
}
