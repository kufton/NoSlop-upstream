package com.noslop.mvp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * The **Android-interop bridge**: a hub that is bilingual. iOS leaves dial its onion the normal way (nodeId
 * handshake), while it dials an existing **Android** node's onion the Android way (handshake-less, raw
 * NetworkPacket JSON lines, [Constants.MESH_PORT] = 9999). It then relays packets between the two sides,
 * re-encoding routing ids at the boundary (our hex ↔ Android base64 — the same X.509 DER bytes, see [NodeId]).
 *
 * Both sides live on one [SocketTransport]; a link is "Android" iff its id is base64 ([NodeId.isAndroidId]).
 * Leaf links are authenticated by the [LinkHandshake] (ADR-012; `NOSLOP_ALLOW_LEGACY_LINKS=1` also accepts
 * leaves built before it); Android links are ones the bridge itself dialed from its [DialRegistry]. The
 * trust rules live in `BridgeRouting.kt`.
 * We **do not re-stamp `senderId`** when relaying — Android decrypts DMs by looking up the *original* sender
 * in its contacts, so the sender id (just re-encoded) must survive the hop. Dedup via [MeshFirewall].
 *
 * Run (dial Gabor's node):
 *   ./gradlew :composeApp:runBridge --args="9876 <peerOnion>.onion <peerBase64Id> [9999]"
 */
fun main(args: Array<String>) = runBlocking {
    val port = args.getOrNull(0)?.toIntOrNull() ?: 9876
    // Optional seed peer (port [onion] [base64Id]); peers are otherwise learned dynamically via DIAL_PEER.
    val seedOnion = args.getOrNull(1)
    val seedId = args.getOrNull(2)
    val androidPort = args.getOrNull(3)?.toIntOrNull() ?: 9999

    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val identity = loadIdentity(HandleStore.load())
    val nodeId = identity.publicKeyHex
    val firewall = MeshFirewall(now = { nowMillis() })
    val allowLegacy = allowLegacyLinks()
    val transport = SocketTransport(nodeId, scope, Dispatchers.IO, requireLinkAuth = !allowLegacy)
    if (allowLegacy) println("[bridge] WARNING: NOSLOP_ALLOW_LEGACY_LINKS is set — leaves that do not prove their id are accepted and trusted.")
    // A leaf link whose word we take: its id was proven, or the operator opted back into the old behaviour.
    fun trustedLeaf(link: String) = !NodeId.isAndroidId(link) && (allowLegacy || transport.isAuthenticated(link))

    // Android peers to keep linked: base64 peerId -> how to dial. Learned from leaves' DIAL_PEER control
    // packets (or seeded from args). The retry loop maintains a link to each.
    // NOSLOP_SEC_F08_V1: entries are validated, capped and never overwritten — see DialRegistry.
    val registry = DialRegistry()
    val peers = registry.peers
    if (seedOnion != null && seedId != null && !registry.seed(DialPayload(seedOnion, seedId, androidPort))) {
        failClosed("seed peer is not a valid <56 base32 chars>.onion + Android base64 id + port")
    }

    // Media cache/host (#6b): pulls leaf-published media, serves + recovers it for Android peers.
    // socksPort resolves lazily — Tor isn't started yet at this point.
    var torSocksPort = 0
    val mediaCache = BridgeMediaCache(scope, nodeId, transport, peers, socksPort = { torSocksPort })

    // Backlog (store-and-forward): packets for a leaf that's offline are queued by target id and flushed when
    // it reconnects — so a DM sent while the phone is offline isn't lost. Bounded (see BridgeBacklog).
    val backlog = BridgeBacklog()

    // Android peer -> leaves. A directed packet (a DM or its ACK) goes to its target leaf only, or into the
    // backlog when that leaf is offline; everything else is gossip for every leaf, and a targeted non-DM
    // (a handshake) is also held for an offline target as before. (NOSLOP_SEC_F08_V1: no more DM flooding.)
    suspend fun relayToLeaves(out: NetworkPacket, label: String) {
        val leaves = transport.links.filter { !NodeId.isAndroidId(it) }
        val to = leafRecipients(out, leaves)
        to.forEach { transport.send(it, out) }
        val target = out.targetUserId
        if (target != null && leaves.none { sameNode(it, target) }) {
            val held = backlog.hold(NodeId.toHex(target), out)
            println("[bridge] $label ${out.type} ${(out.id ?: "?").take(8)}… → ${if (held) "queued" else "dropped"} (${target.take(8)}… offline)")
        } else {
            println("[bridge] $label ${out.type} ${(out.id ?: "?").take(8)}… → ${to.size} leaf(s)")
        }
    }

    // Leaf -> one Android peer, for a directed packet: over its live link, else by dialing it if a leaf
    // registered it (DIAL_PEER). Only for a peer the bridge knows; see the caller for the unknown case.
    suspend fun deliverToAndroid(dial: DialPayload, out: NetworkPacket) {
        if (dial.peerId !in transport.links) runCatching {
            transport.connect(dial.onion, dial.port, SocksProxy("127.0.0.1", torSocksPort), handshake = false, peerId = dial.peerId)
        }
        transport.send(dial.peerId, out)
    }

    // The relay: translate ids for the destination side and forward to the OTHER side's links.
    transport.onReceive { fromLink, packet ->
        // Control packet from a leaf: learn an Android peer to dial. Never relayed onward.
        packet.getDialPayload()?.let { dial ->
            // NOSLOP_SEC_F08_V1: only a leaf that proved its id may add a peer. Android-side links are
            // handshake-less, so they are never trusted leaves by construction.
            when (val result = registry.offer(dial, trustedLeaf(fromLink))) {
                DialResult.ACCEPTED -> println("[bridge] learned peer ${dial.peerId.take(8)}… @ ${dial.onion}:${dial.port}")
                DialResult.DUPLICATE -> Unit   // every reconnect re-announces contacts; first entry stands
                else -> println("[bridge] DIAL_PEER from ${fromLink.take(8)}… refused: $result")
            }
            return@onReceive
        }
        // Upstream round E2: Android signs an envelope on every packet. Check it before anything relays it to
        // the leaves (which hold no Android keys to check it themselves). Leaf packets carry their own.
        if (NodeId.isAndroidId(fromLink) && !acceptEnvelope(packet, "peer link")) return@onReceive
        if (!firewall.admit(packet)) return@onReceive          // TTL / dedup / rate-limit
        // Media cache interception (#6b) — BEFORE relaying:
        //  · chunks answering our own pull are consumed, not relayed;
        //  · requests/recovery for cached media are served here (the owning leaf may be offline);
        //  · a leaf POST with media kicks off the pull (and still relays below).
        if (mediaCache.consumeChunk(packet)) return@onReceive
        packet.getMediaRequestPayload()?.let { req ->
            if (mediaCache.serve(req, packet.senderId, fromLink)) return@onReceive
        }
        packet.getMediaRelayRequestPayload()?.let { rr ->
            mediaCache.answerRelay(rr, packet.senderId, fromLink)   // answer if cached; still relay onward
        }
        if (packet.type == "POST" && !NodeId.isAndroidId(fromLink)) mediaCache.onLeafPost(packet)
        val next = (packet.hops ?: 6) - 1
        if (next <= 0) return@onReceive
        if (NodeId.isAndroidId(fromLink)) {                    // Android peer → iOS leaves
            relayToLeaves(packet.copy(hops = next).idsToHex(), "android→ios")
        } else {                                               // iOS leaf → Android peers
            val out = packet.copy(hops = next).idsToAndroid()
            // A DM for a peer the bridge can reach itself goes to that peer only. WHY the rest still fans
            // out: the Android side is a gossip mesh, so a recipient the bridge has no address for may be
            // reachable through one of the peers it is linked to (every such link was dialed by the bridge
            // from a validated DIAL_PEER, never opened by a stranger).
            val dial = directedTarget(out)?.let { peers[it] }
            if (dial != null) {
                // Dialing through Tor can take a while; don't hold this leaf's read loop for it.
                scope.launch { runCatching { deliverToAndroid(dial, out) } }
                println("[bridge] ios→android ${packet.type} ${(packet.id ?: "?").take(8)}… → ${dial.peerId.take(8)}… only")
            } else {
                val androidLinks = transport.links.filter { NodeId.isAndroidId(it) }
                androidLinks.forEach { transport.send(it, out) }
                println("[bridge] ios→android ${packet.type} ${(packet.id ?: "?").take(8)}… → ${androidLinks.size} peer(s)")
            }
        }
    }

    // NOSLOP_SEC_F08_V1: the bridge is always published as an onion, so it binds loopback only. On 0.0.0.0
    // anyone on the network could connect straight to the port, read the node id from the id line and tie
    // the operator's IP address to the onion address in the invite.
    val bound = transport.listen("127.0.0.1", port)
    println("NoSlop BRIDGE up — node ${nodeId.take(16)}… listening on 127.0.0.1:$bound (reachable via the onion only)")

    println("[tor] launching tor + bootstrapping (first run ~30–60s)…")
    // Fail closed: without Tor there is no onion and no way to reach Android peers; never carry on in clear.
    val tor = runCatching { TorProcess().start() }
        .getOrElse { failClosed("Tor did not start (${it.message}). The bridge only runs over Tor.") }
    torSocksPort = tor.socksPort   // media-cache replies can now dial peers through Tor
    // Persist the onion key so the bridge keeps the SAME address across restarts (no more re-scanning).
    val keyFile = java.io.File(System.getenv("NOSLOP_HOME") ?: java.io.File(System.getProperty("user.home"), ".noslop-hub").path, "bridge-onion-key")
    val savedKey = if (keyFile.exists()) keyFile.readText().trim().ifBlank { null } else null
    val result = runCatching {
        TorControl.addOnion(
            controlPort = tor.controlPort, password = tor.controlPassword, virtualPort = bound, targetPort = bound,
            privateKey = savedKey, extraVirtualPort = androidPort,   // also serve Android's port (9999) for inbound replies
        )
    }.getOrElse { failClosed("could not publish the bridge onion (${it.message}).") }
    val onion = result.address
    if (savedKey == null) result.privateKey?.let { keyFile.parentFile?.mkdirs(); keyFile.writeText(it); println("[bridge] saved onion key — address is now stable across restarts") }
    val invite = MeshInvite(host = onion, port = bound, tor = true, nodeId = nodeId)
    println("\nScan this on the iPhone to join the bridge:\n")
    println(QrConsole.render(invite.toUri()))
    println(invite.toUri() + "\n")

    // Inbound from Android peers: they dial our onion on MESH_PORT (9999) to deliver USER_HANDSHAKE / DM
    // replies (Android's connectionless per-send model — write a packet, close). Accept handshake-less, read
    // packets, translate ids to our hex form, and relay to the iOS leaves. We don't reply on these sockets
    // (Android sends to us by dialing back), so they aren't registered as sendable links.
    scope.launch {
        val server = java.net.ServerSocket()
        server.bind(java.net.InetSocketAddress("127.0.0.1", androidPort))
        println("[bridge] inbound Android listener on 127.0.0.1:$androidPort (onion :$androidPort)")
        // NOSLOP_SEC_F09_V1: this listener is reachable by anyone who knows the onion. Each connection used
        // to get an unbounded readLine() and a blocking thread for as long as it liked. Now: a cap on
        // concurrent connections, the app's 45 s read timeout, and the 4 MB frame cap.
        val slots = java.util.concurrent.Semaphore(MAX_ANDROID_INBOUND)
        while (true) {
            val sock = runCatching { server.accept() }.getOrNull() ?: break
            if (!slots.tryAcquire()) { runCatching { sock.close() }; continue }
            scope.launch {
                try {
                    sock.soTimeout = ANDROID_READ_TIMEOUT_MS
                    val input = java.io.BufferedInputStream(sock.getInputStream())
                    while (true) {
                        val line = readBoundedLine(input, ANDROID_MAX_FRAME_BYTES) ?: break
                        if (line.isBlank()) continue
                        val pkt = runCatching { NetworkPacket.fromJson(line) }.getOrNull() ?: continue
                        // One bad packet costs that packet, not the connection.
                        runCatching {
                            if (!acceptEnvelope(pkt, "inbound")) return@runCatching
                            if (!firewall.admit(pkt)) return@runCatching
                            // Media cache (#6b): peers dial us here because leaf posts advertise OUR onion as
                            // origin_node — serve cached media / recovery directly instead of forwarding.
                            val mediaReq = pkt.getMediaRequestPayload()
                            if (mediaReq != null && mediaCache.serve(mediaReq, pkt.senderId, fromLink = null)) return@runCatching
                            pkt.getMediaRelayRequestPayload()?.let { rr ->
                                mediaCache.answerRelay(rr, pkt.senderId, fromLink = null)
                            }
                            relayToLeaves(pkt.idsToHex(), "inbound android→ios")
                        }.onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            println("[bridge] inbound ${pkt.type} dropped: $it")
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("[bridge] inbound Android connection closed: ${e.message}")   // timeout / oversize / reset
                } finally {
                    runCatching { sock.close() }
                    slots.release()
                }
            }
        }
    }

    // Flush the backlog to a leaf as soon as it (re)connects. NOSLOP_SEC_F08_V1: only to a link whose id was
    // proven in the link handshake — the queue used to go to whoever announced the target's id.
    scope.launch {
        while (true) {
            delay(2500)
            for (leaf in transport.links.filter { trustedLeaf(it) }) {
                val held = backlog.drain(leaf)
                held.forEach { transport.send(leaf, it) }
                if (held.isNotEmpty()) println("[bridge] flushed ${held.size} queued message(s) to ${leaf.take(8)}…")
            }
        }
    }

    // Keep a link to every known Android peer up: (re)dial handshake-less through our Tor SOCKS whenever a
    // peer isn't currently linked — so peers learned from the phone connect automatically (and reconnect).
    scope.launch {
        while (true) {
            for (dial in peers.values) {
                if (transport.links.none { it == dial.peerId }) {
                    runCatching {
                        transport.connect(dial.onion, dial.port, SocksProxy("127.0.0.1", tor.socksPort), handshake = false, peerId = dial.peerId)
                        println("[bridge] linked to peer ${dial.peerId.take(8)}… ✓ — posts + DMs relay both ways")
                    }.onFailure { println("[bridge] peer ${dial.peerId.take(8)}… unreachable (${it.message}); retry in 20s") }
                }
            }
            delay(20_000)
        }
    }

    while (true) {
        delay(60_000)
        println("[bridge] alive — leaves+peers=${transport.links.size}, known peers=${peers.size}")
    }
}

private const val MAX_ANDROID_INBOUND = 32
private const val ANDROID_READ_TIMEOUT_MS = 45_000            // = the app's MeshTransport read timeout
private const val ANDROID_MAX_FRAME_BYTES = 4 * 1024 * 1024   // = the app's MeshTransport.MAX_PACKET_CHARS

/** Print [message] to stderr and exit non-zero. For conditions where carrying on would be less private. */
internal fun failClosed(message: String): Nothing {
    System.err.println("FATAL: $message")
    kotlin.system.exitProcess(1)
}

/**
 * Operator opt-out of link authentication (`NOSLOP_ALLOW_LEGACY_LINKS=1`): also accept leaves built before
 * the [LinkHandshake], which cannot prove their id. Off by default; meant only for a migration window.
 */
internal fun allowLegacyLinks(): Boolean = System.getenv("NOSLOP_ALLOW_LEGACY_LINKS").let { it == "1" || it.equals("true", ignoreCase = true) }

/** Envelope check for packets from Android peers (upstream `MeshTransport.acceptEnvelope`). */
private fun acceptEnvelope(packet: NetworkPacket, from: String): Boolean {
    val verdict = Envelope.verify(packet)
    if (verdict == Envelope.Verdict.VALID) return true
    println("[bridge] dropped ${packet.type} ${(packet.id ?: "?").take(8)}… from ${packet.senderId.take(8)}… ($from): envelope $verdict")
    return false
}
