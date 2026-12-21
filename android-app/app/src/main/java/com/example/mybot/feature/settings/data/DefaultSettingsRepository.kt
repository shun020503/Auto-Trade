package com.example.mybot.feature.settings.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.ExnessApiSigner
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AuthStatusSnapshot
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.Mt5Diagnostics
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.RemoteCloudConfig
import com.example.mybot.core.contracts.RemoteCloudStatus
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.network.HttpClientProvider
import com.example.mybot.core.network.RemoteCloudEngineClient
import com.example.mybot.core.storage.CredentialVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Single Source of Truth (SSOT) [SettingsRepository] managing the encrypted [CredentialVault],
 * first-launch onboarding completion state, API verification, and MT5 diagnostics.
 */
class DefaultSettingsRepository(
    private val vault: CredentialVault,
    private val strategyRegistry: ExchangeStrategyRegistry,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val remoteCloudClient: RemoteCloudEngineClient? = null
) : SettingsRepository {

    companion object {
        private const val FEATURE = "SETTINGS"
        private const val LAYER = "REPO"
    }

    @Volatile
    var activeSessionProvider: () -> Pair<TradingPlatform, AccountEnv> =
        { TradingPlatform.BINANCE to AccountEnv.TESTNET }

    @Volatile
    var demoBalanceProvider: () -> Double = { 10000.0 }

    @Volatile
    var onActivatePlatform: (suspend (TradingPlatform, AccountEnv) -> Unit)? = null

    @Volatile
    var onCredentialsChanged: ((TradingPlatform, AccountEnv, Boolean) -> Unit)? = null

    @Volatile
    var onGuardianKeepAliveChanged: ((Boolean) -> Unit)? = null

    private val _authStatus = MutableStateFlow(AuthStatusSnapshot())
    override val authStatus: StateFlow<AuthStatusSnapshot> = _authStatus.asStateFlow()

    private val _onboardingCompleted = MutableStateFlow(vault.isOnboardingCompleted())
    override val onboardingCompleted: StateFlow<Boolean> = _onboardingCompleted.asStateFlow()

    private val _guardianKeepAliveEnabled = MutableStateFlow(vault.isGuardianKeepAliveEnabled())
    override val guardianKeepAliveEnabled: StateFlow<Boolean> = _guardianKeepAliveEnabled.asStateFlow()

    private val _remoteCloudConfig = MutableStateFlow(vault.loadRemoteCloudConfig())
    override val remoteCloudConfig: StateFlow<RemoteCloudConfig> = _remoteCloudConfig.asStateFlow()

    private val _remoteCloudStatus = MutableStateFlow(RemoteCloudStatus())
    override val remoteCloudStatus: StateFlow<RemoteCloudStatus> = _remoteCloudStatus.asStateFlow()

    private val lazyCloudClient: RemoteCloudEngineClient by lazy {
        remoteCloudClient ?: RemoteCloudEngineClient(HttpClientProvider.client, dispatchers, logger)
    }

    init {
        refreshAuthSnapshot()
    }

    override fun isOnboardingCompleted(): Boolean = vault.isOnboardingCompleted()

    override fun markOnboardingCompleted() {
        vault.setOnboardingCompleted(true)
        _onboardingCompleted.value = true
        logger.i(FEATURE, LAYER, "Marked first-launch onboarding as completed")
    }

    override fun loadCredentials(platform: TradingPlatform, env: AccountEnv): PlatformCredentials =
        vault.loadCredentials(platform, env)

    override fun setGuardianKeepAliveEnabled(enabled: Boolean) {
        vault.setGuardianKeepAliveEnabled(enabled)
        _guardianKeepAliveEnabled.value = enabled
        logger.i(
            FEATURE,
            LAYER,
            if (enabled) "Đã bật giám sát nền 24/7 (Foreground Guardian)" else "Đã tắt giám sát nền 24/7"
        )
        onGuardianKeepAliveChanged?.invoke(enabled)
    }

    override fun loadRemoteCloudConfig(): RemoteCloudConfig {
        val loaded = vault.loadRemoteCloudConfig()
        _remoteCloudConfig.value = loaded
        return loaded
    }

    override fun saveRemoteCloudConfig(config: RemoteCloudConfig): AppResult<String> {
        val normalizedUrl = RemoteCloudEngineClient.normalizeServerUrl(config.serverUrl)
        val cleanToken = config.apiToken.trim()
        if (config.enabled && normalizedUrl.isBlank()) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Remote Cloud enabled with empty URL",
                    userMessage = "Vui lòng nhập URL máy chủ Cloud/VPS trước khi bật điều khiển 24/7."
                )
            )
        }
        val sanitized = RemoteCloudConfig(
            enabled = config.enabled,
            serverUrl = normalizedUrl,
            apiToken = cleanToken
        )
        return try {
            vault.saveRemoteCloudConfig(sanitized)
            _remoteCloudConfig.value = sanitized
            val msg = if (sanitized.enabled) {
                "Đã lưu cấu hình Cloud/VPS 24/7 (${sanitized.serverUrl}) bằng mã hóa AES-256-GCM"
            } else {
                "Đã lưu cấu hình Cloud/VPS (Đang tắt)"
            }
            logger.success(FEATURE, "CLOUD", msg)
            AppResult.Success(msg)
        } catch (t: Throwable) {
            logger.e(FEATURE, "CLOUD", "Failed encrypting Remote Cloud config in Keystore Vault", throwable = t)
            AppResult.Failure(
                AppError.StorageError(
                    technicalMessage = "Remote Cloud vault save failed: ${t.message}",
                    userMessage = "Không thể lưu cấu hình Cloud/VPS vào Android Keystore.",
                    cause = t
                )
            )
        }
    }

    override suspend fun testRemoteCloudConnection(
        config: RemoteCloudConfig?
    ): AppResult<RemoteCloudStatus> = withContext(dispatchers.io) {
        val effective = config ?: loadRemoteCloudConfig()
        val res = lazyCloudClient.checkHealth(effective)
        when (res) {
            is AppResult.Success -> {
                _remoteCloudStatus.value = res.data
                logger.success(FEATURE, "CLOUD", res.data.messageVi)
            }
            is AppResult.Failure -> {
                _remoteCloudStatus.value = RemoteCloudStatus(
                    reachable = false,
                    messageVi = res.error.userMessage
                )
                logger.w(FEATURE, "CLOUD", "Kiểm tra kết nối Cloud/VPS thất bại: ${res.error.userMessage}")
            }
        }
        res
    }

    override suspend fun verifyCredentials(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        val cleanInput = CredentialSanitizer.sanitize(creds)
        val savedCreds = CredentialSanitizer.sanitize(vault.loadCredentials(platform, env))
        val effectiveCreds = when {
            isEmptyInput(platform, cleanInput) && !isEmptyInput(platform, savedCreds) -> savedCreds
            shouldPreserveSavedExnessSecret(platform, cleanInput, savedCreds) ->
                cleanInput.copy(apiSecret = savedCreds.apiSecret)
            else -> cleanInput
        }

        validateExnessPreProbe(platform, env, effectiveCreds)?.let { err ->
            return@withContext AppResult.Failure(err)
        }

        val result = strategyRegistry.get(platform).verifyCredentials(env, effectiveCreds)
        when (result) {
            is AppResult.Success -> {
                logger.success(
                    FEATURE,
                    "VERIFY",
                    "[${platform.shortBadge}/${env.id}] ${result.data.first}"
                )
            }
            is AppResult.Failure -> {
                logger.w(
                    FEATURE,
                    "VERIFY",
                    "[${platform.shortBadge}/${env.id}] ${result.error.userMessage}"
                )
            }
        }
        refreshAuthSnapshot()
        result
    }

    override suspend fun saveAndActivateCredentials(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials,
        activate: Boolean
    ): AppResult<String> = withContext(dispatchers.io) {
        val rawClean = CredentialSanitizer.sanitize(creds)
        val existingSaved = CredentialSanitizer.sanitize(vault.loadCredentials(platform, env))
        val cleanCreds = if (shouldPreserveSavedExnessSecret(platform, rawClean, existingSaved)) {
            rawClean.copy(apiSecret = existingSaved.apiSecret)
        } else {
            rawClean
        }

        validateExnessPreProbe(platform, env, cleanCreds)?.let { err ->
            return@withContext AppResult.Failure(err)
        }

        val verifyResult = strategyRegistry.get(platform).verifyCredentials(env, cleanCreds)
        val autoFallbackToDemo = when (verifyResult) {
            is AppResult.Failure -> (verifyResult.error as? AppError.AuthError)?.autoFallbackToDemo == true
            is AppResult.Success -> false
        }

        when (verifyResult) {
            is AppResult.Success -> {
                try {
                    vault.saveCredentials(platform, env, cleanCreds)
                } catch (t: Throwable) {
                    logger.e(FEATURE, "VAULT", "Failed encrypting credentials in Keystore Vault", throwable = t)
                    return@withContext AppResult.Failure(
                        AppError.StorageError(
                            technicalMessage = "Keystore save failed: ${t.message}",
                            userMessage = "Không thể lưu khóa mã hóa vào Android Keystore.",
                            cause = t
                        )
                    )
                }

                markOnboardingCompleted()
                onCredentialsChanged?.invoke(platform, env, activate)
                refreshAuthSnapshot()
                if (activate) {
                    onActivatePlatform?.invoke(platform, env)
                }
                val msg = "Đã lưu khóa AES-256-GCM cho ${platform.shortBadge} ${env.id} | ${verifyResult.data.first}"
                logger.success(FEATURE, "VAULT", msg)
                AppResult.Success(msg)
            }
            is AppResult.Failure -> {
                if (autoFallbackToDemo && platform.isLotBased) {
                    val errCode = verifyResult.error.errorCode
                    val isTransportReject = errCode.startsWith("MT5_BRIDGE_") || errCode.startsWith("EXNESS_")
                    if (platform.isMt5 && !isEmptyInput(platform, cleanCreds) && !isTransportReject) {
                        try {
                            vault.saveCredentials(platform, env, cleanCreds)
                            onCredentialsChanged?.invoke(platform, env, activate)
                        } catch (t: Throwable) {
                            logger.w(FEATURE, "VAULT", "Could not persist MT5 fallback metadata", throwable = t)
                        }
                    }
                    refreshAuthSnapshot()
                    if (activate) {
                        onActivatePlatform?.invoke(platform, AccountEnv.TESTNET)
                    }
                } else {
                    refreshAuthSnapshot()
                }
                logger.w(
                    FEATURE,
                    "VAULT",
                    "Xác thực ${platform.shortBadge} ${env.id} thất bại (không ghi đè khóa hợp lệ cũ): ${verifyResult.error.userMessage}"
                )
                AppResult.Failure(verifyResult.error)
            }
        }
    }

    private fun shouldPreserveSavedExnessSecret(
        platform: TradingPlatform,
        input: PlatformCredentials,
        saved: PlatformCredentials
    ): Boolean = platform.isExness &&
        input.exnessAccountId.isNotBlank() &&
        input.apiSecret.isBlank() &&
        saved.apiSecret.isNotBlank() &&
        saved.exnessAccountId.equals(input.exnessAccountId, ignoreCase = true) &&
        saved.apiKey == input.apiKey

    private fun validateExnessPreProbe(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppError.ValidationError? {
        if (!platform.isExness) return null
        val isAllEmpty = isEmptyInput(platform, creds)
        if (isAllEmpty) {
            return null
        }
        val accId = creds.exnessAccountId.trim()
        if (accId.isEmpty()) {
            return AppError.ValidationError(
                errorCode = "EXNESS_MISSING_ACCOUNT_ID",
                technicalMessage = "Exness Account ID is required alongside API Key/Secret",
                userMessage = "Vui lòng nhập đầy đủ Exness Account ID (mã số tài khoản Exness)."
            )
        }
        val key = creds.apiKey.trim()
        val secret = creds.apiSecret.trim()
        if (secret.isEmpty()) {
            return AppError.ValidationError(
                errorCode = "EXNESS_MISSING_SECRET",
                technicalMessage = "Exness Ed25519 Private Key or Bearer token is required",
                userMessage = "Vui lòng dán Ed25519 Private/Secret Key (PEM/Hex/Base64) hoặc Bearer Token từ Exness Personal Area -> Quản lý API."
            )
        }
        if (key.isNotEmpty() && !secret.startsWith("Bearer ", ignoreCase = true)) {
            val seed = ExnessApiSigner.parsePrivateKeySeed(secret)
            if (seed == null) {
                return AppError.ValidationError(
                    errorCode = "EXNESS_INVALID_PRIVATE_KEY",
                    technicalMessage = "Invalid Ed25519 private key format for Exness",
                    userMessage = "Khóa bí mật Exness không đúng định dạng Ed25519 (PEM/Hex/Base64). Hãy dán đúng Private Key từ Exness Personal Area -> Quản lý API, hoặc để trống API Key để dùng Bearer Token."
                )
            }
            seed.fill(0)
        }
        if (ExnessApiSigner.detectAuthMode(key, secret) == null && !env.isTestnet) {
            return AppError.ValidationError(
                errorCode = "EXNESS_INVALID_PRIVATE_KEY",
                technicalMessage = "Unsupported Exness authentication credential combination",
                userMessage = "Thông tin xác thực Exness không hợp lệ. Vui lòng nhập API Key + Ed25519 Private Key hoặc Bearer Token."
            )
        }
        return null
    }

    private fun isEmptyInput(platform: TradingPlatform, creds: PlatformCredentials): Boolean =
        when (platform) {
            TradingPlatform.MT5 -> creds.mt5BridgeUrl.isBlank() &&
                creds.mt5Login.isBlank() &&
                creds.mt5Server.isBlank()
            TradingPlatform.EXNESS -> creds.exnessAccountId.isBlank() &&
                creds.apiKey.isBlank() &&
                creds.apiSecret.isBlank()
            TradingPlatform.BINANCE -> creds.apiKey.isBlank() &&
                creds.apiSecret.isBlank() &&
                creds.passphrase.isBlank()
        }

    override fun clearCredentials(platform: TradingPlatform, env: AccountEnv): AppResult<String> {
        return try {
            vault.clearCredentials(platform, env)
            onCredentialsChanged?.invoke(platform, env, false)
            val msg = "Đã xóa khóa API của ${platform.shortBadge} ${env.id} khỏi Android Keystore Vault."
            logger.i(FEATURE, "VAULT", msg)
            refreshAuthSnapshot()
            AppResult.Success(msg)
        } catch (t: Throwable) {
            logger.e(FEATURE, "VAULT", "Failed clearing credentials from vault", throwable = t)
            AppResult.Failure(
                AppError.StorageError(
                    technicalMessage = "Failed clearing credentials: ${t.message}",
                    userMessage = "Không thể xóa khóa khỏi Android Keystore.",
                    cause = t
                )
            )
        }
    }

    override fun refreshAuthSnapshot() {
        val (activePlatform, activeEnv) = activeSessionProvider()
        val mt5MainCreds = vault.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
        val mt5CredsForDiag = if (mt5MainCreds.mt5BridgeUrl.isNotBlank()) {
            mt5MainCreds
        } else {
            vault.loadCredentials(TradingPlatform.MT5, AccountEnv.TESTNET)
        }
        val demoBal = if (activePlatform.isLotBased && activeEnv.isTestnet) demoBalanceProvider() else 10000.0
        val diagnostics = strategyRegistry.get(TradingPlatform.MT5)
            .getDiagnostics(mt5CredsForDiag, demoBal)
            ?: Mt5Diagnostics(demoBalanceUsd = demoBal)

        _authStatus.value = vault.getAuthSnapshot(
            activePlatform = activePlatform,
            activeEnv = activeEnv,
            mt5Diagnostics = diagnostics
        )
    }
}
