package ua.c1333.monitor.camera

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID

/** Сетевые помощники для режима «EOS Utility»: Wi-Fi сеть, шлюз, поиск камеры (UPnP/SSDP), постоянный GUID. */
object EosNet {

    private const val ST = "urn:schemas-canon-com:service:ICPO-WFTEOSSystemService:1"

    class Found(val host: String, val name: String)

    @Suppress("DEPRECATION")
    fun wifiNetwork(ctx: Context): Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    /** Шлюз Wi-Fi сети. В режиме точки доступа камеры это обычно и есть IP камеры. */
    fun gateway(ctx: Context): String? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = wifiNetwork(ctx) ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        for (r in lp.routes) {
            val g = r.gateway
            if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) return g.hostAddress
        }
        return null
    }

    /** Постоянный GUID телефона: по нему камера узнаёт уже сопряжённое устройство. */
    fun guid(ctx: Context): ByteArray {
        val p = ctx.getSharedPreferences("ptpip", Context.MODE_PRIVATE)
        val saved = p.getString("guid", null)
        if (saved != null && saved.length == 32) {
            return ByteArray(16) { saved.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        val u = UUID.randomUUID()
        val b = ByteArray(16)
        for (i in 0 until 8) b[i] = (u.mostSignificantBits shr (56 - 8 * i)).toByte()
        for (i in 0 until 8) b[8 + i] = (u.leastSignificantBits shr (56 - 8 * i)).toByte()
        p.edit().putString("guid", b.joinToString("") { "%02x".format(it) }).apply()
        return b
    }

    /** Сбросить сопряжение: новый GUID — камера увидит «новое устройство». */
    fun resetGuid(ctx: Context) {
        ctx.getSharedPreferences("ptpip", Context.MODE_PRIVATE).edit().remove("guid").apply()
    }

    private fun msearch(st: String) = (
        "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n" +
            "MX: 2\r\nST: $st\r\n\r\n"
        ).toByteArray()

    /** Ищет камеры Canon в режиме EOS Utility. Работает в фоне (блокирующий вызов). */
    fun discover(ctx: Context, timeoutMs: Int = 3000): List<Found> {
        val net = wifiNetwork(ctx)
        val gw = gateway(ctx)
        val found = LinkedHashMap<String, String>() // host → location
        val sock = DatagramSocket()
        try {
            try {
                net?.bindSocket(sock)
            } catch (_: Exception) {
            }
            sock.soTimeout = 400
            val targets = ArrayList<InetAddress>()
            targets += InetAddress.getByName("239.255.255.250")
            if (gw != null) targets += InetAddress.getByName(gw)
            for (st in arrayOf(ST, "ssdp:all")) {
                for (t in targets) {
                    val b = msearch(st)
                    try {
                        sock.send(DatagramPacket(b, b.size, t, 1900))
                    } catch (_: Exception) {
                    }
                }
            }
            val end = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(8192)
            while (System.currentTimeMillis() < end) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(pkt.data, 0, pkt.length)
                if (!text.contains("canon", true) && !text.contains("ICPO")) continue
                val loc = Regex("(?im)^location:\\s*(\\S+)").find(text)?.groupValues?.get(1) ?: ""
                val host = pkt.address.hostAddress ?: continue
                if (!found.containsKey(host)) found[host] = loc
            }
        } catch (_: Exception) {
        } finally {
            sock.close()
        }
        return found.map { (host, loc) ->
            val desc = if (loc.isNotEmpty()) fetch(net, loc) else ""
            val name = Regex("<friendlyName>([^<]+)</friendlyName>").find(desc)?.groupValues?.get(1)
                ?: Regex("<modelName>([^<]+)</modelName>").find(desc)?.groupValues?.get(1)
                ?: "Canon"
            Found(host, name)
        }
    }

    /** Перед подключением «стучимся» в UPnP камеры так же, как EOS Utility (некоторые камеры без этого молчат). */
    fun touchUpnp(ctx: Context, host: String) {
        val net = wifiNetwork(ctx)
        try {
            DatagramSocket().use { s ->
                try {
                    net?.bindSocket(s)
                } catch (_: Exception) {
                }
                s.soTimeout = 1200
                val b = msearch(ST)
                s.send(DatagramPacket(b, b.size, InetAddress.getByName(host), 1900))
                val buf = ByteArray(8192)
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                val text = String(pkt.data, 0, pkt.length)
                val loc = Regex("(?im)^location:\\s*(\\S+)").find(text)?.groupValues?.get(1)
                if (loc != null) fetch(net, loc)
            }
        } catch (_: Exception) {
        }
    }

    private fun fetch(net: Network?, url: String): String = try {
        val u = URL(url)
        val c = ((net?.openConnection(u)) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = 2000
        c.readTimeout = 2000
        c.inputStream.use { String(it.readBytes()) }
    } catch (_: Exception) {
        ""
    }
}
