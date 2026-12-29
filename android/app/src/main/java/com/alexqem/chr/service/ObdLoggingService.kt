package com.alexqem.chr.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.alexqem.chr.core.ble.AdapterTransport
import com.alexqem.chr.core.ble.BleGattManager
import com.alexqem.chr.core.ble.BluetoothSppManager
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
import com.alexqem.chr.ui.MainActivity
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

class ObdLoggingService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loggingJob: Job? = null

    private lateinit var fileManager: SessionFileManager
    private lateinit var database: ChrDatabase
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeConnection: ElmConnection? = null

    private val _sessionState = MutableStateFlow(LiveSessionState())
    val sessionState: StateFlow<LiveSessionState> = _sessionState.asStateFlow()

    private val sampleHistoryForRate = ArrayDeque<Pair<Double, Double>>()

    inner class LocalBinder : Binder() {
        fun getService(): ObdLoggingService = this@ObdLoggingService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        fileManager = SessionFileManager(this)
        database = ChrDatabase.getDatabase(this)
        createNotificationChannel()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChrLogger:ObdLoggingWakeLock")
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OBD-II Capture Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows live vehicle telemetry and logging status"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    class ObdNotConnectedException : IllegalStateException("OBD connection not active")

    suspend fun sendRawCommand(cmd: String): String {
        val c = activeConnection ?: throw ObdNotConnectedException()
        return c.send(cmd)
    }

    private fun buildNotification(statusText: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("C-HR Cold Start Logger")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    fun startLogging(
        deviceAddress: String?,
        useSimulator: Boolean,
        profileId: String = VehicleProfileRegistry.AUTO_PROFILE_ID,
        transport: AdapterTransport = AdapterTransport.BLE
    ) {
        if (loggingJob?.isActive == true) return

        wakeLock?.acquire(60 * 60 * 1000L)
        startForeground(NOTIFICATION_ID, buildNotification("Starting OBD-II session..."))

        loggingJob = serviceScope.launch {
            runCaptureSession(deviceAddress, useSimulator, profileId, transport)
        }
    }

    fun stopLogging() {
        loggingJob?.cancel()
    }

    @SuppressLint("MissingPermission")
    private suspend fun openAdapterConnection(
        deviceAddress: String?,
        transport: AdapterTransport
    ): Triple<ElmConnection, String?, String> {
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter ?: throw IllegalStateException("Bluetooth not available")
        val device = if (!deviceAddress.isNullOrBlank()) {
            adapter.getRemoteDevice(deviceAddress)
        } else {
            throw IllegalArgumentException("No Bluetooth device address provided")
        }
        val devName = runCatching { device.name }.getOrNull()
        return when (transport) {
            AdapterTransport.BLE -> {
                val gattManager = BleGattManager(this@ObdLoggingService, device)
                if (!gattManager.connect()) {
                    throw IllegalStateException("Failed to connect to BLE adapter $deviceAddress")
                }
                Triple(gattManager, devName, gattManager.boundProfileName)
            }
            AdapterTransport.CLASSIC_SPP -> {
                val sppManager = BluetoothSppManager(adapter, device)
                if (!sppManager.connect()) {
                    throw IllegalStateException("Failed to connect to Bluetooth SPP adapter $deviceAddress")
                }
                Triple(sppManager, devName, sppManager.boundProfileName)
            }
        }
    }

    private suspend fun runCaptureSession(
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
            _sessionState.value = LiveSessionState(
                isRunning = true,
                isSim = useSimulator,
                statusMessage = if (useSimulator) "Connecting simulator..." else "Connecting to BLE adapter..."
            )

            // Step 1: Connection
            var deviceName: String? = null
            var profileName: String? = null
            conn = if (useSimulator) {
                SimElmConnection(timeScale = 1.0)
            } else {
                val (opened, name, boundProf) = openAdapterConnection(deviceAddress, transport)
                deviceName = name
                profileName = boundProf
                opened
            }
            activeConnection = conn

            // Step 2: Gentle AT init
            _sessionState.value = _sessionState.value.copy(statusMessage = "Initializing ELM protocol...")
            ElmProtocol.initAdapter(conn)

            val atiResp = runCatching { conn.send("ATI", timeoutMs = ElmConstants.TIMEOUT_QUICK_MS) }.getOrNull()
            // Never blast non-AT VTI at cheap ELM327 v1.5 clones — only query VTI on Vgate/STN/v2.x adapters
            val vtiResp = if (!useSimulator && ElmProtocol.shouldProbeVti(atiResp, deviceName, profileName)) {
                runCatching { conn.send("VTI", timeoutMs = ElmConstants.TIMEOUT_QUICK_MS) }.getOrNull()
            } else null

            val combinedInfo = listOfNotNull(
                profileName?.takeIf { it != "?" }?.let { "[$it]" },
                atiResp?.takeIf { it.isNotBlank() },
                vtiResp?.takeIf { it.isNotBlank() && !it.contains("?") }
            ).joinToString(" | ").trim()

            // Step 3: Verify car answers
            _sessionState.value = _sessionState.value.copy(statusMessage = "Verifying car connection...")
            ElmProtocol.verifyCar(conn)

            // Empirical physical-ATSH test (spares cheap clones from 50+ futile physical probes)
            val physicalSupported = if (useSimulator) {
                false
            } else {
                ElmProtocol.detectPhysicalAtsh(conn)
            }
            val capable = physicalSupported ||
                combinedInfo.contains("STN", ignoreCase = true) ||
                combinedInfo.contains("vLinker", ignoreCase = true) ||
                combinedInfo.contains("Vgate", ignoreCase = true)

            _sessionState.value = _sessionState.value.copy(
                adapterInfo = combinedInfo.ifBlank { null },
                isVLinkerCapable = capable
            )

            // Step 4: Initial coolant probe to determine mode (cold <= 40°C or warm)
            var initialCoolant: Double? = null
            for (attempt in 1..SessionConstants.MAX_INIT_PROBE_ATTEMPTS) {
                val bytes = ElmProtocol.queryMode01(conn, "05", 1)
                if (bytes != null) {
                    initialCoolant = Sensors.decode("coolant", bytes)
                    break
                }
                delay(300)
            }
            val mode = if (initialCoolant != null && initialCoolant <= VehicleConstants.COLD_START_MAX_COOLANT_C) "cold" else "warm"

            // Step 5: Read vehicle identity (Mode 09) and resolve vehicle profile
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
            )
            capProbe.supported.forEach { (k, v) -> customPidsMap[k] = v }

            // Step 6: Create storage files and DB record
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

            // Write initial meta immediately so session is tracked even if hard-killed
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
                    metaJson = Gson().toJson(currentMeta)
                )
            )

            val misfires = if (capProbe.supported.containsKey("700:2210A5")) {
                ElmProtocol.readMisfireStats(conn)
            } else null

            _sessionState.value = _sessionState.value.copy(
                mode = effectiveMode,
                profileId = activeProfile.id,
                detectedProfileId = detectedProfile?.id,
                capabilityLog = capProbe.logs,
                misfireStats = misfires,
                statusMessage = "Logging (${activeProfile.shortLabel} · $effectiveMode from ${initialCoolant ?: "—"}°C)"
            )

            // Step 7: Sampling loop (with soft BLE auto-reconnect for cheap clones)
            var sessionTs = 0.0
            var cvtAttempts = 0
            var cvtSupported = activeProfile.cvtProbe
            var cooldownAfterWarmStartTs: Double? = null
            var multiEnabled = true
            var multiFails = 0
            var consecutiveFailures = 0
            var reconnects = 0

            while (serviceScope.isActive) {
                val loopStart = System.currentTimeMillis()
                val activeConn = conn ?: break

                val sampleMap = HashMap<String, Double?>(Sensors.POLL_LIST.size)
                var multiResult: Map<String, List<Int>>? = null
                if (multiEnabled) {
                    multiResult = try {
                        ElmProtocol.queryMulti(activeConn, Sensors.POLL_LIST)
                    } catch (_: ElmException) {
                        null
                    }
                    if (multiResult != null) {
                        multiFails = 0
                        consecutiveFailures = 0
                    } else {
                        multiFails++
                        if (multiFails >= 3) {
                            multiEnabled = false
                        }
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
                            ElmProtocol.queryMode01(activeConn, spec.pidHex, spec.expectedBytes)
                        } catch (_: ElmException) {
                            null
                        }
                        sampleMap[spec.name] = if (bytes != null) Sensors.decode(spec.name, bytes) else null
                        if (bytes == null) {
                            consecutiveFailures++
                        } else {
                            consecutiveFailures = 0
                        }
                        if (consecutiveFailures >= SessionConstants.MAX_CONSECUTIVE_FAILURES || !activeConn.isConnected()) {
                            break
                        }
                    }
                }

                val linkLost = !activeConn.isConnected() || consecutiveFailures >= SessionConstants.MAX_CONSECUTIVE_FAILURES
                if (linkLost && !useSimulator) {
                    reconnects++
                    if (reconnects > SessionConstants.MAX_RECONNECTS) {
                        throw ElmException("BLE connection kept dropping (gave up after ${SessionConstants.MAX_RECONNECTS} reconnects)")
                    }
                    _sessionState.value = _sessionState.value.copy(
                        statusMessage = "Link dropped — reconnecting ($reconnects/${SessionConstants.MAX_RECONNECTS})..."
                    )
                    runCatching { activeConn.close() }
                    activeConnection = null
                    delay(SessionConstants.RECONNECT_DELAY_MS)

                    val (reconnected, _, _) = openAdapterConnection(deviceAddress, transport)
                    conn = reconnected
                    activeConnection = reconnected
                    ElmProtocol.initAdapter(reconnected)
                    ElmProtocol.verifyCar(reconnected)
                    consecutiveFailures = 0
                    continue
                }

                // CVT temperature probe
                var cvtTemp: Double? = null
                var cvtRaw: String? = null
                if (cvtSupported && cvtAttempts < SessionConstants.MAX_CVT_PROBE_ATTEMPTS) {
                    cvtAttempts++
                    val cvtPair = try {
                        ElmProtocol.probeCvt(activeConn)
                    } catch (_: ElmException) {
                        Pair(null, null)
                    }
                    cvtTemp = cvtPair.first
                    cvtRaw = cvtPair.second
                    if (cvtPair.second == null && cvtAttempts >= SessionConstants.MAX_CVT_PROBE_ATTEMPTS) {
                        cvtSupported = false
                    }
                }

                val currentCoolant = sampleMap["coolant"]

                // Check warm-up detection (>= 80°C)
                if (currentCoolant != null && currentCoolant >= VehicleConstants.WARMED_UP_MIN_COOLANT_C && warmAtS == null) {
                    warmAtS = sessionTs
                    cooldownAfterWarmStartTs = sessionTs
                }

                // Calculate warming rate °C/min over the last 60 seconds
                if (currentCoolant != null) {
                    sampleHistoryForRate.addLast(Pair(sessionTs, currentCoolant))
                    while (sampleHistoryForRate.isNotEmpty() && (sessionTs - sampleHistoryForRate.first().first) > SessionConstants.RATE_CALC_WINDOW_S) {
                        sampleHistoryForRate.removeFirst()
                    }
                }
                val rate = if (currentCoolant != null && sampleHistoryForRate.size >= 2) {
                    val old = sampleHistoryForRate.first()
                    val dtMinutes = (sessionTs - old.first) / 60.0
                    if (dtMinutes >= SessionConstants.RATE_CALC_MIN_INTERVAL_MIN) (currentCoolant - old.second) / dtMinutes else null
                } else null

                // Build unified sample
                val sample = SensorSample.fromPollMap(sessionTs, sampleMap, cvtTemp, cvtRaw)

                fileManager.writeCsvRow(csvWriter, sample)
                totalRows++

                // Immediate DB write on every 1 Hz sample (zero buffering, immune to kill/power-loss)
                database.sampleDao().insertSample(sample.toEntity(sessionId))

                _sessionState.value = _sessionState.value.copy(
                    isWarmedUp = warmAtS != null,
                    warmAtSeconds = warmAtS,
                    lastSample = sample,
                    warmUpRateCPerMin = rate,
                    rowCount = totalRows,
                    statusMessage = "Logging: ${sample.coolant?.let { "${it.toInt()}°C" } ?: "—"} | ${sample.rpm?.toInt() ?: "—"} RPM"
                )

                updateNotificationText(
                    "Coolant: ${sample.coolant?.toInt() ?: "—"}°C | RPM: ${sample.rpm?.toInt() ?: "—"} | " +
                    "LTFT: ${sample.ltft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "—"}"
                )

                // Check completion after 60s cooldown tail
                if (cooldownAfterWarmStartTs != null && (sessionTs - cooldownAfterWarmStartTs) >= SessionConstants.WARM_COOLDOWN_TAIL_S) {
                    break
                }

                if (sessionTs >= SessionConstants.MAX_SESSION_DURATION_S) {
                    break
                }

                sessionTs += 1.0
                val elapsedLoop = System.currentTimeMillis() - loopStart
                val sleepWait = SessionConstants.SAMPLE_INTERVAL_MS - elapsedLoop
                if (sleepWait > 0) delay(sleepWait)
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            abortReason = e.message ?: "Unknown error"
            _sessionState.value = _sessionState.value.copy(error = abortReason)
        } finally {
            activeConnection = null
            try {
                csvWriter?.close()

                val dtcMap = if (conn?.isConnected() == true) {
                    ElmProtocol.readDtc(conn)
                } else emptyMap()

                val completed = (abortReason == null && warmAtS != null)
                val finishedMeta = currentMeta?.copy(
                    warmAtS = warmAtS,
                    completed = completed,
                    dtc = dtcMap,
                    rows = totalRows,
                    finishedAt = isoFormat.format(Date()),
                    aborted = abortReason
                )

                if (metaFile != null && finishedMeta != null) {
                    fileManager.writeMeta(metaFile, finishedMeta)
                }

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
                            metaJson = Gson().toJson(finishedMeta)
                        )
                    )
                }

                try {
                    conn?.send(ElmConstants.CMD_RESET, settleWaitMs = ElmConstants.DELAY_RESET_SETTLE_MS, timeoutMs = 1000L)
                } catch (_: Exception) {}

                conn?.close()
            } catch (_: Exception) {}

            _sessionState.value = _sessionState.value.copy(
                isRunning = false,
                statusMessage = if (abortReason != null) "Aborted: $abortReason" else "Session finished & saved"
            )

            if (wakeLock?.isHeld == true) wakeLock?.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun updateNotificationText(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        loggingJob?.cancel()
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "obd_logging_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
