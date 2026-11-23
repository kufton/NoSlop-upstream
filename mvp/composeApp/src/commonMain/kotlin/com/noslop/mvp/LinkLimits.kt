package com.noslop.mvp

/**
 * Value types shared by [SocketTransport] and its callers: the link-failure exceptions and the
 * per-transport resource bounds. Kept apart from the transport so that file holds only the link machinery.
 */

/**
 * The node answering at the dialed address is not the one we were told to expect (punch-list H2) —
 * whoever controls the endpoint (or the route to it) is impersonating the hub. Callers must NOT fall
 * back to connecting anyway; surface it to the user and stop retrying.
 */
class HubIdentityMismatch(val expected: String, val actual: String) :
    Exception("hub identity mismatch: expected ${expected.take(16)}…, got ${actual.take(16)}…")

/**
 * A dialed link did not come up: the peer failed (or would not do) the [LinkHandshake], stalled, sent a
 * malformed id, or a link with that id is already live. No link was registered; redialing later is fine.
 * (`NOSLOP_SEC_F08_V1`)
 */
class LinkRefusedException(message: String) : Exception(message)

/**
 * Resource bounds for one [SocketTransport] (`NOSLOP_SEC_F09_V1`). Defaults suit a hub; tests shrink them.
 *
 * @property maxFrameBytes largest accepted packet line. 4 MB, the same cap as the Android app's
 *   `MeshTransport.MAX_PACKET_CHARS` (`NOSLOP_FRAME_CAP_V1`), so anything Android accepts fits here.
 * @property frameTimeoutMs a frame that has started must complete within this.
 * @property handshakeTimeoutMs the whole link-up (id line + [LinkHandshake]) must complete within this.
 * @property legacyDetectMs how long a transport that tolerates pre-handshake peers waits, after the peer's
 *   id line, for its challenge before treating it as a legacy node. A current node sends id and challenge
 *   in one write, so they arrive together; this only delays links to legacy nodes.
 * @property writeTimeoutMs a write that cannot make progress for this long drops the link.
 * @property maxInboundLinks concurrent inbound connections (including ones still handshaking) a listener holds.
 * @property heartbeatMs how often a handshake link sends a blank keep-alive line (every reader skips them).
 * @property idleTimeoutMs an authenticated link silent for this long is dead and is closed.
 * @property duplicateGraceMs how long an unauthenticated newcomer waits for a link with the same id to
 *   finish closing before it is refused (covers a legacy leaf that disconnects and immediately redials).
 */
data class LinkLimits(
    val maxFrameBytes: Int = 4 * 1024 * 1024,
    val frameTimeoutMs: Long = 60_000,
    val handshakeTimeoutMs: Long = 30_000,
    val legacyDetectMs: Long = 2_000,
    val writeTimeoutMs: Long = 20_000,
    val maxInboundLinks: Int = 128,
    val heartbeatMs: Long = 20_000,
    val idleTimeoutMs: Long = 75_000,
    val duplicateGraceMs: Long = 1_500,
)
