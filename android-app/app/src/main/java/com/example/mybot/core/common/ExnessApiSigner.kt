package com.example.mybot.core.common

import java.math.BigInteger
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin authentication and request-signing engine for the official Exness Public Trader API.
 *
 * Implements:
 * - RFC-8032 Ed25519 key derivation, signing, and verification using only `BigInteger` + `SHA-512`
 *   (zero `android.*` imports, zero third-party crypto dependencies, API 24-36 & pure JVM safe).
 * - Pure-Kotlin RFC-4648 Base64 & Base64URL (no-padding) codec (Android API 24-36 & pure JVM safe).
 * - Flexible Ed25519 private key parser supporting PKCS#8 PEM, raw 64/128-char hex, and Base64/Base64URL.
 * - Exact Exness signed-header payload serialization (`EXN-API-KEY`, `EXN-TIMESTAMP`, `EXN-SIGN-VERSION`,
 *   `EXN-IDEMPOTENCY-KEY`, `EXN-DATA`, `EXN-SIGN`) with asymmetric 1000ms timestamp safety margin.
 */
enum class ExnessAuthMode {
    SIGNED_ED25519,
    BEARER_TOKEN
}

object ExnessApiSigner {

    /**
     * Exness server clock window is strictly asymmetric (`0 <= server_now - signed_ts <= 3000ms`),
     * so subtracting 1000ms protects against minor local-clock lead while staying well inside 3000ms.
     */
    const val TIMESTAMP_SAFETY_MARGIN_MS: Long = 1_000L

    /** Base64URL (no padding) SHA-256 digest of the empty request body `""`. */
    val EMPTY_BODY_HASH: String = sha256Base64Url("")

    private const val BASE64URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val BASE64_DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in 0 until 26) {
            this['A'.code + i] = i
            this['a'.code + i] = 26 + i
        }
        for (i in 0 until 10) {
            this['0'.code + i] = 52 + i
        }
        this['+'.code] = 62
        this['-'.code] = 62
        this['/'.code] = 63
        this['_'.code] = 63
    }

    // Standard ASN.1 DER prefix inside PKCS#8 for Ed25519:
    // OID 1.3.101.112 (06 03 2b 65 70) followed by OCTET STRING(34) + OCTET STRING(32) (04 22 04 20)
    private val ED25519_PKCS8_MARKER = byteArrayOf(
        0x06, 0x03, 0x2B, 0x65, 0x70,
        0x04, 0x22, 0x04, 0x20
    )

    private val PEM_HEADER_FOOTER_REGEX = Regex("-----[A-Z0-9 ]+-----")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val HTTP_DATE_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
                isLenient = false
            }
    }

    /**
     * Pure-Kotlin RFC-4648 Section 5 Base64URL encoder without `=` padding (API 24+ & JVM safe).
     */
    fun base64UrlNoPad(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size * 4) + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i++].toInt() and 0xFF
            val hasB1 = i < bytes.size
            val b1 = if (hasB1) bytes[i++].toInt() and 0xFF else 0
            val hasB2 = i < bytes.size
            val b2 = if (hasB2) bytes[i++].toInt() and 0xFF else 0

            out.append(BASE64URL_ALPHABET[b0 ushr 2])
            out.append(BASE64URL_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) {
                out.append(BASE64URL_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            }
            if (hasB2) {
                out.append(BASE64URL_ALPHABET[b2 and 0x3F])
            }
        }
        return out.toString()
    }

    /**
     * Pure-Kotlin RFC-4648 decoder accepting both standard Base64 (`+`, `/`) and Base64URL (`-`, `_`),
     * with or without `=` padding. Returns `null` cleanly for malformed inputs.
     */
    fun decodeBase64Flexible(raw: String): ByteArray? {
        val noSpace = WHITESPACE_REGEX.replace(raw, "")
        if (noSpace.isEmpty()) return ByteArray(0)

        var end = noSpace.length
        var padCount = 0
        while (end > 0 && noSpace[end - 1] == '=') {
            end--
            padCount++
        }
        if (padCount > 2) return null
        if (padCount > 0 && noSpace.length % 4 != 0) return null

        val cleanLen = end
        val rem = cleanLen % 4
        if (rem == 1) return null

        val outLen = (cleanLen / 4) * 3 + when (rem) {
            2 -> 1
            3 -> 2
            else -> 0
        }
        val out = ByteArray(outLen)
        var outIdx = 0
        var i = 0
        while (i + 3 < cleanLen) {
            val c0 = decodeBase64Char(noSpace[i++])
            val c1 = decodeBase64Char(noSpace[i++])
            val c2 = decodeBase64Char(noSpace[i++])
            val c3 = decodeBase64Char(noSpace[i++])
            if (c0 < 0 || c1 < 0 || c2 < 0 || c3 < 0) return null
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            out[outIdx++] = (triple and 0xFF).toByte()
        }
        if (rem == 2) {
            val c0 = decodeBase64Char(noSpace[i++])
            val c1 = decodeBase64Char(noSpace[i])
            if (c0 < 0 || c1 < 0) return null
            val triple = (c0 shl 18) or (c1 shl 12)
            out[outIdx] = ((triple ushr 16) and 0xFF).toByte()
        } else if (rem == 3) {
            val c0 = decodeBase64Char(noSpace[i++])
            val c1 = decodeBase64Char(noSpace[i++])
            val c2 = decodeBase64Char(noSpace[i])
            if (c0 < 0 || c1 < 0 || c2 < 0) return null
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6)
            out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            out[outIdx] = ((triple ushr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Computes `Base64URL-no-pad(SHA-256(UTF-8(text)))`.
     */
    fun sha256Base64Url(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return base64UrlNoPad(digest)
    }

    /**
     * Parses an Ed25519 private key into its 32-byte RFC-8032 seed from:
     * 1. PKCS#8 PEM (`-----BEGIN PRIVATE KEY-----` ... `-----END PRIVATE KEY-----`)
     * 2. 64-char hex (32-byte seed) or 128-char hex (64-byte seed+pubkey -> takes first 32 bytes)
     * 3. Base64 / Base64URL decoding to 32 bytes, 64 bytes (seed+pubkey), or PKCS#8 DER (48+ bytes)
     *
     * Never throws; returns `null` if the input is not a valid Ed25519 private key.
     */
    fun parsePrivateKeySeed(rawSecret: String): ByteArray? {
        if (rawSecret.isBlank()) return null
        val normalized = rawSecret
            .replace("\\r", "\r")
            .replace("\\n", "\n")
            .trim()
        if (normalized.isEmpty()) return null
        if (normalized.startsWith("Bearer ", ignoreCase = true)) return null

        // 1. PKCS#8 PEM block
        if (normalized.contains("-----BEGIN", ignoreCase = true)) {
            if (!normalized.contains("PRIVATE KEY", ignoreCase = true)) return null
            val body = PEM_HEADER_FOOTER_REGEX.replace(normalized, "")
            val der = decodeBase64Flexible(body) ?: return null
            return try {
                extractSeedFromPkcs8Der(der)
            } finally {
                der.fill(0)
            }
        }

        val compact = WHITESPACE_REGEX.replace(normalized, "")

        // 2. Raw 64-char hex (32 bytes) or 128-char hex (64 bytes seed+pubkey)
        if ((compact.length == 64 || compact.length == 128) && isHexString(compact)) {
            val decoded = decodeHex(compact) ?: return null
            return try {
                decoded.copyOfRange(0, 32)
            } finally {
                decoded.fill(0)
            }
        }

        // 3. Base64 / Base64URL (32-byte seed, 64-byte expanded key, or PKCS#8 DER)
        val decoded = decodeBase64Flexible(compact) ?: return null
        return try {
            when {
                decoded.size == 32 -> decoded.copyOf()
                decoded.size == 64 -> decoded.copyOfRange(0, 32)
                decoded.size >= 48 -> extractSeedFromPkcs8Der(decoded)
                else -> null
            }
        } finally {
            decoded.fill(0)
        }
    }

    /**
     * Detects which Exness authentication mode applies for the supplied credential pair.
     */
    fun detectAuthMode(apiKey: String, apiSecret: String): ExnessAuthMode? {
        val cleanKey = apiKey.trim()
        val cleanSecret = apiSecret.trim()
        if (cleanSecret.isEmpty()) return null

        if (cleanKey.isNotEmpty()) {
            val seed = parsePrivateKeySeed(cleanSecret)
            if (seed != null) {
                seed.fill(0)
                return ExnessAuthMode.SIGNED_ED25519
            }
        }
        val isExplicitBearer = cleanSecret.startsWith("Bearer ", ignoreCase = true)
        if (cleanKey.isEmpty() || isExplicitBearer) {
            val token = extractBearerToken(cleanSecret)
            if (token.isNotEmpty()) return ExnessAuthMode.BEARER_TOKEN
        }
        return null
    }

    /**
     * Builds the exact 6 Exness Public Trader API Ed25519 signed headers matching `exness-sdk@0.2.3`.
     */
    fun buildSignedHeaders(
        apiKey: String,
        privateKeySeed32: ByteArray,
        method: String,
        pathWithQuery: String,
        body: String = "",
        idempotencyKey: String = "",
        nowMs: Long = System.currentTimeMillis(),
        clockOffsetMs: Long = 0L
    ): Map<String, String> {
        require(privateKeySeed32.size == 32) { "Ed25519 private key seed must be 32 bytes" }
        val timestamp = nowMs + clockOffsetMs - TIMESTAMP_SAFETY_MARGIN_MS
        val bodyHash = if (body.isEmpty()) EMPTY_BODY_HASH else sha256Base64Url(body)
        val normMethod = method.trim().uppercase(Locale.US)

        // Exact key order matching exness-sdk/dist/auth/signer.js (never escapes '/' like org.json does)
        val payloadJson = buildString(256) {
            append("{\"api_key\":\"")
            appendJsonEscaped(apiKey)
            append("\",\"idempotency_key\":\"")
            appendJsonEscaped(idempotencyKey)
            append("\",\"timestamp\":")
            append(timestamp)
            append(",\"sign_version\":1,\"method\":\"")
            appendJsonEscaped(normMethod)
            append("\",\"path\":\"")
            appendJsonEscaped(pathWithQuery)
            append("\",\"body_hash\":\"")
            appendJsonEscaped(bodyHash)
            append("\"}")
        }
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val signature = Ed25519Pure.sign(payloadBytes, privateKeySeed32)

        return linkedMapOf(
            "EXN-API-KEY" to apiKey,
            "EXN-TIMESTAMP" to timestamp.toString(),
            "EXN-SIGN-VERSION" to "1",
            "EXN-IDEMPOTENCY-KEY" to idempotencyKey,
            "EXN-DATA" to base64UrlNoPad(payloadBytes),
            "EXN-SIGN" to base64UrlNoPad(signature)
        )
    }

    /**
     * Builds Exness authentication headers automatically selecting Ed25519 signing when
     * `apiKey` + a valid Ed25519 private key are present, or `Authorization: Bearer ...`
     * when operating in Bearer token mode. Returns `null` if credentials are invalid/incomplete.
     */
    fun buildAuthHeaders(
        apiKey: String,
        apiSecret: String,
        method: String,
        pathWithQuery: String,
        body: String = "",
        idempotencyKey: String = "",
        nowMs: Long = System.currentTimeMillis(),
        clockOffsetMs: Long = 0L
    ): Map<String, String>? {
        val cleanKey = apiKey.trim()
        val cleanSecret = apiSecret.trim()
        if (cleanSecret.isEmpty()) return null

        if (cleanKey.isNotEmpty()) {
            val seed = parsePrivateKeySeed(cleanSecret)
            if (seed != null) {
                return try {
                    buildSignedHeaders(
                        apiKey = cleanKey,
                        privateKeySeed32 = seed,
                        method = method,
                        pathWithQuery = pathWithQuery,
                        body = body,
                        idempotencyKey = idempotencyKey,
                        nowMs = nowMs,
                        clockOffsetMs = clockOffsetMs
                    )
                } finally {
                    seed.fill(0)
                }
            }
        }

        val isExplicitBearer = cleanSecret.startsWith("Bearer ", ignoreCase = true)
        if (cleanKey.isEmpty() || isExplicitBearer) {
            val token = extractBearerToken(cleanSecret)
            if (token.isNotEmpty()) {
                val headers = LinkedHashMap<String, String>(2)
                headers["Authorization"] = "Bearer $token"
                if (idempotencyKey.isNotBlank()) {
                    headers["Idempotency-Key"] = idempotencyKey
                }
                return headers
            }
        }

        return null
    }

    /**
     * Parses an RFC-1123 HTTP `Date` response header (e.g. `Mon, 21 Dec 2026 14:30:00 GMT`)
     * into UTC epoch milliseconds for server-clock offset calibration. API 24+ safe.
     */
    fun parseHttpDateToEpochMs(dateHeader: String?): Long? {
        val clean = dateHeader?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return try {
            val fmt = HTTP_DATE_FORMAT.get() ?: SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
                isLenient = false
            }
            fmt.parse(clean)?.time
        } catch (_: Exception) {
            null
        }
    }

    private fun extractBearerToken(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
            trimmed.substring(7).trim()
        } else {
            trimmed
        }
    }

    private fun decodeBase64Char(ch: Char): Int {
        val code = ch.code
        return if (code < BASE64_DECODE_TABLE.size) BASE64_DECODE_TABLE[code] else -1
    }

    private fun isHexString(s: String): Boolean {
        for (ch in s) {
            val ok = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            if (!ok) return false
        }
        return true
    }

    private fun decodeHex(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            val hi = hexNibble(hex[i])
            val lo = hexNibble(hex[i + 1])
            if (hi < 0 || lo < 0) return null
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    private fun hexNibble(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'a'..'f' -> 10 + (ch.code - 'a'.code)
        in 'A'..'F' -> 10 + (ch.code - 'A'.code)
        else -> -1
    }

    private fun extractSeedFromPkcs8Der(der: ByteArray): ByteArray? {
        // Must start with ASN.1 SEQUENCE tag (0x30) and contain the Ed25519 OID + 32-byte OCTET STRING marker
        if (der.size < 48 || der[0] != 0x30.toByte()) return null
        val markerIdx = indexOfSubarray(der, ED25519_PKCS8_MARKER)
        if (markerIdx < 0) return null
        val seedStart = markerIdx + ED25519_PKCS8_MARKER.size
        if (seedStart + 32 > der.size) return null
        return der.copyOfRange(seedStart, seedStart + 32)
    }

    private fun indexOfSubarray(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        outer@ for (i in 0..limit) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun StringBuilder.appendJsonEscaped(value: String) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
    }

    /**
     * Pure-Kotlin RFC-8032 Ed25519 elliptic curve engine over Curve25519 (`-x^2 + y^2 = 1 + d*x^2*y^2 mod p`)
     * using complete extended twisted Edwards coordinates `(X, Y, Z, T)`.
     */
    object Ed25519Pure {
        private val ZERO = BigInteger.ZERO
        private val ONE = BigInteger.ONE
        private val TWO = BigInteger.valueOf(2)

        /** Field prime `p = 2^255 - 19`. */
        val P: BigInteger = ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

        /** Subgroup order `L = 2^252 + 27742317777372353535851937790883648493`. */
        val L: BigInteger = ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))

        /** Twisted Edwards curve parameter `d = -121665 * 121666^-1 mod p`. */
        val D: BigInteger = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)

        private val D2: BigInteger = D.shiftLeft(1).mod(P)

        /** Principal square root of `-1 mod p`: `2^((p - 1) / 4) mod p`. */
        private val SQRT_MINUS_ONE: BigInteger = TWO.modPow(P.subtract(ONE).shiftRight(2), P)

        private val P_PLUS_3_DIV_8: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)

        private data class ExtPoint(
            val x: BigInteger,
            val y: BigInteger,
            val z: BigInteger,
            val t: BigInteger
        )

        private val IDENTITY = ExtPoint(ZERO, ONE, ONE, ZERO)

        private val BASE_POINT: ExtPoint = run {
            val by = BigInteger.valueOf(4)
                .multiply(BigInteger.valueOf(5).modInverse(P))
                .mod(P)
            val bx = recoverX(by, sign = 0)
                ?: throw IllegalStateException("Failed to derive RFC-8032 Ed25519 base point")
            ExtPoint(bx, by, ONE, bx.multiply(by).mod(P))
        }

        /**
         * Derives the 32-byte RFC-8032 compressed Ed25519 public key from a 32-byte private seed.
         */
        fun publicKeyFromSeed(seed32: ByteArray): ByteArray {
            require(seed32.size == 32) { "Ed25519 seed must be 32 bytes, got ${seed32.size}" }
            val h = sha512(seed32)
            val aBytes = h.copyOfRange(0, 32)
            return try {
                clampScalarBytes(aBytes)
                val a = fromLittleEndian(aBytes)
                encodePoint(scalarMult(a, BASE_POINT))
            } finally {
                h.fill(0)
                aBytes.fill(0)
            }
        }

        /**
         * Produces a deterministic 64-byte RFC-8032 Ed25519 signature (`R || S`) for `message`.
         */
        fun sign(message: ByteArray, seed32: ByteArray): ByteArray {
            require(seed32.size == 32) { "Ed25519 seed must be 32 bytes, got ${seed32.size}" }
            val h = sha512(seed32)
            val aBytes = h.copyOfRange(0, 32)
            val prefix = h.copyOfRange(32, 64)
            return try {
                clampScalarBytes(aBytes)
                val a = fromLittleEndian(aBytes)
                val publicKeyA = encodePoint(scalarMult(a, BASE_POINT))

                val rHash = sha512(prefix, message)
                val r = fromLittleEndian(rHash).mod(L)
                rHash.fill(0)

                val rPointEncoded = encodePoint(scalarMult(r, BASE_POINT))
                val kHash = sha512(rPointEncoded, publicKeyA, message)
                val k = fromLittleEndian(kHash).mod(L)

                val s = r.add(k.multiply(a)).mod(L)
                val sEncoded = toLittleEndian32(s)

                val sig = ByteArray(64)
                System.arraycopy(rPointEncoded, 0, sig, 0, 32)
                System.arraycopy(sEncoded, 0, sig, 32, 32)
                sig
            } finally {
                h.fill(0)
                aBytes.fill(0)
                prefix.fill(0)
            }
        }

        /**
         * Verifies a 64-byte RFC-8032 Ed25519 signature against `message` and `publicKey32`.
         */
        fun verify(message: ByteArray, signature64: ByteArray, publicKey32: ByteArray): Boolean {
            if (signature64.size != 64 || publicKey32.size != 32) return false
            val rEncoded = signature64.copyOfRange(0, 32)
            val sEncoded = signature64.copyOfRange(32, 64)
            val s = fromLittleEndian(sEncoded)
            if (s >= L) return false

            val pointA = decodePoint(publicKey32) ?: return false
            val pointR = decodePoint(rEncoded) ?: return false
            val k = fromLittleEndian(sha512(rEncoded, publicKey32, message)).mod(L)

            val lhs = scalarMult(s, BASE_POINT)
            val rhs = pointAdd(pointR, scalarMult(k, pointA))
            return pointsEqual(lhs, rhs)
        }

        private fun clampScalarBytes(aBytes: ByteArray) {
            aBytes[0] = (aBytes[0].toInt() and 248).toByte()
            aBytes[31] = (aBytes[31].toInt() and 127).toByte()
            aBytes[31] = (aBytes[31].toInt() or 64).toByte()
        }

        private fun sha512(vararg parts: ByteArray): ByteArray {
            val md = MessageDigest.getInstance("SHA-512")
            for (part in parts) {
                md.update(part)
            }
            return md.digest()
        }

        private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
            if (y >= P || y.signum() < 0) return null
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(ONE).mod(P)
            val v = D.multiply(y2).add(ONE).mod(P)
            if (v.signum() == 0) return null

            val x2 = u.multiply(v.modInverse(P)).mod(P)
            if (x2.signum() == 0) {
                return if (sign == 1) null else ZERO
            }

            var x = x2.modPow(P_PLUS_3_DIV_8, P)
            if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
                x = x.multiply(SQRT_MINUS_ONE).mod(P)
                if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
                    return null
                }
            }
            if (x.testBit(0) != (sign == 1)) {
                x = P.subtract(x)
            }
            return x
        }

        // Complete unified twisted Edwards point addition for a = -1 (RFC-8032 Section 5.1.4)
        private fun pointAdd(p1: ExtPoint, p2: ExtPoint): ExtPoint {
            val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
            val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
            val c = p1.t.multiply(D2).multiply(p2.t).mod(P)
            val d = p1.z.shiftLeft(1).multiply(p2.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)

            val x3 = e.multiply(f).mod(P)
            val y3 = g.multiply(h).mod(P)
            val t3 = e.multiply(h).mod(P)
            val z3 = f.multiply(g).mod(P)
            return ExtPoint(x3, y3, z3, t3)
        }

        // Dedicated twisted Edwards point doubling for a = -1 (RFC-8032 Section 5.1.4)
        private fun pointDouble(pt: ExtPoint): ExtPoint {
            val a = pt.x.multiply(pt.x).mod(P)
            val b = pt.y.multiply(pt.y).mod(P)
            val c = pt.z.multiply(pt.z).shiftLeft(1).mod(P)
            val h = a.add(b).mod(P)
            val xySum = pt.x.add(pt.y)
            val e = h.subtract(xySum.multiply(xySum)).mod(P)
            val g = a.subtract(b).mod(P)
            val f = c.add(g).mod(P)

            val x3 = e.multiply(f).mod(P)
            val y3 = g.multiply(h).mod(P)
            val t3 = e.multiply(h).mod(P)
            val z3 = f.multiply(g).mod(P)
            return ExtPoint(x3, y3, z3, t3)
        }

        private fun scalarMult(scalar: BigInteger, point: ExtPoint): ExtPoint {
            var result = IDENTITY
            var addend = point
            val bits = scalar.bitLength()
            for (i in 0 until bits) {
                if (scalar.testBit(i)) {
                    result = pointAdd(result, addend)
                }
                addend = pointDouble(addend)
            }
            return result
        }

        private fun encodePoint(pt: ExtPoint): ByteArray {
            val zInv = pt.z.modInverse(P)
            val x = pt.x.multiply(zInv).mod(P)
            val y = pt.y.multiply(zInv).mod(P)
            val encoded = toLittleEndian32(y)
            if (x.testBit(0)) {
                encoded[31] = (encoded[31].toInt() or 0x80).toByte()
            }
            return encoded
        }

        private fun decodePoint(encoded32: ByteArray): ExtPoint? {
            if (encoded32.size != 32) return null
            val sign = (encoded32[31].toInt() ushr 7) and 1
            val yBytes = encoded32.copyOf()
            yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
            val y = fromLittleEndian(yBytes)
            val x = recoverX(y, sign) ?: return null
            return ExtPoint(x, y, ONE, x.multiply(y).mod(P))
        }

        private fun pointsEqual(p1: ExtPoint, p2: ExtPoint): Boolean {
            val xMatch = p1.x.multiply(p2.z).subtract(p2.x.multiply(p1.z)).mod(P).signum() == 0
            val yMatch = p1.y.multiply(p2.z).subtract(p2.y.multiply(p1.z)).mod(P).signum() == 0
            return xMatch && yMatch
        }

        private fun fromLittleEndian(bytes: ByteArray): BigInteger {
            if (bytes.isEmpty()) return ZERO
            val be = ByteArray(bytes.size)
            for (i in bytes.indices) {
                be[i] = bytes[bytes.lastIndex - i]
            }
            return BigInteger(1, be)
        }

        private fun toLittleEndian32(value: BigInteger): ByteArray {
            val out = ByteArray(32)
            val be = value.toByteArray()
            var outIdx = 0
            for (i in be.lastIndex downTo 0) {
                if (outIdx >= 32) break
                out[outIdx++] = be[i]
            }
            return out
        }
    }
}
