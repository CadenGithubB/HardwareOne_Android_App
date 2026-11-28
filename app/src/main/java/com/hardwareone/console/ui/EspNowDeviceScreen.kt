package com.hardwareone.console.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.hardwareone.console.R
import com.hardwareone.console.ble.EspNowChatLine
import com.hardwareone.console.ui.theme.LocalHwColors

/**
 * Per-peer detail, reached by tapping a paired device. Four tabs:
 *  - **Messages** — chat feed (`espnowsend` + reassembled `espnowmessages`).
 *  - **Command** — run any CLI command on the peer (`espnowremote`), result matched by reqId.
 *  - **Files** — browse the peer's filesystem (`espnowremote … files json`), rendered with the same
 *    rows as the local Files page (identical JSON, same builder on the peer).
 *  - **Info** — the peer's metadata and state; edit it on the peer (`espnowremote json … <setter>`).
 *  - **Manage** — unpair (the full teardown) / revoke.
 * Everything but Messages rides the `espnowmessages` feed, which needs an admin: a refused feed is
 * shown above the tabs.
 */
@Composable
fun EspNowDeviceScreen(
    deviceName: String,
    mac: String,
    encrypted: Boolean,
    feed: List<EspNowChatLine>,
    onSend: (String) -> Unit,
    remoteBusy: Boolean,
    remoteError: String?,
    remoteResult: String?,
    remoteLate: Boolean,
    onRunCommand: (user: String, pass: String, command: String) -> Unit,
    feedError: String?,
    sendStatus: String?,
    filesPath: String,
    filesListing: com.hardwareone.console.ble.FileListing?,
    filesBusy: Boolean,
    filesError: String?,
    fetchBusy: Boolean,
    fetchStatus: String?,
    onBrowseFiles: (user: String, pass: String, path: String) -> Unit,
    onOpenDir: (name: String) -> Unit,
    onFilesUp: () -> Unit,
    onFetchFile: (name: String, sizeBytes: Long?) -> Unit,
    metadata: com.hardwareone.console.ble.EspNowMeshDevices.Device?,
    metadataNotShown: Int,
    metaStatus: String?,
    onRefreshMeta: () -> Unit,
    onSaveMeta: (user: String, pass: String, field: String, value: String) -> Unit,
    isBondPartner: Boolean,
    onUnpair: () -> Unit,
    onRevoke: () -> Unit,
    onBack: () -> Unit,
) {
    val hw = LocalHwColors.current
    var tab by rememberSaveable { mutableStateOf(0) }

    // Pull the peer's metadata only when the Info tab is actually viewed — never on the Messages tab,
    // where its `espnowdevices` fan-out would race the chat feed's captures and stall it. Keyed on the
    // tab so it fires once per entry into Info (and re-fires if you leave and come back).
    LaunchedEffect(tab) { if (tab == 3) onRefreshMeta() }

    Box(modifier = Modifier.fillMaxSize().background(Brush.linearGradient(hw.gradient))) {
        Box(
            modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                // Back header.
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back", tint = hw.onGradient)
                    }
                    Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(
                            text = deviceName.ifEmpty { mac },
                            color = hw.onGradient,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (deviceName.isNotEmpty()) {
                            Text(mac, color = hw.muted, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }

                // Tabs.
                // Horizontally scrollable so the tab set can grow past what fits on one row.
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TabSeg("Messages", tab == 0) { tab = 0 }
                    TabSeg("Command", tab == 1) { tab = 1 }
                    TabSeg("Files", tab == 2) { tab = 2 }
                    TabSeg("Info", tab == 3) { tab = 3 }
                    TabSeg("Manage", tab == 4) { tab = 4 }
                }

                feedError?.let {
                    Text(
                        "Messages and remote results cannot be read: $it",
                        color = hw.danger, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }

                when (tab) {
                    0 -> MessagesTab(feed, sendStatus, onSend)
                    1 -> CommandTab(encrypted, remoteBusy, remoteError, remoteResult, remoteLate, onRunCommand)
                    2 -> FilesTab(encrypted, filesPath, filesListing, filesBusy, filesError, fetchBusy, fetchStatus, onBrowseFiles, onOpenDir, onFilesUp, onFetchFile)
                    3 -> InfoTab(mac, encrypted, metadata, metadataNotShown, metaStatus, onRefreshMeta, onSaveMeta)
                    else -> ManageTab(mac, encrypted, isBondPartner, onUnpair, onRevoke)
                }
            }
        }
    }
}

@Composable
private fun TabSeg(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val hw = LocalHwColors.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) hw.onGradient else hw.cardBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) androidx.compose.ui.graphics.Color.Black else hw.onGradient,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun MessagesTab(feed: List<EspNowChatLine>, sendStatus: String?, onSend: (String) -> Unit) {
    val hw = LocalHwColors.current
    var input by rememberSaveable { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxWidth().fillMaxSize()) {
        val listState = rememberLazyListState()
        // "Pinned to bottom" = the last row is visible (or the list is empty). Only auto-follow new
        // messages while pinned, so scrolling UP to read older history isn't yanked back down by an
        // incoming poll. On first load the list is empty → pinned → it scrolls to the newest as usual.
        val pinnedToBottom by remember {
            derivedStateOf {
                val info = listState.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                last == null || last.index >= info.totalItemsCount - 1
            }
        }
        LaunchedEffect(feed.size) { if (feed.isNotEmpty() && pinnedToBottom) listState.scrollToItem(feed.lastIndex) }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (feed.isEmpty()) {
                Text(
                    text = "No messages yet.",
                    color = hw.muted,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(feed) { line -> ChatBubble(line) }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                placeholder = { Text("Message…") },
                colors = fieldColors(),
                modifier = Modifier.weight(1f),
            )
            PrimaryButton(
                onClick = { if (input.isNotBlank()) { onSend(input.trim()); input = "" } },
                enabled = input.isNotBlank(),
                text = "Send",
            )
        }
        // The send's own verdict (espnowsend json): a refusal, or "queued" while the session opens.
        sendStatus?.let {
            Text(
                it,
                color = if (it.startsWith("Queued")) hw.muted else hw.danger,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
    }
}

@Composable
private fun CommandTab(
    encrypted: Boolean,
    busy: Boolean,
    error: String?,
    result: String?,
    late: Boolean,
    onRun: (String, String, String) -> Unit,
) {
    val hw = LocalHwColors.current
    var user by rememberSaveable { mutableStateOf("") }
    var pass by rememberSaveable { mutableStateOf("") }
    var cmd by rememberSaveable { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxWidth().fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!encrypted) {
            Text(
                text = "Remote commands need ESP-NOW encryption. Set a passphrase on the device " +
                    "(This device ▸ config, or the web), then pair securely.",
                color = hw.danger,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        OutlinedTextField(user, { user = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
            placeholder = { Text("peer username") }, colors = fieldColors(), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(pass, { pass = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
            placeholder = { Text("peer password") }, visualTransformation = PasswordVisualTransformation(),
            colors = fieldColors(), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cmd, { cmd = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
            placeholder = { Text("command, e.g. status json") }, colors = fieldColors(), modifier = Modifier.fillMaxWidth())
        Text(
            "Sent to the peer exactly as typed. User name + password + command: at most 214 bytes.",
            color = hw.muted, style = MaterialTheme.typography.labelSmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton(
                onClick = { if (cmd.isNotBlank()) onRun(user.trim(), pass, cmd.trim()) },
                enabled = cmd.isNotBlank() && !busy,
                text = "Run",
            )
            if (busy) Spinner()
        }
        error?.let { Text(it, color = hw.danger, style = MaterialTheme.typography.bodyMedium) }
        result?.let {
            val shown = remember(it) { prettyCommandResult(it) }
            // A late result arrived after the device had reported "No result" / "No answer".
            SectionCard(if (late) "Result (late)" else "Result") {
                Text(shown, color = hw.onGradient, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** Pretty-print a remote command's result when it contains JSON. Firmware replies arrive as a single
 *  line, sometimes behind a "[CMD] … -> OK" echo; strip the echo, indent the JSON object/array, and
 *  leave any non-JSON result (e.g. `help`) untouched. Falls back to raw on anything unparseable. */
private fun prettyCommandResult(raw: String): String {
    val trimmed = raw.trim()
    val start = trimmed.indexOfFirst { it == '{' || it == '[' }
    if (start < 0) return trimmed // no JSON — plain-text result, show as-is
    val prefix = trimmed.substring(0, start).trim()
    val json = trimmed.substring(start)
    val pretty = runCatching {
        if (json[0] == '{') org.json.JSONObject(json).toString(2)
        else org.json.JSONArray(json).toString(2)
    }.getOrNull() ?: return trimmed // not valid JSON (e.g. trailing junk) — show raw
    return if (prefix.isNotEmpty()) "$prefix\n\n$pretty" else pretty
}

@Composable
private fun FilesTab(
    encrypted: Boolean,
    path: String,
    listing: com.hardwareone.console.ble.FileListing?,
    busy: Boolean,
    error: String?,
    fetchBusy: Boolean,
    fetchStatus: String?,
    onBrowse: (user: String, pass: String, path: String) -> Unit,
    onOpenDir: (name: String) -> Unit,
    onUp: () -> Unit,
    onFetch: (name: String, sizeBytes: Long?) -> Unit,
) {
    val hw = LocalHwColors.current
    var user by rememberSaveable { mutableStateOf("") }
    var pass by rememberSaveable { mutableStateOf("") }
    var started by rememberSaveable { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!encrypted) {
            Text(
                text = "Browsing a peer's files needs ESP-NOW encryption. Set a passphrase on the " +
                    "device (This device ▸ config, or the web), then pair securely.",
                color = hw.danger,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!started) {
            // Credentials gate: the peer authenticates the browse with its own admin login.
            OutlinedTextField(user, { user = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
                placeholder = { Text("peer username") }, colors = fieldColors(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pass, { pass = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
                placeholder = { Text("peer password") }, visualTransformation = PasswordVisualTransformation(),
                colors = fieldColors(), modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryButton(
                    onClick = { started = true; onBrowse(user.trim(), pass, "/") },
                    enabled = !busy,
                    text = "Browse",
                )
                if (busy) Spinner()
            }
            error?.let { Text(it, color = hw.danger, style = MaterialTheme.typography.bodyMedium) }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (path != "/") FileToolButton("Up") { onUp() }
                if (busy) Spinner()
            }
            Text(path, color = hw.muted, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            error?.let { Text(it, color = hw.danger, style = MaterialTheme.typography.bodyMedium) }
            fetchStatus?.let {
                val isError = listOf("Error", "Failed", "No result", "No answer", "Busy", "Refused", "Unknown")
                    .any { lead -> it.startsWith(lead, ignoreCase = true) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fetchBusy) Spinner()
                    Text(it, color = if (isError) hw.danger else hw.muted, style = MaterialTheme.typography.labelMedium)
                }
            }
            val entries = listing?.entries.orEmpty()
            if (!busy && error == null && entries.isEmpty()) {
                Text("Empty folder.", color = hw.muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(8.dp))
            }
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries) { e ->
                    // Files get a "Download" action in the same ⋮ menu as local files → espnowfetch
                    // onto the gateway device. Always present for files (the VM serializes fetches).
                    val fetch: (() -> Unit)? = if (e.isDir) null else ({
                        onFetch(e.name, com.hardwareone.console.ble.EspNowRemote.sizeBytes(e.sizeLabel))
                    })
                    FileRow(
                        entry = e,
                        onOpen = { if (e.isDir) onOpenDir(e.name) },
                        onDownload = fetch,
                        onRename = null,
                        onDelete = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoTab(
    mac: String,
    encrypted: Boolean,
    meta: com.hardwareone.console.ble.EspNowMeshDevices.Device?,
    notShown: Int,
    status: String?,
    onRefresh: () -> Unit,
    onSaveMeta: (user: String, pass: String, field: String, value: String) -> Unit,
) {
    val hw = LocalHwColors.current
    var editing by rememberSaveable { mutableStateOf(false) }
    var user by rememberSaveable { mutableStateOf("") }
    var pass by rememberSaveable { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxWidth().fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton(onClick = onRefresh, enabled = true, text = "Sync")
            TextButton(onClick = { editing = !editing }) {
                Text(if (editing) "Done" else "Edit", color = hw.accent)
            }
        }
        if (!editing) {
            if (meta == null) {
                Text(
                    text = if (notShown > 0) {
                        "This device was not in the gateway's reply ($notShown devices did not fit). Tap Sync to try again."
                    } else {
                        "No metadata yet — it's pulled from the peer on open. If it stays empty, the " +
                            "peer may be offline; tap Sync to request a fresh push."
                    },
                    color = hw.muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                SectionCard("Identity") {
                    if (meta.friendlyName.isNotEmpty()) InfoRow("Friendly name", meta.friendlyName)
                    if (meta.deviceName.isNotEmpty()) InfoRow("Name", meta.deviceName)
                    if (meta.room.isNotEmpty()) InfoRow("Room", meta.room) // raw value; empty room → no row (matches config page)
                    if (meta.zone.isNotEmpty()) InfoRow("Zone", meta.zone)
                    if (meta.tags.isNotEmpty()) InfoRow("Tags", meta.tags)
                    // Announced by the peer but not accepted on this gateway (room/tag commands skip it).
                    if (meta.pendingRoom.isNotEmpty()) InfoRow("Room (pending)", meta.pendingRoom)
                    if (meta.pendingTags.isNotEmpty()) InfoRow("Tags (pending)", meta.pendingTags)
                    InfoRow("Stationary", yn(meta.stationary))
                    InfoRow("MAC", mac)
                }
                SectionCard("Status") {
                    // online = two-way link + session (commands work); connecting = heard, not yet.
                    InfoRow("State", meta.state.label)
                    if (meta.lastSeenSec > 0) InfoRow("Last seen", "${meta.lastSeenSec}s ago")
                    if (meta.source.isNotEmpty()) InfoRow("Source", meta.source)
                }
            }
        } else {
            // Edit the PEER's metadata via espnowremote setters — needs encryption + the peer's creds.
            if (!encrypted) {
                Text(
                    text = "Editing a peer's metadata needs ESP-NOW encryption + secure pairing.",
                    color = hw.danger,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            OutlinedTextField(user, { user = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
                placeholder = { Text("peer username") }, colors = fieldColors(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pass, { pass = it }, singleLine = true, shape = RoundedCornerShape(14.dp),
                placeholder = { Text("peer password") }, visualTransformation = PasswordVisualTransformation(),
                colors = fieldColors(), modifier = Modifier.fillMaxWidth())
            SectionCard("Identity") {
                EditRow("Friendly name", meta?.friendlyName ?: "") { onSaveMeta(user.trim(), pass, "friendlyName", it) }
                EditRow("Name", meta?.deviceName ?: "") { onSaveMeta(user.trim(), pass, "name", it) }
                EditRow("Room", meta?.room ?: "") { onSaveMeta(user.trim(), pass, "room", it) }
                EditRow("Zone", meta?.zone ?: "") { onSaveMeta(user.trim(), pass, "zone", it) }
                EditRow("Tags", meta?.tags ?: "") { onSaveMeta(user.trim(), pass, "tags", it) }
                SwitchRow("Stationary", meta?.stationary == true) { onSaveMeta(user.trim(), pass, "stationary", if (it) "1" else "0") }
            }
            status?.let {
                Text(
                    it,
                    color = if (it.startsWith("Error")) hw.danger else hw.muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                "Each Save runs the setter on the peer and shows its reply; a saved value is then re-read from the peer.",
                color = hw.muted, style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/**
 * Unpair is the full teardown since firmware 1.0 (crypto identity, bond caches, master pin, sensor
 * leases) and ends a bond with this device; revoke also refuses the device until unrevoked. Both
 * need a super admin, so each asks first and leaves the screen only when the device agreed.
 */
@Composable
private fun ManageTab(mac: String, encrypted: Boolean, isBondPartner: Boolean, onUnpair: () -> Unit, onRevoke: () -> Unit) {
    val hw = LocalHwColors.current
    var confirm by remember { mutableStateOf<String?>(null) }
    Column(
        modifier = Modifier.fillMaxWidth().fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionCard("Device") {
            InfoRow("MAC", mac)
            InfoRow("Encryption", if (encrypted) "on" else "off")
            if (isBondPartner) InfoRow("Bond", "this is the bond partner")
        }
        TextButton(onClick = { confirm = "unpair" }) { Text("Unpair device", color = hw.danger) }
        TextButton(onClick = { confirm = "revoke" }) { Text("Revoke device", color = hw.danger) }
        Text(
            text = "Unpair removes the device and everything this gateway stored about it" +
                (if (isBondPartner) ", and ends the bond with it" else " (a bond with it ends too)") +
                "; pair again to talk to it. Revoke also refuses it, even by its key, until " +
                "'espnowunrevoke'. Both need a super admin account.",
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
    confirm?.let { what ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (what == "unpair") "Unpair device?" else "Revoke device?") },
            text = {
                Text(
                    if (what == "unpair") {
                        "This removes $mac and what this gateway stored about it" +
                            (if (isBondPartner) ". It is the bond partner: the bond ends." else ". A bond with it ends too.")
                    } else {
                        "This unpairs $mac and refuses it until 'espnowunrevoke'. Afterwards change the passphrase " +
                            "of every mesh it knew, on every remaining device."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = { confirm = null; if (what == "unpair") onUnpair() else onRevoke() }) {
                    Text(if (what == "unpair") "Unpair" else "Revoke", color = hw.danger)
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = LocalHwColors.current.onGradient,
    unfocusedTextColor = LocalHwColors.current.onGradient,
    focusedContainerColor = LocalHwColors.current.cardBg,
    unfocusedContainerColor = LocalHwColors.current.cardBg,
    cursorColor = LocalHwColors.current.accent,
    focusedBorderColor = LocalHwColors.current.accent,
    unfocusedBorderColor = LocalHwColors.current.cardBorder,
    focusedPlaceholderColor = LocalHwColors.current.muted,
    unfocusedPlaceholderColor = LocalHwColors.current.muted,
)

@Composable
private fun ChatBubble(line: EspNowChatLine) {
    val hw = LocalHwColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (line.outgoing) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (line.outgoing) hw.accent else hw.cardBg)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (!line.outgoing) {
                Text(line.from, color = hw.muted, style = MaterialTheme.typography.labelSmall)
            }
            Text(line.text, color = hw.onGradient, style = MaterialTheme.typography.bodyMedium)
            if (line.outgoing && line.state >= 0) {
                val (label, failed) = EspNowChatLine.stateLabel(line.state, line.reason)
                Text(
                    text = label,
                    color = if (failed) hw.danger else hw.muted,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }
}
