package com.aaproxy.ev.protocol

import android.content.Context
import android.os.Environment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec

enum class AaCertSlot(val fileName: String, val label: String) {
    MD_CERT("md_cert.pem", "Certificat Téléphone/CarService (md_cert.pem)"),
    MD_KEY("md_key.pem", "Clé Privée CarService (md_key.pem)"),
    HU_CERT("hu_cert.pem", "Certificat Autoradio / DHU (hu_cert.pem)"),
    HU_KEY("hu_key.pem", "Clé Privée Autoradio / DHU (hu_key.pem)"),
    GAL_CA("gal_ca.pem", "Autorité Root GAL (gal_ca.pem)")
}

data class AaCertStatus(
    val hasMdCert: Boolean = false,
    val hasMdKey: Boolean = false,
    val hasHuCert: Boolean = false,
    val hasHuKey: Boolean = false,
    val mdSubject: String = "",
    val huSubject: String = "",
    val lastMessage: String = ""
) {
    val canRunTlsServer: Boolean get() = hasMdCert && hasMdKey
    val hasDedicatedHuClient: Boolean get() = hasHuCert && hasHuKey
}

data class AaTlsCredentials(
    val mdCertChain: Array<X509Certificate>,
    val mdPrivateKey: PrivateKey,
    val huCertChain: Array<X509Certificate>?,
    val huPrivateKey: PrivateKey?,
    val galCaCert: X509Certificate?
) {
    val hasDedicatedHuIdentity: Boolean
        get() = !huCertChain.isNullOrEmpty() && huPrivateKey != null
}

/**
 * Manages X.509 certificates and RSA private keys required for two-ended GAL TLSv1.2 MITM.
 * Automatically extracts md_cert + md_key from installed Gearhead APK when missing,
 * and imports PEM files (both PKCS#8 PRIVATE KEY and PKCS#1 RSA PRIVATE KEY) from SAF or Download.
 */
object AaCertStore {

    private const val DIR_NAME = "aa_certs"
    private val PEM_BLOCK_REGEX = Regex("-----BEGIN ([^-]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----")

    fun certDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    @Synchronized
    fun scanExternalDropDirectories(context: Context) {
        val dir = certDir(context)
        val candidates = listOfNotNull(
            runCatching {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "aa-proxy-certs")
            }.getOrNull(),
            File("/sdcard/Download/aa-proxy-certs"),
            File("/data/local/tmp/aa-certs"),
            File("/data/local/tmp"),
            File("/data/local/aa-runtime/certs")
        ).distinctBy { it.absolutePath }

        val aliasMap = mapOf(
            "md_cert.pem" to AaCertSlot.MD_CERT,
            "carservice_cert.pem" to AaCertSlot.MD_CERT,
            "md_key.pem" to AaCertSlot.MD_KEY,
            "carservice_key.pem" to AaCertSlot.MD_KEY,
            "hu_cert.pem" to AaCertSlot.HU_CERT,
            "dhu_cert.pem" to AaCertSlot.HU_CERT,
            "hu_key.pem" to AaCertSlot.HU_KEY,
            "dhu_key.pem" to AaCertSlot.HU_KEY,
            "gal_ca.pem" to AaCertSlot.GAL_CA,
            "galroot_cert.pem" to AaCertSlot.GAL_CA
        )

        for (srcDir in candidates) {
            if (!srcDir.exists() || !srcDir.isDirectory || !srcDir.canRead()) continue
            for ((srcName, slot) in aliasMap) {
                val srcFile = File(srcDir, srcName)
                val destFile = File(dir, slot.fileName)
                if (srcFile.exists() && srcFile.canRead() && !destFile.exists()) {
                    runCatching {
                        val bytes = srcFile.readBytes()
                        if (validateSlotBytes(slot, bytes)) {
                            destFile.writeBytes(bytes)
                            LowLevelEventLogger.log("TLS_CERT", "AUTO_IMPORT", "${slot.fileName} <- ${srcFile.absolutePath}")
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    fun ensureGearheadIdentityExtracted(context: Context, forceReextract: Boolean = false): Result<AaCertStatus> {
        scanExternalDropDirectories(context)
        val dir = certDir(context)
        val mdCertFile = File(dir, AaCertSlot.MD_CERT.fileName)
        val mdKeyFile = File(dir, AaCertSlot.MD_KEY.fileName)
        val galCaFile = File(dir, AaCertSlot.GAL_CA.fileName)

        if (!forceReextract && mdCertFile.exists() && mdKeyFile.exists()) {
            val loaded = loadCredentials(context)
            if (loaded != null) {
                return Result.success(getStatus(context, "Identité CarService prête (${loaded.mdCertChain.firstOrNull()?.subjectX500Principal?.name.orEmpty()})"))
            }
        }

        val extracted = GearheadKeyExtractor.extractFromInstalledGearhead(context)
        return extracted.map { bundle ->
            mdCertFile.writeBytes(bundle.certPem)
            mdKeyFile.writeBytes(bundle.keyPkcs8Pem)
            if (bundle.caPem.isNotEmpty()) {
                galCaFile.writeBytes(bundle.caPem)
            }
            LowLevelEventLogger.log(
                "TLS_CERT",
                "EXTRACTED",
                "Gearhead RSA-${bundle.modulusBits} CarService cert+key extracted (${bundle.subject})",
                syncImmediately = true
            )
            getStatus(context, "Clé CarService RSA-${bundle.modulusBits} extraite de Gearhead")
        }.onFailure { err ->
            LowLevelEventLogger.log("TLS_CERT", "EXTRACT_FAIL", err.message ?: "Extraction failed")
        }
    }

    @Synchronized
    fun importPem(context: Context, slot: AaCertSlot, rawBytes: ByteArray): Result<AaCertStatus> {
        if (!validateSlotBytes(slot, rawBytes)) {
            return Result.failure(IllegalArgumentException("Fichier PEM invalide pour ${slot.label}"))
        }
        val dir = certDir(context)
        File(dir, slot.fileName).writeBytes(rawBytes)
        LowLevelEventLogger.log("TLS_CERT", "IMPORT", "Imported ${slot.fileName} (${rawBytes.size}B)", syncImmediately = true)
        return Result.success(getStatus(context, "${slot.label} importé"))
    }

    fun getStatus(context: Context, message: String = ""): AaCertStatus {
        val dir = certDir(context)
        val mdCerts = runCatching { parseCertificatesPem(File(dir, AaCertSlot.MD_CERT.fileName).readBytes()) }.getOrNull()
        val mdKey = runCatching { parsePrivateKeyPem(File(dir, AaCertSlot.MD_KEY.fileName).readBytes()) }.getOrNull()
        val huCerts = runCatching { parseCertificatesPem(File(dir, AaCertSlot.HU_CERT.fileName).readBytes()) }.getOrNull()
        val huKey = runCatching { parsePrivateKeyPem(File(dir, AaCertSlot.HU_KEY.fileName).readBytes()) }.getOrNull()

        return AaCertStatus(
            hasMdCert = !mdCerts.isNullOrEmpty(),
            hasMdKey = mdKey != null,
            hasHuCert = !huCerts.isNullOrEmpty(),
            hasHuKey = huKey != null,
            mdSubject = mdCerts?.firstOrNull()?.subjectX500Principal?.name.orEmpty(),
            huSubject = huCerts?.firstOrNull()?.subjectX500Principal?.name.orEmpty(),
            lastMessage = message
        )
    }

    fun loadCredentials(context: Context): AaTlsCredentials? {
        val dir = certDir(context)
        val mdCerts = runCatching { parseCertificatesPem(File(dir, AaCertSlot.MD_CERT.fileName).readBytes()) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val mdKey = runCatching { parsePrivateKeyPem(File(dir, AaCertSlot.MD_KEY.fileName).readBytes()) }.getOrNull()
            ?: return null

        val mdPub = mdCerts.first().publicKey as? RSAPublicKey
        val mdPriv = mdKey as? RSAPrivateKey
        if (mdPub != null && mdPriv != null && mdPub.modulus != mdPriv.modulus) {
            LowLevelEventLogger.log(
                "TLS_CERT",
                "MD_KEY_MISMATCH",
                "md_cert modulus (${mdPub.modulus.bitLength()}b) != md_key modulus (${mdPriv.modulus.bitLength()}b) — forcing re-extraction",
                syncImmediately = true
            )
            return null
        }

        val galCa = runCatching {
            val bytes = File(dir, AaCertSlot.GAL_CA.fileName).takeIf { it.exists() }?.readBytes() ?: return@runCatching null
            parseCertificatesPem(bytes).firstOrNull()
        }.getOrNull()

        var huCerts = runCatching { parseCertificatesPem(File(dir, AaCertSlot.HU_CERT.fileName).readBytes()) }
            .getOrNull()?.takeIf { it.isNotEmpty() }
        var huKey = runCatching { parsePrivateKeyPem(File(dir, AaCertSlot.HU_KEY.fileName).readBytes()) }.getOrNull()
        if (huCerts != null && huKey != null) {
            val huPub = huCerts.first().publicKey as? RSAPublicKey
            val huPriv = huKey as? RSAPrivateKey
            if (huPub != null && huPriv != null && huPub.modulus != huPriv.modulus) {
                LowLevelEventLogger.log(
                    "TLS_CERT",
                    "HU_KEY_MISMATCH",
                    "hu_cert modulus != hu_key modulus — ignoring mismatched HU client pair",
                    syncImmediately = true
                )
                huCerts = null
                huKey = null
            }
        }

        val mdFullChain = if (galCa != null && mdCerts.none { it.subjectX500Principal == galCa.subjectX500Principal }) {
            (mdCerts + galCa).toTypedArray()
        } else {
            mdCerts.toTypedArray()
        }
        val huFullChain = if (huCerts != null) {
            if (galCa != null && huCerts.none { it.subjectX500Principal == galCa.subjectX500Principal }) {
                (huCerts + galCa).toTypedArray()
            } else {
                huCerts.toTypedArray()
            }
        } else {
            null
        }

        return AaTlsCredentials(
            mdCertChain = mdFullChain,
            mdPrivateKey = mdKey,
            huCertChain = huFullChain,
            huPrivateKey = huKey,
            galCaCert = galCa
        )
    }

    private fun validateSlotBytes(slot: AaCertSlot, rawBytes: ByteArray): Boolean {
        return when (slot) {
            AaCertSlot.MD_CERT, AaCertSlot.HU_CERT, AaCertSlot.GAL_CA ->
                runCatching { parseCertificatesPem(rawBytes).isNotEmpty() }.getOrDefault(false)
            AaCertSlot.MD_KEY, AaCertSlot.HU_KEY ->
                runCatching { parsePrivateKeyPem(rawBytes) != null }.getOrDefault(false)
        }
    }

    fun parseCertificatesPem(pemBytes: ByteArray): List<X509Certificate> {
        val text = String(pemBytes, Charsets.UTF_8)
        val cf = CertificateFactory.getInstance("X.509")
        val certs = mutableListOf<X509Certificate>()
        for (match in PEM_BLOCK_REGEX.findAll(text)) {
            if (!match.groupValues[1].contains("CERTIFICATE")) continue
            val b64 = match.groupValues[2].replace("\\s".toRegex(), "")
            val der = GearheadKeyExtractor.aospBase64Decode(b64.toByteArray(Charsets.US_ASCII)) ?: continue
            val cert = cf.generateCertificate(ByteArrayInputStream(der)) as? X509Certificate
            if (cert != null) certs += cert
        }
        return certs
    }

    fun parsePrivateKeyPem(pemBytes: ByteArray): PrivateKey? {
        val text = String(pemBytes, Charsets.UTF_8)
        for (match in PEM_BLOCK_REGEX.findAll(text)) {
            val label = match.groupValues[1].trim()
            val b64 = match.groupValues[2].replace("\\s".toRegex(), "")
            val der = GearheadKeyExtractor.aospBase64Decode(b64.toByteArray(Charsets.US_ASCII)) ?: continue
            val pkcs8Der = when {
                label == "PRIVATE KEY" -> der
                label == "RSA PRIVATE KEY" -> wrapPkcs1ToPkcs8(der)
                else -> continue
            }
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der))
        }
        return null
    }

    /**
     * Wraps a PKCS#1 RSAPrivateKey DER blob inside a PKCS#8 PrivateKeyInfo ASN.1 SEQUENCE.
     */
    fun wrapPkcs1ToPkcs8(pkcs1Der: ByteArray): ByteArray {
        val version = byteArrayOf(0x02, 0x01, 0x00) // INTEGER 0
        // AlgorithmIdentifier: OID 1.2.840.113549.1.1.1 (rsaEncryption) + NULL
        val algId = byteArrayOf(
            0x30, 0x0D,
            0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
            0x05, 0x00
        )
        val octetLen = encodeDerLength(pkcs1Der.size)
        val innerSize = version.size + algId.size + 1 + octetLen.size + pkcs1Der.size
        val seqLen = encodeDerLength(innerSize)
        return ByteArrayOutputStream(1 + seqLen.size + innerSize).apply {
            write(0x30)
            write(seqLen)
            write(version)
            write(algId)
            write(0x04)
            write(octetLen)
            write(pkcs1Der)
        }.toByteArray()
    }

    private fun encodeDerLength(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        len < 0x10000 -> byteArrayOf(0x82.toByte(), ((len ushr 8) and 0xFF).toByte(), (len and 0xFF).toByte())
        else -> byteArrayOf(
            0x83.toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte()
        )
    }
}
