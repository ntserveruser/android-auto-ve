package com.aaproxy.ev.protocol

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class ExtractedKeyBundle(
    val certPem: ByteArray,
    val keyPkcs8Pem: ByteArray,
    val caPem: ByteArray,
    val subject: String,
    val modulusBits: Int
)

/**
 * Pure Kotlin port of Android Auto (com.google.android.projection.gearhead) CarService RSA private-key
 * extractor. Scans Gearhead DEX payloads offline on the tablet with zero external binaries/frida.
 */
object GearheadKeyExtractor {

    const val GEARHEAD_PACKAGE = "com.google.android.projection.gearhead"

    private val PEM_BEGIN = "-----BEGIN CERTIFICATE-----".toByteArray(Charsets.US_ASCII)
    private val PEM_END = "-----END CERTIFICATE-----".toByteArray(Charsets.US_ASCII)

    private const val B64_SKIP = -1
    private const val B64_EQUALS = -2

    private val AOSP_DECODE = intArrayOf(
        -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
        -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
        -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 62, -1, -1, -1, 63,
        52, 53, 54, 55, 56, 57, 58, 59, 60, 61, -1, -1, -1, -2, -1, -1,
        -1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14,
        15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, -1, -1, -1, -1, -1,
        -1, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40,
        41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, -1, -1, -1, -1, -1
    )

    private data class CertCandidate(
        val pem: ByteArray,
        val der: ByteArray?,
        val subject: String,
        val isGal: Boolean
    )

    private data class ByteArrayPayload(
        val offset: Int,
        val size: Int,
        val data: ByteArray
    )

    fun extractFromInstalledGearhead(context: Context): Result<ExtractedKeyBundle> {
        val pm = context.packageManager
        val appInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(GEARHEAD_PACKAGE, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(GEARHEAD_PACKAGE, 0)
            }
        }.getOrElse {
            return Result.failure(IllegalStateException("Android Auto ($GEARHEAD_PACKAGE) introuvable sur la tablette"))
        }

        val apkPaths = buildList {
            appInfo.sourceDir?.let { add(it) }
            appInfo.splitSourceDirs?.forEach { add(it) }
        }.distinct()

        if (apkPaths.isEmpty()) {
            return Result.failure(IllegalStateException("Aucun fichier APK trouvé pour $GEARHEAD_PACKAGE"))
        }

        val dexBlobs = mutableListOf<Pair<String, ByteArray>>()
        val tempFiles = mutableListOf<File>()
        try {
            for (path in apkPaths) {
                val directFile = File(path)
                val readableFile = if (directFile.exists() && directFile.canRead()) {
                    directFile
                } else {
                    copyViaRoot(context.cacheDir, directFile)?.also { tempFiles += it }
                }
                if (readableFile != null) {
                    loadDexBlobsFromZipBytes(readableFile.readBytes(), readableFile.name, 2, dexBlobs)
                }
            }
        } finally {
            tempFiles.forEach { runCatching { it.delete() } }
        }

        if (dexBlobs.isEmpty()) {
            return Result.failure(IllegalStateException("Impossible de lire classes*.dex depuis $GEARHEAD_PACKAGE"))
        }

        val bundle = extractFromDexBlobs(dexBlobs)
            ?: return Result.failure(IllegalStateException("Clé RSA CarService non trouvée dans ${dexBlobs.size} DEX de Gearhead"))
        return Result.success(bundle)
    }

    fun extractFromDexBlobs(dexBlobs: List<Pair<String, ByteArray>>): ExtractedKeyBundle? {
        val certs = mutableListOf<CertCandidate>()
        val seenPem = HashSet<String>()

        for ((_, dex) in dexBlobs) {
            for (pem in findCertStrings(dex)) {
                val key = String(pem, Charsets.US_ASCII)
                if (!seenPem.add(key)) continue
                val der = decodePemDer(pem)
                val x509 = der?.let { parseX509OrNull(it) }
                val subject = x509?.subjectX500Principal?.name.orEmpty()
                val isGal = subject.contains("Google Automotive Link", ignoreCase = true)
                certs += CertCandidate(pem = pem, der = der, subject = subject, isGal = isGal)
            }
        }

        val galCerts = certs.filter { it.isGal && !it.subject.contains("CarService", ignoreCase = true) }
        val carCerts = certs.filter { !it.isGal }
        if (carCerts.isEmpty() || galCerts.isEmpty()) return null

        val galPemBytes = galCerts.first().pem

        val adjacentPairs = mutableListOf<Pair<ByteArray, ByteArray>>()
        val seenPairs = HashSet<Int>()
        val allSalts = mutableListOf<ByteArray>()
        val allCiphers = mutableListOf<ByteArray>()

        for ((_, dex) in dexBlobs) {
            val arrays = findByteArrays(dex)
            val byOffset = arrays.associateBy { it.offset }
            for (arr in arrays) {
                if (arr.size == 256) allSalts += arr.data
                if (arr.size >= 512 && arr.size % 16 == 0) allCiphers += arr.data

                for (delta in intArrayOf(8 + arr.size, 8 + arr.size + 2)) {
                    val nxt = byOffset[arr.offset + delta]
                    if (nxt != null && nxt.size >= 512 && nxt.size % 16 == 0) {
                        val hash = arr.data.contentHashCode() * 31 + nxt.data.contentHashCode()
                        if (seenPairs.add(hash)) {
                            adjacentPairs += (arr.data to nxt.data)
                        }
                    }
                }
            }
        }

        // Fast pass: adjacent (salt, cipher) pairs emitted back-to-back in <clinit>
        for ((salt, enc) in adjacentPairs) {
            for (car in carCerts) {
                tryExtract(salt, enc, car, galPemBytes)?.let { return it }
            }
        }

        // Brute-force fallback across all 256B salts and 16B-aligned >=512B blobs
        for (salt in allSalts) {
            for (enc in allCiphers) {
                for (car in carCerts) {
                    tryExtract(salt, enc, car, galPemBytes)?.let { return it }
                }
            }
        }
        return null
    }

    private fun tryExtract(
        salt: ByteArray,
        enc: ByteArray,
        car: CertCandidate,
        galPem: ByteArray
    ): ExtractedKeyBundle? {
        if (enc.size < 64 || enc.size % 16 != 0) return null
        val orders = arrayOf(car.pem to galPem, galPem to car.pem)

        for ((first, second) in orders) {
            val (key, iv) = deriveKeyMaterial(salt, first, second)
            // Cheap check on last block PKCS#7 padding via ECB before full CBC decrypt
            val lastPlain = decryptLastBlock(key, enc) ?: continue
            val pad = lastPlain[15].toInt() and 0xFF
            if (pad !in 1..16) continue

            val plainPadded = aesCbcDecrypt(key, iv, enc) ?: continue
            if (plainPadded.size <= pad) continue
            var padValid = true
            for (i in plainPadded.size - pad until plainPadded.size) {
                if ((plainPadded[i].toInt() and 0xFF) != pad) {
                    padValid = false
                    break
                }
            }
            if (!padValid) continue

            val plainLen = plainPadded.size - pad
            if (plainLen < 55) continue
            val mid = plainPadded.copyOfRange(28, plainLen - 26)
            val pkcs8Der = aospBase64Decode(mid) ?: continue

            val rsaKey = parseRsaPrivateKey(pkcs8Der) ?: continue
            if (rsaKey.primeP * rsaKey.primeQ != rsaKey.modulus) continue

            val certPub = car.der?.let { parseX509OrNull(it)?.publicKey as? RSAPublicKey }
            if (certPub != null && certPub.modulus != rsaKey.modulus) continue

            val keyPem = encodePem("PRIVATE KEY", pkcs8Der)
            val certPem = if (car.der != null) encodePem("CERTIFICATE", car.der) else car.pem
            return ExtractedKeyBundle(
                certPem = certPem,
                keyPkcs8Pem = keyPem,
                caPem = galPem,
                subject = car.subject.ifBlank { "Android Auto CarService" },
                modulusBits = rsaKey.modulus.bitLength()
            )
        }
        return null
    }

    fun deriveKeyMaterial(salt: ByteArray, cert1: ByteArray, cert2: ByteArray): Pair<ByteArray, ByteArray> {
        val buf = ByteArray(48)
        val tables = makeTables(salt)
        tweak(cert1, buf, tables)
        tweak(cert2, buf, tables)
        repeat(7) {
            tweak(buf, buf, tables)
        }
        return buf.copyOfRange(0, 32) to buf.copyOfRange(32, 48)
    }

    private fun makeTables(salt: ByteArray): Array<IntArray> {
        val n = salt.size
        return Array(48) { j ->
            val s = salt[j % n].toInt() and 0xFF
            IntArray(256) { v ->
                ((((v ushr 7) or (v + v)) + 33) xor s) and 0xFF
            }
        }
    }

    private fun tweak(src: ByteArray, buf: ByteArray, tables: Array<IntArray>) {
        // NOTE: Must re-read src[i] inside the inner loop because during self-mixing (src === buf),
        // earlier slots mutate src[i] in place before later slots read it.
        if (src === buf) {
            for (i in src.indices) {
                for (j in 0 until 48) {
                    val b = buf[j].toInt() and 0xFF
                    val s = src[i].toInt() and 0xFF
                    buf[j] = (tables[j][b] xor s).toByte()
                }
            }
        } else {
            for (raw in src) {
                val s = raw.toInt() and 0xFF
                for (j in 0 until 48) {
                    val b = buf[j].toInt() and 0xFF
                    buf[j] = (tables[j][b] xor s).toByte()
                }
            }
        }
    }

    fun aospBase64Decode(data: ByteArray): ByteArray? {
        val out = ByteArray(data.size * 3 / 4 + 16)
        var op = 0
        var state = 0
        var value = 0

        for (raw in data) {
            val c = raw.toInt() and 0xFF
            val d = if (c < 0x80) AOSP_DECODE[c] else B64_SKIP
            when (state) {
                0 -> {
                    if (d >= 0) {
                        value = d
                        state = 1
                    } else if (d != B64_SKIP) {
                        return null
                    }
                }
                1 -> {
                    if (d >= 0) {
                        value = (value shl 6) or d
                        state = 2
                    } else if (d != B64_SKIP) {
                        return null
                    }
                }
                2 -> {
                    if (d >= 0) {
                        value = (value shl 6) or d
                        state = 3
                    } else if (d == B64_EQUALS) {
                        out[op++] = (value shr 4).toByte()
                        state = 4
                    } else if (d != B64_SKIP) {
                        return null
                    }
                }
                3 -> {
                    if (d >= 0) {
                        value = (value shl 6) or d
                        out[op + 2] = (value and 0xFF).toByte()
                        out[op + 1] = ((value ushr 8) and 0xFF).toByte()
                        out[op] = ((value ushr 16) and 0xFF).toByte()
                        op += 3
                        state = 0
                    } else if (d == B64_EQUALS) {
                        out[op + 1] = ((value ushr 2) and 0xFF).toByte()
                        out[op] = ((value ushr 10) and 0xFF).toByte()
                        op += 2
                        state = 5
                    } else if (d != B64_SKIP) {
                        return null
                    }
                }
                4 -> {
                    if (d == B64_EQUALS) {
                        state = 5
                    } else if (d != B64_SKIP) {
                        return null
                    }
                }
                5 -> {
                    if (d != B64_SKIP) return null
                }
            }
        }
        return when (state) {
            1, 4 -> null
            2 -> {
                out[op++] = (value shr 4).toByte()
                out.copyOf(op)
            }
            3 -> {
                out[op] = ((value ushr 10) and 0xFF).toByte()
                out[op + 1] = ((value ushr 2) and 0xFF).toByte()
                op += 2
                out.copyOf(op)
            }
            else -> out.copyOf(op)
        }
    }

    private fun decryptLastBlock(key: ByteArray, enc: ByteArray): ByteArray? = runCatching {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        val dec = cipher.doFinal(enc, enc.size - 16, 16)
        val prevOffset = enc.size - 32
        for (i in 0 until 16) {
            dec[i] = (dec[i].toInt() xor enc[prevOffset + i].toInt()).toByte()
        }
        dec
    }.getOrNull()

    private fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, enc: ByteArray): ByteArray? = runCatching {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        cipher.doFinal(enc)
    }.getOrNull()

    private fun parseRsaPrivateKey(pkcs8Der: ByteArray): RSAPrivateCrtKey? = runCatching {
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der)) as? RSAPrivateCrtKey
    }.getOrNull()

    private fun parseX509OrNull(der: ByteArray): X509Certificate? = runCatching {
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as? X509Certificate
    }.getOrNull()

    private fun decodePemDer(pem: ByteArray): ByteArray? = runCatching {
        val text = String(pem, Charsets.US_ASCII)
        val b64 = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") }
            .joinToString("")
        aospBase64Decode(b64.toByteArray(Charsets.US_ASCII))
    }.getOrNull()

    private fun encodePem(label: String, der: ByteArray): ByteArray {
        val b64 = encodeBase64Mime(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n".toByteArray(Charsets.US_ASCII)
    }

    private fun encodeBase64Mime(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder((bytes.size * 4 / 3) + (bytes.size / 48) + 8)
        var lineLen = 0
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            val triplet = (b0 shl 16) or (b1 shl 8) or b2
            val chars = charArrayOf(
                alphabet[(triplet ushr 18) and 0x3F],
                alphabet[(triplet ushr 12) and 0x3F],
                if (hasB1) alphabet[(triplet ushr 6) and 0x3F] else '=',
                if (hasB2) alphabet[triplet and 0x3F] else '='
            )
            for (ch in chars) {
                if (lineLen == 64) {
                    sb.append('\n')
                    lineLen = 0
                }
                sb.append(ch)
                lineLen++
            }
            i += 3
        }
        return sb.toString()
    }

    private fun findCertStrings(dex: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var idx = 0
        while (idx <= dex.size - PEM_BEGIN.size) {
            val start = indexOfBytes(dex, PEM_BEGIN, idx)
            if (start < 0) break
            val end = indexOfBytes(dex, PEM_END, start + PEM_BEGIN.size)
            if (end < 0) {
                idx = start + PEM_BEGIN.size
                continue
            }
            var nul = end + PEM_END.size
            while (nul < dex.size && dex[nul] != 0.toByte() && nul - start < 16_384) {
                nul++
            }
            if (nul < dex.size && dex[nul] == 0.toByte()) {
                out += dex.copyOfRange(start, nul)
            }
            idx = end + PEM_END.size
        }
        return out
    }

    private fun findByteArrays(
        dex: ByteArray,
        minSize: Int = 64,
        maxSize: Int = 1 shl 20
    ): List<ByteArrayPayload> {
        val out = mutableListOf<ByteArrayPayload>()
        var off = 0
        val limit = dex.size - 8
        while (off <= limit) {
            if (dex[off] == 0x00.toByte() &&
                dex[off + 1] == 0x03.toByte() &&
                dex[off + 2] == 0x01.toByte() &&
                dex[off + 3] == 0x00.toByte()
            ) {
                val size = ByteBuffer.wrap(dex, off + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (size in minSize..maxSize && off + 8L + size.toLong() <= dex.size) {
                    out += ByteArrayPayload(off, size, dex.copyOfRange(off + 8, off + 8 + size))
                }
            }
            off += 2 // Dalvik payloads are 2-byte aligned
        }
        return out
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        outer@ for (i in fromIndex..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun loadDexBlobsFromZipBytes(
        zipBytes: ByteArray,
        prefix: String,
        depth: Int,
        out: MutableList<Pair<String, ByteArray>>
    ) {
        runCatching {
            ZipInputStream(BufferedInputStream(ByteArrayInputStream(zipBytes))).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name
                    val base = name.substringAfterLast('/')
                    if (isDexName(base)) {
                        val bytes = zis.readBytes()
                        if (bytes.size >= 4 &&
                            ((bytes[0] == 'd'.code.toByte() && bytes[1] == 'e'.code.toByte() && bytes[2] == 'x'.code.toByte()) ||
                                (bytes[0] == 'c'.code.toByte() && bytes[1] == 'd'.code.toByte() && bytes[2] == 'e'.code.toByte()))
                        ) {
                            out += "$prefix/$name" to bytes
                        }
                    } else if (depth > 0 && name.matches(Regex(".*\\.(apk|apks|apkm|xapk|zip|jar)$", RegexOption.IGNORE_CASE))) {
                        val nested = zis.readBytes()
                        loadDexBlobsFromZipBytes(nested, "$prefix/$name", depth - 1, out)
                    }
                    zis.closeEntry()
                }
            }
        }
    }

    private fun isDexName(base: String): Boolean =
        base.matches(Regex("classes(\\d+)?\\.dex"))

    private fun copyViaRoot(cacheDir: File, source: File): File? = runCatching {
        val tmp = File(cacheDir, "gh_extract_${System.currentTimeMillis()}_${source.name}")
        val cmd = "cp '${source.absolutePath}' '${tmp.absolutePath}' && chmod 644 '${tmp.absolutePath}'"
        val proc = ProcessBuilder("su").start()
        DataOutputStream(proc.outputStream).use { os ->
            os.writeBytes("$cmd\nexit\n")
            os.flush()
        }
        if (!proc.waitFor(8000L, TimeUnit.MILLISECONDS)) {
            proc.destroyForcibly()
            return null
        }
        if (proc.exitValue() == 0 && tmp.exists() && tmp.canRead()) tmp else {
            tmp.delete()
            null
        }
    }.getOrNull()
}
