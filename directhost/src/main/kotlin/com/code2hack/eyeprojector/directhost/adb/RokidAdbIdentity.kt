package com.code2hack.eyeprojector.directhost.adb

import android.util.AtomicFile
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date

internal class RokidAdbIdentity(val key: PrivateKey, val certificate: X509Certificate) {
    companion object {
        @Synchronized fun load(directory: File): RokidAdbIdentity {
            val file = AtomicFile(File(directory, "rokid-adb.p12"))
            val store = KeyStore.getInstance("PKCS12")
            val password = charArrayOf()
            try {
                file.openRead().use { store.load(it, password) }
            } catch (_: java.io.FileNotFoundException) {
                val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=EyeProjector Phone")
                val now = System.currentTimeMillis()
                val builder = JcaX509v3CertificateBuilder(name, BigInteger(128, SecureRandom()).setBit(127),
                    Date(now - 86_400_000L), Date(now + 20L * 366 * 86_400_000L), name, keys.public)
                val provider = BouncyCastleProvider()
                val cert = JcaX509CertificateConverter().setProvider(provider).getCertificate(
                    builder.build(JcaContentSignerBuilder("SHA256withRSA").setProvider(provider).build(keys.private)))
                store.load(null, password)
                store.setKeyEntry("adb", keys.private, password, arrayOf(cert))
                val output = file.startWrite()
                try {
                    store.store(output, password)
                    file.finishWrite(output)
                } catch (error: Throwable) {
                    file.failWrite(output)
                    throw error
                }
            }
            return RokidAdbIdentity(store.getKey("adb", password) as PrivateKey, store.getCertificate("adb") as X509Certificate)
        }
    }
}
