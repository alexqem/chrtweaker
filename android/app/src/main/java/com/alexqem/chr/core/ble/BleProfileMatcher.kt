package com.alexqem.chr.core.ble

import com.alexqem.chr.core.common.BleConstants
import java.util.Locale
import java.util.UUID

data class BleCharDescriptor(
    val uuid: UUID,
    val canWrite: Boolean,
    val canWriteNoResponse: Boolean,
    val canNotify: Boolean,
    val canIndicate: Boolean
) {
    val isWritable: Boolean get() = canWrite || canWriteNoResponse
    val isNotifiable: Boolean get() = canNotify || canIndicate
}

data class BleServiceDescriptor(
    val uuid: UUID,
    val characteristics: List<BleCharDescriptor>
)

data class BleCharCandidate(
    val profileName: String,
    val serviceUuid: UUID,
    val notifyUuid: UUID,
    val writeUuid: UUID,
    val preferWriteWithResponse: Boolean,
    val supportsBothWriteModes: Boolean
)

/**
 * Pure, framework-free BLE GATT profile matcher and framing helpers.
 *
 * Keeps characteristic selection, 17-byte BLE 4.0 write chunking, NUL-byte
 * sanitization, and ELM probe verification deterministic and JVM unit-testable.
 */
object BleProfileMatcher {

    private data class KnownProfile(
        val name: String,
        val serviceUuid: UUID,
        val notifyUuid: UUID,
        val writeUuid: UUID
    )

    private val KNOWN_PROFILES = listOf(
        KnownProfile(
            name = "vgate-18f0",
            serviceUuid = BleConstants.VGATE_SERVICE_UUID,
            notifyUuid = BleConstants.VGATE_NOTIFY_UUID,
            writeUuid = BleConstants.VGATE_WRITE_UUID
        ),
        KnownProfile(
            name = "clone-fff0",
            serviceUuid = BleConstants.SERVICE_UUID,
            notifyUuid = BleConstants.CHAR_UUID,
            writeUuid = BleConstants.WRITE_CHAR_UUID
        ),
        KnownProfile(
            name = "clone-fff0-dual",
            serviceUuid = BleConstants.SERVICE_UUID,
            notifyUuid = BleConstants.CHAR_UUID,
            writeUuid = BleConstants.CHAR_UUID
        ),
        KnownProfile(
            name = "clone-ffe0",
            serviceUuid = BleConstants.HM10_SERVICE_UUID,
            notifyUuid = BleConstants.HM10_CHAR_UUID,
            writeUuid = BleConstants.HM10_CHAR_UUID
        ),
        KnownProfile(
            name = "vgate-carista",
            serviceUuid = BleConstants.CARISTA_SERVICE_UUID,
            notifyUuid = BleConstants.CARISTA_CHAR_UUID,
            writeUuid = BleConstants.CARISTA_CHAR_UUID
        ),
        KnownProfile(
            name = "nordic-uart",
            serviceUuid = BleConstants.NORDIC_SERVICE_UUID,
            notifyUuid = BleConstants.NORDIC_NOTIFY_UUID,
            writeUuid = BleConstants.NORDIC_WRITE_UUID
        )
    )

    private val SKIP_PREFIXES = listOf(
        BleConstants.GENERIC_ACCESS_PREFIX,
        BleConstants.GENERIC_ATTRIBUTE_PREFIX,
        BleConstants.DEVICE_INFO_PREFIX,
        BleConstants.BATTERY_SERVICE_PREFIX
    )

    fun selectCandidates(services: List<BleServiceDescriptor>): List<BleCharCandidate> {
        val result = mutableListOf<BleCharCandidate>()
        val seen = mutableSetOf<Pair<UUID, UUID>>()

        fun addIfNew(profileName: String, svc: BleServiceDescriptor, notify: BleCharDescriptor, write: BleCharDescriptor) {
            val key = notify.uuid to write.uuid
            if (seen.add(key)) {
                result.add(
                    BleCharCandidate(
                        profileName = profileName,
                        serviceUuid = svc.uuid,
                        notifyUuid = notify.uuid,
                        writeUuid = write.uuid,
                        // Prefer WRITE_TYPE_DEFAULT when supported, fall back to NO_RESPONSE if needed
                        preferWriteWithResponse = write.canWrite,
                        supportsBothWriteModes = write.canWrite && write.canWriteNoResponse
                    )
                )
            }
        }

        // 1. Known ELM327 / Vgate / clone profiles in priority order
        for (profile in KNOWN_PROFILES) {
            val svc = services.firstOrNull { it.uuid == profile.serviceUuid } ?: continue
            val notify = svc.characteristics.firstOrNull { it.uuid == profile.notifyUuid && it.isNotifiable }
            val write = svc.characteristics.firstOrNull { it.uuid == profile.writeUuid && it.isWritable }
            if (notify != null && write != null) {
                addIfNew(profile.name, svc, notify, write)
            }
        }

        // 2. Generic fallback: all (notify, write) pairs in non-standard custom services
        for (svc in services) {
            val uuidStr = svc.uuid.toString().lowercase(Locale.US)
            if (SKIP_PREFIXES.any { uuidStr.startsWith(it) }) continue
            val notifiables = svc.characteristics.filter { it.isNotifiable }
            val writables = svc.characteristics.filter { it.isWritable }
            if (notifiables.isEmpty() || writables.isEmpty()) continue

            val shortSvc = uuidStr.take(8)
            for (nc in notifiables) {
                for (wc in writables) {
                    if (nc.uuid != wc.uuid) {
                        addIfNew("generic:$shortSvc", svc, nc, wc)
                    }
                }
            }
            for (nc in notifiables) {
                if (nc.isWritable) {
                    addIfNew("generic:$shortSvc-dual", svc, nc, nc)
                }
            }
        }

        return result
    }

    fun chunkPayload(
        payload: ByteArray,
        maxChunk: Int = BleConstants.MAX_BLE_WRITE_CHUNK
    ): List<ByteArray> {
        if (maxChunk <= 0 || payload.size <= maxChunk) return listOf(payload)
        val out = ArrayList<ByteArray>((payload.size + maxChunk - 1) / maxChunk)
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + maxChunk, payload.size)
            out.add(payload.copyOfRange(offset, end))
            offset = end
        }
        return out
    }

    fun stripNulBytes(bytes: ByteArray): ByteArray {
        var count = 0
        for (b in bytes) {
            if (b != 0.toByte()) count++
        }
        if (count == bytes.size) return bytes
        val out = ByteArray(count)
        var idx = 0
        for (b in bytes) {
            if (b != 0.toByte()) out[idx++] = b
        }
        return out
    }

    fun isElmProbeReply(raw: String): Boolean {
        if (raw.isBlank()) return false
        val upper = raw.uppercase(Locale.US)
        return upper.contains(">") || upper.contains("ELM") || upper.contains("OK")
    }
}
