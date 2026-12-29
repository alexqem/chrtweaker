package com.alexqem.chr.core.ble

import com.alexqem.chr.core.common.BleConstants
import com.alexqem.chr.core.elm.ElmConnection
import com.alexqem.chr.core.elm.ElmParser
import com.alexqem.chr.core.elm.ElmProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BleProfileMatcherTest {

    @Test
    fun selectCandidates_supportsOldCheapCloneSingleFff1OverDecoyServices() {
        val services = listOf(
            BleServiceDescriptor(
                uuid = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"),
                characteristics = listOf(
                    BleCharDescriptor(
                        uuid = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb"),
                        canWrite = true, canWriteNoResponse = false, canNotify = true, canIndicate = false
                    )
                )
            ),
            BleServiceDescriptor(
                uuid = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb"),
                characteristics = listOf(
                    BleCharDescriptor(
                        uuid = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb"),
                        canWrite = true, canWriteNoResponse = false, canNotify = true, canIndicate = false
                    )
                )
            ),
            BleServiceDescriptor(
                uuid = BleConstants.SERVICE_UUID,
                characteristics = listOf(
                    BleCharDescriptor(
                        uuid = BleConstants.CHAR_UUID,
                        canWrite = true, canWriteNoResponse = true, canNotify = true, canIndicate = false
                    )
                )
            )
        )

        val candidates = BleProfileMatcher.selectCandidates(services)
        assertEquals("clone-fff0-dual", candidates.first().profileName)
        assertEquals(BleConstants.CHAR_UUID, candidates.first().notifyUuid)
        assertEquals(BleConstants.CHAR_UUID, candidates.first().writeUuid)
        assertTrue(candidates.first().supportsBothWriteModes)
    }

    @Test
    fun selectCandidates_includesBothFff2AndFff1FallbackForHybridClones() {
        val services = listOf(
            BleServiceDescriptor(
                uuid = BleConstants.SERVICE_UUID,
                characteristics = listOf(
                    BleCharDescriptor(
                        uuid = BleConstants.CHAR_UUID,
                        canWrite = false, canWriteNoResponse = true, canNotify = true, canIndicate = false
                    ),
                    BleCharDescriptor(
                        uuid = BleConstants.WRITE_CHAR_UUID,
                        canWrite = false, canWriteNoResponse = true, canNotify = false, canIndicate = false
                    )
                )
            )
        )

        val profiles = BleProfileMatcher.selectCandidates(services).map { it.profileName }
        assertEquals(listOf("clone-fff0", "clone-fff0-dual"), profiles)
    }

    @Test
    fun selectCandidates_matchesVgateHm10AndNordic() {
        val vgate = BleProfileMatcher.selectCandidates(
            listOf(
                BleServiceDescriptor(
                    uuid = BleConstants.VGATE_SERVICE_UUID,
                    characteristics = listOf(
                        BleCharDescriptor(BleConstants.VGATE_NOTIFY_UUID, false, false, true, false),
                        BleCharDescriptor(BleConstants.VGATE_WRITE_UUID, true, false, false, false)
                    )
                )
            )
        )
        assertEquals("vgate-18f0", vgate.first().profileName)

        val hm10 = BleProfileMatcher.selectCandidates(
            listOf(
                BleServiceDescriptor(
                    uuid = BleConstants.HM10_SERVICE_UUID,
                    characteristics = listOf(
                        BleCharDescriptor(BleConstants.HM10_CHAR_UUID, false, true, true, false)
                    )
                )
            )
        )
        assertEquals("clone-ffe0", hm10.first().profileName)

        val nordic = BleProfileMatcher.selectCandidates(
            listOf(
                BleServiceDescriptor(
                    uuid = BleConstants.NORDIC_SERVICE_UUID,
                    characteristics = listOf(
                        BleCharDescriptor(BleConstants.NORDIC_NOTIFY_UUID, false, false, true, false),
                        BleCharDescriptor(BleConstants.NORDIC_WRITE_UUID, true, true, false, false)
                    )
                )
            )
        )
        assertEquals("nordic-uart", nordic.first().profileName)
    }

    @Test
    fun chunkPayload_and_stripNulBytes_and_probeReply() {
        val longPayload = "010C0D055C0F3310040607\r".toByteArray(Charsets.US_ASCII)
        val chunks = BleProfileMatcher.chunkPayload(longPayload)
        assertEquals(2, chunks.size)
        assertTrue(chunks.all { it.size <= BleConstants.MAX_BLE_WRITE_CHUNK })
        assertArrayEquals(longPayload, chunks[0] + chunks[1])

        val withNuls = byteArrayOf(0, '4'.code.toByte(), '1'.code.toByte(), 0, '>'.code.toByte())
        assertEquals("41>", String(BleProfileMatcher.stripNulBytes(withNuls), Charsets.US_ASCII))
        assertEquals("41 05 7E", ElmParser.cleanReply("0105", "\u00000105\r41 05 7E\r>"))

        assertTrue(BleProfileMatcher.isElmProbeReply("ELM327 v1.5\r>"))
        assertTrue(BleProfileMatcher.isElmProbeReply(">"))
        assertFalse(BleProfileMatcher.isElmProbeReply("   "))
    }

    @Test
    fun detectPhysicalAtsh_rejectsCheapCloneStubAndAcceptsTngaVlinker() = runBlocking {
        val sentClone = mutableListOf<String>()
        val cloneConn = object : ElmConnection {
            override suspend fun send(cmd: String, settleWaitMs: Long, timeoutMs: Long): String {
                sentClone.add(cmd)
                return when {
                    cmd.startsWith("ATSH") -> "OK"
                    cmd == "0100" -> "41 00 BE 3E A8 13"
                    else -> "NO DATA"
                }
            }
            override fun isConnected(): Boolean = true
            override fun close() {}
        }
        assertFalse(ElmProtocol.detectPhysicalAtsh(cloneConn))
        assertEquals(listOf("ATSH 7E8", "0100", "ATSH 7DF"), sentClone)

        var currentHdr = "7DF"
        val vlinkerConn = object : ElmConnection {
            override suspend fun send(cmd: String, settleWaitMs: Long, timeoutMs: Long): String {
                if (cmd.startsWith("ATSH ")) {
                    currentHdr = cmd.substringAfter("ATSH ")
                    return "OK"
                }
                return if (currentHdr == "7C0" && cmd == "1001") "50 01" else "NO DATA"
            }
            override fun isConnected(): Boolean = true
            override fun close() {}
        }
        assertTrue(ElmProtocol.detectPhysicalAtsh(vlinkerConn))
        assertEquals("7DF", currentHdr)
    }

    @Test
    fun shouldProbeVti_skipsCheapCloneAndProbesVlinker() {
        assertFalse(ElmProtocol.shouldProbeVti("ELM327 v1.5", "OBDII", "clone-fff0-dual"))
        assertTrue(ElmProtocol.shouldProbeVti("ELM327 v2.2", "vLinker FD+", "vgate-18f0"))
        assertTrue(ElmProtocol.shouldProbeVti("ELM327 v1.5", "IOS-Vlink", "vgate-18f0"))
    }

    @Test
    fun parseIsoTpText_handlesSpacedMode09Replies() {
        val reply = "7E8 10 14 49 02 01 4E 47 58\r\n7E8 21 31 30 2D 32 30 31 37"
        assertEquals("NGX10-2017", ElmProtocol.parseIsoTpText(reply, "4902"))
    }
}
