package com.andrerinas.openheadunit.view

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import com.andrerinas.openheadunit.utils.AppLog
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Reads the car through an ELM327 OBD2 adapter paired over classic Bluetooth (the common
 * "OBD Advanced" / "OBDII" clones). Speaks the standard ELM327 AT commands and the standard
 * OBD2 mode 01 PIDs, which every petrol car sold since the early 2000s answers.
 *
 * Runs on its own thread: connect, initialise, then poll RPM, speed, coolant and battery in a
 * loop. On any failure it closes the socket and tries again a few seconds later, so unplugging
 * the adapter or turning the ignition off and on recovers by itself.
 */
class Elm327DataSource(private val device: BluetoothDevice) : ObdDataSource {
    override val isDemo = false

    /** Called on the main thread with a short status for the panel's chip. */
    var onState: ((State) -> Unit)? = null

    enum class State { CONNECTING, LIVE, NO_CAR, LOST }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var socket: BluetoothSocket? = null
    private var worker: Thread? = null
    private var listener: ((ObdReading) -> Unit)? = null

    override fun start(onReading: (ObdReading) -> Unit) {
        listener = onReading
        if (running) return
        running = true
        worker = Thread({ loop() }, "Elm327").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        running = false
        listener = null
        closeSocket()
        worker?.interrupt()
        worker = null
    }

    private fun loop() {
        while (running) {
            state(State.CONNECTING)
            try {
                val s = connect()
                socket = s
                val input = s.inputStream
                val output = s.outputStream
                initialise(input, output)
                var misses = 0
                while (running) {
                    val rpm = pid(input, output, "010C", 2)?.let { (it[0] * 256 + it[1]) / 4 }
                    val speed = pid(input, output, "010D", 1)?.let { it[0] }
                    val coolant = pid(input, output, "0105", 1)?.let { it[0] - 40 }
                    val volts = voltage(input, output)
                    val answered = rpm != null || speed != null || coolant != null
                    misses = if (answered) 0 else misses + 1
                    // The adapter answers on its own; the car only with the ignition on.
                    state(if (answered) State.LIVE else State.NO_CAR)
                    val reading = ObdReading(rpm, speed, coolant, volts)
                    main.post { listener?.invoke(reading) }
                    if (misses > 0) Thread.sleep(2000L)
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                AppLog.w("Elm327: ${e.javaClass.simpleName}: ${e.message}")
                state(State.LOST)
            } finally {
                closeSocket()
            }
            if (running) {
                try { Thread.sleep(RETRY_MS) } catch (e: InterruptedException) { break }
            }
        }
    }

    /** Standard SPP first; many clones only answer on channel 1 through the hidden method. */
    @SuppressLint("MissingPermission")
    private fun connect(): BluetoothSocket {
        try { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() } catch (e: Exception) {}
        val attempts = listOf<() -> BluetoothSocket>(
            { device.createRfcommSocketToServiceRecord(SPP) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP) },
            {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            }
        )
        var last: Exception? = null
        for (attempt in attempts) {
            try {
                val s = attempt()
                s.connect()
                AppLog.i("Elm327: connected to ${device.address}")
                return s
            } catch (e: Exception) {
                last = e
            }
        }
        throw IOException("could not connect: ${last?.message}")
    }

    private fun initialise(input: InputStream, output: OutputStream) {
        command(input, output, "ATZ", 3000L)   // reset
        command(input, output, "ATE0")         // no echo
        command(input, output, "ATL0")         // no line feeds
        command(input, output, "ATS0")         // no spaces
        command(input, output, "ATH0")         // no headers
        command(input, output, "ATSP0")        // find the car's protocol by itself
        // The first request makes the adapter search for the protocol, which can take seconds.
        command(input, output, "0100", 10000L)
    }

    /** Sends a mode 01 request and returns its data bytes, or null if the car did not answer. */
    private fun pid(input: InputStream, output: OutputStream, request: String, bytes: Int): IntArray? {
        val reply = command(input, output, request).uppercase().replace(" ", "")
        val expect = "4" + request.substring(1) // 010C -> 410C
        val at = reply.indexOf(expect)
        if (at < 0) return null
        val hex = reply.substring(at + expect.length)
        if (hex.length < bytes * 2) return null
        return try {
            IntArray(bytes) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16) }
        } catch (e: NumberFormatException) {
            null
        }
    }

    /** ATRV is the adapter reading the battery pin itself, so it works even with the car off. */
    private fun voltage(input: InputStream, output: OutputStream): Float? {
        val reply = command(input, output, "ATRV")
        return Regex("(\\d+[.,]\\d+)").find(reply)?.value?.replace(',', '.')?.toFloatOrNull()
    }

    /** Writes one command and reads until the '>' prompt. */
    private fun command(input: InputStream, output: OutputStream, cmd: String, timeoutMs: Long = 1500L): String {
        output.write((cmd + "\r").toByteArray())
        output.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) throw IOException("stream closed")
                if (c.toChar() == '>') break
                sb.append(c.toChar())
            } else {
                Thread.sleep(10L)
            }
        }
        return sb.toString().replace("\r", " ").replace("\n", " ").trim()
    }

    private fun state(s: State) {
        main.post { onState?.invoke(s) }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (e: Exception) {}
        socket = null
    }

    companion object {
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val RETRY_MS = 5000L
        private val NAME_HINTS = listOf("OBD", "ELM", "V-LINK", "VLINK", "VGATE", "ICAR", "KONNWEI", "SCAN")

        /** The paired adapter: one whose name looks like an OBD2 reader. Null when none is paired. */
        @SuppressLint("MissingPermission")
        fun findPaired(): BluetoothDevice? {
            return try {
                val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
                adapter.bondedDevices?.firstOrNull { d ->
                    val name = (d.name ?: "").uppercase()
                    NAME_HINTS.any { name.contains(it) }
                }
            } catch (e: SecurityException) {
                null
            }
        }
    }
}
