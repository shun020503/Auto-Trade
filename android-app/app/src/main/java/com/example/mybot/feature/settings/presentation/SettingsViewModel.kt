package com.example.mybot.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.RemoteCloudConfig
import com.example.mybot.core.contracts.RemoteCloudStatus
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.settings.domain.ClearExchangeApiUseCase
import com.example.mybot.feature.settings.domain.CompleteOnboardingUseCase
import com.example.mybot.feature.settings.domain.SaveExchangeApiUseCase
import com.example.mybot.feature.settings.domain.VerifyExchangeApiUseCase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val marketRepository: MarketRepository,
    private val settingsRepository: SettingsRepository,
    private val featureFlags: FeatureFlags,
    private val verifyExchangeApiUseCase: VerifyExchangeApiUseCase,
    private val saveExchangeApiUseCase: SaveExchangeApiUseCase,
    private val clearExchangeApiUseCase: ClearExchangeApiUseCase,
    private val completeOnboardingUseCase: CompleteOnboardingUseCase,
    private val logger: AppLogger,
    initialPlatform: TradingPlatform? = null
) : ViewModel() {

    private data class FormState(
        val selectedPlatform: TradingPlatform,
        val selectedEnv: AccountEnv,
        val isBusy: Boolean = false,
        val isCloudBusy: Boolean = false,
        val feedbackMessage: String? = null,
        val feedbackIsSuccess: Boolean = true
    )

    private data class GuardianCloudState(
        val guardianKeepAliveEnabled: Boolean,
        val remoteCloudConfig: RemoteCloudConfig,
        val remoteCloudStatus: RemoteCloudStatus
    )

    private val exceptionHandler = createSafeExceptionHandler(logger, "SETTINGS", "VM") { err ->
        formState.value = formState.value.copy(
            isBusy = false,
            isCloudBusy = false,
            feedbackMessage = "⚠️ ${err.message ?: "Lỗi kết nối cài đặt"}",
            feedbackIsSuccess = false
        )
    }

    private val formState = MutableStateFlow(
        FormState(
            selectedPlatform = initialPlatform ?: marketRepository.session.value.platform,
            selectedEnv = marketRepository.session.value.env
        )
    )

    private val _effects = MutableSharedFlow<SettingsUiEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<SettingsUiEffect> = _effects.asSharedFlow()

    private val guardianCloudFlow = combine(
        settingsRepository.guardianKeepAliveEnabled,
        settingsRepository.remoteCloudConfig,
        settingsRepository.remoteCloudStatus
    ) { keepAlive, cloudCfg, cloudStatus ->
        GuardianCloudState(
            guardianKeepAliveEnabled = keepAlive,
            remoteCloudConfig = cloudCfg,
            remoteCloudStatus = cloudStatus
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        marketRepository.session,
        settingsRepository.authStatus,
        featureFlags.config,
        formState,
        guardianCloudFlow
    ) { sess, auth, flags, form, gc ->
        SettingsUiState(
            activePlatform = sess.platform,
            activeEnv = sess.env,
            selectedPlatform = form.selectedPlatform,
            selectedEnv = form.selectedEnv,
            authStatus = auth,
            isBusy = form.isBusy,
            feedbackMessage = form.feedbackMessage,
            feedbackIsSuccess = form.feedbackIsSuccess,
            ramSaverEnabled = !flags.isEnabled(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED),
            updatesLogEnabled = flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED),
            guardianKeepAliveEnabled = gc.guardianKeepAliveEnabled,
            remoteCloudConfig = gc.remoteCloudConfig,
            remoteCloudStatus = gc.remoteCloudStatus,
            isCloudBusy = form.isCloudBusy
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(
            selectedPlatform = initialPlatform ?: marketRepository.session.value.platform,
            selectedEnv = marketRepository.session.value.env,
            ramSaverEnabled = !featureFlags.isEnabled(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED),
            updatesLogEnabled = featureFlags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED),
            guardianKeepAliveEnabled = settingsRepository.guardianKeepAliveEnabled.value,
            remoteCloudConfig = settingsRepository.remoteCloudConfig.value,
            remoteCloudStatus = settingsRepository.remoteCloudStatus.value
        )
    )

    fun onEvent(event: SettingsUiEvent) {
        when (event) {
            is SettingsUiEvent.SelectPlatform -> {
                formState.value = formState.value.copy(
                    selectedPlatform = event.platform,
                    feedbackMessage = null
                )
            }
            is SettingsUiEvent.SelectEnv -> {
                formState.value = formState.value.copy(
                    selectedEnv = event.env,
                    feedbackMessage = null
                )
            }
            SettingsUiEvent.QuickActivateSelected -> {
                val plat = formState.value.selectedPlatform
                val env = formState.value.selectedEnv
                viewModelScope.launch(exceptionHandler) {
                    when (val res = marketRepository.switchPlatform(plat, envOverride = env)) {
                        is AppResult.Success -> {
                            formState.value = formState.value.copy(
                                feedbackMessage = "✅ Đã chuyển sang ${plat.shortBadge} • ${env.labelFor(plat)}",
                                feedbackIsSuccess = true
                            )
                        }
                        is AppResult.Failure -> {
                            formState.value = formState.value.copy(
                                feedbackMessage = "⚠️ ${res.error.userMessage}",
                                feedbackIsSuccess = false
                            )
                        }
                    }
                }
            }
            is SettingsUiEvent.VerifyCredentials -> {
                val plat = formState.value.selectedPlatform
                val env = formState.value.selectedEnv
                formState.value = formState.value.copy(
                    isBusy = true,
                    feedbackMessage = "⏳ Đang kiểm tra kết nối tới ${plat.shortBadge} (${env.id})...",
                    feedbackIsSuccess = true
                )
                viewModelScope.launch(exceptionHandler) {
                    when (val res = verifyExchangeApiUseCase(plat, env, event.creds)) {
                        is AppResult.Success -> {
                            val (msg, bal) = res.data
                            val preview = bal?.let {
                                " • Số dư: ${PriceFormatter.formatUsdt(it)} ${plat.quoteCurrency}"
                            }.orEmpty()
                            formState.value = formState.value.copy(
                                isBusy = false,
                                feedbackMessage = "✅ $msg$preview",
                                feedbackIsSuccess = true
                            )
                        }
                        is AppResult.Failure -> {
                            logger.w("SETTINGS", "VM", "Verify failed: ${res.error.technicalMessage}")
                            formState.value = formState.value.copy(
                                isBusy = false,
                                feedbackMessage = "⚠️ ${res.error.userMessage}",
                                feedbackIsSuccess = false
                            )
                        }
                    }
                }
            }
            is SettingsUiEvent.SaveAndActivate -> {
                val plat = formState.value.selectedPlatform
                val env = formState.value.selectedEnv
                val creds = event.creds

                if (event.completeOnboarding && isEmptyCredentials(plat, creds)) {
                    if (env == AccountEnv.TESTNET) {
                        viewModelScope.launch(exceptionHandler) {
                            marketRepository.switchPlatform(plat, envOverride = AccountEnv.TESTNET)
                            completeOnboardingUseCase()
                            _effects.emit(SettingsUiEffect.OnboardingCompleted)
                        }
                    } else {
                        formState.value = formState.value.copy(
                            feedbackMessage = "⚠️ Vui lòng dán API Key / thông tin tài khoản Mainnet hoặc nhấn 'Bỏ Qua — Dùng Ngay Testnet/Demo'.",
                            feedbackIsSuccess = false
                        )
                    }
                    return
                }

                formState.value = formState.value.copy(
                    isBusy = true,
                    feedbackMessage = "⏳ Đang mã hóa Android Keystore & kích hoạt...",
                    feedbackIsSuccess = true
                )
                viewModelScope.launch(exceptionHandler) {
                    when (val res = saveExchangeApiUseCase(plat, env, creds, activate = true)) {
                        is AppResult.Success -> {
                            formState.value = formState.value.copy(
                                isBusy = false,
                                feedbackMessage = "✅ ${res.data}",
                                feedbackIsSuccess = true
                            )
                            _effects.emit(SettingsUiEffect.ClearInputFields)
                            if (event.completeOnboarding) {
                                completeOnboardingUseCase()
                                _effects.emit(SettingsUiEffect.OnboardingCompleted)
                            } else {
                                _effects.emit(SettingsUiEffect.ShowMessage("✅ Đã lưu khóa Keystore & kích hoạt!", false))
                            }
                        }
                        is AppResult.Failure -> {
                            logger.w("SETTINGS", "VM", "Save & activate failed: ${res.error.technicalMessage}")
                            formState.value = formState.value.copy(
                                isBusy = false,
                                feedbackMessage = "⚠️ ${res.error.userMessage}",
                                feedbackIsSuccess = false
                            )
                        }
                    }
                }
            }
            SettingsUiEvent.SkipOnboardingDemo -> {
                val plat = formState.value.selectedPlatform
                viewModelScope.launch(exceptionHandler) {
                    marketRepository.switchPlatform(plat, envOverride = AccountEnv.TESTNET)
                    completeOnboardingUseCase()
                    _effects.emit(SettingsUiEffect.OnboardingCompleted)
                }
            }
            SettingsUiEvent.ClearCredentials -> {
                val plat = formState.value.selectedPlatform
                val env = formState.value.selectedEnv
                when (val res = clearExchangeApiUseCase(plat, env)) {
                    is AppResult.Success -> {
                        formState.value = formState.value.copy(
                            feedbackMessage = "🗑️ ${res.data}",
                            feedbackIsSuccess = true
                        )
                        _effects.tryEmit(SettingsUiEffect.ClearInputFields)
                    }
                    is AppResult.Failure -> {
                        formState.value = formState.value.copy(
                            feedbackMessage = "⚠️ ${res.error.userMessage}",
                            feedbackIsSuccess = false
                        )
                    }
                }
            }
            SettingsUiEvent.ActivateInstantMt5Demo -> {
                formState.value = formState.value.copy(
                    selectedPlatform = TradingPlatform.MT5,
                    selectedEnv = AccountEnv.TESTNET
                )
                viewModelScope.launch(exceptionHandler) {
                    marketRepository.switchPlatform(TradingPlatform.MT5, envOverride = AccountEnv.TESTNET)
                    formState.value = formState.value.copy(
                        feedbackMessage = "✅ Đã kích hoạt MT5 Demo Engine ($10,000 USD) với giá Vàng/Forex trực tiếp!",
                        feedbackIsSuccess = true
                    )
                }
            }
            is SettingsUiEvent.SetRamSaverMode -> {
                featureFlags.setFlag(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED, !event.enabled)
                val msg = if (event.enabled) {
                    "⚡ Đã BẬT chế độ tiết kiệm RAM (Tắt TradingView WebView)"
                } else {
                    "📈 Đã bật lại TradingView WebView (Lazy Load)"
                }
                _effects.tryEmit(SettingsUiEffect.ShowMessage(msg, false))
            }
            is SettingsUiEvent.SetGuardianKeepAlive -> {
                settingsRepository.setGuardianKeepAliveEnabled(event.enabled)
                val msg = if (event.enabled) {
                    "🛡️ Đã BẬT chạy nền 24/7 — Giữ WebSocket, SL/TP & Trailing SL khi ẩn app"
                } else {
                    "⏸️ Đã TẮT dịch vụ giữ nền trên điện thoại (Lệnh vẫn được bảo vệ trên sàn)"
                }
                _effects.tryEmit(SettingsUiEffect.ShowMessage(msg, false))
            }
            is SettingsUiEvent.SaveRemoteCloudConfig -> {
                val cleanUrl = event.serverUrl.trim()
                val stored = settingsRepository.loadRemoteCloudConfig()
                val cleanToken = event.apiToken.trim().ifBlank {
                    if (cleanUrl.isNotBlank()) stored.apiToken else ""
                }
                val config = RemoteCloudConfig(
                    enabled = cleanUrl.isNotBlank(),
                    serverUrl = cleanUrl,
                    apiToken = cleanToken
                )
                when (val res = settingsRepository.saveRemoteCloudConfig(config)) {
                    is AppResult.Success -> {
                        _effects.tryEmit(SettingsUiEffect.ShowMessage("✅ ${res.data}", false))
                    }
                    is AppResult.Failure -> {
                        logger.w("SETTINGS", "VM", "Save cloud config failed: ${res.error.technicalMessage}")
                        _effects.tryEmit(SettingsUiEffect.ShowMessage("⚠️ ${res.error.userMessage}", true))
                    }
                }
            }
            is SettingsUiEvent.TestRemoteCloudConnection -> {
                val stored = settingsRepository.loadRemoteCloudConfig()
                val effectiveUrl = event.serverUrl.trim().ifBlank { stored.serverUrl }
                val effectiveToken = event.apiToken.trim().ifBlank { stored.apiToken }
                val config = RemoteCloudConfig(
                    enabled = effectiveUrl.isNotBlank(),
                    serverUrl = effectiveUrl,
                    apiToken = effectiveToken
                )
                formState.value = formState.value.copy(isCloudBusy = true)
                viewModelScope.launch(exceptionHandler) {
                    when (val res = settingsRepository.testRemoteCloudConnection(config)) {
                        is AppResult.Success -> {
                            formState.value = formState.value.copy(isCloudBusy = false)
                            val st = res.data
                            _effects.emit(
                                SettingsUiEffect.ShowMessage(
                                    st.messageVi.ifBlank { "✅ Kết nối Cloud/VPS Server thành công!" },
                                    isError = !st.reachable
                                )
                            )
                        }
                        is AppResult.Failure -> {
                            logger.w("SETTINGS", "VM", "Test cloud server failed: ${res.error.technicalMessage}")
                            formState.value = formState.value.copy(isCloudBusy = false)
                            _effects.emit(SettingsUiEffect.ShowMessage("⚠️ ${res.error.userMessage}", true))
                        }
                    }
                }
            }
        }
    }

    fun loadSavedCredentials(platform: TradingPlatform, env: AccountEnv): PlatformCredentials =
        settingsRepository.loadCredentials(platform, env)

    private fun isEmptyCredentials(platform: TradingPlatform, creds: PlatformCredentials): Boolean =
        if (platform.isMt5) {
            creds.mt5Login.isBlank() &&
                creds.mt5Password.isBlank() &&
                creds.mt5BridgeUrl.isBlank() &&
                creds.mt5ApiToken.isBlank() &&
                creds.mt5AccountId.isBlank()
        } else {
            creds.apiKey.isBlank() && creds.apiSecret.isBlank()
        }
}
