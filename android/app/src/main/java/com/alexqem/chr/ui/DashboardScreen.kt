package com.alexqem.chr.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alexqem.chr.R
import com.alexqem.chr.core.ble.AdapterTransport
import com.alexqem.chr.ui.components.*
import com.alexqem.chr.ui.theme.*
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onShareCsv: (File) -> Unit
) {
    val state by viewModel.sessionState.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val discoveredDevices by viewModel.discoveredDevices.collectAsState()
    val selectedDevice by viewModel.selectedDevice.collectAsState()
    val useSimulator by viewModel.useSimulator.collectAsState()
    val trendReport by viewModel.trendReport.collectAsState()
    val includeAllBle by viewModel.includeAllBle.collectAsState()
    val exportStatus by viewModel.exportStatus.collectAsState()
    val sampleHistory by viewModel.sampleHistory.collectAsState()
    val tweakStatus by viewModel.tweakStatus.collectAsState()
    val tweakStates by viewModel.tweakStates.collectAsState()
    val tweakSupported by viewModel.tweakSupported.collectAsState()
    val tweakLogs by viewModel.tweakLogs.collectAsState()
    val selectedProfileId by viewModel.selectedProfileId.collectAsState()
    val selectedLanguage by viewModel.selectedLanguage.collectAsState()
    val activeProfile by viewModel.activeProfile.collectAsState()
    val allSessions by viewModel.allSessions.collectAsState()
    val selectedHistorySession by viewModel.selectedHistorySession.collectAsState()
    val selectedHistorySamples by viewModel.selectedHistorySamples.collectAsState()

    var showDevicePicker by remember { mutableStateOf(false) }
    var showProfilePicker by remember { mutableStateOf(false) }
    var showMisfireDialog by remember { mutableStateOf(false) }
    var activeTab by remember { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(exportStatus) {
        val msg = exportStatus
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearExportStatus()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(enabled = !state.isRunning) { showProfilePicker = true }
                    ) {
                        Text(
                            activeProfile.shortLabel,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = TextPrimary,
                            maxLines = 1
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            Icons.Default.ArrowDropDown,
                            contentDescription = "Select vehicle profile",
                            tint = TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                },
                actions = {
                    LanguageSelectorMenu(
                        selectedLanguage = selectedLanguage,
                        onSelectLanguage = { viewModel.selectLanguage(it) }
                    )
                    IconButton(onClick = { viewModel.loadLtftTrends() }) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = "Trends", tint = AccentBlue)
                    }
                    IconButton(onClick = { viewModel.exportLogsToDownloads() }) {
                        Icon(Icons.Default.Download, contentDescription = "Download Logs (tar.gz)", tint = CoolantBlue)
                    }
                    IconButton(onClick = { viewModel.getLatestCsvFile()?.let(onShareCsv) }) {
                        Icon(Icons.Default.Share, contentDescription = "Share CSV", tint = TextSecondary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BgDark)
            )
        },
        containerColor = BgDark
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            val tabTitles = listOf(
                R.string.tab_telemetry,
                R.string.tab_tweaks,
                R.string.tab_hud,
                R.string.tab_history
            )
            TabRow(
                selectedTabIndex = activeTab,
                containerColor = CardBg,
                contentColor = TextPrimary,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            ) {
                tabTitles.forEachIndexed { idx, resId ->
                    Tab(
                        selected = activeTab == idx,
                        onClick = { activeTab = idx },
                        text = { Text(stringResource(resId), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))

            when (activeTab) {
                3 -> SessionsHistoryTab(
                    sessions = allSessions,
                    selectedSession = selectedHistorySession,
                    selectedSamples = selectedHistorySamples,
                    onSelectSession = { viewModel.selectHistorySession(it) },
                    onShareSession = { session -> viewModel.shareSessionBundle(session, onShareCsv) }
                )
                2 -> HudTab(state = state, profile = activeProfile, history = sampleHistory)
                1 -> EcuTweaksTab(
                    selectedLanguage = selectedLanguage,
                    isVLinker = viewModel.isVLinkerConnected(),
                    isSim = useSimulator,
                    tweakStatus = tweakStatus,
                    tweakStates = tweakStates,
                    tweakSupported = tweakSupported,
                    tweakLogs = tweakLogs,
                    onRefreshTweaks = { viewModel.refreshTweakStates() },
                    onRunTweak = { spec, enabled -> viewModel.runTweak(spec, enabled) },
                    onDismissStatus = { viewModel.clearTweakStatus() }
                )
                else -> {
                    SessionHeaderPills(state)
                    Spacer(modifier = Modifier.height(14.dp))
                    TelemetryCardsGrid(state, activeProfile, sampleHistory)

                    state.misfireStats?.let { misfires ->
                        Spacer(modifier = Modifier.height(10.dp))
                        MisfireBanner(misfires = misfires, onClick = { showMisfireDialog = true })
                    }
                    if (state.capabilityLog.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        CapabilityLogCard(capabilityLog = state.capabilityLog)
                    }

                    Spacer(modifier = Modifier.height(18.dp))
                    ControlPanel(
                        state = state,
                        useSimulator = useSimulator,
                        selectedDeviceName = selectedDevice?.let { dev ->
                            val tag = if (dev.transport == AdapterTransport.CLASSIC_SPP) "BT SPP" else "BLE"
                            "${dev.name} ($tag)"
                        } ?: stringResource(R.string.ctrl_no_device),
                        onToggleSimulator = { viewModel.setUseSimulator(it) },
                        onSelectDeviceClick = {
                            viewModel.startBleScan()
                            showDevicePicker = true
                        },
                        onStartSession = { viewModel.startSession() },
                        onStopSession = { viewModel.stopSession() }
                    )

                    Spacer(modifier = Modifier.height(24.dp))
                    TelemetryChartsSection(history = sampleHistory)
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }

    if (showDevicePicker) {
        AdapterPickerDialog(
            includeAllBle = includeAllBle,
            isScanning = isScanning,
            discoveredDevices = discoveredDevices,
            onToggleIncludeAllBle = { viewModel.toggleIncludeAllBle(it) },
            onSelectDevice = { viewModel.selectDevice(it) },
            onDismiss = { showDevicePicker = false }
        )
    }

    if (showProfilePicker) {
        ProfilePickerDialog(
            selectedProfileId = selectedProfileId,
            onSelectProfile = { viewModel.selectProfile(it) },
            onDismiss = { showProfilePicker = false }
        )
    }

    val misfiresForDialog = state.misfireStats
    if (showMisfireDialog && misfiresForDialog != null) {
        MisfireDialog(misfires = misfiresForDialog, onDismiss = { showMisfireDialog = false })
    }

    trendReport?.let { report ->
        LtftTrendDialog(report = report, onDismiss = { viewModel.clearTrendReport() })
    }
}
