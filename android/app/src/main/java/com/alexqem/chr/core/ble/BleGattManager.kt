package com.alexqem.chr.core.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.util.UUID

@SuppressLint("MissingPermission")
class BleGattManager(
    private val context: Context,
    private val device: BluetoothDevice
) : ElmConnection {

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var connectDeferred = CompletableDeferred<Boolean>()

    private val incomingBuffer = ByteArrayOutputStream()
    private val responseChannel = Channel<String>(Channel.CONFLATED)
    private val writeMutex = Mutex()
    private var isConnected = false

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected = true
                g.requestMtu(BleConstants.PREFERRED_MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                if (!connectDeferred.isCompleted) {
                    try { g.close() } catch (_: Exception) {}
                    connectDeferred.complete(false)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val (wChar, nChar) = findObdCharacteristics(g)
                if (wChar != null && nChar != null) {
                    writeChar = wChar
                    val descriptorWritten = enableNotification(g, nChar)
                    if (!descriptorWritten && !connectDeferred.isCompleted) {
                        connectDeferred.complete(true)
                    }
                    return
                }
            }
            if (!connectDeferred.isCompleted) {
                connectDeferred.complete(false)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (!connectDeferred.isCompleted) {
                connectDeferred.complete(status == BluetoothGatt.GATT_SUCCESS)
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
        synchronized(incomingBuffer) {
            incomingBuffer.write(bytes)
            val all = incomingBuffer.toByteArray()
            if (all.contains(BleConstants.PROMPT_BYTE)) {
                val fullResponse = String(all, Charsets.US_ASCII)
                incomingBuffer.reset()
                responseChannel.trySend(fullResponse)
            }
        }
    }

    internal fun findObdCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic?, BluetoothGattCharacteristic?> {
        // Known GATT profiles in priority order; the generic fallback is last so a
        // known pair always wins when an adapter (e.g. vLinker FD+) exposes several.
        // 1. Exact FFF0 / FFF2 (write) + FFF1 (notify)
        g.getService(BleConstants.SERVICE_UUID)?.let { svc ->
            val pair = bindKnownPair(svc, BleConstants.CHAR_UUID, BleConstants.WRITE_CHAR_UUID)
            if (pair != null) return pair
        }
        // 2. Vgate "IOS-Vlink" 18F0 / 2AF0 (notify) / 2AF1 (write) — vLinker FD+/MS/MC+, iCar Pro
        g.getService(BleConstants.VGATE_SERVICE_UUID)?.let { svc ->
            val pair = bindKnownPair(svc, BleConstants.VGATE_NOTIFY_UUID, BleConstants.VGATE_WRITE_UUID)
            if (pair != null) return pair
        }
        // 3. Vgate/Carista transparent UART — one dual-role characteristic
        g.getService(BleConstants.CARISTA_SERVICE_UUID)?.let { svc ->
            svc.getCharacteristic(BleConstants.CARISTA_CHAR_UUID)?.let { ch ->
                if (isWritable(ch) && isNotifiable(ch)) return ch to ch
            }
        }

        // 4. Fallback: any custom service (skip Generic Access/Attribute and Device Information)
        for (svc in g.services) {
            val uuidStr = svc.uuid.toString().lowercase()
            if (uuidStr.startsWith(BleConstants.GENERIC_ACCESS_PREFIX) ||
                uuidStr.startsWith(BleConstants.GENERIC_ATTRIBUTE_PREFIX) ||
                uuidStr.startsWith(BleConstants.DEVICE_INFO_PREFIX)
            ) continue
            val writable = svc.characteristics.firstOrNull { isWritable(it) }
            val notifiable = svc.characteristics.firstOrNull { isNotifiable(it) }
            if (writable != null && notifiable != null) {
                return writable to notifiable
            }
        }
        return null to null
    }

    private fun bindKnownPair(
        svc: BluetoothGattService,
        notifyUuid: UUID,
        writeUuid: UUID
    ): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        val notify = svc.getCharacteristic(notifyUuid)?.takeIf { isNotifiable(it) }
        val write = svc.getCharacteristic(writeUuid)?.takeIf { isWritable(it) }
        return if (notify != null && write != null) write to notify else null
    }

    private fun isWritable(c: BluetoothGattCharacteristic): Boolean =
        (c.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0

    private fun isNotifiable(c: BluetoothGattCharacteristic): Boolean =
        (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0

    internal fun enableNotification(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        g.setCharacteristicNotification(characteristic, true)
        val descriptor = characteristic.getDescriptor(BleConstants.CCCD_UUID) ?: return false
        val value = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    suspend fun connect(timeoutMs: Long = BleConstants.CONNECT_TIMEOUT_MS): Boolean {
        repeat(BleConstants.CONNECT_RETRY_COUNT) { attempt ->
            connectDeferred = CompletableDeferred()
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            val ok = try {
                withTimeout(timeoutMs) {
                    connectDeferred.await()
                }
            } catch (_: Exception) {
                false
            }
            if (ok) return true
            try { gatt?.close() } catch (_: Exception) {}
            gatt = null
            if (attempt < BleConstants.CONNECT_RETRY_COUNT - 1) {
                delay(BleConstants.CONNECT_RETRY_DELAY_MS)
            }
        }
        return false
    }

    override suspend fun send(cmd: String, settleWaitMs: Long, timeoutMs: Long): String = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val char = writeChar ?: throw ElmException("BLE characteristic not ready")
            val currentGatt = gatt ?: throw ElmException("BLE Gatt not connected")

            synchronized(incomingBuffer) { incomingBuffer.reset() }

            val payload = (cmd + ElmConstants.CR).toByteArray(Charsets.US_ASCII)
            val writeType = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                currentGatt.writeCharacteristic(char, payload, writeType)
            } else {
                @Suppress("DEPRECATION")
                char.value = payload
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                currentGatt.writeCharacteristic(char)
            }

            if (settleWaitMs > 0) delay(settleWaitMs)

            val raw = try {
                withTimeout(timeoutMs) {
                    responseChannel.receive()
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
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
    }
}
