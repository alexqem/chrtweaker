package com.alexqem.chr.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alexqem.chr.R
import com.alexqem.chr.core.tweaks.EcuTweaks
import com.alexqem.chr.core.tweaks.TweakSpec
import com.alexqem.chr.ui.TweakUiState
import com.alexqem.chr.ui.theme.*

@Composable
fun EcuTweaksTab(
    selectedLanguage: String,
    isVLinker: Boolean,
    isSim: Boolean,
    tweakStatus: TweakUiState?,
    tweakStates: Map<String, Boolean>,
    tweakSupported: Map<String, Boolean>,
    tweakLogs: List<String>,
    onRefreshTweaks: () -> Unit,
    onRunTweak: (TweakSpec, Boolean) -> Unit,
    onDismissStatus: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val fullAccess = isVLinker || isSim
    val isPending = tweakStatus is TweakUiState.Pending
    val visibleTweaks = remember(selectedLanguage, fullAccess) {
        EcuTweaks.ALL.filter { fullAccess || !it.requiresVLinker }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(if (fullAccess) OkGreen.copy(alpha = 0.12f) else WarnAmber.copy(alpha = 0.12f))
                .border(1.dp, if (fullAccess) OkGreen else WarnAmber, RoundedCornerShape(8.dp))
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (fullAccess) stringResource(R.string.tweaks_full_access) else stringResource(R.string.tweaks_limited),
                fontSize = 12.sp,
                color = if (fullAccess) OkGreen else WarnAmber,
                modifier = Modifier.weight(1f)
            )
            if (fullAccess) {
                TextButton(onClick = onRefreshTweaks, enabled = !isPending) {
                    Text(stringResource(R.string.tweak_refresh), fontSize = 12.sp, color = CoolantBlue)
                }
            }
        }

        if (tweakStatus != null) {
            val (bannerColor, prefix, msg) = when (tweakStatus) {
                is TweakUiState.Pending -> Triple(CoolantBlue, "⏳ ", tweakStatus.message)
                is TweakUiState.Success -> Triple(OkGreen, "✅ ", tweakStatus.message)
                is TweakUiState.Error -> Triple(DangerRed, "❌ ", tweakStatus.message)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(bannerColor.copy(alpha = 0.15f))
                    .border(1.dp, bannerColor, RoundedCornerShape(8.dp))
                    .padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = prefix + msg, fontSize = 12.sp, color = bannerColor, modifier = Modifier.weight(1f))
                if (tweakStatus !is TweakUiState.Pending) {
                    TextButton(onClick = onDismissStatus) { Text("OK", fontSize = 12.sp) }
                }
            }
        }

        visibleTweaks.forEach { spec ->
            val checked = tweakStates[spec.id] ?: false
            val isSupported = tweakSupported[spec.id] ?: true
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(CardBg)
                    .border(1.dp, BorderLine, RoundedCornerShape(10.dp))
                    .graphicsLayer { alpha = if (isSupported) 1f else 0.45f }
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(spec.title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                    Text(
                        if (isSupported) spec.description else stringResource(R.string.tweak_unsupported),
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                    if (!spec.verified) {
                        Text(stringResource(R.string.tweak_unverified), fontSize = 12.sp, color = WarnAmber)
                    }
                    Text("${spec.ecu} · ${spec.protocol}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = ChartTick)
                }
                if (spec.isSwitch) {
                    Switch(
                        checked = checked,
                        enabled = !isPending && isSupported,
                        onCheckedChange = { onRunTweak(spec, it) }
                    )
                } else {
                    Button(
                        enabled = !isPending && isSupported,
                        onClick = { onRunTweak(spec, true) },
                        colors = ButtonDefaults.buttonColors(containerColor = CardBgElevated, contentColor = TextPrimary),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(stringResource(R.string.btn_run), fontSize = 12.sp)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CardBg)
                .border(1.dp, BorderLine, RoundedCornerShape(10.dp))
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Protocol Debug Log", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                TextButton(onClick = { clipboard.setText(AnnotatedString(tweakLogs.joinToString("\n"))) }) {
                    Text(stringResource(R.string.btn_copy_log), fontSize = 12.sp, color = CoolantBlue)
                }
            }
            Text(
                text = if (tweakLogs.isEmpty()) stringResource(R.string.tweaks_log_empty) else tweakLogs.joinToString("\n"),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = TextPrimary,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BgDark, RoundedCornerShape(6.dp))
                    .padding(8.dp)
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}
