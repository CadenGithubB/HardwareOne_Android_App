package com.hardwareone.console.ble

/**
 * How the firmware marks a command's outcome in its reply text (firmware 1.0).
 *
 * The verdict itself comes with every framed reply (`@<id> ok|err <code>`, [ConsoleReply]); this
 * reads the body text for what the verdict does not say: the reason, the role a refusal names,
 * an "already in that state" no-op, the verb of an unknown command. The text rule is the
 * firmware executor's (`commandReplyIsFailure()` in `System_CommandReply.h`, which sets the
 * verdict): a reply is a failure when it starts with `Error`/`ERROR`, `Usage:` or
 * `Unknown command:`, or is a JSON object whose top level says `"success":false` / `"ok":false`
 * or whose first key is `"error"`.
 *
 * Pure text classification, kept free of Android types so it is unit-testable.
 */
object CommandReply {

    /**
     * Sign-in events. Since request ids the login / logout outcome comes from the framed reply
     * (its verdict and err code, [ConsoleCore]); only SESSION_EXPIRED still arrives as an
     * unsolicited line. LOGIN_UNAVAILABLE: a login the device could not check (`err failed`, its
     * user store busy), which is not a wrong password.
     */
    enum class AuthEvent { LOGIN_OK, AUTH_REQUIRED, LOGGED_OUT, SESSION_EXPIRED, AUTH_FAILED, LOCKED_OUT, LOGIN_UNAVAILABLE }

    private const val STAMP = "OK: "

    /** The first non-blank line of [reply], trimmed. */
    fun firstLine(reply: String): String =
        reply.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""

    /** [line] without the executor's `OK: ` success stamp. */
    fun stripOk(line: String): String = if (line.startsWith(STAMP)) line.substring(STAMP.length) else line

    /** True when a text reply (not JSON) starts with one of the three failure leads. */
    fun isTextFailure(reply: String): Boolean {
        val l = firstLine(reply)
        return l.startsWith("Error") || l.startsWith("ERROR") ||
            l.startsWith("Usage:") || l.startsWith("Unknown command:")
    }

    /** True when [reply] is a failure by the firmware's rule, text or JSON. */
    fun isFailure(reply: String): Boolean {
        val t = reply.trimStart()
        if (!t.startsWith("{")) return isTextFailure(reply)
        val obj = runCatching { org.json.JSONObject(t) }.getOrNull() ?: return false
        if (obj.has("success") && !obj.optBoolean("success", true)) return true
        if (obj.has("ok") && !obj.optBoolean("ok", true)) return true
        // An error object: the first key is "error" with a value other than null.
        return obj.keys().let { it.hasNext() && it.next() == "error" } && !obj.isNull("error")
    }

    /**
     * The reason to show a person for a failed text reply: the first line without its
     * `Error:` lead. Returns the line unchanged when it has no such lead.
     */
    fun failureReason(reply: String): String {
        val l = firstLine(reply)
        for (lead in arrayOf("Error:", "ERROR:")) {
            if (l.startsWith(lead)) return l.substring(lead.length).trim().ifEmpty { l }
        }
        return l
    }

    /** The verb of an `Unknown command: <verb>` reply, or null. */
    fun unknownVerb(reply: String): String? {
        val l = firstLine(reply)
        if (!l.startsWith("Unknown command:")) return null
        return l.removePrefix("Unknown command:").trim().split(Regex("\\s+")).firstOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    /** True when the device refused the command for the session's role. */
    fun isRoleRefusal(reply: String): Boolean {
        val l = firstLine(reply)
        return l.startsWith("Error") &&
            (l.contains("Admin access required", ignoreCase = true) ||
                l.contains("Super-admin access required", ignoreCase = true) ||
                l.contains("Guest accounts are view-only", ignoreCase = true))
    }

    /** The privilege a role refusal names: [Privilege.SUPER_ADMIN], [Privilege.ADMIN], [Privilege.NOT_GUEST], or null. */
    fun requiredPrivilege(reply: String): Privilege? {
        if (!isRoleRefusal(reply)) return null
        val l = firstLine(reply)
        return when {
            l.contains("Super-admin access required", ignoreCase = true) -> Privilege.SUPER_ADMIN
            l.contains("Admin access required", ignoreCase = true) -> Privilege.ADMIN
            else -> Privilege.NOT_GUEST
        }
    }

    enum class Privilege { ADMIN, SUPER_ADMIN, NOT_GUEST }

    /**
     * True for the "already in that state" refusals of open/close/start/stop commands, e.g.
     * `Error: Camera is already running. Stop it first …`, `Error: The microphone is not running.`,
     * `Error: No recording is running.`, `Error: No map is loaded.`, `Error: Sensor logging is not
     * running.` Only meaningful for such a command: elsewhere "not running" is a real failure
     * (a read of a stopped sensor), so callers ask this only for a toggle they sent.
     */
    fun isAlreadyInState(reply: String): Boolean {
        val l = firstLine(reply)
        if (!l.startsWith("Error")) return false
        // "queued for start": a sensor whose start is already queued (System_I2C.cpp) is on its way
        // to the state asked for.
        val already = Regex(
            """\b(is|are) already (running|on|off|open|connected|idle|stopped|closed|queued for start)\b""",
            RegexOption.IGNORE_CASE,
        )
        val notRunning = Regex(
            """\b(is|are) not (running|open|loaded|active)\b|\bNo (map|model|recording) is (loaded|running)\b""",
            RegexOption.IGNORE_CASE,
        )
        return already.containsMatchIn(l) || notRunning.containsMatchIn(l)
    }

    /**
     * True for a JSON `{"ok":false,…}` whose error says the thing is already stopped/unloaded
     * (`llmunload` with no model, `llmstop` with nothing generating).
     */
    fun isJsonAlreadyInState(reply: String): Boolean {
        val o = runCatching { org.json.JSONObject(reply.trim()) }.getOrNull() ?: return false
        if (o.optBoolean("ok", true)) return false
        val err = o.optString("error")
        return err.startsWith("No model is loaded") || err.startsWith("No reply is being generated")
    }

    /**
     * Classify one inbound line as a session notice. The match is anchored to the start of
     * the line with the server's own wording: since firmware 1.0 a command's printed output is
     * forwarded to the session, so a substring match could be flipped by ordinary output
     * (an auth-log listing, a file name).
     */
    fun authEvent(line: String): AuthEvent? {
        val l = line.trim()
        return when {
            l.startsWith("[ble] Login successful") -> AuthEvent.LOGIN_OK
            l.startsWith("[ble] Logged out") -> AuthEvent.LOGGED_OUT
            l.startsWith("[ble] Session expired") -> AuthEvent.SESSION_EXPIRED
            l.startsWith("[ble] Authentication failed") -> AuthEvent.AUTH_FAILED
            l.startsWith("[ble] Login locked out") -> AuthEvent.LOCKED_OUT
            l.startsWith("Authentication required") -> AuthEvent.AUTH_REQUIRED
            else -> null
        }
    }

    /** The role named by a `[ble] Login successful. User: <u> (admin)` line: "admin", "superadmin", or "user". */
    fun loginRole(line: String): String {
        val m = Regex("\\(([^)]+)\\)\\s*$").find(line.trim()) ?: return "user"
        return m.groupValues[1].lowercase().replace("-", "").replace(" ", "")
    }

    /**
     * One argument as the device's tokenizer (`CommandArgs::parse`, System_Command.cpp) will read
     * it back, or null when it cannot be expressed. That tokenizer has no escapes: a token that
     * starts with `"` runs to the next `"`, anything else runs to the next whitespace. So an
     * argument goes raw when it has no whitespace and does not start with a quote, in quotes
     * when it is empty or has whitespace but no quote, and not at all otherwise.
     */
    fun token(arg: String): String? {
        val hasSpace = arg.any { it.isWhitespace() }
        return when {
            arg.isNotEmpty() && !hasSpace && !arg.startsWith("\"") -> arg
            '"' !in arg -> "\"" + arg + "\""
            else -> null
        }
    }
}
