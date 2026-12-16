package com.quickssh.app.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanPairingManagerTest {

    private val ed25519 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHvI2NA2/iMYTrfL6V7zX4UfDOFX1KgY5yxvh4v5cL9F pc@workstation"
    private val ecdsa = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBEMWpxeYPKJ99WNLdIaENhSxgq7WbPVxHR0tupzn1jLeCo3fGpnk+A7iOIMg47yQWJeQLQ+pakzspoAaTDJKq0k= laptop@dev"

    @Test
    fun pairingCodeIsAlwaysSixDigits() {
        repeat(50) {
            val code = LanPairingManager.newPairingCode()
            assertTrue("Expected 6 digits, got $code", Regex("""^\d{6}$""").matches(code))
        }
    }

    @Test
    fun fullPairingApproveAndOneTimePickupFlow() {
        var now = 1_000_000L
        val session = LanPairingSession(
            pairingCode = "482917",
            deviceName = "Pixel 9",
            port = 41234,
            expiresAtMillis = now + 180_000L,
            nowMillis = { now }
        )

        val (infoResp, infoClose) = session.handleRequest(
            AgentBridgeService.BridgeRequest("GET", "/pair/info", ""),
            "192.168.1.50"
        )
        assertEquals(200, infoResp.statusCode)
        assertFalse(infoClose)
        assertEquals("Pixel 9", JSONObject(infoResp.body).getString("deviceName"))

        val submitBody = JSONObject()
            .put("code", "482 917")
            .put("clientName", "DESKTOP-DEV")
            .put("publicKey", ed25519)
            .toString()
        val (submitResp, submitClose) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", submitBody),
            "192.168.1.50"
        )
        assertEquals(202, submitResp.statusCode)
        assertFalse(submitClose)
        val submitJson = JSONObject(submitResp.body)
        val requestId = submitJson.getString("requestId")
        val secret = submitJson.getString("requestSecret")

        val snap = session.snapshot()
        assertEquals(LanPairingStatus.PENDING_APPROVAL, snap.status)
        assertNotNull(snap.pendingRequest)
        assertEquals("DESKTOP-DEV", snap.pendingRequest!!.clientName)
        assertEquals("192.168.1.50", snap.pendingRequest!!.remoteAddress)
        assertTrue(snap.pendingRequest!!.publicKeyFingerprint!!.startsWith("SHA256:"))

        // Concurrent request while waiting for approval must be rejected with 409.
        val (conflictResp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", submitBody),
            "192.168.1.99"
        )
        assertEquals(409, conflictResp.statusCode)

        // Wrong secret cannot poll status.
        val (unauthResp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("GET", "/pair/status?id=$requestId&secret=wrong", ""),
            "192.168.1.50"
        )
        assertEquals(401, unauthResp.statusCode)

        // Poll before approval returns pending.
        val (pendingResp, pendingClose) = session.handleRequest(
            AgentBridgeService.BridgeRequest("GET", "/pair/status?id=$requestId&secret=$secret", ""),
            "192.168.1.50"
        )
        assertEquals(200, pendingResp.statusCode)
        assertFalse(pendingClose)
        assertEquals("pending", JSONObject(pendingResp.body).getString("status"))

        // Approve on phone.
        val grant = PairingGrant(
            deviceName = "Pixel 9",
            sshPort = 8025,
            sshUser = "quickssh",
            bridgePort = 8024,
            bridgeToken = "secret-token-1234567890abcdef1234567890abcdef",
            hostKeyFingerprint = "SHA256:hostfp",
            lanAddresses = listOf("192.168.1.20"),
            publicKeyInstalled = true
        )
        assertTrue(session.approve(requestId, grant))

        // First pickup delivers the grant and requests shutdown.
        val (pickupResp, pickupClose) = session.handleRequest(
            AgentBridgeService.BridgeRequest("GET", "/pair/status?id=$requestId&secret=$secret", ""),
            "192.168.1.50"
        )
        assertEquals(200, pickupResp.statusCode)
        assertTrue(pickupClose)
        val pickupJson = JSONObject(pickupResp.body)
        assertEquals("approved", pickupJson.getString("status"))
        assertEquals(grant.bridgeToken, pickupJson.getJSONObject("grant").getString("bridgeToken"))
        assertEquals(LanPairingStatus.COMPLETED, session.snapshot().status)

        // Second pickup with same secret must fail (one-time delivery).
        val (replayResp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("GET", "/pair/status?id=$requestId&secret=$secret", ""),
            "192.168.1.50"
        )
        assertEquals(401, replayResp.statusCode)
    }

    @Test
    fun locksSessionAfterFiveInvalidCodeAttempts() {
        val session = LanPairingSession(
            pairingCode = "123456",
            deviceName = "Phone",
            port = 40000,
            expiresAtMillis = System.currentTimeMillis() + 60_000L
        )
        val badBody = JSONObject().put("code", "000000").put("clientName", "Attacker").toString()
        for (attempt in 1..4) {
            val (resp, close) = session.handleRequest(
                AgentBridgeService.BridgeRequest("POST", "/pair/request", badBody),
                "192.168.1.88"
            )
            assertEquals(403, resp.statusCode)
            assertFalse("Should not lock on attempt $attempt", close)
        }
        val (fifthResp, fifthClose) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", badBody),
            "192.168.1.88"
        )
        assertEquals(403, fifthResp.statusCode)
        assertTrue(fifthClose)
        assertEquals(LanPairingStatus.FAILED, session.snapshot().status)

        // Even the real code is rejected after lockout.
        val goodBody = JSONObject().put("code", "123456").put("clientName", "Owner").toString()
        val (afterLockResp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", goodBody),
            "192.168.1.10"
        )
        assertEquals(410, afterLockResp.statusCode)
    }

    @Test
    fun rejectsMalformedPublicKeyWithoutConsumingAttempt() {
        val session = LanPairingSession(
            pairingCode = "654321",
            deviceName = "Phone",
            port = 40001,
            expiresAtMillis = System.currentTimeMillis() + 60_000L
        )
        val body = JSONObject()
            .put("code", "654321")
            .put("clientName", "PC")
            .put("publicKey", "ssh-ed25519 not-valid-base64!!!")
            .toString()
        val (resp, close) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", body),
            "192.168.1.10"
        )
        assertEquals(400, resp.statusCode)
        assertFalse(close)
        assertEquals(0, session.snapshot().failedAttempts)
        assertEquals(LanPairingStatus.WAITING_FOR_CLIENT, session.snapshot().status)
    }

    @Test
    fun rejectionNotifiesClientAndAllowsRetry() {
        val session = LanPairingSession(
            pairingCode = "111222",
            deviceName = "Phone",
            port = 40002,
            expiresAtMillis = System.currentTimeMillis() + 60_000L
        )
        val body = JSONObject().put("code", "111222").put("clientName", "UnknownPC").toString()
        val (submitResp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", body),
            "192.168.1.77"
        )
        val submitJson = JSONObject(submitResp.body)
        val requestId = submitJson.getString("requestId")
        val secret = submitJson.getString("requestSecret")

        assertTrue(session.reject(requestId))
        assertEquals(LanPairingStatus.WAITING_FOR_CLIENT, session.snapshot().status)
        assertNull(session.snapshot().pendingRequest)

        val (pollResp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("GET", "/pair/status?id=$requestId&secret=$secret", ""),
            "192.168.1.77"
        )
        assertEquals(403, pollResp.statusCode)
        assertEquals("rejected", JSONObject(pollResp.body).getString("status"))
    }

    @Test
    fun expiredSessionRefusesNewRequests() {
        var now = 10_000L
        val session = LanPairingSession(
            pairingCode = "999888",
            deviceName = "Phone",
            port = 40003,
            expiresAtMillis = now + 5_000L,
            nowMillis = { now }
        )
        now += 6_000L
        assertTrue(session.isExpired())
        val body = JSONObject().put("code", "999888").put("clientName", "PC").toString()
        val (resp, _) = session.handleRequest(
            AgentBridgeService.BridgeRequest("POST", "/pair/request", body),
            "192.168.1.10"
        )
        assertEquals(410, resp.statusCode)
    }

    @Test
    fun mergeAuthorizedKeyDeduplicatesAndAppendsCleanly() {
        val (firstMerged, firstAdded) = LanPairingManager.mergeAuthorizedKey("", ed25519)
        assertTrue(firstAdded)
        assertEquals("$ed25519\n", firstMerged)

        // Same key with a different comment is recognized as duplicate.
        val sameKeyNewComment = ed25519.replace("pc@workstation", "other@host")
        val (dupMerged, dupAdded) = LanPairingManager.mergeAuthorizedKey(firstMerged, sameKeyNewComment)
        assertFalse(dupAdded)
        assertEquals(firstMerged, dupMerged)

        // Different key is appended.
        val (secondMerged, secondAdded) = LanPairingManager.mergeAuthorizedKey(firstMerged, ecdsa)
        assertTrue(secondAdded)
        assertEquals(2, EmbeddedSshServer.parseAuthorizedKeys(secondMerged).size)
    }
}
