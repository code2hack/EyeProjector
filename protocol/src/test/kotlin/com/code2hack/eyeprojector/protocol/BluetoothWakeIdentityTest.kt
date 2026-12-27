package com.code2hack.eyeprojector.protocol

import java.io.FilterOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real wake proofs and receipts over loopback streams with a modeled Bluetooth bond. */
class BluetoothWakeIdentityTest {
    @get:Rule val folder = TemporaryFolder()

    private class WakeSocket(private val socket: Socket) : BluetoothWakeSocket {
        val frames = CopyOnWriteArrayList<ByteArray>()
        override val input = socket.getInputStream()
        override val output = object : FilterOutputStream(socket.getOutputStream()) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                frames.add(bytes.copyOfRange(offset, offset + length))
                out.write(bytes, offset, length)
            }
        }
        override val connected get() = socket.isConnected && !socket.isClosed
        override fun connect() = Unit
        override fun bonded() = true
        override fun close() = socket.close()
    }

    private class Listener : BluetoothWakeListener {
        private val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val connections = CopyOnWriteArrayList<WakeSocket>()
        override fun accept() = WakeSocket(server.accept())
        fun open() = WakeSocket(Socket(server.inetAddress, server.localPort)).also { connections.add(it) }
        override fun close() = server.close()
    }

    @Test fun retainedWakeAndReconnectUseTheSameKeysButFreshProofs() {
        val phone = PeerStore(folder.newFolder("phone"))
        val glasses = PeerStore(folder.newFolder("glasses"))
        val endpoint = PeerEndpoint("127.0.0.1", 27184)
        val phonePeer = RememberedPeer(phone.ensureIdentity(), endpoint)
        val glassesPeer = RememberedPeer(glasses.ensureIdentity(), endpoint)
        phone.remember(glassesPeer)
        glasses.remember(phonePeer)
        val phoneKey = PeerProof.privateKey(phone)
        val events = LinkedBlockingQueue<String>()
        val accepted = CopyOnWriteArrayList<Long>()
        val incarnation = ReceiverIncarnation("receiver", 1)
        val listener = Listener()
        val server = BluetoothWakeServer(glasses, { listener }, { events.add(it) }) { directive, receiver, current ->
            receiver == incarnation && current() && accepted.add(directive.wakeRevision)
        }
        val client = BluetoothWakeClient(phone, listener::open, {})
        fun await(event: String) = assertEquals(event, events.poll(5, TimeUnit.SECONDS))
        fun wake(revision: Long, expected: Boolean = true) {
            val receipt = CompletableFuture<Boolean>()
            client.wake(ActivationDirective("activation", true, revision, "owner"), incarnation, { true }) {
                receipt.complete(it)
            }
            assertEquals(expected, receipt.get(5, TimeUnit.SECONDS))
            await(if (expected) "BT_ACCEPTED" else "DISCONNECTED")
        }
        try {
            server.start()
            await("LISTENING")
            val glassesKey = PeerProof.privateKey(glasses)
            client.prepare()
            await("CONNECTED")
            wake(1)
            wake(2)
            val first = listener.connections.single()
            assertEquals(4, first.frames.size)
            client.disconnected()
            await("DISCONNECTED")

            client.prepare()
            await("CONNECTED")
            val second = listener.connections.last()
            assertFalse(first.frames[0].contentEquals(second.frames[0]))
            // A valid first wake from the old socket has the right sequence but the wrong binding.
            second.output.write(first.frames[2])
            await("DISCONNECTED")
            assertEquals(listOf(1L, 2L), accepted)
            client.disconnected()
            client.prepare()
            await("CONNECTED")
            wake(3)
            assertEquals(3, listener.connections.size)
            assertSame(phoneKey, PeerProof.privateKey(phone))
            assertSame(glassesKey, PeerProof.privateKey(glasses))

            glasses.remember(RememberedPeer(PeerStore(folder.newFolder()).ensureIdentity(), endpoint))
            wake(4, expected = false)
            assertEquals(listOf(1L, 2L, 3L), accepted)
            glasses.remember(phonePeer)
            client.prepare()
            await("CONNECTED")
            wake(5)
            glasses.forget()
            wake(6, expected = false)
            assertEquals(listOf(1L, 2L, 3L, 5L), accepted)
        } finally {
            client.close()
            server.close()
            listener.close()
        }
    }

    @Test fun listenerPreparesBeforeAcceptAndRecoversAfterFailedInitialization() {
        val store = PeerStore(folder.newFolder())
        store.ensureIdentity()
        val password = store.directory.resolve("password")
        val original = store.directory.resolve("original")
        assertTrue(password.renameTo(original))
        val events = LinkedBlockingQueue<String>()
        val listener = Listener()
        val server = BluetoothWakeServer(store, { listener }, { events.add(it) }) { _, _, _ -> false }
        try {
            server.start()
            assertEquals("LISTEN_FAILED", events.poll(5, TimeUnit.SECONDS))
            assertTrue(original.renameTo(password))
            server.start()
            assertEquals("LISTENING", events.poll(5, TimeUnit.SECONDS))
            assertSame(PeerProof.privateKey(store), PeerProof.privateKey(PeerStore(store.directory)))
        } finally {
            server.close()
            listener.close()
        }
    }
}
