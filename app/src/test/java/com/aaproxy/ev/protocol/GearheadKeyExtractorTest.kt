package com.aaproxy.ev.protocol

import com.aaproxy.ev.core.Battery
import com.aaproxy.ev.core.Relay
import com.aaproxy.ev.core.Vehicle
import org.conscrypt.Conscrypt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.Security
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

class GearheadKeyExtractorTest {

    private inline fun <T> withoutConscryptAtTop(block: () -> T): T {
        val removed = Security.getProvider("Conscrypt")
        if (removed != null) Security.removeProvider("Conscrypt")
        return try {
            block()
        } finally {
            if (removed != null) Security.insertProviderAt(removed, 1)
        }
    }

    @Test
    fun extractsCarServiceKeyFromSyntheticDexAndCompletesRelayTlsHandshake() {
        val galCa = withoutConscryptAtTop {
            generateSelfSignedRsa(commonName = "GAL Root", org = "Google Automotive Link")
        }
        val carService = withoutConscryptAtTop {
            generateSelfSignedRsa(commonName = "CarService", org = "Google")
        }

        val galPem = encodePem("CERTIFICATE", galCa.second.encoded)
        val carPem = encodePem("CERTIFICATE", carService.second.encoded)
        val pkcs8Pem = encodePem("PRIVATE KEY", carService.first.private.encoded)

        val salt = ByteArray(256) { i -> ((i * 37 + 11) and 0xFF).toByte() }
        val (aesKey, aesIv) = GearheadKeyExtractor.deriveKeyMaterial(salt, carPem, galPem)
        val encryptedKey = aesCbcEncryptPkcs7(aesKey, aesIv, pkcs8Pem)

        val syntheticDex = ByteArrayOutputStream().apply {
            write("dex\n035\u0000".toByteArray(Charsets.US_ASCII))
            write(galPem)
            write(0)
            write(carPem)
            write(0)
            // Align to 2 bytes for Dalvik fill-array-data-payload
            if (size() % 2 != 0) write(0)
            writeFillArrayPayload(salt)
            writeFillArrayPayload(encryptedKey)
        }.toByteArray()

        val extracted = withoutConscryptAtTop {
            GearheadKeyExtractor.extractFromDexBlobs(listOf("classes.dex" to syntheticDex))
        }
        assertNotNull("Expected CarService bundle to be extracted from synthetic DEX", extracted)
        extracted!!

        assertEquals(2048, extracted.modulusBits)
        assertTrue("Subject should contain CarService: ${extracted.subject}", extracted.subject.contains("CarService"))
        val parsedPriv = AaCertStore.parsePrivateKeyPem(extracted.keyPkcs8Pem) as RSAPrivateKey
        val parsedCert = AaCertStore.parseCertificatesPem(extracted.certPem).single()
        assertEquals((carService.first.public as RSAPublicKey).modulus, parsedPriv.modulus)
        assertEquals((parsedCert.publicKey as RSAPublicKey).modulus, parsedPriv.modulus)

        // Verify CertBridge chains md_cert + gal_ca without duplication
        val chainedPem = CertBridge.buildCertChainPem(extracted.certPem, extracted.caPem)
        val chainCerts = AaCertStore.parseCertificatesPem(chainedPem)
        assertEquals(2, chainCerts.size)
        assertEquals(
            "Calling buildCertChainPem twice must not duplicate CA",
            2,
            AaCertStore.parseCertificatesPem(CertBridge.buildCertChainPem(chainedPem, extracted.caPem)).size
        )

        // Ensure Conscrypt is active (matching Android runtime) for the TLS 1.2 handshake test
        if (Security.getProvider("Conscrypt") == null) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        }

        // Verify extracted md identity + public hu identity work inside Relay.Keys
        val certsDir = Path.of(System.getProperty("certs"))
        val huCert = Files.readAllBytes(certsDir.resolve("hu_cert.pem"))
        val huKey = Files.readAllBytes(certsDir.resolve("hu_key.pem"))
        val keys = Relay.Keys(chainedPem, extracted.keyPkcs8Pem, huCert, huKey)
        assertNotNull(keys)

        // Full TLS handshake smoke test: fake car connects to Relay presenting extracted CarService chain
        val model = Files.readAllBytes(Path.of(System.getProperty("model")))
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { carSrv ->
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { aaSrv ->
                val carSock = Socket(carSrv.inetAddress, carSrv.localPort).apply { soTimeout = 10_000 }
                val relayCarSock = carSrv.accept()
                val relay = Relay(
                    Relay.Link(relayCarSock.getInputStream(), relayCarSock.getOutputStream(), relayCarSock),
                    { Socket(aaSrv.inetAddress, aaSrv.localPort) },
                    keys,
                    Battery(Vehicle(40000, 95.0, 185, 1560), false, 80.0),
                    model,
                    {}
                )
                val relayThread = Thread { runCatching { relay.run() } }.apply { isDaemon = true; start() }
                try {
                    // Car sends VersionRequest
                    writeGalFrame(carSock.getOutputStream(), 0, 3, msg(1, byteArrayOf(0, 1, 0, 6)))
                    val aaSock = aaSrv.accept().apply { soTimeout = 10_000 }
                    val aaIn = DataInputStream(aaSock.getInputStream())
                    assertEquals(1, messageId(readGalPayload(aaIn)))
                    // Phone sends VersionResponse
                    writeGalFrame(aaSock.getOutputStream(), 0, 3, msg(2, byteArrayOf(0, 1, 0, 6, 0, 0)))

                    // Phone TLS server handshake (uses public md on fake phone side)
                    val phoneTls = createPeerEngine(
                        client = false,
                        certPem = Files.readAllBytes(certsDir.resolve("md_cert.pem")),
                        keyPem = Files.readAllBytes(certsDir.resolve("md_key.pem"))
                    )
                    drivePeerHandshake(phoneTls, aaIn, aaSock.getOutputStream())

                    // Car receives VersionResponse and performs TLS client handshake against Relay's extracted cert
                    val carIn = DataInputStream(carSock.getInputStream())
                    assertEquals(2, messageId(readGalPayload(carIn)))
                    val carTls = createPeerEngine(client = true, certPem = huCert, keyPem = huKey)
                    drivePeerHandshake(carTls, carIn, carSock.getOutputStream())

                    // Confirm the car actually received the extracted CarService certificate chain!
                    val peerCerts = carTls.session.peerCertificates.map { it as X509Certificate }
                    assertEquals(2, peerCerts.size)
                    assertEquals(
                        (carService.first.public as RSAPublicKey).modulus,
                        (peerCerts[0].publicKey as RSAPublicKey).modulus
                    )
                    assertEquals(
                        (galCa.first.public as RSAPublicKey).modulus,
                        (peerCerts[1].publicKey as RSAPublicKey).modulus
                    )
                    aaSock.close()
                } finally {
                    relay.close()
                    carSock.close()
                    relayThread.join(2000)
                }
            }
        }
    }

    @Test
    fun returnsNullWhenDexContainsNoCarServiceKey() {
        val emptyDex = "dex\n035\u0000no certs here".toByteArray(Charsets.US_ASCII)
        assertNull(GearheadKeyExtractor.extractFromDexBlobs(listOf("classes.dex" to emptyDex)))
    }

    @Test
    fun pkcs1AndPkcs8PrivateKeyParsingAndAospBase64DecodeWork() {
        val sample = "android-auto-ve-cert-check-98765".toByteArray(Charsets.US_ASCII)
        val mime = Base64.getMimeEncoder().encodeToString(sample).toByteArray(Charsets.US_ASCII)
        val decoded = GearheadKeyExtractor.aospBase64Decode(mime)
        assertNotNull(decoded)
        assertArrayEquals(sample, decoded)

        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val pkcs8 = kp.private.encoded
        val pkcs8Pem = encodePem("PRIVATE KEY", pkcs8)
        assertNotNull(AaCertStore.parsePrivateKeyPem(pkcs8Pem))

        val octetIdx = pkcs8.indices.first { i ->
            i + 3 < pkcs8.size && pkcs8[i] == 0x04.toByte() && pkcs8[i + 1] == 0x82.toByte()
        }
        val pkcs1 = pkcs8.copyOfRange(octetIdx + 4, pkcs8.size)
        val pkcs1Pem = encodePem("RSA PRIVATE KEY", pkcs1)
        val parsedFromPkcs1 = AaCertStore.parsePrivateKeyPem(pkcs1Pem) as RSAPrivateKey
        assertEquals((kp.public as RSAPublicKey).modulus, parsedFromPkcs1.modulus)
    }

    private fun ByteArrayOutputStream.writeFillArrayPayload(data: ByteArray) {
        write(byteArrayOf(0x00, 0x03, 0x01, 0x00))
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array())
        write(data)
        if (data.size % 2 != 0) write(0)
    }

    private fun aesCbcEncryptPkcs7(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val pad = 16 - (plain.size % 16)
        val padded = ByteArray(plain.size + pad)
        System.arraycopy(plain, 0, padded, 0, plain.size)
        for (i in plain.size until padded.size) padded[i] = pad.toByte()
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(padded)
    }

    private fun encodePem(label: String, der: ByteArray): ByteArray {
        val b64 = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n".toByteArray(Charsets.US_ASCII)
    }

    private fun msg(id: Int, body: ByteArray): ByteArray {
        val m = ByteArray(body.size + 2)
        m[0] = (id ushr 8).toByte()
        m[1] = id.toByte()
        System.arraycopy(body, 0, m, 2, body.size)
        return m
    }

    private fun messageId(payload: ByteArray): Int =
        ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)

    private fun writeGalFrame(out: OutputStream, channel: Int, flags: Int, payload: ByteArray) {
        val header = byteArrayOf(
            channel.toByte(),
            flags.toByte(),
            (payload.size ushr 8).toByte(),
            payload.size.toByte()
        )
        out.write(header)
        out.write(payload)
        out.flush()
    }

    private fun readGalPayload(input: DataInputStream): ByteArray {
        val header = ByteArray(4)
        input.readFully(header)
        val flags = header[1].toInt() and 0xFF
        val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        if ((flags and 0x01) != 0 && (flags and 0x02) == 0) {
            input.readInt() // skip bulk total length
        }
        val payload = ByteArray(len)
        input.readFully(payload)
        return payload
    }

    private fun createPeerEngine(client: Boolean, certPem: ByteArray, keyPem: ByteArray): SSLEngine {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certPem)) as X509Certificate
        val key = AaCertStore.parsePrivateKeyPem(keyPem)!!
        val km = object : X509ExtendedKeyManager() {
            override fun getClientAliases(k: String?, i: Array<out Principal>?) = arrayOf("p")
            override fun chooseClientAlias(k: Array<out String>?, i: Array<out Principal>?, s: Socket?) = "p"
            override fun chooseEngineClientAlias(k: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) = "p"
            override fun getServerAliases(k: String?, i: Array<out Principal>?) = arrayOf("p")
            override fun chooseServerAlias(k: String?, i: Array<out Principal>?, s: Socket?) = "p"
            override fun chooseEngineServerAlias(k: String?, i: Array<out Principal>?, e: SSLEngine?) = "p"
            override fun getCertificateChain(a: String?) = arrayOf(cert)
            override fun getPrivateKey(a: String?) = key
        }
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLSv1.2").apply {
            init(arrayOf(km), arrayOf(tm), null)
        }
        return ctx.createSSLEngine().apply {
            useClientMode = client
            enabledProtocols = arrayOf("TLSv1.2")
        }
    }

    private fun drivePeerHandshake(
        engine: SSLEngine,
        input: DataInputStream,
        out: OutputStream
    ) {
        engine.beginHandshake()
        var pending = ByteArray(0)
        val appBuf = ByteBuffer.allocate(engine.session.applicationBufferSize + 1024)
        val netBuf = ByteBuffer.allocate(engine.session.packetBufferSize + 1024)
        while (engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING &&
            engine.handshakeStatus != SSLEngineResult.HandshakeStatus.FINISHED
        ) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    while (true) (engine.delegatedTask ?: break).run()
                }
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val coalesced = ByteArrayOutputStream()
                    while (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        netBuf.clear()
                        engine.wrap(ByteBuffer.allocate(0), netBuf)
                        netBuf.flip()
                        val chunk = ByteArray(netBuf.remaining())
                        netBuf.get(chunk)
                        coalesced.write(chunk)
                    }
                    val bytes = coalesced.toByteArray()
                    if (bytes.isNotEmpty()) {
                        writeGalFrame(out, 0, 3, msg(3, bytes))
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    if (pending.isEmpty()) {
                        val payload = readGalPayload(input)
                        assertEquals(3, messageId(payload))
                        pending = payload.copyOfRange(2, payload.size)
                    }
                    val src = ByteBuffer.wrap(pending)
                    appBuf.clear()
                    val r = engine.unwrap(src, appBuf)
                    pending = pending.copyOfRange(src.position(), pending.size)
                    if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        val payload = readGalPayload(input)
                        assertEquals(3, messageId(payload))
                        pending += payload.copyOfRange(2, payload.size)
                    }
                }
                else -> break
            }
        }
    }

    private fun generateSelfSignedRsa(commonName: String, org: String): Pair<KeyPair, X509Certificate> {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val cnAtv = derSeq(derOid(byteArrayOf(0x55, 0x04, 0x03)) + derTag(0x0C, commonName.toByteArray(Charsets.UTF_8)))
        val oAtv = derSeq(derOid(byteArrayOf(0x55, 0x04, 0x0A)) + derTag(0x0C, org.toByteArray(Charsets.UTF_8)))
        val name = derSeq(derTag(0x31, oAtv) + derTag(0x31, cnAtv))

        val algId = derSeq(
            derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)) +
                byteArrayOf(0x05, 0x00)
        )
        val validity = derSeq(
            derTag(0x17, "250101000000Z".toByteArray(Charsets.US_ASCII)) +
                derTag(0x17, "450101000000Z".toByteArray(Charsets.US_ASCII))
        )
        val tbs = derSeq(
            derTag(0xA0.toByte(), byteArrayOf(0x02, 0x01, 0x02)) +
                byteArrayOf(0x02, 0x01, 0x01) +
                algId +
                name +
                validity +
                name +
                kp.public.encoded
        )
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(kp.private)
            update(tbs)
        }.sign()
        val bitString = derTag(0x03, byteArrayOf(0x00) + sig)
        val certDer = derSeq(tbs + algId + bitString)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        return kp to cert
    }

    private fun derSeq(content: ByteArray) = derTag(0x30, content)
    private fun derOid(oidBytes: ByteArray) = derTag(0x06, oidBytes)
    private fun derTag(tag: Int, content: ByteArray) = derTag(tag.toByte(), content)
    private fun derTag(tag: Byte, content: ByteArray): ByteArray {
        val lenBytes = when {
            content.size < 0x80 -> byteArrayOf(content.size.toByte())
            content.size < 0x100 -> byteArrayOf(0x81.toByte(), content.size.toByte())
            else -> byteArrayOf(0x82.toByte(), ((content.size ushr 8) and 0xFF).toByte(), (content.size and 0xFF).toByte())
        }
        return byteArrayOf(tag) + lenBytes + content
    }
}
