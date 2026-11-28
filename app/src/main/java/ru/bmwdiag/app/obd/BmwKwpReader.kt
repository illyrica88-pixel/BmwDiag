package ru.bmwdiag.app.obd

import java.io.IOException

/** Блок не ответил вообще (нет такого блока на шине). */
class NoResponseException(msg: String) : IOException(msg)

/** Ориентировочные названия блоков BMW E-серии по диагностическому адресу. */
object BmwModules {
    private val names = mapOf(
        0x00 to "Шлюз / JBE",
        0x01 to "Подушки безопасности (ACSM/MRS)",
        0x12 to "Двигатель (DME/DDE)",
        0x13 to "Двигатель, 2-й блок",
        0x18 to "АКПП (EGS)",
        0x29 to "ABS / DSC",
        0x40 to "CAS (иммобилайзер, ключи)",
        0x60 to "Приборная панель (KOMBI)",
        0x64 to "Парктроник (PDC)",
        0x78 to "Климат (IHKA)",
    )

    fun name(addr: Int): String = names[addr] ?: "Блок 0x%02X".format(addr)

    /** На K-line полный перебор слишком долгий — опрашиваем типичные адреса. */
    val klineCandidates = listOf(
        0x00, 0x01, 0x12, 0x13, 0x18, 0x29, 0x40, 0x44, 0x56, 0x60,
        0x63, 0x64, 0x65, 0x6D, 0x70, 0x72, 0x78
    )
}

/**
 * ЭКСПЕРИМЕНТАЛЬНО: чтение/стирание памяти ошибок блоков BMW через ELM327.
 *  - K-line: KWP2000 (ISO 14230), заголовок 81 <адрес> F1.
 *  - D-CAN: CAN 500 кбит, ID 6F1, расширенный адрес = адрес блока, ответ от 6xx.
 *    Сначала KWP2000 (сервис 18), при отказе — UDS (сервис 19).
 * Используются только сервисы чтения (18/19/1A) и стирания ошибок (14). Никакой записи.
 */
class BmwKwpReader(private val elm: ElmConnection) {

    data class BmwFault(val code: String, val status: Int, val uds: Boolean) {
        val statusText: String
            get() = if (uds) {
                val parts = mutableListOf<String>()
                if (status and 0x01 != 0) parts += "активна сейчас"
                if (status and 0x08 != 0) parts += "подтверждена"
                if (status and 0x04 != 0) parts += "ожидающая"
                if (status and 0x80 != 0) parts += "лампа"
                "статус %02X: %s".format(status, parts.ifEmpty { listOf("сохранена") }.joinToString(", "))
            } else {
                val storage = when ((status shr 5) and 0x3) {
                    0 -> "нет"
                    1 -> "сейчас отсутствует (сохранена)"
                    2 -> "формируется"
                    else -> "присутствует сейчас"
                }
                val lamp = if (status and 0x80 != 0) ", лампа" else ""
                "статус %02X: %s%s".format(status, storage, lamp)
            }
    }

    data class ModuleResult(val address: Int, val faults: List<BmwFault>, val note: String)

    enum class Bus { KLINE, DCAN }

    var bus: Bus = Bus.KLINE; private set
    var protocolUsed = "KWP2000"; private set

    suspend fun setupBus(useCan: Boolean) {
        if (useCan) {
            bus = Bus.DCAN
            for (c in listOf("ATSP6", "ATH0", "ATCAF1", "ATSH6F1")) elm.send(c)
            val r = elm.send("ATCEA12")
            if (r.contains("?")) throw IOException(
                "Адаптер не поддерживает ATCEA (расширенную адресацию CAN), без неё блоки BMW на D-CAN " +
                    "не читаются. Нужен ELM327 v1.4b+ оригинал или совместимый (vLinker, OBDLink)."
            )
        } else {
            bus = Bus.KLINE
            for (c in listOf("ATSP5", "ATH0")) elm.send(c)
        }
    }

    suspend fun selectModule(addr: Int) {
        val a = "%02X".format(addr)
        if (bus == Bus.DCAN) {
            elm.send("ATCEA$a")
            elm.send("ATCRA6$a")
        } else {
            elm.send("ATSH81${a}F1")
            elm.send("ATWM81${a}F13E")
            val r = elm.send("ATFI", 8000)
            if (ElmConnection.isError(r)) throw NoResponseException("Блок 0x$a не ответил на инициализацию K-line")
        }
    }

    suspend fun init(useCan: Boolean, addr: Int = 0x12) {
        setupBus(useCan)
        selectModule(addr)
    }

    suspend fun readFaults(withSession: Boolean = true): List<BmwFault> {
        if (withSession) elm.send("1081", 3000)
        val raw = elm.send("1802FFFF", 8000)
        val b = bytesOf(raw)
        if (b.isNotEmpty() && b[0] == 0x58) {
            protocolUsed = "KWP2000"
            return parseKwp(b, raw)
        }
        if (bus == Bus.DCAN) return readUds(kwpAnswered = b.isNotEmpty(), withSession = withSession)
        if (b.isEmpty()) throw NoResponseException("Блок не ответил: $raw")
        throw IOException("Блок отклонил запрос: $raw")
    }

    private suspend fun readUds(kwpAnswered: Boolean, withSession: Boolean): List<BmwFault> {
        if (withSession) elm.send("1001", 3000)
        val raw = elm.send("1902FF", 8000)
        val b = bytesOf(raw)
        if (b.isEmpty()) {
            if (kwpAnswered) throw IOException("Блок отклонил запросы KWP2000 и UDS")
            throw NoResponseException("Блок не ответил")
        }
        if (b[0] != 0x59) throw IOException("Блок отклонил запрос: $raw")
        protocolUsed = "UDS"
        val list = mutableListOf<BmwFault>()
        var p = 3 // 59 02 <маска>
        while (p + 3 < b.size) {
            list += BmwFault("%02X%02X%02X".format(b[p], b[p + 1], b[p + 2]), b[p + 3], uds = true)
            p += 4
        }
        return list
    }

    private fun parseKwp(b: List<Int>, raw: String): List<BmwFault> {
        if (b.size < 2) throw IOException("Непонятный ответ блока: $raw")
        val count = b[1]
        val list = mutableListOf<BmwFault>()
        var p = 2
        repeat(count) {
            if (p + 2 < b.size) {
                list += BmwFault("%02X%02X".format(b[p], b[p + 1]), b[p + 2], uds = false)
                p += 3
            }
        }
        return list
    }

    suspend fun clearFaults(): Boolean {
        val r = elm.send("14FFFF", 10000).replace(" ", "")
        if (r.contains("54")) return true
        if (bus == Bus.DCAN) {
            elm.send("1001", 3000)
            return elm.send("14FFFFFF", 10000).replace(" ", "").contains("54")
        }
        return false
    }

    /** VIN из блока по KWP2000 (readEcuIdentification 1A 90). */
    suspend fun readVin(): String? {
        val b = bytesOf(elm.send("1A90", 5000))
        if (b.size < 3 || b[0] != 0x5A) return null
        return ObdReader.asciiVin(b.drop(2))
    }

    /** Опрос всех блоков. onProgress вызывается перед каждым адресом. */
    suspend fun scanAll(useCan: Boolean, onProgress: (String) -> Unit): List<ModuleResult> {
        setupBus(useCan)
        val addrs = if (useCan) (0x00..0x7F).toList() else BmwModules.klineCandidates
        val found = mutableListOf<ModuleResult>()
        for (a in addrs) {
            onProgress("Опрос блока 0x%02X из %d адресов (найдено: %d)".format(a, addrs.size, found.size))
            try {
                selectModule(a)
                val f = readFaults(withSession = false)
                found += ModuleResult(a, f, protocolUsed)
            } catch (e: NoResponseException) {
                // блока нет
            } catch (e: IOException) {
                if (!elm.isConnected) throw e
                found += ModuleResult(a, emptyList(), "ошибка: ${e.message}")
            }
        }
        return found
    }

    suspend fun clearModules(useCan: Boolean, addrs: List<Int>): List<Pair<Int, Boolean>> {
        setupBus(useCan)
        return addrs.map { a ->
            val ok = try { selectModule(a); clearFaults() } catch (e: IOException) {
                if (!elm.isConnected) throw e
                false
            }
            a to ok
        }
    }

    suspend fun restoreObd() {
        for (c in listOf("ATD", "ATE0", "ATL0", "ATS1", "ATH0", "ATAT1", "ATSP0")) elm.send(c)
    }

    private fun bytesOf(raw: String): List<Int> {
        val joined = raw.lines()
            .map { it.trim().replace(" ", "") }
            .filter { it.isNotEmpty() }
            .filterNot { it.matches(Regex("^[0-9A-Fa-f]{3}$")) }
            .map { it.replace(Regex("^[0-9A-Fa-f]:"), "") }
            .filterNot { it.matches(Regex("^7F[0-9A-Fa-f]{2}78$")) } // «ответ позже» (response pending)
            .joinToString("")
        return ElmConnection.hexBytes(joined)
    }
}
