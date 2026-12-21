package com.example.mybot.feature.settings.presentation

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.method.PasswordTransformationMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.RemoteCloudStatus
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.service.BotGuardianService
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentSettingsBinding
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Dedicated Settings (`⚙️ Cài Đặt`) screen managing:
 * - 3 Streamlined Platforms (`Binance`, `Exness Direct API`, `MT5 PC/VPS Bridge`) with
 *   Testnet/Demo & Mainnet/Live Android Keystore AES-256-GCM API Vault
 * - 24/7 Background Guardian & Remote Cloud/VPS Configuration
 * - Live MT5 Bridge Diagnostics (`-10003`) & Exness Suffix Controls
 */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private var isSyncingGuardianSwitch: Boolean = false
    private var isExnessSecretVisible: Boolean = false
    private var selectedExnessSuffix: String = "m"
    private var lastLoadedFormEnvKey: String = ""
    private var cloudUrlInitialized: Boolean = false

    private val viewModel: SettingsViewModel by viewModels {
        val c = requireContext().appContainer
        val focusPlat = arguments?.getString(ARG_FOCUS_PLATFORM)?.let { TradingPlatform.fromId(it) }
        viewModelFactory {
            SettingsViewModel(
                marketRepository = c.marketRepository,
                settingsRepository = c.settingsRepository,
                featureFlags = c.featureFlags,
                verifyExchangeApiUseCase = c.verifyExchangeApiUseCase,
                saveExchangeApiUseCase = c.saveExchangeApiUseCase,
                clearExchangeApiUseCase = c.clearExchangeApiUseCase,
                completeOnboardingUseCase = c.completeOnboardingUseCase,
                logger = c.logger,
                initialPlatform = focusPlat
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        applyExnessSecretMaskState()
        setupPlatformPills()
        setupEnvCards()
        setupActions()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { render(it) }
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is SettingsUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                            SettingsUiEffect.ClearInputFields -> clearInputFields()
                            SettingsUiEffect.OnboardingCompleted -> Unit
                        }
                    }
                }
            }
        }
    }

    private fun setupPlatformPills() {
        listOf(
            TradingPlatform.BINANCE to binding.btnPlatBinance,
            TradingPlatform.EXNESS to binding.btnPlatExness,
            TradingPlatform.MT5 to binding.btnPlatMt5
        ).forEach { (plat, pill) ->
            pill.setOnClickListener {
                if (viewModel.uiState.value.selectedPlatform != plat) {
                    clearInputFields()
                }
                viewModel.onEvent(SettingsUiEvent.SelectPlatform(plat))
            }
        }
    }

    private fun setupEnvCards() {
        binding.cardEnvTestnet.setOnClickListener {
            if (viewModel.uiState.value.selectedEnv != AccountEnv.TESTNET) {
                clearInputFields()
            }
            viewModel.onEvent(SettingsUiEvent.SelectEnv(AccountEnv.TESTNET))
        }
        binding.cardEnvMainnet.setOnClickListener {
            if (viewModel.uiState.value.selectedEnv != AccountEnv.MAINNET) {
                clearInputFields()
            }
            viewModel.onEvent(SettingsUiEvent.SelectEnv(AccountEnv.MAINNET))
        }
    }

    private fun setupActions() {
        binding.btnQuickActivateSelected.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.QuickActivateSelected)
        }
        binding.btnVerifyConn.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.VerifyCredentials(collectCredentials()))
        }
        binding.btnSaveActivateConn.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.SaveAndActivate(collectCredentials(), completeOnboarding = false))
        }
        binding.btnClearConnKeys.setOnClickListener {
            val st = viewModel.uiState.value
            UiExtensions.showConfirmDialog(
                context = requireContext(),
                title = "🗑️ Xóa Khóa ${st.selectedPlatform.shortBadge} (${st.selectedEnv.id})?",
                message = "Thao tác này sẽ xóa khóa đã mã hóa khỏi Android Keystore trên thiết bị này.",
                positiveText = "Xóa Khóa",
                onConfirm = { viewModel.onEvent(SettingsUiEvent.ClearCredentials) }
            )
        }
        binding.btnToggleExnessSecret.setOnClickListener {
            isExnessSecretVisible = !isExnessSecretVisible
            applyExnessSecretMaskState()
        }
        binding.tvMt5ExnessSwitchTip.setOnClickListener {
            if (viewModel.uiState.value.selectedPlatform != TradingPlatform.EXNESS) {
                clearInputFields()
                viewModel.onEvent(SettingsUiEvent.SelectPlatform(TradingPlatform.EXNESS))
            }
        }
        binding.btnInstantMt5Demo.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.ActivateInstantMt5Demo)
        }
        binding.switchGuardianKeepAlive.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingGuardianSwitch) {
                viewModel.onEvent(SettingsUiEvent.SetGuardianKeepAlive(isChecked))
                BotGuardianService.syncWithContainer(requireContext())
            }
        }
        binding.btnOpenBatterySettings.setOnClickListener {
            openBatteryOptimizationSettings()
        }
        binding.btnOpenNotificationSettings.setOnClickListener {
            requireContext().appContainer.navigationBus.emit(AppNavCommand.OpenNotifications)
        }
        binding.btnOpenAppUpdates.setOnClickListener {
            requireContext().appContainer.navigationBus.emit(AppNavCommand.OpenUpdates)
        }
        listOf(
            "m" to binding.chipExnessStdM,
            "c" to binding.chipExnessCentC,
            "" to binding.chipExnessRaw
        ).forEach { (suffix, chip) ->
            chip.setOnClickListener {
                selectedExnessSuffix = suffix
                syncExnessSuffixPills()
            }
        }
        binding.btnTestCloudServer.setOnClickListener {
            viewModel.onEvent(
                SettingsUiEvent.TestRemoteCloudConnection(
                    serverUrl = binding.etCloudServerUrl.text?.toString().orEmpty(),
                    apiToken = binding.etCloudApiToken.text?.toString().orEmpty()
                )
            )
        }
        binding.btnSaveCloudServer.setOnClickListener {
            viewModel.onEvent(
                SettingsUiEvent.SaveRemoteCloudConfig(
                    serverUrl = binding.etCloudServerUrl.text?.toString().orEmpty(),
                    apiToken = binding.etCloudApiToken.text?.toString().orEmpty()
                )
            )
            binding.etCloudApiToken.setText("")
        }
    }

    private fun applyExnessSecretMaskState() {
        val b = _binding ?: return
        val selStart = b.etExnessApiSecret.selectionStart.coerceAtLeast(0)
        val selEnd = b.etExnessApiSecret.selectionEnd.coerceAtLeast(0)
        b.etExnessApiSecret.transformationMethod = if (isExnessSecretVisible) {
            null
        } else {
            PasswordTransformationMethod.getInstance()
        }
        val len = b.etExnessApiSecret.text?.length ?: 0
        b.etExnessApiSecret.setSelection(selStart.coerceAtMost(len), selEnd.coerceAtMost(len))
        b.btnToggleExnessSecret.text = if (isExnessSecretVisible) "🙈 Ẩn" else "👁️ Hiện"
    }

    private fun openBatteryOptimizationSettings() {
        val ctx = requireContext()
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (primaryErr: Exception) {
            ctx.appContainer.logger.w(
                "SETTINGS",
                "UI",
                "Battery optimization settings unavailable: ${primaryErr.javaClass.simpleName}"
            )
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", ctx.packageName, null)
                }
                startActivity(fallback)
            } catch (fallbackErr: Exception) {
                ctx.appContainer.logger.w(
                    "SETTINGS",
                    "UI",
                    "App details settings unavailable: ${fallbackErr.javaClass.simpleName}"
                )
                UiExtensions.showQuantSnackbar(
                    binding.root,
                    "Hãy mở Cài đặt Android → Ứng dụng → ApexQuant → Pin → Không hạn chế.",
                    isError = false
                )
            }
        }
    }

    private fun syncExnessSuffixPills() {
        val b = _binding ?: return
        UiExtensions.applySelectablePill(b.chipExnessStdM, selectedExnessSuffix == "m")
        UiExtensions.applySelectablePill(b.chipExnessCentC, selectedExnessSuffix == "c")
        UiExtensions.applySelectablePill(b.chipExnessRaw, selectedExnessSuffix.isEmpty())
    }

    private fun collectCredentials(): PlatformCredentials {
        val plat = viewModel.uiState.value.selectedPlatform
        val raw = when (plat) {
            TradingPlatform.EXNESS -> PlatformCredentials(
                apiKey = binding.etExnessApiKey.text?.toString().orEmpty(),
                apiSecret = binding.etExnessApiSecret.text?.toString().orEmpty(),
                exnessAccountId = binding.etExnessAccountId.text?.toString().orEmpty(),
                exnessBaseUrl = binding.etExnessBaseUrl.text?.toString().orEmpty()
                    .trim()
                    .ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL },
                exnessWsBaseUrl = binding.etExnessWsBaseUrl.text?.toString().orEmpty()
            )
            TradingPlatform.MT5 -> PlatformCredentials(
                mt5Login = binding.etMt5Login.text?.toString().orEmpty(),
                mt5Password = binding.etMt5Password.text?.toString().orEmpty(),
                mt5Server = binding.etMt5Server.text?.toString().orEmpty(),
                mt5BridgeUrl = binding.etMt5BridgeUrl.text?.toString().orEmpty(),
                exnessSymbolSuffix = selectedExnessSuffix
            )
            TradingPlatform.BINANCE -> PlatformCredentials(
                apiKey = binding.etApiKey.text?.toString().orEmpty(),
                apiSecret = binding.etApiSecret.text?.toString().orEmpty()
            )
        }
        return CredentialSanitizer.sanitize(raw)
    }

    private fun clearInputFields() {
        lastLoadedFormEnvKey = ""
        isExnessSecretVisible = false
        applyExnessSecretMaskState()
        binding.etApiKey.setText("")
        binding.etApiSecret.setText("")
        binding.etExnessApiKey.setText("")
        binding.etExnessApiSecret.setText("")
        binding.etExnessAccountId.setText("")
        binding.etExnessBaseUrl.setText("")
        binding.etExnessWsBaseUrl.setText("")
        binding.etMt5Login.setText("")
        binding.etMt5Password.setText("")
        binding.etMt5Server.setText("")
        binding.etMt5BridgeUrl.setText("")
    }

    private fun render(state: SettingsUiState) {
        val ctx = requireContext()
        val plat = state.selectedPlatform
        val env = state.selectedEnv

        UiExtensions.applySelectablePill(binding.btnPlatBinance, plat == TradingPlatform.BINANCE)
        UiExtensions.applySelectablePill(binding.btnPlatExness, plat == TradingPlatform.EXNESS)
        UiExtensions.applySelectablePill(binding.btnPlatMt5, plat == TradingPlatform.MT5)

        binding.cardEnvTestnet.setBackgroundResource(
            if (env == AccountEnv.TESTNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )
        binding.cardEnvMainnet.setBackgroundResource(
            if (env == AccountEnv.MAINNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )

        binding.tvEnvTestnetTitle.text = when (plat) {
            TradingPlatform.BINANCE -> "🧪 TESTNET (Tiền Ảo)"
            TradingPlatform.EXNESS -> "🧪 EXNESS DEMO (\$10k)"
            TradingPlatform.MT5 -> "🧪 MT5 DEMO (\$10k)"
        }
        binding.tvEnvMainnetTitle.text = when (plat) {
            TradingPlatform.BINANCE -> "🏦 MAINNET (Tiền Thật)"
            TradingPlatform.EXNESS -> "🏦 EXNESS LIVE (API Thật)"
            TradingPlatform.MT5 -> "🏦 MT5 LIVE (Bridge)"
        }

        val testInfo = state.authStatus.envMap[plat to AccountEnv.TESTNET]
        val mainInfo = state.authStatus.envMap[plat to AccountEnv.MAINNET]
        val vault = ctx.appContainer.credentialVault
        val vaultEncryptedBadge = if (vault.isStrongBoxBacked()) {
            "🔒 Đã mã hóa StrongBox"
        } else {
            "🔒 Đã mã hóa Keystore"
        }
        val hwSuffix = when {
            vault.isStrongBoxBacked() -> " [Chip phần cứng StrongBox đang bật]"
            vault.isHardwareKeystoreActive() -> " [Phần cứng TEE Keystore đang bật]"
            else -> ""
        }
        binding.tvVaultSecurityNotice.text =
            "🔒 Khóa API được mã hóa cục bộ bằng Android Keystore (AES-256-GCM), tự xóa bộ nhớ đệm sau khi ký lệnh và bị chặn tuyệt đối khỏi Cloud Backup / chuyển thiết bị.$hwSuffix"

        if (testInfo?.configured == true) {
            binding.tvEnvTestnetVault.text = vaultEncryptedBadge
            binding.tvEnvTestnetVault.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            binding.tvEnvTestnetMask.text = testInfo.maskedKey.ifBlank { testInfo.sourceLabel }
        } else {
            binding.tvEnvTestnetVault.text = if (plat.isLotBased) "✅ Sẵn sàng Demo (\$10k)" else "Chưa lưu khóa riêng"
            binding.tvEnvTestnetVault.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            binding.tvEnvTestnetMask.text = "Paper / Testnet sẵn sàng"
        }

        if (mainInfo?.configured == true) {
            binding.tvEnvMainnetVault.text = vaultEncryptedBadge
            binding.tvEnvMainnetVault.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            binding.tvEnvMainnetMask.text = mainInfo.maskedKey.ifBlank { mainInfo.sourceLabel }
        } else {
            binding.tvEnvMainnetVault.text = "Chưa cấu hình"
            binding.tvEnvMainnetVault.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            binding.tvEnvMainnetMask.text = "Nhập khóa để dùng tiền thật"
        }

        val isAlreadyActive = state.activePlatform == plat && state.activeEnv == env
        binding.btnQuickActivateSelected.text = if (isAlreadyActive) {
            "✅ Đang Hoạt Động: ${plat.shortBadge} • ${env.labelFor(plat)}"
        } else {
            "⚡ Chuyển Nhanh Sang ${plat.shortBadge} • ${env.labelFor(plat)}"
        }

        binding.tvCredFormTitle.text = "🔑 Cấu Hình • ${plat.shortBadge} (${env.labelFor(plat)})"
        binding.layoutCryptoFields.visibility = if (plat == TradingPlatform.BINANCE) View.VISIBLE else View.GONE
        binding.layoutExnessFields.visibility = if (plat == TradingPlatform.EXNESS) View.VISIBLE else View.GONE
        binding.layoutMt5Fields.visibility = if (plat == TradingPlatform.MT5) View.VISIBLE else View.GONE

        binding.btnVerifyConn.isEnabled = !state.isBusy
        binding.btnSaveActivateConn.isEnabled = !state.isBusy
        binding.btnClearConnKeys.isEnabled = !state.isBusy

        val fb = state.feedbackMessage
        if (fb.isNullOrBlank()) {
            binding.tvSettingsFeedback.visibility = View.GONE
        } else {
            binding.tvSettingsFeedback.visibility = View.VISIBLE
            binding.tvSettingsFeedback.text = fb
            binding.tvSettingsFeedback.setTextColor(
                ContextCompat.getColor(ctx, if (state.feedbackIsSuccess) R.color.bull_green else R.color.binance_gold)
            )
        }

        // Guardian 24/7 Switch & Remote Cloud/VPS Section
        if (binding.switchGuardianKeepAlive.isChecked != state.guardianKeepAliveEnabled) {
            isSyncingGuardianSwitch = true
            try {
                binding.switchGuardianKeepAlive.isChecked = state.guardianKeepAliveEnabled
            } finally {
                isSyncingGuardianSwitch = false
            }
        }
        val cloudCfg = state.remoteCloudConfig
        if (!cloudUrlInitialized && !binding.etCloudServerUrl.hasFocus()) {
            cloudUrlInitialized = true
            if (cloudCfg.serverUrl.isNotBlank()) {
                binding.etCloudServerUrl.setText(cloudCfg.serverUrl)
            }
        }
        binding.etCloudApiToken.hint = if (cloudCfg.apiToken.isNotBlank()) {
            "Đã lưu token Keystore (để trống để giữ nguyên)"
        } else {
            "Mã bảo mật QUANT_SERVER_TOKEN (mã hóa Keystore)"
        }
        binding.btnTestCloudServer.isEnabled = !state.isCloudBusy
        binding.btnSaveCloudServer.isEnabled = !state.isCloudBusy
        binding.btnTestCloudServer.text = if (state.isCloudBusy) "⏳ Đang kiểm tra..." else "🔍 Kiểm Tra Server"
        renderCloudStatus(state.remoteCloudStatus, cloudCfg.enabled)

        // Updates Log Shortcut Card (reactive StateFlow feature-flag controlled)
        binding.cardOpenUpdates.visibility = if (state.updatesLogEnabled) View.VISIBLE else View.GONE

        val formKey = "${plat.id}_${env.id}"
        val registry = ctx.appContainer.exchangeStrategyRegistry

        // Exness Direct Trading API section hints & live feed badge
        if (plat == TradingPlatform.EXNESS) {
            val savedExness = viewModel.loadSavedCredentials(TradingPlatform.EXNESS, env)
            if (lastLoadedFormEnvKey != formKey) {
                lastLoadedFormEnvKey = formKey
                if (!binding.etExnessBaseUrl.hasFocus() && binding.etExnessBaseUrl.text.isNullOrBlank()) {
                    val savedBase = savedExness.exnessBaseUrl.trim()
                    if (savedBase.isNotBlank() && savedBase != PlatformCredentials.DEFAULT_EXNESS_API_URL) {
                        binding.etExnessBaseUrl.setText(savedBase)
                    }
                }
                if (!binding.etExnessWsBaseUrl.hasFocus() && binding.etExnessWsBaseUrl.text.isNullOrBlank()) {
                    val savedWs = savedExness.exnessWsBaseUrl.trim()
                    if (savedWs.isNotBlank()) {
                        binding.etExnessWsBaseUrl.setText(savedWs)
                    }
                }
            }
            binding.etExnessApiKey.hint = if (savedExness.apiKey.isNotBlank()) {
                "Đã lưu Keystore: ${CredentialVault.maskSecret(savedExness.apiKey)} (nhập mới để đổi)"
            } else {
                "Dán Exness API Key (EXN-API-KEY)"
            }
            binding.etExnessApiSecret.hint = if (savedExness.apiSecret.isNotBlank()) {
                "Đã lưu Secret/Private Key Keystore (nhập mới để đổi)"
            } else {
                "Dán Ed25519 Private Key (PEM / Hex / Base64) hoặc Bearer Token"
            }
            binding.etExnessAccountId.hint = if (savedExness.exnessAccountId.isNotBlank()) {
                "Đã lưu: ${CredentialVault.maskSecret(savedExness.exnessAccountId)} (nhập mới để đổi)"
            } else {
                "VD: 15000044623"
            }
            binding.etExnessBaseUrl.hint =
                "Mặc định: ${savedExness.exnessBaseUrl.ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL }}"
            binding.etExnessWsBaseUrl.hint = if (savedExness.exnessWsBaseUrl.isNotBlank()) {
                "Đã lưu: ${savedExness.exnessWsBaseUrl}"
            } else {
                "Để trống để tự động nhận diện WSS từ Exness API"
            }

            val exnessDirectLive = if (TradingPlatform.EXNESS in registry.allPlatforms()) {
                registry.get(TradingPlatform.EXNESS).isExnessLiveFeedActive()
            } else {
                false
            }
            if (exnessDirectLive) {
                binding.tvExnessDirectFeedStatus.text = "⚡ Nguồn Chart: Exness Direct WS (Live API)"
                binding.tvExnessDirectFeedStatus.setBackgroundResource(R.drawable.bg_pill_bull)
                binding.tvExnessDirectFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            } else {
                binding.tvExnessDirectFeedStatus.text = "📡 Nguồn Chart: Exness Demo • Swissquote Spot BBO + Binance WS"
                binding.tvExnessDirectFeedStatus.setBackgroundResource(R.drawable.bg_pill_info)
                binding.tvExnessDirectFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            }
        }

        // MT5 Diagnostics (-10003), PC/VPS Bridge (150ms WS), Exness Suffix & Guide Card
        binding.cardMt5Guide.visibility = if (plat == TradingPlatform.MT5) View.VISIBLE else View.GONE
        if (plat == TradingPlatform.MT5) {
            val diag = state.authStatus.mt5Diagnostics
            val savedCreds = viewModel.loadSavedCredentials(TradingPlatform.MT5, env)
            if (lastLoadedFormEnvKey != formKey) {
                lastLoadedFormEnvKey = formKey
                val rawSuffix = savedCreds.exnessSymbolSuffix.trim().lowercase(Locale.US)
                selectedExnessSuffix = when (rawSuffix) {
                    "c" -> "c"
                    "" -> ""
                    else -> "m"
                }
            }
            syncExnessSuffixPills()

            val mt5LiveActive = diag.exnessLiveFeedActive || (
                TradingPlatform.MT5 in registry.allPlatforms() &&
                    registry.get(TradingPlatform.MT5).isExnessLiveFeedActive()
                )
            when {
                diag.bridgeWsConnected || mt5LiveActive || diag.bridgeConnected -> {
                    binding.tvMt5ExnessFeedStatus.text = "⚡ MT5 Bridge WS (150ms)"
                    binding.tvMt5ExnessFeedStatus.setBackgroundResource(R.drawable.bg_pill_bull)
                    binding.tvMt5ExnessFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
                }
                else -> {
                    binding.tvMt5ExnessFeedStatus.text = "📡 Swissquote Spot BBO + Binance WS"
                    binding.tvMt5ExnessFeedStatus.setBackgroundResource(R.drawable.bg_pill_info)
                    binding.tvMt5ExnessFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
                }
            }

            val transportState = when {
                diag.bridgeConnected && diag.bridgeWsConnected ->
                    "Đã kết nối PC/VPS Bridge WS 150ms (${diag.bridgeUrl})"
                diag.bridgeConnected ->
                    "Đã kết nối PC/VPS Bridge REST (${diag.bridgeUrl})"
                else ->
                    "Chưa nối PC/VPS Bridge (Đang dùng MT5 Demo Engine)"
            }
            binding.tvMt5DiagLive.text =
                "• Nguồn dữ liệu: ${diag.liveFeedSource}\n" +
                    "• MT5 Demo Engine: \$${PriceFormatter.formatUsdt(diag.demoBalanceUsd)} USD\n" +
                    "• Kết nối MT5: $transportState\n" +
                    "• Chẩn đoán (${diag.errorCode}): ${diag.diagnosisVi}"
        }
    }

    private fun renderCloudStatus(status: RemoteCloudStatus, enabled: Boolean) {
        val ctx = requireContext()
        if (status.reachable) {
            val autoTag = if (status.autoTrading) "BẬT" else "TẮT"
            val exnessTag = if (status.mt5ExnessConnected) "✅ Online" else "Offline"
            val verPart = if (status.apiVersion.isNotBlank()) " • API ${status.apiVersion}" else ""
            val platPart = if (status.platform.isNotBlank()) " • ${status.platform}" else ""
            val pnlStr = PriceFormatter.formatUsdt(status.unrealizedPnlUsd, signed = true)
            binding.tvCloudServerStatus.text = buildString {
                append(status.messageVi.ifBlank { "✅ Đã kết nối máy chủ Cloud/VPS 24/7" })
                append("\n• Hệ thống$verPart$platPart • AutoBot: $autoTag")
                append("\n• Vị thế: ${status.openPositionsCount} • Equity: \$${PriceFormatter.formatUsdt(status.totalEquityUsd)} • PnL: $pnlStr")
                append("\n• Exness / MT5 Live: $exnessTag")
            }
            binding.tvCloudServerStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            binding.tvCloudServerStatus.text = status.messageVi.ifBlank {
                if (enabled) "⏳ Đã lưu cấu hình Cloud/VPS — nhấn 'Kiểm Tra Server' để xác thực."
                else "Chưa kết nối máy chủ Cloud/VPS 24/7"
            }
            binding.tvCloudServerStatus.setTextColor(
                ContextCompat.getColor(ctx, if (enabled) R.color.binance_gold else R.color.text_secondary)
            )
        }
    }

    override fun onDestroyView() {
        binding.switchGuardianKeepAlive.setOnCheckedChangeListener(null)
        lastLoadedFormEnvKey = ""
        cloudUrlInitialized = false
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val ARG_FOCUS_PLATFORM = "focus_platform"
    }
}
