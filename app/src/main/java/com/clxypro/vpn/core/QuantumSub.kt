package com.clxypro.vpn.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder

/**
 * Quantum's relay list, ported from the Windows app (ClxyProPc v1.5.25).
 *
 * Source: the hesabchi panel — `GET /api/quantum/sub`. The panel holds
 * the sub URL (set by the owner in the panel UI), fetches it server-side,
 * renames the remarks to ClXY, and serves the relay list with a version
 * hash. The app never fetches a sub directly: changing the sub URL in
 * the panel swaps the relays with NO app update.
 *
 * Only the endpoint, the display name, and the TLS SNI are used: the
 * sub's WARP keys are NEVER used, aether dials with its own
 * identity.toml. This is deliberate and must stay that way.
 *
 * The SNI matters: the sub's configs were rotated on 2026-12-07 to
 * per-relay SNIs (chatgpt.com, www.chatgpt.com, chat.openai.com, ...).
 * The same edge dialled with aether's default SNI validates the tunnel
 * but carries no traffic; dialled with the config's SNI (chatgpt.com
 * for 162.159.198.200:443) it connects. The app passes the relay's SNI
 * to aether as `--masque-sni`; a relay with no SNI falls back to
 * DEFAULT_SNI.
 *
 * Fetch (10 s timeout on the Servers screen, 3 s at connect) sends the
 * stored version as `?version=`; the panel answers `changed:false` when
 * nothing is new, and the cached list stands. On success with a new
 * version, the raw body is cached and the version stored. On any
 * failure the cached list is used; with no cache the bundled list, so
 * a first run with no network still has the relays as of the last release.
 */
object QuantumSub {
    const val SUB_URL = "https://hesabchi.ashkanfadaeii.workers.dev/api/quantum/sub"

    /** Fallback SNI: ClXY 1's SNI and the SNI of the working "Daei 1" config. */
    const val DEFAULT_SNI = "chatgpt.com"

    data class Relay(val endpoint: String, val name: String, val sni: String = "")

    /** What the panel answers: `changed:false` carries no relay list. */
    data class PanelResponse(val changed: Boolean, val version: String, val relays: List<Relay>)

    /** The cached panel body, next to aether's own data. */
    fun cacheFile(context: Context): File =
        File(File(context.filesDir, "aether"), "quantum-sub.txt")

    /**
     * The relay list without touching the network: the cached panel body
     * when it parses, else the bundled fallback. Safe to call on the UI
     * thread. Caches written by versions before 1.5.46 hold a raw sub
     * body and no longer parse — they fall back to BUNDLED and are
     * replaced by the next successful panel fetch.
     */
    fun relays(context: Context): List<Relay> {
        val cached = runCatching { cacheFile(context).readText() }.getOrNull()
        val parsed = cached?.let { runCatching { parsePanel(it) }.getOrNull() }
            ?.takeIf { it.changed }?.relays.orEmpty()
        return parsed.ifEmpty { BUNDLED }
    }

    /**
     * Blocking network fetch from the panel: sends the stored version,
     * returns the new relay list only when the panel says it changed.
     * Returns null on any failure, on `changed:false`, and on an empty
     * list (caller keeps the cached or bundled list). Call off the UI
     * thread.
     */
    fun refresh(context: Context, timeoutMs: Int = 10_000): List<Relay>? {
        val storedVersion = Prefs.quantumSubVersion
        val url = SUB_URL + if (storedVersion.isNotEmpty()) {
            "?version=" + URLEncoder.encode(storedVersion, "UTF-8")
        } else {
            ""
        }
        val raw = runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.requestMethod = "GET"
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
                connection.inputStream.bufferedReader().use { it.readText().take(1 shl 20) }
            } finally {
                connection.disconnect()
            }
        }.getOrNull() ?: return null
        val response = runCatching { parsePanel(raw) }.getOrNull() ?: return null
        if (!response.changed) return null
        if (response.relays.isEmpty()) return null
        if (response.version.isBlank()) return null
        Prefs.quantumSubVersion = response.version
        runCatching {
            val file = cacheFile(context)
            file.parentFile?.mkdirs()
            file.writeText(raw)
        }
        return response.relays
    }

    /**
     * The panel's answer: `{"ok":true,"changed":bool,"version":"<hex>",
     * "relays":[{"endpoint":"1.2.3.4:443","name":"ClXY 1","sni":"chatgpt.com"}]}`.
     * `sni` is optional; a relay without one uses [DEFAULT_SNI]. Returns
     * null on `ok:false` or a malformed body. Relay endpoints are
     * validated (splitEndpoint) and deduped, first name and first SNI win, panel
     * order kept.
     */
    fun parsePanel(raw: String): PanelResponse? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (!obj.optBoolean("ok", false)) return null
        val version = obj.optString("version").trim()
        if (!obj.optBoolean("changed", false)) {
            return PanelResponse(changed = false, version = version, relays = emptyList())
        }
        if (version.isBlank()) return null
        val relays = parseRelays(obj.optJSONArray("relays")) ?: return null
        return PanelResponse(changed = true, version = version, relays = relays)
    }

    private fun parseRelays(array: JSONArray?): List<Relay>? {
        if (array == null) return null
        val seen = linkedMapOf<String, Relay>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val endpoint = normalizeEndpoint(item.optString("endpoint").trim()) ?: continue
            val name = item.optString("name").trim().ifBlank { endpoint }
            val sni = item.optString("sni").trim()
            seen.putIfAbsent(endpoint, Relay(endpoint, name, sni))
        }
        return seen.values.toList()
    }

    /**
     * Canonical `host:port`: an IPv6 host is bracketed (`[2606:...]:443`),
     * so every stored/pinned/cached endpoint has one form whatever the
     * panel served. Returns null when the endpoint does not parse.
     */
    fun normalizeEndpoint(endpoint: String): String? {
        val (host, port) = splitEndpoint(endpoint) ?: return null
        return if (host.contains(':')) "[$host]:$port" else "$host:$port"
    }

    /**
     * The SNI to present for `endpoint`: the relay's own SNI when the
     * list carries one, else [DEFAULT_SNI]. Pure (no Context) so it is
     * unit-testable; callers pass [relays].
     */
    fun sniFor(relays: List<Relay>, endpoint: String): String {
        val sni = relays.firstOrNull { it.endpoint == endpoint }?.sni.orEmpty().trim()
        return sni.ifBlank { DEFAULT_SNI }
    }

    /**
     * The sub's remarks carry the sub owner's name ("Godfather 1"..,
     * before that "Amir 1"..); the app must not show it. Exact owner name
     * -> "ClXY", prefix "<owner> " -> "ClXY " (number preserved, including
     * the dedupe gaps); anything else passes through unchanged.
     */
    fun remarkRelayName(name: String): String {
        if (name == "Godfather") return "ClXY"
        if (name.startsWith("Godfather ")) return "ClXY " + name.removePrefix("Godfather ")
        if (name == "Amir") return "ClXY"
        if (name.startsWith("Amir ")) return "ClXY " + name.removePrefix("Amir ")
        return name
    }

    /**
     * Split `host:port`, including bracketed IPv6 `[::1]:port`. Returns null
     * when the endpoint does not parse.
     */
    fun splitEndpoint(endpoint: String): Pair<String, Int>? {
        val trimmed = endpoint.trim()
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close < 0 || close + 1 >= trimmed.length || trimmed[close + 1] != ':') return null
            val host = trimmed.substring(1, close)
            val port = trimmed.substring(close + 2).toIntOrNull() ?: return null
            if (host.isBlank() || port !in 1..65535) return null
            return host to port
        }
        val colon = trimmed.lastIndexOf(':')
        if (colon <= 0) return null
        val host = trimmed.substring(0, colon)
        val port = trimmed.substring(colon + 1).toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return host to port
    }

    /** Real TCP connect; returns ms, or -1 when the relay does not answer in time. No fake values. */
    fun pingRelay(endpoint: String, timeoutMs: Int = 2000): Int {
        val (host, port) = splitEndpoint(endpoint) ?: return -1
        return runCatching {
            val start = System.currentTimeMillis()
            Socket().use { socket -> socket.connect(InetSocketAddress(host, port), timeoutMs) }
            (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
        }.getOrDefault(-1)
    }

    /**
     * The relays from the live Godfather sub (verified 2026-12-08) plus
     * the three field-verified MCI edges (2026-12-21: H3 answers on
     * 162.159.199.1; H2 with SNI www.chess.com and H3 both answer on the
     * IPv6 edges 2606:4700:103::1/::2). The last two Godfather entries
     * are the sub's own branding/countdown lines, kept as-is (same
     * pass-through rule as before); the numbered ones are renamed to
     * ClXY 1..8.
     */
    val BUNDLED: List<Relay> = listOf(
        Relay("162.159.198.200:443", "ClXY 1", "chatgpt.com"),
        Relay("162.159.198.237:443", "ClXY 2", "www.chatgpt.com"),
        Relay("162.159.198.55:443", "ClXY 3", "chat.openai.com"),
        Relay("162.159.198.26:443", "ClXY 4", "ws.chatgpt.com"),
        Relay("162.159.198.113:443", "ClXY 5", "android.chat.openai.com"),
        Relay("162.159.198.2:8095", "ClXY 6", "tcr9i.chat.openai.com"),
        Relay("162.159.199.2:8095", "ClXY 7", "chess.com"),
        Relay("162.159.198.2:443", "ClXY 8", "openai.com"),
        Relay("162.159.198.2:8443", "Powered by Cloner", "chatgpt.com"),
        Relay("162.159.199.2:8443", "⏳ 30 روز مانده", "www.chatgpt.com"),
        Relay("162.159.199.1:443", "ClXY 9", "www.chess.com"),
        Relay("[2606:4700:103::1]:443", "ClXY 10", "www.chess.com"),
        Relay("[2606:4700:103::2]:443", "ClXY 11", "www.chess.com"),
    )
}
