package com.example.mybot.feature.settings.presentation

import android.os.Bundle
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
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentOnboardingSetupBinding
import kotlinx.coroutines.launch

/**
 * Full-screen One-Time First-Launch API Setup screen shown ONLY when
 * `checkOnboardingUseCase()` returns `true` (`!settingsRepository.isOnboardingCompleted()`).
 * Supports all 3 streamlined platforms: `Binance`, `Exness Direct API`, and `MT5 PC/VPS Bridge`.
 */
class FirstLaunchSetupFragment : Fragment() {

    private var _binding: FragmentOnboardingSetupBinding? = null
    private val binding get() = _binding!!

    private var onCompletedCallback: (() -> Unit)? = null
    private var isExnessSecretVisible: Boolean = false

    private val viewModel: SettingsViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            SettingsViewModel(
                marketRepository = c.marketRepository,
                settingsRepository = c.settingsRepository,
                featureFlags = c.featureFlags,
                verifyExchangeApiUseCase = c.verifyExchangeApiUseCase,
                saveExchangeApiUseCase = c.saveExchangeApiUseCase,
                clearExchangeApiUseCase = c.clearExchangeApiUseCase,
                completeOnboardingUseCase = c.completeOnboardingUseCase,
                logger = c.logger
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentOnboardingSetupBinding.inflate(inflater, container, false)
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
                            SettingsUiEffect.OnboardingCompleted -> {
                                onCompletedCallback?.invoke()
                            }
                            is SettingsUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                            SettingsUiEffect.ClearInputFields -> clearInputFields()
                        }
                    }
                }
            }
        }
    }

    private fun setupPlatformPills() {
        listOf(
            TradingPlatform.BINANCE to binding.onbPlatBinance,
            TradingPlatform.EXNESS to binding.onbPlatExness,
            TradingPlatform.MT5 to binding.onbPlatMt5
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
        binding.onbCardTestnet.setOnClickListener {
            if (viewModel.uiState.value.selectedEnv != AccountEnv.TESTNET) {
                clearInputFields()
            }
            viewModel.onEvent(SettingsUiEvent.SelectEnv(AccountEnv.TESTNET))
        }
        binding.onbCardMainnet.setOnClickListener {
            if (viewModel.uiState.value.selectedEnv != AccountEnv.MAINNET) {
                clearInputFields()
            }
            viewModel.onEvent(SettingsUiEvent.SelectEnv(AccountEnv.MAINNET))
        }
    }

    private fun clearInputFields() {
        isExnessSecretVisible = false
        applyExnessSecretMaskState()
        binding.onbEtApiKey.setText("")
        binding.onbEtApiSecret.setText("")
        binding.onbEtExnessApiKey.setText("")
        binding.onbEtExnessApiSecret.setText("")
        binding.onbEtExnessAccountId.setText("")
        binding.onbEtExnessBaseUrl.setText("")
        binding.onbEtMt5Login.setText("")
        binding.onbEtMt5Password.setText("")
        binding.onbEtMt5Server.setText("")
        binding.onbEtMt5BridgeUrl.setText("")
    }

    private fun applyExnessSecretMaskState() {
        val b = _binding ?: return
        val selStart = b.onbEtExnessApiSecret.selectionStart.coerceAtLeast(0)
        val selEnd = b.onbEtExnessApiSecret.selectionEnd.coerceAtLeast(0)
        b.onbEtExnessApiSecret.transformationMethod = if (isExnessSecretVisible) {
            null
        } else {
            PasswordTransformationMethod.getInstance()
        }
        val len = b.onbEtExnessApiSecret.text?.length ?: 0
        b.onbEtExnessApiSecret.setSelection(selStart.coerceAtMost(len), selEnd.coerceAtMost(len))
        b.onbBtnToggleExnessSecret.text = if (isExnessSecretVisible) "🙈 Ẩn" else "👁️ Hiện"
    }

    private fun setupActions() {
        binding.onbBtnToggleExnessSecret.setOnClickListener {
            isExnessSecretVisible = !isExnessSecretVisible
            applyExnessSecretMaskState()
        }
        binding.onbTvMt5ExnessSwitchTip.setOnClickListener {
            if (viewModel.uiState.value.selectedPlatform != TradingPlatform.EXNESS) {
                clearInputFields()
                viewModel.onEvent(SettingsUiEvent.SelectPlatform(TradingPlatform.EXNESS))
            }
        }
        binding.btnOnbVerify.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.VerifyCredentials(collectCredentials()))
        }
        binding.btnOnbSaveEnter.setOnClickListener {
            viewModel.onEvent(
                SettingsUiEvent.SaveAndActivate(
                    creds = collectCredentials(),
                    completeOnboarding = true
                )
            )
        }
        binding.btnOnbSkipDemo.setOnClickListener {
            viewModel.onEvent(SettingsUiEvent.SkipOnboardingDemo)
        }
    }

    private fun collectCredentials(): PlatformCredentials {
        val plat = viewModel.uiState.value.selectedPlatform
        val raw = when (plat) {
            TradingPlatform.EXNESS -> PlatformCredentials(
                apiKey = binding.onbEtExnessApiKey.text?.toString().orEmpty(),
                apiSecret = binding.onbEtExnessApiSecret.text?.toString().orEmpty(),
                exnessAccountId = binding.onbEtExnessAccountId.text?.toString().orEmpty(),
                exnessBaseUrl = binding.onbEtExnessBaseUrl.text?.toString().orEmpty()
                    .trim()
                    .ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL }
            )
            TradingPlatform.MT5 -> PlatformCredentials(
                mt5Login = binding.onbEtMt5Login.text?.toString().orEmpty(),
                mt5Password = binding.onbEtMt5Password.text?.toString().orEmpty(),
                mt5Server = binding.onbEtMt5Server.text?.toString().orEmpty(),
                mt5BridgeUrl = binding.onbEtMt5BridgeUrl.text?.toString().orEmpty()
            )
            TradingPlatform.BINANCE -> PlatformCredentials(
                apiKey = binding.onbEtApiKey.text?.toString().orEmpty(),
                apiSecret = binding.onbEtApiSecret.text?.toString().orEmpty()
            )
        }
        return CredentialSanitizer.sanitize(raw)
    }

    private fun render(state: SettingsUiState) {
        val ctx = requireContext()
        val plat = state.selectedPlatform
        val env = state.selectedEnv

        UiExtensions.applySelectablePill(binding.onbPlatBinance, plat == TradingPlatform.BINANCE)
        UiExtensions.applySelectablePill(binding.onbPlatExness, plat == TradingPlatform.EXNESS)
        UiExtensions.applySelectablePill(binding.onbPlatMt5, plat == TradingPlatform.MT5)

        binding.onbCardTestnet.setBackgroundResource(
            if (env == AccountEnv.TESTNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )
        binding.onbCardMainnet.setBackgroundResource(
            if (env == AccountEnv.MAINNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )

        binding.onbTvTestnetTitle.text = when (plat) {
            TradingPlatform.BINANCE -> "🧪 TESTNET (Tiền Ảo)"
            TradingPlatform.EXNESS -> "🧪 EXNESS DEMO (\$10k)"
            TradingPlatform.MT5 -> "🧪 MT5 DEMO (\$10k)"
        }
        binding.onbTvMainnetTitle.text = when (plat) {
            TradingPlatform.BINANCE -> "🏦 MAINNET (Tiền Thật)"
            TradingPlatform.EXNESS -> "🏦 EXNESS LIVE (API Thật)"
            TradingPlatform.MT5 -> "🏦 MT5 LIVE (Bridge)"
        }

        binding.onbTvFormTitle.text = "Bước 3: Kết nối ${plat.shortBadge} (${env.labelFor(plat)})"
        binding.onbLayoutCrypto.visibility = if (plat == TradingPlatform.BINANCE) View.VISIBLE else View.GONE
        binding.onbLayoutExnessFields.visibility = if (plat == TradingPlatform.EXNESS) View.VISIBLE else View.GONE
        binding.onbLayoutMt5.visibility = if (plat == TradingPlatform.MT5) View.VISIBLE else View.GONE

        binding.btnOnbVerify.isEnabled = !state.isBusy
        binding.btnOnbSaveEnter.isEnabled = !state.isBusy
        binding.btnOnbSkipDemo.isEnabled = !state.isBusy

        val fb = state.feedbackMessage
        if (fb.isNullOrBlank()) {
            binding.onbTvFeedback.visibility = View.GONE
        } else {
            binding.onbTvFeedback.visibility = View.VISIBLE
            binding.onbTvFeedback.text = fb
            binding.onbTvFeedback.setTextColor(
                ContextCompat.getColor(ctx, if (state.feedbackIsSuccess) R.color.bull_green else R.color.binance_gold)
            )
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance(onCompleted: () -> Unit): FirstLaunchSetupFragment =
            FirstLaunchSetupFragment().apply {
                onCompletedCallback = onCompleted
            }
    }
}
