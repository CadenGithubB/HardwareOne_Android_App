package com.hardwareone.console.ble

/**
 * Request ids and verdicts on the app console (firmware `BLE_ConsoleReply.h`), the same form on
 * the direct console (plaintext or Secure Channel) and on the phone link's console stream:
 *
 *   request  ->  @<id> <command line>
 *   reply    <-  @<id> ok <len>\n<body>
 *                @<id> err <code> <len>\n<body>
 *   output   <-  @<id> out <len>\n<bytes>     (printed lines, or a `fileread … bin` body)
 *
 * `<id>` is 1–8 lowercase hex digits chosen by the app and echoed verbatim; `<len>` is the decimal
 * byte count after the header line; one Bluetooth message (a plaintext notification, a Secure
 * Channel message, a TEXT/BLOB chain) carries one header and its body, with no trailing newline.
 * `ok`/`err` is the executor's verdict, never a reading of the text. Unsolicited messages (cards,
 * MIRROR records, the console mirror, session notices) carry no header. A plaintext session gets
 * `out` batches in pieces that each fit one notification, and a reply too long for one comes as
 * `err reply_lost`: the device never cuts a message.
 *
 * The form is reply format [FORMAT_VERSION] (`versions`: `console_reply_format`). Additions (an
 * err code, a header word a reader skips) never raise it.
 *
 * Pure parsing (bytes, and org.json for the `versions` object), so it is unit-testable.
 */
object ConsoleReply {

    enum class Kind { OK, ERR, OUT }

    /**
     * A parsed header. [bodyOffset] is where the body starts in the message; [lengthMatches] is
     * true when exactly [len] bytes follow the header (a message is a reply only then).
     */
    class Frame(
        val id: String,
        val kind: Kind,
        /** The err code as sent (null for ok/out); see [Codes.normalize]. */
        val code: String?,
        val len: Long,
        val bodyOffset: Int,
        val lengthMatches: Boolean,
    )

    /** The machine codes an err reply carries; a code the app does not know reads as [FAILED]. */
    object Codes {
        const val FAILED = "failed"
        const val BAD_REQUEST = "bad_request"
        const val UNKNOWN_COMMAND = "unknown_command"
        const val DENIED = "denied"
        const val AUTH_REQUIRED = "auth_required"
        const val AUTH_FAILED = "auth_failed"
        const val LOCKED_OUT = "locked_out"
        /** The command did not run (queue full, no memory): safe to send again. */
        const val BUSY = "busy"
        /**
         * The command ran; its reply could not be delivered (no memory, or too long for one
         * plaintext notification). Never retried blindly: running it again may repeat its effect.
         */
        const val REPLY_LOST = "reply_lost"
        const val SECURE_CHANNEL_REQUIRED = "secure_channel_required"

        private val KNOWN = setOf(
            FAILED, BAD_REQUEST, UNKNOWN_COMMAND, DENIED, AUTH_REQUIRED, AUTH_FAILED, LOCKED_OUT,
            BUSY, REPLY_LOST, SECURE_CHANNEL_REQUIRED,
        )

        /** [code] when the app knows it, else [FAILED] (the firmware's rule for readers). */
        fun normalize(code: String?): String = if (code != null && code in KNOWN) code else FAILED
    }

    /** What the app says about an `err reply_lost` wherever it shows a verdict. */
    const val REPLY_LOST_TEXT = "The command ran but its reply was lost"

    /**
     * The verdict line for an `err reply_lost` reply: [REPLY_LOST_TEXT], with the device's own
     * reason (out of memory, or too long for one plaintext notification) when it gave one. Starts
     * with `Error:` like every other failure line.
     */
    fun replyLostLine(body: String): String {
        val reason = CommandReply.failureReason(body).trim().trimEnd('.')
        return "Error: $REPLY_LOST_TEXT" + if (reason.isEmpty()) "." else " ($reason)."
    }

    /** The reply format this app reads (`hw1reply::kFormatVersion`). */
    const val FORMAT_VERSION = 1

    /** The `versions json` (or `status json` "versions") key that names the device's reply format. */
    const val FORMAT_KEY = "console_reply_format"

    /**
     * The device's reply format from a `versions json` reply when it differs from
     * [FORMAT_VERSION], or null when it matches, is absent (a firmware from before the key) or
     * cannot be read. Values are strings in that object (`"1"`).
     */
    fun formatMismatch(versionsJson: String): String? {
        val o = try {
            org.json.JSONObject(versionsJson)
        } catch (_: Exception) {
            return null
        }
        val v = o.optString(FORMAT_KEY, "").trim()
        if (v.isEmpty()) return null
        return if (v.toIntOrNull() == FORMAT_VERSION) null else v
    }

    const val ID_MAX = 8
    private const val CODE_MAX = 24
    private const val LEN_DIGITS_MAX = 10
    /** "@" + 8 id digits + " err " + code + " " + 10 length digits + "\n" (kHeaderMax). */
    const val HEADER_MAX = 1 + ID_MAX + 5 + CODE_MAX + 1 + LEN_DIGITS_MAX + 1

    /** The request line for [command] under [id] (validated: 1–8 lowercase hex digits). */
    fun request(id: String, command: String): String {
        require(idValid(id)) { "request ids are 1-8 lowercase hex digits" }
        return "@$id $command"
    }

    fun idValid(id: String): Boolean =
        id.length in 1..ID_MAX && id.all { it in '0'..'9' || it in 'a'..'f' }

    /**
     * The header at the start of [msg], or null when the message does not start with one (an
     * unframed or unsolicited message). A header that parses but whose `<len>` does not match the
     * bytes that follow still parses, with [Frame.lengthMatches] false: the caller must not take
     * it as a reply. (A message the device cut short parses the same way, when enough of it
     * arrived to hold the whole header line.)
     */
    fun parse(msg: ByteArray): Frame? {
        val nl = indexOfNewline(msg)
        if (nl < 0) return null
        return parseHeaderLine(msg, nl)?.let { (id, kind, code, len) ->
            val body = msg.size - (nl + 1)
            Frame(id, kind, code, len, nl + 1, body.toLong() == len)
        }
    }

    private fun indexOfNewline(msg: ByteArray): Int {
        val limit = minOf(msg.size, HEADER_MAX)
        for (i in 0 until limit) if (msg[i] == '\n'.code.toByte()) return i
        return -1
    }

    private data class Head(val id: String, val kind: Kind, val code: String?, val len: Long)

    private fun parseHeaderLine(msg: ByteArray, nl: Int): Head? {
        if (nl < 1 || msg[0] != '@'.code.toByte()) return null
        // Header bytes are ASCII; anything else is not a header.
        val line = CharArray(nl) { i -> (msg[i].toInt() and 0xff).toChar() }
        if (line.any { it.code > 0x7e }) return null
        val words = String(line, 1, nl - 1).split(' ')
        val id = words.getOrNull(0) ?: return null
        if (!idValid(id)) return null
        val (kind, code, lenWord) = when (words.getOrNull(1)) {
            "ok" -> if (words.size == 3) Triple(Kind.OK, null, words[2]) else return null
            "out" -> if (words.size == 3) Triple(Kind.OUT, null, words[2]) else return null
            "err" -> if (words.size == 4 && codeValid(words[2])) Triple(Kind.ERR, words[2], words[3]) else return null
            else -> return null
        }
        if (lenWord.isEmpty() || lenWord.length > LEN_DIGITS_MAX || !lenWord.all { it in '0'..'9' }) return null
        return Head(id, kind, code, lenWord.toLong())
    }

    private fun codeValid(code: String): Boolean =
        code.length in 1..CODE_MAX && code[0] in 'a'..'z' &&
            code.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }
}
