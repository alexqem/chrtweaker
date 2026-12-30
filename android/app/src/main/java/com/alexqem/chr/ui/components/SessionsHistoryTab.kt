package com.alexqem.chr.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alexqem.chr.R
import com.alexqem.chr.core.database.SessionEntity
import com.alexqem.chr.core.model.SensorSample
import com.alexqem.chr.ui.TelemetryChartsSection
import com.alexqem.chr.ui.theme.*
import java.util.Locale

@Composable
fun SessionsHistoryTab(
    sessions: List<SessionEntity>,
    selectedSession: SessionEntity?,
    selectedSamples: List<SensorSample>,
    onSelectSession: (SessionEntity?) -> Unit,
    onShareSession: (SessionEntity) -> Unit
) {
    if (selectedSession != null) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { onSelectSession(null) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.btn_back_to_list), fontSize = 12.sp)
                }
                IconButton(onClick = { onShareSession(selectedSession) }) {
                    Icon(Icons.Default.Share, contentDescription = "Share session", tint = AccentBlue)
                }
            }
            Text(
                text = "${selectedSession.csvFile.removeSuffix(".csv")} · ${selectedSession.rows}",
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            if (selectedSamples.isEmpty()) {
                Text(stringResource(R.string.history_no_samples), color = TextSecondary, fontSize = 12.sp)
            } else {
                TelemetryChartsSection(history = selectedSamples)
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (sessions.isEmpty()) {
            Text(stringResource(R.string.history_empty), color = TextSecondary, fontSize = 13.sp)
        } else {
            sessions.forEach { session ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CardBg)
                        .border(1.dp, BorderLine, RoundedCornerShape(10.dp))
                        .clickable { onSelectSession(session) }
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = session.csvFile.removeSuffix(".csv"),
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        )
                        val coolantStr = session.startCoolantC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "—"
                        val warmStr = session.warmAtS?.let { stringResource(R.string.history_warm_fmt, it) } ?: ""
                        Text(
                            text = stringResource(R.string.history_row_sub_fmt, session.mode, coolantStr, session.rows, warmStr),
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                    IconButton(onClick = { onShareSession(session) }) {
                        Icon(Icons.Default.Share, contentDescription = "Share session", tint = CoolantBlue)
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}
