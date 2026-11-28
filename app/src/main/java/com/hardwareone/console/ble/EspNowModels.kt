package com.hardwareone.console.ble

import org.json.JSONObject

/**
 * Parsed replies for the Phase-1 ESP-NOW `... json` commands (driven over BLE exactly like
 * `status json`). Each tolerates the `{"schema":1,"ok":false,"error":...}` envelope — absence
 * of `ok:false` means success — and exposes that reason as [error] so the screen can show it
 * (e.g. "ESP-NOW not initialized") instead of an empty card.
 */

/** The error reason if the reply is an error envelope, else null. */
private fun errorOf(o: JSONObject): String? =
    if (o.has("ok") && !o.optBoolean("ok", true)) o.optString("error").ifEmpty { "error" } else null

/**
 * True for the reply a stopped ESP-NOW gives: `{"ok":false,"error":"ESP-NOW not initialized"}`
 * (espnowencstatus/list/meshstatus json), the text `Error: ESP-NOW not initialized. Run
 * 'openespnow' first.`, or the `not initialized` code of the relay acknowledgements.
 */
fun isEspNowNotRunning(error: String?): Boolean =
    error != null && error.contains("not initialized", ignoreCase = true)

/** `espnowmode json` → direct/mesh. Since firmware 1.0 [enabled] is the start-at-boot setting
 *  (`espnowautostart`), not whether ESP-NOW runs now: that is `espnowencstatus json`. */
data class EspNowMode(val enabled: Boolean, val mode: String, val error: String?) {
    companion object {
        fun parse(json: String): EspNowMode? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowMode(false, "", it) }
            return EspNowMode(o.optBoolean("enabled"), o.optString("mode"), null)
        }
    }
}

/** `espnowencstatus json` → encryption state (fingerprint/length only when encrypted). */
data class EspNowEnc(
    val running: Boolean,
    val encrypted: Boolean,
    val passphraseSet: Boolean,
    val keyFingerprint: String,
    val error: String?,
) {
    companion object {
        fun parse(json: String): EspNowEnc? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowEnc(false, false, false, "", it) }
            return EspNowEnc(
                running = o.optBoolean("running"),
                encrypted = o.optBoolean("encrypted"),
                passphraseSet = o.optBoolean("passphraseSet"),
                keyFingerprint = o.optString("keyFingerprint"),
                error = null,
            )
        }
    }
}

/** `espnowmeshrole json` → role + master/backup targets. */
data class EspNowMeshRole(
    val role: String,
    val masterMac: String,
    val backupEnabled: Boolean,
    val backupMac: String,
    val error: String?,
) {
    companion object {
        fun parse(json: String): EspNowMeshRole? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowMeshRole("", "", false, "", it) }
            return EspNowMeshRole(
                role = o.optString("role"),
                masterMac = o.optString("masterMac"),
                backupEnabled = o.optBoolean("backupEnabled"),
                backupMac = o.optString("backupMac"),
                error = null,
            )
        }
    }
}

/**
 * `espnowdeviceinfo json` → this device's mesh identity/metadata (any string may be "").
 * [name] is the stored device name ("" when none is set: ESP-NOW does not start without one);
 * [nameValid] is false when the stored name breaks the rule; [deviceNameSet] is the same answer
 * under the key other replies use. Both default to true on a reply without them.
 */
data class EspNowDeviceInfo(
    val name: String,
    val friendlyName: String,
    val room: String,
    val zone: String,
    val tags: String,
    val stationary: Boolean,
    val meshRole: String,
    val mac: String,
    val error: String?,
    val nameValid: Boolean = true,
    val deviceNameSet: Boolean = true,
) {
    companion object {
        fun parse(json: String): EspNowDeviceInfo? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowDeviceInfo("", "", "", "", "", false, "", "", it) }
            return EspNowDeviceInfo(
                nameValid = o.optBoolean("nameValid", true),
                deviceNameSet = o.optBoolean("deviceNameSet", true),
                name = o.optString("name"),
                friendlyName = o.optString("friendlyName"),
                room = o.optString("room"),
                zone = o.optString("zone"),
                tags = o.optString("tags"),
                stationary = o.optBoolean("stationary"),
                meshRole = o.optString("meshRole"),
                mac = o.optString("mac"),
                error = null,
            )
        }
    }
}

/** `espnowlist json` → paired devices (config view). Every paired device's frames are sealed in
 *  its session since firmware 1.0, so `encrypted` is always true and is not read. */
data class EspNowPaired(val devices: List<Device>, val error: String?) {
    data class Device(val mac: String, val name: String, val meshId: Int)

    companion object {
        fun parse(json: String): EspNowPaired? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowPaired(emptyList(), it) }
            val arr = o.optJSONArray("devices")
            val list = buildList {
                if (arr != null) for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    add(Device(d.optString("mac"), d.optString("name"), d.optInt("meshId")))
                }
            }
            return EspNowPaired(list, null)
        }
    }
}

/**
 * The three states of a paired mesh peer (firmware 1.0, `System_ESPNow_PeerStateCore.h`):
 * online = heard within 30 s, proven both ways AND an encrypted session (commands work);
 * connecting = heard, but one-way or no session yet; offline = not heard within 30 s.
 */
enum class EspNowPeerState(val label: String) {
    ONLINE("online"), CONNECTING("connecting"), OFFLINE("offline");

    companion object {
        /** The `state` word, or — on a reply without it — [fallbackAlive] (heard at all / online). */
        fun of(state: String, fallbackAlive: Boolean): EspNowPeerState = when (state) {
            "online" -> ONLINE
            "connecting" -> CONNECTING
            "offline" -> OFFLINE
            else -> if (fallbackAlive) ONLINE else OFFLINE
        }
    }
}

/** `espnowdevices json` → mesh peers with smart-home metadata + liveness (the gateway's cached
 *  `gMeshPeerMeta`). Same per-peer record the web's `/api/espnow/metadata` serves. Since 1.0
 *  `online` is strict (two-way + session) and `state` says the rest; [pendingRoom]/[pendingTags]
 *  are what the peer announces but this gateway has not accepted; [notShown] counts devices that
 *  did not fit the reply. */
data class EspNowMeshDevices(val devices: List<Device>, val error: String?, val notShown: Int = 0) {
    data class Device(
        val mac: String,
        val deviceName: String,
        val friendlyName: String,
        val room: String,
        val zone: String,
        val tags: String,
        val stationary: Boolean,
        val online: Boolean,
        val lastSeenSec: Long,
        val source: String,
        val state: EspNowPeerState = if (online) EspNowPeerState.ONLINE else EspNowPeerState.OFFLINE,
        val pendingRoom: String = "",
        val pendingTags: String = "",
    ) {
        /** Best display label: friendly name → device name → MAC. */
        val label: String get() = friendlyName.ifEmpty { deviceName.ifEmpty { mac } }
    }

    companion object {
        fun parse(json: String): EspNowMeshDevices? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowMeshDevices(emptyList(), it) }
            val arr = o.optJSONArray("devices")
            val list = buildList {
                if (arr != null) for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    val online = d.optBoolean("online")
                    add(
                        Device(
                            mac = d.optString("mac"),
                            deviceName = d.optString("deviceName"),
                            friendlyName = d.optString("friendlyName"),
                            room = d.optString("room"),
                            zone = d.optString("zone"),
                            tags = d.optString("tags"),
                            stationary = d.optBoolean("stationary"),
                            online = online,
                            lastSeenSec = d.optLong("lastSeenSec"),
                            source = d.optString("source"),
                            state = EspNowPeerState.of(d.optString("state"), online),
                            pendingRoom = d.optString("pendingRoom"),
                            pendingTags = d.optString("pendingTags"),
                        ),
                    )
                }
            }
            return EspNowMeshDevices(list, null, o.optInt("notShown"))
        }
    }
}

/**
 * `espnowmessages json [sinceSeq] [mac]` → buffered peer messages (and relayed results).
 *
 * Bidirectional shared history: [Message.sent] gives direction. Long messages are CHUNKED into
 * separate records that share a [Message.reqId] with [Message.piece]/[Message.of] — the client
 * reassembles (group by reqId, order by piece, concat msg). [Message.sendState] is the durable
 * delivery state of a sent record (see [EspNowChatLine.stateLabel]); [Message.reason] names why a
 * refused (5) send was refused. [Message.result] is set on a received remote-command row that is
 * not a plain result: `busy`, `refused`, `noAnswer`, `noResult` or `late` ("" otherwise).
 */
data class EspNowMessages(val messages: List<Message>, val error: String?) {
    data class Message(
        val seq: Long,
        val reqId: Long,
        val piece: Int,
        val of: Int,
        val mac: String,
        val name: String,
        val msg: String,
        val sent: Boolean,
        val sendState: Int,
        /** Record type (firmware `LogMessageType`): [TYPE_TEXT]=0 is the only chat line; every other
         *  value is a non-chat record — 1-5 file-transfer events, [TYPE_CMD_RESULT]=6 remote-command
         *  output, [TYPE_SYSTEM_EVENT]=7 system/mesh event (BOOT, metadata). The app keys off
         *  "type != TYPE_TEXT ⇒ not chat", so any future non-chat type is excluded automatically. */
        val type: Int,
        val result: String = "",
        val reason: String = "",
    )

    companion object {
        // Mirror of firmware `LogMessageType`. Only TEXT is a chat line; anything nonzero is not.
        const val TYPE_TEXT = 0
        const val TYPE_FILE_RECV_OK = 4     // "Received file: <name>" (this device stored it)
        const val TYPE_FILE_RECV_FAILED = 5 // "Failed to receive: <name>"
        const val TYPE_CMD_RESULT = 6   // remote command output → Command tab, never chat
        const val TYPE_SYSTEM_EVENT = 7 // BOOT / metadata / mesh events → never chat

        fun parse(json: String): EspNowMessages? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowMessages(emptyList(), it) }
            val list = buildList {
                o.optJSONArray("messages")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        add(
                            Message(
                                seq = m.optLong("seq"),
                                reqId = m.optLong("reqId"),
                                piece = m.optInt("piece", 1),
                                of = m.optInt("of", 1),
                                mac = m.optString("mac"),
                                name = m.optString("name"),
                                msg = m.optString("msg"),
                                sent = m.optBoolean("sent"),
                                sendState = m.optInt("sendState"),
                                type = m.optInt("type"),
                                result = m.optString("result"),
                                reason = m.optString("reason"),
                            ),
                        )
                    }
                }
            }
            return EspNowMessages(list, null)
        }
    }
}

/**
 * One reassembled line in a peer's message feed. [state] is the sent record's delivery state
 * (`sendState`) for outgoing lines, or -1 for received; [reason] is the refusal word of state 5.
 */
data class EspNowChatLine(
    val from: String,
    val text: String,
    val outgoing: Boolean,
    val state: Int = -1,
    val reason: String = "",
) {
    companion object {
        /**
         * The label of a sent message's `sendState` (System_ESPNow.cpp `cmd_espnow_messages`):
         * 0 pending, 1 delivered (the peer accepted it), 2 and 3 no answer (3: the session never
         * opened), 4 busy, 5 refused with a reason. Second: whether it is a failure.
         */
        fun stateLabel(state: Int, reason: String = ""): Pair<String, Boolean> = when (state) {
            0 -> "sending…" to false
            1 -> "delivered" to false
            2 -> "no answer" to true
            3 -> "no answer (no session)" to true
            4 -> "busy, send again" to true
            5 -> (if (reason.isNotEmpty()) "refused: ${reason.replace('_', ' ')}" else "refused") to true
            else -> "state $state" to true
        }
    }
}

/**
 * Relay acknowledgement (`espnowremote json …`, `espnowfetch json …`): `{"ok":true,"reqId":N}` with
 * `"queued":true` while the session opens (fetch adds a `hint`, ignored), or `{"ok":false,"error":…}`.
 */
data class EspNowAck(val ok: Boolean, val reqId: Long, val error: String?, val queued: Boolean = false) {
    companion object {
        fun parse(json: String): EspNowAck? {
            val o = runCatching { JSONObject(json.trim()) }.getOrNull() ?: return null
            val ok = o.optBoolean("ok", false)
            if (ok && o.optLong("reqId") == 0L) return null // an accept without an id cannot be followed
            return EspNowAck(
                ok, o.optLong("reqId"),
                if (ok) null else o.optString("error").ifEmpty { "failed" },
                queued = ok && o.optBoolean("queued"),
            )
        }

        /** A sentence for a refusal code; an unknown code is shown as a plain failure. */
        fun describe(error: String): String = when (error) {
            "not initialized" -> "ESP-NOW is not running on this device."
            "encryption required" -> "ESP-NOW encryption is off. Set a mesh passphrase and pair securely."
            "usage" -> "The device did not accept the request (usage)."
            "not paired" -> "This device is not paired with the gateway (a gateway before firmware 1.0 also answers this)."
            "self target" -> "That address is the gateway itself."
            "command too long" -> "The user name, password and command are over ${EspNowRemote.MAX_FORWARD_BYTES} bytes."
            "no peer entry" -> "The device is not in the gateway's mesh peer table."
            "send failed" -> "The gateway could not send the request. Try again in a few seconds."
            "bad path arg" -> "The path cannot be sent (it must be one quoted token)."
            "out of memory" -> "The gateway is out of memory."
            else -> "Failed: $error"
        }
    }
}

/** `espnowsend json <mac> <text>` → `{"ok":true,"msgId":N[,"queued":true]}` or `{"ok":false,"error":…}`. */
data class EspNowSendAck(val ok: Boolean, val msgId: Long, val queued: Boolean, val error: String?) {
    companion object {
        fun parse(json: String): EspNowSendAck? {
            val o = runCatching { JSONObject(json.trim()) }.getOrNull() ?: return null
            if (!o.has("ok")) return null
            val ok = o.optBoolean("ok", false)
            return EspNowSendAck(
                ok, o.optLong("msgId"), ok && o.optBoolean("queued"),
                if (ok) null else o.optString("error").ifEmpty { "failed" },
            )
        }

        /** A sentence for a send refusal (System_ESPNow.cpp `cmd_espnow_send`). */
        fun describe(error: String): String = when (error) {
            "usage" -> "The message was not accepted (usage)."
            "not found" -> "This device is not paired with the gateway."
            "self target" -> "That address is the gateway itself."
            "too long" -> "The message is over ${EspNowRemote.MAX_MESSAGE_BYTES} bytes. Send it as a file."
            "no session" -> "No secure session with the device yet, and a long message needs one. Try again in a few seconds."
            "waiting queue full" -> "Messages already wait for the session to open. Try again in a few seconds."
            "send failed" -> "The message could not be sent."
            else -> "Not sent: $error"
        }
    }
}

/**
 * How one remote request (`espnowremote json …`) ended, from the `espnowmessages json` rows under
 * its reqId. A tracked request ends in exactly one terminal row: the output, or a row whose
 * `result` is busy/refused/noAnswer/noResult (System_ESPNow.cpp `remoteCmdShowOutcome`). After
 * noResult or noAnswer a `late` result may still follow; it replaces the verdict. Plain rows that
 * come before the result are the command's streamed output (they extend the firmware's 30 s
 * deadline), which this cannot tell from the result itself.
 */
data class EspNowRemoteOutcome(val kind: Kind, val text: String, val output: String) {
    enum class Kind { PENDING, RESULT, LATE, BUSY, REFUSED, NO_ANSWER, NO_RESULT }

    /** An outcome row: the request ended without its output (a late result may still replace it). */
    val isFailure: Boolean get() = kind == Kind.BUSY || kind == Kind.REFUSED || kind == Kind.NO_ANSWER || kind == Kind.NO_RESULT

    companion object {
        fun of(records: Collection<EspNowMessages.Message>, reqId: Long): EspNowRemoteOutcome {
            if (reqId == 0L) return EspNowRemoteOutcome(Kind.PENDING, "", "")
            val rows = records.filter { !it.sent && it.reqId == reqId && it.type == EspNowMessages.TYPE_CMD_RESULT }
                .sortedBy { it.seq }
            if (rows.isEmpty()) return EspNowRemoteOutcome(Kind.PENDING, "", "")
            val late = rows.filter { it.result == "late" }
            if (late.isNotEmpty()) {
                val text = late.joinToString("") { it.msg }
                return EspNowRemoteOutcome(Kind.LATE, text, text)
            }
            val plain = rows.filter { it.result.isEmpty() }.joinToString("") { it.msg }
            val end = rows.lastOrNull { it.result.isNotEmpty() }
            val kind = when (end?.result) {
                null -> Kind.RESULT
                "busy" -> Kind.BUSY
                "refused" -> Kind.REFUSED
                "noAnswer" -> Kind.NO_ANSWER
                "noResult" -> Kind.NO_RESULT
                else -> Kind.NO_RESULT // an outcome this app does not know: still not a result
            }
            return EspNowRemoteOutcome(kind, end?.msg ?: plain, plain)
        }
    }
}

/**
 * How an `espnowfetch json` ended. The gateway asks the peer to run `espnowsendfile`; that
 * command's answer comes back as the result row of the fetch's reqId: `Stored on <dev>: <name>
 * (<n> bytes)`, `Error: '<name>' was not stored on <dev>: <reason>.` (or another `Error:`), or
 * `Unknown: …` (sent, receipt not confirmed). The outcome rows of [EspNowRemoteOutcome] apply too.
 */
data class EspNowFetchOutcome(val kind: Kind, val text: String) {
    enum class Kind { PENDING, STORED, FAILED, UNKNOWN, NO_RESULT }

    companion object {
        fun of(records: Collection<EspNowMessages.Message>, reqId: Long): EspNowFetchOutcome {
            val r = EspNowRemoteOutcome.of(records, reqId)
            return when (r.kind) {
                EspNowRemoteOutcome.Kind.PENDING -> EspNowFetchOutcome(Kind.PENDING, "")
                // No result in 30 s is not the end of a long transfer: its result comes late.
                EspNowRemoteOutcome.Kind.NO_RESULT -> EspNowFetchOutcome(Kind.NO_RESULT, r.text.trim())
                EspNowRemoteOutcome.Kind.BUSY, EspNowRemoteOutcome.Kind.REFUSED,
                EspNowRemoteOutcome.Kind.NO_ANSWER -> EspNowFetchOutcome(Kind.FAILED, r.text.trim())
                else -> {
                    val t = r.output.trim()
                    when {
                        t.startsWith("Stored") -> EspNowFetchOutcome(Kind.STORED, t)
                        t.startsWith("Unknown:") -> EspNowFetchOutcome(Kind.UNKNOWN, t)
                        CommandReply.isTextFailure(t) -> EspNowFetchOutcome(Kind.FAILED, t)
                        t.isEmpty() -> EspNowFetchOutcome(Kind.PENDING, "")
                        else -> EspNowFetchOutcome(Kind.UNKNOWN, t)
                    }
                }
            }
        }
    }
}

/**
 * Building the relay lines with the leading `json` flag (firmware 1.0):
 * ```
 * espnowremote json <mac> <user> <pass> <command...>
 * espnowfetch  json <mac> <user> <pass> "<path>"
 * ```
 * The flag is the unquoted first word and is never forwarded; everything after the password goes
 * to the peer as typed. User and password are read by the device's escape-free tokenizer
 * ([CommandReply.token]). The credential block and the forwarded command must fit one frame:
 * user + password + command bytes ≤ [MAX_FORWARD_BYTES] (`System_ESPNow_CredentialCore.h`).
 */
object EspNowRemote {
    const val MAX_FORWARD_BYTES = 214
    /** `ESPNOW_TEXT_MAX_LEN`: the longest `espnowsend` message. */
    const val MAX_MESSAGE_BYTES = 1024
    /** `kFileSlotNameMax`: the longest file name a transfer takes (63 on a LittleFS inbox). */
    const val MAX_FILE_NAME_BYTES = 96
    /** `kFileSlotMaxStreamSize`: the largest file one transfer takes. */
    const val MAX_FILE_BYTES = 4L * 1024 * 1024

    /** A line to send, or why it cannot be sent. */
    data class Built(val line: String?, val error: String?)

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    private fun credentials(user: String, pass: String): Pair<String, String>? {
        val u = CommandReply.token(user) ?: return null
        val p = CommandReply.token(pass) ?: return null
        return u to p
    }

    private const val CANNOT_SEND =
        "The user name or password cannot be sent: it starts with a double quote, or has both a double quote and a space."

    /** `espnowremote json <mac> <user> <pass> <command>`; [command] is forwarded as typed. */
    fun remote(mac: String, user: String, pass: String, command: String): Built {
        val cmd = command.trim()
        if (cmd.isEmpty()) return Built(null, "Type a command to run.")
        val (u, p) = credentials(user, pass) ?: return Built(null, CANNOT_SEND)
        val size = bytes(user) + bytes(pass) + bytes(cmd)
        if (size > MAX_FORWARD_BYTES) {
            return Built(null, "User name, password and command are $size bytes; one remote command takes $MAX_FORWARD_BYTES. Shorten the command.")
        }
        return Built("espnowremote json $mac $u $p $cmd", null)
    }

    /**
     * `espnowfetch json <mac> <user> <pass> "<path>"`. The peer is asked to run
     * `espnowsendfile <gatewayName> "<path>"`, which is what the size limit counts.
     */
    fun fetch(mac: String, user: String, pass: String, path: String, gatewayName: String): Built {
        if ('"' in path) return Built(null, "A path with a double quote in it cannot be sent.")
        val (u, p) = credentials(user, pass) ?: return Built(null, CANNOT_SEND)
        val forwarded = "espnowsendfile $gatewayName \"$path\""
        val size = bytes(user) + bytes(pass) + bytes(forwarded)
        if (size > MAX_FORWARD_BYTES) {
            return Built(null, "User name, password and path are too long for one remote request ($size of $MAX_FORWARD_BYTES bytes). Shorten the path.")
        }
        return Built("espnowfetch json $mac $u $p \"$path\"", null)
    }

    /** A Files-tab listing: `files json "<path>"` run on the peer through [remote]. */
    fun browse(mac: String, user: String, pass: String, path: String): Built {
        if ('"' in path) return Built(null, "A path with a double quote in it cannot be sent.")
        return remote(mac, user, pass, "files json \"$path\"")
    }

    /** The exact byte count of a `"<n> bytes"` size label from `files json`, or null. */
    fun sizeBytes(sizeLabel: String): Long? =
        Regex("""^\s*(\d+)\s+bytes?\s*$""").find(sizeLabel)?.groupValues?.get(1)?.toLongOrNull()
}

/**
 * The device-name rule (firmware `System_DeviceName.h`, checked by `devicename`): 1-31 bytes of
 * ASCII letters, digits and '-', not starting or ending with '-', not `clear`/`all`/`json`/`none`,
 * and not reading as a MAC address. [check] returns the firmware's wording for a refused name.
 */
object DeviceName {
    const val MAX_LEN = 31

    fun check(name: String): String? {
        if (name.isEmpty()) return "The device name is empty."
        if (name.length > MAX_LEN) return "The device name is longer than 31 bytes."
        if (!name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) {
            return "The device name may contain only letters, digits and '-' (no spaces, '_' or other characters)."
        }
        if (name.startsWith('-')) return "The device name may not start with '-'."
        if (name.endsWith('-')) return "The device name may not end with '-'."
        if (name.lowercase() in setOf("clear", "all", "json", "none")) {
            return "The device name may not be clear, all, json or none."
        }
        if (readsAsAddress(name)) return "The device name may not read as a MAC address."
        return null
    }

    /** Twelve hex digits with any ':' '-' ' ' between them, or hex digits with ≥ 5 separators. */
    private fun readsAsAddress(s: String): Boolean {
        var hex = 0
        var seps = 0
        for (c in s) {
            when {
                c == ':' || c == '-' || c == ' ' -> seps++
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' -> hex++
                else -> return false
            }
        }
        return hex == 12 || (hex > 0 && seps >= 5)
    }
}

/** `espnowmeshstatus json` → live mesh peers + discovered (unpaired) devices. [peersNotShown] and
 *  [unpairedNotShown] count rows that did not fit the reply. */
data class EspNowMeshStatus(
    val peers: List<Peer>,
    val unpaired: List<Unpaired>,
    val error: String?,
    val peersNotShown: Int = 0,
    val unpairedNotShown: Int = 0,
) {
    /**
     * A known mesh peer. [alive] now only means "heard at all"; [state] is the one to show.
     * [link] is `twoWay`/`oneWay`/`none`; [lastTwoWayAgeMs] is null when never proven both ways.
     */
    data class Peer(
        val mac: String,
        val name: String,
        val alive: Boolean,
        val secondsSinceHeartbeat: Int,
        val heartbeatCount: Int,
        val state: EspNowPeerState = if (alive) EspNowPeerState.ONLINE else EspNowPeerState.OFFLINE,
        val link: String = "",
        val lastTwoWayAgeMs: Long? = null,
        val peerHeardRssi: Int = 0,
    )

    /** A heard-but-unpaired device (has rssi). */
    data class Unpaired(
        val mac: String,
        val name: String,
        val rssi: Int,
        val secondsSinceLastSeen: Int,
    )

    companion object {
        fun parse(json: String): EspNowMeshStatus? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let { return EspNowMeshStatus(emptyList(), emptyList(), it) }
            val peers = buildList {
                o.optJSONArray("peers")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val p = arr.optJSONObject(i) ?: continue
                        val alive = p.optBoolean("alive")
                        add(
                            Peer(
                                mac = p.optString("mac"),
                                name = p.optString("name"),
                                alive = alive,
                                secondsSinceHeartbeat = p.optInt("secondsSinceHeartbeat"),
                                heartbeatCount = p.optInt("heartbeatCount"),
                                state = EspNowPeerState.of(p.optString("state"), alive),
                                link = p.optString("link"),
                                lastTwoWayAgeMs = if (p.has("lastTwoWayAgeMs") && !p.isNull("lastTwoWayAgeMs")) p.optLong("lastTwoWayAgeMs") else null,
                                peerHeardRssi = p.optInt("peerHeardRssi"),
                            ),
                        )
                    }
                }
            }
            val unpaired = buildList {
                o.optJSONArray("unpaired")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val u = arr.optJSONObject(i) ?: continue
                        add(
                            Unpaired(
                                mac = u.optString("mac"),
                                name = u.optString("name"),
                                rssi = u.optInt("rssi"),
                                secondsSinceLastSeen = u.optInt("secondsSinceLastSeen"),
                            ),
                        )
                    }
                }
            }
            return EspNowMeshStatus(peers, unpaired, null, o.optInt("peersNotShown"), o.optInt("unpairedNotShown"))
        }
    }
}

/**
 * `bondstatus json` → the bonded-pair status from the BLE-connected device's view (it tracks the
 * peer live via the bond heartbeat). Bond mode is EXPERIMENTAL in firmware 1.0.
 *
 * [agreement] is what the partner answered about the bond (`unknown`/`agreed`/`declined`) with
 * [agreementReason] (`not_bonded`, `bonded_elsewhere`, `ended`, `role_conflict`, `no_bond_build`);
 * [roleChosen]/[roleSource] say how this device's role came about (`chosen`, `partner`, `kept`,
 * `address`); [heartbeatSeen] tells "last beat 0 s ago" from "no beat yet".
 */
data class EspNowBond(
    val enabled: Boolean,
    val role: String,            // THIS device: "master" | "worker"
    val peer: String,            // peer MAC (empty when disabled)
    val peerName: String,
    val online: Boolean,
    val syncState: String,       // "offline" | "syncing" | "synced"
    val syncCap: Boolean,
    val syncManifest: Boolean,
    val syncSettingsRx: Boolean,
    val syncSettingsTx: Boolean,
    val heartbeatsSent: Long,
    val heartbeatsReceived: Long,
    val lastHeartbeatAgoSec: Long,
    val error: String?,
    val heartbeatSeen: Boolean = true,
    val agreement: String = "",
    val agreementReason: String = "",
    val roleChosen: Boolean = false,
    val roleSource: String = "",
    val forwardSetting: Boolean? = null,
    val forwarding: Boolean = false,
    val forwardWhyNot: String = "",
) {
    val agreed: Boolean get() = agreement == "agreed"
    val roleConflict: Boolean get() = agreementReason == "role_conflict"

    /** The partner's role: the opposite of ours only while the partner agreed without a role
     *  conflict; "" when it is not known. */
    val peerRole: String get() = if (!agreed || roleConflict) "" else when (role) {
        "master" -> "worker"; "worker" -> "master"; else -> ""
    }

    /** The agreement as a person reads it. */
    val agreementText: String get() = when (agreement) {
        "agreed" -> if (roleConflict) "agreed, but both devices have the same role" else "agreed"
        "declined" -> "declined" + reasonText.let { if (it.isEmpty()) "" else ": $it" }
        else -> "no answer yet"
    }

    /** The partner's reason (firmware `bondagree::reasonPhrase`), "" when none. */
    val reasonText: String get() = when (agreementReason) {
        "not_bonded" -> "it has bond mode off (run bondconnect there too)"
        "bonded_elsewhere" -> "it is bonded to another device"
        "ended" -> "it ended the bond"
        "role_conflict" -> "it has the same role as this device"
        "no_bond_build" -> "its firmware was built without bond mode"
        else -> ""
    }

    /** How this device's role came about. */
    val roleSourceText: String get() = when (roleSource) {
        "chosen" -> "chosen here"
        "partner" -> "the partner chose the other role"
        "kept" -> "kept"
        "address" -> "automatic (by address)"
        else -> ""
    }

    companion object {
        fun parse(json: String): EspNowBond? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            errorOf(o)?.let {
                return EspNowBond(false, "", "", "", false, "", false, false, false, false, 0, 0, 0, it)
            }
            val sync = o.optJSONObject("sync")
            val fwd = o.optJSONObject("forward")
            return EspNowBond(
                enabled = o.optBoolean("enabled"),
                role = o.optString("role"),
                peer = o.optString("peer"),
                peerName = o.optString("peerName"),
                online = o.optBoolean("online"),
                syncState = o.optString("syncState"),
                syncCap = sync?.optBoolean("cap") ?: false,
                syncManifest = sync?.optBoolean("manifest") ?: false,
                syncSettingsRx = sync?.optBoolean("settingsRx") ?: false,
                syncSettingsTx = sync?.optBoolean("settingsTx") ?: false,
                heartbeatsSent = o.optLong("heartbeatsSent"),
                heartbeatsReceived = o.optLong("heartbeatsReceived"),
                lastHeartbeatAgoSec = o.optLong("lastHeartbeatAgo"),
                error = null,
                heartbeatSeen = o.optBoolean("heartbeatSeen", true),
                agreement = o.optString("agreement"),
                agreementReason = o.optString("agreementReason"),
                roleChosen = o.optBoolean("roleChosen"),
                roleSource = o.optString("roleSource"),
                forwardSetting = fwd?.let { if (it.has("setting")) it.optBoolean("setting") else null },
                forwarding = fwd?.optBoolean("forwards") ?: false,
                forwardWhyNot = fwd?.let { if (it.isNull("whyNot")) "" else it.optString("whyNot") } ?: "",
            )
        }
    }
}
