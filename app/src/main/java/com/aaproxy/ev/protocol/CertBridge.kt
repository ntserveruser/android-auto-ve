package com.aaproxy.ev.protocol

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/** Java-friendly bridge around AaCertStore (avoids kotlin.Result name mangling from Java). */
object CertBridge {

    class MdPem(
        @JvmField val certPem: ByteArray,
        @JvmField val keyPem: ByteArray,
        @JvmField val subject: String
    )

    class ExtractOutcome(
        @JvmField val success: Boolean,
        @JvmField val status: AaCertStatus,
        @JvmField val message: String
    )

    @JvmStatic
    fun extract(context: Context, forceReextract: Boolean): ExtractOutcome {
        val result = AaCertStore.ensureGearheadIdentityExtracted(context, forceReextract)
        return result.fold(
            onSuccess = { st ->
                ExtractOutcome(
                    success = true,
                    status = st,
                    message = st.lastMessage.ifBlank { "Certificat CarService extrait" }
                )
            },
            onFailure = { err ->
                ExtractOutcome(
                    success = false,
                    status = AaCertStore.getStatus(context),
                    message = err.message ?: "Échec de l'extraction"
                )
            }
        )
    }

    @JvmStatic
    fun status(context: Context): AaCertStatus = AaCertStore.getStatus(context)

    @JvmStatic
    fun hasValidExtractedMd(context: Context): Boolean = AaCertStore.loadCredentials(context) != null

    /**
     * Ensures Gearhead CarService identity is extracted into filesDir/aa_certs and returns
     * PEM bytes ready for Relay.Keys (md_cert + gal_ca chain, PKCS#8 md_key), or null on failure.
     */
    @JvmStatic
    fun loadExtractedMdPem(context: Context): MdPem? {
        AaCertStore.ensureGearheadIdentityExtracted(context, forceReextract = false)
        val creds = AaCertStore.loadCredentials(context) ?: return null
        val dir = AaCertStore.certDir(context)
        val certFile = File(dir, AaCertSlot.MD_CERT.fileName)
        val keyFile = File(dir, AaCertSlot.MD_KEY.fileName)
        if (!certFile.exists() || !keyFile.exists()) return null

        val rawCert = certFile.readBytes()
        val caFile = File(dir, AaCertSlot.GAL_CA.fileName)
        val certChainPem = buildCertChainPem(rawCert, if (caFile.exists()) caFile.readBytes() else null)

        val rawKey = keyFile.readBytes()
        val keyPem = if (String(rawKey, Charsets.US_ASCII).contains("-----BEGIN PRIVATE KEY-----")) {
            rawKey
        } else {
            val b64 = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
                .encodeToString(creds.mdPrivateKey.encoded)
            "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n".toByteArray(Charsets.US_ASCII)
        }

        val subject = creds.mdCertChain.firstOrNull()?.subjectX500Principal?.name.orEmpty()
        return MdPem(certChainPem, keyPem, subject)
    }

    internal fun buildCertChainPem(mdCertPem: ByteArray, galCaPem: ByteArray?): ByteArray {
        if (galCaPem == null || galCaPem.isEmpty()) return mdCertPem
        val mdCerts = runCatching { AaCertStore.parseCertificatesPem(mdCertPem) }.getOrDefault(emptyList())
        val caCert = runCatching { AaCertStore.parseCertificatesPem(galCaPem).firstOrNull() }.getOrNull()
            ?: return mdCertPem
        if (mdCerts.any { it.subjectX500Principal == caCert.subjectX500Principal }) {
            return mdCertPem
        }
        return ByteArrayOutputStream(mdCertPem.size + galCaPem.size + 2).apply {
            write(mdCertPem)
            if (mdCertPem.isNotEmpty() && mdCertPem.last() != '\n'.code.toByte()) {
                write('\n'.code)
            }
            write(galCaPem)
        }.toByteArray()
    }
}
