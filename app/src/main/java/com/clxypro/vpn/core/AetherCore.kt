package com.clxypro.vpn.core

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.clxypro.vpn.Texts
import com.multicore.vpn.tunnel.Tun2Socks
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Engine for open or lightly filtered networks (CLXY Quantum / Aether).
 * Features intelligent working peer caching: once connected, the working relay endpoint
 * is cached. On subsequent connects, if the cached endpoint is responsive to ping,
 * it performs a lightning-fast reconnect (--quick-reconnect) directly without a full scan.
 */
class AetherCore : VpnCore {
    override val id = "aether"
    override val proxyAddress
        get() = if (psiphonExit.isRunning) psiphonExit.exitAddress else "$LOOPBACK:$socksPortUsed"

    /** The SOCKS port the engine actually bound (1080 unless it was busy). */
    @Volatile
    private var socksPortUsed: Int = Prefs.socksPort

    /**
     * DNS while the Psiphon exit is on: the exit's UDP (udpgw) is dead on the
     * public network — proven live on 2026-11-27 (TCP through the exit works,
     * every UDP datagram vanishes) — so the phone's DNS must not go through
     * it. The tunnel bridge answers DNS itself from its mapped-DNS cache
     * (see writeTunnelConfig): names get fake IPs from the mapdns network,
     * and the bridge dials the real name through the SOCKS proxy by TCP.
     * Plain Quantum keeps the default DNS list, untouched.
     */
    override val vpnDnsServers: List<String>
        get() = if (psiphonExit.isRunning) listOf(MAPDNS_ADDRESS) else VpnCore.DEFAULT_VPN_DNS

    @Volatile
    private var context: Context? = null

    @Volatile
    private var listener: ((Int, String, String) -> Unit)? = null

    @Volatile
    private var process: Process? = null

    @Volatile
    private var stopping = true

    @Volatile
    private var vpnStarted = false

    @Volatile
    private var lastLine = ""

    /** Psiphon exit behind this engine (MASQUE transport, Psiphon egress). */
    private val psiphonExit = PsiphonExit()

    @Volatile
    private var serving = false

    @Volatile
    private var discoveredPeer: String? = null

    /**
     * Set when the service's reachability check found the last tunnel up
     * but carrying nothing. The fast reconnect would re-dial the same
     * peer, validate the same way, and fail the same check — a loop that
     * never reaches the scan stages (2026-12-21: pinned 162.159.198.55,
     * tunnel validated, youtube/facebook silent, retry re-pinned the
     * same relay). The next attempt consumes the flag and scans instead.
     */
    @Volatile
    private var skipFastReconnect = false

    private lateinit var prefs: SharedPreferences

    override fun init(context: Context) {
        this.context = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences("aether_store", Context.MODE_PRIVATE)
        workDir.mkdirs()
        AppState.log("engine $id binary=${binary.exists()} abi=${android.os.Build.SUPPORTED_ABIS.firstOrNull()}")
    }

    override fun setSocketProtector(protector: ((Int) -> Boolean)?) = Unit

    override fun setStatusListener(listener: ((Int, String, String) -> Unit)?) {
        this.listener = listener
    }

    override fun connect(): String? {
        val executable = binary
        if (!executable.exists()) return Texts.engineMissing
        workDir.mkdirs()
        stopping = false
        stopVpn()
        psiphonExit.stop()
        discoveredPeer = null
        // Same bind failure as the Firefox core: reap a previous run's
        // orphaned engine, then bind a port that is actually free.
        EngineProc.reapOrphanedEngines { AppState.log("engine $id: $it") }
        socksPortUsed = LocalPorts.resolve(Prefs.socksPort) { AppState.log("engine $id: $it") }

        // A pinned Quantum relay (Servers screen) is dialled first: overwrite
        // the cached peer at CONNECT time — a scan's discovered peer overwrites
        // this key during the run, so writing at select time would not stick.
        val pinned = Prefs.server("aether")
        if (pinned.isNotBlank()) {
            prefs.edit().putString(KEY_CACHED_PEER, pinned.trim()).apply()
            AppState.log("engine $id: pinned relay ${pinned.trim()}")
        }

        // 1. FAST RECONNECT: Check if we have a previously cached working peer
        val skipFast = skipFastReconnect
        skipFastReconnect = false
        val cached = prefs.getString(KEY_CACHED_PEER, null)
        if (skipFast) {
            AppState.log("engine $id: last tunnel carried nothing; skipping fast reconnect, scanning")
        } else if (!cached.isNullOrBlank()) {
            emit(1002, "testing cached relay", cached)
            if (isPeerReachable(cached, PING_TIMEOUT_MS)) {
                emit(1002, "fast reconnect", cached)
                AppState.log("engine $id: cached relay $cached is reachable, initiating fast reconnect")
                val fastSni = QuantumSub.sniFor(QuantumSub.relays(appContext), cached)
                AppState.log("engine $id: masque SNI $fastSni for relay $cached")
                val fastArgs = commonArgs(fastSni) + listOf("--quick-reconnect", "--peer", cached, "--masque", "--h2")
                val fastError = runStage(executable, fastArgs, FAST_RECONNECT_MS)
                if (stopping) return null
                if (fastError == null) {
                    AppState.log("engine $id: fast reconnect successful via cached relay $cached")
                    return finishConnect()
                }
                AppState.log("engine $id: fast reconnect failed ($fastError), proceeding to full scan")
            } else {
                AppState.log("engine $id: cached relay $cached did not answer ping, running scan")
            }
        }

        // 2. HTTP/2 Scan Stage
        emit(1002, "http2 scan", "")
        val first = runStage(executable, http2Args(), HTTP2_STAGE_MS)
        if (stopping) return null
        if (first == null) {
            return finishConnect()
        }
        AppState.log("engine $id http2 stage: $first")

        // 3. Automatic / HTTP/3 Scan Stage
        emit(1002, "automatic scan", "")
        val second = runStage(executable, automaticArgs(), AUTO_STAGE_MS)
        if (stopping) return null
        if (second == null) {
            return finishConnect()
        }
        AppState.log("engine $id automatic stage: $second")
        return Texts.endpointNotFound
    }

    override fun onReachabilityFailed() {
        skipFastReconnect = true
    }

    override fun disconnect() {
        stopping = true
        skipFastReconnect = false
        stopVpn()
        psiphonExit.stop()
        destroyProcess()
    }

    /**
     * After a MASQUE stage succeeds: bring the Psiphon exit up when it is
     * enabled, then report ready. Returns an error string on failure, null on
     * success. The exit's error goes through the services' normal fail/retry
     * path (FailureText translates the "psiphon: ..." marker).
     */
    private fun finishConnect(): String? {
        if (!Prefs.psiphonExit) {
            emit(1004, "ready", "")
            return null
        }
        emit(1002, "psiphon exit", "")
        val error = psiphonExit.start(
            appContext,
            "socks5://$LOOPBACK:$socksPortUsed",
            Prefs.psiphonRegion,
            PSIPHON_START_TIMEOUT_MS,
        ) { stopping }
        if (error != null) return error
        emit(1004, "ready", "")
        return null
    }

    override fun startVpn(fd: Int): String? {
        val config = writeTunnelConfig()
        val started = try {
            Tun2Socks.TProxyStartService(config.absolutePath, fd)
        } catch (t: Throwable) {
            AppState.log("engine $id tunnel bridge: ${t.message ?: t.javaClass.simpleName}")
            false
        }
        if (!started) {
            return Texts.tunnelFailed
        }
        vpnStarted = true
        repeat(15) {
            Thread.sleep(100L)
            if (runCatching { Tun2Socks.TProxyIsRunning() }.getOrDefault(false)) {
                AppState.log("engine $id tunnel bridge started")
                return null
            }
        }
        stopVpn()
        return Texts.tunnelFailed
    }

    override fun stopVpn() {
        if (!vpnStarted) return
        vpnStarted = false
        runCatching { Tun2Socks.TProxyStopService() }
            .onFailure { AppState.log("engine $id tunnel stop: ${it.message}") }
    }

    override fun isRunning(): Boolean {
        val alive = process?.isAlive == true
        return alive || (vpnStarted && runCatching { Tun2Socks.TProxyIsRunning() }.getOrDefault(false))
    }

    override fun isVpnRunning(): Boolean =
        vpnStarted && runCatching { Tun2Socks.TProxyIsRunning() }.getOrDefault(false)

    private fun runStage(executable: File, args: List<String>, timeoutMs: Long): String? {
        destroyProcess()
        serving = false
        discoveredPeer = null
        val startedAt = SystemClock.elapsedRealtime()
        val child = try {
            ProcessBuilder(listOf(executable.absolutePath) + args)
                .directory(workDir)
                .redirectErrorStream(true)
                .also { CaBundle.applyTo(it) }
                .start()
        } catch (t: Throwable) {
            return t.message ?: t.javaClass.simpleName
        }
        process = child
        pumpLogs(child)
        while (!stopping) {
            if (!child.isAlive) {
                val code = runCatching { child.exitValue() }.getOrNull()
                return "process exited ($code) ${lastLine.take(160)}".trim()
            }
            if (serving) {
                // If a working peer was found, cache it for instant reconnect next time
                discoveredPeer?.let { peer ->
                    prefs.edit().putString(KEY_CACHED_PEER, peer).apply()
                    AppState.log("engine $id: cached working relay $peer for fast future reconnects")
                }
                return null
            }
            if (SystemClock.elapsedRealtime() - startedAt >= timeoutMs) {
                destroyProcess()
                return "scan timed out after ${timeoutMs / 1000}s"
            }
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                break
            }
        }
        destroyProcess()
        return null
    }

    private fun pumpLogs(child: Process) {
        EngineProc.attach(
            child,
            Thread {
                runCatching {
                    val reader = child.inputStream.bufferedReader()
                    while (true) {
                        val line = runCatching { reader.readLine() }.getOrNull() ?: break
                        lastLine = line.trim()
                        if (lastLine.contains(SERVING_MARKER, ignoreCase = true)) {
                            serving = true
                        }

                        // Inspect logs for working peer / endpoint
                        val match = PEER_REGEX.find(lastLine)
                        if (match != null) {
                            val candidate = match.value
                            if (!candidate.startsWith("127.0.0.1") && !candidate.startsWith("0.0.0.0")) {
                                discoveredPeer = candidate
                            }
                        }

                        AppState.log("engine $id: $lastLine")
                    }
                }
            }.apply {
                isDaemon = true
                name = "aether-log"
                start()
            }
        )
    }

    private fun destroyProcess() {
        val child = process ?: return
        process = null
        EngineProc.shutdown(child, { AppState.log("engine $id $it") }, "aether")
        lastLine = ""
        serving = false
    }

    private fun emit(code: Int, message: String, data: String) {
        listener?.invoke(code, message, data)
    }

    private fun isPeerReachable(peer: String, timeoutMs: Int): Boolean {
        return runCatching {
            val (host, port) = QuantumSub.splitEndpoint(peer) ?: return false
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun http2Args(): List<String> =
        commonArgs(QuantumSub.DEFAULT_SNI) + listOf("--masque", "--h2", "--dual")

    private fun automaticArgs(): List<String> =
        commonArgs(QuantumSub.DEFAULT_SNI) + listOf("--masque", "--h3", "--dual")

    /**
     * The SNI aether presents in the MASQUE handshake (--masque-sni).
     * The scan stages discover their own peers, so they use the default
     * SNI; the fast reconnect passes its relay's own SNI (see connect()).
     * Scans run dual-stack (--dual): on MCI the working MASQUE paths are
     * the IPv6 edges (H2 with SNI www.chess.com, H3 with the QUIC opener),
     * which an IPv4-only scan never reaches (field report 2026-12-21).
     */
    private fun commonArgs(sni: String): List<String> = listOf(
        "--bind", "$LOOPBACK:$socksPortUsed",
        "--config", File(workDir, IDENTITY_FILE).absolutePath,
        "--log-level", "info",
        "--scan", "balanced",
        "--masque-sni", sni,
    )

    private fun writeTunnelConfig(): File {
        val file = File(workDir, TUNNEL_FILE)
        val lines = mutableListOf(
            "tunnel:",
            "  mtu: 1500",
            "  ipv4: 172.19.0.2",
            "  ipv6: 'fd00::2'",
            "  icmp: 'reply'",
            "socks5:",
            "  address: $LOOPBACK",
            "  port: ${if (psiphonExit.isRunning) psiphonExit.exitSocksPort else socksPortUsed}",
            "  udp: 'udp'",
        )
        if (psiphonExit.isRunning) {
            // Mapped DNS: the bridge itself answers DNS queries for names
            // with fake IPs from this network (no upstream lookup, no UDP),
            // and dials the real name through the exit's SOCKS proxy by TCP.
            // This is what makes DNS work when the exit's own UDP is dead.
            lines += listOf(
                "mapdns:",
                "  address: $MAPDNS_ADDRESS",
                "  port: 53",
                "  network: $MAPDNS_NETWORK",
                "  netmask: $MAPDNS_NETMASK",
                "  cache-size: $MAPDNS_CACHE_SIZE",
            )
        }
        lines += listOf(
            "misc:",
            "  task-stack-size: 32768",
            "  log-level: warn",
        )
        file.writeText(lines.joinToString("\n"))
        return file
    }

    private val appContext: Context
        get() = context ?: error("AetherCore.init() was not called")

    private val workDir: File
        get() = File(appContext.filesDir, "aether")

    private val binary: File
        get() = File(appContext.applicationInfo.nativeLibraryDir, "libaether.so")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val IDENTITY_FILE = "identity.toml"
        const val TUNNEL_FILE = "tunnel.yml"
        const val SERVING_MARKER = "socks5 server listening"
        const val KEY_CACHED_PEER = "cached_working_peer"
        const val PING_TIMEOUT_MS = 1500
        const val FAST_RECONNECT_MS = 12_000L
        const val HTTP2_STAGE_MS = 90_000L
        const val AUTO_STAGE_MS = 240_000L
        const val PSIPHON_START_TIMEOUT_MS = PsiphonExit.START_TIMEOUT_MS
        val PEER_REGEX = Regex("""(?:\d{1,3}\.){3}\d{1,3}:\d{2,5}""")

        // Mapped-DNS pool for the Psiphon exit (see vpnDnsServers above).
        // 198.18.0.0/15 is reserved for benchmarking, so these fake IPs never
        // collide with a real destination. Cache size must fit the netmask
        // (the bridge rejects max > ~mask: /16 allows 1024).
        const val MAPDNS_ADDRESS = "198.18.0.1"
        const val MAPDNS_NETWORK = "198.18.0.0"
        const val MAPDNS_NETMASK = "255.255.0.0"
        const val MAPDNS_CACHE_SIZE = 1024
    }
}
