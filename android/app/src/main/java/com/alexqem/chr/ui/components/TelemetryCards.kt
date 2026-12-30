package com.alexqem.chr.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alexqem.chr.R
import com.alexqem.chr.core.common.VehicleConstants
import com.alexqem.chr.core.elm.ElmProtocol
import com.alexqem.chr.core.model.SensorSample
import com.alexqem.chr.core.model.VehicleProfile
import com.alexqem.chr.service.LiveSessionState
import com.alexqem.chr.ui.theme.*
import java.util.Locale

@Composable
fun SessionHeaderPills(state: LiveSessionState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val modeText = when {
            !state.isRunning -> stringResource(R.string.pill_waiting)
            state.mode == "cold" -> stringResource(R.string.pill_cold)
            else -> stringResource(R.string.pill_warm)
        }
        Pill(text = modeText, color = if (state.mode == "cold") ColdBlue else WarnAmber)

        val connText = when {
            state.isSim -> stringResource(R.string.ctrl_sim).uppercase()
            state.isRunning -> stringResource(R.string.pill_online)
            else -> stringResource(R.string.pill_offline)
        }
        Pill(text = connText, color = if (state.isRunning) OkGreen else TextSecondary)

        Spacer(modifier = Modifier.weight(1f))

        val ts = state.lastSample?.ts?.toInt() ?: 0
        Text(
            text = String.format(Locale.US, "%02d:%02d", ts / 60, ts % 60),
            color = TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp
        )
    }
}

@Composable
fun TelemetryCardsGrid(state: LiveSessionState, profile: VehicleProfile, history: List<SensorSample>) {
    val sample = state.lastSample
    val hasOil = sample?.oilTemp != null || history.any { it.oilTemp != null }
    val hasCatalyst = sample?.catalyst != null || history.any { it.catalyst != null }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val isWarm = (sample?.coolant ?: 0.0) >= VehicleConstants.WARMED_UP_MIN_COOLANT_C
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_coolant_title),
                sub = stringResource(R.string.card_coolant_sub, profile.thermostatMinC.toInt(), profile.thermostatMaxC.toInt()),
                value = sample?.coolant?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                unit = "°C",
                highlight = isWarm,
                highlightColor = OkGreen,
                icon = Icons.Default.Thermostat
            )
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_rate_title),
                sub = stringResource(R.string.card_rate_sub),
                value = state.warmUpRateCPerMin?.let { String.format(Locale.US, "%+.1f", it) } ?: "—",
                unit = stringResource(R.string.card_rate_unit),
                highlight = false,
                icon = Icons.Default.Speed
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val rpmVal = sample?.rpm ?: 0.0
            val isIdleHigh = rpmVal > profile.idleMaxRpm && (sample?.coolant ?: 0.0) >= VehicleConstants.WARMED_UP_MIN_COOLANT_C
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_engine_title),
                sub = stringResource(R.string.card_engine_sub, profile.idleMinRpm.toInt(), profile.idleMaxRpm.toInt()),
                value = sample?.rpm?.let { String.format(Locale.US, "%.0f", it) } ?: "—",
                unit = "rpm",
                highlight = isIdleHigh,
                highlightColor = WarnAmber,
                icon = Icons.Default.ElectricCar
            )
            if (hasOil) {
                StatCard(
                    modifier = Modifier.weight(1f),
                    title = stringResource(R.string.card_oil_title),
                    sub = "oil_temp",
                    value = sample?.oilTemp?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                    unit = "°C",
                    highlight = false,
                    icon = Icons.Default.OilBarrel
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val loopLabel = when (sample?.fuelStatus?.toInt()) {
                1 -> stringResource(R.string.card_loop_open_warm)
                2 -> "CLOSED"
                4 -> stringResource(R.string.card_loop_open_load)
                else -> "—"
            }
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_loop_title),
                sub = "fuel_status",
                value = loopLabel,
                unit = "",
                highlight = sample?.fuelStatus == 2.0,
                highlightColor = OkGreen,
                icon = Icons.Default.Loop,
                valueFontSize = 13.sp
            )
            if (hasCatalyst) {
                StatCard(
                    modifier = Modifier.weight(1f),
                    title = stringResource(R.string.card_catalyst_title),
                    sub = "light-off ~350 °C",
                    value = sample?.catalyst?.let { String.format(Locale.US, "%.0f", it) } ?: "—",
                    unit = "°C",
                    highlight = false,
                    icon = Icons.Default.LocalFireDepartment
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val stftStr = sample?.stft?.let { String.format(Locale.US, "%+.1f", it) } ?: "—"
            val ltftStr = sample?.ltft?.let { String.format(Locale.US, "%+.1f", it) } ?: "—"
            val ltftWarn = (sample?.ltft ?: 0.0) > VehicleConstants.TRIM_NORMAL_LIMIT_PCT ||
                (sample?.ltft ?: 0.0) < -VehicleConstants.TRIM_NORMAL_LIMIT_PCT
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_trims_title),
                sub = "STFT / LTFT",
                value = "$stftStr / $ltftStr",
                unit = "%",
                highlight = ltftWarn,
                highlightColor = WarnAmber,
                icon = Icons.Default.Tune
            )
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_voltage_title),
                sub = stringResource(R.string.card_voltage_sub),
                value = sample?.voltage?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                unit = "V",
                highlight = false,
                icon = Icons.Default.BatteryChargingFull
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_maf_title),
                sub = stringResource(R.string.card_maf_sub),
                value = sample?.maf?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                unit = "g/s",
                highlight = false,
                icon = Icons.Default.Air
            )
            StatCard(
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.card_iat_title),
                sub = stringResource(R.string.card_iat_sub),
                value = sample?.iat?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                unit = "°C",
                highlight = false,
                icon = Icons.Default.DeviceThermostat
            )
        }
    }
}

@Composable
fun StatCard(
    modifier: Modifier = Modifier,
    title: String,
    sub: String,
    value: String,
    unit: String,
    highlight: Boolean,
    highlightColor: Color = OkGreen,
    icon: ImageVector,
    valueFontSize: TextUnit = 14.sp
) {
    Card(
        modifier = modifier.border(1.dp, if (highlight) highlightColor else BorderLine, RoundedCornerShape(12.dp)),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Icon(icon, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(16.dp))
            }
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    color = if (highlight) highlightColor else TextPrimary,
                    fontSize = valueFontSize,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
                if (unit.isNotBlank()) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(unit, color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 1.dp))
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(sub, color = TextSecondary, fontSize = 12.sp)
        }
    }
}

@Composable
fun Pill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(color.copy(alpha = 0.15f))
            .border(1.dp, color.copy(alpha = 0.4f), RoundedCornerShape(99.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text = text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun MisfireBanner(misfires: ElmProtocol.MisfireStats, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CardBg)
            .border(1.dp, if (misfires.totalAllCylinders > 0) WarnAmber else BorderLine, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(stringResource(R.string.misfire_card_title), color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.misfire_card_sub), color = TextSecondary, fontSize = 12.sp)
        }
        Text(
            text = misfires.totalAllCylinders.toString(),
            color = if (misfires.totalAllCylinders > 0) WarnAmber else OkGreen,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
fun CapabilityLogCard(capabilityLog: List<String>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(CardBg)
            .border(1.dp, BorderLine, RoundedCornerShape(8.dp))
            .padding(10.dp)
    ) {
        Text("ECU Probe Log", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = capabilityLog.joinToString("\n"),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = TextPrimary
        )
    }
}

@Composable
fun ControlPanel(
    state: LiveSessionState,
    useSimulator: Boolean,
    selectedDeviceName: String,
    onToggleSimulator: (Boolean) -> Unit,
    onSelectDeviceClick: () -> Unit,
    onStartSession: () -> Unit,
    onStopSession: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderLine, RoundedCornerShape(14.dp)),
        colors = CardDefaults.cardColors(containerColor = CardBg)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(stringResource(R.string.ctrl_title), color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(stringResource(R.string.ctrl_sim), color = TextPrimary, fontWeight = FontWeight.Medium)
                    Text(stringResource(R.string.ctrl_sim_sub), color = TextSecondary, fontSize = 12.sp)
                }
                Switch(checked = useSimulator, onCheckedChange = onToggleSimulator, enabled = !state.isRunning)
            }

            if (!useSimulator) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onSelectDeviceClick,
                    enabled = !state.isRunning,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(selectedDeviceName, maxLines = 1)
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Button(
                onClick = { if (state.isRunning) onStopSession() else onStartSession() },
                modifier = Modifier.fillMaxWidth().height(50.dp),
                colors = ButtonDefaults.buttonColors(containerColor = if (state.isRunning) DangerRed else OkGreen),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(
                    imageVector = if (state.isRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = null
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (state.isRunning) stringResource(R.string.btn_stop_session) else stringResource(R.string.btn_start_session),
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = Color.White
                )
            }

            if (state.statusMessage.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = state.statusMessage,
                    color = TextSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
            }
        }
    }
}
