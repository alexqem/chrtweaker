package com.alexqem.chr.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alexqem.chr.R
import com.alexqem.chr.core.ble.AdapterTransport
import com.alexqem.chr.core.ble.DiscoveredBleDevice
import com.alexqem.chr.core.common.LocaleHelper
import com.alexqem.chr.core.elm.ElmProtocol
import com.alexqem.chr.core.model.VehicleProfileRegistry
import com.alexqem.chr.ui.theme.*

@Composable
fun LanguageSelectorMenu(
    selectedLanguage: String,
    onSelectLanguage: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
        ) {
            Text(
                text = LocaleHelper.badgeLabel(selectedLanguage),
                color = TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace
            )
            Icon(
                Icons.Default.ArrowDropDown,
                contentDescription = stringResource(R.string.lang_select_desc),
                tint = TextSecondary,
                modifier = Modifier.size(16.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(CardBg)
        ) {
            listOf(
                "en" to R.string.lang_en,
                "ja" to R.string.lang_ja,
                "ru" to R.string.lang_ru
            ).forEach { (code, labelRes) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(labelRes),
                            color = if (selectedLanguage == code) AccentBlue else TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (selectedLanguage == code) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    onClick = {
                        onSelectLanguage(code)
                        expanded = false
                    }
                )
            }
        }
    }
}

@Composable
fun AdapterPickerDialog(
    includeAllBle: Boolean,
    isScanning: Boolean,
    discoveredDevices: List<DiscoveredBleDevice>,
    onToggleIncludeAllBle: (Boolean) -> Unit,
    onSelectDevice: (DiscoveredBleDevice) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ble_picker_title), color = TextPrimary) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ble_include_all), color = TextSecondary, fontSize = 12.sp)
                    Switch(checked = includeAllBle, onCheckedChange = onToggleIncludeAllBle)
                }
                if (isScanning) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), color = AccentBlue)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.ble_scanning), color = TextSecondary, fontSize = 13.sp)
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
                if (discoveredDevices.isEmpty() && !isScanning) {
                    Text(stringResource(R.string.ble_none_found), color = TextSecondary)
                }
                LazyColumn(modifier = Modifier.heightIn(max = 240.dp)) {
                    items(discoveredDevices) { dev ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelectDevice(dev)
                                    onDismiss()
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(dev.name, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                                Text(dev.address, color = TextSecondary, fontSize = 12.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                val transportLabel = if (dev.transport == AdapterTransport.CLASSIC_SPP) "BT SPP" else "BLE"
                                Badge(containerColor = if (dev.transport == AdapterTransport.CLASSIC_SPP) WarnAmber else AccentBlue) {
                                    Text(transportLabel, color = BgDark, fontSize = 12.sp)
                                }
                                if (dev.score >= 2) {
                                    Badge(containerColor = OkGreen) { Text("OBD", color = BgDark, fontSize = 12.sp) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.btn_close)) } },
        containerColor = CardBg
    )
}

@Composable
fun ProfilePickerDialog(
    selectedProfileId: String,
    onSelectProfile: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.profile_dialog_title), color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val isAuto = selectedProfileId == VehicleProfileRegistry.AUTO_PROFILE_ID
                ProfileRow(
                    title = stringResource(R.string.profile_auto_title),
                    subtitle = stringResource(R.string.profile_auto_sub),
                    selected = isAuto,
                    onClick = {
                        onSelectProfile(VehicleProfileRegistry.AUTO_PROFILE_ID)
                        onDismiss()
                    }
                )
                VehicleProfileRegistry.all().forEach { prof ->
                    ProfileRow(
                        title = prof.shortLabel,
                        subtitle = prof.label,
                        selected = selectedProfileId == prof.id,
                        onClick = {
                            onSelectProfile(prof.id)
                            onDismiss()
                        }
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.btn_close)) } },
        containerColor = CardBg
    )
}

@Composable
private fun ProfileRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) AccentBlue.copy(alpha = 0.15f) else BgDark)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text(subtitle, color = TextSecondary, fontSize = 12.sp)
        }
        if (selected) Icon(Icons.Default.Check, contentDescription = null, tint = AccentBlue)
    }
}

@Composable
fun MisfireDialog(misfires: ElmProtocol.MisfireStats, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.misfire_dialog_title), color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.misfire_total, misfires.totalAllCylinders),
                    color = TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
                misfires.cyl1?.let {
                    Text(stringResource(R.string.misfire_cyl1, it), color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                misfires.underLoad?.let {
                    Text(stringResource(R.string.misfire_load, it), color = TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.btn_close)) } },
        containerColor = CardBg
    )
}

@Composable
fun LtftTrendDialog(report: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("LTFT Adaptation Trend", color = TextPrimary) },
        text = {
            Text(
                text = report,
                color = TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        containerColor = CardBg
    )
}
