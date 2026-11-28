package com.hardwareone.console.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp
import com.hardwareone.console.ble.EspNowDeviceInfo
import com.hardwareone.console.ble.EspNowEnc
import com.hardwareone.console.ble.EspNowMeshDevices
import com.hardwareone.console.ble.EspNowMeshRole
import com.hardwareone.console.ble.EspNowMeshStatus
import com.hardwareone.console.ble.EspNowMode
import com.hardwareone.console.ble.EspNowPaired
import com.hardwareone.console.ble.EspNowPeerState
import com.hardwareone.console.ble.isEspNowNotRunning
import com.hardwareone.console.ui.theme.LocalHwColors

/**
 * ESP-NOW page. Shows the device's ESP-NOW config + encryption + mesh role, its own identity, the
 * paired-device list with each peer's state, and live mesh peers / discovered devices. All driven
 * by the `... json` reader commands. Every block is presence-gated — absent/error replies just
 * don't render their card. While ESP-NOW is stopped the readers answer "not initialized"; the page
 * says so and offers the start instead of showing empty cards.
 */
@Composable
fun EspNowScreen(
    nav: HeaderNav,
    mode: EspNowMode?,
    enc: EspNowEnc?,
    meshRole: EspNowMeshRole?,
    deviceInfo: EspNowDeviceInfo?,
    paired: EspNowPaired?,
    mesh: EspNowMeshStatus?,
    devices: EspNowMeshDevices?,
    loading: Boolean,
    /** The device refused this account the ESP-NOW state reads (mode, encryption, mesh role). */
    needsAdmin: Boolean = false,
    onRefresh: () -> Unit,
    onStart: () -> Unit,
    onOpenDevice: (mac: String, name: String) -> Unit,
    onOpenConfig: () -> Unit,
    onOpenBond: () -> Unit,
) {
    val hw = LocalHwColors.current
    val notRunning = isEspNowNotRunning(enc?.error) || isEspNowNotRunning(paired?.error)
    Box(modifier = Modifier.fillMaxSize().background(Brush.linearGradient(hw.gradient))) {
        Box(modifier = Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                AppHeader(nav, busy = loading, onRefresh = onRefresh)
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Status: mode + encryption + mesh role.
                    if (notRunning) {
                        SectionCard("ESP-NOW is not running") {
                            Text(
                                if (deviceInfo?.error == null && deviceInfo?.deviceNameSet == false) {
                                    "Set a device name first (This device ▸ Name): ESP-NOW does not start without one."
                                } else {
                                    "Start it to see paired devices and the mesh."
                                },
                                color = hw.muted, style = MaterialTheme.typography.bodyMedium,
                            )
                            Spacer(Modifier.height(8.dp))
                            PrimaryButton(onClick = onStart, enabled = !loading, text = "Start ESP-NOW")
                        }
                    }
                    SectionCard("ESP-NOW") {
                        // Those reads are admin-only: no false "Running: no" for anyone else.
                        if (needsAdmin) InfoRow("Running", "Needs an admin account")
                        mode?.let { m ->
                            if (m.error != null) {
                                InfoRow("Status", m.error)
                            } else {
                                // "Running" = live state (espnowencstatus.running). espnowmode.enabled
                                // is the start-at-boot setting since firmware 1.0.
                                InfoRow("Running", yn(enc?.running == true))
                                InfoRow("Starts at boot", yn(m.enabled))
                                if (m.mode.isNotEmpty()) InfoRow("Mode", m.mode)
                            }
                        }
                        enc?.let { e ->
                            if (e.error == null) {
                                InfoRow("Encrypted", yn(e.encrypted))
                                if (e.encrypted) {
                                    InfoRow("Passphrase set", yn(e.passphraseSet))
                                    if (e.keyFingerprint.isNotEmpty()) InfoRow("Key", e.keyFingerprint)
                                }
                            }
                        }
                        meshRole?.let { r ->
                            if (r.error == null && r.role.isNotEmpty()) {
                                InfoRow("Mesh role", r.role)
                                if (r.masterMac.isNotEmpty()) InfoRow("Master", r.masterMac)
                                if (r.backupEnabled && r.backupMac.isNotEmpty()) InfoRow("Backup", r.backupMac)
                            }
                        }
                    }

                    // This device's identity/metadata — tap to configure.
                    deviceInfo?.let { d ->
                        if (d.error == null && (d.name.isNotEmpty() || d.mac.isNotEmpty())) {
                            Box(modifier = Modifier.clickable { onOpenConfig() }) {
                                SectionCard("This device") {
                                    if (d.name.isNotEmpty()) InfoRow("Name", d.name)
                                    if (d.friendlyName.isNotEmpty()) InfoRow("Friendly name", d.friendlyName)
                                    if (d.room.isNotEmpty()) InfoRow("Room", d.room)
                                    if (d.zone.isNotEmpty()) InfoRow("Zone", d.zone)
                                    if (d.tags.isNotEmpty()) InfoRow("Tags", d.tags)
                                    if (d.stationary) InfoRow("Stationary", "yes")
                                    if (d.mac.isNotEmpty()) InfoRow("MAC", d.mac)
                                    InfoRow("", "Configure ›")
                                }
                            }
                        }
                    }

                    // Bond — this device + its bonded peer (bondstatus json). Tap to open.
                    Box(modifier = Modifier.clickable { onOpenBond() }) {
                        SectionCard("Bond") {
                            InfoRow("", "This device + bonded peer ›")
                        }
                    }

                    // Paired devices — tap a row to open its message feed.
                    paired?.takeIf { !notRunning }?.let { p ->
                        SectionCard("Paired devices (${p.devices.size})") {
                            when {
                                p.error != null -> InfoRow("Status", p.error)
                                p.devices.isEmpty() ->
                                    Text("None paired.", color = hw.muted, style = MaterialTheme.typography.bodyMedium)
                                else -> p.devices.forEach { d ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { onOpenDevice(d.mac, d.name) }
                                            .padding(vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                d.name.ifEmpty { "(unnamed)" },
                                                color = hw.onGradient,
                                                style = MaterialTheme.typography.bodyLarge,
                                            )
                                            // The peer's state: meshstatus first (it has the link),
                                            // else the metadata cache's.
                                            val state = mesh?.peers?.firstOrNull { it.mac.equals(d.mac, ignoreCase = true) }?.state
                                                ?: devices?.devices?.firstOrNull { it.mac.equals(d.mac, ignoreCase = true) }?.state
                                            Text(
                                                d.mac + (state?.let { "  · ${it.label}" } ?: ""),
                                                color = if (state == EspNowPeerState.ONLINE) hw.onGradient else hw.muted,
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                        Text("›", color = hw.muted, style = MaterialTheme.typography.titleLarge)
                                    }
                                }
                            }
                        }
                    }

                    // Live mesh peers + discovered (only render when there's something to show).
                    mesh?.let { ms ->
                        if (ms.error == null) {
                            if (ms.peers.isNotEmpty() || ms.peersNotShown > 0) {
                                SectionCard("Mesh peers (${ms.peers.size + ms.peersNotShown})") {
                                    ms.peers.forEach { peer ->
                                        // online = two-way + session (commands work); connecting =
                                        // heard but one-way or no session yet; offline = not heard.
                                        val detail = buildString {
                                            append(peer.state.label)
                                            if (peer.state == EspNowPeerState.CONNECTING && peer.link == "oneWay") append(" (one-way)")
                                            if (peer.state != EspNowPeerState.OFFLINE && peer.peerHeardRssi != 0) append(" · ${peer.peerHeardRssi} dBm")
                                            if (peer.heartbeatCount > 0) append(" · ${peer.secondsSinceHeartbeat}s")
                                        }
                                        InfoRow(peer.name.ifEmpty { peer.mac }, detail)
                                    }
                                    if (ms.peersNotShown > 0) {
                                        Text("${ms.peersNotShown} more not shown (the reply was full).", color = hw.muted, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            if (ms.unpaired.isNotEmpty() || ms.unpairedNotShown > 0) {
                                SectionCard("Discovered (${ms.unpaired.size + ms.unpairedNotShown})") {
                                    ms.unpaired.forEach { u ->
                                        InfoRow(u.name.ifEmpty { u.mac }, "${u.rssi} dBm · ${u.secondsSinceLastSeen}s")
                                    }
                                    if (ms.unpairedNotShown > 0) {
                                        Text("${ms.unpairedNotShown} more not shown (the reply was full).", color = hw.muted, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}
