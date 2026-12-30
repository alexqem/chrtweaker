package com.alexqem.chr.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alexqem.chr.R
import com.alexqem.chr.core.model.SensorSample
import com.alexqem.chr.core.model.VehicleProfile
import com.alexqem.chr.service.LiveSessionState
import com.alexqem.chr.ui.theme.*
import java.util.Locale

@Composable
fun HudTab(state: LiveSessionState, profile: VehicleProfile, history: List<SensorSample>) {
    val s = state.lastSample
    val hasOil = s?.oilTemp != null || history.any { it.oilTemp != null }
    val hasCvt = profile.cvtProbe && (s?.cvtTemp != null || history.any { it.cvtTemp != null })
    var isMirrored by rememberSaveable { mutableStateOf(false) }
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    fun fmt(v: Double?, digits: Int = 0): String =
        if (v != null && !v.isNaN()) String.format(Locale.US, "%.${digits}f", v) else "—"

    val coolantColor = when {
        s?.coolant == null -> TextSecondary
        s.coolant < 60.0 -> ColdBlue
        s.coolant in 82.0..95.0 -> OkGreen
        s.coolant > 100.0 -> DangerRed
        else -> WarnAmber
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(profile.shortLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                Text(stringResource(R.string.hud_keep_screen_on), fontSize = 12.sp, color = TextSecondary)
            }
            Button(
                onClick = { isMirrored = !isMirrored },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isMirrored) CoolantBlue.copy(alpha = 0.2f) else CardBgElevated,
                    contentColor = if (isMirrored) CoolantBlue else TextPrimary
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(if (isMirrored) stringResource(R.string.hud_mirror_on) else stringResource(R.string.hud_mirror_off), fontSize = 12.sp)
            }
        }

        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.graphicsLayer { scaleX = if (isMirrored) -1f else 1f }
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudGaugeCard(stringResource(R.string.hud_speed), fmt(s?.speed), "km/h", AccentBlue, Modifier.weight(1f))
                HudGaugeCard(stringResource(R.string.hud_rpm), fmt(s?.rpm), "RPM", RpmRed, Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudGaugeCard(stringResource(R.string.hud_coolant), fmt(s?.coolant, 1), "°C", coolantColor, Modifier.weight(1f))
                if (hasOil) {
                    HudGaugeCard(stringResource(R.string.hud_oil), fmt(s?.oilTemp, 1), "°C", OilAmber, Modifier.weight(1f))
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudGaugeCard("STFT", fmt(s?.stft, 1), "%", StftRose, Modifier.weight(1f))
                HudGaugeCard("LTFT", fmt(s?.ltft, 1), "%", LtftOrange, Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HudGaugeCard(stringResource(R.string.hud_voltage), fmt(s?.voltage, 2), "V", VoltTeal, Modifier.weight(1f))
                if (hasCvt) {
                    HudGaugeCard("CVT", fmt(s?.cvtTemp, 1), "°C", CatLime, Modifier.weight(1f))
                }
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
fun HudGaugeCard(label: String, value: String, unit: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(CardBg)
            .border(1.dp, BorderLine, RoundedCornerShape(12.dp))
            .padding(16.dp)
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
        Spacer(modifier = Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, fontSize = 32.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = accent)
            Spacer(modifier = Modifier.width(6.dp))
            Text(unit, fontSize = 13.sp, color = TextSecondary, modifier = Modifier.padding(bottom = 5.dp))
        }
    }
}
