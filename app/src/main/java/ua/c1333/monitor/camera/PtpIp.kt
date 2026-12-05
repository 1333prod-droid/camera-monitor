package ua.c1333.monitor.camera

import android.net.Network
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * PTP/IP (CIPA DC-X005) — так Canon общается с EOS Utility по Wi-Fi, TCP-порт 15740.
 * Два канала: командный (операции и данные) и событийный (на нём отвечаем только на «пинги»).
 * Пакет: u32 length, u32 type, payload (little-endian).
 */
class PtpIp(
    private val host: String,
    private val guid: ByteArray,
    private val name: String,
    private val network: Network?,
) : PtpTransport {

    private var cmd: Socket? = null
    private var evt: Socket? = null
    private lateinit var cin: DataInputStream
    private lateinit var cout: OutputStream
    private var transId = 0
    private val dataBuf = ByteArrayOutputStream(512 * 1024)

    @Volatile
    private var alive = false

    private class Packet(val type: Int, val payload: ByteArray)

    /**
     * Подключение. При первом сопряжении камера спрашивает подтверждение на своём экране —
     * поэтому ответ на Init Command Request ждём долго ([confirmTimeoutMs]).
     */
    fun connect(confirmTimeoutMs: Int, onWaitConfirm: () -> Unit) {
        val c = openSocket()
        cmd = c
        cin = DataInputStream(c.getInputStream().buffered(256 * 1024))
        cout = c.getOutputStream()

        val nameBytes = (name + "\u0000").toByteArray(Charsets.UTF_16LE)
        send(cout, INIT_CMD_REQ, guid + nameBytes + le32(0x00010000))
        c.soTimeout = confirmTimeoutMs
        onWaitConfirm()
        val ack = recv(cin)
        if (ack.type == INIT_FAIL) {
            val reason = if (ack.payload.size >= 4) u32(ack.payload, 0) else 0
            throw IOException("камера отклонила подключение (код 0x%X) — подтверди сопряжение на камере или добавь устройство заново".format(reason))
        }
        if (ack.type != INIT_CMD_ACK || ack.payload.size < 4) throw IOException("неожиданный ответ камеры (тип ${ack.type})")
        val connNo = u32(ack.payload, 0)
        // Пока на камере открыто меню, ответы могут задерживаться на несколько секунд.
        c.soTimeout = 20_000

        val e = openSocket()
        evt = e
        val ein = DataInputStream(e.getInputStream())
        val eout = e.getOutputStream()
        send(eout, INIT_EVT_REQ, le32(connNo))
        val evAck = recv(ein)
        if (evAck.type == INIT_FAIL) throw IOException("камера отклонила канал событий")
        if (evAck.type != INIT_EVT_ACK) throw IOException("неожиданный ответ канала событий (тип ${evAck.type})")

        alive = true
        Thread({
            try {
                e.soTimeout = 0
                while (alive) {
                    val p = recv(ein)
                    if (p.type == PROBE_REQ) synchronized(eout) { send(eout, PROBE_RESP, ByteArray(0)) }
                }
            } catch (_: Exception) {
            }
        }, "ptpip-events").apply { isDaemon = true }.start()
    }

    private fun openSocket(): Socket {
        val s = Socket()
        // Телефон в сети камеры без интернета: явно привязываем сокет к Wi-Fi, иначе Android может уйти в мобильную сеть.
        try {
            network?.bindSocket(s)
        } catch (_: Exception) {
        }
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, PORT), 6000)
        return s
    }

    override fun resetTransactionId() {
        transId = -1
    }

    @Synchronized
    override fun transaction(code: Int, params: IntArray, dataOut: ByteArray?): PtpResponse {
        val tid = ++transId
        val req = ByteArray(10 + 4 * params.size)
        putU32(req, 0, if (dataOut != null) 2 else 1)
        putU16(req, 4, code)
        putU32(req, 6, tid)
        for (i in params.indices) putU32(req, 10 + 4 * i, params[i])
        send(cout, OP_REQ, req)

        if (dataOut != null) {
            val start = ByteArray(12)
            putU32(start, 0, tid)
            putU32(start, 4, dataOut.size)
            putU32(start, 8, 0)
            send(cout, START_DATA, start)
            send(cout, END_DATA, le32(tid) + dataOut)
        }

        var data: ByteArray? = null
        while (true) {
            val p = recv(cin)
            when (p.type) {
                START_DATA -> dataBuf.reset()
                DATA -> dataBuf.write(p.payload, 4, p.payload.size - 4)
                END_DATA -> {
                    dataBuf.write(p.payload, 4, p.payload.size - 4)
                    data = dataBuf.toByteArray()
                }
                OP_RESP -> {
                    val rc = u16(p.payload, 0)
                    val n = ((p.payload.size - 6) / 4).coerceIn(0, 5)
                    return PtpResponse(rc, IntArray(n) { u32(p.payload, 6 + 4 * it) }, data)
                }
                PROBE_REQ -> send(cout, PROBE_RESP, ByteArray(0))
                else -> Unit
            }
        }
    }

    override fun close() {
        alive = false
        try {
            cmd?.close()
        } catch (_: Exception) {
        }
        try {
            evt?.close()
        } catch (_: Exception) {
        }
        cmd = null
        evt = null
    }

    private fun send(out: OutputStream, type: Int, payload: ByteArray) {
        val pkt = ByteArray(8 + payload.size)
        putU32(pkt, 0, pkt.size)
        putU32(pkt, 4, type)
        System.arraycopy(payload, 0, pkt, 8, payload.size)
        out.write(pkt)
        out.flush()
    }

    private fun recv(input: InputStream): Packet {
        val din = if (input is DataInputStream) input else DataInputStream(input)
        val len = Integer.reverseBytes(din.readInt())
        val type = Integer.reverseBytes(din.readInt())
        if (len < 8 || len > 64 * 1024 * 1024) throw IOException("неверная длина пакета $len")
        val payload = ByteArray(len - 8)
        din.readFully(payload)
        return Packet(type, payload)
    }

    private fun le32(v: Int) = ByteArray(4).also { putU32(it, 0, v) }

    companion object {
        const val PORT = 15740
        const val INIT_CMD_REQ = 1
        const val INIT_CMD_ACK = 2
        const val INIT_EVT_REQ = 3
        const val INIT_EVT_ACK = 4
        const val INIT_FAIL = 5
        const val OP_REQ = 6
        const val OP_RESP = 7
        const val START_DATA = 9
        const val DATA = 10
        const val END_DATA = 12
        const val PROBE_REQ = 13
        const val PROBE_RESP = 14
    }
}
