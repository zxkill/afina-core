package dev.afina.core

import android.content.Context
import dev.afina.core.storage.SecureTokenStore
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * Ktor CIO on this version does not expose HTTPS. TLS is terminated in a small
 * JSSE proxy; plaintext stays on 127.0.0.1. The TLS listener binds to the Wi-Fi
 * LAN address, not 0.0.0.0, so the server is not exposed on mobile data.
 */
class TlsProxy(
    private val context: Context,
    private val listenPort: Int = 8443,
    private val upstreamPort: Int = 8091,
    private val bindHostOverride: String? = null,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: SSLServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Volatile var boundAddress: String = "127.0.0.1"
        private set

    fun start() {
        val (ks, password) = loadKeystore()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, password)
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
        val ss = ssl.serverSocketFactory.createServerSocket() as SSLServerSocket
        ss.reuseAddress = true
        ss.enabledProtocols = ss.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        val wifi = bindHostOverride ?: wifiAddress() ?: "127.0.0.1"
        boundAddress = wifi
        ss.bind(InetSocketAddress(boundAddress, listenPort))
        serverSocket = ss
        running.set(true)
        pool.execute {
            while (running.get()) {
                val client = try { ss.accept() } catch (_: Throwable) { break }
                pool.execute { bridge(client) }
            }
        }
    }

    private fun bridge(client: Socket) {
        try {
            client.tcpNoDelay = true
            val upstream = Socket("127.0.0.1", upstreamPort)
            upstream.tcpNoDelay = true
            val t1 = Thread {
                try { copy(client, upstream) } catch (_: Throwable) {}
                try { upstream.shutdownOutput() } catch (_: Throwable) {}
            }
            val t2 = Thread {
                try { copy(upstream, client) } catch (_: Throwable) {}
                try { client.shutdownOutput() } catch (_: Throwable) {}
            }
            t1.start(); t2.start()
            t1.join(); t2.join()
            try { client.close() } catch (_: Throwable) {}
            try { upstream.close() } catch (_: Throwable) {}
        } catch (_: Throwable) {
            try { client.close() } catch (_: Throwable) {}
        }
    }

    private fun copy(from: Socket, to: Socket) {
        val buf = ByteArray(16 * 1024)
        val input = from.getInputStream()
        val output = to.getOutputStream()
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            output.flush()
        }
    }

    fun certificateFingerprint(): String {
        val (ks, _) = loadKeystore()
        val cert = ks.getCertificate(ks.aliases().nextElement())
        return MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Throwable) {}
        pool.shutdownNow()
    }

    private fun loadKeystore(): Pair<KeyStore, CharArray> {
        val file = File(context.filesDir, "server.p12")
        val tokens = SecureTokenStore(context)
        if (!file.isFile) {
            val generated = randomPassword()
            generateKeystore(file, generated)
            tokens.put(KEYSTORE_PASSWORD_KEY, generated)
        }
        val stored = tokens.get(KEYSTORE_PASSWORD_KEY)
        val candidates = listOfNotNull(stored, LEGACY_PASSWORD).distinct()
        for (password in candidates) {
            val ks = runCatching {
                KeyStore.getInstance("PKCS12").apply {
                    FileInputStream(file).use { load(it, password.toCharArray()) }
                }
            }.getOrNull() ?: continue
            if (stored == null) tokens.put(KEYSTORE_PASSWORD_KEY, password)
            return ks to password.toCharArray()
        }
        throw IllegalStateException(
            "TLS keystore is unreadable. Delete files/server.p12 to generate a new identity."
        )
    }

    private fun randomPassword(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Public-beta installs must create their own identity: no private key is
     * shipped in the APK. The certificate is self-signed and pinned by clients;
     * its SAN covers the current LAN address for the Windows certificate flow.
     */
    private fun generateKeystore(file: File, password: String) {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048, SecureRandom())
        }.generateKeyPair()
        val subject = X500Name("CN=afina.local, O=Jarvis Core, C=RU")
        val now = Date()
        val notAfter = Date(now.time + 3650L * 24 * 3600 * 1000)
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger(96, SecureRandom()).abs(),
            now,
            notAfter,
            subject,
            keyPair.public,
        )
        val names = mutableListOf(
            GeneralName(GeneralName.dNSName, "afina.local"),
            GeneralName(GeneralName.dNSName, "localhost"),
            GeneralName(GeneralName.iPAddress, "127.0.0.1"),
        )
        wifiAddress()?.let { names += GeneralName(GeneralName.iPAddress, it) }
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(names.toTypedArray()),
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certificate = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        ks.setKeyEntry("afina", keyPair.private, password.toCharArray(), arrayOf(certificate))
        FileOutputStream(file).use { ks.store(it, password.toCharArray()) }
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    private fun wifiAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("ap")) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    } catch (_: Throwable) { null }

    private companion object {
        const val KEYSTORE_PASSWORD_KEY = "tls_keystore_password"
        const val LEGACY_PASSWORD = "afinadev"
    }
}
