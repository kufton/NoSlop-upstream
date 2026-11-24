package com.noslop.mvp

import java.security.KeyPairGenerator
import java.util.Base64

/**
 * A throwaway Ed25519 identity for transport tests: [nodeId] in the mvp hex form plus a [signer] usable
 * as `SocketTransport(linkSigner = …)`, so the [LinkHandshake] runs with real signatures.
 */
class TestNodeKeys {
    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val privB64: String = Base64.getEncoder().encodeToString(pair.private.encoded)

    /** Raw 32-byte public key as 64 hex chars (the X.509 encoding is a 12-byte header + the raw key). */
    val nodeId: String = pair.public.encoded.takeLast(32).joinToString("") { "%02x".format(it) }

    val signer: (String) -> String? = { sign(it, privB64) }
}
