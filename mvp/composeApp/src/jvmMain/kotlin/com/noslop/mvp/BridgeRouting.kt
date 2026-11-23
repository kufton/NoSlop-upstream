package com.noslop.mvp

import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The bridge's trust decisions, pulled out of `BridgeMain` so they can be unit-tested without Tor or
 * sockets (`NOSLOP_SEC_F08_V1`, `NOSLOP_SEC_F09_V1`): which Android peers it will dial ([DialRegistry]),
 * what it holds for offline leaves ([BridgeBacklog]), who a relayed packet goes to ([leafRecipients]) and
 * the bounded line reader for the Android-facing listener ([readBoundedLine]).
 */

/** Outcome of a leaf's `DIAL_PEER` request. Only [ACCEPTED] changes the registry. */
enum class DialResult { ACCEPTED, UNAUTHENTICATED, INVALID, DUPLICATE, FULL }

/**
 * The Android peers the bridge keeps a link to: base64 peer id -> how to dial it.
 *
 * Before, any connected socket could send `DIAL_PEER` and the entry was overwritten unchecked, so an
 * attacker could re-point a known peer's id at their own onion and have the bridge label that link with the
 * victim's id. Now an entry is added only when the request comes over a trusted leaf link, the address is a
 * well-formed v3 onion with a real port, the id is an Android Ed25519 id, the id is not already known, and
 * the registry is below [maxPeers].
 *
 * WHY never overwrite, even for the same leaf: the bridge cannot tell an honest "this peer's onion
 * changed" from a hostile re-point, and first-writer-wins is the one rule that cannot be used to hijack an
 * established peer. The cost is that a peer whose onion rotates needs a bridge restart (or the seed arg).
 */
class DialRegistry(private val maxPeers: Int = 64) {
    /** Live view for the redial loop and the media cache. Mutate only through [seed] / [offer]. */
    val peers = ConcurrentHashMap<String, DialPayload>()

    /** Operator-supplied peer from the command line: trusted, but still validated. */
    fun seed(dial: DialPayload): Boolean = isValid(dial) && peers.putIfAbsent(dial.peerId, dial) == null

    /** A leaf asks us to dial [dial]. [fromTrustedLeaf] = the link's id was proven by the [LinkHandshake]. */
    @Synchronized
    fun offer(dial: DialPayload, fromTrustedLeaf: Boolean): DialResult = when {
        !fromTrustedLeaf -> DialResult.UNAUTHENTICATED
        !isValid(dial) -> DialResult.INVALID
        peers.containsKey(dial.peerId) -> DialResult.DUPLICATE
        peers.size >= maxPeers -> DialResult.FULL
        else -> { peers[dial.peerId] = dial; DialResult.ACCEPTED }
    }

    companion object {
        private val ONION_V3 = Regex("^[a-z2-7]{56}\\.onion$")

        /** A v3 onion, a port in 1..65535, and a peer id that is an Android (base64 X.509 Ed25519) id. */
        fun isValid(dial: DialPayload): Boolean =
            ONION_V3.matches(dial.onion) && dial.port in 1..65535 &&
                NodeId.isAndroidId(dial.peerId) && NodeId.isHexId(NodeId.androidToHex(dial.peerId))
    }
}

/**
 * Store-and-forward for leaves that are offline: packets queued by target leaf id, handed over when that
 * leaf is back. Bounded per target and in number of targets, so Android-side senders cannot grow it without
 * limit by inventing target ids.
 */
class BridgeBacklog(private val perTarget: Int = 200, private val maxTargets: Int = 256) {
    private val queues = ConcurrentHashMap<String, ConcurrentLinkedQueue<NetworkPacket>>()

    /** Queue [packet] for [target]. False if [target] is not a leaf id or the backlog has no room for it. */
    fun hold(target: String, packet: NetworkPacket): Boolean {
        if (!NodeId.isHexId(target)) return false
        if (!queues.containsKey(target) && queues.size >= maxTargets) return false
        val q = queues.getOrPut(target) { ConcurrentLinkedQueue() }
        q.add(packet)
        while (q.size > perTarget) q.poll()
        return true
    }

    /**
     * Take everything held for [leaf]. The caller must only ask for a link whose id was proven by the
     * [LinkHandshake] — this is the hand-over point that used to go to whoever claimed the id.
     */
    fun drain(leaf: String): List<NetworkPacket> {
        val q = queues.remove(leaf) ?: return emptyList()
        return generateSequence { q.poll() }.toList()
    }
}

/**
 * Which of the connected [leaves] an Android->iOS packet (ids already in hex form) is relayed to: a
 * directed packet ([directedTarget]) goes to its target leaf only (empty if that leaf is offline — the
 * caller backlogs it); everything else is gossip for all leaves.
 */
fun leafRecipients(out: NetworkPacket, leaves: List<String>): List<String> {
    val target = directedTarget(out) ?: return leaves
    return leaves.filter { sameNode(it, target) }
}

/** Thrown by [readBoundedLine] when a line exceeds its cap; the connection is then dropped. */
class LineTooLongException(limit: Int) : java.io.IOException("line exceeded $limit bytes with no newline")

/**
 * Read one `\n`-terminated UTF-8 line (a trailing `\r` is dropped) from [input], or null at end of stream.
 * Throws [LineTooLongException] past [maxBytes]. Replaces `BufferedReader.readLine()`, which buffers an
 * endless line until the heap is gone — the same fix as the app's `NOSLOP_FRAME_CAP_V1`. Pass a buffered
 * stream; this reads byte by byte.
 */
fun readBoundedLine(input: InputStream, maxBytes: Int): String? {
    val out = java.io.ByteArrayOutputStream(256)
    while (true) {
        val b = input.read()
        if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.UTF_8)
        if (b == '\n'.code) {
            val bytes = out.toByteArray()
            val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
            return String(bytes, 0, len, Charsets.UTF_8)
        }
        if (out.size() >= maxBytes) throw LineTooLongException(maxBytes)
        out.write(b)
    }
}
