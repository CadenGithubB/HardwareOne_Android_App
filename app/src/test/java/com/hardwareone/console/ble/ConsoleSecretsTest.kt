package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleSecretsTest {
    @Test
    fun credentialLinesAreMaskedAndOthersAreNot() {
        assertEquals("login bob ********", ConsoleSecrets.mask("login bob hunter2"))
        assertEquals("LOGIN bob ********", ConsoleSecrets.mask("  LOGIN   bob \"pass word\" "))
        assertEquals("espnowremote ********", ConsoleSecrets.mask("espnowremote json aa:bb:cc:dd:ee:ff bob pw status"))
        assertEquals("espnowfetch ********", ConsoleSecrets.mask("espnowfetch aa:bb bob pw \"/a.txt\""))
        assertEquals("blesecret ********", ConsoleSecrets.mask("blesecret correct-horse"))
        assertEquals("wifiadd ********", ConsoleSecrets.mask("wifiadd homenet hunter2 1"))
        assertEquals("phone secret ********", ConsoleSecrets.mask("phone secret 123456"))
        assertEquals("useradd carol ********", ConsoleSecrets.mask("useradd carol pw 0 user"))
        assertEquals("espnowsetpassphrase mesh1 ********", ConsoleSecrets.mask("espnowsetpassphrase mesh1 my phrase"))
        // Nothing secret: unchanged.
        assertEquals("phone status", ConsoleSecrets.mask("phone status"))
        assertEquals("status json", ConsoleSecrets.mask("status json"))
        assertEquals("login", ConsoleSecrets.mask("login"))
        assertTrue(ConsoleSecrets.carriesSecret("Phone Secret x"))
        assertFalse(ConsoleSecrets.carriesSecret("phone pair new"))
        assertFalse(ConsoleSecrets.carriesSecret("loginfo"))
        assertEquals("espnowremote", ConsoleSecrets.verbOf("  EspNowRemote a b"))
    }
}
