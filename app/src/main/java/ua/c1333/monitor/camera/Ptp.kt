package ua.c1333.monitor.camera

/** Ответ на PTP-операцию: код ответа, параметры и данные (если камера их прислала). */
class PtpResponse(val code: Int, val params: IntArray, val data: ByteArray?)

/** Транспорт PTP: USB (bulk) или Wi-Fi (PTP/IP). Canon-логика поверх него одинаковая. */
interface PtpTransport {
    fun transaction(code: Int, params: IntArray = IntArray(0), dataOut: ByteArray? = null): PtpResponse

    /** Следующая транзакция получит ID 0 (так делается для GetDeviceInfo/OpenSession). */
    fun resetTransactionId()

    fun close() {}
}
