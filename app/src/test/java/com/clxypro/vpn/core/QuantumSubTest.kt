package com.clxypro.vpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * QuantumSub panel parsing: the hesabchi `/api/quantum/sub` answers
 * (live since 1.5.46). Pure org.json (already a test dependency), so
 * this runs on the JVM. The network fetch itself is not exercised here.
 */
class QuantumSubTest {

    private val panelChanged = """
        {"ok": true, "changed": true,
         "version": "500c8baf5da3816d",
         "relays": [
           {"endpoint": "162.159.198.200:443", "name": "ClXY 1", "sni": "chatgpt.com"},
           {"endpoint": "162.159.198.237:443", "name": "ClXY 2", "sni": "www.chatgpt.com"},
           {"endpoint": "162.159.198.2:8443", "name": "Powered by Cloner"},
           {"endpoint": "no-port", "name": "bad"},
           {"endpoint": "162.159.198.200:443", "name": "ClXY 1 duplicate", "sni": "other.example.com"}
         ]}
    """.trimIndent()

    @Test
    fun parsePanel_changed_returnsRelaysDeduped() {
        val response = QuantumSub.parsePanel(panelChanged)
        assertEquals(
            QuantumSub.PanelResponse(
                changed = true,
                version = "500c8baf5da3816d",
                relays = listOf(
                    QuantumSub.Relay("162.159.198.200:443", "ClXY 1", "chatgpt.com"),
                    QuantumSub.Relay("162.159.198.237:443", "ClXY 2", "www.chatgpt.com"),
                    QuantumSub.Relay("162.159.198.2:8443", "Powered by Cloner"),
                ),
            ),
            response,
        )
    }

    @Test
    fun sniFor_relaySniOrDefault() {
        val relays = listOf(
            QuantumSub.Relay("162.159.198.200:443", "ClXY 1", "chatgpt.com"),
            QuantumSub.Relay("162.159.198.2:8443", "Powered by Cloner"),
        )
        assertEquals("chatgpt.com", QuantumSub.sniFor(relays, "162.159.198.200:443"))
        assertEquals(QuantumSub.DEFAULT_SNI, QuantumSub.sniFor(relays, "162.159.198.2:8443"))
        assertEquals(QuantumSub.DEFAULT_SNI, QuantumSub.sniFor(relays, "1.2.3.4:443"))
        assertEquals(QuantumSub.DEFAULT_SNI, QuantumSub.sniFor(emptyList(), "1.2.3.4:443"))
    }

    @Test
    fun bundled_relaysAllCarrySni() {
        assertEquals(13, QuantumSub.BUNDLED.size)
        for (relay in QuantumSub.BUNDLED) {
            assertEquals(false, relay.sni.isBlank())
        }
        assertEquals("chatgpt.com", QuantumSub.sniFor(QuantumSub.BUNDLED, "162.159.198.200:443"))
        assertEquals("chess.com", QuantumSub.sniFor(QuantumSub.BUNDLED, "162.159.199.2:8095"))
        assertEquals("www.chess.com", QuantumSub.sniFor(QuantumSub.BUNDLED, "[2606:4700:103::1]:443"))
    }

    @Test
    fun normalizeEndpoint_bracketsIpv6() {
        assertEquals("162.159.198.200:443", QuantumSub.normalizeEndpoint("162.159.198.200:443"))
        assertEquals("[2606:4700:103::1]:443", QuantumSub.normalizeEndpoint("[2606:4700:103::1]:443"))
        assertEquals("[2606:4700:103::1]:443", QuantumSub.normalizeEndpoint("2606:4700:103::1:443"))
        assertEquals(null, QuantumSub.normalizeEndpoint("no-port"))
        assertEquals(null, QuantumSub.normalizeEndpoint(""))
    }

    @Test
    fun parsePanel_ipv6RelaysNormalized() {
        val response = QuantumSub.parsePanel(
            """{"ok": true, "changed": true, "version": "14", "relays": [
                 {"endpoint": "2606:4700:103::1:443", "name": "ClXY 10", "sni": "www.chess.com"},
                 {"endpoint": "[2606:4700:103::1]:443", "name": "ClXY 10 duplicate", "sni": "other.example.com"}
               ]}""",
        )
        assertEquals(
            listOf(QuantumSub.Relay("[2606:4700:103::1]:443", "ClXY 10", "www.chess.com")),
            response?.relays,
        )
    }

    @Test
    fun parsePanel_unchanged_returnsNoRelays() {
        val response = QuantumSub.parsePanel(
            """{"ok": true, "changed": false, "version": "500c8baf5da3816d"}""",
        )
        assertEquals(
            QuantumSub.PanelResponse(
                changed = false,
                version = "500c8baf5da3816d",
                relays = emptyList(),
            ),
            response,
        )
    }

    @Test
    fun parsePanel_notOkOrGarbage_returnsNull() {
        assertNull(QuantumSub.parsePanel("""{"ok": false, "reason": "not_configured"}"""))
        assertNull(QuantumSub.parsePanel("""{"ok": true, "changed": true, "version": "", "relays": []}"""))
        assertNull(QuantumSub.parsePanel("not json at all"))
        assertNull(QuantumSub.parsePanel(""))
    }

    @Test
    fun remarkRelayName_godfatherAndAmir() {
        assertEquals("ClXY", QuantumSub.remarkRelayName("Godfather"))
        assertEquals("ClXY 3", QuantumSub.remarkRelayName("Godfather 3"))
        assertEquals("ClXY", QuantumSub.remarkRelayName("Amir"))
        assertEquals("ClXY 5", QuantumSub.remarkRelayName("Amir 5"))
        assertEquals("Powered by Cloner", QuantumSub.remarkRelayName("Powered by Cloner"))
    }

    @Test
    fun splitEndpoint_ipv4AndBracketedIpv6() {
        assertEquals("162.159.198.200" to 443, QuantumSub.splitEndpoint("162.159.198.200:443"))
        assertEquals("::1" to 8095, QuantumSub.splitEndpoint("[::1]:8095"))
        assertEquals(null, QuantumSub.splitEndpoint("no-port"))
    }
}
