package com.quickssh.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanDiscoveryManagerTest {

    @Test
    fun serviceNameSanitizesSpecialCharactersAndTruncates() {
        assertEquals("QuickSSH-Xiaomi-14-Pro", LanDiscoveryManager.buildServiceName("Xiaomi 14 Pro!@#"))
        assertEquals("QuickSSH-Android", LanDiscoveryManager.buildServiceName("   ***   "))
        val longName = LanDiscoveryManager.buildServiceName("VeryLongManufacturerName SuperUltraFlagshipModel2026Edition")
        assertTrue("Length was ${longName.length}", longName.length <= 45)
        assertFalse(longName.endsWith("-"))
    }

    @Test
    fun txtAttributesContainOnlySafeDiscoveryMetadata() {
        val spec = LanDiscoveryAdvertisement(
            deviceName = "Xiaomi 14",
            sshPort = 8025,
            bridgePort = 8024,
            pairPort = 41234,
            hostKeyFingerprint = "SHA256:abcdef123456"
        )
        val attrs = LanDiscoveryManager.buildTxtAttributes(spec)
        assertEquals("1", attrs["v"])
        assertEquals("Xiaomi 14", attrs["device"])
        assertEquals("8025", attrs["ssh_port"])
        assertEquals("8024", attrs["bridge_port"])
        assertEquals("41234", attrs["pair_port"])
        assertEquals("SHA256:abcdef123456", attrs["fp"])
        assertFalse(attrs.keys.any { it.contains("token", ignoreCase = true) || it.contains("pass", ignoreCase = true) })
    }

    @Test
    fun advertisementPrimaryPortPrefersSshThenPairing() {
        val sshAndPair = LanDiscoveryAdvertisement("Phone", sshPort = 8025, bridgePort = 8024, pairPort = 41234)
        assertTrue(sshAndPair.shouldAdvertise)
        assertEquals(8025, sshAndPair.primaryPort)

        val pairOnly = LanDiscoveryAdvertisement("Phone", sshPort = 0, bridgePort = 0, pairPort = 41234)
        assertTrue(pairOnly.shouldAdvertise)
        assertEquals(41234, pairOnly.primaryPort)

        val none = LanDiscoveryAdvertisement("Phone", sshPort = 0, bridgePort = 8024, pairPort = 0)
        assertFalse(none.shouldAdvertise)
        assertEquals(0, none.primaryPort)
    }

    @Test
    fun keepAliveNotificationSummaryReflectsEnabledServices() {
        assertEquals(
            "Gateway 127.0.0.1:8024 · SSH :8025",
            AgentKeepAliveService.notificationSummary(true, 8024, true, 8025)
        )
        assertEquals(
            "Gateway 127.0.0.1:8024",
            AgentKeepAliveService.notificationSummary(true, 8024, false, 8025)
        )
        assertEquals(
            "SSH :8025",
            AgentKeepAliveService.notificationSummary(false, 8024, true, 8025)
        )
        assertEquals(
            "Waiting for Agent Bridge or Built-in SSH",
            AgentKeepAliveService.notificationSummary(false, 8024, false, 8025)
        )
    }
}
