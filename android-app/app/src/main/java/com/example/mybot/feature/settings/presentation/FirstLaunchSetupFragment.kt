package com.example.mybot.feature.settings.presentation

import android.os.Bundle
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
 */
class FirstLaunchSetupFragment : Fragment() {

    private var _binding: FragmentOnboardingSetupBinding? = null
    private val binding get() = _binding!!

    private var onCompletedCallback: (() -> Unit)? = null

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
            TradingPlatform.MT5 to binding.onbPlatMt5,
            TradingPlatform.BYBIT to binding.onbPlatBybit,
            TradingPlatform.OKX to binding.onbPlatOkx,
            TradingPlatform.BITGET to binding.onbPlatBitget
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
        binding.onbEtApiKey.setText("")
        binding.onbEtApiSecret.setText("")
        binding.onbEtPassphrase.setText("")
        binding.onbEtMt5Login.setText("")
        binding.onbEtMt5Password.setText("")
        binding.onbEtMt5Server.setText("")
        binding.onbEtMt5BridgeUrl.setText("")
    }

    private fun setupActions() {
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

    private fun collectCredentials(): PlatformCredentials = CredentialSanitizer.sanitize(
        PlatformCredentials(
            apiKey = binding.onbEtApiKey.text?.toString().orEmpty(),
            apiSecret = binding.onbEtApiSecret.text?.toString().orEmpty(),
            passphrase = binding.onbEtPassphrase.text?.toString().orEmpty(),
            mt5Login = binding.onbEtMt5Login.text?.toString().orEmpty(),
            mt5Password = binding.onbEtMt5Password.text?.toString().orEmpty(),
            mt5Server = binding.onbEtMt5Server.text?.toString().orEmpty(),
            mt5BridgeUrl = binding.onbEtMt5BridgeUrl.text?.toString().orEmpty()
        )
    )

    private fun render(state: SettingsUiState) {
        val ctx = requireContext()
        val plat = state.selectedPlatform
        val env = state.selectedEnv

        UiExtensions.applySelectablePill(binding.onbPlatBinance, plat == TradingPlatform.BINANCE)
        UiExtensions.applySelectablePill(binding.onbPlatMt5, plat == TradingPlatform.MT5)
        UiExtensions.applySelectablePill(binding.onbPlatBybit, plat == TradingPlatform.BYBIT)
        UiExtensions.applySelectablePill(binding.onbPlatOkx, plat == TradingPlatform.OKX)
        UiExtensions.applySelectablePill(binding.onbPlatBitget, plat == TradingPlatform.BITGET)

        binding.onbCardTestnet.setBackgroundResource(
            if (env == AccountEnv.TESTNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )
        binding.onbCardMainnet.setBackgroundResource(
            if (env == AccountEnv.MAINNET) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark
        )

        binding.onbTvTestnetTitle.text = if (plat.isMt5) "🧪 MT5 Demo ($10,000)" else "🧪 Testnet ($10,000)"
        binding.onbTvMainnetTitle.text = if (plat.isMt5) "🏦 MT5 Live" else "🏦 Mainnet / Live"

        binding.onbTvFormTitle.text = "Bước 3: Kết nối ${plat.shortBadge} (${env.labelFor(plat)})"
        binding.onbLayoutCrypto.visibility = if (plat.isMt5) View.GONE else View.VISIBLE
        binding.onbLayoutMt5.visibility = if (plat.isMt5) View.VISIBLE else View.GONE
        binding.onbGroupPassphrase.visibility = if (!plat.isMt5 && plat.needsPassphrase) View.VISIBLE else View.GONE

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
