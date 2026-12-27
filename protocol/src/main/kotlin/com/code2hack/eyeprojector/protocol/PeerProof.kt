package com.code2hack.eyeprojector.protocol

import java.security.Key
import java.security.PrivateKey
import java.security.Signature

/** Proof of possession of the same private identity used by pairing and projection. */
internal object PeerProof {
    fun privateKey(store: PeerStore): PrivateKey = store.privateKey()

    fun sign(key: PrivateKey, binding: ByteArray, body: ByteArray): ByteArray =
        Signature.getInstance(algorithm(key)).run {
            initSign(key)
            update(binding)
            update(body)
            sign()
        }

    fun algorithm(key: Key): String = when (key.algorithm) {
        "EC" -> "SHA256withECDSA"
        "RSA" -> "SHA256withRSA"
        else -> error("Unsupported peer identity key")
    }
}
