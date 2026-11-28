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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.hardwareone.console.R
import com.hardwareone.console.pipe.PhonePipe
import com.hardwareone.console.pipe.PipeConsole
import com.hardwareone.console.pipe.PipeEndKind
import com.hardwareone.console.pipe.PipeError
import com.hardwareone.console.pipe.PipeSecureChannel
import com.hardwareone.console.pipe.PipeStats
import com.hardwareone.console.pipe.PipeWire
import com.hardwareone.console.pipe.PipeSecret
import com.hardwareone.console.pipe.PipeTarget
import com.hardwareone.console.ui.theme.LocalHwColors

private val PipeCardShape = RoundedCornerShape(14.dp)

/**
 * The phone link page: start/stop, the relay switch, the link secret (a pairing code from the
 * device's `phone pair new`, or a passphrase from its `phone secret`), the one relay destination,
 * what background operation needs, and endpoint-free diagnostics. The phone only forwards opaque
 * TLS bytes; HardwareOne keeps its own URL, certificate checks and token, so nothing here
 * configures TLS or HTTP. Wording never claims anything about what HardwareOne stored (R12), and
 * the secret is never shown, only its kind.
 */
@Composable
fun PhonePipeScreen(
    state: PhonePipe.UiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    /** Normalised secret bytes from [PipeSecret.normalize] (a canonical code or a passphrase); the receiver wipes them. */
    onSaveSecret: (ByteArray) -> Unit,
    onSaveTarget: (String) -> Unit,
    onForget: () -> Unit,
    onAllowBackground: () -> Unit,
    /** Exports the qualification log (JSON lines keyed by corr and stream id, no endpoints). */
    onExportLog: () -> Unit,
    onClearLog: () -> Unit,
    onBack: () -> Unit,
    /** The account signed in on the link's console (null: signed out, or the console runs elsewhere). */
    consoleUser: String? = null,
) {
    val hw = LocalHwColors.current
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(hw.gradient))) {
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back", tint = hw.onGradient)
                }
                Spacer(Modifier.size(4.dp))
                Text("BLE relay pipe", color = hw.onGradient, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                if (state.stats.liveStreams > 0) Spinner()
            }
            Spacer(Modifier.height(8.dp))
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PipeStatusCard(state, onStart, onStop)
                RelayCard(state)
                ConsoleCard(state, consoleUser)
                SetupCard(state, onSaveSecret, onSaveTarget, onForget)
                BackgroundCard(state, onAllowBackground)
                if (state.running) DiagnosticsCard(state)
                QualificationLogCard(onExportLog, onClearLog)
                Text(
                    "Path: HardwareOne (TLS) ↔ Bluetooth, encrypted with the link secret ↔ this phone ↔ VPN ↔ home " +
                        "relay. The phone never decrypts TLS, sees no HTTP or token, and connects only to the one approved " +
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
private fun PipeStatusCard(state: PhonePipe.UiState, onStart: () -> Unit, onStop: () -> Unit) {
    val hw = LocalHwColors.current
    SectionCard(if (state.running) "Pipe · RUNNING" else "Pipe · OFF") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.running) SecondaryButton(onStop, "STOP") else PrimaryButton(onStart, enabled = state.isConfigured, text = "START")
        }
        Text(PhonePipe.summary(state), color = hw.onGradient, style = MaterialTheme.typography.bodyLarge)
        // While stopped, the summary line above already is the error.
        if (state.running) state.error?.let { Text(it, color = hw.danger, style = MaterialTheme.typography.bodySmall) }
        if (state.running) {
            InfoRow("Bluetooth", if (state.bluetoothOn == true) "on" else "off")
            InfoRow("Advertising", if (state.advertising) "yes" else (state.advertiseError ?: "no"))
            InfoRow("Session", stageLabel(state.stats.stage))
            // Android cannot tell which app provides the VPN; this only says one covers this app.
            InfoRow("VPN covering this app", when (state.vpnAvailable) { true -> "yes"; false -> "NO — relay connections refused"; null -> "—" })
            if (state.networkPermission == false) {
                Text(
                    "This app has no Network permission, so every relay connection is refused. On GrapheneOS: " +
                        "Settings → Apps → HardwareOne → Permissions → Network.",
                    color = hw.danger,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (state.coolingDownSeconds > 0) InfoRow("Authentication failed or timed out", "retry in ${state.coolingDownSeconds} s")
        } else if (!state.isConfigured) {
            Text(
                "Enter the pairing code or passphrase below before starting. The destination is needed for the relay only.",
                color = hw.muted,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/**
 * The relay switch, separate from starting and stopping the link: with the relay off the link (and
 * the console over it) stays up, and HardwareOne stops routing through the phone (its own
 * status reads "relay off in the app").
 */
@Composable
private fun RelayCard(state: PhonePipe.UiState) {
    val hw = LocalHwColors.current
    val context = LocalContext.current
    SectionCard("Relay") {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Relay HardwareOne's connections", color = hw.onGradient, style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = state.relayEnabled,
                onCheckedChange = { PhonePipe.setRelayEnabled(context, it) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = hw.onGradient,
                    checkedTrackColor = hw.accent,
                    uncheckedThumbColor = hw.muted,
                    uncheckedTrackColor = hw.cardBg,
                ),
            )
        }
        Text(
            when {
                !state.relayEnabled -> "Off: the link stays up, but HardwareOne does not route through this phone (it shows \"relay off in the app\")."
                state.configured?.target == null -> "On, but no destination is approved yet: HardwareOne is told the relay is off until you approve one."
                else -> "On: HardwareOne may route its AI requests through this phone to the approved destination."
            },
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

/** The app console on the link's stream: its state and the auto-attach switch (app-side only). */
@Composable
private fun ConsoleCard(state: PhonePipe.UiState, user: String?) {
    val hw = LocalHwColors.current
    val context = LocalContext.current
    val console by PhonePipe.console.state.collectAsState()
    val up = state.running && state.stats.stage == "ready"
    SectionCard("App console") {
        val line = when {
            console == PipeConsole.State.OPEN -> "open" + if (user != null) " (signed in as $user)" else " (signed out)"
            console == PipeConsole.State.OPENING -> "opening"
            up && !state.stats.consoleOffered -> "not offered"
            console == PipeConsole.State.NOT_OFFERED -> "not offered"
            else -> "off"
        }
        InfoRow("Console", line)
        if (up && !state.stats.consoleOffered) {
            Text(consoleNotOfferedText(state), color = hw.muted, style = MaterialTheme.typography.labelSmall)
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Open the console when the phone link is up",
                color = hw.onGradient,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = state.consoleAuto,
                onCheckedChange = { PhonePipe.setConsoleAuto(context, it) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = hw.onGradient,
                    checkedTrackColor = hw.accent,
                    uncheckedThumbColor = hw.muted,
                    uncheckedTrackColor = hw.cardBg,
                ),
            )
        }
        Text(
            if (state.consoleAuto) {
                "On: the app's console attaches to the link whenever HardwareOne offers it, unless you are " +
                    "connected directly. Detach it on the Devices page; the link and relay stay up."
            } else {
                "Off: attach it from the Devices page (\"HardwareOne (via phone link)\")."
            },
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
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
    onSaveTarget: (String) -> Unit,
    onForget: () -> Unit,
) {
    val hw = LocalHwColors.current
    var confirmForget by remember { mutableStateOf(false) }
    var changingSecret by rememberSaveable { mutableStateOf(false) }
    var changingTarget by rememberSaveable { mutableStateOf(false) }
    val configured = state.configured
    SectionCard("Pipe setup") {
        if (configured?.hasSecret == true && !changingSecret) {
            InfoRow(
                "Link secret",
                when (configured.secretKind) {
                    PipeSecret.Kind.CODE -> "pairing code"
                    PipeSecret.Kind.PASSPHRASE -> "passphrase (relay only)"
                    null -> "set"
                },
            )
            SecondaryButton({ changingSecret = true }, "CHANGE SECRET")
        } else {
            if (state.secretUnreadable) {
                Text("The stored secret can no longer be read on this phone. Enter it again.", color = hw.danger, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "On HardwareOne, run phone pair new on its serial console or OLED (super admin): it shows a 16-symbol " +
                    "pairing code once and opens pairing for 3 minutes. Type the code here (dashes, spaces and case do not " +
                    "matter). A code from phone pair new gives the relay and (with bleconsole on) the app console.\n\n" +
                    "Alternatively, set a passphrase there with phone secret <passphrase> (serial or OLED, never over Bluetooth) " +
                    "and enter the same passphrase here, following the rules below: it gives the relay only. Then run " +
                    "openphone and phone pair there while this phone is advertising.\n\n" +
                    "The secret never leaves this phone. Changing it ends the current session.",
                color = hw.muted,
                style = MaterialTheme.typography.labelSmall,
            )
            SecretForm(onSave = { secret -> changingSecret = false; onSaveSecret(secret) })
            if (configured?.hasSecret == true) SecondaryButton({ changingSecret = false }, "KEEP CURRENT SECRET")
        }
        val target = configured?.target
        if (target != null && !changingTarget) {
            InfoRow("Relay destination", target)
            SecondaryButton({ changingTarget = true }, "CHANGE DESTINATION")
        } else {
            Text(
                "For the relay: enter HardwareOne's AI base URL exactly as configured on it (https://…/v1). Only that host " +
                    "and port will be reachable. Changing it ends streams to the old destination; the secure session stays up.",
                color = hw.muted,
                style = MaterialTheme.typography.labelSmall,
            )
            UrlForm(label = "APPROVE DESTINATION") { url -> changingTarget = false; onSaveTarget(url) }
            if (target != null) SecondaryButton({ changingTarget = false }, "KEEP DESTINATION")
        }
        val last = configured?.lastAuthenticatedAt ?: 0L
        InfoRow(
            "Last authenticated pipe",
            if (last <= 0L) "never" else DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString(),
        )
        if (configured != null) SecondaryButton({ confirmForget = true }, "FORGET")
    }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget the pipe settings?") },
            text = {
                Text(
                    "Deletes this phone's link secret and approved destination, and stops the pipe. Nothing stored on " +
                        "HardwareOne changes: run phone forget there (and phone secret clear) if you no longer want it.",
                )
            },
            confirmButton = { TextButton({ confirmForget = false; onForget() }) { Text("FORGET") } },
            dismissButton = { TextButton({ confirmForget = false }) { Text("CANCEL") } },
        )
    }
}

/**
 * A masked field for a pairing code or a passphrase, with the firmware's rules checked as you type
 * (Q6): a valid code in any spelling is saved in its canonical form, anything else must pass the
 * passphrase rules. The text lives only in this composable's memory (never in saved instance
 * state) and is cleared on save; the code is never echoed back.
 */
@Composable
private fun SecretForm(onSave: (ByteArray) -> Unit) {
    val hw = LocalHwColors.current
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val check = remember(text) { if (text.isEmpty()) null else PipeSecret.normalize(text) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Pairing code or passphrase") },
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
        is PipeSecret.Result.Ok -> Text(
            if (check.kind == PipeSecret.Kind.CODE) "Valid pairing code" else "Passphrase · ${check.bytes.size} bytes (relay only)",
            color = hw.muted,
            style = MaterialTheme.typography.labelSmall,
        )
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
        text = "SAVE SECRET",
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

/** What automatic recovery needs from Android (FW-1); the battery step is the only one the app can prompt for. */
@Composable
private fun BackgroundCard(state: PhonePipe.UiState, onAllowBackground: () -> Unit) {
    val hw = LocalHwColors.current
    SectionCard("Background operation") {
        InfoRow(
            "Battery",
            when {
                state.backgroundRestricted == true -> "Restricted — the pipe cannot run in the background"
                state.batteryUnrestricted == true -> "Unrestricted"
                state.batteryUnrestricted == false -> "Optimized"
                else -> "—"
            },
        )
        if (state.batteryUnrestricted != true) SecondaryButton(onAllowBackground, "ALLOW BACKGROUND USE")
        Text(
            "So the pipe comes back on its own after a crash, an update, Bluetooth off/on or a VPN drop: set battery to " +
                "Unrestricted, turn on Always-on VPN for your VPN app, and leave GrapheneOS's Bluetooth timeout off. After a " +
                "reboot, unlock the phone once. Force stop turns the pipe off until you open the app.",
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
            text = { Text("Deletes the pipe's session and stream records on this phone, so a new test run starts empty.") },
            confirmButton = { TextButton({ confirmClear = false; onClear() }) { Text("CLEAR") } },
            dismissButton = { TextButton({ confirmClear = false }) { Text("CANCEL") } },
        )
    }
}

@Composable
private fun DiagnosticsCard(state: PhonePipe.UiState) {
    val s = state.stats
    SectionCard("Diagnostics") {
        // The same session id HardwareOne prints as corr= in `relay status`.
        InfoRow("Session id (corr)", s.corr ?: "—")
        InfoRow("Relay announced", if (s.relayOn) "on" else "off")
        InfoRow("Console (device offers / open)", "${if (s.consoleOffered) "yes" else "no"} / ${if (s.consoleOpen) "yes" else "no"}")
        InfoRow("ATT MTU / inner frame", if (s.mtu > 0) "${s.mtu} / ${s.frame}" else "—")
        InfoRow("Sessions", s.sessions.toString())
        InfoRow("Live streams", s.liveStreams.toString())
        InfoRow("OPENs this session / connected", "${s.opens} / ${s.opened}")
        InfoRow("Frames in / out", "${s.framesIn} / ${s.framesOut}")
        InfoRow("Bytes to relay / to device", "${s.bytesDown} / ${s.bytesUp}")
        s.lastOpenOkMs?.let { InfoRow("Last OPEN → OPEN_OK", "$it ms") }
        if (s.refused.isNotEmpty()) InfoRow("Refused (OPEN_ERR)", s.refused.entries.joinToString { "${it.key.label}×${it.value}" })
        if (s.resets.isNotEmpty()) InfoRow("Stream resets", s.resets.entries.joinToString { "${it.key.label}×${it.value}" })
        InfoRow("Capabilities (common / device)", if (s.caps != 0L || s.deviceCaps != 0L) "${capsText(s.caps)} / 0x${s.deviceCaps.toString(16)}" else "—")
        s.lastEnd?.let { kind ->
            InfoRow("Last session end", kind.name.lowercase() + lastErrorText(s).let { if (it != null) " · $it" else "" })
            if (kind == PipeEndKind.VERSION) InfoRow("Meaning", channelVersionText(s))
            else s.lastErrorCode?.let { code -> PipeError.userText(code)?.let { InfoRow("Meaning", it) } }
        }
        s.lastOpenErrMs?.let { InfoRow("Last OPEN → OPEN_ERR", "$it ms") }
        if (s.peerResets > 0 || s.peerCloses > 0) InfoRow("Ended by HardwareOne (RESET / CLOSE)", "${s.peerResets} / ${s.peerCloses}")
        if (s.staleCallbacks > 0 || state.droppedCallbacks > 0) {
            InfoRow("Stale callbacks dropped (engine / retired server)", "${s.staleCallbacks} / ${state.droppedCallbacks}")
        }
    }
}

/** The last end's code as the firmware names it (`must-understand (19)`, `other (42)`), or null. */
internal fun lastErrorText(s: PipeStats): String? {
    val code = s.lastErrorCode ?: s.lastError?.code ?: return null
    if (code == 0 && s.lastError == null) return null
    return "${PipeError.labelOf(code)} ($code)"
}

/**
 * The outer channel version refusal (REJECT `05 04 <version>`, or a HELLO_ACK of another version):
 * what each side speaks, when the device said so. Never a wrong pairing code or passphrase.
 */
internal fun channelVersionText(s: PipeStats): String {
    val device = s.deviceChannelVersion?.let { "HardwareOne speaks $it, " } ?: ""
    return "Phone link channel version mismatch (${device}this app ${PipeSecureChannel.CHANNEL_VERSION}): update the app or the firmware"
}

/** The common capability word with its known bits named, e.g. `0x3 (relay, console)`. */
internal fun capsText(caps: Long): String {
    val names = buildList {
        if (caps and PipeWire.CAP_RELAY != 0L) add("relay")
        if (caps and PipeWire.CAP_CONSOLE != 0L) add("console")
    }
    return "0x${caps.toString(16)}" + if (names.isEmpty()) "" else names.joinToString(", ", " (", ")")
}
