package com.example.mybot

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.ExnessApiSigner
import com.example.mybot.core.common.ExnessAuthMode
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.network.ExnessWebSocketManager
import com.example.mybot.core.network.Mt5BridgeWebSocketManager
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.ExnessExchangeStrategy
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive 100% offline JVM test suite for v5.9.0:
 * 1. RFC-8032 Section 7.1 official Ed25519 test vectors (TV1, TV2, TV3) + tamper rejection
 * 2. ExnessApiSigner private key parser (PEM/Hex/Base64/Base64URL/DER), signed headers, Bearer mode & RFC-1123 Date
 * 3. ExnessWebSocketManager & Mt5BridgeWebSocketManager deterministic tick parsing & URL/frame builders
 * 4. ExnessExchangeStrategy end-to-end offline flows (OkHttp Interceptor mocks: access-point discovery,
 *    401 timestamp clock-sync auto-retry, flat & bid/ask candles + WS tail patching, snapshot positions & SL/TP,
 *    point_digits order precision + UUID idempotency, close DELETE, SL/TP POST/PATCH, unknown symbol guard, Demo engine)
 * 5. CredentialVault + CredentialSanitizer + DefaultAppLogger + DefaultSettingsRepository for EXNESS
 * 6. Parallel 3-platform invariants (BINANCE, EXNESS, MT5), AccountScopeKey isolation & MT5 Bridge WS diagnostics
 */
class ExnessDirectApiAndBridgeWsTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    companion object {
        // RFC-8032 Section 7.1 Official Test Vectors
        private const val TV1_SEED_HEX = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
        private const val TV1_PUB_HEX = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        private const val TV1_SIG_HEX =
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"

        private const val TV2_SEED_HEX = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"
        private const val TV2_PUB_HEX = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        private const val TV2_MSG_HEX = "72"
        private const val TV2_SIG_HEX =
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"

        private const val TV3_SEED_HEX = "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7"
        private const val TV3_PUB_HEX = "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025"
        private const val TV3_MSG_HEX = "af82"
        private const val TV3_SIG_HEX =
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"

        // Standard RFC-8410 ASN.1 PKCS#8 header prefix for 32-byte Ed25519 seed (16 bytes)
        private const val ED25519_PKCS8_PREFIX_HEX = "302e020100300506032b657004220420"
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }

    private fun buildEd25519Pkcs8Der(seedHex: String): ByteArray =
        hexToBytes(ED25519_PKCS8_PREFIX_HEX + seedHex)

    private fun buildEd25519Pkcs8Pem(seedHex: String): String {
        val b64 = Base64.getEncoder().encodeToString(buildEd25519Pkcs8Der(seedHex))
        return "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----"
    }

    private fun formatHttpDate(epochMs: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        return fmt.format(Date(epochMs))
    }

    private fun jsonResponse(
        request: Request,
        code: Int,
        body: String,
        dateHeader: String? = null
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .apply {
            if (dateHeader != null) header("Date", dateHeader)
        }
        .body(body.toResponseBody(jsonMedia))
        .build()

    private fun readRequestBody(request: Request): String {
        val body = request.body ?: return ""
        val buf = Buffer()
        body.writeTo(buf)
        return buf.readUtf8()
    }

    private fun buildOfflineClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()

    private fun buildRejectAllClient(): OkHttpClient = buildOfflineClient(
        Interceptor { chain ->
            throw IOException("Network disabled in offline test: ${chain.request().url}")
        }
    )

    private fun buildExnessStack(
        client: OkHttpClient,
        logger: DefaultAppLogger = DefaultAppLogger(isDebugBuild = true)
    ): Triple<ExnessExchangeStrategy, Mt5ExchangeStrategy, DefaultAppLogger> {
        val dispatchers = UnconfinedDispatchers()
        val analysis = DefaultAnalysisEngine()
        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
        val exness = ExnessExchangeStrategy(mt5, client, dispatchers, logger, analysis)
        return Triple(exness, mt5, logger)
    }

    // =========================================================================
    // 1. RFC-8032 SECTION 7.1 OFFICIAL ED25519 TEST VECTORS (TV1, TV2, TV3)
    // =========================================================================

    @Test
    fun ed25519Pure_matchesRfc8032Section71TestVectors1_2_3_bitForBit_andRejectsTampering() {
        data class Vector(
            val name: String,
            val seedHex: String,
            val expectedPubHex: String,
            val msgHex: String,
            val expectedSigHex: String
        )

        val vectors = listOf(
            Vector("TV1-empty", TV1_SEED_HEX, TV1_PUB_HEX, "", TV1_SIG_HEX),
            Vector("TV2-0x72", TV2_SEED_HEX, TV2_PUB_HEX, TV2_MSG_HEX, TV2_SIG_HEX),
            Vector("TV3-0xaf82", TV3_SEED_HEX, TV3_PUB_HEX, TV3_MSG_HEX, TV3_SIG_HEX)
        )

        for (tv in vectors) {
            val seed = hexToBytes(tv.seedHex)
            val msg = if (tv.msgHex.isEmpty()) ByteArray(0) else hexToBytes(tv.msgHex)

            val derivedPub = ExnessApiSigner.Ed25519Pure.publicKeyFromSeed(seed)
            assertEquals("${tv.name} public key mismatch", tv.expectedPubHex, bytesToHex(derivedPub))

            val sig = ExnessApiSigner.Ed25519Pure.sign(msg, seed)
            assertEquals("${tv.name} signature length must be 64", 64, sig.size)
            assertEquals("${tv.name} signature mismatch", tv.expectedSigHex, bytesToHex(sig))

            assertTrue("${tv.name} valid signature must verify", ExnessApiSigner.Ed25519Pure.verify(msg, sig, derivedPub))

            // Tampered message must fail verification
            val tamperedMsg = msg + byteArrayOf(0x01)
            assertFalse("${tv.name} tampered message must fail verify", ExnessApiSigner.Ed25519Pure.verify(tamperedMsg, sig, derivedPub))

            // Tampered signature (flip 1 bit in R and in S) must fail verification
            val tamperedSigR = sig.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
            val tamperedSigS = sig.copyOf().apply { this[63] = (this[63].toInt() xor 0x01).toByte() }
            assertFalse("${tv.name} tampered R must fail verify", ExnessApiSigner.Ed25519Pure.verify(msg, tamperedSigR, derivedPub))
            assertFalse("${tv.name} tampered S must fail verify", ExnessApiSigner.Ed25519Pure.verify(msg, tamperedSigS, derivedPub))

            // Wrong length signature / pubkey must fail safely without throwing
            assertFalse(ExnessApiSigner.Ed25519Pure.verify(msg, sig.copyOf(63), derivedPub))
            assertFalse(ExnessApiSigner.Ed25519Pure.verify(msg, sig, derivedPub.copyOf(31)))
        }
    }

    // =========================================================================
    // 2. ExnessApiSigner KEY PARSING, SIGNED HEADERS, BEARER & RFC-1123 DATE
    // =========================================================================

    @Test
    fun exnessApiSigner_parsePrivateKeySeed_supportsAllValidFormats_andRejectsInvalidInputsSafely() {
        val expectedSeed = hexToBytes(TV1_SEED_HEX)
        val expectedPub = hexToBytes(TV1_PUB_HEX)
        val expanded64 = expectedSeed + expectedPub

        // 1. PKCS#8 PEM (real newlines & escaped \n)
        val pem = buildEd25519Pkcs8Pem(TV1_SEED_HEX)
        val pemEscaped = pem.replace("\n", "\\n")
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(pem))
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(pemEscaped))

        // 2. 64-char hex (lowercase & uppercase) and 128-char hex (seed + pubkey)
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(TV1_SEED_HEX))
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(TV1_SEED_HEX.uppercase(Locale.US)))
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(TV1_SEED_HEX + TV1_PUB_HEX))

        // 3. Base64 32B, Base64 64B, Base64URL 32B (no padding), PKCS#8 DER Base64 (48B)
        val b64Seed32 = Base64.getEncoder().encodeToString(expectedSeed)
        val b64Expanded64 = Base64.getEncoder().encodeToString(expanded64)
        val b64UrlSeed32 = ExnessApiSigner.base64UrlNoPad(expectedSeed)
        val der48B64 = Base64.getEncoder().encodeToString(buildEd25519Pkcs8Der(TV1_SEED_HEX))

        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(b64Seed32))
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(b64Expanded64))
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(b64UrlSeed32))
        assertArrayEquals(expectedSeed, ExnessApiSigner.parsePrivateKeySeed(der48B64))

        // 4. Invalid / short / Bearer / RSA / Public Key PEM must safely return null
        val fakeRsaDer = ByteArray(64) { 0x30.toByte() }.apply {
            // OID 1.2.840.113549.1.1.1 (rsaEncryption) instead of Ed25519 OID
            val rsaOid = hexToBytes("06092a864886f70d010101")
            System.arraycopy(rsaOid, 0, this, 4, rsaOid.size)
        }
        val fakeRsaPem = "-----BEGIN PRIVATE KEY-----\n${Base64.getEncoder().encodeToString(fakeRsaDer)}\n-----END PRIVATE KEY-----"
        val publicKeyPem = "-----BEGIN PUBLIC KEY-----\n${Base64.getEncoder().encodeToString(expectedPub)}\n-----END PUBLIC KEY-----"

        val invalidInputs = listOf(
            "",
            "   ",
            "short_key",
            "Bearer my_oauth_token_123456",
            "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz",
            Base64.getEncoder().encodeToString(ByteArray(16) { 0x01 }),
            fakeRsaPem,
            publicKeyPem,
            "-----BEGIN PRIVATE KEY-----\n!!!NOT_BASE64!!!\n-----END PRIVATE KEY-----"
        )
        for (bad in invalidInputs) {
            assertNull("Expected null seed for invalid input '$bad'", ExnessApiSigner.parsePrivateKeySeed(bad))
        }
    }

    @Test
    fun exnessApiSigner_buildSignedHeaders_buildAuthHeaders_andParseHttpDate_verifyCryptographically() {
        assertEquals(1_000L, ExnessApiSigner.TIMESTAMP_SAFETY_MARGIN_MS)
        assertEquals(ExnessApiSigner.sha256Base64Url(""), ExnessApiSigner.EMPTY_BODY_HASH)
        assertEquals("47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU", ExnessApiSigner.EMPTY_BODY_HASH)

        val seed = hexToBytes(TV1_SEED_HEX)
        val pubKey = hexToBytes(TV1_PUB_HEX)
        val nowMs = 1_766_329_000_000L
        val offsetMs = 2_500L
        val path = "/v1/trading/accounts/12345678/positions"
        val body = """{"instrument":"XAUUSD","side":"buy","volume":"0.10"}"""
        val idemp = "550e8400-e29b-41d4-a716-446655440000"

        val headers = ExnessApiSigner.buildSignedHeaders(
            apiKey = "exn_key_alpha",
            privateKeySeed32 = seed,
            method = "post",
            pathWithQuery = path,
            body = body,
            idempotencyKey = idemp,
            nowMs = nowMs,
            clockOffsetMs = offsetMs
        )

        assertEquals(
            setOf("EXN-API-KEY", "EXN-TIMESTAMP", "EXN-SIGN-VERSION", "EXN-IDEMPOTENCY-KEY", "EXN-DATA", "EXN-SIGN"),
            headers.keys
        )
        val expectedTs = nowMs + offsetMs - ExnessApiSigner.TIMESTAMP_SAFETY_MARGIN_MS
        assertEquals("exn_key_alpha", headers["EXN-API-KEY"])
        assertEquals(expectedTs.toString(), headers["EXN-TIMESTAMP"])
        assertEquals("1", headers["EXN-SIGN-VERSION"])
        assertEquals(idemp, headers["EXN-IDEMPOTENCY-KEY"])

        val rawDataBytes = ExnessApiSigner.decodeBase64Flexible(headers["EXN-DATA"]!!)!!
        val rawDataJson = String(rawDataBytes, Charsets.UTF_8)
        assertFalse("EXN-DATA JSON must never escape forward slashes", rawDataJson.contains("\\/"))
        assertEquals(
            """{"api_key":"exn_key_alpha","idempotency_key":"$idemp","timestamp":$expectedTs,"sign_version":1,"method":"POST","path":"$path","body_hash":"${ExnessApiSigner.sha256Base64Url(body)}"}""",
            rawDataJson
        )

        val rawSigBytes = ExnessApiSigner.decodeBase64Flexible(headers["EXN-SIGN"]!!)!!
        assertEquals(64, rawSigBytes.size)
        assertTrue(
            "EXN-SIGN must cryptographically verify against raw EXN-DATA UTF-8 bytes",
            ExnessApiSigner.Ed25519Pure.verify(rawDataBytes, rawSigBytes, pubKey)
        )

        // buildAuthHeaders: Ed25519 signed mode vs Bearer mode (+ Idempotency-Key)
        val signedAuth = ExnessApiSigner.buildAuthHeaders(
            apiKey = "exn_key_alpha",
            apiSecret = buildEd25519Pkcs8Pem(TV1_SEED_HEX),
            method = "GET",
            pathWithQuery = "/v1/trading/accounts/12345678/snapshot",
            nowMs = nowMs
        )
        assertNotNull(signedAuth)
        assertTrue(signedAuth!!.containsKey("EXN-SIGN"))
        assertEquals(ExnessAuthMode.SIGNED_ED25519, ExnessApiSigner.detectAuthMode("exn_key_alpha", TV1_SEED_HEX))

        val bearerExplicit = ExnessApiSigner.buildAuthHeaders(
            apiKey = "ignored_when_explicit_bearer",
            apiSecret = "Bearer jwt_token_abc123",
            method = "POST",
            pathWithQuery = path,
            idempotencyKey = idemp
        )
        assertNotNull(bearerExplicit)
        assertEquals("Bearer jwt_token_abc123", bearerExplicit!!["Authorization"])
        assertEquals(idemp, bearerExplicit["Idempotency-Key"])
        assertEquals(ExnessAuthMode.BEARER_TOKEN, ExnessApiSigner.detectAuthMode("", "raw_bearer_token_99"))
        assertEquals(ExnessAuthMode.BEARER_TOKEN, ExnessApiSigner.detectAuthMode("any", "Bearer raw_bearer_token_99"))

        // Invalid combination (non-empty apiKey + invalid non-Ed25519 non-Bearer secret) -> null
        assertNull(ExnessApiSigner.buildAuthHeaders("exn_key", "not_a_valid_key", "GET", "/v1/test"))

        // RFC-1123 HTTP Date parsing
        val expectedEpoch = 1_797_863_400_000L // Mon, 21 Dec 2026 14:30:00 GMT
        assertEquals(expectedEpoch, ExnessApiSigner.parseHttpDateToEpochMs("Mon, 21 Dec 2026 14:30:00 GMT"))
        assertNull(ExnessApiSigner.parseHttpDateToEpochMs(null))
        assertNull(ExnessApiSigner.parseHttpDateToEpochMs(""))
        assertNull(ExnessApiSigner.parseHttpDateToEpochMs("not-a-date"))
    }

    // =========================================================================
    // 3. ExnessWebSocketManager & Mt5BridgeWebSocketManager PARSERS & URLS
    // =========================================================================

    @Test
    fun exnessWebSocketManager_parseExnessTickJson_andHelpers_handleNumericStringIsoAndInvalidFrames() {
        // Numeric bid/ask + ISO-8601 UTC with millis
        val tick1 = ExnessWebSocketManager.parseExnessTickJson(
            """{"instrument":"XAUUSD","bid":2651.20,"ask":2651.50,"timestamp":"2026-12-21T14:30:00.250Z"}"""
        )
        assertNotNull(tick1)
        assertEquals("XAUUSD", tick1!!.instrument)
        assertEquals("XAU/USD", tick1.canonicalSymbol)
        assertEquals(2651.20, tick1.bid, 1e-6)
        assertEquals(2651.50, tick1.ask, 1e-6)
        assertEquals(2651.35, tick1.mid, 1e-6)
        assertEquals(0.30, tick1.spread, 1e-6)
        assertEquals(1_797_863_400_250L, tick1.timestampMs)

        // String bid/ask + wrapped in data + epoch ms + lowercase broker suffix
        val tick2 = ExnessWebSocketManager.parseExnessTickJson(
            """{"data":{"instrument":"EURUSDm","bid":"1.08410","ask":"1.08425","time":1760000123456}}"""
        )
        assertNotNull(tick2)
        assertEquals("EUR/USD", tick2!!.canonicalSymbol)
        assertEquals(1.08410, tick2.bid, 1e-6)
        assertEquals(1.08425, tick2.ask, 1e-6)
        assertEquals(1_760_000_123_456L, tick2.timestampMs)

        // Index/commodity mapping (USOIL -> WTI/USD, USTEC -> NAS100) + epoch seconds -> ms
        val tick3 = ExnessWebSocketManager.parseExnessTickJson(
            """{"tick":{"symbol":"USOIL","bid":71.20,"ask":71.26,"timestamp":1760000500}}"""
        )
        assertNotNull(tick3)
        assertEquals("WTI/USD", tick3!!.canonicalSymbol)
        assertEquals(1_760_000_500_000L, tick3.timestampMs)
        assertEquals("NAS100", ExnessWebSocketManager.canonicalizeExnessInstrument("USTECm"))

        // Reject zero/negative/NaN/missing instrument quotes cleanly
        val invalidFrames = listOf(
            "",
            "not-json",
            "{}",
            """{"instrument":"","bid":2650.0,"ask":2650.5}""",
            """{"instrument":"XAUUSD","bid":0,"ask":2650.5}""",
            """{"instrument":"XAUUSD","bid":2650.0,"ask":-1.0}""",
            """{"instrument":"XAUUSD","bid":"NaN","ask":"2650.5"}""",
            """{"id":"ticks-1","code":200}"""
        )
        for (bad in invalidFrames) {
            assertNull("Expected null for invalid Exness tick: $bad", ExnessWebSocketManager.parseExnessTickJson(bad))
        }

        // WS origin, path & subscribe frame builders
        assertEquals("wss://ws.api.exness.com", ExnessWebSocketManager.toWsOrigin("https://ws.api.exness.com/"))
        assertEquals("ws://127.0.0.1:9000", ExnessWebSocketManager.toWsOrigin("http://127.0.0.1:9000/"))
        assertEquals("/v1/server-events/accounts/123456/ws/ticks", ExnessWebSocketManager.buildTicksPath(" 123456 "))

        val legacyFrame = JSONObject(ExnessWebSocketManager.buildLegacySubscribeFrame("ticks-1", listOf("XAUUSD")))
        assertEquals("ticks-1", legacyFrame.getString("id"))
        assertEquals("ticks", legacyFrame.getJSONObject("subscribe").getString("event"))
        assertEquals("XAUUSD", legacyFrame.getJSONObject("subscribe").getJSONArray("instruments").getString(0))

        val streamsFrame = JSONObject(ExnessWebSocketManager.buildStreamsSubscribeFrame(listOf("XAUUSD")))
        assertEquals("subscribe", streamsFrame.getString("type"))
        assertEquals("XAUUSD", streamsFrame.getJSONArray("streams").getJSONObject(0).getJSONArray("instruments").getString(0))
    }

    @Test
    fun mt5BridgeWebSocketManager_parseBridgeTickJson_andBuildWsUrl_workDeterministically() {
        val validTick = Mt5BridgeWebSocketManager.parseBridgeTickJson(
            """{"ok":true,"symbol":"XAU/USD","broker_symbol":"XAUUSDm","bid":2658.10,"ask":2658.36,"mid":2658.23,"spread":0.26,"time_ms":1760000999123,"source":"EXNESS_MT5_LIVE"}"""
        )
        assertNotNull(validTick)
        assertEquals("XAU/USD", validTick!!.symbol)
        assertEquals("XAUUSDm", validTick.brokerSymbol)
        assertEquals(2658.10, validTick.bid, 1e-6)
        assertEquals(2658.36, validTick.ask, 1e-6)
        assertEquals(2658.23, validTick.mid, 1e-6)
        assertEquals(0.26, validTick.spread, 1e-6)
        assertEquals(1_760_000_999_123L, validTick.timeMs)
        assertEquals("EXNESS_MT5_LIVE", validTick.source)

        // Reject ok=false, zero quotes, and malformed frames
        assertNull(Mt5BridgeWebSocketManager.parseBridgeTickJson("""{"ok":false,"symbol":"XAU/USD","error":"NO_TICK"}"""))
        assertNull(Mt5BridgeWebSocketManager.parseBridgeTickJson("""{"ok":true,"symbol":"XAU/USD","bid":0,"ask":0}"""))
        assertNull(Mt5BridgeWebSocketManager.parseBridgeTickJson("""{"ok":true,"bid":2650.0,"ask":2650.2}"""))
        assertNull(Mt5BridgeWebSocketManager.parseBridgeTickJson("not-json"))

        // buildWsUrl: http -> ws, https -> wss, encoded symbol & suffix, interval_ms clamped [50..5000]
        assertEquals(
            "ws://127.0.0.1:8787/ws/mt5/ticks?symbol=XAU%2FUSD&suffix=m&interval_ms=150",
            Mt5BridgeWebSocketManager.buildWsUrl("http://127.0.0.1:8787/", "XAU/USD", "m", 150)
        )
        assertEquals(
            "wss://vps.mybot.example/ws/mt5/ticks?symbol=EUR%2FUSD&suffix=c&interval_ms=50",
            Mt5BridgeWebSocketManager.buildWsUrl("https://vps.mybot.example/", "eur/usd", "c", 10)
        )
        assertEquals(
            "wss://vps.mybot.example/ws/mt5/ticks?symbol=NAS100&suffix=&interval_ms=5000",
            Mt5BridgeWebSocketManager.buildWsUrl("wss://vps.mybot.example", "NAS100", "", 20_000)
        )
        assertNull(Mt5BridgeWebSocketManager.buildWsUrl("", "XAU/USD"))

        val switchJson = JSONObject(Mt5BridgeWebSocketManager.buildSwitchSymbolFrame("eur/usd", "m"))
        assertEquals("EUR/USD", switchJson.getString("symbol"))
        assertEquals("m", switchJson.getString("suffix"))
    }

    // =========================================================================
    // 4. ExnessExchangeStrategy OFFLINE END-TO-END TESTS (OKHTTP MOCK)
    // =========================================================================

    @Test
    fun exnessExchangeStrategy_rejectsLeakedBinanceAndUnknownSymbols_neverReturns100() = runBlocking {
        val networkHits = AtomicInteger(0)
        val client = buildOfflineClient(
            Interceptor { chain ->
                networkHits.incrementAndGet()
                throw IOException("Unexpected HTTP call for unknown symbol: ${chain.request().url}")
            }
        )
        try {
            val (exness, _, _) = buildExnessStack(client)
            val creds = PlatformCredentials(
                apiKey = "exn_key_1",
                apiSecret = TV1_SEED_HEX,
                exnessAccountId = "100200300"
            )
            val badSymbols = listOf("CYS/USDT", "BTW/USDT", "CYSUSDT", "FAKECOIN", "", "   ")
            for (sym in badSymbols) {
                val pxRes = exness.fetchCurrentPrice(sym, MarketMode.FUTURES)
                assertTrue("fetchCurrentPrice('$sym') must fail", pxRes.isFailure)
                assertNotEquals(100.0, pxRes.getOrNull() ?: -1.0, 1e-6)
                assertEquals("EXNESS_UNKNOWN_SYMBOL", pxRes.errorOrNull()?.errorCode)

                val candleRes = exness.fetchCandles(sym, "15m", 60, MarketMode.FUTURES)
                assertTrue("fetchCandles('$sym') must fail", candleRes.isFailure)
                assertEquals("EXNESS_UNKNOWN_SYMBOL", candleRes.errorOrNull()?.errorCode)

                val orderRes = exness.executeOrder(
                    env = AccountEnv.MAINNET,
                    creds = creds,
                    symbol = sym,
                    side = TradeSide.LONG,
                    amount = 0.01,
                    marketMode = MarketMode.FUTURES,
                    leverage = 100,
                    livePrice = 100.0,
                    isClose = false
                )
                assertTrue("executeOrder('$sym') must fail", orderRes.isFailure)
                assertEquals("EXNESS_UNKNOWN_SYMBOL", orderRes.errorOrNull()?.errorCode)

                val sltpOrderRes = exness.openPositionWithSlTp(
                    creds = creds,
                    symbol = sym,
                    side = TradeSide.LONG,
                    volume = 0.01,
                    stopLoss = 95.0,
                    takeProfit = 110.0
                )
                assertTrue("openPositionWithSlTp('$sym') must fail", sltpOrderRes.isFailure)
                assertEquals("EXNESS_UNKNOWN_SYMBOL", sltpOrderRes.errorOrNull()?.errorCode)
            }
            assertEquals("Rejected symbols must trigger 0 outbound HTTP calls", 0, networkHits.get())
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun exnessExchangeStrategy_verifyCredentials_validatesSignedHeaders_retriesOnceOn401ClockSkew_andRejectsInvalidKey() = runBlocking {
        val pubKey = hexToBytes(TV1_PUB_HEX)
        val serverDriftMs = 20_000L
        val accessPointAttempts = AtomicInteger(0)
        val seenHosts = CopyOnWriteArrayList<String>()
        val seenAccessPointTimestamps = CopyOnWriteArrayList<Long>()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                seenHosts.add(req.url.host)

                // Every Exness request must carry valid RFC-8032 Ed25519 EXN-* headers
                assertEquals("exn_live_key", req.header("EXN-API-KEY"))
                assertEquals("1", req.header("EXN-SIGN-VERSION"))
                val ts = req.header("EXN-TIMESTAMP")?.toLongOrNull()
                assertNotNull("EXN-TIMESTAMP must be numeric", ts)
                val exnData = ExnessApiSigner.decodeBase64Flexible(req.header("EXN-DATA")!!)!!
                val exnSign = ExnessApiSigner.decodeBase64Flexible(req.header("EXN-SIGN")!!)!!
                assertTrue(
                    "Mock server verified Ed25519 signature for $path",
                    ExnessApiSigner.Ed25519Pure.verify(exnData, exnSign, pubKey)
                )

                val serverNowMs = System.currentTimeMillis() + serverDriftMs
                val serverDateHeader = formatHttpDate(serverNowMs)

                when {
                    path == "/v1/trading/access-point" -> {
                        val attempt = accessPointAttempts.incrementAndGet()
                        seenAccessPointTimestamps.add(ts!!)
                        if (attempt == 1) {
                            // First attempt fails 401 with code 1000 & timestamp tolerance error + Date header
                            jsonResponse(
                                req,
                                401,
                                """{"code":1000,"error_message":"timestamp out of tolerance"}""",
                                dateHeader = serverDateHeader
                            )
                        } else {
                            jsonResponse(
                                req,
                                200,
                                """{"access_point":"https://trading-eu.api.exness.com","ws_access_point":"wss://ws-eu.api.exness.com"}""",
                                dateHeader = serverDateHeader
                            )
                        }
                    }
                    req.url.host == "trading-eu.api.exness.com" && path.endsWith("/account") -> {
                        jsonResponse(
                            req,
                            200,
                            """{"account_id":"10203040","currency":"USD","leverage":200,"trading_allowed":true}""",
                            dateHeader = serverDateHeader
                        )
                    }
                    req.url.host == "trading-eu.api.exness.com" && path.endsWith("/snapshot") -> {
                        jsonResponse(
                            req,
                            200,
                            """
                            {
                              "account_state": {
                                "account_id": "10203040",
                                "currency": "USD",
                                "balance": 5420.50,
                                "equity": 5510.75,
                                "used_margin": 180.00,
                                "free_margin": 5330.75,
                                "leverage": 200,
                                "trading_allowed": true
                              },
                              "positions": [],
                              "orders": []
                            }
                            """.trimIndent(),
                            dateHeader = serverDateHeader
                        )
                    }
                    req.url.host == "trading-eu.api.exness.com" && path.endsWith("/instruments") -> {
                        jsonResponse(
                            req,
                            200,
                            """[{"instrument":"XAUUSD","point_digits":2},{"instrument":"EURUSD","point_digits":5}]""",
                            dateHeader = serverDateHeader
                        )
                    }
                    else -> jsonResponse(req, 404, """{"error":"unexpected ${req.url}"}""")
                }
            }
        )
        try {
            val (exness, _, _) = buildExnessStack(client)

            // 1. Invalid non-Ed25519 secret returns EXNESS_INVALID_PRIVATE_KEY cleanly with 0 HTTP calls
            val badRes = exness.verifyCredentials(
                AccountEnv.MAINNET,
                PlatformCredentials(
                    apiKey = "exn_live_key",
                    apiSecret = "invalid-non-ed25519-secret",
                    exnessAccountId = "10203040"
                )
            )
            assertTrue(badRes.isFailure)
            assertEquals("EXNESS_INVALID_PRIVATE_KEY", badRes.errorOrNull()?.errorCode)
            assertEquals(0, accessPointAttempts.get())

            // 2. Valid PEM Ed25519 key -> 1st access-point call returns 401 -> auto clock sync -> retries ONCE -> succeeds!
            val validCreds = PlatformCredentials(
                apiKey = "exn_live_key",
                apiSecret = buildEd25519Pkcs8Pem(TV1_SEED_HEX),
                exnessAccountId = "10203040"
            )
            val okRes = exness.verifyCredentials(AccountEnv.MAINNET, validCreds)
            assertTrue("Expected verifyCredentials to succeed after automatic 401 clock retry: $okRes", okRes.isSuccess)
            assertEquals("Access-point must be called exactly twice (initial 401 + 1 auto-retry)", 2, accessPointAttempts.get())
            assertTrue(
                "Retry EXN-TIMESTAMP must shift forward by calibrated ~20s offset",
                (seenAccessPointTimestamps[1] - seenAccessPointTimestamps[0]) >= 15_000L
            )
            assertTrue("Clock offset must be calibrated near +20s", exness.getClockOffsetMs() >= 15_000L)
            assertTrue("Discovered trading access-point host must be used for /account & /snapshot", seenHosts.contains("trading-eu.api.exness.com"))

            val (msg, balance) = okRes.getOrNull()!!
            assertEquals(5420.50, balance!!, 1e-6)
            assertTrue("Success message must contain formatted equity 5,510.75: $msg", msg.contains("5,510.75"))
            assertTrue("Success message must mention Ed25519: $msg", msg.contains("Ed25519"))
            assertTrue(exness.exnessApiConnected)
            assertEquals("wss://ws-eu.api.exness.com", exness.getActiveWsConnectionInfo()?.wsBaseUrl)

            // 3. Exness Demo (TESTNET with blank credentials) works out of the box
            val demoRes = exness.verifyCredentials(AccountEnv.TESTNET, PlatformCredentials())
            assertTrue(demoRes.isSuccess)
            assertEquals(10_000.0, demoRes.getOrNull()!!.second!!, 1e-6)
            val demoOrder = exness.executeOrder(
                env = AccountEnv.TESTNET,
                creds = PlatformCredentials(),
                symbol = "XAU/USD",
                side = TradeSide.LONG,
                amount = 0.05,
                marketMode = MarketMode.FUTURES,
                leverage = 100,
                livePrice = 2650.0,
                isClose = false
            )
            assertTrue("Exness Demo order must succeed seamlessly", demoOrder.isSuccess)
            assertTrue(demoOrder.getOrNull()!!.contains("Exness Demo Engine"))
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun exnessExchangeStrategy_fetchCandles_parsesFlatAndBidAskPayloads_mapsTimeframes_andPatchesWsTail() = runBlocking {
        // Verify full timeframe mapping 1m..1d -> M1..D1
        val tfExpected = mapOf(
            "1m" to "M1",
            "3m" to "M3",
            "5m" to "M5",
            "15m" to "M15",
            "30m" to "M30",
            "1h" to "H1",
            "4h" to "H4",
            "1d" to "D1"
        )
        for ((k, v) in tfExpected) {
            assertEquals(v, ExnessExchangeStrategy.mapExnessTimeframe(k))
        }

        val nowAligned = (System.currentTimeMillis() / 900_000L) * 900_000L
        var returnBidAskFormat = false
        val capturedTfParams = CopyOnWriteArrayList<String>()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path == "/v1/trading/access-point" ->
                        jsonResponse(req, 200, """{"access_point":"https://api.exness.com"}""")
                    path.contains("/candles") -> {
                        req.url.queryParameter("timeframe")?.let { capturedTfParams.add(it) }
                        // Return 24 valid bars intentionally out of order + 2 invalid <= 0 bars
                        val bars = mutableListOf<String>()
                        for (i in 23 downTo 0) {
                            val ts = nowAligned - (23 - i) * 900_000L
                            val px = 2640.0 + i * 0.5
                            if (!returnBidAskFormat) {
                                bars.add("""{"time":$ts,"open":$px,"high":${px + 1.0},"low":${px - 0.8},"close":${px + 0.4},"volume":250}""")
                            } else {
                                bars.add(
                                    """{"time":$ts,"bid":{"open":$px,"high":${px + 1.0},"low":${px - 0.8},"close":${px + 0.4}},"ask":{"open":${px + 0.4},"high":${px + 1.4},"low":${px - 0.4},"close":${px + 0.8}},"volume":300}"""
                                )
                            }
                        }
                        // Invalid bars (<= 0) must be rejected
                        bars.add("""{"time":${nowAligned + 60_000L},"open":0.0,"high":2660.0,"low":2640.0,"close":2650.0,"volume":10}""")
                        bars.add("""{"time":${nowAligned + 120_000L},"open":2650.0,"high":2660.0,"low":-1.0,"close":2655.0,"volume":10}""")
                        jsonResponse(req, 200, """{"candles":[${bars.joinToString(",")}]}""")
                    }
                    else -> jsonResponse(req, 404, """{}""")
                }
            }
        )
        try {
            val (exness, _, _) = buildExnessStack(client)
            exness.configureCredentials(
                PlatformCredentials(
                    apiKey = "exn_key_candles",
                    apiSecret = TV1_SEED_HEX,
                    exnessAccountId = "10203040"
                )
            )

            // 1. Flat Candle JSON payload (15m -> M15)
            returnBidAskFormat = false
            val flatRes = exness.fetchCandles("XAU/USD", "15m", 50, MarketMode.FUTURES)
            assertTrue(flatRes.isSuccess)
            val flatCandles = flatRes.getOrNull()!!
            assertEquals("2 invalid <= 0 bars must be skipped leaving 24 valid bars", 24, flatCandles.size)
            assertTrue("Candles must be sorted strictly ascending", flatCandles.zipWithNext().all { (a, b) -> a.timestampMs < b.timestampMs })
            assertEquals("M15", capturedTfParams.last())

            // 2. CandleBidAsk JSON payload (4h -> H4) + live WS quote tail patching
            returnBidAskFormat = true
            val liveWsBid = 2675.20
            val liveWsAsk = 2675.60
            val liveWsMid = (liveWsBid + liveWsAsk) * 0.5
            exness.updateLiveQuoteFromWs("XAUUSD", liveWsBid, liveWsAsk, System.currentTimeMillis())

            val bidAskRes = exness.fetchCandles("XAU/USD", "4h", 50, MarketMode.FUTURES)
            assertTrue(bidAskRes.isSuccess)
            val bidAskCandles = bidAskRes.getOrNull()!!
            assertEquals("H4", capturedTfParams.last())
            assertEquals("First bar open must average bid & ask (2640.0 + 2640.4)/2", 2640.2, bidAskCandles.first().open, 1e-6)
            assertEquals("Tail candle close must be patched to live WS mid", liveWsMid, bidAskCandles.last().close, 1e-6)
            assertTrue("Tail candle high must encompass live WS mid", bidAskCandles.last().high >= liveWsMid)

            // fetchCurrentPrice immediately returns live WS mid
            val livePx = exness.fetchCurrentPrice("XAU/USD", MarketMode.FUTURES)
            assertTrue(livePx.isSuccess)
            assertEquals(liveWsMid, livePx.getOrNull()!!, 1e-6)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun exnessExchangeStrategy_snapshotPositionsWallet_openOrderPrecision_slTpSync_andCloseDelete() = runBlocking {
        val capturedRequests = CopyOnWriteArrayList<Triple<String, String, String>>() // method, path, body
        val capturedIdempKeys = CopyOnWriteArrayList<String>()
        val patchShouldReturn404 = AtomicInteger(0)

        val snapshotJson = """
            {
              "account_state": {
                "account_id": "20406080",
                "currency": "USD",
                "balance": 12500.00,
                "equity": 12745.50,
                "used_margin": 420.00,
                "free_margin": 12325.50,
                "leverage": 200,
                "trading_allowed": true
              },
              "positions": [
                {
                  "position_id": "pos_9001",
                  "instrument": "XAUUSD",
                  "direction": "buy",
                  "volume": 0.15,
                  "open_price": 2642.50,
                  "current_price": 2655.00,
                  "open_time": "2026-12-21T10:00:00Z",
                  "state": "open"
                }
              ],
              "orders": [
                {
                  "order_id": "sltp_777",
                  "order_type": "sltp",
                  "state": "active",
                  "position_id": "pos_9001",
                  "stop_loss_price": 2630.25,
                  "take_profit_price": 2685.75
                }
              ]
            }
        """.trimIndent()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val method = req.method
                val path = req.url.encodedPath
                val body = readRequestBody(req)
                capturedRequests.add(Triple(method, path, body))
                req.header("EXN-IDEMPOTENCY-KEY")?.takeIf { it.isNotBlank() }?.let { capturedIdempKeys.add(it) }

                when {
                    path == "/v1/trading/access-point" ->
                        jsonResponse(req, 200, """{"access_point":"https://api.exness.com"}""")
                    path == "/v1/trading/accounts/20406080/snapshot" ->
                        jsonResponse(req, 200, snapshotJson)
                    path.endsWith("/instruments/EURUSD/conditions") ->
                        jsonResponse(req, 200, """{"point_digits":5}""")
                    path.endsWith("/instruments/XAUUSD/conditions") ->
                        jsonResponse(req, 200, """{"point_digits":2}""")
                    method == "POST" && path == "/v1/trading/accounts/20406080/positions" ->
                        jsonResponse(req, 200, """{"position_id":"pos_9002"}""")
                    method == "PATCH" && path == "/v1/trading/accounts/20406080/orders/sltp_777" -> {
                        if (patchShouldReturn404.get() > 0) {
                            jsonResponse(req, 404, """{"code":404,"error_message":"order not found"}""")
                        } else {
                            jsonResponse(req, 200, """{"order_id":"sltp_777"}""")
                        }
                    }
                    method == "POST" && path == "/v1/trading/accounts/20406080/orders" ->
                        jsonResponse(req, 200, """{"order_id":"sltp_888"}""")
                    method == "DELETE" && path == "/v1/trading/accounts/20406080/positions/pos_9001" ->
                        jsonResponse(req, 200, """{"closed":true}""")
                    else -> jsonResponse(req, 404, """{"error":"unhandled $method $path"}""")
                }
            }
        )
        try {
            val (exness, _, _) = buildExnessStack(client)
            val creds = PlatformCredentials(
                apiKey = "exn_key_trade",
                apiSecret = TV1_SEED_HEX,
                exnessAccountId = "20406080"
            )

            // 1. fetchWalletAssets & fetchOpenPositions parse snapshot + linked SL/TP orders
            val walletRes = exness.fetchWalletAssets(AccountEnv.MAINNET, creds, fallbackBalance = 0.0)
            assertTrue(walletRes.isSuccess)
            val (bal, assets) = walletRes.getOrNull()!!
            assertEquals(12_500.00, bal, 1e-6)
            assertEquals(1, assets.size)
            assertEquals("USD", assets.single().asset)
            assertEquals(12_325.50, assets.single().free, 1e-6)
            assertEquals(420.00, assets.single().locked, 1e-6)
            assertEquals(12_745.50, assets.single().usdValue, 1e-6)

            val posRes = exness.fetchOpenPositions(AccountEnv.MAINNET, creds)
            assertTrue(posRes.isSuccess)
            val pos = posRes.getOrNull()!!.single()
            assertEquals("exness_pos_9001", pos.id)
            assertEquals("XAU/USD", pos.symbol)
            assertEquals(TradeSide.LONG, pos.side)
            assertEquals(0.15, pos.amount, 1e-6)
            assertEquals(2642.50, pos.entryPrice, 1e-6)
            assertEquals(2655.00, pos.markPrice, 1e-6)
            assertEquals(2630.25, pos.stopLoss, 1e-6)
            assertEquals(2685.75, pos.takeProfit, 1e-6)
            assertEquals("sltp_777", pos.exchangeStopOrderId)
            assertTrue(pos.syncedFromExchange)

            // 2. openPositionWithSlTp respects point_digits=5 on EUR/USD + UUID EXN-IDEMPOTENCY-KEY
            val openRes = exness.openPositionWithSlTp(
                creds = creds,
                symbol = "EUR/USD",
                side = TradeSide.SHORT,
                volume = 0.25,
                stopLoss = 1.0912345,
                takeProfit = 1.0765432
            )
            assertTrue("openPositionWithSlTp must succeed: $openRes", openRes.isSuccess)
            val postPosReq = capturedRequests.last { it.first == "POST" && it.second.endsWith("/positions") }
            val postBody = JSONObject(postPosReq.third)
            assertEquals("EURUSD", postBody.getString("instrument"))
            assertEquals("sell", postBody.getString("side"))
            assertEquals("0.25", postBody.getString("volume"))
            assertEquals("1.09123", postBody.getString("stop_loss_price"))
            assertEquals("1.07654", postBody.getString("take_profit_price"))

            // 3. syncPositionSlTpOnBridge modifies existing linked sltp_777 via PATCH (point_digits=2 on XAU/USD)
            val patchRes = exness.syncPositionSlTpOnBridge(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "XAU/USD",
                side = TradeSide.LONG,
                stopLoss = 2642.556,
                takeProfit = 2690.124
            )
            assertTrue("SL/TP PATCH must succeed: $patchRes", patchRes.isSuccess)
            val patchReq = capturedRequests.last { it.first == "PATCH" && it.second.endsWith("/orders/sltp_777") }
            val patchBody = JSONObject(patchReq.third)
            assertEquals("2642.56", patchBody.getString("stop_loss_price"))
            assertEquals("2690.12", patchBody.getString("take_profit_price"))

            // 4. If PATCH returns 404 (order gone), syncPositionSlTpOnBridge automatically creates a new sltp order via POST
            patchShouldReturn404.set(1)
            val createSltpRes = exness.syncPositionSlTpOnBridge(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "XAU/USD",
                side = TradeSide.LONG,
                stopLoss = 2645.00,
                takeProfit = 2695.00
            )
            assertTrue("Fallback SL/TP POST must succeed: $createSltpRes", createSltpRes.isSuccess)
            val createOrderReq = capturedRequests.last { it.first == "POST" && it.second.endsWith("/orders") }
            val createBody = JSONObject(createOrderReq.third)
            assertEquals("sltp", createBody.getString("type"))
            assertEquals("pos_9001", createBody.getString("position_id"))
            assertEquals("2645.00", createBody.getString("stop_loss_price"))
            assertEquals("2695.00", createBody.getString("take_profit_price"))

            // 5. executeOrder(isClose = true) calls DELETE /v1/trading/accounts/{id}/positions/pos_9001
            val closeRes = exness.executeOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "XAU/USD",
                side = TradeSide.LONG,
                amount = 0.15,
                marketMode = MarketMode.FUTURES,
                leverage = 200,
                livePrice = 2655.0,
                isClose = true
            )
            assertTrue("Close position DELETE must succeed: $closeRes", closeRes.isSuccess)
            assertTrue(
                "Expected DELETE on /positions/pos_9001",
                capturedRequests.any { it.first == "DELETE" && it.second == "/v1/trading/accounts/20406080/positions/pos_9001" }
            )

            // Every mutating call sent a valid UUID EXN-IDEMPOTENCY-KEY
            assertTrue("Expected >= 4 mutating UUID idempotency keys", capturedIdempKeys.size >= 4)
            for (k in capturedIdempKeys) {
                assertNotNull("Expected valid UUID EXN-IDEMPOTENCY-KEY, got $k", UUID.fromString(k))
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 5. VAULT + SANITIZER + LOGGER + SETTINGS REPOSITORY (EXNESS)
    // =========================================================================

    @Test
    fun exnessSecurityStack_vaultEncryption_pemPreservation_logMasking_andSettingsValidation() = runBlocking {
        val pemSecret = buildEd25519Pkcs8Pem(TV1_SEED_HEX)
        val rawApiKey = "exn_prod_api_key_778899"
        val rawAccountId = "88776655"

        // 1. CredentialSanitizer preserves PEM block & strips invisible Unicode + surrounding quotes
        val dirtyPem = "  \"\u200B$pemSecret\uFEFF\"  "
        val sanitizedPem = CredentialSanitizer.sanitizeToken(dirtyPem)
        assertEquals(pemSecret, sanitizedPem)
        assertNotNull("Sanitized PEM must remain parseable by ExnessApiSigner", ExnessApiSigner.parsePrivateKeySeed(sanitizedPem))

        // 2. CredentialSanitizer + DefaultAppLogger mask EXN-API-KEY, EXN-SIGN, EXN-DATA, private_key & full PEM block
        val sensitiveDump =
            "EXN-API-KEY: $rawApiKey EXN-SIGN: sig_secret_abc123 EXN-DATA: data_secret_xyz789 private_key=priv_raw_555 $pemSecret"
        val maskedText = CredentialSanitizer.maskSensitiveText(sensitiveDump)
        assertFalse("Must mask EXN-API-KEY: $maskedText", maskedText.contains(rawApiKey))
        assertFalse("Must mask EXN-SIGN: $maskedText", maskedText.contains("sig_secret_abc123"))
        assertFalse("Must mask EXN-DATA: $maskedText", maskedText.contains("data_secret_xyz789"))
        assertFalse("Must mask private_key: $maskedText", maskedText.contains("priv_raw_555"))
        assertFalse("Must mask full PEM block: $maskedText", maskedText.contains("BEGIN PRIVATE KEY"))
        assertFalse("Must mask PEM body: $maskedText", maskedText.contains(Base64.getEncoder().encodeToString(buildEd25519Pkcs8Der(TV1_SEED_HEX)).take(16)))

        val logger = DefaultAppLogger(isDebugBuild = true)
        logger.e(
            feature = "EXNESS",
            layer = "AUTH",
            message = sensitiveDump,
            context = mapOf(
                "EXN-API-KEY" to "ctx_key_leak",
                "EXN-SIGN" to "ctx_sign_leak",
                "EXN-DATA" to "ctx_data_leak",
                "private_key" to "ctx_priv_leak",
                "accountId" to rawAccountId
            ),
            throwable = RuntimeException("Auth failed with $pemSecret")
        )
        val loggedLine = logger.logs.value.first().message
        for (secret in listOf(rawApiKey, "sig_secret_abc123", "data_secret_xyz789", "priv_raw_555", "BEGIN PRIVATE KEY", "ctx_key_leak", "ctx_sign_leak", "ctx_data_leak", "ctx_priv_leak")) {
            assertFalse("DefaultAppLogger leaked '$secret': $loggedLine", loggedLine.contains(secret))
        }
        assertTrue(loggedLine.contains("accountId=$rawAccountId"))

        // 3. CredentialVault encrypts & round-trips Exness fields cleanly without plaintext leak
        val vault = CredentialVault.inMemory(logger)
        val validCreds = PlatformCredentials(
            apiKey = rawApiKey,
            apiSecret = pemSecret,
            exnessAccountId = rawAccountId,
            exnessBaseUrl = "https://api.exness.com",
            exnessWsBaseUrl = "wss://ws.api.exness.com"
        )
        vault.saveCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET, validCreds)

        val memField = CredentialVault::class.java.getDeclaredField("memoryStore").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val memStore = memField.get(vault) as ConcurrentHashMap<String, String>
        val blob = memStore["cred_EXNESS_MAINNET"]!!
        assertFalse(blob.contains(rawApiKey))
        assertFalse(blob.contains("BEGIN PRIVATE KEY"))
        assertFalse(blob.contains(rawAccountId))

        val loaded = vault.loadCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET)
        assertEquals(rawApiKey, loaded.apiKey)
        assertEquals(pemSecret, loaded.apiSecret)
        assertEquals(rawAccountId, loaded.exnessAccountId)
        assertEquals("https://api.exness.com", loaded.exnessBaseUrl)
        assertEquals("wss://ws.api.exness.com", loaded.exnessWsBaseUrl)

        // 4. DefaultSettingsRepository validates EXNESS credentials cleanly & NEVER overwrites valid vault creds on failure
        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                when {
                    req.url.encodedPath == "/v1/trading/access-point" ->
                        jsonResponse(req, 200, """{"access_point":"https://api.exness.com"}""")
                    req.url.encodedPath.endsWith("/account") ->
                        jsonResponse(req, 200, """{"currency":"USD","leverage":200,"trading_allowed":true}""")
                    req.url.encodedPath.endsWith("/snapshot") ->
                        jsonResponse(req, 200, """{"account_state":{"balance":3000.0,"equity":3050.0,"leverage":200},"positions":[],"orders":[]}""")
                    req.url.encodedPath.endsWith("/instruments") ->
                        jsonResponse(req, 200, """[]""")
                    else -> jsonResponse(req, 404, """{}""")
                }
            }
        )
        try {
            val dispatchers = UnconfinedDispatchers()
            val analysis = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
            val exness = ExnessExchangeStrategy(mt5, client, dispatchers, logger, analysis)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, exness, mt5))
            val repo = DefaultSettingsRepository(vault, registry, dispatchers, logger)

            // Valid save succeeds
            val saveValid = repo.saveAndActivateCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET, validCreds, activate = false)
            assertTrue("Expected valid Exness save to succeed: $saveValid", saveValid.isSuccess)

            // Reject missing accountId without touching vault
            val badNoAcc = repo.saveAndActivateCredentials(
                TradingPlatform.EXNESS,
                AccountEnv.MAINNET,
                PlatformCredentials(apiKey = "other_key", apiSecret = TV2_SEED_HEX, exnessAccountId = ""),
                activate = false
            )
            assertTrue(badNoAcc.isFailure)
            assertEquals("EXNESS_MISSING_ACCOUNT_ID", badNoAcc.errorOrNull()?.errorCode)

            // Reject invalid non-Ed25519 secret without touching vault
            val badKey = repo.saveAndActivateCredentials(
                TradingPlatform.EXNESS,
                AccountEnv.MAINNET,
                PlatformCredentials(apiKey = "other_key", apiSecret = "garbage_not_ed25519", exnessAccountId = "99999999"),
                activate = false
            )
            assertTrue(badKey.isFailure)
            assertEquals("EXNESS_INVALID_PRIVATE_KEY", badKey.errorOrNull()?.errorCode)

            // Previously valid vault credentials MUST remain completely intact!
            val stillValid = vault.loadCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET)
            assertEquals(rawApiKey, stillValid.apiKey)
            assertEquals(pemSecret, stillValid.apiSecret)
            assertEquals(rawAccountId, stillValid.exnessAccountId)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 6. PARALLEL 3-PLATFORM & MT5 BRIDGE WS DIAGNOSTICS INVARIANTS
    // =========================================================================

    @Test
    fun threePlatformInvariants_scopeIsolation_andMt5BridgeWsDiagnostics() = runBlocking {
        // 1. TradingPlatform.entries == [BINANCE, EXNESS, MT5]
        assertEquals(
            listOf(TradingPlatform.BINANCE, TradingPlatform.EXNESS, TradingPlatform.MT5),
            TradingPlatform.entries
        )

        // 2. AccountScopeKey isolates EXNESS & MT5 accounts independently even when numeric IDs overlap
        val exnessScope = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = "shared_id_100", exnessAccountId = "55566677")
        )
        val mt5Scope = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5Login = "55566677", mt5Server = "Exness-MT5Real7", mt5BridgeUrl = "http://127.0.0.1:8787")
        )
        val binanceScope = AccountScopeKey.resolveAccountId(
            TradingPlatform.BINANCE,
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = "shared_id_100")
        )
        assertNotEquals("EXNESS and MT5 must NEVER share state scope", exnessScope, mt5Scope)
        assertNotEquals("EXNESS and BINANCE must NEVER share state scope", exnessScope, binanceScope)
        assertNotEquals("MT5 and BINANCE must NEVER share state scope", mt5Scope, binanceScope)

        // 3. Mt5ExchangeStrategy.updateLiveQuoteFromBridgeWs + setBridgeWsConnected(true)
        val client = buildRejectAllClient()
        try {
            val (_, mt5, _) = buildExnessStack(client)
            val bridgeUrl = "http://127.0.0.1:8787"
            val creds = PlatformCredentials(mt5BridgeUrl = bridgeUrl, exnessSymbolSuffix = "m")

            mt5.configureLiveFeedBridge(bridgeUrl = bridgeUrl, exnessSuffix = "m")
            mt5.setBridgeWsConnected(true)
            val tickTs = System.currentTimeMillis()
            mt5.updateLiveQuoteFromBridgeWs("XAU/USD", 2662.10, 2662.40, tickTs)

            val diag = mt5.getDiagnostics(creds, demoBalanceUsd = 10_000.0)
            assertTrue("bridgeConnected must be true", diag.bridgeConnected)
            assertTrue("bridgeWsConnected must be true", diag.bridgeWsConnected)
            assertTrue("exnessLiveFeedActive must be true", diag.exnessLiveFeedActive)
            assertEquals(0, diag.errorCode)
            assertEquals("EXNESS WS (150ms)", mt5.resolveLiveFeedBadge("XAU/USD"))

            val quote = mt5.getExnessQuoteSnapshot("XAU/USD")
            assertNotNull("Expected live Bridge WS quote snapshot", quote)
            assertTrue(quote!!.isLiveExness)
            assertEquals(2662.10, quote.bid, 1e-6)
            assertEquals(2662.40, quote.ask, 1e-6)
            assertEquals(0.30, quote.spread, 1e-6)
            assertEquals(tickTs, quote.timestampMs)

            val priceRes = mt5.fetchCurrentPrice("XAU/USD", MarketMode.FUTURES)
            assertTrue("Fresh 150ms Bridge WS tick must satisfy fetchCurrentPrice offline", priceRes.isSuccess)
            assertEquals(2662.25, priceRes.getOrNull()!!, 1e-6)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
