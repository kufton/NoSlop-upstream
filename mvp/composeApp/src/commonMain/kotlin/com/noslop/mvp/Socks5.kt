package com.noslop.mvp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray

/**
 * SOCKS5 client dialing for [SocketTransport] (ADR-009 piece 1): how a leaf reaches a hub's `.onion`
 * through Tor. Moved out of `SocketTransport.kt` unchanged so that file keeps one responsibility.
 */

/** A SOCKS5 proxy to tunnel outbound links through — e.g. Tor's `127.0.0.1:9050`. */
data class SocksProxy(val host: String, val port: Int)

/**
 * SOCKS5 (RFC 1928) CONNECT to [destHost]:[destPort] through [proxy], no auth, domain ATYP (so the proxy
 * — e.g. Tor — resolves `.onion`/DNS, not us). Returns the open tunnel socket + its already-opened channels
 * (a socket's channels open once, so the caller must reuse them).
 */
internal suspend fun socks5Connect(
    selector: SelectorManager, proxy: SocksProxy, destHost: String, destPort: Int,
): Triple<Socket, ByteReadChannel, ByteWriteChannel> {
    val socket = aSocket(selector).tcp().connect(proxy.host, proxy.port)
    return try {
        socks5Handshake(socket, destHost, destPort)
    } catch (e: Throwable) {
        runCatching { socket.close() } // don't leak the socket when Tor's SOCKS rejects (pre-bootstrap)
        throw e
    }
}

private suspend fun socks5Handshake(
    socket: Socket, destHost: String, destPort: Int,
): Triple<Socket, ByteReadChannel, ByteWriteChannel> {
    val input = socket.openReadChannel()
    val output = socket.openWriteChannel(autoFlush = true)

    // 1. Greeting: VER=5, one method, METHOD=0 (no auth). Expect server to select no-auth.
    output.writeByteArray(byteArrayOf(0x05, 0x01, 0x00))
    val selection = input.readByteArray(2)
    require(selection[0].toInt() == 0x05 && selection[1].toInt() == 0x00) {
        "SOCKS5 proxy did not accept no-auth (got ${selection.joinToString()})"
    }

    // 2. CONNECT request: VER=5, CMD=1(connect), RSV=0, ATYP=3(domain), len, host, port (big-endian).
    val hostBytes = destHost.encodeToByteArray()
    val request = byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()) + hostBytes +
        byteArrayOf((destPort shr 8).toByte(), destPort.toByte())
    output.writeByteArray(request)

    // 3. Reply: VER, REP, RSV, ATYP, BND.ADDR, BND.PORT. REP=0 is success.
    val reply = input.readByteArray(4)
    require(reply[1].toInt() == 0x00) { "SOCKS5 CONNECT failed (REP=${reply[1].toInt()})" }
    val addrLen = when (reply[3].toInt()) {
        0x01 -> 4                                                   // IPv4
        0x04 -> 16                                                  // IPv6
        0x03 -> input.readByteArray(1)[0].toInt() and 0xFF         // domain: 1-byte length prefix
        else -> 0
    }
    input.readByteArray(addrLen + 2)                                // discard BND.ADDR + BND.PORT
    return Triple(socket, input, output)                            // tunnel to destHost:destPort is open
}
