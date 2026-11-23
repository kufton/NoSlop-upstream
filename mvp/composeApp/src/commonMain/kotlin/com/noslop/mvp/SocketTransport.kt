package com.noslop.mvp

import com.noslop.mvp.debug.Logger
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The first **real** [Transport] — packets leave the process over TCP. Multiplatform (ktor-network runs on
 * JVM/Android and Kotlin/Native incl. iOS), so the same class is used by an iOS leaf dialing out and by the
 * desktop HUB accepting inbound links. Wire framing matches the Android `MeshTransport`: one line of
 * [NetworkPacket] JSON per packet (`toJson()` + '\n').
 *
 * A node [listen]s to accept inbound links (the HUB / desktop role — iOS can't, per ADR-002) and/or
 * [connect]s to dial outbound links (the leaf role). On link-up the two ends exchange node ids in a
 * one-line handshake so the link id matches [InMemoryTransport]'s convention (the peer's node id), and
 * then prove those ids to each other with the [LinkHandshake] (ADR-012).
 *
 * Hardening (`NOSLOP_SEC_F08_V1`, `NOSLOP_SEC_F09_V1`): ids are proven, only a proven newcomer can take
 * over an id that already has a link, frames are length-capped and deadline-bound ([FrameReader]), inbound
 * connections are capped, and an exception from the packet handler costs one packet, not the link.
 *
 * Tor is layered on top: a leaf dials the HUB's onion through a SOCKS proxy ([socks5Connect]); the HUB
 * registers the hidden service and binds loopback only.
 *
 * @param nodeId this node's id (64 hex chars = raw Ed25519 public key).
 * @param scope parent scope; the transport's coroutines die with it but can never fail it.
 * @param linkSigner signs a [LinkHandshake] string with this node's identity key (base64), null if it can't.
 * @param limits resource bounds; see [LinkLimits].
 * @param requireLinkAuth true (the default, and what a hub or bridge must use): a peer that does not prove
 *   its id is never registered. False: a peer that does not speak the [LinkHandshake] (a node built before
 *   it) is still linked, unauthenticated, exactly as before; see [isAuthenticated].
 */
class SocketTransport(
    val nodeId: String,
    scope: CoroutineScope,
    selectorDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val linkSigner: (String) -> String? = ::signWithIdentity,
    private val limits: LinkLimits = LinkLimits(),
    private val requireLinkAuth: Boolean = true,
) : Transport {
    // WHY a private child scope (NOSLOP_SEC_F09_V1): on phones the parent is Compose's
    // rememberCoroutineScope(), a plain Job with no exception handler. One read loop dying of a socket
    // error would cancel every UI coroutine and reach the thread's uncaught handler (an app crash). A
    // SupervisorJob child isolates each link, and the handler turns anything that still escapes into a log
    // line. Cancelling the parent still cancels everything here.
    private val scope = CoroutineScope(
        scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) +
            CoroutineExceptionHandler { _, e -> Logger.error("TRANSPORT", "uncaught in transport coroutine: $e") },
    )
    private val selector = SelectorManager(selectorDispatcher)
    private val conns = mutableMapOf<String, Conn>()   // guarded by [lock]
    private val lock = Mutex()
    private var inbound = 0   // open inbound connections, handshaking ones included; guarded by [lock]
    private var handler: (suspend (String, NetworkPacket) -> Unit)? = null
    private var server: ServerSocket? = null

    // WHY snapshots: `links` is read from every read loop while other loops add and remove links. Reading
    // the map itself without the lock could throw mid-iteration; these are replaced whole under the lock.
    @Volatile private var linkSnapshot: List<String> = emptyList()
    @Volatile private var authedSnapshot: Set<String> = emptySet()

    /** One connection. [handshake] = an mvp link (id line + [LinkHandshake]); false = an Android-protocol link. */
    private class Conn(val socket: Socket, val out: ByteWriteChannel, val handshake: Boolean, val myNonce: String?) {
        val writeLock = Mutex() // serialize writes — a hub relays to one link from many read-loops at once
        @Volatile var authenticated = false   // the peer proved its id
        var answered = false                  // we sign at most one challenge per connection (reader coroutine only)
        var declined = false                  // the peer said it cannot sign (reader coroutine only)
        var heartbeat: Job? = null
    }

    /** A link that finished link-up. [pending] is a packet line read while deciding the peer was a legacy node. */
    private class Link(val peerId: String, val conn: Conn, val reader: FrameReader, val pending: String?)

    private class LinkAuthFailed(message: String) : Exception(message)

    override val links: List<String> get() = linkSnapshot

    /**
     * True iff [linkId] is live **and** its id was proven by the [LinkHandshake]. Handshake-less
     * (Android-protocol) links carry an id we assigned ourselves and are never authenticated.
     */
    fun isAuthenticated(linkId: String): Boolean = linkId in authedSnapshot

    override fun onReceive(handler: suspend (fromLink: String, packet: NetworkPacket) -> Unit) {
        this.handler = handler
    }

    /**
     * Accept inbound links (HUB / desktop). Returns the actually-bound port (pass 0 for an ephemeral one).
     * Bind `127.0.0.1` whenever the port is published as an onion: on `0.0.0.0` anyone on the network can
     * connect directly, read the node id from the id line and tie the operator's IP to the onion address.
     */
    suspend fun listen(host: String = "127.0.0.1", port: Int = 0): Int {
        val s = aSocket(selector).tcp().bind(host, port)
        server = s
        val bound = (s.localAddress as InetSocketAddress).port
        scope.launch {
            var consecutiveErrors = 0
            while (true) {
                val socket = try {
                    s.accept().also { consecutiveErrors = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A closed server socket means we're shutting down — exit. Otherwise the JVM selector can
                    // throw transient EINVAL ("Invalid argument") between accepts; tolerate a few in a row so a
                    // single hiccup doesn't permanently kill the listener (which would drop every later peer).
                    if (server == null) { Logger.info("TRANSPORT", "accept loop ended (server closed)"); break }
                    if (++consecutiveErrors > 50) { Logger.error("TRANSPORT", "accept loop giving up after $consecutiveErrors errors: $e"); break }
                    // Note: macOS throws EINVAL here for *hairpin* self-connections (a host dialing its own LAN
                    // IP) — a test-only artifact; genuine remote clients (the iOS leaf) accept cleanly.
                    Logger.warn("TRANSPORT", "accept error #$consecutiveErrors (continuing): $e")
                    continue
                }
                // Connection cap (NOSLOP_SEC_F09_V1): each connection holds a buffer and a coroutine, so an
                // unbounded listener is a memory/FD exhaustion target. Over the cap we close immediately.
                val admitted = lock.withLock { if (inbound >= limits.maxInboundLinks) false else { inbound++; true } }
                if (!admitted) {
                    Logger.warn("TRANSPORT", "inbound link refused: connection cap (${limits.maxInboundLinks}) reached")
                    runCatching { socket.close() }
                    continue
                }
                scope.launch {
                    try {
                        val link = establish(socket, socket.openReadChannel(), socket.openWriteChannel(autoFlush = true))
                        if (link != null) readLoop(link)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Logger.warn("TRANSPORT", "inbound link failed: $e")
                    } finally {
                        runCatching { socket.close() }
                        withContext(NonCancellable) { lock.withLock { inbound-- } }
                    }
                }
            }
        }
        return bound
    }

    /**
     * Dial an outbound link (leaf → HUB). Suspends until link-up completes and the link is registered. If
     * [proxy] is set, the connection is tunnelled through a SOCKS5 proxy — this is how a leaf reaches a
     * HUB's `.onion` via Tor.
     *
     * With [expectedPeerId] set, the peer's node id is **pinned**: a different id closes the socket and
     * throws [HubIdentityMismatch] (punch-list H2). With [handshake] false the peer is an Android node
     * (no id line, raw packet lines) and the link is tagged [peerId] but is never "authenticated".
     *
     * @throws HubIdentityMismatch the peer announced a different id than [expectedPeerId].
     * @throws LinkRefusedException link-up failed (no proof, stall, malformed id, id already linked).
     */
    suspend fun connect(
        host: String, port: Int, proxy: SocksProxy? = null,
        handshake: Boolean = true, peerId: String? = null, expectedPeerId: String? = null,
    ) {
        val (socket, input, output) = if (proxy == null) {
            val socket = aSocket(selector).tcp().connect(host, port)
            Triple(socket, socket.openReadChannel(), socket.openWriteChannel(autoFlush = true))
        } else {
            // socks5Connect opens the channels for its own handshake; reuse them (they open only once).
            socks5Connect(selector, proxy, host, port)
        }
        val link = establish(socket, input, output, handshake, peerId, expectedPeerId)
            ?: throw LinkRefusedException("link to $host:$port was not established (see the TRANSPORT log)")
        scope.launch { readLoop(link) }
    }

    /**
     * Bring a fresh connection up to a registered link: learn (and, per [requireLinkAuth], verify) the
     * peer's id and add it to [conns]. Returns null — with the socket closed — when the peer fails
     * authentication, stalls, or may not take the id. Throws only [HubIdentityMismatch] (and cancellation).
     */
    private suspend fun establish(
        socket: Socket, input: ByteReadChannel, output: ByteWriteChannel,
        handshake: Boolean = true, knownPeerId: String? = null, expectedPeerId: String? = null,
    ): Link? {
        val peer = socket.remoteAddress
        val link: Link = if (!handshake) {
            // Handshake-less (Android-protocol peer): no preamble, just NetworkPacket JSON lines. We already
            // know the peer's id (from its contact card), so use that as the link id. No heartbeat exists
            // on this protocol, hence no idle deadline.
            Link(knownPeerId ?: "peer-$peer", Conn(socket, output, handshake = false, myNonce = null),
                FrameReader(input, limits.maxFrameBytes, limits.frameTimeoutMs), pending = null)
        } else {
            // The cap stays tiny until the peer has proven itself: a stranger gets 512 bytes, not 4 MB.
            val reader = FrameReader(input, LinkHandshake.MAX_LINE_BYTES, limits.frameTimeoutMs)
            val conn = Conn(socket, output, handshake = true, myNonce = LinkHandshake.newNonce())
            val up = try {
                withTimeoutOrNull(limits.handshakeTimeoutMs) { linkUp(reader, conn, expectedPeerId) }
                    ?: run { Logger.warn("TRANSPORT", "link-up with $peer failed or timed out"); null }
            } catch (e: HubIdentityMismatch) {
                Logger.error("TRANSPORT", "REJECTED link from $peer: ${e.message}")
                runCatching { socket.close() }
                throw e
            } catch (e: CancellationException) {
                runCatching { socket.close() }
                throw e
            } catch (e: Throwable) {
                Logger.warn("TRANSPORT", "link-up error with $peer: $e")
                null
            } ?: run { runCatching { socket.close() }; return null }
            reader.maxFrameBytes = limits.maxFrameBytes
            if (conn.authenticated) reader.idleTimeoutMs = limits.idleTimeoutMs
            Link(up.peerId, conn, reader, up.pending)
        }
        if (!register(link.peerId, link.conn)) {
            Logger.warn("TRANSPORT", "REFUSED link from $peer: ${link.peerId.take(16)} already has a live link")
            runCatching { socket.close() }
            return null
        }
        Logger.info("TRANSPORT", "link up: ${link.peerId.take(16)} from $peer (${if (link.conn.authenticated) "authenticated" else "unauthenticated"})")
        if (handshake) link.conn.heartbeat = scope.launch {
            // Blank lines are skipped by every read loop (old and new); they exist only to reset the peer's
            // idle deadline.
            while (true) { delay(limits.heartbeatMs); writeLine(link.conn, "") }
        }
        return link
    }

    /**
     * The id exchange plus the [LinkHandshake]. Returns the peer's id, or null when the link must not come up. On return either the peer is authenticated, or [requireLinkAuth] is false and
     * the peer is a legacy node (or one that declined) — never an unproven peer on a strict transport.
     */
    private suspend fun linkUp(reader: FrameReader, conn: Conn, expectedPeerId: String?): Up? {
        val nonce = conn.myNonce
        if (nonce == null && requireLinkAuth) return null   // no randomness: we could authenticate nobody
        // One write, so a current peer receives id and challenge together (see LinkLimits.legacyDetectMs).
        val hello = if (nonce != null) "$nodeId\n${LinkHandshake.challengeLine(nonce)}\n" else "$nodeId\n"
        conn.writeLock.withLock { conn.out.writeStringUtf8(hello) }
        val peerId = reader.readFrame()?.trim() ?: return null
        // WHY hex-only: every mvp node id is 64 hex chars. Anything else is not a node, and on the bridge a
        // non-hex link id means "Android side" — a leaf must not be able to claim that by naming itself.
        if (!NodeId.isHexId(peerId) || peerId == nodeId) return null
        // Identity pinning (H2): the invite told us who should answer here. Checked before we sign anything.
        if (expectedPeerId != null && peerId != expectedPeerId) throw HubIdentityMismatch(expected = expectedPeerId, actual = peerId)

        if (!requireLinkAuth) {
            // A legacy peer sends packets (or nothing) after its id line, and they may be large.
            reader.maxFrameBytes = limits.maxFrameBytes
            val first = withTimeoutOrNull(limits.legacyDetectMs) { FirstLine(reader.readFrame()) }
                ?: return Up(peerId, pending = null)                                 // silent: legacy
            val line = first.line ?: return null                                     // closed
            if (!LinkHandshake.isControl(line)) return Up(peerId, pending = line)    // a packet: legacy
            handleControl(conn, peerId, line)
            if (nonce == null) return Up(peerId, pending = null)   // we sent no challenge, so no proof will come
        }
        while (!conn.authenticated) {
            if (conn.declined) return if (requireLinkAuth) null else Up(peerId, pending = null)
            val line = reader.readFrame() ?: return null
            // Anything that is not part of the handshake is dropped until the peer has proven itself.
            if (LinkHandshake.isControl(line)) handleControl(conn, peerId, line)
        }
        return Up(peerId, pending = null)
    }

    /** Result of [linkUp]. [pending] is a packet line consumed while deciding the peer was a legacy node. */
    private class Up(val peerId: String, val pending: String?)

    private class FirstLine(val line: String?)

    /**
     * Act on one [LinkHandshake] control line from [peerId]: answer its challenge (once), or check its proof.
     * Throws [LinkAuthFailed] for a bad proof or a malformed line; the caller then drops the connection.
     */
    private suspend fun handleControl(conn: Conn, peerId: String, line: String) {
        when (val c = LinkHandshake.parse(line)) {
            is LinkHandshake.Control.Challenge -> {
                // WHY once: each answer is a signature by our identity key over a peer-chosen nonce.
                if (conn.answered) return
                conn.answered = true
                val proof = LinkHandshake.prove(linkSigner, c.nonce, nodeId, peerId)
                writeLine(conn, proof?.let { LinkHandshake.proofLine(it) } ?: LinkHandshake.DECLINE_LINE)
            }
            is LinkHandshake.Control.Proof -> {
                if (conn.authenticated) return
                val nonce = conn.myNonce ?: throw LinkAuthFailed("proof without a challenge")
                if (!LinkHandshake.verifyProof(c.signatureB64, nonce, nodeId, peerId)) throw LinkAuthFailed("bad link proof for ${peerId.take(16)}")
                conn.authenticated = true
            }
            LinkHandshake.Control.Decline -> conn.declined = true
            LinkHandshake.Control.Malformed -> throw LinkAuthFailed("malformed link control line")
        }
    }

    /**
     * Add [conn] under [peerId]. NOSLOP_SEC_F08_V1: the old behaviour was last-writer-wins, so any second
     * connection announcing an id evicted the first. Now only a newcomer that **proved** the id replaces an
     * existing link (it is the same key holder reconnecting, e.g. after a network change); an unproven one
     * waits briefly for the old link to finish closing and is otherwise refused.
     */
    private suspend fun register(peerId: String, conn: Conn): Boolean {
        var waited = 0L
        while (true) {
            var evicted: Conn? = null
            val ok = lock.withLock {
                val old = conns[peerId]
                if (old == null || conn.authenticated) {
                    evicted = old
                    conns[peerId] = conn
                    publish()
                    true
                } else false
            }
            evicted?.let { it.heartbeat?.cancel(); runCatching { it.socket.close() } }
            if (ok) return true
            if (waited >= limits.duplicateGraceMs) return false
            delay(DUPLICATE_POLL_MS); waited += DUPLICATE_POLL_MS
        }
    }

    /** Refresh the lock-free views. Call with [lock] held. */
    private fun publish() {
        linkSnapshot = conns.keys.toList()
        authedSnapshot = conns.filterValues { it.authenticated }.keys.toSet()
    }

    /** Pump packets from one link into the handler until the link ends; then unregister and close it. */
    private suspend fun readLoop(link: Link) {
        val peerId = link.peerId
        val conn = link.conn
        try {
            var line = link.pending ?: link.reader.readFrame()
            while (line != null) {
                when {
                    line.isBlank() -> Unit                          // heartbeat / stray newline
                    conn.handshake && LinkHandshake.isControl(line) -> {
                        // Reached only on a transport that tolerates legacy peers, when a current peer's
                        // challenge arrived after the detection window: finish the handshake late.
                        val was = conn.authenticated
                        handleControl(conn, peerId, line)
                        if (!was && conn.authenticated) {
                            link.reader.idleTimeoutMs = limits.idleTimeoutMs
                            lock.withLock { publish() }
                        }
                    }
                    else -> dispatch(peerId, line)
                }
                line = link.reader.readFrame()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Oversize frame, stalled frame, idle deadline, bad proof or a socket error: this link ends,
            // nothing else does.
            Logger.warn("TRANSPORT", "link ${peerId.take(16)} closed: $e")
        } finally {
            conn.heartbeat?.cancel()
            withContext(NonCancellable) { lock.withLock { if (conns[peerId] === conn) { conns.remove(peerId); publish() } } }
            runCatching { conn.socket.close() }
        }
    }

    private suspend fun dispatch(peerId: String, line: String) {
        val packet = runCatching { NetworkPacket.fromJson(line) }.getOrNull() ?: return
        try {
            handler?.invoke(peerId, packet)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // NOSLOP_SEC_F09_V1: a packet that makes the handler throw (bad base64 in a key, a store error,
            // …) costs that packet only. Before, it closed the link and, relayed by the hub, did so on
            // every leaf at once.
            Logger.warn("TRANSPORT", "dropped ${packet.type} from ${peerId.take(16)}: handler threw $e")
        }
    }

    override suspend fun send(toLink: String, packet: NetworkPacket) {
        val conn = lock.withLock { conns[toLink] } ?: return
        writeLine(conn, packet.toJson())
    }

    /**
     * Write one line to [conn]. Never throws (except cancellation): a failed or stalled write closes that
     * link, whose read loop then cleans it up. WHY the deadline: a hub relays from inside another link's
     * read loop, so a peer that stops reading would otherwise stall relaying for everyone.
     */
    private suspend fun writeLine(conn: Conn, line: String) {
        val ok = try {
            withTimeoutOrNull(limits.writeTimeoutMs) {
                conn.writeLock.withLock { conn.out.writeStringUtf8(line + "\n") }
                true
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }
        if (!ok) runCatching { conn.socket.close() }
    }

    /** Drop all open links but keep the transport reusable for a fresh [connect] — unlike [close], which
     *  tears down the selector. For a user-initiated disconnect. */
    suspend fun disconnectLinks() {
        // Unregister here rather than waiting for the read loops, so an immediate reconnect to the same hub
        // is not refused as "already linked" by our own stale entry.
        val dropped = lock.withLock { conns.values.toList().also { conns.clear(); publish() } }
        dropped.forEach { it.heartbeat?.cancel(); runCatching { it.socket.close() } }
    }

    fun close() {
        val s = server
        server = null // signals the accept loop to exit instead of treating the close() as a transient error
        runCatching { s?.close() }
        runCatching { conns.values.toList().forEach { c -> runCatching { c.socket.close() } } }
        runCatching { selector.close() }
    }

    private companion object {
        const val DUPLICATE_POLL_MS = 100L
    }
}
