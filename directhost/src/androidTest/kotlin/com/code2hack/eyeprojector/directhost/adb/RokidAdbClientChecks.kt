package com.code2hack.eyeprojector.directhost.adb

import android.content.Context
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.UUID
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** A loopback peer speaks ADB/STLS. It matches two fixed requests without executing shell commands. */
internal object RokidAdbClientChecks {
    private data class Frame(val command: String, val sender: Int, val body: ByteArray)

    private fun read(stream: DataInputStream): Frame {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        stream.readFully(header.array())
        val tag = ByteArray(4).also(header::get).toString(Charsets.US_ASCII)
        val sender = header.int
        header.int
        val count = header.int
        check(count in 0..65536)
        return Frame(tag, sender, ByteArray(count).also(stream::readFully))
    }

    private fun send(stream: OutputStream, tag: String, a: Int, b: Int, data: String = "") {
        val bytes = data.toByteArray()
        val name = ByteBuffer.wrap(tag.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(name).putInt(a).putInt(b).putInt(bytes.size).putInt(bytes.sumOf { it.toInt() and 255 }).putInt(name.inv())
        stream.write(header.array())
        stream.write(bytes)
        stream.flush()
    }

    fun run(base: Context) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val request = UUID.randomUUID()
        val directory = Files.createTempDirectory(base.cacheDir.toPath(), "adb-test").toFile()
        try {
            val clientCert = RokidAdbIdentity.load(base.noBackupFilesDir).certificate
            val peer = RokidAdbIdentity.load(directory)
            val ks = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("peer", peer.key, charArrayOf(), arrayOf(peer.certificate))
            }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, charArrayOf()) }
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers() = arrayOf(clientCert)
                override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) { check(chain.first() == clientCert) }
                override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) = error("Server role")
            }
            val tls = SSLContext.getInstance("TLSv1.3", org.conscrypt.Conscrypt.newProvider()).apply {
                init(keys.keyManagers, arrayOf(trust), null)
            }
            ServerSocket(0, 1, loopback).use { pairingServer -> ServerSocket(0, 1, loopback).use { server ->
                pairingServer.soTimeout = 12_000
                server.soTimeout = 12_000
                val code = SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')
                val exchange = FutureTask {
                    fun pair() = pairingServer.accept().use { raw ->
                        raw.soTimeout = 12_000
                        (tls.socketFactory.createSocket(raw, "localhost", pairingServer.localPort, true) as SSLSocket).use {
                            it.useClientMode = false
                            it.needClientAuth = true
                            it.startHandshake()
                            io.github.muntashirakon.adb.checkPairingExchange(it, code, clientCert.publicKey as RSAPublicKey)
                        }
                    }
                    check(runCatching { pair() }.isFailure) // The first code is incorrect.
                    pair()
                    server.accept().use { raw ->
                        raw.soTimeout = 12_000
                        check(read(DataInputStream(raw.getInputStream())).command == "CNXN")
                        send(raw.getOutputStream(), "STLS", 0x01000000, 0)
                        check(read(DataInputStream(raw.getInputStream())).command == "STLS")
                        val socket = tls.socketFactory.createSocket(raw, "localhost", server.localPort, true) as SSLSocket
                        socket.use {
                            it.useClientMode = false
                            it.needClientAuth = true
                            it.startHandshake()
                            val input = DataInputStream(it.inputStream)
                            val output = it.outputStream
                            send(output, "CNXN", 0x01000001, 65536, "device::features=;\u0000")
                            listOf("ADB_SETUP_IDENTITY", "--es wakeRequest $request", "ADB_SETUP_IDENTITY", "NativePadReader").forEachIndexed { index, expected ->
                                var open = read(input)
                                while (open.command == "CLSE" || open.command == "OKAY") open = read(input)
                                check(open.command == "OPEN" && open.body.toString(Charsets.UTF_8).contains(expected))
                                val remote = 10 + index
                                send(output, "OKAY", remote, open.sender)
                                val response = when (index) {
                                    1 -> "Broadcast completed: result=-1, data=\"$request:granted\""
                                    3 -> "Fixture helper checked."
                                    else -> "Broadcast completed: result=-1, data=\"$request\""
                                }
                                send(output, "WRTE", remote, open.sender, "$response\n\nEYEPROJECTOR_EXIT=0\n")
                                check(read(input).command in setOf("CLSE", "OKAY"))
                                send(output, "CLSE", remote, open.sender)
                            }
                            // adbd keeps the authenticated transport alive after closing a shell stream.
                            try { while (input.read() != -1) { } } catch (_: java.net.SocketException) { }
                        }
                    }
                }
                Thread(exchange, "adb-tls-fixture").apply { isDaemon = true; start() }
                RokidAdbClient(base).use { client ->
                    val target = RokidAdbClient.Target(loopback, server.localPort)
                    val pairing = RokidAdbClient.Target(loopback, pairingServer.localPort)
                    check(!client.connected(target))
                    val wrong = ((code.toInt() + 1) % 1_000_000).toString().padStart(6, '0')
                    check(runCatching { client.pair(pairing, wrong) }.isFailure)
                    check(!client.connected(target))
                    client.pair(pairing, code)
                    check(!client.connected(target))
                    check(client.connect(target, request) == AdbWakeResult.ALREADY_GRANTED)
                    check(client.connected(target))
                    check(client.checkHelper(target, request) == "Fixture helper checked.")
                }
                exchange.get(15, TimeUnit.SECONDS)
            } }
        } finally {
            directory.deleteRecursively()
        }
    }
}

