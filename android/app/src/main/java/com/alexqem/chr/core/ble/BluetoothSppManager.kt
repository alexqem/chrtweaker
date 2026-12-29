package com.alexqem.chr.core.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import com.alexqem.chr.core.common.BleConstants
import com.alexqem.chr.core.common.ElmConstants
import com.alexqem.chr.core.elm.ElmConnection
import com.alexqem.chr.core.elm.ElmException
import com.alexqem.chr.core.elm.ElmParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Classic Bluetooth RFCOMM (SPP) ELM327 connector for legacy non-BLE scanners.
 *
 * Uses a 4-step RFCOMM socket fallback chain (secure UUID, insecure UUID,
 * reflection channel 1 secure, reflection channel 1 insecure), 17-byte chunked
 * writes with explicit flush, NUL-byte stripping, and SEARCHING timeout extension.
 */
@SuppressLint("MissingPermission")
class BluetoothSppManager(
    private val adapter: BluetoothAdapter?,
    private val device: BluetoothDevice
) : ElmConnection {

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val writeMutex = Mutex()

    @Volatile
    private var connected = false

    val boundProfileName: String = "bt-spp"

    private fun createCandidateSockets(): List<() -> BluetoothSocket?> = listOf(
        { device.createRfcommSocketToServiceRecord(BleConstants.SPP_UUID) },
        { device.createInsecureRfcommSocketToServiceRecord(BleConstants.SPP_UUID) },
        {
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            m.invoke(device, 1) as? BluetoothSocket
        },
        {
            val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            m.invoke(device, 1) as? BluetoothSocket
        }
    )

    suspend fun connect(timeoutMs: Long = BleConstants.CONNECT_TIMEOUT_MS): Boolean = withContext(Dispatchers.IO) {
        runCatching { adapter?.cancelDiscovery() }
        for (factory in createCandidateSockets()) {
            val candidate = runCatching { factory() }.getOrNull() ?: continue
            val ok = withTimeoutOrNull(timeoutMs) {
                try {
                    candidate.connect()
                    true
                } catch (_: Exception) {
                    false
                }
            } == true
            if (ok && candidate.isConnected) {
                socket = candidate
                input = candidate.inputStream
                output = candidate.outputStream
                connected = true
                return@withContext true
            }
            runCatching { candidate.close() }
        }
        connected = false
        false
    }

    override suspend fun send(cmd: String, settleWaitMs: Long, timeoutMs: Long): String = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!connected) throw ElmException("Bluetooth SPP link dropped")
            val inp = input ?: throw ElmException("SPP input stream not ready")
            val out = output ?: throw ElmException("SPP output stream not ready")

            try {
                // Drain any leftover bytes from previous commands
                val drainBuf = ByteArray(256)
                while (inp.available() > 0) {
                    val n = inp.read(drainBuf)
                    if (n <= 0) break
                }

                val payload = (cmd + ElmConstants.CR).toByteArray(Charsets.US_ASCII)
                val chunks = BleProfileMatcher.chunkPayload(payload, BleConstants.MAX_BLE_WRITE_CHUNK)
                for (i in chunks.indices) {
                    out.write(chunks[i])
                    out.flush()
                    if (i + 1 < chunks.size) {
                        delay(BleConstants.CHUNK_WRITE_DELAY_MS)
                    }
                }

                if (settleWaitMs > 0) delay(settleWaitMs)

                val acc = ByteArrayOutputStream()
                val readBuf = ByteArray(512)
                var deadline = System.currentTimeMillis() + timeoutMs
                var extended = false

                while (System.currentTimeMillis() < deadline && connected) {
                    val avail = inp.available()
                    if (avail > 0) {
                        val read = inp.read(readBuf, 0, minOf(avail, readBuf.size))
                        if (read < 0) {
                            connected = false
                            throw ElmException("Bluetooth SPP stream closed")
                        }
                        if (read > 0) {
                            val cleaned = BleProfileMatcher.stripNulBytes(readBuf.copyOf(read))
                            if (cleaned.isNotEmpty()) {
                                acc.write(cleaned)
                                val snapshot = acc.toByteArray()
                                if (snapshot.contains(BleConstants.PROMPT_BYTE)) {
                                    val raw = String(snapshot, Charsets.US_ASCII)
                                    return@withContext ElmParser.cleanReply(cmd, raw)
                                }
                                if (!extended) {
                                    val partial = String(snapshot, Charsets.US_ASCII)
                                    if (partial.contains("SEARCHING", ignoreCase = true)) {
                                        deadline = System.currentTimeMillis() + ElmConstants.TIMEOUT_SEARCHING_EXTRA_MS
                                        extended = true
                                    }
                                }
                            }
                        }
                    } else {
                        delay(10L)
                    }
                }
                throw ElmException("Timeout waiting for SPP reply to '$cmd'")
            } catch (e: ElmException) {
                throw e
            } catch (e: Exception) {
                connected = false
                throw ElmException("SPP I/O error on '$cmd': ${e.message}", e)
            }
        }
    }

    override fun isConnected(): Boolean = connected && (socket?.isConnected == true)

    override fun close() {
        connected = false
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}
