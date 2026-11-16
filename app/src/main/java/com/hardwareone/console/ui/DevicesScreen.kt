package com.hardwareone.console.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hardwareone.console.ble.BatteryInfo
import com.hardwareone.console.ble.BleManager
import com.hardwareone.console.ble.ConnectionState
import com.hardwareone.console.ble.DeviceInfo
import com.hardwareone.console.ble.DiscoveredDevice
import com.hardwareone.console.ui.theme.LocalHwColors

private val CardShape = RoundedCornerShape(14.dp)

/**
 * Device pairing & selection — split out of the console. Scan, pick a device, connect/disconnect,
 * and see the live connection state. Flips to the Console via the header [PageToggle].
 */
@Composable
fun DevicesScreen(
    vm: ConsoleViewModel,
    battery: BatteryInfo?,
    onScanClicked: () -> Unit,
    onLogin: () -> Unit,
    nav: HeaderNav,
) {
    val hw = LocalHwColors.current
    val state by vm.connectionState.collectAsState()
    val devices by vm.scanResults.collectAsState()
    val authenticated by vm.authenticated.collectAsState()
    val currentUser by vm.currentUser.collectAsState()
    val deviceInfo by vm.deviceInfo.collectAsState()
    val pipeLink by vm.pipeConsoleAvailable.collectAsState()
    val attached by vm.attachedViaPipe.collectAsState()
    val awaitingPipe by vm.awaitingPipeLink.collectAsState()
    val pipeSessionNoLink by vm.pipeSessionNoLink.collectAsState()

    val ready = state is ConnectionState.Ready
    val scanning = state is ConnectionState.Scanning
    val connecting = state is ConnectionState.Connecting ||
        state is ConnectionState.DiscoveringServices ||
        state is ConnectionState.NegotiatingMtu ||
        state is ConnectionState.EnablingNotifications ||
        state is ConnectionState.Securing

    // Secure-handshake failure (device has no passphrase set, wrong passphrase, timeout…).
    // The console logs it, but on THIS page the connection card vanishes with the dropped
    // link and the attempt looks like it silently stopped — so pop the reason in a dialog.
    val secureFailure by vm.secureFailure.collectAsState()
    secureFailure?.let { reason ->
        AlertDialog(
            onDismissRequest = vm::dismissSecureFailure,
            confirmButton = { TextButton(onClick = vm::dismissSecureFailure) { Text("OK") } },
            title = { Text("Secure connection failed") },
            // Theme-surface colour (the dialog sits on the Material surface, not the app
            // gradient) so the text stays readable in both light and dark themes.
            text = { Text(reason, color = MaterialTheme.colorScheme.onSurface) },
        )
    }

    // Attaching over the phone link failed (no console there, the console off on the device, no
    // handshake reply, a setup step timed out, or the device ended the session). Same reasoning as
    // above: the card is gone.
    val attachFailure by vm.attachFailure.collectAsState()
    attachFailure?.let { reason ->
        AlertDialog(
            onDismissRequest = vm::clearAttachFailure,
            confirmButton = { TextButton(onClick = vm::clearAttachFailure) { Text("OK") } },
            title = { Text("Console not attached") },
            text = { Text(reason, color = MaterialTheme.colorScheme.onSurface) },
        )
    }

    Box(modifier = Modifier.fillMaxSize().background(Brush.linearGradient(hw.gradient))) {
        Box(
            modifier = Modifier.fillMaxSize().systemBarsPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header: switcher (nav hub) + settings.
                AppHeader(nav)

                // Only show the connection card once there's actually a device in play —
                // a fresh launch (idle/disconnected) shows just the action buttons.
                if (deviceInfo != null) {
                    // Connected but not logged in → tap the card to log in (biometric or dialog,
                    // same as the console LOGIN button).
                    ConnectionCard(
                        state, authenticated, currentUser, deviceInfo, battery,
                        onLogin = if (ready && !authenticated) onLogin else null,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PrimaryConnectionButton(state, attached, onScanClicked, vm::stopScan, vm::disconnect, vm::detachConsole)
                    // While the console last rode the pipe and its link is down (the pipe stopped or
                    // still reconnecting), RECONNECT has no target: its target is the pipe, and a
                    // direct connect is the wrong path (glasses mode reaches HardwareOne only through it).
                    if (!ready && !scanning && !connecting && !pipeSessionNoLink) {
                        SecondaryButton(vm::reconnect, "RECONNECT")
                    }
                }

                // The relay pipe holds a live link to HardwareOne: one tap puts the console on it.
                if (pipeLink && !ready && !connecting) PhoneLinkEntry(vm::attachConsole)

                when {
                    !ready && devices.isNotEmpty() -> DeviceList(devices, vm::connect)
                    scanning -> Text("Scanning…", color = hw.muted, style = MaterialTheme.typography.bodyMedium)
                    !ready && !connecting && !pipeLink -> Text(
                        text = when {
                            awaitingPipe ->
                                "Waiting for the phone link to reach HardwareOne. Tap SCAN for a direct connection."
                            pipeSessionNoLink ->
                                "Start the phone link to reattach the console, or tap SCAN for a direct connection."
                            else -> "Tap SCAN to find HardwareOne devices nearby."
                        },
                        color = hw.muted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    state: ConnectionState,
    authenticated: Boolean,
    user: String?,
    deviceInfo: DeviceInfo?,
    battery: BatteryInfo?,
    onLogin: (() -> Unit)? = null,
) {
    val hw = LocalHwColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(hw.cardBg)
            .border(1.dp, hw.cardBorder, CardShape)
            .then(if (onLogin != null) Modifier.clickable { onLogin() } else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Connection", color = hw.muted, style = MaterialTheme.typography.labelMedium)
        Text(
            text = statusLabel(state, authenticated, user, viaPipe = deviceInfo?.viaPipe == true),
            color = statusColor(state, hw),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (onLogin != null) {
            Text(
                text = "Tap to log in",
                color = hw.accent,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (battery != null && battery.available) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Battery", color = hw.muted, style = MaterialTheme.typography.bodyMedium)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Battery is account-gated — the last-known value is stale until re-login, so
                    // show a placeholder while connected-but-not-authenticated.
                    val known = authenticated
                    BatteryGlyph(if (known) battery.percentage else -1, known && battery.charging)
                    Text(
                        text = if (known && battery.percentage in 0..100) "${battery.percentage}%" else "—",
                        color = hw.onGradient,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (deviceInfo != null) {
            InfoRow("Name", deviceInfo.name)
            // The phone link has no address to show (and the pipe device's must never be shown).
            if (deviceInfo.viaPipe) InfoRow("Link", "via phone link") else InfoRow("Address", deviceInfo.address)
            if (deviceInfo.mtu > 0) InfoRow("MTU", deviceInfo.mtu.toString())
            InfoRow("Secure", if (deviceInfo.secure) "yes" else "no")
            deviceInfo.firmware?.let { InfoRow("Firmware", it) }
        }
    }
}

/**
 * Single state-driven connection button (SCAN / STOP / CANCEL / DISCONNECT). Attached over the
 * phone link ([attached]) it detaches the console instead: the pipe keeps its link either way.
 */
@Composable
private fun PrimaryConnectionButton(
    state: ConnectionState,
    attached: Boolean,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onDisconnect: () -> Unit,
    onDetach: () -> Unit,
) {
    when (state) {
        is ConnectionState.Scanning -> {
            SecondaryButton(onStopScan, "STOP")
            Spinner()
        }
        is ConnectionState.Connecting,
        is ConnectionState.DiscoveringServices,
        is ConnectionState.NegotiatingMtu,
        is ConnectionState.EnablingNotifications,
        is ConnectionState.Securing -> {
            SecondaryButton(if (attached) onDetach else onDisconnect, "CANCEL")
            Spinner()
        }
        is ConnectionState.Ready ->
            if (attached) SecondaryButton(onDetach, "DETACH CONSOLE")
            else SecondaryButton(onDisconnect, "DISCONNECT")
        else -> PrimaryButton(onScan, text = "SCAN")
    }
}

/** One-tap entry for the console over the relay pipe's link, styled like a [DeviceList] row. */
@Composable
private fun PhoneLinkEntry(onAttach: () -> Unit) {
    val hw = LocalHwColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(hw.cardBg)
            .border(1.dp, hw.cardBorder, CardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = "Phone link — tap to attach the console",
            color = hw.muted,
            style = MaterialTheme.typography.labelMedium,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onAttach)
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = BleManager.PIPE_DEVICE_NAME,
                color = hw.onGradient,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "phone link",
                color = hw.muted,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun DeviceList(
    devices: List<DiscoveredDevice>,
    onConnect: (DiscoveredDevice) -> Unit,
) {
    val hw = LocalHwColors.current
    Column(
        modifier = Modifier
            .clip(CardShape)
            .background(hw.cardBg)
            .border(1.dp, hw.cardBorder, CardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = "Devices (${devices.size}) — tap to connect",
            color = hw.muted,
            style = MaterialTheme.typography.labelMedium,
        )
        LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
            items(devices, key = { it.address }) { device ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onConnect(device) }
                        .padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${device.name}  ·  ${device.address}",
                        color = hw.onGradient,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${device.rssi} dBm",
                        color = hw.muted,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}
