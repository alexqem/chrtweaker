package com.alexqem.chr.core.common

import java.util.UUID

object BleConstants {
    val SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val CHAR_UUID: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    val WRITE_CHAR_UUID: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // HM-10 / JDY-08 cheap ELM327 BLE serial bridge: single dual-role characteristic
    val HM10_SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    val HM10_CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")

    // Vgate "IOS-Vlink" profile: vLinker FD+/MS/MC+, iCar Pro BLE
    val VGATE_SERVICE_UUID: UUID = UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb")
    val VGATE_NOTIFY_UUID: UUID = UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb")
    val VGATE_WRITE_UUID: UUID = UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb")

    // Vgate transparent-UART / Carista profile: single dual-role characteristic
    val CARISTA_SERVICE_UUID: UUID = UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2")
    val CARISTA_CHAR_UUID: UUID = UUID.fromString("bef8d6c9-9c21-4c9e-b632-bd58c1009f9f")

    // Nordic UART Service (NUS)
    val NORDIC_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val NORDIC_NOTIFY_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    val NORDIC_WRITE_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

    // Classic Bluetooth Serial Port Profile (SPP) for legacy non-BLE ELM327 scanners
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    const val GENERIC_ACCESS_PREFIX = "00001800"
    const val GENERIC_ATTRIBUTE_PREFIX = "00001801"
    const val DEVICE_INFO_PREFIX = "0000180a"
    const val BATTERY_SERVICE_PREFIX = "0000180f"

    const val CONNECT_RETRY_COUNT = 3
    const val CONNECT_RETRY_DELAY_MS = 600L

    val TARGET_UUID_FRAGMENTS = listOf("fff0", "18f0", "ffe0", "e7810a71", "6e400001")
    val ADAPTER_NAME_KEYWORDS = listOf(
        "OBD", "ELM", "LINK", "VLINKER", "VIECAR", "VEEPEAK",
        "VGATE", "KONNWEI", "CARISTA", "SCAN", "IOS-", "JDY", "FIXD", "BT", "V-LINK"
    )

    const val PREFERRED_MTU = 512
    const val MAX_BLE_WRITE_CHUNK = 17
    const val CHUNK_WRITE_DELAY_MS = 20L
    const val MTU_TIMEOUT_MS = 1000L
    const val POST_CONNECT_SETTLE_MS = 300L
    const val CCCD_WRITE_TIMEOUT_MS = 2000L
    const val PROBE_ATI_TIMEOUT_MS = 800L
    const val PROBE_ATZ_TIMEOUT_MS = 1200L
    const val CONNECT_TIMEOUT_MS = 12000L
    const val PROMPT_BYTE: Byte = '>'.code.toByte()
    const val PROMPT_CHAR: Char = '>'
}

object ElmConstants {
    const val CR = "\r"
    const val PROMPT = ">"

    val INIT_SEQUENCE = listOf(
        "ATZ" to 1200L,
        "ATE0" to 300L,
        "ATL0" to 200L,
        "ATS1" to 200L,
        "ATH0" to 200L,
        "ATSP6" to 300L
    )

    val NEGATIVE_MARKERS = listOf(
        "UNABLE", "NO DATA", "?", "CAN ERROR", "STOPPED",
        "BUFFER FULL", "BUS ERROR", "FB ERROR", "DATA ERROR"
    )

    const val CMD_VERIFY_CAR = "0100"
    const val CMD_HEADERS_ON = "ATH1"
    const val CMD_HEADERS_OFF = "ATH0"
    const val CMD_RESET = "ATZ"

    val MODE_09_PIDS = listOf("0902", "0904", "090A")
    val DTC_MODES = listOf("03", "07", "0A")
    val CVT_CANDIDATES = listOf("01B4" to "41B4", "21D9" to "61D9", "2182" to "6182", "221627" to "621627")

    const val TIMEOUT_DEFAULT_MS = 3000L
    const val TIMEOUT_INIT_PROBE_MS = 7500L
    const val TIMEOUT_SEARCHING_EXTRA_MS = 4500L
    const val TIMEOUT_QUICK_MS = 1500L
    const val DELAY_HEADER_SETTLE_MS = 200L
    const val DELAY_RESET_SETTLE_MS = 500L
}

object VehicleConstants {
    const val MAKE = "Toyota"
    const val MODEL = "C-HR"
    const val BODY = "NGX10"
    const val YEAR = 2020
    const val ENGINE = "8NR-FTS"
    const val DISPLACEMENT_CC = 1197
    const val TRANSMISSION = "CVT (K114)"
    const val PROTOCOL_HINT = "ISO 15765-4 CAN 11/500 (id '6')"

    // Toyota proprietary Mode 21 (21xx/3B) answers only inside a diagnostic
    // session (NGX10 field evidence: 7C0/7C4 reply after "1001", silent without).
    // The session times out on its own once requests stop.
    const val SESSION_CMD_DEFAULT = "1001"

    // Operational Thresholds
    const val COLD_START_MAX_COOLANT_C = 40.0
    const val WARMED_UP_MIN_COOLANT_C = 80.0
    const val THERMOSTAT_OPEN_MIN_C = 80.0
    const val THERMOSTAT_OPEN_MAX_C = 84.0

    const val IDLE_RPM_MIN = 680.0
    const val IDLE_RPM_MAX = 780.0

    const val TRIM_NORMAL_LIMIT_PCT = 10.0
}

object SessionConstants {
    const val SAMPLE_INTERVAL_MS = 1000L
    const val WARM_COOLDOWN_TAIL_S = 60.0
    const val MAX_SESSION_DURATION_S = 45.0 * 60.0
    const val MAX_INIT_PROBE_ATTEMPTS = 5
    const val MAX_CVT_PROBE_ATTEMPTS = 5
    const val MAX_CONSECUTIVE_FAILURES = 6
    const val MAX_RECONNECTS = 10
    const val RECONNECT_DELAY_MS = 1500L
    const val RATE_CALC_WINDOW_S = 65.0
    const val RATE_CALC_MIN_INTERVAL_MIN = 0.5
    const val DB_BATCH_INSERT_SIZE = 5
}

object SensorConstants {
    const val TEMP_OFFSET_C = -40.0
    const val RPM_DIVIDER = 4.0
    const val PERCENT_255_SCALE = 100.0 / 255.0
    const val TRIM_OFFSET = 128.0
    const val TRIM_SCALE = 100.0 / 128.0
    const val MAF_DIVIDER = 100.0
    const val CATALYST_DIVIDER = 10.0
    const val TIMING_OFFSET = 128.0
    const val TIMING_DIVIDER = 2.0
    const val VOLTAGE_DIVIDER = 1000.0
}
