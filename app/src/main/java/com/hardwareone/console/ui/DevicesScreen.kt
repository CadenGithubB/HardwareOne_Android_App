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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hardwareone.console.ble.BatteryInfo
import com.hardwareone.console.ble.ConnectionState
import com.hardwareone.console.ble.ConsoleTransport
import com.hardwareone.console.ble.DeviceInfo
import com.hardwareone.console.ble.DiscoveredDevice
import com.hardwareone.console.pipe.PhonePipe
import com.hardwareone.console.pipe.PipeSecret
import com.hardwareone.console.ui.theme.LocalHwColors

private val CardShape = RoundedCornerShape(14.dp)

/**
 * Device pairing & selection — split out of the console. Scan, pick a device, connect/disconnect,
 * and see the live connection state. Flips to the Console via the header [PageToggle].
 *
 * Two ways in: SCAN finds a device offering the direct console (its server role, `openconsole`),
 * and "HardwareOne (via phone link)" attaches to the console stream of the running phone link,
 * the path a device in normal use offers. One is active at a time.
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
    val transport by vm.consoleTransport.collectAsState()
    val pipe by PhonePipe.state.collectAsState()
    val viaLink = transport == ConsoleTransport.PHONE_LINK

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
                    if (viaLink) {
                        // The link reconnects by itself; the only action is to let its console go.
                        SecondaryButton(vm::disconnect, "DETACH CONSOLE")
                        if (connecting) Spinner()
                    } else {
                        PrimaryConnectionButton(state, onScanClicked, vm::stopScan, vm::disconnect)
                        if (!ready && !scanning && !connecting) {
                            SecondaryButton(vm::reconnect, "RECONNECT")
                        }
                    }
                }

                PhoneLinkEntry(pipe, viaLink, ready, vm::attachPhoneLink)

                // Remember that a scan ran, so an empty result can say how to make the device show up.
                var scannedOnce by remember { mutableStateOf(false) }
                LaunchedEffect(scanning) { if (scanning) scannedOnce = true }
                when {
                    viaLink -> Unit
                    !ready && devices.isNotEmpty() -> DeviceList(devices, vm::connect)
                    scanning -> Text("Scanning…", color = hw.muted, style = MaterialTheme.typography.bodyMedium)
                    !ready && !connecting -> Text(
                        text = if (scannedOnce) {
                            "No HardwareOne found. The device only accepts a direct connection while its app " +
                                "console server runs: start it on the device with openconsole (bleautostart on " +
                                "keeps it on at boot). openble alone does not start it. In normal use the " +
                                "device offers its console over the phone link instead."
                        } else {
                            "Tap SCAN to find HardwareOne devices nearby."
                        },
                        color = hw.muted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/**
 * The phone link's console, while the link is up: a one-tap attach when the device offers it, or
 * why it does not, in the device's own terms. Nothing here names an address, code or passphrase.
 */
@Composable
private fun PhoneLinkEntry(pipe: PhonePipe.UiState, viaLink: Boolean, ready: Boolean, onAttach: () -> Unit) {
    val hw = LocalHwColors.current
    val up = pipe.running && pipe.stats.stage == "ready"
    if (!up) {
        if (viaLink) {
            Text(
                "Waiting for the phone link to HardwareOne; the console opens when it is back.",
                color = hw.muted,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }
    if (viaLink) {
        if (!pipe.stats.consoleOffered) {
            Text(consoleNotOfferedText(pipe), color = hw.muted, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    if (ready) return // connected directly
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(hw.cardBg)
            .border(1.dp, hw.cardBorder, CardShape)
            .then(if (pipe.stats.consoleOffered) Modifier.clickable { onAttach() } else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Phone link", color = hw.muted, style = MaterialTheme.typography.labelMedium)
        Text(
            "HardwareOne (via phone link)",
            color = hw.onGradient,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (pipe.stats.consoleOffered) {
            Text("Tap to open the console over the phone link", color = hw.accent, style = MaterialTheme.typography.bodyMedium)
        } else {
            Text(consoleNotOfferedText(pipe), color = hw.muted, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Why a running link carries no console (BLE_PhonePipeConsole.cpp `pipeConsoleLocalFlags`). */
internal fun consoleNotOfferedText(pipe: PhonePipe.UiState): String =
    if (pipe.configured?.secretKind == PipeSecret.Kind.PASSPHRASE) {
        "The phone link uses a passphrase, which carries the relay only. For the app console, make a " +
            "pairing code with “phone pair new” on HardwareOne and enter it on the BLE relay pipe page " +
            "(Settings ▸ BLE relay pipe)."
    } else {
        "HardwareOne does not offer its console on the phone link: turn it on with “bleconsole on”. " +
            "It is offered only with a pairing code made by “phone pair new”."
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
            text = statusLabel(state, authenticated, user, deviceInfo?.viaLink == true),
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
            InfoRow("Link", if (deviceInfo.viaLink) "phone link (console stream)" else "direct")
            if (deviceInfo.address.isNotEmpty()) InfoRow("Address", deviceInfo.address)
            if (deviceInfo.mtu > 0) InfoRow("MTU", deviceInfo.mtu.toString())
            InfoRow("Secure", if (deviceInfo.secure) "yes" else "no")
            deviceInfo.firmware?.let { InfoRow("Firmware", it) }
        }
    }
}

/** Single state-driven connection button (SCAN / STOP / CANCEL / DISCONNECT). */
@Composable
private fun PrimaryConnectionButton(
    state: ConnectionState,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onDisconnect: () -> Unit,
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
            SecondaryButton(onDisconnect, "CANCEL")
            Spinner()
        }
        is ConnectionState.Ready -> SecondaryButton(onDisconnect, "DISCONNECT")
        else -> PrimaryButton(onScan, text = "SCAN")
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
