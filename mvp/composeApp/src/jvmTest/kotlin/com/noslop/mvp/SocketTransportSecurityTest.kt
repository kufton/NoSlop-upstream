package com.noslop.mvp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [SocketTransport] over real loopback TCP, for the security findings F-08 (link authentication, who may
 * take over an id) and F-09 (a bad packet or frame costs at most its own link; caps and deadlines), plus
 * the compatibility promise of ADR-012: a node built before the link handshake still links to a transport
 * that tolerates it, and never to one that requires proof.
 *
 * "Legacy" peers are played by raw `java.net` sockets that speak the pre-handshake protocol by hand:
 * one id line, then packet lines.
 */
class SocketTransportSecurityTest {
    // A plain Job (not a SupervisorJob) on purpose: like Compose's scope on phones, it would be cancelled
    // by any failure escaping the transport — the tests assert it stays active.
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val opened = mutableListOf<SocketTransport>()
    private val sockets = mutableListOf<java.io.Closeable>()

    // Short deadlines so refusals show up quickly; generous enough for a loaded CI box.
    private val fast = LinkLimits(handshakeTimeoutMs = 1_500, legacyDetectMs = 400, duplicateGraceMs = 300)

    private fun transport(
        keys: TestNodeKeys, limits: LinkLimits = fast, requireAuth: Boolean = true,
        signer: (String) -> String? = keys.signer, id: String = keys.nodeId,
    ) = SocketTransport(id, scope, Dispatchers.IO, signer, limits, requireAuth).also { opened += it }

    @AfterTest fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        opened.forEach { it.close() }
        scope.cancel()
    }

    private suspend fun until(what: String, cond: () -> Boolean) =
        try { withTimeout(5_000) { while (!cond()) delay(20) } } catch (e: Exception) { error("timed out waiting for: $what") }

    private fun post(id: String) = postPacket("s", PostPayload(id = id, authorId = "a", authorName = "a", authorPublicKey = "a", content = id, timestamp = 0))

    /** A pre-handshake node dialing [port]: sends its id line (and optional packets), exposes what it reads. */
    private inner class LegacyPeer(port: Int, id: String, vararg lines: String) {
        val socket = Socket("127.0.0.1", port).also { sockets += it; it.soTimeout = 5_000 }
        val reader: BufferedReader = socket.getInputStream().bufferedReader()
        init { send(id); lines.forEach { send(it) } }
        fun send(line: String) { socket.getOutputStream().apply { write((line + "\n").toByteArray()); flush() } }
        /** True once the far end has closed this socket (EOF or reset), false if it is still open after the timeout. */
        fun closedByPeer(): Boolean = runCatching {
            while (true) { if (reader.read() == -1) return@runCatching true }
            @Suppress("UNREACHABLE_CODE") false
        }.getOrElse { it !is java.net.SocketTimeoutException }
    }

    // ── F-08: link authentication ───────────────────────────────────────────────────────────────────────

    @Test fun handshake_authenticatesBothEnds_andPacketsFlow() = runBlocking {
        val hubKeys = TestNodeKeys(); val leafKeys = TestNodeKeys()
        val hub = transport(hubKeys); val leaf = transport(leafKeys)
        val got = CopyOnWriteArrayList<Pair<String, String?>>()
        hub.onReceive { from, p -> got += from to p.id }
        val port = hub.listen("127.0.0.1", 0)

        leaf.connect("127.0.0.1", port, expectedPeerId = hubKeys.nodeId)
        assertEquals(listOf(hubKeys.nodeId), leaf.links, "connect() returns with the link up")
        until("hub registers the leaf") { hub.links == listOf(leafKeys.nodeId) }
        assertTrue(hub.isAuthenticated(leafKeys.nodeId) && leaf.isAuthenticated(hubKeys.nodeId))

        leaf.send(hubKeys.nodeId, post("p1"))
        until("packet arrives tagged with the proven id") { got.contains(leafKeys.nodeId to "p1") }
    }

    @Test fun aLeafThatToleratesLegacyHubs_stillAuthenticatesACurrentHub() = runBlocking {
        // The MeshClient configuration: requireLinkAuth = false on the leaf, true on the hub.
        val hubKeys = TestNodeKeys(); val leafKeys = TestNodeKeys()
        val hub = transport(hubKeys); val leaf = transport(leafKeys, requireAuth = false)
        val port = hub.listen("127.0.0.1", 0)
        leaf.connect("127.0.0.1", port)
        until("hub registers the leaf") { hub.isAuthenticated(leafKeys.nodeId) }
        assertTrue(leaf.isAuthenticated(hubKeys.nodeId), "both ends speak the handshake, so both are proven")
    }

    @Test fun claimingAnIdWithoutItsKey_isRefused() = runBlocking {
        val hubKeys = TestNodeKeys(); val victim = TestNodeKeys(); val attacker = TestNodeKeys()
        val hub = transport(hubKeys)
        val port = hub.listen("127.0.0.1", 0)
        // Announces the victim's node id but can only sign with its own key.
        val impostor = transport(attacker, id = victim.nodeId)
        // The impostor's own end may come up for a moment (the hub did prove itself to it); what matters
        // is that the hub never registers the id and closes the connection.
        runCatching { impostor.connect("127.0.0.1", port) }
        until("the hub hangs up on the impostor") { impostor.links.isEmpty() }
        assertTrue(hub.links.isEmpty(), "the hub must not register an unproven id")
        assertFalse(hub.isAuthenticated(victim.nodeId))
    }

    @Test fun aNodeThatCannotSign_getsNoLinkOnAStrictHub() = runBlocking {
        val hub = transport(TestNodeKeys())
        val port = hub.listen("127.0.0.1", 0)
        val mute = transport(TestNodeKeys(), signer = { null })
        runCatching { mute.connect("127.0.0.1", port) }
        until("the hub hangs up") { mute.links.isEmpty() }
        assertTrue(hub.links.isEmpty())
    }

    @Test fun legacyLeaf_isRefusedByAStrictHub_andReceivesNothing() = runBlocking {
        val hubKeys = TestNodeKeys(); val victim = TestNodeKeys(); val other = TestNodeKeys()
        val hub = transport(hubKeys); val got = CopyOnWriteArrayList<String?>()
        hub.onReceive { _, p -> got += p.id }
        val port = hub.listen("127.0.0.1", 0)
        val honest = transport(other).also { it.connect("127.0.0.1", port) }
        until("honest leaf linked") { hub.links.size == 1 }

        // The pre-fix attack: announce a victim's id as the first line, then talk.
        val legacy = LegacyPeer(port, victim.nodeId, post("evil").toJson())
        assertEquals(hubKeys.nodeId, legacy.reader.readLine(), "the first line is still the bare node id (wire-compatible)")
        assertTrue(LinkHandshake.isControl(legacy.reader.readLine()), "followed by the challenge an old node skips")
        assertTrue(legacy.closedByPeer(), "no proof within the deadline: closed")
        assertEquals(listOf(other.nodeId), hub.links, "the claimed id was never registered")
        assertFalse(got.contains("evil"), "and nothing it sent was processed")
        assertTrue(honest.links.isNotEmpty())
    }

    @Test fun legacyLeaf_stillLinksToAHubThatAllowsLegacy_unauthenticated() = runBlocking {
        val hubKeys = TestNodeKeys(); val leafId = TestNodeKeys().nodeId
        val hub = transport(hubKeys, requireAuth = false); val got = CopyOnWriteArrayList<Pair<String, String?>>()
        hub.onReceive { from, p -> got += from to p.id }
        val port = hub.listen("127.0.0.1", 0)

        val legacy = LegacyPeer(port, leafId, post("first").toJson())   // id + a packet straight away, as old leaves do
        until("legacy leaf linked") { hub.links == listOf(leafId) }
        assertFalse(hub.isAuthenticated(leafId), "linked, but its id is only a claim")
        until("the packet sent right behind the id line is not lost") { got.contains(leafId to "first") }
        legacy.send(post("second").toJson())
        until("later packets flow") { got.contains(leafId to "second") }

        hub.send(leafId, post("down"))
        assertEquals(hubKeys.nodeId, legacy.reader.readLine())
        val rest = generateSequence { legacy.reader.readLine() }.first { it.isNotBlank() && !LinkHandshake.isControl(it) }
        assertEquals("down", NetworkPacket.fromJson(rest).id, "everything else on the wire is ordinary packet JSON")
    }

    @Test fun currentLeaf_linksToALegacyHub_whenItToleratesThem() = runBlocking {
        val hubId = TestNodeKeys().nodeId
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).also { sockets += it }
        val seen = CopyOnWriteArrayList<String>()
        val hubThread = Thread {
            runCatching {
                server.accept().use { s ->
                    s.getOutputStream().apply { write("$hubId\n".toByteArray()); flush() }     // an old hub: id line only
                    s.getInputStream().bufferedReader().forEachLine { seen += it }
                }
            }
        }.apply { isDaemon = true; start() }

        val leafKeys = TestNodeKeys()
        val leaf = transport(leafKeys, requireAuth = false)
        leaf.connect("127.0.0.1", server.localPort, expectedPeerId = hubId)
        assertEquals(listOf(hubId), leaf.links)
        assertFalse(leaf.isAuthenticated(hubId))
        leaf.send(hubId, post("up"))
        until("the old hub reads the packet") { seen.any { runCatching { NetworkPacket.fromJson(it).id }.getOrNull() == "up" } }
        assertEquals(leafKeys.nodeId, seen.first(), "an old hub takes line 1 as our id, exactly as before")
        // What an old hub does with the rest: parse as packet JSON, skip failures. Only "up" survives that.
        assertEquals(listOf("up"), seen.drop(1).filter { it.isNotBlank() }.mapNotNull { runCatching { NetworkPacket.fromJson(it).id }.getOrNull() })
        hubThread.interrupt()
    }

    @Test fun currentLeaf_refusesALegacyHub_whenItRequiresProof() = runBlocking {
        val hubId = TestNodeKeys().nodeId
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).also { sockets += it }
        Thread {
            runCatching { server.accept().use { s -> s.getOutputStream().apply { write("$hubId\n".toByteArray()); flush() }; s.getInputStream().readBytes() } }
        }.apply { isDaemon = true; start() }
        val leaf = transport(TestNodeKeys())
        assertFailsWith<LinkRefusedException> { leaf.connect("127.0.0.1", server.localPort, expectedPeerId = hubId) }
        assertTrue(leaf.links.isEmpty())
    }

    @Test fun pinMismatch_stillThrowsHubIdentityMismatch() = runBlocking {
        val hub = transport(TestNodeKeys())
        val port = hub.listen("127.0.0.1", 0)
        val leaf = transport(TestNodeKeys())
        assertFailsWith<HubIdentityMismatch> { leaf.connect("127.0.0.1", port, expectedPeerId = "ab".repeat(32)) }
        assertTrue(leaf.links.isEmpty())
    }

    @Test fun anIdThatIsNotANodeId_isRefused_evenWhenLegacyIsAllowed() = runBlocking {
        // On the bridge a non-hex link id means "Android side"; a dialing leaf must not be able to claim one.
        val hub = transport(TestNodeKeys(), requireAuth = false)
        val port = hub.listen("127.0.0.1", 0)
        val legacy = LegacyPeer(port, Ed25519SelfTest.PUB_X509_B64)
        assertTrue(legacy.closedByPeer())
        assertTrue(hub.links.isEmpty())
    }

    @Test fun anUnprovenNewcomer_cannotTakeOverALiveLink_butAProvenOneCan() = runBlocking {
        val hubKeys = TestNodeKeys(); val leafKeys = TestNodeKeys()
        val hub = transport(hubKeys, requireAuth = false); val got = CopyOnWriteArrayList<String?>()
        hub.onReceive { _, p -> got += p.id }
        val port = hub.listen("127.0.0.1", 0)
        val leaf = transport(leafKeys).also { it.connect("127.0.0.1", port) }
        until("leaf authenticated") { hub.isAuthenticated(leafKeys.nodeId) }

        // The old hijack: a second connection announcing the same id used to replace the first.
        val squatter = LegacyPeer(port, leafKeys.nodeId, post("hijack").toJson())
        assertTrue(squatter.closedByPeer(), "refused")
        assertTrue(hub.isAuthenticated(leafKeys.nodeId), "the proven link is untouched")
        assertFalse(got.contains("hijack"))
        leaf.send(hubKeys.nodeId, post("still-here"))
        until("the original link still works") { got.contains("still-here") }

        // The same key holder redialing (say, after a network change) does take over: it proved the id.
        val again = transport(leafKeys).also { it.connect("127.0.0.1", port) }
        until("the stale link is dropped") { leaf.links.isEmpty() }
        again.send(hubKeys.nodeId, post("after-redial"))
        until("the new link carries traffic") { got.contains("after-redial") }
        assertEquals(listOf(leafKeys.nodeId), hub.links)
    }

    @Test fun aProvenLeaf_evictsAnUnprovenSquatterOnItsId() = runBlocking {
        val hubKeys = TestNodeKeys(); val leafKeys = TestNodeKeys()
        val hub = transport(hubKeys, requireAuth = false)
        val port = hub.listen("127.0.0.1", 0)
        val squatter = LegacyPeer(port, leafKeys.nodeId)
        until("squatter linked (legacy allowed)") { hub.links == listOf(leafKeys.nodeId) }
        assertFalse(hub.isAuthenticated(leafKeys.nodeId))

        transport(leafKeys).connect("127.0.0.1", port)
        until("the real owner holds the id now") { hub.isAuthenticated(leafKeys.nodeId) }
        assertTrue(squatter.closedByPeer())
    }

    // ── F-09: one bad packet, frame or peer must not take anything else down ────────────────────────────

    @Test fun aThrowingHandler_costsOnePacket_notTheLinkOrTheScope() = runBlocking {
        val hubKeys = TestNodeKeys(); val leafKeys = TestNodeKeys()
        val hub = transport(hubKeys); val leaf = transport(leafKeys)
        val got = CopyOnWriteArrayList<String?>()
        hub.onReceive { _, p -> if (p.id == "boom") throw IllegalArgumentException("bad base64") else got += p.id }
        val port = hub.listen("127.0.0.1", 0)
        leaf.connect("127.0.0.1", port)

        leaf.send(hubKeys.nodeId, post("boom"))
        leaf.send(hubKeys.nodeId, post("after"))
        until("the packet after the bad one is delivered on the same link") { got.contains("after") }
        assertEquals(listOf(leafKeys.nodeId), hub.links)
        assertTrue(scope.isActive, "the parent scope (Compose's, on phones) survives")
    }

    @Test fun anOversizeFrame_dropsThatLinkOnly() = runBlocking {
        val limits = fast.copy(maxFrameBytes = 2_000)
        val hubKeys = TestNodeKeys(); val a = TestNodeKeys(); val b = TestNodeKeys()
        val hub = transport(hubKeys, limits); val got = CopyOnWriteArrayList<String?>()
        hub.onReceive { _, p -> got += p.id }
        val port = hub.listen("127.0.0.1", 0)
        val leafA = transport(a, limits).also { it.connect("127.0.0.1", port) }
        val leafB = transport(b, limits).also { it.connect("127.0.0.1", port) }
        until("both linked") { hub.links.size == 2 }

        leafA.send(hubKeys.nodeId, post("x".repeat(5_000)))
        until("the oversize sender is dropped") { hub.links == listOf(b.nodeId) }
        leafB.send(hubKeys.nodeId, post("fine"))
        until("the other leaf is unaffected") { got.contains("fine") }
        assertTrue(scope.isActive)
    }

    @Test fun aStrangerGetsATinyFrameBudget_beforeItProvesAnything() = runBlocking {
        val hub = transport(TestNodeKeys())
        val port = hub.listen("127.0.0.1", 0)
        val peer = LegacyPeer(port, TestNodeKeys().nodeId)
        peer.send("x".repeat(LinkHandshake.MAX_LINE_BYTES * 4))
        assertTrue(peer.closedByPeer(), "more than 512 bytes before authenticating closes the connection")
    }

    @Test fun aSilentConnection_isClosedAtTheHandshakeDeadline() = runBlocking {
        val hub = transport(TestNodeKeys())
        val port = hub.listen("127.0.0.1", 0)
        val silent = Socket("127.0.0.1", port).also { sockets += it; it.soTimeout = 5_000 }
        val closed = runCatching { val i = silent.getInputStream(); while (i.read() != -1) { /* drain the hub's hello */ }; true }
            .getOrElse { it !is java.net.SocketTimeoutException }
        assertTrue(closed, "a connection that never sends its id does not hold a slot for ever")
    }

    @Test fun inboundConnections_areCapped() = runBlocking {
        val hub = transport(TestNodeKeys(), fast.copy(maxInboundLinks = 2, handshakeTimeoutMs = 4_000))
        val port = hub.listen("127.0.0.1", 0)
        val held = List(2) { Socket("127.0.0.1", port).also { sockets += it } }   // two slots, still handshaking
        delay(300)
        val third = Socket("127.0.0.1", port).also { sockets += it; it.soTimeout = 2_000 }
        // The hub writes its hello to admitted connections; a refused one is closed without a byte.
        val firstByte = runCatching { third.getInputStream().read() }.getOrElse { if (it is java.net.SocketTimeoutException) -2 else -1 }
        assertEquals(-1, firstByte, "over the cap: closed immediately, nothing sent")
        assertTrue(held.all { !it.isClosed })
    }

    @Test fun heartbeats_keepAQuietAuthenticatedLinkAlive() = runBlocking {
        val limits = fast.copy(heartbeatMs = 100, idleTimeoutMs = 600)
        val hubKeys = TestNodeKeys(); val leafKeys = TestNodeKeys()
        val hub = transport(hubKeys, limits)
        val port = hub.listen("127.0.0.1", 0)
        val leaf = transport(leafKeys, limits).also { it.connect("127.0.0.1", port) }
        until("linked") { hub.links.size == 1 }
        delay(1_500)   // well past the idle deadline with no packets: only heartbeats crossed the link
        assertEquals(listOf(leafKeys.nodeId), hub.links, "heartbeats keep a quiet link alive")
        assertEquals(listOf(hubKeys.nodeId), leaf.links)
    }
}
