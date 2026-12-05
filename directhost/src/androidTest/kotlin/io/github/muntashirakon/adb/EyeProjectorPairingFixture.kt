package io.github.muntashirakon.adb

import org.conscrypt.Conscrypt
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLSocket

/** Android wireless pairing's server half, used only by the loopback instrumentation fixture. */
internal fun checkPairingExchange(socket: SSLSocket, code: String, expectedKey: RSAPublicKey) {
    val exported = Conscrypt.exportKeyingMaterial(socket, "adb-label\u0000", null, 64)
    val secret = code.toByteArray(Charsets.US_ASCII) + exported
    val auth = requireNotNull(PairingAuthCtx.createBob(secret))
    secret.fill(0)
    try {
        val input = DataInputStream(socket.inputStream)
        val output = DataOutputStream(socket.outputStream)
        fun send(kind: Int, bytes: ByteArray) {
            output.writeByte(1)
            output.writeByte(kind)
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }
        fun read(kind: Int): ByteArray {
            check(input.readUnsignedByte() == 1 && input.readUnsignedByte() == kind)
            val length = input.readInt()
            check(length in 1..16384)
            return ByteArray(length).also(input::readFully)
        }
        send(0, auth.msg)
        check(auth.initCipher(read(0)))
        val peer = requireNotNull(auth.decrypt(read(1)))
        val key = AndroidPubkey.encodeWithName(expectedKey, "EyeProjector Phone")
        check(peer.size == 8192 && peer[0] == 0.toByte() && peer.copyOfRange(1, key.size + 1).contentEquals(key))
        val fixture = ByteArray(8192)
        fixture[0] = 1
        "EyeProjector-test".toByteArray().copyInto(fixture, 1)
        send(1, requireNotNull(auth.encrypt(fixture)))
    } finally { auth.destroy() }
}

