package ru.bmwdiag.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.bmwdiag.app.obd.BmwKwpReader
import ru.bmwdiag.app.obd.BmwModules
import ru.bmwdiag.app.obd.DtcDatabase
import ru.bmwdiag.app.obd.ElmConnection
import ru.bmwdiag.app.obd.NoResponseException
import ru.bmwdiag.app.obd.ObdReader
import ru.bmwdiag.app.obd.Pids

class MainActivity : AppCompatActivity() {

    private class MenuItem(
        val icon: String,
        val title: String,
        val subtitle: String,
        val needsConnection: Boolean = true,
        val action: () -> Unit,
    ) {
        var view: View? = null
    }

    // главное меню
    private lateinit var menuView: View
    private lateinit var carChip: TextView
    private lateinit var carTitle: TextView
    private lateinit var carInfo: TextView
    private lateinit var btnConnect: Button
    private val menuItems = mutableListOf<MenuItem>()

    // экран результата
    private lateinit var resultView: View
    private lateinit var panelTitle: TextView
    private lateinit var statusText: TextView
    private lateinit var resultText: TextView
    private lateinit var btnPanelAction: Button

    private var elm: ElmConnection? = null
    private var obd: ObdReader? = null
    private var vin: String? = null
    private var busy = false
    private var liveJob: Job? = null
    private var lastScan: List<BmwKwpReader.ModuleResult> = emptyList()
    private val consoleHistory = StringBuilder()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) chooseDevice() else carInfo.text = "Нет разрешения на Bluetooth"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        menuView = findViewById(R.id.menuView)
        carChip = findViewById(R.id.carChip)
        carTitle = findViewById(R.id.carTitle)
        carInfo = findViewById(R.id.carInfo)
        btnConnect = findViewById(R.id.btnConnect)
        resultView = findViewById(R.id.resultView)
        panelTitle = findViewById(R.id.panelTitle)
        statusText = findViewById(R.id.statusText)
        resultText = findViewById(R.id.resultText)
        btnPanelAction = findViewById(R.id.btnPanelAction)

        btnConnect.setOnClickListener { if (obd == null) requestBtAndChoose() else disconnect() }
        findViewById<View>(R.id.btnBack).setOnClickListener { closePanel() }
        findViewById<View>(R.id.btnShare).setOnClickListener { shareReport() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (resultView.visibility == View.VISIBLE) closePanel() else finish()
            }
        })

        buildMenu()
        updateUi()
    }

    override fun onDestroy() {
        liveJob?.cancel()
        elm?.close()
        super.onDestroy()
    }

    // ================= Меню =================

    private fun buildMenu() {
        val container = findViewById<LinearLayout>(R.id.sections)
        section(container, "Диагностика", listOf(
            MenuItem("!", "Ошибки двигателя", "Стандартные коды OBD-II с расшифровкой") { readObd() },
            MenuItem("B", "Коды BMW двигателя", "Память ошибок DME / DDE") { readBmwEngine() },
            MenuItem("▦", "Все блоки", "Поиск блоков и их ошибки") { scanAll() },
        ))
        section(container, "Данные", listOf(
            MenuItem("∿", "Живые данные", "Обороты, температуры, коррекции, наддув") { openLive() },
            MenuItem("◷", "Стоп-кадр", "Условия в момент записи ошибки") { freezeFrame() },
            MenuItem("✓", "Готовность систем", "Самопроверки OBD, лампа Check Engine") { readiness() },
            MenuItem("#", "VIN", "Идентификационный номер") { readVin() },
        ))
        section(container, "Сервис", listOf(
            MenuItem("✕", "Стереть ошибки двигателя", "OBD-II и память DME / DDE") { askClearEngine() },
            MenuItem("✕", "Стереть во всех блоках", "После поиска в «Все блоки»") { askClearAll() },
        ))
        section(container, "Инструменты", listOf(
            MenuItem(">", "Консоль", "Ручные команды адаптеру") { openConsole() },
            MenuItem("☰", "Журнал обмена", "Команды и ответы для отладки", needsConnection = false) {
                openPanel("Журнал обмена")
                resultText.text = elm?.log?.toString()?.ifBlank { null } ?: "Журнал пуст"
            },
        ))
    }

    private fun section(container: LinearLayout, title: String, items: List<MenuItem>) {
        val dp = resources.displayMetrics.density
        container.addView(TextView(this).apply {
            text = title.uppercase()
            setTextColor(ContextCompat.getColor(context, R.color.text2))
            textSize = 13f
            letterSpacing = 0.08f
            setPadding((8 * dp).toInt(), (24 * dp).toInt(), 0, (8 * dp).toInt())
        })
        val card = MaterialCardView(this).apply {
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.surface))
            radius = 20 * dp
            cardElevation = 0f
            strokeWidth = 0
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { i, item ->
            if (i > 0) list.addView(View(this).apply {
                setBackgroundColor(ContextCompat.getColor(context, R.color.divider))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = (70 * dp).toInt()
                }
            })
            val row = layoutInflater.inflate(R.layout.item_row, list, false)
            row.findViewById<TextView>(R.id.rowIcon).text = item.icon
            row.findViewById<TextView>(R.id.rowTitle).text = item.title
            row.findViewById<TextView>(R.id.rowSubtitle).text = item.subtitle
            row.setOnClickListener {
                if (item.needsConnection && obd == null) {
                    carInfo.text = "Сначала подключите адаптер"
                    return@setOnClickListener
                }
                item.action()
            }
            item.view = row
            menuItems += item
            list.addView(row)
        }
        card.addView(list)
        container.addView(card)
    }

    private fun updateUi() {
        val connected = obd != null
        menuItems.forEach { it.view?.alpha = if (!it.needsConnection || connected) 1f else 0.45f }
        btnConnect.isEnabled = !busy || connected
        btnConnect.text = if (connected) "Отключить" else "Подключить"
        if (connected) {
            val r = obd!!
            carChip.text = "● Подключено · ${if (r.isCan) "D-CAN" else "K-line"}"
            carChip.setTextColor(ContextCompat.getColor(this, R.color.ok))
            carTitle.text = vin?.let { "VIN $it" } ?: "BMW E-серии"
            carInfo.text = "${r.protocolName}\nАдаптер: ${r.adapterVersion}"
        } else {
            carChip.text = "● Не подключено"
            carChip.setTextColor(ContextCompat.getColor(this, R.color.text2))
            carTitle.text = "Автомобиль"
        }
    }

    // ================= Экран результата =================

    private fun openPanel(title: String) {
        panelTitle.text = title
        statusText.text = ""
        resultText.text = ""
        btnPanelAction.visibility = View.GONE
        resultView.visibility = View.VISIBLE
        menuView.visibility = View.GONE
    }

    private fun closePanel() {
        liveJob?.cancel()
        resultView.visibility = View.GONE
        menuView.visibility = View.VISIBLE
        updateUi()
    }

    private fun panelAction(text: String, action: () -> Unit) {
        btnPanelAction.text = text
        btnPanelAction.setOnClickListener { action() }
        btnPanelAction.visibility = View.VISIBLE
    }

    // ================= Bluetooth =================

    private fun requestBtAndChoose() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else chooseDevice()
    }

    @SuppressLint("MissingPermission")
    private fun chooseDevice() {
        if (busy) return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) { carInfo.text = "На устройстве нет Bluetooth"; return }
        if (!adapter.isEnabled) { carInfo.text = "Включите Bluetooth"; return }

        val devices = adapter.bondedDevices.toList().sortedByDescending { d ->
            val n = d.name ?: ""
            n.contains("OBD", true) || n.contains("ELM", true) || n.contains("LINK", true)
        }
        if (devices.isEmpty()) {
            carInfo.text = "Нет спаренных устройств. Спарьте ELM327 в настройках Bluetooth (PIN 1234 или 0000)."
            return
        }
        val names = devices.map { "${it.name ?: "Без имени"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Выберите адаптер")
            .setItems(names) { _, i -> connect(devices[i]) }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        if (busy) return
        busy = true
        btnConnect.isEnabled = false
        carChip.text = "● Подключение…"
        carChip.setTextColor(ContextCompat.getColor(this, R.color.warn))
        carInfo.text = "Связь с ${device.name}…"
        lifecycleScope.launch {
            try {
                elm?.close()
                val conn = ElmConnection(device)
                conn.connect()
                elm = conn
                carInfo.text = "Поиск протокола (до 20 с)…"
                val reader = ObdReader(conn)
                reader.init()
                obd = reader
                lastScan = emptyList()
                vin = try { reader.readVin() } catch (e: Exception) { null }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                elm?.close(); elm = null; obd = null
                carInfo.text = "Ошибка: ${e.message}"
            } finally {
                busy = false
                val err = obd == null
                val msg = carInfo.text
                updateUi()
                if (err) carInfo.text = msg
            }
        }
    }

    private fun disconnect() {
        liveJob?.cancel()
        elm?.close(); elm = null; obd = null; vin = null
        carInfo.text = "Адаптер отключён"
        updateUi()
    }

    // ================= OBD-II =================

    private fun readObd() = runTask("Ошибки двигателя", "Чтение кодов OBD-II…") {
        val reader = requireObd()
        val stored = reader.readDtcs("03")
        val pending = reader.readDtcs("07")
        setStatus("Сохранённых: ${stored.size} · ожидающих: ${pending.size}")
        buildString {
            append("СОХРАНЁННЫЕ (${stored.size})\n\n")
            if (stored.isEmpty()) append("Ошибок нет\n")
            stored.forEach { append("$it\n${DtcDatabase.describe(it)}\n\n") }
            append("\nОЖИДАЮЩИЕ (${pending.size})\n\n")
            if (pending.isEmpty()) append("Ошибок нет\n")
            pending.forEach { append("$it\n${DtcDatabase.describe(it)}\n\n") }
        }
    }

    private fun freezeFrame() = runTask("Стоп-кадр", "Чтение стоп-кадра…") {
        val r = requireObd().freezeFrame(); setStatus("Готово"); r
    }

    private fun readiness() = runTask("Готовность систем", "Чтение готовности…") {
        val r = requireObd().readiness(); setStatus("Готово"); r
    }

    private fun readVin() = runTask("VIN", "Чтение VIN…") {
        val reader = requireObd()
        var v = reader.readVin()
        var source = "OBD-II (09 02)"
        if (v == null) {
            setStatus("OBD не отдал VIN, пробую блок двигателя BMW…")
            v = try {
                withBmw { it.init(reader.isCan); it.readVin() }
            } catch (e: Exception) {
                if (elm?.isConnected != true) throw e
                null
            }
            source = "блок двигателя BMW (1A 90)"
        }
        vin = v ?: vin
        setStatus("Готово")
        if (v == null) "VIN прочитать не удалось.\nНа E-серии VIN также указан на стойке водителя и под лобовым стеклом."
        else "VIN\n$v\n\nИсточник: $source\nМодельный год (10-й символ): ${v[9]}\nЗаводской номер: ${v.takeLast(7)}"
    }

    // ================= Живые данные =================

    private fun openLive() {
        openPanel("Живые данные")
        startLive()
    }

    private fun startLive() {
        val reader = obd ?: return
        if (busy) return
        busy = true
        panelAction("■ Стоп") { liveJob?.cancel() }
        liveJob = lifecycleScope.launch {
            try {
                setStatus("Определение поддерживаемых параметров…")
                val supported = reader.supportedPids()
                val pids = Pids.all.filter { it.pid in supported }
                if (pids.isEmpty()) {
                    resultText.text = "ЭБУ не сообщил поддерживаемые параметры."
                    return@launch
                }
                var cycle = 0
                while (isActive) {
                    val t0 = System.currentTimeMillis()
                    val sb = StringBuilder()
                    for (p in pids) {
                        val d = reader.readPid(p.pid)
                        sb.append(if (d != null && d.size >= p.bytes) p.format(d) else "${p.name}: —").append('\n')
                    }
                    cycle++
                    resultText.text = sb
                    setStatus("${pids.size} параметров · обновление №$cycle · ${System.currentTimeMillis() - t0} мс")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                resultText.text = "Ошибка: ${e.message}"
            } finally {
                liveJob = null
                busy = false
                setStatus("Остановлено")
                panelAction("▶ Запустить") { startLive() }
            }
        }
    }

    // ================= BMW =================

    private fun readBmwEngine() = runTask("Коды BMW двигателя", "Чтение памяти ошибок DME / DDE…") {
        val reader = requireObd()
        withBmw { kwp ->
            try {
                kwp.init(reader.isCan)
                val faults = kwp.readFaults()
                setStatus("${faults.size} ошибок · ${kwp.bus} · ${kwp.protocolUsed}")
                buildString {
                    if (faults.isEmpty()) append("Ошибок нет\n")
                    faults.forEach { append("${it.code}\n${it.statusText}\n\n") }
                    append(BMW_HINT)
                }
            } catch (e: NoResponseException) {
                setStatus("Нет ответа")
                "Блок двигателя не ответил по протоколу BMW.\n" +
                    "Возможно, это DME на протоколе DS2 (MS43 и старше) — для него доступны только «Ошибки двигателя»."
            }
        }
    }

    private fun scanAll() = runTask("Все блоки", "Поиск блоков…") {
        val reader = requireObd()
        val result = withBmw { kwp -> kwp.scanAll(reader.isCan) { msg -> setStatus(msg) } }
        lastScan = result
        val withFaults = result.count { it.faults.isNotEmpty() }
        setStatus("Найдено блоков: ${result.size} · с ошибками: $withFaults")
        if (withFaults > 0) panelAction("Стереть ошибки во всех блоках") { askClearAll() }
        buildString {
            if (result.isEmpty()) append("Ни один блок не ответил.\n")
            for (m in result) {
                append("%s  [0x%02X]\n".format(BmwModules.name(m.address), m.address))
                if (m.faults.isEmpty()) append("  ✓ ошибок нет\n")
                m.faults.forEach { append("  ${it.code} · ${it.statusText}\n") }
                append('\n')
            }
            append("Названия блоков ориентировочные.\n")
            append(BMW_HINT)
        }
    }

    private fun askClearEngine() = confirm(
        "Стереть ошибки двигателя?",
        "Будут стёрты коды OBD-II и память ошибок блока двигателя BMW. Сбросится готовность мониторов. " +
            "Двигатель заглушён, зажигание включено."
    ) { clearEngine() }

    private fun clearEngine() = runTask("Стирание ошибок", "Стирание ошибок двигателя…") {
        val reader = requireObd()
        val obdOk = reader.clearDtcs()
        val bmwMsg = try {
            withBmw { kwp ->
                kwp.init(reader.isCan)
                if (kwp.clearFaults()) "✓ Память BMW двигателя стёрта" else "? Память BMW двигателя: не подтверждено"
            }
        } catch (e: Exception) {
            "— Память BMW двигателя недоступна (${e.message})"
        }
        setStatus("Готово")
        "${if (obdOk) "✓ OBD-II: ошибки стёрты" else "? OBD-II: блок не подтвердил"}\n$bmwMsg\n\n" +
            "Прочитайте ошибки снова, чтобы убедиться."
    }

    private fun askClearAll() {
        val targets = lastScan.filter { it.faults.isNotEmpty() }.map { it.address }
        if (lastScan.isEmpty()) {
            openPanel("Стереть во всех блоках")
            resultText.text = "Сначала выполните «Все блоки», чтобы найти блоки."
            return
        }
        if (targets.isEmpty()) {
            openPanel("Стереть во всех блоках")
            resultText.text = "В найденных блоках нет ошибок — стирать нечего."
            return
        }
        confirm(
            "Стереть ошибки в ${targets.size} блоках?",
            targets.joinToString("\n") { "0x%02X %s".format(it, BmwModules.name(it)) } +
                "\n\nЗажигание включено, двигатель заглушён. Если ошибка вызвана реальной неисправностью, она вернётся."
        ) { clearAll(targets) }
    }

    private fun clearAll(targets: List<Int>) = runTask("Стирание ошибок", "Стирание во всех блоках…") {
        val reader = requireObd()
        val res = withBmw { it.clearModules(reader.isCan, targets) }
        setStatus("Готово")
        buildString {
            res.forEach { (a, ok) ->
                append("${if (ok) "✓" else "?"} %s [0x%02X]: %s\n".format(BmwModules.name(a), a, if (ok) "стёрто" else "не подтверждено"))
            }
            append("\nЗапустите «Все блоки» ещё раз для проверки.")
        }
    }

    private suspend fun <T> withBmw(block: suspend (BmwKwpReader) -> T): T {
        val conn = elm ?: error("Нет подключения")
        val reader = requireObd()
        val kwp = BmwKwpReader(conn)
        try {
            return block(kwp)
        } finally {
            try { kwp.restoreObd(); reader.init() } catch (_: Exception) {}
        }
    }

    // ================= Консоль =================

    private fun openConsole() {
        val input = EditText(this).apply {
            hint = "например ATRV или 0100"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        AlertDialog.Builder(this)
            .setTitle("Консоль адаптера")
            .setMessage("Команда уходит адаптеру как есть. ATRV — напряжение АКБ, ATZ — сброс адаптера.")
            .setView(input)
            .setPositiveButton("Отправить") { _, _ ->
                val cmd = input.text.toString().trim().uppercase().replace(" ", "")
                if (cmd.isEmpty()) return@setPositiveButton
                if (isDangerous(cmd)) {
                    confirm(
                        "Опасная команда",
                        "«$cmd» похожа на команду записи, служебной процедуры, сброса блока или смены сессии. " +
                            "Неверная команда может повредить блок управления. Отправить на вашу ответственность?"
                    ) { sendConsole(cmd) }
                } else sendConsole(cmd)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun isDangerous(cmd: String): Boolean {
        if (cmd.startsWith("AT")) return false
        if (cmd in setOf("1081", "1001", "1003", "3E", "3E00")) return false
        return cmd.take(2) in setOf("10", "11", "14", "04", "27", "2E", "2F", "30", "31", "34", "35", "36", "37", "3B", "3D", "85")
    }

    private fun sendConsole(cmd: String) = runTask("Консоль", "Отправка $cmd…") {
        val conn = elm ?: error("Нет подключения")
        val r = conn.send(cmd, 10000)
        consoleHistory.append("> ").append(cmd).append('\n').append(r).append("\n\n")
        setStatus("Если адаптер «завис» в другом протоколе — переподключитесь")
        panelAction("Новая команда") { openConsole() }
        consoleHistory.toString()
    }

    // ================= Отчёт =================

    private fun shareReport() {
        val text = "BMW E Диагностика — ${panelTitle.text}\n${vin?.let { "VIN $it\n" } ?: ""}" +
            "${statusText.text}\n\n${resultText.text}"
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(intent, "Отправить отчёт"))
    }

    // ================= Вспомогательное =================

    private fun requireObd(): ObdReader = obd ?: error("Нет подключения к адаптеру")

    private fun confirm(title: String, msg: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("Да") { _, _ -> action() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun runTask(title: String, status: String, block: suspend () -> String) {
        if (busy) return
        busy = true
        openPanel(title)
        setStatus(status)
        resultText.text = "…"
        lifecycleScope.launch {
            try {
                resultText.text = block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Ошибка")
                resultText.text = "Ошибка: ${e.message}"
                if (elm?.isConnected != true) { elm = null; obd = null }
            } finally {
                busy = false
            }
        }
    }

    private fun setStatus(s: String) = runOnUiThread { statusText.text = s }

    companion object {
        private const val BMW_HINT =
            "\nКоды BMW (hex) зависят от блока и прошивки. Ищите описание по запросу " +
                "«<блок> <код>», например «MS45 2A87»."
    }
}
