package com.noslop.mvp

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeoutOrNull

/** A line grew past the frame cap without a newline; the link is dropped (`NOSLOP_SEC_F09_V1`). */
class FrameTooLongException(val limitBytes: Int) : Exception("frame exceeded $limitBytes bytes with no newline")

/** A frame stalled part-way, or the link stayed silent past its idle deadline (`NOSLOP_SEC_F09_V1`). */
class FrameTimeoutException(message: String) : Exception(message)

/**
 * Length-capped, deadline-bound line reader for [SocketTransport] (`NOSLOP_SEC_F09_V1`).
 *
 * Replaces ktor's `readUTF8Line()`, which has no upper bound: a peer that streams bytes with no newline was
 * buffered until the process ran out of memory, and a peer that sent half a line could hold the link open
 * for ever. One frame is one `\n`-terminated UTF-8 line (a trailing `\r` is dropped), exactly the Android
 * `MeshTransport` framing, so nothing changes on the wire.
 *
 * @property maxFrameBytes cap for a single frame; mutable so the transport can keep it tiny until the peer
 *   has authenticated and only then raise it to the packet cap.
 * @param frameTimeoutMs once the first byte of a frame has arrived, the rest must arrive within this.
 * @property idleTimeoutMs how long the link may stay completely silent between frames; 0 = no idle deadline.
 *   Mutable because only a peer that heartbeats (one that passed the [LinkHandshake]) can be held to it.
 */
internal class FrameReader(
    private val input: ByteReadChannel,
    var maxFrameBytes: Int,
    private val frameTimeoutMs: Long,
    var idleTimeoutMs: Long = 0,
) {
    private var buf = ByteArray(INITIAL_BUFFER)
    private var start = 0      // first unread byte
    private var end = 0        // one past the last buffered byte
    private var scanned = 0    // everything in [start, scanned) is known to hold no newline
    private var eof = false

    /** Wrapper so "the stream ended" (a null line) is distinguishable from "the deadline passed" (null). */
    private class Done(val line: String?)

    /** The next frame, or null at end of stream. Throws [FrameTooLongException] / [FrameTimeoutException]. */
    suspend fun readFrame(): String? {
        takeLine()?.let { return it }
        if (eof) return takeRemainder()
        if (end == start) {
            // Between frames: a quiet link is normal, so only the (optional) idle deadline applies.
            val idle = idleTimeoutMs
            // WHY withTimeoutOrNull and not withTimeout + catch: a caller may wrap readFrame() in its own
            // timeout; catching TimeoutCancellationException here would swallow the caller's deadline too.
            val more = if (idle > 0) {
                withTimeoutOrNull(idle) { fill() } ?: throw FrameTimeoutException("link idle for more than ${idle}ms")
            } else fill()
            if (!more) return null
        }
        // WHY a deadline only from here: a frame is now in flight, and a slow-loris peer would otherwise pin
        // a buffer (and on the hub, a connection slot) indefinitely by trickling one byte at a time.
        val done = withTimeoutOrNull(frameTimeoutMs) {
            var line = takeLine()
            while (line == null) {
                if (!fill()) return@withTimeoutOrNull Done(takeRemainder())
                line = takeLine()
            }
            Done(line)
        } ?: throw FrameTimeoutException("frame not completed within ${frameTimeoutMs}ms")
        return done.line
    }

    /** Cut the next complete line out of the buffer, or null if no newline is buffered yet. */
    private fun takeLine(): String? {
        var i = scanned
        while (i < end) {
            if (buf[i] == NEWLINE) {
                var lineEnd = i
                // A complete line can arrive in one read, so the cap is checked here as well as below.
                if (i - start > maxFrameBytes) throw FrameTooLongException(maxFrameBytes)
                if (lineEnd > start && buf[lineEnd - 1] == CARRIAGE_RETURN) lineEnd--
                val line = buf.decodeToString(start, lineEnd)
                start = i + 1
                if (start == end) { start = 0; end = 0 }
                scanned = start
                return line
            }
            i++
        }
        scanned = end
        if (end - start > maxFrameBytes) throw FrameTooLongException(maxFrameBytes)
        return null
    }

    /** At EOF: hand back an unterminated final line once (a peer that wrote a packet and closed), then null. */
    private fun takeRemainder(): String? {
        if (end == start) return null
        val line = buf.decodeToString(start, end)
        start = 0; end = 0; scanned = 0
        return line
    }

    /** Read more bytes into the buffer. False at end of stream. */
    private suspend fun fill(): Boolean {
        if (end == buf.size) {
            if (start > 0) {                                   // slide the unread tail to the front
                buf.copyInto(buf, 0, start, end)
                scanned -= start; end -= start; start = 0
            } else {
                // Growth is bounded: takeLine() throws once more than maxFrameBytes are buffered without a
                // newline, so the buffer never exceeds twice maxFrameBytes (or the initial size).
                buf = buf.copyOf(buf.size * 2)
            }
        }
        while (true) {
            val n = input.readAvailable(buf, end, buf.size - end)
            if (n > 0) { end += n; return true }
            if (n < 0 || input.isClosedForRead) { eof = true; return false }
            input.awaitContent()
        }
    }

    private companion object {
        const val INITIAL_BUFFER = 8 * 1024
        const val NEWLINE = '\n'.code.toByte()
        const val CARRIAGE_RETURN = '\r'.code.toByte()
    }
}
