package com.hardwareone.console.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.hardwareone.console.R
import com.hardwareone.console.pipe.PhonePipe
import com.hardwareone.console.pipe.PipeSecret
import com.hardwareone.console.pipe.PipeTarget
import com.hardwareone.console.ui.theme.LocalHwColors

private val PipeCardShape = RoundedCornerShape(14.dp)

/**
 * The phone link page (the BLE relay pipe): start/stop, the Relay forwarding switch, pairing with a
 * device code (or the link passphrase) and the optional relay destination, the app console on the
 * link and whether HardwareOne offers it, the background setting and what background operation
 * needs, and endpoint-free diagnostics. The link needs only the secret. The phone only forwards
 * opaque TLS bytes; HardwareOne keeps its own URL, certificate checks and token, so nothing here
 * configures TLS or HTTP. Wording never claims anything about what HardwareOne stored (R12).
 */
@Composable
fun PhonePipeScreen(
    state: PhonePipe.UiState,
    /** The app console on the link, in words ("Attached", "Waiting for the phone link", …); shown while running. */
    consoleStatus: String,
    /** The "Open console when the phone link is up" setting. */
    openConsoleOnPipe: Boolean,
    onOpenConsoleOnPipeChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    /** Stop phone link: ends the session and the service until Start. */
    onStop: () -> Unit,
    /** The Relay forwarding switch; the link stays up either way. */
    onRelayEnabledChange: (Boolean) -> Unit,
    /** "Keep the link in the background". */
    onLinkBackgroundChange: (Boolean) -> Unit,
    /** Retry after the firmware-mismatch latch. */
    onRetry: () -> Unit,
    /** Normalised secret bytes from [PipeSecret.normalize]; the receiver wipes them. */
    onSaveSecret: (ByteArray) -> Unit,
    /**
     * "Pair with a device code": the code's 16 canonical symbols as ASCII ([PipeSecret.parseCode]),
     * stored as the link secret; the receiver wipes them.
     */
    onPairWithCode: (ByteArray) -> Unit,
    onSaveTarget: (String) -> Unit,
    /** Deletes only the relay destination; the link stays. */
    onRemoveTarget: () -> Unit,
    /** Forget this P4: the passphrase, the destination, and the link stops. */
    onForget: () -> Unit,
    onAllowBackground: () -> Unit,
    /** Exports the qualification log (JSON lines keyed by corr and stream id, no endpoints). */
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
    onBack: () -> Unit,
) {
    val hw = LocalHwColors.current
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(hw.gradient))) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back", tint = hw.onGradient)
                }
                Spacer(Modifier.size(4.dp))
                Text("Phone link", color = hw.onGradient, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                if (state.stats.liveStreams > 0) Spinner()
            }
            Spacer(Modifier.height(8.dp))
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PipeStatusCard(state, consoleStatus, openConsoleOnPipe, onOpenConsoleOnPipeChange, onStart, onStop, onRetry)
                RelayCard(state, onRelayEnabledChange)
                SetupCard(state, onSaveSecret, onPairWithCode, onSaveTarget, onRemoveTarget, onForget)
                BackgroundCard(state, onLinkBackgroundChange, onAllowBackground)
                if (state.running) DiagnosticsCard(state)
                QualificationLogCard(onExportLog, onClearLog)
                Text(
                    "Relay path: HardwareOne (TLS) ↔ Bluetooth, encrypted with the phone link passphrase ↔ this phone ↔ VPN ↔ " +
                        "home relay. The phone never decrypts TLS, sees no HTTP or token, and connects only to the one approved " +
                        "destination, only through the VPN. A failed stream is never reconnected or replayed.",
                    color = hw.muted,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun PipeStatusCard(
    state: PhonePipe.UiState,
    consoleStatus: String,
    openConsoleOnPipe: Boolean,
    onOpenConsoleOnPipeChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
) {
    val hw = LocalHwColors.current
    // Stop ends the console and relay forwarding alike and is easily taken for "relay off": it asks
    // first, and points at the relay switch.
    var confirmStop by remember { mutableStateOf(false) }
    SectionCard(if (state.running) "Phone link · RUNNING" else "Phone link · OFF") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.running) SecondaryButton({ confirmStop = true }, "STOP PHONE LINK") else PrimaryButton(onStart, enabled = state.isConfigured, text = "START")
        }
        Text(PhonePipe.summary(state), color = hw.onGradient, style = MaterialTheme.typography.bodyLarge)
        // While stopped, the summary line above already is the error.
        if (state.running) state.error?.let { Text(it, color = hw.danger, style = MaterialTheme.typography.bodySmall) }
        if (state.versionMismatch) {
            // Three version-mismatch ends in a row: the phone stopped advertising (firmware-009 §5.4).
            Text(
                "HardwareOne's firmware does not match this app. Update the app (or the firmware), or use direct mode.",
                color = hw.danger,
                style = MaterialTheme.typography.bodySmall,
            )
            PrimaryButton(onRetry, text = "RETRY")
        }
        if (state.running) {
            InfoRow("Bluetooth", if (state.bluetoothOn == true) "on" else "off")
            InfoRow("Advertising", if (state.advertising) "yes" else (state.advertiseError ?: "no"))
            InfoRow("Session", stageLabel(state.stats.stage))
            InfoRow("Console", consoleStatus)
            // CONSOLE_OFFERED, from HardwareOne's HELLO and LINK_STATE.
            InfoRow(
                "Console stream",
                when (state.consoleOffered) {
                    true -> "offered by HardwareOne"
                    false -> "not offered (needs a device code and bleconsole on)"
                    null -> "—"
                },
            )
            // Android cannot tell which app provides the VPN; this only says one covers this app.
            if (state.relayEnabled) InfoRow("VPN covering this app", when (state.vpnAvailable) { true -> "yes"; false -> "NO — relay connections refused"; null -> "—" })
            if (state.relayEnabled && state.networkPermission == false) {
                Text(
                    "This app has no Network permission, so every relay connection is refused. On GrapheneOS: " +
                        "Settings → Apps → HardwareOne → Permissions → Network.",
                    color = hw.danger,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (state.coolingDownSeconds > 0) InfoRow(PhonePipe.cooldownReason(state), "retry in ${state.coolingDownSeconds} s")
        } else {
            // No pipe, no link to attach to.
            InfoRow("Console", "Off")
            if (!state.isConfigured) {
                Text("Pair with a device code (or set the passphrase) below before starting. The relay destination is optional.", color = hw.muted, style = MaterialTheme.typography.labelSmall)
            }
        }
        SwitchRow("Open console when the phone link is up", openConsoleOnPipe, onOpenConsoleOnPipeChange)
        Text(
            "Paired with a device code and with \"bleconsole\" on, HardwareOne runs its app console inside the phone link, " +
                "whether relay forwarding is on or off; you still log in. Otherwise, in glasses mode (\"blemode client\") " +
                "with \"blesecret\" set, the console attaches over the link with the secure-channel passphrase (Settings → " +
                "Secure channel). When this is off, or after you detach, tap HardwareOne (via phone link) on the Devices " +
                "page to open it.",
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
    if (confirmStop && state.running) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop the phone link?") },
            text = {
                Text(
                    "Ends the app console and relay forwarding until you start the phone link again. " +
                        "To stop only relay forwarding, use the Relay forwarding switch below: the console stays on.",
                )
            },
            confirmButton = { TextButton({ confirmStop = false; onStop() }) { Text("STOP PHONE LINK") } },
            dismissButton = { TextButton({ confirmStop = false }) { Text("CANCEL") } },
        )
    }
}

/** Relay forwarding (Chat and Terminal through this phone): a switch apart from the link itself. */
@Composable
private fun RelayCard(state: PhonePipe.UiState, onRelayEnabledChange: (Boolean) -> Unit) {
    val hw = LocalHwColors.current
    SectionCard("Relay") {
        SwitchRow("Relay forwarding", state.relayEnabled, onRelayEnabledChange)
        Text(
            "Carries HardwareOne's Chat and Terminal traffic through this phone and the VPN to the destination below " +
                "when it is away from Wi-Fi. When off, or with no destination, its relay requests are refused at once " +
                "(it tries Wi-Fi) and live relay streams end; the phone link and the console stay up.",
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
        if (state.relayEnabled && state.configured?.target == null) {
            Text("No relay destination is set: relay requests are refused until you approve one below.", color = hw.danger, style = MaterialTheme.typography.bodySmall)
        }
        if (state.relayEnabled && !state.linkBackground) {
            Text(
                "\"Keep the link in the background\" is off, so relay works only while the app is open and for 5 minutes after you leave it.",
                color = hw.muted,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

private fun stageLabel(stage: String): String = when (stage) {
    "handshake" -> "authenticating"
    "secure" -> "secure channel up"
    "ready" -> "ready (phone side)"
    "ending" -> "ending"
    else -> "idle"
}

@Composable
private fun SetupCard(
    state: PhonePipe.UiState,
    onSaveSecret: (ByteArray) -> Unit,
    onPairWithCode: (ByteArray) -> Unit,
    onSaveTarget: (String) -> Unit,
    onRemoveTarget: () -> Unit,
    onForget: () -> Unit,
) {
    val hw = LocalHwColors.current
    var confirmForget by remember { mutableStateOf(false) }
    var confirmRemoveTarget by remember { mutableStateOf(false) }
    var changingSecret by rememberSaveable { mutableStateOf(false) }
    var pairingCode by rememberSaveable { mutableStateOf(false) }
    var changingTarget by rememberSaveable { mutableStateOf(false) }
    val configured = state.configured
    val hasSecret = configured?.hasSecret == true
    SectionCard("Phone link setup") {
        if (hasSecret && !changingSecret && !pairingCode) {
            InfoRow("Link secret", "set")
            SecondaryButton({ pairingCode = true }, "PAIR WITH A DEVICE CODE")
            SecondaryButton({ changingSecret = true }, "CHANGE PASSPHRASE")
        } else {
            if (state.secretUnreadable) {
                Text("The stored passphrase can no longer be read on this phone. Enter it again.", color = hw.danger, style = MaterialTheme.typography.bodySmall)
            }
            // First-time pairing (firmware-009 §5.5): the device makes the code and shows it once.
            if (!changingSecret) {
                Text(
                    "Pair with a device code: on HardwareOne choose Bluetooth → Phone → New code and pair (or run " +
                        "\"phone pair new\" on its serial console), enter the 16-character code it shows, then START the " +
                        "phone link if it is off: HardwareOne waits 3 minutes. The code becomes the link's secret and carries " +
                        "the console as well as relay. It never leaves this phone. Pairing ends the current session.",
                    color = hw.muted,
                    style = MaterialTheme.typography.labelSmall,
                )
                CodeForm(onSave = { code -> pairingCode = false; onPairWithCode(code) })
            }
            if (!pairingCode) {
                Text(
                    "Or enter the passphrase set on HardwareOne with \"phone secret <passphrase>\" on its serial console " +
                        "(super admin, never over Bluetooth), following the rules below; it carries relay only, the console " +
                        "over the link needs a device code. A secret stored or restored on HardwareOne any other way may not " +
                        "be enterable here. It never leaves this phone. Changing it ends the current session.",
                    color = hw.muted,
                    style = MaterialTheme.typography.labelSmall,
                )
                PassphraseForm(onSave = { secret -> changingSecret = false; onSaveSecret(secret) })
            }
            if (hasSecret) SecondaryButton({ changingSecret = false; pairingCode = false }, "KEEP CURRENT SECRET")
        }
        val target = configured?.target
        if (target != null && !changingTarget) {
            InfoRow("Relay destination", target)
            // Stacked: side by side, the two labels do not fit at phone width.
            SecondaryButton({ changingTarget = true }, "CHANGE DESTINATION")
            SecondaryButton({ confirmRemoveTarget = true }, "REMOVE DESTINATION")
        } else {
            Text(
                "Optional, for relay forwarding: enter HardwareOne's AI base URL exactly as configured on it (https://…/v1). " +
                    "Only that host and port will be reachable. Changing it ends streams to the old destination; the secure " +
                    "session stays up.",
                color = hw.muted,
                style = MaterialTheme.typography.labelSmall,
            )
            UrlForm(label = "APPROVE DESTINATION") { url -> changingTarget = false; onSaveTarget(url) }
            if (target != null) SecondaryButton({ changingTarget = false }, "KEEP DESTINATION")
        }
        val last = configured?.lastAuthenticatedAt ?: 0L
        InfoRow(
            "Last authenticated link",
            if (last <= 0L) "never" else DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString(),
        )
        if (configured != null) SecondaryButton({ confirmForget = true }, "FORGET THIS P4")
    }
    if (confirmRemoveTarget) {
        AlertDialog(
            onDismissRequest = { confirmRemoveTarget = false },
            title = { Text("Remove the relay destination?") },
            text = {
                Text(
                    "Deletes only this phone's approved relay destination. Live relay streams end and relay requests are refused " +
                        "until you approve a destination again; the phone link and the console stay up.",
                )
            },
            confirmButton = { TextButton({ confirmRemoveTarget = false; onRemoveTarget() }) { Text("REMOVE") } },
            dismissButton = { TextButton({ confirmRemoveTarget = false }) { Text("CANCEL") } },
        )
    }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget this P4?") },
            text = {
                Text(
                    "Deletes this phone's phone link passphrase and approved destination, and stops the phone link. Nothing " +
                        "stored on HardwareOne changes. There, \"phone forget\" (serial or OLED admin) removes the pairing, and " +
                        "\"phone secret clear\" (serial console, super admin) also clears the passphrase. The phone link uses no " +
                        "Android Bluetooth bond: if an earlier build left one for HardwareOne in Android's Bluetooth " +
                        "settings and the link fails, Forget it there.",
                )
            },
            confirmButton = { TextButton({ confirmForget = false; onForget() }) { Text("FORGET") } },
            dismissButton = { TextButton({ confirmForget = false }) { Text("CANCEL") } },
        )
    }
}

/**
 * A masked field for the device code (firmware-009 §5.5), normalised and checked as you type with
 * [PipeSecret.parseCode]: case, dashes and spaces do not matter, and I, L and O read as 1, 1 and 0.
 * The code is never echoed back. The text lives only in this composable's memory (never in saved
 * instance state) and is cleared on save; what is saved is the 16 canonical symbols.
 */
@Composable
private fun CodeForm(onSave: (ByteArray) -> Unit) {
    val hw = LocalHwColors.current
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val valid = remember(text) { text.isNotBlank() && PipeSecret.isCode(text) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.take(CODE_INPUT_MAX) },
        label = { Text("Device code") },
        placeholder = { Text("XXXX-XXXX-XXXX-XXXX") },
        singleLine = true,
        shape = PipeCardShape,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
        ),
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        colors = fieldColors(),
        trailingIcon = {
            TextButton({ visible = !visible }) { Text(if (visible) "HIDE" else "SHOW", color = hw.muted) }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    when {
        text.isBlank() -> {}
        valid -> Text("A valid device code.", color = hw.muted, style = MaterialTheme.typography.labelSmall)
        // Only once enough has been typed: a code in progress is not an error.
        text.count { it != '-' && !it.isWhitespace() } >= CODE_SYMBOLS -> Text(
            "Not a valid device code. Check each character against HardwareOne's screen.",
            color = hw.danger,
            style = MaterialTheme.typography.bodySmall,
        )
        else -> Text("16 characters; dashes and spaces are optional.", color = hw.muted, style = MaterialTheme.typography.labelSmall)
    }
    PrimaryButton(
        onClick = {
            PipeSecret.parseCode(text)?.let { canonical ->
                text = ""
                onSave(canonical.toByteArray(Charsets.US_ASCII))
            }
        },
        enabled = valid,
        text = "PAIR",
    )
}

/** Symbols in a device code. */
private const val CODE_SYMBOLS = 16

/** Room for a code with separators and stray spaces; anything longer is not a code. */
private const val CODE_INPUT_MAX = 64

/**
 * A masked passphrase field with the firmware's rules checked as you type (Q6). The text lives
 * only in this composable's memory (never in saved instance state) and is cleared on save.
 */
@Composable
private fun PassphraseForm(onSave: (ByteArray) -> Unit) {
    val hw = LocalHwColors.current
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val check = remember(text) { if (text.isEmpty()) null else PipeSecret.normalize(text) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Phone link passphrase") },
        singleLine = true,
        shape = PipeCardShape,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        colors = fieldColors(),
        trailingIcon = {
            TextButton({ visible = !visible }) { Text(if (visible) "HIDE" else "SHOW", color = hw.muted) }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    when (check) {
        is PipeSecret.Result.Invalid -> Text(check.reason, color = hw.danger, style = MaterialTheme.typography.bodySmall)
        is PipeSecret.Result.Ok -> Text("${check.bytes.size} bytes", color = hw.muted, style = MaterialTheme.typography.labelSmall)
        null -> {}
    }
    PrimaryButton(
        onClick = {
            (check as? PipeSecret.Result.Ok)?.let { ok ->
                text = ""
                onSave(ok.bytes.copyOf())
                ok.bytes.fill(0)
            }
        },
        enabled = check is PipeSecret.Result.Ok,
        text = "SAVE PASSPHRASE",
    )
}

/** A device base URL, its canonical destination preview, and one submit button. */
@Composable
private fun UrlForm(label: String, onSubmit: (String) -> Unit) {
    val hw = LocalHwColors.current
    var url by rememberSaveable { mutableStateOf("") }
    val parsed = remember(url) {
        if (url.isBlank()) null else runCatching { Result.success(PipeTarget.parseUrl(url.trim())) }.getOrElse { Result.failure(it) }
    }
    OutlinedTextField(
        value = url,
        onValueChange = { url = it },
        label = { Text("Device base URL") },
        singleLine = true,
        shape = PipeCardShape,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        colors = fieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
    parsed?.onSuccess { target ->
        val kind = when (target.type) { PipeTarget.IPV4 -> "IPv4"; PipeTarget.IPV6 -> "IPv6"; else -> "DNS name, resolved through the VPN" }
        InfoRow("Will approve", target.display())
        Text(kind, color = hw.muted, style = MaterialTheme.typography.labelSmall)
    }
    parsed?.onFailure { e ->
        Text((e as? PipeTarget.Invalid)?.reason ?: "Not a valid URL.", color = hw.danger, style = MaterialTheme.typography.bodySmall)
    }
    PrimaryButton(onClick = { onSubmit(url.trim()); url = "" }, enabled = parsed?.isSuccess == true, text = label)
}

@Composable
private fun fieldColors() = LocalHwColors.current.let { hw ->
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = hw.onGradient, unfocusedTextColor = hw.onGradient, disabledTextColor = hw.muted,
        focusedContainerColor = hw.cardBg, unfocusedContainerColor = hw.cardBg, disabledContainerColor = hw.cardBg,
        cursorColor = hw.accent, focusedBorderColor = hw.accent, unfocusedBorderColor = hw.cardBorder, disabledBorderColor = hw.cardBorder,
        focusedLabelColor = hw.muted, unfocusedLabelColor = hw.muted, disabledLabelColor = hw.muted,
    )
}

/**
 * "Keep the link in the background", and what automatic recovery needs from Android (FW-1); the
 * battery step is the only one the app can prompt for.
 */
@Composable
private fun BackgroundCard(state: PhonePipe.UiState, onLinkBackgroundChange: (Boolean) -> Unit, onAllowBackground: () -> Unit) {
    val hw = LocalHwColors.current
    SectionCard("Background operation") {
        SwitchRow("Keep the link in the background", state.linkBackground, onLinkBackgroundChange)
        Text(
            if (state.linkBackground) {
                "On: the phone link runs whenever it is started, also with the app closed, and comes back after a reboot or an update."
            } else {
                "Off: the phone link runs while the app is open and stops 5 minutes after you leave it (not while a relay " +
                    "stream is live). Opening the app starts it again; it does not start after a reboot or an update. Keep " +
                    "the app open during a firmware update over the phone link."
            },
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
        InfoRow(
            "Battery",
            when {
                state.backgroundRestricted == true -> "Restricted — the phone link cannot run in the background"
                state.batteryUnrestricted == true -> "Unrestricted"
                state.batteryUnrestricted == false -> "Optimized"
                else -> "—"
            },
        )
        if (state.batteryUnrestricted != true) SecondaryButton(onAllowBackground, "ALLOW BACKGROUND USE")
        Text(
            "So the phone link comes back on its own after a crash, an update, Bluetooth off/on or a VPN drop: set battery to " +
                "Unrestricted, turn on Always-on VPN for your VPN app, and leave GrapheneOS's Bluetooth timeout off. After a " +
                "reboot, unlock the phone once. Force stop turns the phone link off until you open the app.",
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

/** The per-session and per-stream record the firmware's F3 log lines up with (row 10). */
@Composable
private fun QualificationLogCard(onExport: () -> Unit, onClear: () -> Unit) {
    val hw = LocalHwColors.current
    var confirmClear by remember { mutableStateOf(false) }
    SectionCard("Qualification log") {
        Text(
            "One line per session and per stream, keyed by the same session id (corr) HardwareOne logs, plus counters " +
                "at export. Times, sizes and codes only: no destinations, addresses, passphrase or content.",
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(onExport, "EXPORT LOG")
            SecondaryButton({ confirmClear = true }, "CLEAR LOG")
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear the qualification log?") },
            text = { Text("Deletes the phone link's session and stream records on this phone, so a new test run starts empty.") },
            confirmButton = { TextButton({ confirmClear = false; onClear() }) { Text("CLEAR") } },
            dismissButton = { TextButton({ confirmClear = false }) { Text("CANCEL") } },
        )
    }
}

@Composable
private fun DiagnosticsCard(state: PhonePipe.UiState) {
    val s = state.stats
    SectionCard("Diagnostics") {
        // The same session id HardwareOne prints on line 1 of `relay status`.
        InfoRow("Session id (corr)", s.corr ?: "—")
        InfoRow("ATT MTU / inner frame", if (s.mtu > 0) "${s.mtu} / ${s.frame}" else "—")
        InfoRow("Sessions", s.sessions.toString())
        InfoRow("Live streams", s.liveStreams.toString())
        InfoRow("OPENs this session / connected", "${s.opens} / ${s.opened}")
        InfoRow("Frames in / out", "${s.framesIn} / ${s.framesOut}")
        InfoRow("Bytes to relay / to device", "${s.bytesDown} / ${s.bytesUp}")
        s.lastOpenOkMs?.let { InfoRow("Last OPEN → OPEN_OK", "$it ms") }
        if (s.refused.isNotEmpty()) InfoRow("Refused (OPEN_ERR)", s.refused.entries.joinToString { "${it.key.name.lowercase()}×${it.value}" })
        if (s.resets.isNotEmpty()) InfoRow("Stream resets", s.resets.entries.joinToString { "${it.key.name.lowercase()}×${it.value}" })
        s.lastEnd?.let { kind ->
            InfoRow("Last session end", kind.name.lowercase() + (s.lastError?.let { " · ${it.name.lowercase()} (${it.code})" } ?: ""))
        }
        s.lastOpenErrMs?.let { InfoRow("Last OPEN → OPEN_ERR", "$it ms") }
        if (s.peerResets > 0 || s.peerCloses > 0) InfoRow("Ended by HardwareOne (RESET / CLOSE)", "${s.peerResets} / ${s.peerCloses}")
        if (s.staleCallbacks > 0 || state.droppedCallbacks > 0) {
            InfoRow("Stale callbacks dropped (engine / retired server)", "${s.staleCallbacks} / ${state.droppedCallbacks}")
        }
    }
}
