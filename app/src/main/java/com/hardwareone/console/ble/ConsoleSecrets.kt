package com.hardwareone.console.ble

/**
 * Command lines that carry a secret, for every place the app writes a command down (the
 * console log, the recall history, debug logs). The device redacts its own audit lines from
 * its registry's metadata (`redactCmdForAudit`); the app has no registry, so it masks by verb:
 * everything after a credential verb is hidden. Pure, so it is unit-testable.
 */
object ConsoleSecrets {
    /**
     * Verbs whose arguments carry a password, key or token, after the firmware's own audit rules
     * (System_Utils.cpp `redactCmdForAudit`), with how many leading arguments stay visible (a
     * user or mesh name). Every other argument is hidden.
     */
    private val CREDENTIAL_VERBS = mapOf(
        "login" to 1, "useradd" to 1, "userrequest" to 1, "userresetpassword" to 1,
        "userchangepassword" to 0, "usersync" to 0,
        "espnowremote" to 0, "espnowfetch" to 0, "espnowbrowse" to 0, "espnowroomcmd" to 0, "espnowtagcmd" to 0,
        "espnowsetpassphrase" to 1, "blesecret" to 0, "wifiadd" to 0, "mqttpassword" to 0,
        "llmhttptoken" to 0, "llmhttpurl" to 0, "otapin" to 0, "testencryption" to 0, "testpassword" to 0,
        // `phone secret <passphrase>`; the other `phone` subcommands carry nothing secret.
        "phone" to 1,
    )

    /** The line's first word, lower-cased ("" for a blank line). */
    fun verbOf(command: String): String = command.trim().substringBefore(' ').substringBefore('\t').lowercase()

    /** True when [command]'s arguments may hold a secret. */
    fun carriesSecret(command: String): Boolean {
        val verb = verbOf(command)
        if (verb == "phone") return command.trim().split(Regex("\\s+")).getOrNull(1).equals("secret", ignoreCase = true)
        return verb in CREDENTIAL_VERBS
    }

    /**
     * [command] as it may be written down: unchanged, or for a credential verb the verb and what
     * is safe to show (a login's user name, a mesh name) followed by `********`.
     */
    fun mask(command: String): String {
        val t = command.trim()
        if (!carriesSecret(t)) return t
        val words = t.split(Regex("\\s+"))
        val keep = 1 + CREDENTIAL_VERBS.getValue(verbOf(t))
        if (words.size <= keep) return t
        return words.take(keep).joinToString(" ") + " ********"
    }
}
