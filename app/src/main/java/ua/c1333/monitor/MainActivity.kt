package ua.c1333.monitor

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import ua.c1333.monitor.ui.Ui

/** Стартовый экран «Camera browser»: поиск камеры по USB-C, подключение по Wi-Fi, демо. */
class MainActivity : Activity() {

    private lateinit var usbStatus: TextView
    private lateinit var usbDot: View
    private lateinit var ipField: EditText
    private lateinit var eosField: EditText
    private lateinit var eosStatus: TextView
    private var searching = false
    private var lastOpen = 0L
    private var resumedAt = 0L

    /** Нажатия сразу после возврата из монитора — это «хвост» нажатия на EXIT, их игнорируем. */
    private fun tooSoon() = android.os.SystemClock.elapsedRealtime() - resumedAt < 800
    private val usb by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val dev = deviceFrom(intent)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null) {
                        openUsb(dev)
                    } else {
                        toast("Доступ к камере не выдан")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED, UsbManager.ACTION_USB_DEVICE_DETACHED -> refreshUsb()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        val f = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, f)
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        resumedAt = android.os.SystemClock.elapsedRealtime()
        refreshUsb()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val dev = deviceFrom(i) ?: return
            if (usb.hasPermission(dev)) openUsb(dev) else requestUsb(dev)
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceFrom(i: Intent): UsbDevice? = i.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    private fun isCamera(d: UsbDevice): Boolean {
        if (d.vendorId == CANON_VENDOR) return true
        for (k in 0 until d.interfaceCount) {
            if (d.getInterface(k).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) return true
        }
        return false
    }

    private fun findCamera(): UsbDevice? = usb.deviceList.values.firstOrNull { isCamera(it) }

    private fun refreshUsb() {
        if (!::usbStatus.isInitialized) return
        val d = findCamera()
        if (d != null) {
            usbStatus.text = "Найдена: ${d.productName ?: "камера"}"
            usbStatus.setTextColor(Ui.GREEN)
            usbDot.background = Ui.rounded(this, Ui.GREEN, 0, 6f)
        } else {
            usbStatus.text = "Камера не подключена"
            usbStatus.setTextColor(Ui.TEXT_DIM)
            usbDot.background = Ui.rounded(this, 0xFF444448.toInt(), 0, 6f)
        }
    }

    private fun connectUsb() {
        if (tooSoon()) return
        val d = findCamera()
        if (d == null) {
            toast("Камера не найдена. Проверь кабель (с передачей данных) и режим USB на камере.")
            return
        }
        if (usb.hasPermission(d)) openUsb(d) else requestUsb(d)
    }

    private fun requestUsb(d: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags)
        usb.requestPermission(d, pi)
    }

    private fun openUsb(d: UsbDevice) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastOpen < 3000) return
        lastOpen = now
        startActivity(
            Intent(this, MonitorActivity::class.java)
                .putExtra(MonitorActivity.EXTRA_MODE, "usb")
                .putExtra(MonitorActivity.EXTRA_DEVICE, d.deviceName),
        )
    }

    private fun openEos() {
        if (tooSoon()) return
        val ip = eosField.text.toString().trim()
        if (ip.isEmpty()) {
            toast("Нажми «Найти камеру» или введи её IP")
            return
        }
        getSharedPreferences("main", MODE_PRIVATE).edit().putString("eos_ip", ip).apply()
        startActivity(
            Intent(this, MonitorActivity::class.java)
                .putExtra(MonitorActivity.EXTRA_MODE, "eos")
                .putExtra(MonitorActivity.EXTRA_HOST, ip),
        )
    }

    private fun findEos() {
        if (searching) return
        searching = true
        eosStatus.text = "Ищу камеру в сети…"
        eosStatus.setTextColor(Ui.TEXT_DIM)
        Thread {
            val found = try {
                ua.c1333.monitor.camera.EosNet.discover(this)
            } catch (_: Exception) {
                emptyList()
            }
            val gw = ua.c1333.monitor.camera.EosNet.gateway(this)
            runOnUiThread {
                searching = false
                when {
                    found.isNotEmpty() -> {
                        val f = found.first()
                        eosField.setText(f.host)
                        eosStatus.text = "Найдена: ${f.name} (${f.host})"
                        eosStatus.setTextColor(Ui.GREEN)
                    }
                    gw != null -> {
                        eosField.setText(gw)
                        eosStatus.text = "Камера не ответила на поиск. Подставил IP точки доступа ($gw) — " +
                            "если телефон подключён к Wi-Fi камеры, это и есть камера. Жми «Подключить»."
                        eosStatus.setTextColor(0xFFFFA000.toInt())
                    }
                    else -> {
                        eosStatus.text = "Телефон не подключён к Wi-Fi. Подключись к сети камеры (SSID на её экране)."
                        eosStatus.setTextColor(0xFFFF5252.toInt())
                    }
                }
            }
        }.start()
    }

    private fun openWifi() {
        if (tooSoon()) return
        val ip = ipField.text.toString().trim()
        if (ip.isEmpty()) {
            toast("Введи IP камеры")
            return
        }
        getSharedPreferences("main", MODE_PRIVATE).edit().putString("ip", ip).apply()
        startActivity(
            Intent(this, MonitorActivity::class.java)
                .putExtra(MonitorActivity.EXTRA_MODE, "wifi")
                .putExtra(MonitorActivity.EXTRA_HOST, ip),
        )
    }

    private fun openDemo() {
        if (tooSoon()) return
        startActivity(Intent(this, MonitorActivity::class.java).putExtra(MonitorActivity.EXTRA_MODE, "demo"))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun buildUi(): View {
        val ctx = this
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dp(ctx, 20f)
            setPadding(p, Ui.dp(ctx, 28f), p, p)
        }

        // Заголовок.
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(View(ctx).apply { background = Ui.rounded(ctx, Ui.ACCENT, 0, 2f) }, LinearLayout.LayoutParams(Ui.dp(ctx, 5f), Ui.dp(ctx, 34f)))
        head.addView(
            Ui.text(ctx, "Camera browser", 30f, Color.WHITE, true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Ui.dp(ctx, 14f) },
        )
        head.addView(Ui.text(ctx, "1333\nMONITOR", 11f, Ui.ACCENT, true).apply { gravity = Gravity.END })
        col.addView(head)

        // Инфо.
        val info = Ui.card(ctx)
        info.addView(Ui.text(ctx, "Canon EOS R6 Mark II", 17f, Color.WHITE, true))
        info.addView(
            Ui.text(
                ctx,
                "Накамерный монитор: LUT, зебра, false color, фокус-пикинг, гистограмма, вейвформ, рамки 9:16 и управление камерой.",
                14f, Ui.TEXT_DIM,
            ).apply { setPadding(0, Ui.dp(ctx, 6f), 0, 0) },
        )
        col.addView(info, Ui.lp(ctx, 20f))

        // Wi-Fi EOS Utility — без регистрации.
        val eos = Ui.card(ctx)
        eos.addView(Ui.text(ctx, "WI-FI · EOS UTILITY · БЕЗ РЕГИСТРАЦИИ", 13f, Ui.GREEN, true).apply { letterSpacing = 0.1f })
        eosStatus = Ui.text(ctx, "Камера: «Подключение к EOS Utility». Телефон: подключись к Wi-Fi камеры.", 14f, Ui.TEXT_DIM).apply {
            setPadding(0, Ui.dp(ctx, 8f), 0, 0)
        }
        eos.addView(eosStatus)
        eosField = EditText(ctx).apply {
            hint = "IP камеры"
            setHintTextColor(0xFF606066.toInt())
            setTextColor(Color.WHITE)
            textSize = 17f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(getSharedPreferences("main", MODE_PRIVATE).getString("eos_ip", ""))
            background = Ui.rounded(ctx, 0xFF0E0E10.toInt(), 0x33FFFFFF, 14f)
            val p = Ui.dp(ctx, 14f)
            setPadding(p, p, p, p)
        }
        eos.addView(eosField, Ui.lp(ctx, 10f))
        val eosButtons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        eosButtons.addView(
            Ui.bigButton(ctx, "НАЙТИ КАМЕРУ", Color.WHITE) { findEos() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = Ui.dp(ctx, 6f) },
        )
        eosButtons.addView(
            Ui.bigButton(ctx, "ПОДКЛЮЧИТЬ", Ui.GREEN) { openEos() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Ui.dp(ctx, 6f) },
        )
        eos.addView(eosButtons, Ui.lp(ctx, 2f))
        eos.addView(
            Ui.text(ctx, "Сбросить сопряжение с камерой", 13f, Ui.TEXT_DIM).apply {
                setPadding(0, Ui.dp(ctx, 14f), 0, 0)
                isClickable = true
                setOnClickListener {
                    ua.c1333.monitor.camera.EosNet.resetGuid(ctx)
                    toast("Сопряжение сброшено. На камере удали старое устройство и добавь заново.")
                }
            },
        )
        col.addView(eos, Ui.lp(ctx))

        // USB-C.
        val usbCard = Ui.card(ctx)
        usbCard.addView(Ui.text(ctx, "USB-C", 13f, Ui.TEXT_DIM, true).apply { letterSpacing = 0.12f })
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(ctx, 10f), 0, Ui.dp(ctx, 14f))
        }
        usbDot = View(ctx)
        row.addView(usbDot, LinearLayout.LayoutParams(Ui.dp(ctx, 12f), Ui.dp(ctx, 12f)))
        usbStatus = Ui.text(ctx, "Поиск…", 16f, Ui.TEXT_DIM)
        row.addView(usbStatus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Ui.dp(ctx, 10f) })
        usbCard.addView(row)
        usbCard.addView(Ui.bigButton(ctx, "ПОДКЛЮЧИТЬ ПО USB-C", Ui.GREEN) { connectUsb() })
        col.addView(usbCard, Ui.lp(ctx))

        // Wi-Fi.
        val wifi = Ui.card(ctx)
        wifi.addView(Ui.text(ctx, "WI-FI · CANON CCAPI (НУЖНА АКТИВАЦИЯ)", 13f, Ui.TEXT_DIM, true).apply { letterSpacing = 0.12f })
        ipField = EditText(ctx).apply {
            hint = "IP камеры, например 192.168.1.20"
            setHintTextColor(0xFF606066.toInt())
            setTextColor(Color.WHITE)
            textSize = 17f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(getSharedPreferences("main", MODE_PRIVATE).getString("ip", ""))
            background = Ui.rounded(ctx, 0xFF0E0E10.toInt(), 0x33FFFFFF, 14f)
            val p = Ui.dp(ctx, 14f)
            setPadding(p, p, p, p)
        }
        wifi.addView(ipField, Ui.lp(ctx, 10f))
        wifi.addView(Ui.bigButton(ctx, "ПОДКЛЮЧИТЬ ПО WI-FI", Color.WHITE) { openWifi() }, Ui.lp(ctx, 12f))
        col.addView(wifi, Ui.lp(ctx))

        col.addView(Ui.bigButton(ctx, "ДЕМО-РЕЖИМ (БЕЗ КАМЕРЫ)", Ui.ACCENT) { openDemo() }, Ui.lp(ctx, 16f))

        // Помощь.
        val help = Ui.card(ctx)
        help.addView(Ui.text(ctx, "Настройка камеры", 17f, Color.WHITE, true))
        help.addView(
            Ui.text(
                ctx,
                "Wi-Fi · EOS Utility (рекомендую, без регистрации):\n" +
                    "1. Камера: меню сети → «Функции связи» → «Подключение к EOS Utility» → OK → «Добавить устройство». " +
                    "Камера покажет имя Wi-Fi сети (SSID) и пароль.\n" +
                    "2. Телефон: подключись к этой сети. Android скажет «нет интернета» — оставайся подключённым.\n" +
                    "3. Здесь: «Найти камеру» → «Подключить». Камера спросит подтверждение — нажми OK (только в первый раз).\n" +
                    "4. Видеорежим и режим M — тогда работают ISO, выдержка и диафрагма.\n\n" +
                    "USB-C:\n" +
                    "1. Меню настроек (жёлтый ключ) → «Выбор типа USB-подключения» → импорт фото / дистанционное управление. " +
                    "НЕ «Видеозвонки/стриминг»: в этом режиме камера не пишет на карту.\n" +
                    "2. Переключи камеру в видеорежим, режим M — тогда работают ISO, выдержка и диафрагма.\n" +
                    "3. Кабель USB-C ↔ USB-C с передачей данных. На вопрос Android «Открыть 1333 Monitor?» — «Всегда».\n\n" +
                    "Wi-Fi · CCAPI:\n" +
                    "1. Один раз активируй Canon CCAPI на камере (бесплатно, через Canon Developer).\n" +
                    "2. Камера и телефон в одной сети. IP камеры — в сетевом меню камеры.\n\n" +
                    "LUT: загрузи свой .cube (например, официальный Canon C-Log3 → BT.709) или используй встроенный.",
                13.5f, Ui.TEXT_DIM,
            ).apply {
                setPadding(0, Ui.dp(ctx, 8f), 0, 0)
                setLineSpacing(0f, 1.15f)
            },
        )
        col.addView(help, Ui.lp(ctx, 16f))

        return ScrollView(ctx).apply {
            setBackgroundColor(Ui.BG)
            isFillViewport = true
            addView(col)
        }
    }

    companion object {
        const val ACTION_USB_PERMISSION = "ua.c1333.monitor.USB_PERMISSION"
        const val CANON_VENDOR = 0x04A9
    }
}
