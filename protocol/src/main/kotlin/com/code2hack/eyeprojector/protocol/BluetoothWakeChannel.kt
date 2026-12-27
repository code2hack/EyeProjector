package com.code2hack.eyeprojector.protocol

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.security.Signature

interface BluetoothWakeSocket : Closeable {
    fun connect()
    fun bonded(): Boolean
    val connected: Boolean
    val input: InputStream
    val output: OutputStream
}

interface BluetoothWakeListener : Closeable {
    fun accept(): BluetoothWakeSocket
}

/** One secure RFCOMM connection. Each direction proves the current LAN pairing on fresh challenges.
 * A wake and its receipt are bound to this connection, their order and the exact same directive. */
internal class BluetoothWakeChannel(socket: BluetoothWakeSocket, private val store: PeerStore) {
    private val input = DataInputStream(socket.input)
    private val output = DataOutputStream(socket.output)
    private val revision = store.pairingRevision()
    private val peer = requireNotNull(store.pairedPeer()).also { it.certificate.checkValidity() }
    private val key = PeerProof.privateKey(store)
    private val random = SecureRandom()
    private lateinit var binding: ByteArray
    private var sequence = 0L

    fun current(): Boolean = store.pairingRevision() == revision && store.pairedPeer()?.identityId == peer.identityId

    fun authenticatePhone() {
        val phone = challenge()
        output.write(bytes { writeInt(MAGIC); write(phone) })
        output.flush()
        binding = phone + readChallenge()
        verify("glasses")
        prove("phone")
        verify("ready")
    }

    fun authenticateGlasses() {
        require(input.readInt() == MAGIC)
        val phone = readChallenge()
        val glasses = challenge()
        binding = phone + glasses
        prove("glasses", prefix = glasses)
        verify("phone")
        prove("ready")
    }

    fun send(directive: ActivationDirective, incarnation: ReceiverIncarnation) {
        val payload = bytes {
            writeUTF(incarnation.id)
            writeLong(incarnation.sequence)
            write(StreamWake.encode(directive))
        }
        check(payload.size <= MAX_WAKE)
        ++sequence
        prove("wake", payload, bytes { writeShort(payload.size); write(payload) })
        verify("accepted", payload)
    }

    fun receive(accept: (ActivationDirective, ReceiverIncarnation) -> Boolean) {
        val payload = input.blob(MAX_WAKE)
        ++sequence
        verify("wake", payload)
        val body = DataInputStream(payload.inputStream())
        val incarnation = ReceiverIncarnation(body.readUTF(), body.readLong())
        val directive = StreamWake.decode(body.readBytes())
        check(accept(directive, incarnation))
        prove("accepted", payload)
    }

    private fun challenge() = ByteArray(32).also(random::nextBytes)
    private fun readChallenge() = ByteArray(32).also(input::readFully)

    private fun proof(type: String) = bytes {
        writeUTF("EyeProjector Bluetooth wake v1")
        writeUTF(type)
        write(binding)
        writeLong(sequence)
    }

    private fun prove(type: String, payload: ByteArray = byteArrayOf(), prefix: ByteArray = byteArrayOf()) {
        val signature = PeerProof.sign(key, proof(type), payload)
        output.write(bytes { write(prefix); writeShort(signature.size); write(signature) })
        output.flush()
    }

    private fun verify(type: String, payload: ByteArray = byteArrayOf()) {
        val signature = input.blob(512)
        val verifier = Signature.getInstance(PeerProof.algorithm(peer.certificate.publicKey))
        verifier.initVerify(peer.certificate)
        verifier.update(proof(type))
        verifier.update(payload)
        check(verifier.verify(signature))
    }

    private fun DataInputStream.blob(max: Int) =
        ByteArray(readUnsignedShort().also { require(it in 1..max) }).also(::readFully)

    private companion object {
        const val MAGIC = 0x45504231 // EPB1
        const val MAX_WAKE = StreamWake.MAX_BYTES + 2 + 64 * 3 + 8
    }
}
