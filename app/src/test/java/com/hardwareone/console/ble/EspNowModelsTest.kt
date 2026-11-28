package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ESP-NOW replies as firmware 1.0 writes them (System_ESPNow.cpp, System_ESPNow_RemoteCmdCore.h,
 * System_DeviceName.h). Keys and texts are copied from the firmware source; the leading `json`
 * flag of espnowremote/espnowfetch is the grammar agreed with the firmware side.
 */
class EspNowModelsTest {

    // --- peer states ---

    @Test
    fun meshStatusReadsTheThreeStatesAndNotShownCounts() {
        val json = """{"schema":1,"peers":[
            {"mac":"AA:BB:CC:DD:EE:01","name":"kitchen","state":"online","alive":true,"link":"twoWay","lastTwoWayAgeMs":1200,"heartbeatCount":9,"secondsSinceHeartbeat":2,"secondsSinceActivity":1,"linkRssi":-60,"peerHeardRssi":-58},
            {"mac":"AA:BB:CC:DD:EE:02","name":"porch","state":"connecting","alive":true,"link":"oneWay","lastTwoWayAgeMs":null,"heartbeatCount":3,"secondsSinceHeartbeat":4,"secondsSinceActivity":4,"linkRssi":-80,"peerHeardRssi":0},
            {"mac":"AA:BB:CC:DD:EE:03","name":"shed","state":"offline","alive":false,"link":"none","lastTwoWayAgeMs":null,"heartbeatCount":0,"secondsSinceHeartbeat":0,"secondsSinceActivity":0,"linkRssi":0,"peerHeardRssi":0}
            ],"totalPeers":3,"peersNotShown":2,"unpaired":[],"totalUnpaired":0,"unpairedNotShown":1,"retryQueue":[],"activeRetries":0}"""
        val m = EspNowMeshStatus.parse(json)!!
        assertEquals(listOf(EspNowPeerState.ONLINE, EspNowPeerState.CONNECTING, EspNowPeerState.OFFLINE), m.peers.map { it.state })
        assertEquals("oneWay", m.peers[1].link)
        assertEquals(1200L, m.peers[0].lastTwoWayAgeMs)
        assertNull(m.peers[1].lastTwoWayAgeMs)
        assertEquals(-58, m.peers[0].peerHeardRssi)
        assertEquals(2, m.peersNotShown)
        assertEquals(1, m.unpairedNotShown)
    }

    @Test
    fun aHeardPeerIsNotOnlineWhenTheStateSaysConnecting() {
        // `alive` only means "heard at all" since 1.0.
        val m = EspNowMeshStatus.parse("""{"peers":[{"mac":"m","state":"connecting","alive":true}],"unpaired":[]}""")!!
        assertEquals(EspNowPeerState.CONNECTING, m.peers[0].state)
    }

    @Test
    fun stateFallsBackToAliveWhenMissing() {
        assertEquals(EspNowPeerState.ONLINE, EspNowPeerState.of("", true))
        assertEquals(EspNowPeerState.OFFLINE, EspNowPeerState.of("", false))
        assertEquals(EspNowPeerState.OFFLINE, EspNowPeerState.of("offline", true))
    }

    @Test
    fun meshStatusNotInitializedIsAnError() {
        val m = EspNowMeshStatus.parse("""{"schema":1,"ok":false,"error":"ESP-NOW not initialized"}""")!!
        assertTrue(isEspNowNotRunning(m.error))
        assertFalse(isEspNowNotRunning(EspNowMeshStatus.parse("""{"schema":1,"ok":false,"error":"Mesh mode not enabled"}""")!!.error))
        assertTrue(isEspNowNotRunning("Error: ESP-NOW not initialized. Run 'openespnow' first."))
        assertFalse(isEspNowNotRunning(null))
    }

    @Test
    fun devicesReadStatePendingAndNotShown() {
        val json = """{"schema":1,"devices":[
            {"mac":"AA:BB:CC:DD:EE:01","deviceName":"kitchen","friendlyName":"","room":"Kitchen","zone":"","tags":"a,b","pendingRoom":"Kitchen","pendingTags":"b","stationary":true,"online":false,"state":"connecting","lastSeenSec":3,"source":"mesh"}
            ],"count":3,"hint":"…","notShown":2}"""
        val d = EspNowMeshDevices.parse(json)!!
        val dev = d.devices.single()
        assertEquals(EspNowPeerState.CONNECTING, dev.state)
        assertFalse(dev.online)
        assertEquals("Kitchen", dev.pendingRoom)
        assertEquals("b", dev.pendingTags)
        assertEquals(2, d.notShown)
        // An older reply without `state` still follows `online`.
        val old = EspNowMeshDevices.parse("""{"devices":[{"mac":"m","online":true}]}""")!!
        assertEquals(EspNowPeerState.ONLINE, old.devices[0].state)
    }

    // --- chat delivery state ---

    @Test
    fun sendStateLabels() {
        assertEquals("sending…" to false, EspNowChatLine.stateLabel(0))
        assertEquals("delivered" to false, EspNowChatLine.stateLabel(1))
        assertEquals("no answer" to true, EspNowChatLine.stateLabel(2))
        assertEquals("no answer (no session)" to true, EspNowChatLine.stateLabel(3))
        assertEquals("busy, send again" to true, EspNowChatLine.stateLabel(4))
        assertEquals("refused: too large" to true, EspNowChatLine.stateLabel(5, "too_large"))
        assertEquals("refused" to true, EspNowChatLine.stateLabel(5))
    }

    @Test
    fun messagesCarryReasonAndResult() {
        val json = """{"schema":1,"messages":[
            {"seq":5,"reqId":0,"piece":1,"of":1,"mac":"m","name":"","msg":"hi","enc":true,"ts":1,"type":0,"sent":true,"sendState":5,"reason":"refused"},
            {"seq":6,"reqId":77,"piece":1,"of":1,"mac":"m","name":"p","msg":"Busy: p could not take the command now","type":6,"sent":false,"sendState":0,"result":"busy"}
            ]}"""
        val m = EspNowMessages.parse(json)!!.messages
        assertEquals("refused", m[0].reason)
        assertEquals("", m[0].result)
        assertEquals("busy", m[1].result)
    }

    // --- remote results ---

    private fun row(seq: Long, reqId: Long, msg: String, result: String = "", type: Int = 6, sent: Boolean = false) =
        EspNowMessages.Message(seq, reqId, 1, 1, "AA:BB:CC:DD:EE:01", "p", msg, sent, 0, type, result)

    @Test
    fun noRowsIsPending() {
        assertEquals(EspNowRemoteOutcome.Kind.PENDING, EspNowRemoteOutcome.of(emptyList(), 9).kind)
        assertEquals(EspNowRemoteOutcome.Kind.PENDING, EspNowRemoteOutcome.of(listOf(row(1, 8, "x")), 9).kind)
    }

    @Test
    fun plainRowsAreTheResultInSeqOrder() {
        val o = EspNowRemoteOutcome.of(listOf(row(3, 9, "b"), row(2, 9, "a"), row(4, 10, "other")), 9)
        assertEquals(EspNowRemoteOutcome.Kind.RESULT, o.kind)
        assertEquals("ab", o.output)
        assertFalse(o.isFailure)
    }

    @Test
    fun outcomeRowsAreFailuresWithTheirText() {
        for ((key, kind) in listOf(
            "busy" to EspNowRemoteOutcome.Kind.BUSY,
            "refused" to EspNowRemoteOutcome.Kind.REFUSED,
            "noAnswer" to EspNowRemoteOutcome.Kind.NO_ANSWER,
            "noResult" to EspNowRemoteOutcome.Kind.NO_RESULT,
        )) {
            val o = EspNowRemoteOutcome.of(listOf(row(1, 9, "Text of $key", key)), 9)
            assertEquals(kind, o.kind)
            assertTrue(o.isFailure)
            assertEquals("Text of $key", o.text)
            assertEquals("", o.output)
        }
    }

    @Test
    fun streamedOutputBeforeNoResultIsKept() {
        val o = EspNowRemoteOutcome.of(listOf(row(1, 9, "line1\n"), row(2, 9, "No result: p took the command but no result came within 30 s.", "noResult")), 9)
        assertEquals(EspNowRemoteOutcome.Kind.NO_RESULT, o.kind)
        assertEquals("line1\n", o.output)
        assertTrue(o.text.startsWith("No result"))
    }

    @Test
    fun lateResultReplacesNoResult() {
        val rows = listOf(
            row(1, 9, "No result: p took the command but no result came within 30 s.", "noResult"),
            row(2, 9, "{\"a\":", "late"),
            row(3, 9, "1}", "late"),
        )
        val o = EspNowRemoteOutcome.of(rows, 9)
        assertEquals(EspNowRemoteOutcome.Kind.LATE, o.kind)
        assertFalse(o.isFailure)
        // Only the late rows: the "No result" text is not concatenated in front.
        assertEquals("{\"a\":1}", o.output)
    }

    @Test
    fun sentRowsAndOtherTypesAreIgnored() {
        val o = EspNowRemoteOutcome.of(listOf(row(1, 9, "mine", sent = true), row(2, 9, "chat", type = 0)), 9)
        assertEquals(EspNowRemoteOutcome.Kind.PENDING, o.kind)
    }

    // --- acknowledgements ---

    @Test
    fun ackAcceptedAndQueued() {
        val a = EspNowAck.parse("""{"schema":1,"ok":true,"reqId":123}""")!!
        assertTrue(a.ok); assertEquals(123L, a.reqId); assertFalse(a.queued)
        val q = EspNowAck.parse("""{"schema":1,"ok":true,"reqId":124,"queued":true,"hint":"transfer status returns asynchronously"}""")!!
        assertTrue(q.queued); assertEquals(124L, q.reqId)
    }

    @Test
    fun ackRefusalsAndTheirTexts() {
        val codes = listOf(
            "not initialized", "encryption required", "usage", "not paired", "self target",
            "command too long", "no peer entry", "send failed", "bad path arg", "out of memory",
        )
        for (c in codes) {
            val a = EspNowAck.parse("""{"schema":1,"ok":false,"error":"$c"}""")!!
            assertFalse(a.ok)
            assertEquals(c, a.error)
            assertFalse("code $c has its own sentence", EspNowAck.describe(c).startsWith("Failed:"))
        }
        assertEquals("Failed: something new", EspNowAck.describe("something new"))
        assertTrue(EspNowAck.describe("command too long").contains("214"))
    }

    @Test
    fun ackWithoutReqIdOrNotJsonIsNotAnAck() {
        assertNull(EspNowAck.parse("""{"schema":1,"ok":true}"""))
        assertNull(EspNowAck.parse("Sent 'status' to p. Output is ASYNC (match reqId 5)"))
    }

    @Test
    fun sendAckShapes() {
        val ok = EspNowSendAck.parse("""{"schema":1,"ok":true,"msgId":42}""")!!
        assertTrue(ok.ok); assertFalse(ok.queued); assertEquals(42L, ok.msgId)
        assertTrue(EspNowSendAck.parse("""{"schema":1,"ok":true,"msgId":43,"queued":true}""")!!.queued)
        val no = EspNowSendAck.parse("""{"schema":1,"ok":false,"error":"waiting queue full"}""")!!
        assertFalse(no.ok)
        assertEquals("waiting queue full", no.error)
        for (c in listOf("usage", "not found", "self target", "too long", "no session", "waiting queue full", "send failed")) {
            assertFalse(EspNowSendAck.describe(c).startsWith("Not sent:"))
        }
    }

    // --- fetch ---

    @Test
    fun fetchOutcomes() {
        fun of(msg: String, result: String = "") = EspNowFetchOutcome.of(listOf(row(1, 9, msg, result)), 9)
        assertEquals(EspNowFetchOutcome.Kind.STORED, of("Stored on gw: a.txt (12 bytes)").kind)
        assertEquals(EspNowFetchOutcome.Kind.FAILED, of("Error: 'a.txt' was not stored on gw: no space.").kind)
        assertEquals(EspNowFetchOutcome.Kind.FAILED, of("Error: File not found: /a.txt").kind)
        assertEquals(
            EspNowFetchOutcome.Kind.UNKNOWN,
            of("Unknown: every part of 'a.txt' went to gw, but it did not confirm within 10 s that the file is stored.").kind,
        )
        assertEquals(EspNowFetchOutcome.Kind.FAILED, of("No answer: p did not answer the command.", "noAnswer").kind)
        assertEquals(EspNowFetchOutcome.Kind.FAILED, of("Busy: p could not take the command now", "busy").kind)
        assertEquals(EspNowFetchOutcome.Kind.NO_RESULT, of("No result: p took the command …", "noResult").kind)
        assertEquals(EspNowFetchOutcome.Kind.PENDING, EspNowFetchOutcome.of(emptyList(), 9).kind)
        // A late "Stored" after "No result" ends it as stored.
        val late = EspNowFetchOutcome.of(listOf(row(1, 9, "No result: …", "noResult"), row(2, 9, "Stored on gw: a (1 bytes)", "late")), 9)
        assertEquals(EspNowFetchOutcome.Kind.STORED, late.kind)
    }

    // --- relay lines ---

    @Test
    fun remoteLineHasTheLeadingFlagAndForwardsTheCommandAsTyped() {
        val b = EspNowRemote.remote("AA:BB:CC:DD:EE:01", "admin", "pw", "status json")
        assertEquals("espnowremote json AA:BB:CC:DD:EE:01 admin pw status json", b.line)
        // Nothing is appended to the forwarded command.
        assertEquals("espnowremote json AA:BB:CC:DD:EE:01 admin pw help", EspNowRemote.remote("AA:BB:CC:DD:EE:01", "admin", "pw", "  help ").line)
    }

    @Test
    fun credentialsGoThroughTheTokenizer() {
        assertEquals(
            "espnowremote json M \"my user\" \"pass word\" status",
            EspNowRemote.remote("M", "my user", "pass word", "status").line,
        )
        val bad = EspNowRemote.remote("M", "admin", "\"quoted", "status")
        assertNull(bad.line)
        assertNotNull(bad.error)
        assertNull(EspNowRemote.remote("M", "admin", "a \"b", "status").line)
        assertNull(EspNowRemote.remote("M", "admin", "pw", "   ").line)
    }

    @Test
    fun the214ByteLimitCountsUserPasswordAndCommand() {
        val user = "u".repeat(10)
        val pass = "p".repeat(10)
        val fits = "c".repeat(214 - 20)
        assertNotNull(EspNowRemote.remote("M", user, pass, fits).line)
        val over = EspNowRemote.remote("M", user, pass, fits + "c")
        assertNull(over.line)
        assertTrue(over.error!!.contains("214"))
        // Bytes, not characters.
        assertNull(EspNowRemote.remote("M", user, pass, "é".repeat(98)).line)
    }

    @Test
    fun browseAndFetchLines() {
        assertEquals(
            "espnowremote json M admin pw files json \"/logs\"",
            EspNowRemote.browse("M", "admin", "pw", "/logs").line,
        )
        assertEquals(
            "espnowfetch json M admin pw \"/logs/a b.txt\"",
            EspNowRemote.fetch("M", "admin", "pw", "/logs/a b.txt", "gw").line,
        )
        assertNull(EspNowRemote.fetch("M", "admin", "pw", "/a\"b", "gw").line)
        // The forwarded `espnowsendfile <gw> "<path>"` is what the limit counts.
        val longPath = "/" + "x".repeat(190)
        assertNull(EspNowRemote.fetch("M", "admin", "pw", longPath, "gateway").line)
    }

    @Test
    fun sizeLabels() {
        assertEquals(1234L, EspNowRemote.sizeBytes("1234 bytes"))
        assertNull(EspNowRemote.sizeBytes("3 items"))
        assertNull(EspNowRemote.sizeBytes(""))
    }

    // --- device name ---

    @Test
    fun deviceNameRule() {
        assertNull(DeviceName.check("Living-Room"))
        assertNull(DeviceName.check("a"))
        assertNull(DeviceName.check("x".repeat(31)))
        assertEquals("The device name is empty.", DeviceName.check(""))
        assertEquals("The device name is longer than 31 bytes.", DeviceName.check("x".repeat(32)))
        assertTrue(DeviceName.check("two words")!!.startsWith("The device name may contain only"))
        assertTrue(DeviceName.check("under_score")!!.startsWith("The device name may contain only"))
        assertEquals("The device name may not start with '-'.", DeviceName.check("-a"))
        assertEquals("The device name may not end with '-'.", DeviceName.check("a-"))
        for (w in listOf("clear", "ALL", "Json", "none")) {
            assertEquals("The device name may not be clear, all, json or none.", DeviceName.check(w))
        }
        assertEquals("The device name may not read as a MAC address.", DeviceName.check("AABBCCDDEEFF"))
        assertEquals("The device name may not read as a MAC address.", DeviceName.check("AA-BB-CC-DD-EE-FF"))
        assertNull(DeviceName.check("cafe"))
    }

    @Test
    fun deviceInfoNameFlags() {
        val i = EspNowDeviceInfo.parse("""{"schema":1,"name":"","nameValid":false,"deviceNameSet":false,"friendlyName":"","room":"","zone":"","tags":"","stationary":false,"meshRole":"worker","mac":"AA"}""")!!
        assertFalse(i.nameValid)
        assertFalse(i.deviceNameSet)
        assertTrue(EspNowDeviceInfo.parse("""{"name":"x"}""")!!.deviceNameSet)
    }

    @Test
    fun pairedListHasNoEncryptedFlag() {
        val p = EspNowPaired.parse("""{"schema":1,"devices":[{"mac":"AA","name":"p","encrypted":true,"meshId":2}],"count":1}""")!!
        assertEquals(EspNowPaired.Device("AA", "p", 2), p.devices.single())
    }

    // --- bond ---

    @Test
    fun bondAgreementFields() {
        val json = """{"schema":1,"enabled":true,"role":"master","roleChosen":true,"roleSource":"chosen",
            "peer":"AA:BB:CC:DD:EE:02","peerName":"ring","online":true,"syncState":"synced",
            "sync":{"cap":true,"manifest":true,"settingsRx":true,"settingsTx":false},
            "heartbeatsSent":10,"heartbeatsReceived":9,"lastHeartbeatAgo":0,"heartbeatSeen":false,
            "agreement":"agreed","agreementReason":"","sensorRequestsRefused":0,
            "forward":{"setting":true,"sensors":[],"forwards":false,"whyNot":"no_master","linkGen":null,"partner":null,"targets":[]}}"""
        val b = EspNowBond.parse(json)!!
        assertTrue(b.agreed)
        assertFalse(b.roleConflict)
        assertEquals("worker", b.peerRole)
        assertFalse(b.heartbeatSeen)
        assertTrue(b.roleChosen)
        assertEquals("chosen", b.roleSource)
        assertEquals(true, b.forwardSetting)
        assertFalse(b.forwarding)
        assertEquals("no_master", b.forwardWhyNot)
    }

    @Test
    fun roleConflictDoesNotAssumeTheOppositeRole() {
        val b = EspNowBond.parse("""{"enabled":true,"role":"worker","agreement":"agreed","agreementReason":"role_conflict","forward":null}""")!!
        assertTrue(b.roleConflict)
        assertEquals("", b.peerRole)
        assertNull(b.forwardSetting)
        assertTrue(b.agreementText.contains("same role"))
    }

    @Test
    fun declinedAndUnknownAgreement() {
        val d = EspNowBond.parse("""{"enabled":true,"role":"master","agreement":"declined","agreementReason":"bonded_elsewhere"}""")!!
        assertFalse(d.agreed)
        assertEquals("", d.peerRole)
        assertEquals("declined: it is bonded to another device", d.agreementText)
        for (r in listOf("not_bonded", "bonded_elsewhere", "ended", "role_conflict", "no_bond_build")) {
            assertTrue(r, EspNowBond.parse("""{"enabled":true,"agreement":"declined","agreementReason":"$r"}""")!!.reasonText.isNotEmpty())
        }
        val u = EspNowBond.parse("""{"enabled":true,"role":"master","agreement":"unknown","agreementReason":""}""")!!
        assertEquals("no answer yet", u.agreementText)
    }
}
