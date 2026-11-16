package com.hardwareone.console.ble

/**
 * Rules for the attach path's one resend after HardwareOne renewed its console session under the
 * live link ([BleManager]'s SC_REJECT "no channel" handling). Pure, so they are unit-tested without
 * a BLE stack.
 *
 * The REJECT answers the first DATA frame the renewed session saw, and the device drops every frame
 * after it unrun. Frames before it reached the old session, which may have run them (a result that
 * session could no longer deliver is dropped). So a command is known not to have run only when no
 * DATA frame went out after it ([Note.seq]). It is sent once more only when it is also the one
 * tracked command since the last reply, the user typed it, it carries no credentials and does not
 * end the session again, and the same account logs in again within [WINDOW_MS] of sending it.
 */
object ConsoleResend {
    /** How long a command that did not run stays eligible, counted from when it was sent. */
    const val WINDOW_MS = 120_000L

    private const val LOGIN_OK = "[ble] Login successful"
    private const val USER_TAG = "User: "
    private const val ADMIN_SUFFIX = " (admin)"

    private val WHITESPACE = Regex("\\s+")
    // The firmware's remote routing prefixes (`remote:<cmd>`, `remote <cmd>`, `@<cmd>`).
    private val REMOTE_PREFIX = Regex("^(?:remote[:\\s]|@)", RegexOption.IGNORE_CASE)

    /**
     * Never sent again. Credentials (the firmware's audit-redaction rules, `System_Utils.cpp`
     * `kRules`): they stay out of memory as well. And commands that end or change the session again.
     */
    private val NO_RESEND_VERBS = setOf(
        "login", "wifiadd", "mqttpassword", "llmhttptoken", "llmhttpurl", "otapin", "userrequest",
        "useradd", "userchangepassword", "userresetpassword", "usersync", "espnowremote",
        "espnowroomcmd", "espnowtagcmd", "espnowbrowse", "espnowfetch", "espnowsetpassphrase",
        "testpassword", "testencryption", "automationadd",
        "logout", "bledisconnect", "bleconsole", "blesecret",
    )

    /** Two-word forms of the same kinds. */
    private val NO_RESEND_PREFIXES = listOf(
        listOf("espnowmeshes", "setpassphrase"),
        listOf("phone", "secret"),
        listOf("automation", "add"),
    )

    /**
     * The words of [command], lowercased, split on any whitespace as the firmware does (it turns
     * tabs and line breaks into spaces), without a `remote:` / `@` routing prefix.
     */
    fun words(command: String): List<String> =
        command.trim().replaceFirst(REMOTE_PREFIX, "").trim()
            .split(WHITESPACE).filter { it.isNotEmpty() }.map { it.lowercase() }

    /** May be held and sent again: not empty, no credentials, nothing that ends the session again. */
    fun resendable(command: String): Boolean {
        val w = words(command)
        if (w.isEmpty() || w[0] in NO_RESEND_VERBS) return false
        return NO_RESEND_PREFIXES.none { p -> w.size >= p.size && w.subList(0, p.size) == p }
    }

    /** A local `login` line (its first word, whatever whitespace follows it). */
    fun isLogin(command: String): Boolean =
        command.trim().split(WHITESPACE).first().equals("login", ignoreCase = true)

    /** The device's login reply. Only a line that STARTS with it counts. */
    fun isLoginOk(line: String): Boolean = line.startsWith(LOGIN_OK)

    /**
     * The account a login reply names (`[ble] Login successful. User: <name>[ (admin)]`), or null
     * for any other line, or one without a name.
     */
    fun loginUser(line: String): String? {
        if (!isLoginOk(line)) return null
        val name = line.substringAfter(USER_TAG, "").trimEnd().removeSuffix(ADMIN_SUFFIX).trim()
        return name.ifEmpty { null }
    }

    /**
     * The tracked commands sent since the device last answered.
     * @param command the last one, when it may be sent again (typed and [resendable]); else null
     * @param user who was logged in when it was sent (null = nobody)
     * @param seq the DATA frame counter of its write (0 = not written yet)
     * @param count tracked commands unanswered, the last one included
     * @param sentAt when the last one was sent (elapsedRealtime ms)
     */
    data class Note(val command: String?, val user: String?, val seq: Long, val count: Int, val sentAt: Long)

    /** What the console may say about the last command when the session was renewed. */
    enum class Claim { NONE, DID_NOT_RUN, MAY_HAVE_RUN }

    /** [resend] (with the [user] who must log in for it) is non-null only when it is sent again. */
    data class Decision(val claim: Claim, val resend: String? = null, val user: String? = null)

    /**
     * At the renewal: [note] as it stood (null = every command was answered), [dataSeq] the counter
     * of the last DATA frame written, [now] elapsedRealtime ms.
     */
    fun decide(note: Note?, dataSeq: Long, now: Long): Decision {
        if (note == null || note.count <= 0) return Decision(Claim.NONE)
        // Something went out after it (a capture, an OTA chunk, a page's command): the REJECT may
        // have answered that, and this command may have reached the old session and run there.
        if (note.seq == 0L || note.seq != dataSeq) return Decision(Claim.MAY_HAVE_RUN)
        // It was the last DATA frame, so it reached the renewed session and did not run. Earlier
        // ones since the last reply may or may not have: resending only the last would split them.
        if (note.count > 1) return Decision(Claim.MAY_HAVE_RUN)
        val command = note.command ?: return Decision(Claim.DID_NOT_RUN)
        // Nobody was logged in: it was refused, or ran without a login, which no login replays.
        val user = note.user ?: return Decision(Claim.DID_NOT_RUN)
        if (now - note.sentAt > WINDOW_MS) return Decision(Claim.DID_NOT_RUN)
        return Decision(Claim.DID_NOT_RUN, command, user)
    }
}
