package com.example.mybot.core.storage

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.ExnessApiSigner
import com.example.mybot.core.common.ExnessAuthMode
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AuthStatusSnapshot
import com.example.mybot.core.contracts.EnvAuthInfo
import com.example.mybot.core.contracts.Mt5Diagnostics
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.RemoteCloudConfig
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.logging.DefaultAppLogger
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed Android Keystore AES-256-GCM credential vault + onboarding completion flag.
 *
 * Security hardening:
 * - Prefers dedicated StrongBox Secure Element on API 28+, gracefully falling back to TEE
 *   hardware-backed AndroidKeyStore (`quant_terminal_vault_key_v1`) with AES/GCM/NoPadding +
 *   random 12-byte IV prepended to the ciphertext inside MODE_PRIVATE SharedPreferences.
 * - Zero-fills every sensitive plaintext & intermediate crypto byte buffer in `finally` blocks
 *   so decrypted API keys/secrets do not linger in JVM heap memory.
 * - Uses in-memory AES-256-GCM fallback strictly for pure JVM unit tests (`prefs == null`).
 */
class CredentialVault(
    context: Context? = null,
    private val logger: AppLogger = DefaultAppLogger(isDebugBuild = false)
) {
    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "quant_terminal_vault_key_v1"
        private const val PREFS_NAME = "quant_secure_vault"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed_v1"
        private const val KEY_STRONGBOX_BACKED = "keystore_strongbox_backed_v1"
        private const val KEY_GUARDIAN_KEEP_ALIVE = "guardian_keep_alive_v1"
        private const val KEY_REMOTE_CLOUD_CONFIG = "remote_cloud_config_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val GCM_TAG_BITS = 128

        fun inMemory(logger: AppLogger = DefaultAppLogger(isDebugBuild = false)): CredentialVault =
            CredentialVault(context = null, logger = logger)

        fun maskSecret(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return when {
                trimmed.length <= 4 -> "****"
                trimmed.length <= 8 -> "${trimmed.take(2)}****${trimmed.takeLast(2)}"
                else -> "${trimmed.take(4)}****${trimmed.takeLast(4)}"
            }
        }
    }

    private val lock = Any()
    private val prefs: SharedPreferences? = try {
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    } catch (t: Throwable) {
        logger.w("STORAGE", "VAULT", "SharedPreferences unavailable; using in-memory vault", throwable = t)
        null
    }
    private val memoryStore = ConcurrentHashMap<String, String>()
    private val secureRandom = SecureRandom()

    @Volatile
    private var memoryOnboardingCompleted: Boolean = false

    @Volatile
    private var memoryGuardianKeepAlive: Boolean = true

    @Volatile
    private var usingAndroidKeystore: Boolean = false

    @Volatile
    private var strongBoxBacked: Boolean = false

    @Volatile
    private var fallbackKey: SecretKey? = null

    init {
        if (prefs != null) {
            probeExistingKeystoreState()
        }
    }

    fun isHardwareKeystoreActive(): Boolean = usingAndroidKeystore

    fun isStrongBoxBacked(): Boolean = strongBoxBacked

    fun isOnboardingCompleted(): Boolean = synchronized(lock) {
        if (prefs != null) {
            prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        } else {
            memoryOnboardingCompleted
        }
    }

    fun setOnboardingCompleted(done: Boolean) = synchronized(lock) {
        memoryOnboardingCompleted = done
        prefs?.edit { putBoolean(KEY_ONBOARDING_COMPLETED, done) }
    }

    fun isGuardianKeepAliveEnabled(): Boolean = synchronized(lock) {
        if (prefs != null) {
            prefs.getBoolean(KEY_GUARDIAN_KEEP_ALIVE, true)
        } else {
            memoryGuardianKeepAlive
        }
    }

    fun setGuardianKeepAliveEnabled(enabled: Boolean) = synchronized(lock) {
        memoryGuardianKeepAlive = enabled
        prefs?.edit { putBoolean(KEY_GUARDIAN_KEEP_ALIVE, enabled) }
    }

    fun saveRemoteCloudConfig(config: RemoteCloudConfig) = synchronized(lock) {
        val json = JSONObject().apply {
            put("enabled", config.enabled)
            put("serverUrl", config.serverUrl.trim())
            put("apiToken", config.apiToken.trim())
        }.toString()
        val plaintextBytes = json.toByteArray(Charsets.UTF_8)
        val encrypted = try {
            encrypt(plaintextBytes)
        } finally {
            plaintextBytes.fill(0)
        }
        if (prefs != null) {
            prefs.edit { putString(KEY_REMOTE_CLOUD_CONFIG, encrypted) }
        } else {
            memoryStore[KEY_REMOTE_CLOUD_CONFIG] = encrypted
        }
    }

    fun loadRemoteCloudConfig(): RemoteCloudConfig = synchronized(lock) {
        val encoded = if (prefs != null) {
            prefs.getString(KEY_REMOTE_CLOUD_CONFIG, null)
        } else {
            memoryStore[KEY_REMOTE_CLOUD_CONFIG]
        } ?: return RemoteCloudConfig()

        return try {
            val decrypted = decrypt(encoded)
            try {
                val obj = JSONObject(String(decrypted, Charsets.UTF_8))
                RemoteCloudConfig(
                    enabled = obj.optBoolean("enabled", false),
                    serverUrl = obj.optString("serverUrl", "").trim(),
                    apiToken = obj.optString("apiToken", "").trim()
                )
            } finally {
                decrypted.fill(0)
            }
        } catch (t: Throwable) {
            logger.e(
                feature = "STORAGE",
                layer = "VAULT",
                message = "Failed to decrypt remote cloud config; returning defaults",
                throwable = t
            )
            RemoteCloudConfig()
        }
    }

    fun saveCredentials(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials
    ) = synchronized(lock) {
        val clean = CredentialSanitizer.sanitize(creds)
        val json = JSONObject().apply {
            put("apiKey", clean.apiKey)
            put("apiSecret", clean.apiSecret)
            put("passphrase", clean.passphrase)
            put("mt5Login", clean.mt5Login)
            put("mt5Password", clean.mt5Password)
            put("mt5Server", clean.mt5Server)
            put("mt5BridgeUrl", clean.mt5BridgeUrl)
            put("exnessSymbolSuffix", clean.exnessSymbolSuffix.trim().take(8))
            put("exnessAccountId", clean.exnessAccountId)
            put("exnessBaseUrl", clean.exnessBaseUrl.trim().ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL })
            put("exnessWsBaseUrl", clean.exnessWsBaseUrl)
        }.toString()

        val plaintextBytes = json.toByteArray(Charsets.UTF_8)
        val encrypted = try {
            encrypt(plaintextBytes)
        } finally {
            plaintextBytes.fill(0)
        }
        val storageKey = keyFor(platform, env)
        if (prefs != null) {
            prefs.edit { putString(storageKey, encrypted) }
        } else {
            memoryStore[storageKey] = encrypted
        }
    }

    fun loadCredentials(
        platform: TradingPlatform,
        env: AccountEnv
    ): PlatformCredentials = synchronized(lock) {
        val storageKey = keyFor(platform, env)
        val encoded = if (prefs != null) {
            prefs.getString(storageKey, null)
        } else {
            memoryStore[storageKey]
        } ?: return PlatformCredentials()

        return try {
            val decrypted = decrypt(encoded)
            try {
                val obj = JSONObject(String(decrypted, Charsets.UTF_8))
                PlatformCredentials(
                    apiKey = obj.optString("apiKey", ""),
                    apiSecret = obj.optString("apiSecret", ""),
                    passphrase = obj.optString("passphrase", ""),
                    mt5Login = obj.optString("mt5Login", ""),
                    mt5Password = obj.optString("mt5Password", ""),
                    mt5Server = obj.optString("mt5Server", ""),
                    mt5BridgeUrl = obj.optString("mt5BridgeUrl", ""),
                    exnessSymbolSuffix = obj.optString("exnessSymbolSuffix", "m"),
                    exnessAccountId = obj.optString("exnessAccountId", "").trim(),
                    exnessBaseUrl = obj.optString("exnessBaseUrl", PlatformCredentials.DEFAULT_EXNESS_API_URL)
                        .trim()
                        .ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL },
                    exnessWsBaseUrl = obj.optString("exnessWsBaseUrl", "").trim()
                )
            } finally {
                decrypted.fill(0)
            }
        } catch (t: Throwable) {
            logger.e(
                feature = "STORAGE",
                layer = "VAULT",
                message = "Failed to decrypt stored credentials; returning empty credentials",
                context = mapOf("platform" to platform.id, "env" to env.id),
                throwable = t
            )
            PlatformCredentials()
        }
    }

    fun clearCredentials(platform: TradingPlatform, env: AccountEnv) = synchronized(lock) {
        val storageKey = keyFor(platform, env)
        if (prefs != null) {
            prefs.edit { remove(storageKey) }
        } else {
            memoryStore.remove(storageKey)
        }
    }

    /**
     * Thread-safe wipe of ALL stored exchange credentials across all platforms & environments,
     * cleanly preserving the `onboardingCompleted` flag and keystore metadata.
     */
    fun clearAllCredentials() = synchronized(lock) {
        if (prefs != null) {
            prefs.edit {
                for (platform in TradingPlatform.entries) {
                    for (env in AccountEnv.entries) {
                        remove(keyFor(platform, env))
                    }
                }
            }
        } else {
            for (platform in TradingPlatform.entries) {
                for (env in AccountEnv.entries) {
                    memoryStore.remove(keyFor(platform, env))
                }
            }
        }
        logger.i("STORAGE", "VAULT", "Cleared all stored exchange credentials across all platforms and environments")
    }

    fun isConfigured(platform: TradingPlatform, env: AccountEnv): Boolean {
        val creds = loadCredentials(platform, env)
        return isConfigured(platform, creds)
    }

    fun isConfigured(platform: TradingPlatform, creds: PlatformCredentials): Boolean = when (platform) {
        TradingPlatform.MT5 -> {
            creds.mt5BridgeUrl.isNotBlank() ||
                (creds.mt5Login.isNotBlank() && creds.mt5Server.isNotBlank())
        }
        TradingPlatform.EXNESS -> {
            val hasAccount = creds.exnessAccountId.isNotBlank()
            val cleanSecret = creds.apiSecret.trim()
            val hasEd25519 = creds.apiKey.isNotBlank() && cleanSecret.isNotBlank()
            val isExplicitBearer = cleanSecret.startsWith("Bearer ", ignoreCase = true)
            val bearerBody = if (isExplicitBearer) cleanSecret.substring(7).trim() else cleanSecret
            val hasBearer = (creds.apiKey.isBlank() && bearerBody.isNotBlank()) ||
                (isExplicitBearer && bearerBody.isNotBlank())
            hasAccount && (hasEd25519 || hasBearer)
        }
        TradingPlatform.BINANCE -> {
            creds.apiKey.isNotBlank() &&
                creds.apiSecret.isNotBlank() &&
                (!platform.needsPassphrase || creds.passphrase.isNotBlank())
        }
    }

    fun getAuthSnapshot(
        activePlatform: TradingPlatform,
        activeEnv: AccountEnv,
        mt5Diagnostics: Mt5Diagnostics = Mt5Diagnostics()
    ): AuthStatusSnapshot = synchronized(lock) {
        val map = LinkedHashMap<Pair<TradingPlatform, AccountEnv>, EnvAuthInfo>()
        for (platform in TradingPlatform.entries) {
            for (env in AccountEnv.entries) {
                val creds = loadCredentials(platform, env)
                val configured = isConfigured(platform, creds)
                val info = when (platform) {
                    TradingPlatform.MT5 -> {
                        val masked = when {
                            creds.mt5Login.isNotBlank() ->
                                "${maskSecret(creds.mt5Login)}@${creds.mt5Server.ifBlank { "MT5" }}"
                            creds.mt5BridgeUrl.isNotBlank() ->
                                creds.mt5BridgeUrl.trim()
                            else -> ""
                        }
                        val source = when {
                            creds.mt5BridgeUrl.isNotBlank() -> "MT5 PC/VPS Bridge (Keystore AES-256)"
                            configured -> "MT5 Account (Keystore AES-256)"
                            env.isTestnet -> "MT5 Demo Engine (\$10k)"
                            else -> "Chưa cấu hình (Cần MT5 PC/VPS Bridge)"
                        }
                        EnvAuthInfo(
                            configured = configured,
                            maskedKey = masked,
                            sourceLabel = source
                        )
                    }
                    TradingPlatform.EXNESS -> {
                        val authMode = ExnessApiSigner.detectAuthMode(creds.apiKey, creds.apiSecret)
                        val masked = when {
                            creds.apiKey.isNotBlank() && creds.exnessAccountId.isNotBlank() ->
                                "${maskSecret(creds.apiKey)}#${maskSecret(creds.exnessAccountId)}"
                            creds.exnessAccountId.isNotBlank() && configured ->
                                "Bearer#${maskSecret(creds.exnessAccountId)}"
                            creds.apiKey.isNotBlank() -> maskSecret(creds.apiKey)
                            else -> ""
                        }
                        val source = when {
                            configured && authMode == ExnessAuthMode.SIGNED_ED25519 && strongBoxBacked ->
                                "Exness Direct Ed25519 (StrongBox AES-256-GCM)"
                            configured && authMode == ExnessAuthMode.SIGNED_ED25519 ->
                                "Exness Direct Ed25519 (Keystore AES-256-GCM)"
                            configured && authMode == ExnessAuthMode.BEARER_TOKEN ->
                                "Exness Direct Bearer (Keystore AES-256-GCM)"
                            configured -> "Exness Direct API (Keystore AES-256-GCM)"
                            env.isTestnet -> "Exness Demo Engine (\$10k)"
                            else -> "Chưa cấu hình (Cần Exness API Key + Secret + Account ID)"
                        }
                        EnvAuthInfo(
                            configured = configured,
                            maskedKey = masked,
                            sourceLabel = source
                        )
                    }
                    TradingPlatform.BINANCE -> {
                        val masked = if (creds.apiKey.isNotBlank()) maskSecret(creds.apiKey) else ""
                        val source = when {
                            configured && strongBoxBacked -> "Android StrongBox Keystore AES-256-GCM"
                            configured -> "Android Keystore AES-256-GCM"
                            env.isTestnet -> "Paper Wallet (\$10k Testnet)"
                            else -> "Chưa cấu hình"
                        }
                        EnvAuthInfo(
                            configured = configured,
                            maskedKey = masked,
                            sourceLabel = source
                        )
                    }
                }
                map[platform to env] = info
            }
        }
        AuthStatusSnapshot(
            activePlatform = activePlatform,
            activeEnv = activeEnv,
            envMap = map,
            mt5Diagnostics = mt5Diagnostics
        )
    }

    private fun keyFor(platform: TradingPlatform, env: AccountEnv): String =
        "cred_${platform.id}_${env.id}"

    private fun probeExistingKeystoreState() {
        val localPrefs = prefs ?: return
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (ks.containsAlias(KEY_ALIAS)) {
                val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
                if (existing != null) {
                    usingAndroidKeystore = true
                    strongBoxBacked = resolveStrongBoxStatus(existing, localPrefs)
                }
            }
        } catch (t: Throwable) {
            logger.w(
                "STORAGE",
                "VAULT",
                "Read-only AndroidKeyStore startup probe failed",
                throwable = t
            )
        }
    }

    private fun resolveStrongBoxStatus(key: SecretKey, localPrefs: SharedPreferences): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val detected = Api31KeyInfoHelper.isStrongBoxBacked(key, logger)
            if (detected != null) {
                if (localPrefs.getBoolean(KEY_STRONGBOX_BACKED, false) != detected) {
                    localPrefs.edit { putBoolean(KEY_STRONGBOX_BACKED, detected) }
                }
                return detected
            }
        }
        return localPrefs.getBoolean(KEY_STRONGBOX_BACKED, false)
    }

    private fun hasAnyStoredCredentials(): Boolean {
        val localPrefs = prefs ?: return memoryStore.isNotEmpty()
        for (platform in TradingPlatform.entries) {
            for (env in AccountEnv.entries) {
                if (!localPrefs.getString(keyFor(platform, env), null).isNullOrEmpty()) {
                    return true
                }
            }
        }
        return false
    }

    private fun deleteKeystoreAliasQuietly() {
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        } catch (t: Throwable) {
            logger.w("STORAGE", "VAULT", "Failed cleaning up broken StrongBox keystore alias", throwable = t)
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        if (prefs != null) {
            try {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
                ks.load(null)
                val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
                if (existing != null) {
                    usingAndroidKeystore = true
                    strongBoxBacked = resolveStrongBoxStatus(existing, prefs)
                    return existing
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val strongBoxKey = Api28StrongBoxHelper.tryGenerateStrongBoxKey(logger)
                    if (strongBoxKey != null) {
                        usingAndroidKeystore = true
                        strongBoxBacked = true
                        prefs.edit { putBoolean(KEY_STRONGBOX_BACKED, true) }
                        return strongBoxKey
                    }
                }
                val created = generateTeeSecretKey()
                usingAndroidKeystore = true
                strongBoxBacked = false
                prefs.edit { putBoolean(KEY_STRONGBOX_BACKED, false) }
                return created
            } catch (t: Throwable) {
                usingAndroidKeystore = false
                strongBoxBacked = false
                logger.e(
                    "STORAGE",
                    "VAULT",
                    "AndroidKeyStore hardware key generation failed; refusing insecure software fallback",
                    throwable = t
                )
                throw IllegalStateException("AndroidKeyStore hardware encryption unavailable", t)
            }
        }
        val cached = fallbackKey
        if (cached != null) return cached
        val raw = ByteArray(32)
        return try {
            secureRandom.nextBytes(raw)
            val generated = SecretKeySpec(raw, "AES")
            fallbackKey = generated
            usingAndroidKeystore = false
            strongBoxBacked = false
            generated
        } finally {
            raw.fill(0)
        }
    }

    private fun generateTeeSecretKey(): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private object Api28StrongBoxHelper {
        fun tryGenerateStrongBoxKey(logger: AppLogger): SecretKey? {
            return try {
                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setIsStrongBoxBacked(true)
                    .build()
                keyGenerator.init(spec)
                val generated = keyGenerator.generateKey()
                // Self-test AES-GCM Cipher immediately while zero credentials exist,
                // catching buggy OEM StrongBox HALs before any secret is ever encrypted.
                val probeCipher = Cipher.getInstance(TRANSFORMATION)
                probeCipher.init(Cipher.ENCRYPT_MODE, generated)
                val probeOut = probeCipher.doFinal(byteArrayOf(0))
                probeOut.fill(0)
                generated
            } catch (e: StrongBoxUnavailableException) {
                cleanupFailedStrongBoxAlias(logger)
                logger.i(
                    "STORAGE",
                    "VAULT",
                    "StrongBox module unavailable on device; falling back to TEE AndroidKeyStore",
                    context = mapOf("reason" to (e.message ?: "StrongBoxUnavailableException"))
                )
                null
            } catch (t: Throwable) {
                cleanupFailedStrongBoxAlias(logger)
                logger.w(
                    "STORAGE",
                    "VAULT",
                    "StrongBox key generation/self-test failed; falling back to TEE AndroidKeyStore",
                    throwable = t
                )
                null
            }
        }

        private fun cleanupFailedStrongBoxAlias(logger: AppLogger) {
            try {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
                ks.load(null)
                if (ks.containsAlias(KEY_ALIAS)) {
                    ks.deleteEntry(KEY_ALIAS)
                }
            } catch (t: Throwable) {
                logger.w("STORAGE", "VAULT", "Failed removing unproven StrongBox alias", throwable = t)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31KeyInfoHelper {
        fun isStrongBoxBacked(key: SecretKey, logger: AppLogger): Boolean? {
            return try {
                val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
                val keyInfo = factory.getKeySpec(key, KeyInfo::class.java) as? KeyInfo
                keyInfo?.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } catch (t: Throwable) {
                logger.w("STORAGE", "VAULT", "KeyInfo security-level inspection unavailable", throwable = t)
                null
            }
        }
    }

    private fun encrypt(plaintext: ByteArray): String {
        return try {
            val secretKey = getOrCreateSecretKey()
            try {
                encryptWithKey(plaintext, secretKey)
            } catch (t: Throwable) {
                val isCryptoHalError = t is ProviderException || t is GeneralSecurityException
                val localPrefs = prefs
                if (isCryptoHalError &&
                    localPrefs != null &&
                    usingAndroidKeystore &&
                    strongBoxBacked &&
                    !hasAnyStoredCredentials()
                ) {
                    logger.w(
                        "STORAGE",
                        "VAULT",
                        "StrongBox Cipher failed on fresh vault; recreating key in TEE AndroidKeyStore",
                        throwable = t
                    )
                    deleteKeystoreAliasQuietly()
                    val teeKey = generateTeeSecretKey()
                    usingAndroidKeystore = true
                    strongBoxBacked = false
                    localPrefs.edit { putBoolean(KEY_STRONGBOX_BACKED, false) }
                    encryptWithKey(plaintext, teeKey)
                } else {
                    throw t
                }
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun encryptWithKey(plaintext: ByteArray, secretKey: SecretKey): String {
        var payload: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv: ByteArray
            if (usingAndroidKeystore) {
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
                iv = cipher.iv
            } else {
                iv = ByteArray(IV_LENGTH_BYTES)
                secureRandom.nextBytes(iv)
                cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            }
            val ciphertext = cipher.doFinal(plaintext)
            val out = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ciphertext, 0, out, iv.size, ciphertext.size)
            payload = out
            Base64Codec.encode(out)
        } finally {
            payload?.fill(0)
        }
    }

    private fun decrypt(encoded: String): ByteArray {
        val payload = Base64Codec.decode(encoded)
        val iv: ByteArray
        val ciphertext: ByteArray
        try {
            require(payload.size > IV_LENGTH_BYTES) { "Corrupted ciphertext payload" }
            iv = payload.copyOfRange(0, IV_LENGTH_BYTES)
            ciphertext = payload.copyOfRange(IV_LENGTH_BYTES, payload.size)
        } catch (t: Throwable) {
            payload.fill(0)
            throw t
        }
        return try {
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } finally {
            payload.fill(0)
            iv.fill(0)
            ciphertext.fill(0)
        }
    }

    private object Base64Codec {
        private const val ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        private val DECODE_TABLE = IntArray(128) { -1 }.apply {
            for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
        }

        fun encode(input: ByteArray): String {
            if (input.isEmpty()) return ""
            val sb = StringBuilder(((input.size + 2) / 3) * 4)
            var i = 0
            while (i < input.size) {
                val b0 = input[i++].toInt() and 0xFF
                val hasB1 = i < input.size
                val b1 = if (hasB1) input[i++].toInt() and 0xFF else 0
                val hasB2 = i < input.size
                val b2 = if (hasB2) input[i++].toInt() and 0xFF else 0

                sb.append(ALPHABET[b0 ushr 2])
                sb.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
                sb.append(if (hasB1) ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
                sb.append(if (hasB2) ALPHABET[b2 and 0x3F] else '=')
            }
            return sb.toString()
        }

        fun decode(input: String): ByteArray {
            val clean = input.filter { !it.isWhitespace() }
            if (clean.isEmpty()) return ByteArray(0)
            val pad = when {
                clean.endsWith("==") -> 2
                clean.endsWith("=") -> 1
                else -> 0
            }
            val outLen = (clean.length / 4) * 3 - pad
            if (outLen <= 0) return ByteArray(0)
            val out = ByteArray(outLen)
            var outIdx = 0
            var i = 0
            while (i + 3 < clean.length) {
                val c0 = decodeChar(clean[i++])
                val c1 = decodeChar(clean[i++])
                val c2 = if (clean[i] == '=') 0 else decodeChar(clean[i])
                val eq2 = clean[i++] == '='
                val c3 = if (clean[i] == '=') 0 else decodeChar(clean[i])
                val eq3 = clean[i++] == '='

                val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
                if (outIdx < outLen) out[outIdx++] = ((triple shr 16) and 0xFF).toByte()
                if (!eq2 && outIdx < outLen) out[outIdx++] = ((triple shr 8) and 0xFF).toByte()
                if (!eq3 && outIdx < outLen) out[outIdx++] = (triple and 0xFF).toByte()
            }
            return out
        }

        private fun decodeChar(ch: Char): Int {
            val code = ch.code
            if (code >= DECODE_TABLE.size || DECODE_TABLE[code] < 0) {
                throw IllegalArgumentException("Invalid Base64 char: $ch")
            }
            return DECODE_TABLE[code]
        }
    }
}
