package ua.c1333.monitor.camera

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue

/**
 * Canon CCAPI по Wi-Fi (http://IP:8080/ccapi). Требует однократной активации CCAPI на камере.
 * Live view — опрос shooting/liveview/flip, настройки — shooting/settings/(iso, tv, av, wb).
 */
class CcapiSource(private val ctx: Context, private val host: String) : FrameSource {

    override val title = "Wi-Fi · $host"
    override val supportsControl = true

    private val state = CamStateHolder()
    private val commands = LinkedBlockingQueue<() -> Unit>()
    private val endpoints = HashMap<String, String>()

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var listener: FrameSource.Listener? = null
    private var network: Network? = null

    private class Resp(val code: Int, val body: ByteArray)

    override fun start(listener: FrameSource.Listener) {
        this.listener = listener
        running = true
        thread = Thread({ loop() }, "ccapi").also { it.start() }
    }

    override fun stop() {
        running = false
        thread?.join(2500)
        thread = null
        Thread {
            try {
                http("POST", ep("shooting/liveview"), JSONObject().put("liveviewsize", "off").toString(), 1500)
            } catch (_: Exception) {
            }
        }.start()
    }

    override fun label(prop: CamProp, id: String): String = when (prop) {
        CamProp.APERTURE -> id.replace("f", "F")
        CamProp.KELVIN -> "${id}K"
        else -> id
    }

    override fun setProperty(prop: CamProp, id: String) {
        val name = SETTINGS[prop] ?: return
        commands.offer {
            val body = JSONObject()
            if (prop == CamProp.KELVIN) body.put("value", id.toIntOrNull() ?: 5600) else body.put("value", id)
            val r = http("PUT", ep("shooting/settings/$name"), body.toString())
            if (r.code in 200..299) {
                state.setCurrent(prop, id)
                listener?.onCamState(state.snapshot())
            }
        }
    }

    override fun setRecording(on: Boolean) {
        commands.offer {
            val body = JSONObject().put("action", if (on) "start" else "stop").toString()
            val r = http("POST", ep("shooting/control/recbutton"), body)
            if (r.code in 200..299) {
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
            } catch (e: Exception) {
                if (!running) break
                l.onStatus("Нет связи с $host: ${e.message ?: e.javaClass.simpleName}", false)
                sleepQuiet(1500)
            }
        }
    }

    private fun session(l: FrameSource.Listener) {
        network = findWifi()
        l.onStatus("Подключаюсь к $host…", false)
        discover()
        val lv = http(
            "POST", ep("shooting/liveview"),
            JSONObject().put("liveviewsize", "medium").put("cameradisplay", "on").toString(),
        )
        if (lv.code !in 200..299 && lv.code != 503) throw IOException("live view: HTTP ${lv.code}")
        refreshSettings()

        var lastSettings = SystemClock.uptimeMillis()
        var live = false
        while (running) {
            while (true) {
                val c = commands.poll() ?: break
                c()
            }
            val r = http("GET", ep("shooting/liveview/flip"))
            if (r.code == 200 && r.body.size > 200) {
                if (!live) {
                    live = true
                    l.onStatus("Live", true)
                }
                l.onJpeg(r.body, 0, r.body.size)
            } else {
                sleepQuiet(60)
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastSettings > 2000) {
                refreshSettings()
                lastSettings = now
            }
        }
    }

    /** Корень /ccapi отдаёт список всех эндпоинтов по версиям — берём самую свежую версию каждого. */
    private fun discover() {
        val r = http("GET", "http://$host:8080/ccapi")
        if (r.code != 200) throw IOException("CCAPI не отвечает (HTTP ${r.code}). Активирован ли CCAPI?")
        val json = JSONObject(String(r.body))
        endpoints.clear()
        for (ver in json.keys().asSequence().sorted()) {
            val arr = json.optJSONArray(ver) ?: continue
            for (i in 0 until arr.length()) {
                val path = arr.optJSONObject(i)?.optString("path") ?: continue
                val idx = path.indexOf("/ccapi/")
                if (idx < 0) continue
                val rest = path.substring(idx + 7)
                val slash = rest.indexOf('/')
                if (slash < 0) continue
                endpoints[rest.substring(slash + 1)] = path
            }
        }
    }

    private fun ep(suffix: String) = endpoints[suffix] ?: "http://$host:8080/ccapi/ver100/$suffix"

    private fun refreshSettings() {
        var changed = false
        for ((prop, name) in SETTINGS) {
            val r = try {
                http("GET", ep("shooting/settings/$name"), timeout = 2000)
            } catch (_: Exception) {
                continue
            }
            if (r.code != 200) continue
            val o = try {
                JSONObject(String(r.body))
            } catch (_: Exception) {
                continue
            }
            val v = o.opt("value")
            if (v != null && v != JSONObject.NULL) state.setCurrent(prop, v.toString())
            when (val ab = o.opt("ability")) {
                is JSONArray -> state.setOptions(prop, List(ab.length()) { ab.get(it).toString() })
                is JSONObject -> {
                    val min = ab.optInt("min", 2500)
                    val max = ab.optInt("max", 10000)
                    val inc = ab.optInt("step", 100).coerceAtLeast(1)
                    state.setOptions(prop, IntProgression.fromClosedRange(min, max, inc).map { it.toString() })
                }
            }
            changed = true
        }
        if (changed) listener?.onCamState(state.snapshot())
    }

    @Suppress("DEPRECATION")
    private fun findWifi(): Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun http(method: String, url: String, json: String? = null, timeout: Int = 4000): Resp {
        val u = URL(url)
        val c = ((network?.openConnection(u)) ?: u.openConnection()) as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.useCaches = false
        if (json != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(json.toByteArray()) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val body = stream?.use { it.readBytes() } ?: ByteArray(0)
        return Resp(code, body)
    }

    companion object {
        val SETTINGS = linkedMapOf(
            CamProp.ISO to "iso",
            CamProp.SHUTTER to "tv",
            CamProp.APERTURE to "av",
            CamProp.WB to "wb",
            CamProp.KELVIN to "colortemperature",
        )
    }
}
