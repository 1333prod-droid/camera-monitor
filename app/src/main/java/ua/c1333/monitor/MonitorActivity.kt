package ua.c1333.monitor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import ua.c1333.monitor.camera.CamProp
import ua.c1333.monitor.camera.CamSnapshot
import ua.c1333.monitor.camera.CanonPtpSource
import ua.c1333.monitor.camera.CcapiSource
import ua.c1333.monitor.camera.DemoSource
import ua.c1333.monitor.camera.FrameSource
import ua.c1333.monitor.render.CubeLut
import ua.c1333.monitor.render.FramePipeline
import ua.c1333.monitor.render.MonitorRenderer
import ua.c1333.monitor.render.ScopeData
import ua.c1333.monitor.ui.OverlayView
import ua.c1333.monitor.ui.Ui
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

class MonitorActivity : Activity(), FrameSource.Listener, FramePipeline.Callback {

    private lateinit var glView: GLSurfaceView
    private lateinit var overlay: OverlayView
    private lateinit var renderer: MonitorRenderer
    private lateinit var pipeline: FramePipeline
    private val pool = ConcurrentLinkedQueue<Bitmap>()
    private var source: FrameSource? = null

    private lateinit var topBar: LinearLayout
    private lateinit var leftRail: View
    private lateinit var rightRail: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var recText: TextView
    private lateinit var fpsText: TextView
    private lateinit var recButton: TextView
    private val propButtons = LinkedHashMap<CamProp, TextView>()
    private val toolButtons = HashMap<String, TextView>()

    private var cam = CamSnapshot(emptyMap(), false)
    private var recStart = 0L
    private var uiVisible = true
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateRecText()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Tools.load(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
        }
        renderer = MonitorRenderer(glView, pool)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        pipeline = FramePipeline(renderer, pool, this)

        setContentView(buildUi())
        source = createSource()
        statusText.text = source?.title ?: "Источник не найден"

        if (Tools.lutName.isNotEmpty()) selectLut(Tools.lutName, Tools.lutOn) else Tools.lutOn = false
        refreshTools()
    }

    private fun createSource(): FrameSource? = when (intent.getStringExtra(EXTRA_MODE)) {
        "usb" -> {
            val mgr = getSystemService(Context.USB_SERVICE) as UsbManager
            val name = intent.getStringExtra(EXTRA_DEVICE)
            val dev = mgr.deviceList[name] ?: mgr.deviceList.values.firstOrNull()
            if (dev != null) CanonPtpSource.usb(this, dev) else null
        }
        "eos" -> CanonPtpSource.wifi(this, intent.getStringExtra(EXTRA_HOST) ?: "")
        "wifi" -> CcapiSource(this, intent.getStringExtra(EXTRA_HOST) ?: "192.168.1.2")
        else -> DemoSource()
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        glView.onResume()
        pipeline.start()
        source?.start(this)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        source?.stop()
        pipeline.stop()
        glView.onPause()
        Tools.save(this)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Монитор уже открыт — второй экземпляр и второе подключение к камере не создаём.
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    // ---------- FrameSource.Listener ----------

    override fun onJpeg(data: ByteArray, offset: Int, length: Int) = pipeline.submit(data, offset, length)

    override fun onStatus(text: String, live: Boolean) {
        runOnUiThread {
            statusText.text = if (live) (source?.title ?: text) else text
            statusDot.background = Ui.rounded(this, if (live) Ui.GREEN else 0xFFFFA000.toInt(), 0, 5f)
        }
    }

    override fun onCamState(state: CamSnapshot) {
        runOnUiThread {
            val was = cam.recording
            cam = state
            if (state.recording && !was) recStart = SystemClock.elapsedRealtime()
            overlay.recording = state.recording
            updateProps()
            updateRecText()
        }
    }

    // ---------- FramePipeline.Callback ----------

    override fun onFrameSize(w: Int, h: Int) {
        runOnUiThread {
            overlay.frameW = w
            overlay.frameH = h
            overlay.invalidate()
        }
    }

    override fun onScopes(s: ScopeData) {
        runOnUiThread { overlay.setScopes(s) }
    }

    override fun onFps(fps: Float) {
        runOnUiThread { fpsText.text = "%.0f fps".format(fps) }
    }

    // ---------- UI ----------

    private fun buildUi(): View {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(glView, FrameLayout.LayoutParams(-1, -1))

        overlay = OverlayView(this).apply {
            insetLeft = Ui.dp(this@MonitorActivity, 78f)
            insetRight = Ui.dp(this@MonitorActivity, 78f)
            setOnClickListener { toggleUi() }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        // Верхняя панель.
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = Ui.dp(context, 10f)
            setPadding(Ui.dp(context, 86f), p, Ui.dp(context, 86f), p)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC000000.toInt(), 0x00000000),
            )
        }
        statusDot = View(this).apply { background = Ui.rounded(context, 0xFFFFA000.toInt(), 0, 5f) }
        topBar.addView(statusDot, LinearLayout.LayoutParams(Ui.dp(this, 10f), Ui.dp(this, 10f)))
        statusText = Ui.text(this, "", 13f, Color.WHITE, true).apply {
            maxLines = 2
            setPadding(Ui.dp(context, 8f), 0, Ui.dp(context, 12f), 0)
        }
        statusText.setOnClickListener { source?.retry() }
        topBar.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
        recText = Ui.text(this, "STBY", 14f, Color.WHITE, true).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(Ui.dp(context, 10f), Ui.dp(context, 4f), Ui.dp(context, 10f), Ui.dp(context, 4f))
            background = Ui.rounded(context, 0x66000000, 0x33FFFFFF, 8f)
        }
        topBar.addView(recText)
        fpsText = Ui.text(this, "", 12f, Ui.TEXT_DIM).apply { setPadding(Ui.dp(context, 10f), 0, Ui.dp(context, 6f), 0) }
        topBar.addView(fpsText)
        for (p in CamProp.values()) {
            val b = Ui.text(this, "—", 14f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                setPadding(Ui.dp(context, 10f), Ui.dp(context, 6f), Ui.dp(context, 10f), Ui.dp(context, 6f))
                background = Ui.ripple(context, 0x55000000, 0x33FFFFFF, 8f)
                isClickable = true
                setOnClickListener { showPropPicker(p) }
            }
            propButtons[p] = b
            topBar.addView(b, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = Ui.dp(this@MonitorActivity, 6f) })
        }
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Левая панель инструментов.
        val left = rail()
        addTool(left, "LUT", { onLutTap() }, { showLutMenu() })
        addTool(left, "ZEBRA", { Tools.zebra = !Tools.zebra; refreshTools() }, { showZebraSettings() })
        addTool(left, "FALSE", { Tools.falseColor = !Tools.falseColor; refreshTools() }, null)
        addTool(left, "PEAK", { Tools.peaking = !Tools.peaking; refreshTools() }, { showPeakSettings() })
        addTool(left, "MONO", { Tools.mono = !Tools.mono; refreshTools() }, null)
        leftRail = wrapRail(left)
        root.addView(leftRail, FrameLayout.LayoutParams(Ui.dp(this, 76f), -1, Gravity.START))

        // Правая панель.
        val right = rail()
        recButton = TextView(this).apply {
            text = "REC"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFB71C1C.toInt())
                setStroke(Ui.dp(context, 3f), Color.WHITE)
            }
            isClickable = true
            setOnClickListener { toggleRecord() }
        }
        right.addView(recButton, LinearLayout.LayoutParams(Ui.dp(this, 60f), Ui.dp(this, 60f)).apply {
            bottomMargin = Ui.dp(this@MonitorActivity, 8f)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        addTool(right, "HIST", { Tools.hist = !Tools.hist; refreshTools() }, null)
        addTool(right, "WAVE", { Tools.wave = !Tools.wave; refreshTools() }, null)
        addTool(right, "GRID", { Tools.grid = (Tools.grid + 1) % Tools.GRID_NAMES.size; refreshTools() }, null)
        addTool(right, "FRAME", { Tools.frame = (Tools.frame + 1) % Tools.FRAME_NAMES.size; refreshTools() }, null)
        addTool(right, "DESQ", { Tools.squeezeIdx = (Tools.squeezeIdx + 1) % Tools.SQUEEZE.size; refreshTools() }, null)
        addTool(right, "EXIT", { finish() }, null)
        rightRail = wrapRail(right)
        root.addView(rightRail, FrameLayout.LayoutParams(Ui.dp(this, 76f), -1, Gravity.END))

        return root
    }

    private fun rail() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val p = Ui.dp(context, 8f)
        setPadding(p, Ui.dp(context, 56f), p, p)
    }

    private fun wrapRail(content: LinearLayout): View = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        setBackgroundColor(0x66000000)
        addView(content)
    }

    private fun addTool(parent: LinearLayout, id: String, onTap: () -> Unit, onLong: (() -> Unit)?) {
        val b = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 11f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, Ui.dp(context, 7f), 0, Ui.dp(context, 7f))
            isClickable = true
            setOnClickListener { onTap() }
            if (onLong != null) {
                setOnLongClickListener {
                    onLong()
                    true
                }
            }
        }
        toolButtons[id] = b
        parent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MonitorActivity, 6f) })
    }

    private fun setTool(id: String, active: Boolean, sub: String) {
        val b = toolButtons[id] ?: return
        b.text = if (sub.isEmpty()) id else "$id\n$sub"
        b.background = if (active) {
            Ui.ripple(this, 0xCCB71C1C.toInt(), Ui.ACCENT, 10f)
        } else {
            Ui.ripple(this, 0xAA141416.toInt(), 0x33FFFFFF, 10f)
        }
    }

    private fun refreshTools() {
        val lutShort = when (Tools.lutName) {
            "" -> "нет"
            CubeLut.BUILTIN_CLOG3 -> "C-Log3"
            else -> Tools.lutName.removeSuffix(".cube").removeSuffix(".CUBE").take(8)
        }
        setTool("LUT", Tools.lutOn, lutShort)
        setTool("ZEBRA", Tools.zebra, "${(Tools.zebraLevel * 100).toInt()}%")
        setTool("FALSE", Tools.falseColor, "")
        setTool("PEAK", Tools.peaking, Tools.PEAK_NAMES[Tools.peakColor].take(4))
        setTool("MONO", Tools.mono, "")
        setTool("HIST", Tools.hist, "")
        setTool("WAVE", Tools.wave, "")
        setTool("GRID", Tools.grid > 0, Tools.GRID_NAMES[Tools.grid])
        setTool("FRAME", Tools.frame > 0, Tools.FRAME_NAMES[Tools.frame])
        setTool("DESQ", Tools.squeezeIdx > 0, String.format(java.util.Locale.US, "%.2f×", Tools.squeeze).replace(".00", ""))
        setTool("EXIT", false, "")
        renderer.refresh()
        overlay.invalidate()
    }

    private fun toggleUi() {
        uiVisible = !uiVisible
        val a = if (uiVisible) 1f else 0f
        for (v in listOf<View>(topBar, leftRail, rightRail)) {
            if (uiVisible) v.visibility = View.VISIBLE
            v.animate().alpha(a).setDuration(180).withEndAction {
                if (!uiVisible) v.visibility = View.INVISIBLE
            }.start()
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                )
        }
    }

    // ---------- Камера ----------

    private fun updateProps() {
        val src = source ?: return
        for ((p, b) in propButtons) {
            val v = cam.props[p]?.current
            val text = if (v == null) "—" else src.label(p, v)
            b.text = if (p == CamProp.ISO) "ISO $text" else text
        }
    }

    private fun updateRecText() {
        if (!::recText.isInitialized) return
        if (cam.recording) {
            val s = (SystemClock.elapsedRealtime() - recStart) / 1000
            val blink = (SystemClock.elapsedRealtime() / 500) % 2 == 0L
            recText.text = "%s REC %02d:%02d:%02d".format(if (blink) "●" else " ", s / 3600, (s / 60) % 60, s % 60)
            recText.setTextColor(0xFFFF5252.toInt())
            recButton.text = "STOP"
        } else {
            recText.text = "STBY"
            recText.setTextColor(Color.WHITE)
            recButton.text = "REC"
        }
    }

    private fun toggleRecord() {
        val src = source ?: return
        src.setRecording(!cam.recording)
    }

    private fun showPropPicker(p: CamProp) {
        val src = source ?: return
        var opts = cam.props[p]?.options.orEmpty()
        if (opts.isEmpty() && p == CamProp.KELVIN) opts = (2500..10000 step 100).map { it.toString() }
        if (opts.isEmpty()) {
            toast("Камера не прислала список значений. Проверь видеорежим и режим M.")
            return
        }
        val labels = opts.map { src.label(p, it) }.toTypedArray()
        val cur = opts.indexOf(cam.props[p]?.current)
        AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(p.title)
            .setSingleChoiceItems(labels, cur) { d, i ->
                src.setProperty(p, opts[i])
                d.dismiss()
            }
            .show()
    }

    // ---------- LUT ----------

    private fun lutDir() = File(filesDir, "luts").apply { mkdirs() }

    private fun onLutTap() {
        if (Tools.lutName.isEmpty() || Tools.cpuLut == null) {
            showLutMenu()
        } else {
            Tools.lutOn = !Tools.lutOn
            refreshTools()
        }
    }

    private fun showLutMenu() {
        val files = lutDir().listFiles { f -> f.name.endsWith(".cube", true) }?.sortedBy { it.name.lowercase() }.orEmpty()
        val items = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun mark(name: String) = if (Tools.lutOn && Tools.lutName == name) "✓  " else "     "

        items += (if (!Tools.lutOn) "✓  " else "     ") + "Без LUT"
        actions += {
            Tools.lutOn = false
            refreshTools()
        }
        items += mark(CubeLut.BUILTIN_CLOG3) + "C-Log3 → Rec.709 (встроенный)"
        actions += { selectLut(CubeLut.BUILTIN_CLOG3, true) }
        for (f in files) {
            items += mark(f.name) + f.nameWithoutExtension
            actions += { selectLut(f.name, true) }
        }
        items += "＋  Загрузить .cube…"
        actions += { pickLut() }
        items += (if (Tools.measureOnLut) "☑  " else "☐  ") + "Зебра/false color/скоупы — по LUT"
        actions += {
            Tools.measureOnLut = !Tools.measureOnLut
            refreshTools()
        }
        if (files.isNotEmpty()) {
            items += "🗑  Удалить LUT…"
            actions += { showDeleteLut(files) }
        }
        AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle("LUT")
            .setItems(items.toTypedArray()) { _, i -> actions[i]() }
            .show()
    }

    private fun showDeleteLut(files: List<File>) {
        AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle("Удалить LUT")
            .setItems(files.map { it.nameWithoutExtension }.toTypedArray()) { _, i ->
                val f = files[i]
                if (Tools.lutName == f.name) {
                    Tools.lutOn = false
                    Tools.lutName = ""
                    Tools.cpuLut = null
                    renderer.setLut(null)
                }
                f.delete()
                refreshTools()
            }
            .show()
    }

    private fun selectLut(name: String, enable: Boolean) {
        Thread {
            val lut = try {
                if (name == CubeLut.BUILTIN_CLOG3) {
                    CubeLut.clog3ToRec709()
                } else {
                    File(lutDir(), name).inputStream().use { CubeLut.parse(name, it) }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("LUT не загружен: ${e.message}") }
                null
            }
            runOnUiThread {
                if (lut != null) {
                    Tools.lutName = name
                    Tools.cpuLut = lut
                    Tools.lutOn = enable
                    renderer.setLut(lut)
                } else {
                    Tools.lutName = ""
                    Tools.cpuLut = null
                    Tools.lutOn = false
                    renderer.setLut(null)
                }
                refreshTools()
            }
        }.start()
    }

    private fun pickLut() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_LUT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_LUT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        importLut(uri)
    }

    private fun importLut(uri: Uri) {
        Thread {
            try {
                var name = "lut.cube"
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0) ?: name
                }
                name = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
                if (!name.endsWith(".cube", true)) name += ".cube"
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("файл не читается")
                CubeLut.parse(name, bytes.inputStream()) // проверка до сохранения
                File(lutDir(), name).writeBytes(bytes)
                runOnUiThread {
                    toast("LUT добавлен: ${name.removeSuffix(".cube")}")
                    selectLut(name, true)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Не удалось загрузить LUT: ${e.message}") }
            }
        }.start()
    }

    // ---------- Настройки инструментов ----------

    private fun showZebraSettings() {
        slider("Зебра: порог", 50, 100, (Tools.zebraLevel * 100).toInt(), { "$it%" }) {
            Tools.zebraLevel = it / 100f
            Tools.zebra = true
            refreshTools()
        }
    }

    private fun showPeakSettings() {
        val items = Tools.PEAK_NAMES.mapIndexed { i, n -> (if (i == Tools.peakColor) "✓  " else "     ") + n }.toMutableList()
        items += "Чувствительность…"
        AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle("Фокус-пикинг")
            .setItems(items.toTypedArray()) { _, i ->
                if (i < Tools.PEAK_NAMES.size) {
                    Tools.peakColor = i
                    Tools.peaking = true
                    refreshTools()
                } else {
                    slider("Чувствительность пикинга", 1, 10, Tools.peakSensitivity, { it.toString() }) {
                        Tools.peakSensitivity = it
                        Tools.peaking = true
                        refreshTools()
                    }
                }
            }
            .show()
    }

    private fun slider(title: String, min: Int, max: Int, value: Int, fmt: (Int) -> String, onChange: (Int) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dp(context, 20f)
            setPadding(p, p / 2, p, 0)
        }
        val tv = Ui.text(this, fmt(value), 22f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        val sb = SeekBar(this).apply {
            this.max = max - min
            progress = value - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    tv.text = fmt(p + min)
                    if (fromUser) onChange(p + min)
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        box.addView(tv)
        box.addView(sb, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MonitorActivity, 12f) })
        AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Готово", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_DEVICE = "device"
        const val EXTRA_HOST = "host"
        private const val REQ_LUT = 41
        private val DIALOG_THEME = android.R.style.Theme_DeviceDefault_Dialog_Alert
    }
}
