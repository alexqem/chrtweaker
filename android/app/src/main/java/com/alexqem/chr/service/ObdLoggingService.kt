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
import com.alexqem.chr.core.database.ChrDatabase
import com.alexqem.chr.core.elm.ElmConnection
import com.alexqem.chr.core.model.VehicleProfileRegistry
import com.alexqem.chr.core.storage.SessionFileManager
import com.alexqem.chr.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Foreground Android Service hosting WakeLock, persistent notification, and
 * transport factory; session polling & persistence live in [ObdSessionRunner].
 */
class ObdLoggingService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loggingJob: Job? = null

    private lateinit var sessionRunner: ObdSessionRunner
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var activeConnection: ElmConnection? = null

    private val _sessionState = MutableStateFlow(LiveSessionState())
    val sessionState: StateFlow<LiveSessionState> = _sessionState.asStateFlow()

    inner class LocalBinder : Binder() {
        fun getService(): ObdLoggingService = this@ObdLoggingService
    }

    class ObdNotConnectedException : IllegalStateException("OBD connection not active")

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChrLogger:ObdLoggingWakeLock")

        sessionRunner = ObdSessionRunner(
            fileManager = SessionFileManager(this),
            database = ChrDatabase.getDatabase(this),
            stateFlow = _sessionState,
            openAdapter = { addr, transport -> openAdapterConnection(addr, transport) },
            onActiveConnectionChanged = { activeConnection = it },
            onNotificationUpdate = { updateNotificationText(it) }
        )
    }

    suspend fun sendRawCommand(cmd: String): String {
        val c = activeConnection ?: throw ObdNotConnectedException()
        return c.send(cmd)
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
            try {
                sessionRunner.run(deviceAddress, useSimulator, profileId, transport)
            } finally {
                if (wakeLock?.isHeld == true) wakeLock?.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    fun stopLogging() {
        loggingJob?.cancel()
    }

    @SuppressLint("MissingPermission")
    private suspend fun openAdapterConnection(
        deviceAddress: String?,
        transport: AdapterTransport
    ): OpenedAdapter {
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
                OpenedAdapter(gattManager, devName, gattManager.boundProfileName)
            }
            AdapterTransport.CLASSIC_SPP -> {
                val sppManager = BluetoothSppManager(adapter, device)
                if (!sppManager.connect()) {
                    throw IllegalStateException("Failed to connect to Bluetooth SPP adapter $deviceAddress")
                }
                OpenedAdapter(sppManager, devName, sppManager.boundProfileName)
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OBD-II Capture Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows live vehicle telemetry and logging status"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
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

    private fun updateNotificationText(text: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        loggingJob?.cancel()
        runCatching { activeConnection?.close() }
        activeConnection = null
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "obd_logging_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
