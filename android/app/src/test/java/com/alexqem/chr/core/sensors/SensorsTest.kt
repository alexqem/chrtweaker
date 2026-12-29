package com.alexqem.chr.core.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File

class SensorsTest {

    @Before
    fun loadSharedPidsJson() {
        val jsonFile = File("src/main/assets/pids.json").takeIf { it.exists() }
            ?: File("app/src/main/assets/pids.json")
        Sensors.loadFromJson(jsonFile.readText(Charsets.UTF_8))
    }

    @Test
    fun pidsJson_loadsExpectedPollListAndOrder() {
        assertEquals(16, Sensors.POLL_LIST.size)
        assertEquals("rpm", Sensors.POLL_LIST.first().name)
        assertEquals("0C", Sensors.POLL_LIST.first().pidHex)
        assertEquals("runtime", Sensors.POLL_LIST.last().name)
        assertEquals(17, Sensors.allSpecs().size)
    }

    @Test
    fun decode_matchesSaeJ1979FormulasAcrossSensors() {
        assertEquals(750.0, Sensors.decode("rpm", listOf(0x0B, 0xB8))!!, 0.001)
        assertEquals(86.0, Sensors.decode("coolant", listOf(0x7E))!!, 0.001)
        assertEquals(82.0, Sensors.decode("oil_temp", listOf(0x7A))!!, 0.001)
        assertEquals(2.56, Sensors.decode("maf", listOf(0x01, 0x00))!!, 0.001)
        assertEquals(0.0, Sensors.decode("stft", listOf(0x80))!!, 0.001)
        assertEquals(-14.0625, Sensors.decode("ltft", listOf(0x6E))!!, 0.001)
        assertEquals(2.0, Sensors.decode("fuel_status", listOf(0x02, 0x00))!!, 0.001)
        assertEquals(13.9, Sensors.decode("voltage", listOf(0x36, 0x4C))!!, 0.001)
        assertEquals(10.0, Sensors.decode("timing", listOf(0x94))!!, 0.001)
        assertEquals(65.0, Sensors.decode("cvt_temp", listOf(0x69, 0x00))!!, 0.001)
        assertNull(Sensors.decode("rpm", listOf(0x0B)))
        assertNull(Sensors.decode("unknown_pid", listOf(0x01)))
    }
}
