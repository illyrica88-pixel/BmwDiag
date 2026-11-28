package ru.bmwdiag.app.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Низкоуровневое соединение с адаптером ELM327 по Bluetooth SPP.
 * Отправляет текстовую команду и ждёт приглашения '>'.
 */
class ElmConnection(private val device: BluetoothDevice) {

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val lock = Mutex()

    /** Журнал обмена для отладки. */
    val log = StringBuilder()

    val isConnected: Boolean get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    suspend fun connect() = withContext(Dispatchers.IO) {
        val s: BluetoothSocket = try {
            device.createRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
        } catch (e: IOException) {
            // Запасной вариант для части китайских клонов ELM327
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            (m.invoke(device, 1) as BluetoothSocket).also { it.connect() }
        }
        socket = s
        input = s.inputStream
        output = s.outputStream
    }

    fun close() {
        try { socket?.close() } catch (_: IOException) {}
        socket = null; input = null; output = null
    }

    /**
     * Отправить команду и вернуть ответ (строки без эха и пустых строк, через '\n').
     */
    suspend fun send(cmd: String, timeoutMs: Long = 5000): String = lock.withLock {
        withContext(Dispatchers.IO) {
            val out = output ?: throw IOException("Нет соединения с адаптером")
            val inp = input ?: throw IOException("Нет соединения с адаптером")

            while (inp.available() > 0) inp.read() // очистить мусор в буфере

            out.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
            out.flush()

            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                if (inp.available() > 0) {
                    val c = inp.read()
                    if (c < 0) throw IOException("Адаптер закрыл соединение")
                    if (c == '>'.code) break
                    sb.append(c.toChar())
                } else {
                    if (System.currentTimeMillis() > deadline)
                        throw IOException("Таймаут ответа на команду $cmd")
                    Thread.sleep(10)
                }
            }

            val lines = sb.toString()
                .replace("\u0000", "")
                .split('\r', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != cmd && !it.startsWith("SEARCHING") }

            val result = lines.joinToString("\n")
            if (log.length > 100_000) log.delete(0, log.length - 50_000)
            log.append("> ").append(cmd).append('\n').append(result).append('\n')
            result
        }
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        private val ERRORS = listOf(
            "NO DATA", "UNABLE TO CONNECT", "BUS INIT", "ERROR", "CAN ERROR",
            "BUS BUSY", "STOPPED", "FB ERROR", "DATA ERROR", "BUFFER FULL", "?"
        )

        fun isError(resp: String): Boolean {
            val u = resp.uppercase()
            return u.isBlank() || ERRORS.any { u.contains(it) }
        }

        /** Достаёт из ответа байты (hex-пары). */
        fun hexBytes(line: String): List<Int> {
            val clean = line.replace(" ", "").uppercase()
            if (!clean.matches(Regex("[0-9A-F]*")) || clean.length % 2 != 0) return emptyList()
            return clean.chunked(2).map { it.toInt(16) }
        }
    }
}
