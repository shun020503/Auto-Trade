package com.example.mybot.feature.settings.presentation

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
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
 * - 2 Optimized Platforms (Binance & MetaTrader 5 / Exness) with Testnet/Mainnet Android Keystore AES-256-GCM API Vault
 * - RAM Saver Mode toggling `FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED`
 * - Live MT5 Diagnostics (`-10003`) & 2-Way 4-Step Guide
 */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private var isSyncingRamSwitch: Boolean = false
    private var isSyncingGuardianSwitch: Boolean = false
    private var selectedExnessSuffix: String = "m"
    private var lastLoadedMt5EnvKey: String = ""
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
            TradingPlatform.BINANCE to binding.pillPlatBinance,
            TradingPlatform.MT5 to binding.pillPlatMt5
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
        binding.btnInstantMt5Demo.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.ActivateInstantMt5Demo)
        }
        binding.switchRamSaver.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingRamSwitch) {
                viewModel.onEvent(SettingsUiEvent.SetRamSaverMode(isChecked))
            }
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
        val currentState = viewModel.uiState.value
        val savedRegion = if (currentState.selectedPlatform.isMt5) {
            viewModel.loadSavedCredentials(TradingPlatform.MT5, currentState.selectedEnv)
                .mt5Region
                .trim()
                .ifBlank { "london" }
        } else {
            "london"
        }
        val inputRegion = binding.etMt5Region.text?.toString().orEmpty().trim()
        return CredentialSanitizer.sanitize(
            PlatformCredentials(
                apiKey = binding.etApiKey.text?.toString().orEmpty(),
                apiSecret = binding.etApiSecret.text?.toString().orEmpty(),
                mt5Login = binding.etMt5Login.text?.toString().orEmpty(),
                mt5Password = binding.etMt5Password.text?.toString().orEmpty(),
                mt5Server = binding.etMt5Server.text?.toString().orEmpty(),
                mt5BridgeUrl = binding.etMt5BridgeUrl.text?.toString().orEmpty(),
                exnessSymbolSuffix = selectedExnessSuffix,
                mt5ApiToken = binding.etMt5ApiToken.text?.toString().orEmpty(),
                mt5AccountId = binding.etMt5AccountId.text?.toString().orEmpty(),
                mt5Region = inputRegion.ifBlank { savedRegion }
            )
        )
    }

    private fun clearInputFields() {
        lastLoadedMt5EnvKey = ""
        binding.etApiKey.setText("")
        binding.etApiSecret.setText("")
        binding.etMt5Login.setText("")
        binding.etMt5Password.setText("")
        binding.etMt5Server.setText("")
        binding.etMt5BridgeUrl.setText("")
        binding.etMt5ApiToken.setText("")
        binding.etMt5AccountId.setText("")
        binding.etMt5Region.setText("")
    }

    private fun render(state: SettingsUiState) {
        val ctx = requireContext()
        val plat = state.selectedPlatform
        val env = state.selectedEnv

        UiExtensions.applySelectablePill(binding.pillPlatBinance, plat == TradingPlatform.BINANCE)
        UiExtensions.applySelectablePill(binding.pillPlatMt5, plat == TradingPlatform.MT5)

        binding.cardEnvTestnet.setBackgroundResource(
            if (env == AccountEnv.TESTNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )
        binding.cardEnvMainnet.setBackgroundResource(
            if (env == AccountEnv.MAINNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )

        binding.tvEnvTestnetTitle.text = if (plat.isMt5) "🧪 MT5 DEMO ($10k)" else "🧪 TESTNET (Thử Nghiệm)"
        binding.tvEnvMainnetTitle.text = if (plat.isMt5) "🏦 MT5 LIVE (Thật)" else "🏦 MAINNET (Tiền Thật)"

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
            binding.tvEnvTestnetVault.text = if (plat.isMt5) "✅ Sẵn sàng Demo ($10k)" else "Chưa lưu khóa riêng"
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
        binding.layoutCryptoFields.visibility = if (plat.isMt5) View.GONE else View.VISIBLE
        binding.layoutMt5Fields.visibility = if (plat.isMt5) View.VISIBLE else View.GONE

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

        // RAM Saver Switch
        if (binding.switchRamSaver.isChecked != state.ramSaverEnabled) {
            isSyncingRamSwitch = true
            try {
                binding.switchRamSaver.isChecked = state.ramSaverEnabled
            } finally {
                isSyncingRamSwitch = false
            }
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

        // MT5 Diagnostics (-10003), MetaApi Cloud Direct, Exness Suffix & Guide Card
        binding.cardMt5Guide.visibility = if (plat.isMt5) View.VISIBLE else View.GONE
        if (plat.isMt5) {
            val diag = state.authStatus.mt5Diagnostics
            val mt5Key = "${plat.id}_${env.id}"
            val savedCreds = viewModel.loadSavedCredentials(TradingPlatform.MT5, env)
            if (lastLoadedMt5EnvKey != mt5Key) {
                lastLoadedMt5EnvKey = mt5Key
                val rawSuffix = savedCreds.exnessSymbolSuffix.trim().lowercase(Locale.US)
                selectedExnessSuffix = when (rawSuffix) {
                    "c" -> "c"
                    "" -> ""
                    else -> "m"
                }
                if (!binding.etMt5Region.hasFocus() && binding.etMt5Region.text.isNullOrBlank()) {
                    binding.etMt5Region.setText(savedCreds.mt5Region.ifBlank { "london" })
                }
            }
            binding.etMt5ApiToken.hint = if (savedCreds.mt5ApiToken.isNotBlank()) {
                "Đã lưu MetaApi Token Keystore (nhập mới để thay đổi)"
            } else {
                "Dán MetaApi Cloud Auth Token (mã hóa Keystore)"
            }
            binding.etMt5AccountId.hint = if (savedCreds.mt5AccountId.isNotBlank()) {
                "Đã lưu: ${CredentialVault.maskSecret(savedCreds.mt5AccountId)} (nhập lại để đổi)"
            } else {
                "VD: e2f4a6b8-1122-3344-5566-778899aabbcc"
            }
            binding.etMt5Region.hint = "Mặc định: ${savedCreds.mt5Region.ifBlank { "london" }} (london / singapore / new-york)"
            syncExnessSuffixPills()

            val exnessLiveActive = diag.exnessLiveFeedActive ||
                ctx.appContainer.exchangeStrategyRegistry.get(TradingPlatform.MT5).isExnessLiveFeedActive()
            when {
                diag.hasCloudApiConnected -> {
                    binding.tvMt5ExnessFeedStatus.text = "☁️ Nguồn Chart: MetaApi Cloud → Exness Live (${diag.cloudRegion})"
                    binding.tvMt5ExnessFeedStatus.setBackgroundResource(R.drawable.bg_pill_bull)
                    binding.tvMt5ExnessFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
                }
                exnessLiveActive -> {
                    binding.tvMt5ExnessFeedStatus.text = "⚡ Nguồn Chart: Exness MT5 Live"
                    binding.tvMt5ExnessFeedStatus.setBackgroundResource(R.drawable.bg_pill_bull)
                    binding.tvMt5ExnessFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
                }
                else -> {
                    binding.tvMt5ExnessFeedStatus.text = "📡 Nguồn Chart: Swissquote Spot BBO + Binance WS"
                    binding.tvMt5ExnessFeedStatus.setBackgroundResource(R.drawable.bg_pill_info)
                    binding.tvMt5ExnessFeedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
                }
            }

            val transportState = when {
                diag.bridgeConnected -> "Đã kết nối PC Bridge (${diag.bridgeUrl})"
                diag.hasCloudApiConnected -> "Đã kết nối MetaApi Cloud Direct (Region: ${diag.cloudRegion})"
                else -> "Chưa nối MetaApi Cloud / PC Bridge (Đang dùng MT5 Demo Engine)"
            }
            binding.tvMt5DiagLive.text =
                "• Nguồn dữ liệu: ${diag.liveFeedSource}\n" +
                    "• MT5 Demo Engine: $${PriceFormatter.formatUsdt(diag.demoBalanceUsd)} USD\n" +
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
                append("\n• Vị thế: ${status.openPositionsCount} • Equity: $${PriceFormatter.formatUsdt(status.totalEquityUsd)} • PnL: $pnlStr")
                append("\n• Exness MT5 Live: $exnessTag")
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
        binding.switchRamSaver.setOnCheckedChangeListener(null)
        binding.switchGuardianKeepAlive.setOnCheckedChangeListener(null)
        lastLoadedMt5EnvKey = ""
        cloudUrlInitialized = false
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val ARG_FOCUS_PLATFORM = "focus_platform"
    }
}
