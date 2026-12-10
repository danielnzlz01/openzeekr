package com.openzeekr.app.btautosentry

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.ui.StudioButton
import com.openzeekr.app.ui.StudioButtonStyle
import com.openzeekr.app.ui.StudioCard
import com.openzeekr.app.ui.StudioDivider
import com.openzeekr.app.ui.StudioNavRow
import com.openzeekr.app.ui.StudioNote
import com.openzeekr.app.ui.StudioSlider
import com.openzeekr.app.ui.StudioSwitchRow
import com.openzeekr.app.ui.brandSwitchColors
import com.openzeekr.app.ui.theme.Brand
import kotlin.math.roundToInt

/**
 * Self-contained Security-tab UI for **Bluetooth-Disconnect Auto-Sentry (No DK)**.
 *
 * Renders both the Studio (`Brand.isStudio`) and Classic looks so `SecurityScreen.kt` needs only
 * a single-line call site.
 */
@Composable
fun BtAutoSentrySection(deps: Deps, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember(context) { BtAutoSentryStore.get(context) }
    val btCfg by store.state.collectAsState()
    val appCfg by deps.config.config.collectAsState()

    var hasBtPerm by remember { mutableStateOf(BtAutoSentryStore.hasBluetoothConnectPermission(context)) }
    var bondedList by remember(hasBtPerm) { mutableStateOf(BtAutoSentryStore.bondedDevices(context)) }
    var showDevicePicker by remember { mutableStateOf(false) }
    var pendingOpenPickerAfterPerm by remember { mutableStateOf(false) }

    // Refresh permission + paired device list whenever returning from Android Settings.
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasBtPerm = BtAutoSentryStore.hasBluetoothConnectPermission(context)
                bondedList = BtAutoSentryStore.bondedDevices(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val granted = BtAutoSentryStore.hasBluetoothConnectPermission(context)
        hasBtPerm = granted
        bondedList = BtAutoSentryStore.bondedDevices(context)
        if (granted) {
            store.update { it.copy(enabled = true) }
            if (pendingOpenPickerAfterPerm) {
                pendingOpenPickerAfterPerm = false
                showDevicePicker = true
            }
        } else {
            pendingOpenPickerAfterPerm = false
        }
    }

    fun requestPermissions(openPickerOnGrant: Boolean = false) {
        pendingOpenPickerAfterPerm = openPickerOnGrant
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (perms.isEmpty()) {
            hasBtPerm = true
            store.update { it.copy(enabled = true) }
            com.openzeekr.app.carbridge.CarBridgeStore.get(context).recomputeDirtyState(context)
            if (openPickerOnGrant) showDevicePicker = true
        } else {
            permLauncher.launch(perms.toTypedArray())
        }
    }

    val onToggle: (Boolean) -> Unit = { wantOn ->
        if (wantOn && !hasBtPerm) {
            requestPermissions(openPickerOnGrant = false)
        } else {
            store.update { it.copy(enabled = wantOn) }
            com.openzeekr.app.carbridge.CarBridgeStore.get(context).recomputeDirtyState(context)
            if (wantOn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !com.openzeekr.app.resilience.AutomationStatusNotifier.canPost(context)
            ) {
                // Best-effort notification grant on Android 13+ so armed/skipped alerts are visible.
                permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        }
    }

    val onOpenPicker: () -> Unit = {
        hasBtPerm = BtAutoSentryStore.hasBluetoothConnectPermission(context)
        if (!hasBtPerm) {
            requestPermissions(openPickerOnGrant = true)
        } else {
            bondedList = BtAutoSentryStore.bondedDevices(context)
            showDevicePicker = true
        }
    }

    val autoMatched = remember(bondedList) { bondedList.firstOrNull { it.isZeekrNamed } }
    val selectedSummary = when {
        btCfg.deviceMac.isNotBlank() -> stringResource(
            R.string.bt_sentry_device_selected,
            btCfg.deviceName.ifBlank { btCfg.deviceMac },
            btCfg.deviceMac,
        )
        autoMatched != null -> stringResource(
            R.string.bt_sentry_device_auto_matched,
            autoMatched.name,
            autoMatched.address,
        )
        else -> stringResource(R.string.bt_sentry_device_auto)
    }

    val timeoutMinutes = (btCfg.lockWaitTimeoutSec / 60).coerceIn(2, 20)
    val checksCount = BtAutoSentryStore.countPlannedChecks(timeoutMinutes * 60)

    val onDelayChange: (Float) -> Unit = { raw ->
        val snapped = ((raw / 5f).roundToInt() * 5).coerceIn(
            BtAutoSentryStore.MIN_INITIAL_DELAY_SEC,
            BtAutoSentryStore.MAX_INITIAL_DELAY_SEC,
        )
        if (snapped != btCfg.initialDelaySec) store.update { it.copy(initialDelaySec = snapped) }
    }

    val onTimeoutMinutesChange: (Float) -> Unit = { raw ->
        val mins = raw.roundToInt().coerceIn(2, 20)
        val snappedSec = mins * 60
        if (snappedSec != btCfg.lockWaitTimeoutSec) store.update { it.copy(lockWaitTimeoutSec = snappedSec) }
    }

    val deviceShort = when {
        btCfg.deviceName.isNotBlank() -> btCfg.deviceName
        btCfg.deviceMac.isNotBlank() -> btCfg.deviceMac
        autoMatched != null -> autoMatched.name
        else -> stringResource(R.string.ui_drawer_auto_short)
    }
    val btDrawerSummary = stringResource(
        R.string.bt_sentry_drawer_summary_fmt,
        deviceShort,
        btCfg.initialDelaySec,
        timeoutMinutes,
    )

    if (Brand.isStudio) {
        StudioCard(modifier = modifier) {
            StudioSwitchRow(
                title = stringResource(R.string.bt_sentry_title),
                checked = btCfg.enabled,
                subtitle = stringResource(R.string.bt_sentry_sub),
                icon = Icons.Filled.Bluetooth,
                onCheckedChange = onToggle,
            )
            if (btCfg.enabled && !hasBtPerm) {
                StudioDivider()
                StudioNote(stringResource(R.string.bt_sentry_perm_needed), color = Brand.energy, icon = Icons.Outlined.Info)
                StudioButton(
                    text = stringResource(R.string.bt_sentry_grant_perm),
                    modifier = Modifier.fillMaxWidth(),
                    style = StudioButtonStyle.Tonal,
                    icon = Icons.Filled.Bluetooth,
                    onClick = { requestPermissions(openPickerOnGrant = false) },
                )
            }
            if (btCfg.enabled) {
                StudioDivider()
                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_BT_SENTRY_CFG,
                    title = stringResource(R.string.bt_sentry_drawer_title),
                    summary = btDrawerSummary,
                    defaultExpanded = !hasBtPerm,
                ) {
                    StudioNavRow(
                        title = stringResource(R.string.bt_sentry_device_label),
                        subtitle = selectedSummary,
                        icon = Icons.Filled.Bluetooth,
                        onClick = onOpenPicker,
                    )
                    StudioDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(R.string.bt_sentry_delay_label, btCfg.initialDelaySec),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.text,
                        )
                        Text(stringResource(R.string.bt_sentry_delay_sub), fontSize = 12.sp, color = Brand.muted)
                        StudioSlider(
                            value = btCfg.initialDelaySec.toFloat(),
                            onValueChange = onDelayChange,
                            modifier = Modifier.fillMaxWidth(),
                            valueRange = BtAutoSentryStore.MIN_INITIAL_DELAY_SEC.toFloat()..BtAutoSentryStore.MAX_INITIAL_DELAY_SEC.toFloat(),
                            steps = 10,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(R.string.bt_sentry_timeout_label, timeoutMinutes, checksCount),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Brand.text,
                        )
                        Text(stringResource(R.string.bt_sentry_timeout_sub), fontSize = 12.sp, color = Brand.muted)
                        StudioSlider(
                            value = timeoutMinutes.toFloat(),
                            onValueChange = onTimeoutMinutesChange,
                            modifier = Modifier.fillMaxWidth(),
                            valueRange = 2f..20f,
                            steps = 17,
                        )
                    }
                    StudioNote(
                        text = if (appCfg.sentryExclusionZones.isEmpty()) {
                            stringResource(R.string.bt_sentry_no_zones_hint)
                        } else {
                            stringResource(R.string.bt_sentry_zones_note)
                        },
                        icon = Icons.Outlined.Info,
                    )
                }
            }
        }
    } else {
        Column(modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.bt_sentry_title), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(stringResource(R.string.bt_sentry_sub), color = Brand.muted, fontSize = 12.sp)
                }
                Switch(
                    checked = btCfg.enabled,
                    onCheckedChange = onToggle,
                    colors = brandSwitchColors(Brand.good),
                )
            }
            if (btCfg.enabled && !hasBtPerm) {
                Text(stringResource(R.string.bt_sentry_perm_needed), color = Brand.crit, fontSize = 12.sp)
                OutlinedButton(onClick = { requestPermissions(openPickerOnGrant = false) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.bt_sentry_grant_perm))
                }
            }
            if (btCfg.enabled) {
                com.openzeekr.app.ui.PersistentCollapsibleDrawer(
                    storageKey = com.openzeekr.app.ui.UiCollapseStore.KEY_SEC_BT_SENTRY_CFG,
                    title = stringResource(R.string.bt_sentry_drawer_title),
                    summary = btDrawerSummary,
                    defaultExpanded = !hasBtPerm,
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Brand.surface2)
                            .clickable(onClick = onOpenPicker)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(stringResource(R.string.bt_sentry_device_label), fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text(selectedSummary, color = Brand.muted, fontSize = 12.sp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.bt_sentry_delay_label, btCfg.initialDelaySec), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.bt_sentry_delay_sub), color = Brand.muted, fontSize = 11.5.sp)
                        Slider(
                            value = btCfg.initialDelaySec.toFloat(),
                            onValueChange = onDelayChange,
                            valueRange = BtAutoSentryStore.MIN_INITIAL_DELAY_SEC.toFloat()..BtAutoSentryStore.MAX_INITIAL_DELAY_SEC.toFloat(),
                            steps = 10,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(R.string.bt_sentry_timeout_label, timeoutMinutes, checksCount),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(stringResource(R.string.bt_sentry_timeout_sub), color = Brand.muted, fontSize = 11.5.sp)
                        Slider(
                            value = timeoutMinutes.toFloat(),
                            onValueChange = onTimeoutMinutesChange,
                            valueRange = 2f..20f,
                            steps = 17,
                        )
                    }
                    Text(
                        if (appCfg.sentryExclusionZones.isEmpty()) {
                            stringResource(R.string.bt_sentry_no_zones_hint)
                        } else {
                            stringResource(R.string.bt_sentry_zones_note)
                        },
                        color = Brand.faint,
                        fontSize = 11.5.sp,
                    )
                }
            }
        }
    }

    if (showDevicePicker) {
        PairedBtDevicePickerDialog(
            devices = bondedList,
            selectedMac = btCfg.deviceMac,
            onDismiss = { showDevicePicker = false },
            onSelect = { mac, name ->
                store.update { it.copy(deviceMac = mac, deviceName = name) }
                showDevicePicker = false
            },
        )
    }
}

@Composable
private fun PairedBtDevicePickerDialog(
    devices: List<BondedBtDevice>,
    selectedMac: String,
    onDismiss: () -> Unit,
    onSelect: (mac: String, name: String) -> Unit,
) {
    val autoSelected = selectedMac.isBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (Brand.isStudio) Brand.surface else AlertDialogDefaults.containerColor,
        title = { Text(stringResource(R.string.bt_sentry_device_picker_title)) },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(
                            selected = autoSelected,
                            role = Role.RadioButton,
                            onClick = { onSelect("", "") },
                        )
                        .padding(vertical = 8.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RadioButton(selected = autoSelected, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.bt_sentry_device_auto_option), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(stringResource(R.string.bt_sentry_device_auto_hint), color = Brand.muted, fontSize = 12.sp)
                    }
                }

                if (devices.isEmpty()) {
                    Text(
                        stringResource(R.string.bt_sentry_device_none_paired),
                        color = Brand.muted,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                    )
                } else {
                    devices.forEach { dev ->
                        val isSel = selectedMac.equals(dev.address, ignoreCase = true)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .selectable(
                                    selected = isSel,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(dev.address, dev.name) },
                                )
                                .padding(vertical = 8.dp, horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(selected = isSel, onClick = null)
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                Text(dev.address, color = Brand.muted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.sec_close)) }
        },
    )
}
