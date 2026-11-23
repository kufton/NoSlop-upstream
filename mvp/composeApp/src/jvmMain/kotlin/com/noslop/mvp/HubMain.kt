package com.noslop.mvp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * The NoSlop desktop **HUB** (ADR-002): an always-on node that accepts inbound links from leaves (iOS, which
 * can't host its own inbound listener) and relays gossip between them. It is just a [MeshNode] over a
 * [SocketTransport] in listen mode + a [MeshStore]-backed [MeshSink] — every piece is the shared, tested core.
 *
 * Run:  ./gradlew :composeApp:runHub            (defaults to port 9999)
 *       ./gradlew :composeApp:runHub --args="8080"
 *
 * Leaves must prove their node id with the [LinkHandshake] (ADR-012); set `NOSLOP_ALLOW_LEGACY_LINKS=1` to
 * also accept leaves built before it (unauthenticated, as before). With a second argument the hub publishes
 * an onion, binds loopback only and exits if Tor fails; without one it is a plain-TCP LAN hub on all
 * interfaces.
 */
fun main(args: Array<String>) = runBlocking {
    val port = args.getOrNull(0)?.toIntOrNull() ?: 9999
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val identity = loadIdentity(HandleStore.load())
    val nodeId = identity.publicKeyHex
    val store = MeshStore(DbDriverFactory.create())
    // Selector on Dispatchers.IO: the hub's accept loop + per-link read loops are blocking-ish and would
    // starve the CPU-bound Dispatchers.Default pool (the cause of the accept loop dying after the 1st link).
    val allowLegacy = allowLegacyLinks()
    val transport = SocketTransport(nodeId, scope, Dispatchers.IO, requireLinkAuth = !allowLegacy)
    if (allowLegacy) println("[hub] WARNING: NOSLOP_ALLOW_LEGACY_LINKS is set — leaves that do not prove their id are accepted.")

    val sink = object : MeshSink {
        override suspend fun onPost(packet: NetworkPacket, post: PostPayload) {
            store.savePost(post.toMeshPost())
            println("[hub] post ${post.id} by ${post.authorName}: ${post.content}")
        }
        override suspend fun onMessage(packet: NetworkPacket, dm: EncryptedPayload) {
            // The HUB relays DMs but only ever sees ciphertext — it cannot read them (see DmCrypto).
            println("[hub] relayed DM ${dm.id} → ${packet.targetUserId ?: "?"} (ciphertext only)")
        }
    }

    MeshNode(nodeId, transport, sink, MeshFirewall(now = { nowMillis() }))
    // NOSLOP_SEC_F08_V1: decide Tor mode BEFORE binding. With an onion published the hub binds loopback
    // only — on 0.0.0.0 anyone could connect to the port directly, read the node id from the id line and
    // match the operator's IP address to the onion in the invite.
    val torArg = args.getOrNull(1)
    val bindHost = if (torArg != null) "127.0.0.1" else "0.0.0.0"
    val bound = transport.listen(bindHost, port)
    println("NoSlop HUB up — node ${nodeId.take(16)}… listening on $bindHost:$bound")

    // Tor (ADR-009): arg 2 controls the onion.
    //   "tor"                 → launch the bundled tor, bootstrap, publish an onion (NOSLOP_TOR_BINARY overrides the binary)
    //   "<controlPort>[:pwd]" → use an already-running tor's control port
    //   (absent)              → plain TCP only
    //   ./gradlew :composeApp:runHub --args="9876 tor"
    // In either Tor mode a failure is fatal (fail closed): the operator asked for an onion-only hub, so
    // quietly continuing as a plain-TCP hub with a LAN invite would be a privacy downgrade.
    var tor: TorProcess? = null
    var invite = MeshInvite(host = lanIp(), port = bound, tor = false, nodeId = nodeId) // default: plain-TCP / LAN
    when {
        torArg == "tor" -> runCatching {
            println("[tor] launching bundled tor + bootstrapping (first run can take ~30–60s)…")
            tor = TorProcess().start()
            val onion = TorControl.addOnion(
                controlPort = tor!!.controlPort, password = tor!!.controlPassword, virtualPort = bound, targetPort = bound,
            ).address
            invite = MeshInvite(host = onion, port = bound, tor = true, nodeId = nodeId)
            println("Onion published — leaves dial $onion:$bound via Tor SOCKS (this hub's SOCKS: 127.0.0.1:${tor!!.socksPort}).")
        }.onFailure { failClosed("Tor mode was requested but the bundled tor / onion failed (${it.message}). Not falling back to plain TCP.") }

        torArg != null -> runCatching {
            val onion = TorControl.addOnion(
                controlPort = torArg.substringBefore(':').toIntOrNull() ?: 9051,
                password = torArg.substringAfter(':', ""), virtualPort = bound, targetPort = bound,
            ).address
            invite = MeshInvite(host = onion, port = bound, tor = true, nodeId = nodeId)
            println("Onion published: leaves dial $onion:$bound via Tor SOCKS (ADR-002).")
        }.onFailure { failClosed("Tor mode was requested but onion registration failed (${it.message}). Not falling back to plain TCP.") }

        else -> println("Leaves dial in with SocketTransport.connect(<this-host>, $bound). Ctrl+C to stop.")
    }

    // Show the pairing QR — scan it with the NoSlop app to auto-configure + connect (no typing).
    println("\nScan this with the NoSlop app to connect:\n")
    println(QrConsole.render(invite.toUri()))
    println(invite.toUri() + "\n")

    while (true) {
        delay(60_000)
        println("[hub] heartbeat — links=${transport.links.size} storedPosts=${store.postCount()}")
    }
}

/** Best-guess LAN IPv4 for the same-WiFi (plain-TCP) pairing QR; falls back to localhost. */
private fun lanIp(): String = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .sortedBy { if (it.name.startsWith("en")) 0 else 1 } // prefer physical Wi-Fi/Ethernet over VM/bridge ifaces
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
        ?.hostAddress
}.getOrNull() ?: "127.0.0.1"
