package ru.bmwdiag.app.obd

import kotlinx.coroutines.delay
import java.io.IOException

/**
 * Стандартная диагностика OBD-II двигателя: коды (03/07/04), живые данные (01),
 * стоп-кадр (02), готовность мониторов (01 PID 01), VIN (09 02).
 */
class ObdReader(private val elm: ElmConnection) {

    var adapterVersion = ""; private set
    var protocolName = ""; private set
    var protocolNumber = 0; private set
    val isCan: Boolean get() = protocolNumber in 6..9

    suspend fun init() {
        elm.send("ATZ", 4000)
        delay(800)
        adapterVersion = elm.send("ATI")
        for (c in listOf("ATE0", "ATL0", "ATS1", "ATH0", "ATAT1", "ATSP0")) elm.send(c)

        val r = elm.send("0100", 20000)
        if (ElmConnection.isError(r)) {
            throw IOException("ЭБУ двигателя не ответил: $r\nВключите зажигание (2-е положение ключа).")
        }
        protocolName = elm.send("ATDP").removePrefix("AUTO,").trim()
        protocolNumber = elm.send("ATDPN").trim().lastOrNull()?.digitToIntOrNull(16) ?: 0
        // На CAN обращаемся только к ЭБУ двигателя (7E0 -> 7E8), чтобы не смешивать ответы АКПП
        if (isCan) elm.send("ATSH7E0")
    }

    // ---------------- Коды ошибок ----------------

    suspend fun readDtcs(mode: String): List<String> {
        val raw = elm.send(mode, 10000)
        if (raw.uppercase().contains("NO DATA")) return emptyList()
        if (ElmConnection.isError(raw)) throw IOException("Ошибка чтения: $raw")
        return parseDtcResponse(raw, mode, isCan)
    }

    suspend fun clearDtcs(): Boolean = elm.send("04", 10000).replace(" ", "").contains("44")

    // ---------------- Живые данные ----------------

    /** Данные PID режима 01 (без байтов 41 PID) или null. */
    suspend fun readPid(pid: Int): List<Int>? = modeData("01", pid, "")

    suspend fun supportedPids(): Set<Int> {
        val set = mutableSetOf<Int>()
        var base = 0
        while (base <= 0x40) {
            val b = readPid(base) ?: break
            if (b.size < 4) break
            for (i in 0 until 32) {
                if ((b[i / 8] shr (7 - i % 8)) and 1 == 1) set += base + i + 1
            }
            if (!set.contains(base + 0x20)) break
            base += 0x20
        }
        return set
    }

    private suspend fun modeData(mode: String, pid: Int, extra: String): List<Int>? {
        val raw = elm.send("%s%02X%s".format(mode, pid, extra), 3000)
        if (ElmConnection.isError(raw)) return null
        val sid = mode.toInt(16) + 0x40
        for (line in raw.lines()) {
            val b = ElmConnection.hexBytes(line.trim().replace(Regex("^[0-9A-Fa-f]:"), ""))
            if (b.size >= 2 && b[0] == sid && b[1] == pid) return b.drop(2 + extra.length / 2)
        }
        return null
    }

    // ---------------- Стоп-кадр ----------------

    suspend fun freezeFrame(): String {
        val dtc = modeData("02", 0x02, "00")
        if (dtc == null || dtc.size < 2 || (dtc[0] == 0 && dtc[1] == 0)) {
            return "Стоп-кадр отсутствует (нет сохранённых ошибок или ЭБУ не поддерживает режим 02)."
        }
        val code = decodeDtc(dtc[0], dtc[1])
        val sb = StringBuilder("Стоп-кадр записан по ошибке:\n$code — ${DtcDatabase.describe(code)}\n\n")
        for (p in Pids.all) {
            val d = modeData("02", p.pid, "00") ?: continue
            if (d.size >= p.bytes) sb.append(p.format(d)).append('\n')
        }
        return sb.toString()
    }

    // ---------------- Готовность мониторов ----------------

    suspend fun readiness(): String {
        val b = readPid(0x01) ?: return "ЭБУ не сообщил статус готовности."
        if (b.size < 4) return "Неполный ответ: $b"
        val (a, bb, c, d) = b
        val diesel = bb and 0x08 != 0
        val sb = StringBuilder()
        sb.append("Лампа Check Engine: ${if (a and 0x80 != 0) "ГОРИТ" else "не горит"}\n")
        sb.append("Количество кодов ошибок: ${a and 0x7F}\n")
        sb.append("Тип двигателя: ${if (diesel) "дизель" else "бензин"}\n\n")
        sb.append("Мониторы (✔ готов / ✘ не завершён):\n")

        fun line(name: String, done: Boolean) = sb.append("${if (done) "✔" else "✘"} $name\n")

        listOf("Пропуски зажигания", "Топливная система", "Компоненты").forEachIndexed { i, n ->
            if ((bb shr i) and 1 == 1) line(n, (bb shr (i + 4)) and 1 == 0)
        }
        val names: Array<String?> = if (diesel) arrayOf(
            "Катализатор NMHC", "Нейтрализатор NOx", null, "Давление наддува",
            null, "Датчик выхлопных газов", "Сажевый фильтр (DPF)", "EGR / VVT"
        ) else arrayOf(
            "Катализатор", "Подогрев катализатора", "Система EVAP", "Вторичный воздух",
            "Кондиционер", "Лямбда-зонды", "Подогрев лямбда-зондов", "EGR / VVT"
        )
        for (i in 0..7) {
            val n = names[i] ?: continue
            if ((c shr i) and 1 == 1) line(n, (d shr i) and 1 == 0)
        }
        sb.append("\nПосле стирания ошибок мониторы сбрасываются и готовятся заново за 1–3 поездки.")
        return sb.toString()
    }

    // ---------------- VIN ----------------

    suspend fun readVin(): String? {
        val raw = elm.send("0902", 5000)
        if (ElmConnection.isError(raw)) return null
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .filterNot { it.matches(Regex("^[0-9A-Fa-f]{3}$")) }
        val data = mutableListOf<Int>()
        if (lines.any { it.matches(Regex("^[0-9A-Fa-f]:.*")) }) {
            val b = ElmConnection.hexBytes(lines.joinToString("") { it.replace(Regex("^[0-9A-Fa-f]:"), "") })
            val i = b.indexOf(0x49)
            if (i >= 0 && i + 3 <= b.size) data += b.drop(i + 3)
        } else {
            for (l in lines) {
                val b = ElmConnection.hexBytes(l)
                if (b.size > 3 && b[0] == 0x49 && b[1] == 0x02) data += b.drop(3)
            }
        }
        return asciiVin(data)
    }

    companion object {
        fun asciiVin(bytes: List<Int>): String? {
            val s = bytes.map { it.toChar() }.filter { it in '0'..'9' || it in 'A'..'Z' }.joinToString("")
            return if (s.length >= 17) s.takeLast(17) else null
        }

        fun parseDtcResponse(raw: String, mode: String, isCan: Boolean): List<String> {
            val sid = mode.toInt(16) + 0x40
            val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val result = LinkedHashSet<String>()

            if (isCan) {
                val multiFrame = lines.any { it.matches(Regex("^[0-9A-Fa-f]:.*")) }
                val segments: List<List<Int>> = if (multiFrame) {
                    val joined = lines
                        .filterNot { it.matches(Regex("^[0-9A-Fa-f]{3}$")) }
                        .joinToString("") { it.replace(Regex("^[0-9A-Fa-f]:"), "") }
                    listOf(ElmConnection.hexBytes(joined))
                } else {
                    lines.map { ElmConnection.hexBytes(it) }
                }
                for (b in segments) {
                    val i = b.indexOf(sid)
                    if (i < 0 || i + 1 >= b.size) continue
                    val count = b[i + 1]
                    var p = i + 2
                    repeat(count) {
                        if (p + 1 < b.size) { addCode(result, b[p], b[p + 1]); p += 2 }
                    }
                }
            } else {
                for (line in lines) {
                    val b = ElmConnection.hexBytes(line)
                    if (b.isEmpty() || b[0] != sid) continue
                    var p = 1
                    while (p + 1 < b.size) { addCode(result, b[p], b[p + 1]); p += 2 }
                }
            }
            return result.toList()
        }

        private fun addCode(set: MutableSet<String>, a: Int, b: Int) {
            if (a == 0 && b == 0) return
            set.add(decodeDtc(a, b))
        }

        fun decodeDtc(a: Int, b: Int): String {
            val type = "PCBU"[(a shr 6) and 0x3]
            val d1 = (a shr 4) and 0x3
            return "%c%d%X%02X".format(type, d1, a and 0xF, b)
        }
    }
}
