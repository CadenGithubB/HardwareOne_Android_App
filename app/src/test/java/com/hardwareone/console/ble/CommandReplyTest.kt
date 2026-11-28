package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The firmware 1.0 reply rules (System_CommandReply.h) and the BLE session notices
 * (BLE_Server.cpp), as the app reads them. Strings are copied from the firmware source.
 */
class CommandReplyTest {

    @Test
    fun everyTextLeadIsAFailure() {
        assertTrue(CommandReply.isTextFailure("Error: Camera is not running. Start it with 'opencamera'."))
        assertTrue(CommandReply.isTextFailure("ERROR: peer on older firmware"))
        assertTrue(CommandReply.isTextFailure("Usage: login <username> <password>"))
        assertTrue(CommandReply.isTextFailure("Unknown command: healthstatus\nType 'help' for available commands"))
        assertTrue(CommandReply.isTextFailure("\n  Error: leading blank line"))
    }

    @Test
    fun successLinesAreNotFailures() {
        assertFalse(CommandReply.isTextFailure("OK: Map unloaded (PSRAM/cache freed on device)."))
        assertFalse(CommandReply.isTextFailure("SUCCESS: done"))
        assertFalse(CommandReply.isTextFailure("Map organize: moved=1 skipped=0 failed=0"))
        // A line that merely mentions an error is not one.
        assertFalse(CommandReply.isTextFailure("Last error: none"))
    }

    @Test
    fun jsonFailureRules() {
        assertTrue(CommandReply.isFailure("""{"schema":1,"ok":false,"error":"No model is loaded."}"""))
        assertTrue(CommandReply.isFailure("""{"success":false,"error":"File not found"}"""))
        assertTrue(CommandReply.isFailure("""{"error":"oom"}"""))
        // A null error object, an error later in a status object, and a nested ok:false are not failures.
        assertFalse(CommandReply.isFailure("""{"error":null,"state":"READY"}"""))
        assertFalse(CommandReply.isFailure("""{"state":"ERROR","error":"engine fault"}"""))
        assertFalse(CommandReply.isFailure("""{"schema":1,"inner":{"ok":false}}"""))
        assertFalse(CommandReply.isFailure("""{"schema":1,"ok":true}"""))
    }

    @Test
    fun failureReasonDropsTheLead() {
        assertEquals("No map is loaded.", CommandReply.failureReason("Error: No map is loaded."))
        assertEquals("Usage: mapload \"<path>\"", CommandReply.failureReason("Usage: mapload \"<path>\""))
        assertEquals("Error:", CommandReply.failureReason("Error:"))
    }

    @Test
    fun unknownVerbIsTheFirstWord() {
        assertEquals(
            "healthstatus",
            CommandReply.unknownVerb("Unknown command: healthstatus\nType 'help' for available commands"),
        )
        assertEquals("ring", CommandReply.unknownVerb("Unknown command: ring health json"))
        assertNull(CommandReply.unknownVerb("Error: Unknown subcommand."))
        assertNull(CommandReply.unknownVerb("Unknown command:"))
    }

    @Test
    fun roleRefusals() {
        val admin = "Error: Admin access required for maporganize. Sign in with an admin account."
        val superAdmin = "Error: Super-admin access required for micdelete."
        val guest = "Error: Guest accounts are view-only. This command is not available to a guest."
        val logging = "Error: Admin access required to start, stop or change logging. Contact an administrator."
        assertEquals(CommandReply.Privilege.ADMIN, CommandReply.requiredPrivilege(admin))
        assertEquals(CommandReply.Privilege.ADMIN, CommandReply.requiredPrivilege(logging))
        assertEquals(CommandReply.Privilege.SUPER_ADMIN, CommandReply.requiredPrivilege(superAdmin))
        assertEquals(CommandReply.Privilege.NOT_GUEST, CommandReply.requiredPrivilege(guest))
        assertNull(CommandReply.requiredPrivilege("Error: No map is loaded."))
        assertFalse(CommandReply.isRoleRefusal("OK: Admin access required is a phrase"))
    }

    @Test
    fun alreadyInStateRefusals() {
        listOf(
            "Error: Camera is already running. Stop it first with 'closecamera' to restart it.",
            "Error: Camera is not running. Start it with 'opencamera'.",
            "Error: The microphone is not running. Start it with 'openmic'.",
            "Error: No recording is running. Start one with 'micrecord start'.",
            "Error: No map is loaded. Load one with 'mapload \"<path>\"'.",
            "Error: Sensor logging is not running. Start it with 'sensorlog start <filepath>'.",
            "Error: The radio is already off. Turn it on with 'radiopower on'.",
        ).forEach { assertTrue(it, CommandReply.isAlreadyInState(it)) }
        assertFalse(CommandReply.isAlreadyInState("Error: Admin access required for opencamera."))
        assertFalse(CommandReply.isAlreadyInState("Error: [FM Radio] Seek already in progress"))
        assertFalse(CommandReply.isAlreadyInState("OK: Camera is already running"))
    }

    @Test
    fun jsonAlreadyInState() {
        assertTrue(CommandReply.isJsonAlreadyInState(
            """{"schema":1,"ok":false,"error":"No model is loaded. Load one with 'llmload <model id>'."}"""))
        assertTrue(CommandReply.isJsonAlreadyInState(
            """{"schema":1,"ok":false,"error":"No reply is being generated. Start one with 'llmgenerate <prompt>'."}"""))
        assertFalse(CommandReply.isJsonAlreadyInState("""{"schema":1,"ok":false,"error":"busy — stop first"}"""))
        assertFalse(CommandReply.isJsonAlreadyInState("""{"schema":1,"ok":true}"""))
    }

    @Test
    fun everyAuthLine() {
        assertEquals(CommandReply.AuthEvent.LOGIN_OK, CommandReply.authEvent("[ble] Login successful. User: ana (admin)"))
        assertEquals(CommandReply.AuthEvent.LOGIN_OK, CommandReply.authEvent("[ble] Login successful. User: bo"))
        assertEquals(CommandReply.AuthEvent.LOGGED_OUT, CommandReply.authEvent("[ble] Logged out."))
        assertEquals(CommandReply.AuthEvent.SESSION_EXPIRED, CommandReply.authEvent("[ble] Session expired for user 'ana'"))
        assertEquals(CommandReply.AuthEvent.AUTH_FAILED, CommandReply.authEvent("[ble] Authentication failed."))
        assertEquals(CommandReply.AuthEvent.LOCKED_OUT, CommandReply.authEvent("[ble] Login locked out. Retry in 30 seconds."))
        assertEquals(
            CommandReply.AuthEvent.AUTH_REQUIRED,
            CommandReply.authEvent("Authentication required. Use: login <username> <password>"),
        )
        // Ordinary output that mentions the words is not a session notice.
        assertNull(CommandReply.authEvent("auth log: 12:00 Login successful for ana"))
        assertNull(CommandReply.authEvent("file: Logged out.txt"))
    }

    @Test
    fun loginRole() {
        assertEquals("admin", CommandReply.loginRole("[ble] Login successful. User: ana (admin)"))
        assertEquals("user", CommandReply.loginRole("[ble] Login successful. User: bo"))
    }

    @Test
    fun tokenMatchesTheDeviceTokenizer() {
        assertEquals("ana", CommandReply.token("ana"))
        assertEquals("p\"ss", CommandReply.token("p\"ss"))        // a quote inside a bare token is literal
        assertEquals("\"two words\"", CommandReply.token("two words"))
        assertEquals("\"\"", CommandReply.token(""))
        assertEquals("\"tab\there\"", CommandReply.token("tab\there"))
        assertNull(CommandReply.token("\"starts"))                 // would open a quoted token
        assertNull(CommandReply.token("has \" and space"))         // no escapes: cannot be expressed
    }

    @Test
    fun stripOk() {
        assertEquals("Waypoints (3/16):", CommandReply.stripOk("OK: Waypoints (3/16):"))
        assertEquals("Waypoints (3/16):", CommandReply.stripOk("Waypoints (3/16):"))
    }
}
