package com.alexqem.chr.core.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.alexqem.chr.core.common.BleConstants
import com.alexqem.chr.core.common.ElmConstants
import com.alexqem.chr.core.elm.ElmConnection
import com.alexqem.chr.core.elm.ElmException
import com.alexqem.chr.core.elm.ElmParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

@SuppressLint("MissingPermission")
class BleGattManager(
    private val context: Context,
    private val device: BluetoothDevice
) : ElmConnection {

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var selectedWriteType: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

    @Volatile
    var boundProfileName: String = "?"
        private set

    private var connectedDeferred = CompletableDeferred<Boolean>()
    private var mtuDeferred = CompletableDeferred<Int>()
    private var servicesDeferred = CompletableDeferred<Boolean>()
    private var descriptorWriteDeferred = CompletableDeferred<Boolean>()

    private val incomingBuffer = ByteArrayOutputStream()
    private val responseChannel = Channel<String>(Channel.CONFLATED)
    private val writeMutex = Mutex()

    @Volatile
    private var isConnected = false

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                if (!connectedDeferred.isCompleted) {
                    connectedDeferred.complete(true)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                if (!connectedDeferred.isCompleted) connectedDeferred.complete(false)
                if (!mtuDeferred.isCompleted) mtuDeferred.complete(23)
                if (!servicesDeferred.isCompleted) servicesDeferred.complete(false)
                if (!descriptorWriteDeferred.isCompleted) descriptorWriteDeferred.complete(false)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (!mtuDeferred.isCompleted) {
                mtuDeferred.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!servicesDeferred.isCompleted) {
                servicesDeferred.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (!descriptorWriteDeferred.isCompleted) {
                descriptorWriteDeferred.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncomingBytes(value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            characteristic.value?.let { handleIncomingBytes(it) }
        }
    }

    internal fun handleIncomingBytes(bytes: ByteArray) {
        val cleaned = BleProfileMatcher.stripNulBytes(bytes)
        if (cleaned.isEmpty()) return
        synchronized(incomingBuffer) {
            incomingBuffer.write(cleaned)
            val all = incomingBuffer.toByteArray()
            if (all.contains(BleConstants.PROMPT_BYTE)) {
                val fullResponse = String(all, Charsets.US_ASCII)
                incomingBuffer.reset()
                responseChannel.trySend(fullResponse)
            }
        }
    }

    private fun toDescriptors(g: BluetoothGatt): List<BleServiceDescriptor> {
        return g.services.map { svc ->
            BleServiceDescriptor(
                uuid = svc.uuid,
                characteristics = svc.characteristics.map { c ->
                    BleCharDescriptor(
                        uuid = c.uuid,
                        canWrite = (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0,
                        canWriteNoResponse = (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0,
                        canNotify = (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0,
                        canIndicate = (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                    )
                }
            )
        }
    }

    internal fun findObdCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic?, BluetoothGattCharacteristic?> {
        val first = BleProfileMatcher.selectCandidates(toDescriptors(g)).firstOrNull() ?: return null to null
        val svc = g.getService(first.serviceUuid) ?: return null to null
        val wChar = svc.getCharacteristic(first.writeUuid)
        val nChar = svc.getCharacteristic(first.notifyUuid)
        return wChar to nChar
    }

    internal fun enableNotification(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        g.setCharacteristicNotification(characteristic, true)
        val descriptor = characteristic.getDescriptor(BleConstants.CCCD_UUID) ?: return false
        val value = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        return writeDescriptorBytes(g, descriptor, value)
    }

    private fun disableNotification(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        try {
            g.setCharacteristicNotification(characteristic, false)
            val descriptor = characteristic.getDescriptor(BleConstants.CCCD_UUID) ?: return
            writeDescriptorBytes(g, descriptor, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        } catch (_: Exception) {}
    }

    private fun writeDescriptorBytes(
        g: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    private fun writeCharChunk(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        chunk: ByteArray,
        writeType: Int
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(characteristic, chunk, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = chunk
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            g.writeCharacteristic(characteristic)
        }
    }

    private suspend fun writePayloadChunked(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
        writeType: Int
    ): Boolean {
        val chunks = BleProfileMatcher.chunkPayload(payload, BleConstants.MAX_BLE_WRITE_CHUNK)
        for (i in chunks.indices) {
            if (!writeCharChunk(g, characteristic, chunks[i], writeType)) {
                return false
            }
            if (i + 1 < chunks.size) {
                delay(BleConstants.CHUNK_WRITE_DELAY_MS)
            }
        }
        return true
    }

    private fun clearRxState() {
        synchronized(incomingBuffer) { incomingBuffer.reset() }
        while (responseChannel.tryReceive().isSuccess) {
            // Drain any stale prompts from previous timed-out commands
        }
    }

    private suspend fun enableNotificationAndAwait(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): Boolean {
        descriptorWriteDeferred = CompletableDeferred()
        val started = enableNotification(g, characteristic)
        if (!started) return true // No CCCD descriptor (some clones notify without CCCD)
        return withTimeoutOrNull(BleConstants.CCCD_WRITE_TIMEOUT_MS) {
            descriptorWriteDeferred.await()
        } ?: true
    }

    private suspend fun probeCandidate(
        g: BluetoothGatt,
        wChar: BluetoothGattCharacteristic,
        nChar: BluetoothGattCharacteristic,
        candidate: BleCharCandidate
    ): Int? {
        enableNotificationAndAwait(g, nChar)
        val writeTypes = buildList {
            if (candidate.preferWriteWithResponse) {
                add(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                if (candidate.supportsBothWriteModes) {
                    add(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                }
            } else {
                add(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                if (candidate.supportsBothWriteModes) {
                    add(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                }
            }
        }

        for (wt in writeTypes) {
            val probes = listOf(
                "ATI" to BleConstants.PROBE_ATI_TIMEOUT_MS,
                "ATZ" to BleConstants.PROBE_ATZ_TIMEOUT_MS
            )
            for ((cmd, waitMs) in probes) {
                clearRxState()
                val payload = (cmd + ElmConstants.CR).toByteArray(Charsets.US_ASCII)
                val wrote = writePayloadChunked(g, wChar, payload, wt)
                if (!wrote) break
                val reply = withTimeoutOrNull(waitMs) { responseChannel.receive() }
                val partial = synchronized(incomingBuffer) {
                    String(incomingBuffer.toByteArray(), Charsets.US_ASCII)
                }
                if (BleProfileMatcher.isElmProbeReply(reply ?: partial)) {
                    return wt
                }
            }
        }

        disableNotification(g, nChar)
        return null
    }

    private suspend fun connectOnce(timeoutMs: Long): Boolean {
        connectedDeferred = CompletableDeferred()
        mtuDeferred = CompletableDeferred()
        servicesDeferred = CompletableDeferred()
        descriptorWriteDeferred = CompletableDeferred()
        writeChar = null
        notifyChar = null
        boundProfileName = "?"

        val currentGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            ?: return false
        gatt = currentGatt

        val connected = withTimeoutOrNull(timeoutMs) { connectedDeferred.await() } == true
        if (!connected) return false

        // Non-blocking MTU negotiation: old BLE 4.0 clones may ignore requestMtu(512).
        // Never deadlock waiting for onMtuChanged — writes are always chunked to 17 bytes.
        val mtuStarted = runCatching { currentGatt.requestMtu(BleConstants.PREFERRED_MTU) }.getOrDefault(false)
        if (mtuStarted) {
            withTimeoutOrNull(BleConstants.MTU_TIMEOUT_MS) { mtuDeferred.await() }
        }

        delay(BleConstants.POST_CONNECT_SETTLE_MS)
        if (!isConnected) return false

        if (!currentGatt.discoverServices()) return false
        val discovered = withTimeoutOrNull(timeoutMs) { servicesDeferred.await() } == true
        if (!discovered || !isConnected) return false

        val candidates = BleProfileMatcher.selectCandidates(toDescriptors(currentGatt))
        if (candidates.isEmpty()) return false

        // Single unambiguous candidate & write mode: bind directly without probe overhead.
        if (candidates.size == 1 && !candidates[0].supportsBothWriteModes) {
            val c = candidates[0]
            val svc = currentGatt.getService(c.serviceUuid) ?: return false
            val wChar = svc.getCharacteristic(c.writeUuid) ?: return false
            val nChar = svc.getCharacteristic(c.notifyUuid) ?: return false
            enableNotificationAndAwait(currentGatt, nChar)
            writeChar = wChar
            notifyChar = nChar
            selectedWriteType = if (c.preferWriteWithResponse) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            boundProfileName = c.profileName
            return isConnected
        }

        // Actively probe candidates (crucial when FFF0 exposes both dead FFF2 and live dual-role FFF1).
        for (c in candidates) {
            if (!isConnected) return false
            val svc = currentGatt.getService(c.serviceUuid) ?: continue
            val wChar = svc.getCharacteristic(c.writeUuid) ?: continue
            val nChar = svc.getCharacteristic(c.notifyUuid) ?: continue
            val winningWriteType = probeCandidate(currentGatt, wChar, nChar, c)
            if (winningWriteType != null) {
                writeChar = wChar
                notifyChar = nChar
                selectedWriteType = winningWriteType
                boundProfileName = c.profileName
                return isConnected
            }
        }

        // Fallback: if nothing replied during quick probe, bind candidate #0 so full initAdapter() runs.
        val first = candidates[0]
        val svc = currentGatt.getService(first.serviceUuid) ?: return false
        val wChar = svc.getCharacteristic(first.writeUuid) ?: return false
        val nChar = svc.getCharacteristic(first.notifyUuid) ?: return false
        enableNotificationAndAwait(currentGatt, nChar)
        writeChar = wChar
        notifyChar = nChar
        selectedWriteType = if (first.preferWriteWithResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        boundProfileName = first.profileName
        return isConnected
    }

    suspend fun connect(timeoutMs: Long = BleConstants.CONNECT_TIMEOUT_MS): Boolean = withContext(Dispatchers.IO) {
        repeat(BleConstants.CONNECT_RETRY_COUNT) { attempt ->
            val ok = try {
                connectOnce(timeoutMs)
            } catch (_: Exception) {
                false
            }
            if (ok) return@withContext true
            close()
            if (attempt < BleConstants.CONNECT_RETRY_COUNT - 1) {
                delay(BleConstants.CONNECT_RETRY_DELAY_MS)
            }
        }
        false
    }

    override suspend fun send(cmd: String, settleWaitMs: Long, timeoutMs: Long): String = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!isConnected) throw ElmException("BLE link dropped")
            val char = writeChar ?: throw ElmException("BLE characteristic not ready")
            val currentGatt = gatt ?: throw ElmException("BLE Gatt not connected")

            clearRxState()

            val payload = (cmd + ElmConstants.CR).toByteArray(Charsets.US_ASCII)
            if (!writePayloadChunked(currentGatt, char, payload, selectedWriteType)) {
                throw ElmException("BLE write failed for '$cmd'")
            }

            if (settleWaitMs > 0) delay(settleWaitMs)

            val raw = try {
                withTimeout(timeoutMs) {
                    responseChannel.receive()
                }
            } catch (e: TimeoutCancellationException) {
                // Cheap clones / waking CAN buses often emit SEARCHING... before data arrives
                val partial = synchronized(incomingBuffer) {
                    String(incomingBuffer.toByteArray(), Charsets.US_ASCII)
                }
                if (partial.contains("SEARCHING", ignoreCase = true) && isConnected) {
                    try {
                        withTimeout(ElmConstants.TIMEOUT_SEARCHING_EXTRA_MS) {
                            responseChannel.receive()
                        }
                    } catch (e2: Exception) {
                        throw ElmException("Timeout waiting for reply to '$cmd'", e2)
                    }
                } else {
                    throw ElmException("Timeout waiting for reply to '$cmd'", e)
                }
            } catch (e: Exception) {
                throw ElmException("Timeout waiting for reply to '$cmd'", e)
            }

            ElmParser.cleanReply(cmd, raw)
        }
    }

    override fun isConnected(): Boolean = isConnected

    override fun close() {
        isConnected = false
        try {
            val g = gatt
            val n = notifyChar
            if (g != null && n != null) {
                disableNotification(g, n)
            }
            g?.disconnect()
            g?.close()
        } catch (_: Exception) {}
        gatt = null
        writeChar = null
        notifyChar = null
    }
}
