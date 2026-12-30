package com.alexqem.chr.service

import com.alexqem.chr.core.ble.AdapterTransport
import com.alexqem.chr.core.common.ElmConstants
import com.alexqem.chr.core.common.SessionConstants
import com.alexqem.chr.core.common.VehicleConstants
import com.alexqem.chr.core.database.ChrDatabase
import com.alexqem.chr.core.database.SessionEntity
import com.alexqem.chr.core.elm.ElmConnection
import com.alexqem.chr.core.elm.ElmException
import com.alexqem.chr.core.elm.ElmProtocol
import com.alexqem.chr.core.model.SensorSample
import com.alexqem.chr.core.model.SessionMeta
import com.alexqem.chr.core.model.VehicleProfileRegistry
import com.alexqem.chr.core.sensors.Sensors
import com.alexqem.chr.core.sim.SimElmConnection
import com.alexqem.chr.core.storage.SessionFileManager
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class LiveSessionState(
    val isRunning: Boolean = false,
    val isSim: Boolean = false,
    val mode: String = "cold",
    val isWarmedUp: Boolean = false,
    val warmAtSeconds: Double? = null,
    val lastSample: SensorSample? = null,
    val warmUpRateCPerMin: Double? = null,
    val rowCount: Int = 0,
    val statusMessage: String = "Idle",
    val error: String? = null,
    val adapterInfo: String? = null,
    val isVLinkerCapable: Boolean = false,
    val profileId: String = VehicleProfileRegistry.DEFAULT_PROFILE_ID,
    val detectedProfileId: String? = null,
    val capabilityLog: List<String> = emptyList(),
    val misfireStats: ElmProtocol.MisfireStats? = null
)

data class OpenedAdapter(
    val connection: ElmConnection,
    val deviceName: String?,
    val profileName: String
)

/**
 * Orchestrates a single OBD-II capture session: adapter init, vehicle profile
 * detection, 1 Hz multi/single PID polling with BLE soft reconnect, warm-up
 * rate tracking, CSV + Room persistence, and graceful DTC finalization.
 */
class ObdSessionRunner(
    private val fileManager: SessionFileManager,
    private val database: ChrDatabase,
    private val stateFlow: MutableStateFlow<LiveSessionState>,
    private val openAdapter: suspend (String?, AdapterTransport) -> OpenedAdapter,
    private val onActiveConnectionChanged: (ElmConnection?) -> Unit,
    private val onNotificationUpdate: (String) -> Unit
) {
    private val sampleHistoryForRate = ArrayDeque<Pair<Double, Double>>()
    private val gson = Gson()

    suspend fun run(
        deviceAddress: String?,
        useSimulator: Boolean,
        requestedProfileId: String,
        transport: AdapterTransport = AdapterTransport.BLE
    ) {
        var conn: ElmConnection? = null
        var csvWriter: BufferedWriter? = null
        var metaFile: File? = null
        var csvFile: File? = null
        var currentMeta: SessionMeta? = null
        var sessionId: Long = 0
        var totalRows = 0
        var warmAtS: Double? = null
        var abortReason: String? = null

        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        try {
            sampleHistoryForRate.clear()
            stateFlow.value = LiveSessionState(
                isRunning = true,
                isSim = useSimulator,
                statusMessage = if (useSimulator) "Connecting simulator..." else "Connecting to adapter..."
            )

            // Step 1: Open transport
            var deviceName: String? = null
            var profileName: String? = null
            conn = if (useSimulator) {
                SimElmConnection(timeScale = 1.0)
            } else {
                val opened = openAdapter(deviceAddress, transport)
                deviceName = opened.deviceName
                profileName = opened.profileName
                opened.connection
            }
            onActiveConnectionChanged(conn)

            // Step 2: Gentle AT init & adapter identification
            stateFlow.value = stateFlow.value.copy(statusMessage = "Initializing ELM protocol...")
            ElmProtocol.initAdapter(conn)
            val combinedInfo = identifyAdapter(conn, useSimulator, deviceName, profileName)

            // Step 3: Verify vehicle responds & probe physical ATSH capability
            stateFlow.value = stateFlow.value.copy(statusMessage = "Verifying car connection...")
            ElmProtocol.verifyCar(conn)
            val physicalSupported = if (useSimulator) false else ElmProtocol.detectPhysicalAtsh(conn)
            val capable = physicalSupported ||
                combinedInfo.contains("STN", ignoreCase = true) ||
                combinedInfo.contains("vLinker", ignoreCase = true) ||
                combinedInfo.contains("Vgate", ignoreCase = true)

            stateFlow.value = stateFlow.value.copy(
                adapterInfo = combinedInfo.ifBlank { null },
                isVLinkerCapable = capable
            )

            // Step 4: Initial coolant probe & vehicle profile resolution
            val initialCoolant = probeInitialCoolant(conn)
            val mode = if (initialCoolant != null && initialCoolant <= VehicleConstants.COLD_START_MAX_COOLANT_C) "cold" else "warm"
            val carId = ElmProtocol.readCarId(conn)
            val detectedProfile = VehicleProfileRegistry.detectFromIdentity(carId.vin, carId.calid)
            val activeProfile = if (requestedProfileId == VehicleProfileRegistry.AUTO_PROFILE_ID) {
                detectedProfile ?: VehicleProfileRegistry.byId(VehicleProfileRegistry.DEFAULT_PROFILE_ID)
            } else {
                VehicleProfileRegistry.byId(requestedProfileId)
            }
            val effectiveMode = if (activeProfile.coldStartAnalysis) mode else "warm"
            val capProbe = ElmProtocol.probeExtendedCapabilities(
                conn = conn,
                physicalSupported = physicalSupported && !useSimulator,
                hybridProfile = activeProfile.hybridProbe
            )
            val customPidsMap = mutableMapOf(
                "cvt_temp" to "01B4/21D9/2182/221627 via functional 7DF"
            ).apply { putAll(capProbe.supported) }

            // Step 5: Storage files & initial DB record
            val files = fileManager.createSessionFiles(effectiveMode)
            csvFile = files.first
            metaFile = files.second
            csvWriter = fileManager.openCsvWriter(csvFile)

            currentMeta = SessionMeta(
                carId = carId,
                mode = effectiveMode,
                sim = useSimulator,
                startedAt = isoFormat.format(Date()),
                startCoolantC = initialCoolant,
                customPids = customPidsMap,
                ecuVersions = capProbe.ecuVersions
            )
            fileManager.writeMeta(metaFile, currentMeta)

            sessionId = database.sessionDao().insertSession(
                SessionEntity(
                    csvFile = csvFile.name,
                    startedAt = currentMeta.startedAt,
                    finishedAt = null,
                    mode = effectiveMode,
                    startCoolantC = initialCoolant,
                    warmAtS = null,
                    rows = 0,
                    aborted = null,
                    metaJson = gson.toJson(currentMeta)
                )
            )

            val misfires = if (capProbe.supported.containsKey("700:2210A5")) {
                ElmProtocol.readMisfireStats(conn)
            } else null

            stateFlow.value = stateFlow.value.copy(
                mode = effectiveMode,
                profileId = activeProfile.id,
                detectedProfileId = detectedProfile?.id,
                capabilityLog = capProbe.logs,
                misfireStats = misfires,
                statusMessage = "Logging (${activeProfile.shortLabel} · $effectiveMode from ${initialCoolant ?: "—"}°C)"
            )

            // Step 6: 1 Hz sampling loop with soft reconnect
            var sessionTs = 0.0
            var cvtAttempts = 0
            var cvtSupported = activeProfile.cvtProbe
            var cooldownAfterWarmStartTs: Double? = null
            var multiEnabled = true
            var multiFails = 0
            var consecutiveFailures = 0
            var reconnects = 0

            while (currentCoroutineContext().isActive) {
                val loopStart = System.currentTimeMillis()
                val activeConn = conn ?: break

                val (sampleMap, nextMultiEnabled, nextMultiFails, nextConsecFails) = pollStandardPids(
                    activeConn, multiEnabled, multiFails, consecutiveFailures
                )
                multiEnabled = nextMultiEnabled
                multiFails = nextMultiFails
                consecutiveFailures = nextConsecFails

                val linkLost = !activeConn.isConnected() || consecutiveFailures >= SessionConstants.MAX_CONSECUTIVE_FAILURES
                if (linkLost && !useSimulator) {
                    reconnects++
                    if (reconnects > SessionConstants.MAX_RECONNECTS) {
                        throw ElmException("BLE connection kept dropping (gave up after ${SessionConstants.MAX_RECONNECTS} reconnects)")
                    }
                    stateFlow.value = stateFlow.value.copy(
                        statusMessage = "Link dropped — reconnecting ($reconnects/${SessionConstants.MAX_RECONNECTS})..."
                    )
                    runCatching { activeConn.close() }
                    onActiveConnectionChanged(null)
                    delay(SessionConstants.RECONNECT_DELAY_MS)

                    val reconnected = openAdapter(deviceAddress, transport).connection
                    conn = reconnected
                    onActiveConnectionChanged(reconnected)
                    ElmProtocol.initAdapter(reconnected)
                    ElmProtocol.verifyCar(reconnected)
                    consecutiveFailures = 0
                    continue
                }

                var cvtTemp: Double? = null
                var cvtRaw: String? = null
                if (cvtSupported && cvtAttempts < SessionConstants.MAX_CVT_PROBE_ATTEMPTS) {
                    cvtAttempts++
                    val cvtPair = runCatching { ElmProtocol.probeCvt(activeConn) }.getOrDefault(Pair(null, null))
                    cvtTemp = cvtPair.first
                    cvtRaw = cvtPair.second
                    if (cvtPair.second == null && cvtAttempts >= SessionConstants.MAX_CVT_PROBE_ATTEMPTS) {
                        cvtSupported = false
                    }
                }

                val currentCoolant = sampleMap["coolant"]
                if (sampleMap.values.any { it != null }) {
                    reconnects = 0
                }
                if (currentCoolant != null && currentCoolant >= VehicleConstants.WARMED_UP_MIN_COOLANT_C && warmAtS == null) {
                    warmAtS = sessionTs
                    cooldownAfterWarmStartTs = sessionTs
                }

                val rate = computeWarmUpRate(sessionTs, currentCoolant)
                val sample = SensorSample.fromPollMap(sessionTs, sampleMap, cvtTemp, cvtRaw)

                fileManager.writeCsvRow(csvWriter, sample)
                totalRows++
                database.sampleDao().insertSample(sample.toEntity(sessionId))

                stateFlow.value = stateFlow.value.copy(
                    isWarmedUp = warmAtS != null,
                    warmAtSeconds = warmAtS,
                    lastSample = sample,
                    warmUpRateCPerMin = rate,
                    rowCount = totalRows,
                    statusMessage = "Logging: ${sample.coolant?.let { "${it.toInt()}°C" } ?: "—"} | ${sample.rpm?.toInt() ?: "—"} RPM"
                )
                onNotificationUpdate(
                    "Coolant: ${sample.coolant?.toInt() ?: "—"}°C | RPM: ${sample.rpm?.toInt() ?: "—"} | " +
                        "LTFT: ${sample.ltft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "—"}"
                )

                if (cooldownAfterWarmStartTs != null && (sessionTs - cooldownAfterWarmStartTs) >= SessionConstants.WARM_COOLDOWN_TAIL_S) {
                    break
                }
                if (sessionTs >= SessionConstants.MAX_SESSION_DURATION_S) break

                sessionTs += 1.0
                val sleepWait = SessionConstants.SAMPLE_INTERVAL_MS - (System.currentTimeMillis() - loopStart)
                if (sleepWait > 0) delay(sleepWait)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            abortReason = e.message ?: "Unknown error"
            stateFlow.value = stateFlow.value.copy(error = abortReason)
        } finally {
            onActiveConnectionChanged(null)
            withContext(NonCancellable) {
                finalizeSession(conn, csvWriter, metaFile, csvFile, currentMeta, sessionId, totalRows, warmAtS, abortReason, isoFormat)
            }
            stateFlow.value = stateFlow.value.copy(
                isRunning = false,
                statusMessage = if (abortReason != null) "Aborted: $abortReason" else "Session finished & saved"
            )
        }
    }

    private suspend fun identifyAdapter(
        conn: ElmConnection,
        useSimulator: Boolean,
        deviceName: String?,
        profileName: String?
    ): String {
        val atiResp = runCatching { conn.send("ATI", timeoutMs = ElmConstants.TIMEOUT_QUICK_MS) }.getOrNull()
        val vtiResp = if (!useSimulator && ElmProtocol.shouldProbeVti(atiResp, deviceName, profileName)) {
            runCatching { conn.send("VTI", timeoutMs = ElmConstants.TIMEOUT_QUICK_MS) }.getOrNull()
        } else null
        return listOfNotNull(
            profileName?.takeIf { it != "?" }?.let { "[$it]" },
            atiResp?.takeIf { it.isNotBlank() },
            vtiResp?.takeIf { it.isNotBlank() && !it.contains("?") }
        ).joinToString(" | ").trim()
    }

    private suspend fun probeInitialCoolant(conn: ElmConnection): Double? {
        for (attempt in 1..SessionConstants.MAX_INIT_PROBE_ATTEMPTS) {
            val bytes = ElmProtocol.queryMode01(conn, "05", 1)
            if (bytes != null) return Sensors.decode("coolant", bytes)
            delay(300)
        }
        return null
    }

    private data class PollStep(
        val values: HashMap<String, Double?>,
        val multiEnabled: Boolean,
        val multiFails: Int,
        val consecutiveFailures: Int
    )

    private suspend fun pollStandardPids(
        conn: ElmConnection,
        multiEnabledIn: Boolean,
        multiFailsIn: Int,
        consecFailsIn: Int
    ): PollStep {
        val sampleMap = HashMap<String, Double?>(Sensors.POLL_LIST.size)
        var multiEnabled = multiEnabledIn
        var multiFails = multiFailsIn
        var consecFails = consecFailsIn

        var multiResult: Map<String, List<Int>>? = null
        if (multiEnabled) {
            multiResult = try {
                ElmProtocol.queryMulti(conn, Sensors.POLL_LIST)
            } catch (_: ElmException) {
                null
            }
            if (multiResult != null) {
                multiFails = 0
                consecFails = 0
            } else {
                multiFails++
                if (multiFails >= 3) multiEnabled = false
            }
        }

        if (multiResult != null) {
            for (spec in Sensors.POLL_LIST) {
                val bytes = multiResult[spec.name]
                sampleMap[spec.name] = if (bytes != null) Sensors.decode(spec.name, bytes) else null
            }
        } else {
            for (spec in Sensors.POLL_LIST) {
                val bytes = try {
                    ElmProtocol.queryMode01(conn, spec.pidHex, spec.expectedBytes)
                } catch (_: ElmException) {
                    null
                }
                sampleMap[spec.name] = if (bytes != null) Sensors.decode(spec.name, bytes) else null
                consecFails = if (bytes == null) consecFails + 1 else 0
                if (consecFails >= SessionConstants.MAX_CONSECUTIVE_FAILURES || !conn.isConnected()) break
            }
        }
        return PollStep(sampleMap, multiEnabled, multiFails, consecFails)
    }

    private fun computeWarmUpRate(sessionTs: Double, currentCoolant: Double?): Double? {
        if (currentCoolant == null) return null
        sampleHistoryForRate.addLast(Pair(sessionTs, currentCoolant))
        while (sampleHistoryForRate.isNotEmpty() && (sessionTs - sampleHistoryForRate.first().first) > SessionConstants.RATE_CALC_WINDOW_S) {
            sampleHistoryForRate.removeFirst()
        }
        if (sampleHistoryForRate.size < 2) return null
        val old = sampleHistoryForRate.first()
        val dtMinutes = (sessionTs - old.first) / 60.0
        return if (dtMinutes >= SessionConstants.RATE_CALC_MIN_INTERVAL_MIN) {
            (currentCoolant - old.second) / dtMinutes
        } else null
    }

    private suspend fun finalizeSession(
        conn: ElmConnection?,
        csvWriter: BufferedWriter?,
        metaFile: File?,
        csvFile: File?,
        currentMeta: SessionMeta?,
        sessionId: Long,
        totalRows: Int,
        warmAtS: Double?,
        abortReason: String?,
        isoFormat: SimpleDateFormat
    ) {
        try {
            csvWriter?.close()
            val dtcMap = if (conn?.isConnected() == true) ElmProtocol.readDtc(conn) else emptyMap()
            val completed = (abortReason == null && warmAtS != null)
            val finishedMeta = currentMeta?.copy(
                warmAtS = warmAtS,
                completed = completed,
                dtc = dtcMap,
                rows = totalRows,
                finishedAt = isoFormat.format(Date()),
                aborted = abortReason
            )
            if (metaFile != null && finishedMeta != null) fileManager.writeMeta(metaFile, finishedMeta)
            if (sessionId != 0L && finishedMeta != null) {
                database.sessionDao().updateSession(
                    SessionEntity(
                        id = sessionId,
                        csvFile = csvFile?.name ?: "",
                        startedAt = finishedMeta.startedAt,
                        finishedAt = finishedMeta.finishedAt,
                        mode = finishedMeta.mode,
                        startCoolantC = finishedMeta.startCoolantC,
                        warmAtS = finishedMeta.warmAtS,
                        rows = finishedMeta.rows,
                        aborted = finishedMeta.aborted,
                        metaJson = gson.toJson(finishedMeta)
                    )
                )
            }
            runCatching { conn?.send(ElmConstants.CMD_RESET, settleWaitMs = ElmConstants.DELAY_RESET_SETTLE_MS, timeoutMs = 1000L) }
        } catch (_: Exception) {
        } finally {
            runCatching { conn?.close() }
        }
    }
}
