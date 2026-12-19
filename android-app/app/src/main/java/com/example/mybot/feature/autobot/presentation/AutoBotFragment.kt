package com.example.mybot.feature.autobot.presentation

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.MtfFilterMode
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentAutobotBinding
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

class AutoBotFragment : Fragment() {

    private var _binding: FragmentAutobotBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AutoBotViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            AutoBotViewModel(
                marketRepository = c.marketRepository,
                portfolioRepository = c.portfolioRepository,
                autoBotRepository = c.autoBotRepository,
                navigationBus = c.navigationBus,
                saveAutoBotConfigUseCase = c.saveAutoBotConfigUseCase,
                toggleAutoBotUseCase = c.toggleAutoBotUseCase,
                logger = c.logger
            )
        }
    }

    private var candidateAdapter: AutoCandidateAdapter? = null
    private var latestState: AutoBotUiState = AutoBotUiState()
    private var initializedFormFromState: Boolean = false
    private var syncedSessionKey: String = ""
    private var lastSyncedConfig: AutoBotConfig? = null
    private var userEditedForm: Boolean = false
    private var isProgrammaticFormUpdate: Boolean = false
    private var selectedBotTimeframe: String = AutoBotConfig.FOLLOW_CHART_TIMEFRAME
    private var selectedMtfFilterMode: MtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN
    private var selectedMinVolume24hUsd: Double = AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD
    private var selectedMinRvol: Double = AutoBotConfig.DEFAULT_MIN_RVOL
    private var selectedEnforceLiquidity: Boolean = true
    private var selectedEnforcePlaybookGuards: Boolean = true
    private var selectedEnforceStreakCooldown: Boolean = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAutobotBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val adapter = AutoCandidateAdapter { cand ->
            viewModel.onEvent(AutoBotUiEvent.InspectCandidate(cand.symbol))
        }
        candidateAdapter = adapter
        binding.rvAutoCandidates.layoutManager = LinearLayoutManager(requireContext())
        binding.rvAutoCandidates.adapter = adapter
        binding.rvAutoCandidates.itemAnimator = null

        setupPresetsAndInputs()
        setupActions()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        latestState = state
                        render(state)
                    }
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is AutoBotUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun hasAnyFormFocus(): Boolean {
        val b = _binding ?: return false
        return b.etAutoMaxPos.hasFocus() ||
            b.etAutoMaxCoins.hasFocus() ||
            b.etAutoAllowedSymbols.hasFocus() ||
            b.etAutoAllocatedCapital.hasFocus() ||
            b.etAutoCapitalPct.hasFocus() ||
            b.etAutoRiskPct.hasFocus() ||
            b.etAutoMinScore.hasFocus() ||
            b.etAutoMinWin.hasFocus() ||
            b.etAutoDailyTargetPct.hasFocus() ||
            b.etAutoDailyMaxLossPct.hasFocus()
    }

    private fun setupPresetsAndInputs() {
        val sizingWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                if (!isProgrammaticFormUpdate) {
                    userEditedForm = true
                    syncPresetHighlightsFromForm()
                }
                updateDualCapPreview()
                syncPosChipHighlights()
                syncCapitalChipHighlights()
            }
        }
        val dirtyOnlyWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                if (!isProgrammaticFormUpdate) userEditedForm = true
            }
        }
        val minScoreWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                if (!isProgrammaticFormUpdate) {
                    userEditedForm = true
                    syncPresetHighlightsFromForm()
                }
                updateFilterThresholdHint()
            }
        }
        val minWinWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                if (!isProgrammaticFormUpdate) {
                    userEditedForm = true
                    val typedWin = s?.toString()?.trim()?.toIntOrNull()
                    if (typedWin != null && typedWin in 30..95) {
                        val impliedMaxScore = floor((typedWin - 42.0) / 0.48).toInt().coerceIn(25, 95)
                        val currentScore = binding.etAutoMinScore.text?.toString()?.trim()?.toIntOrNull()
                        if (currentScore != null && currentScore > impliedMaxScore) {
                            isProgrammaticFormUpdate = true
                            try {
                                binding.etAutoMinScore.setText(impliedMaxScore.toString())
                            } finally {
                                isProgrammaticFormUpdate = false
                            }
                        }
                    }
                    syncPresetHighlightsFromForm()
                }
                updateFilterThresholdHint()
            }
        }
        binding.etAutoMaxPos.addTextChangedListener(sizingWatcher)
        binding.etAutoAllocatedCapital.addTextChangedListener(sizingWatcher)
        binding.etAutoCapitalPct.addTextChangedListener(sizingWatcher)
        binding.etAutoRiskPct.addTextChangedListener(sizingWatcher)
        binding.etAutoMaxCoins.addTextChangedListener(dirtyOnlyWatcher)
        binding.etAutoAllowedSymbols.addTextChangedListener(dirtyOnlyWatcher)
        binding.etAutoDailyTargetPct.addTextChangedListener(dirtyOnlyWatcher)
        binding.etAutoDailyMaxLossPct.addTextChangedListener(dirtyOnlyWatcher)
        binding.etAutoMinScore.addTextChangedListener(minScoreWatcher)
        binding.etAutoMinWin.addTextChangedListener(minWinWatcher)

        binding.btnPresetSafe.setOnClickListener {
            applyPreset(capitalPct = 20.0, riskPct = 1.0, minScore = 62, minWin = 72, presetIndex = 0)
        }
        binding.btnPresetStandard.setOnClickListener {
            applyPreset(capitalPct = 30.0, riskPct = 1.5, minScore = 55, minWin = 68, presetIndex = 1)
        }
        binding.btnPresetAggressive.setOnClickListener {
            applyPreset(capitalPct = 35.0, riskPct = 2.5, minScore = 48, minWin = 65, presetIndex = 2)
        }

        listOf(
            1 to binding.chipPos1,
            2 to binding.chipPos2,
            3 to binding.chipPos3,
            5 to binding.chipPos5
        ).forEach { (n, chip) ->
            chip.setOnClickListener {
                isProgrammaticFormUpdate = true
                try {
                    binding.etAutoMaxPos.setText(n.toString())
                    userEditedForm = true
                } finally {
                    isProgrammaticFormUpdate = false
                }
                updateDualCapPreview()
                syncPosChipHighlights()
            }
        }

        listOf(
            "100" to binding.chipCap100,
            "500" to binding.chipCap500,
            "1000" to binding.chipCap1000,
            "" to binding.chipCapFull
        ).forEach { (presetText, chip) ->
            chip.setOnClickListener {
                isProgrammaticFormUpdate = true
                try {
                    binding.etAutoAllocatedCapital.setText(presetText)
                    if (presetText.isNotEmpty()) {
                        binding.etAutoAllocatedCapital.setSelection(presetText.length)
                    }
                    userEditedForm = true
                } finally {
                    isProgrammaticFormUpdate = false
                }
                updateDualCapPreview()
                syncCapitalChipHighlights()
            }
        }

        listOf(
            AutoBotConfig.FOLLOW_CHART_TIMEFRAME to binding.chipBotTfFollow,
            "1m" to binding.chipBotTf1m,
            "5m" to binding.chipBotTf5m,
            "15m" to binding.chipBotTf15m,
            "30m" to binding.chipBotTf30m,
            "1h" to binding.chipBotTf1h,
            "4h" to binding.chipBotTf4h,
            "1d" to binding.chipBotTf1d
        ).forEach { (tf, chip) ->
            chip.setOnClickListener {
                selectedBotTimeframe = tf
                userEditedForm = true
                syncBotTimeframeUi()
            }
        }

        listOf(
            MtfFilterMode.STRICT_HTF_ALIGN to binding.chipMtfStrict,
            MtfFilterMode.ADVISORY_ONLY to binding.chipMtfAdvisory,
            MtfFilterMode.OFF to binding.chipMtfOff
        ).forEach { (mode, chip) ->
            chip.setOnClickListener {
                selectedMtfFilterMode = mode
                userEditedForm = true
                syncMtfFilterUi()
            }
        }

        listOf(
            10_000_000.0 to binding.chipLiq10m,
            20_000_000.0 to binding.chipLiq20m,
            50_000_000.0 to binding.chipLiq50m,
            100_000_000.0 to binding.chipLiq100m
        ).forEach { (minVol, chip) ->
            chip.setOnClickListener {
                selectedEnforceLiquidity = true
                selectedMinVolume24hUsd = minVol
                if (selectedMinRvol <= 0.0) {
                    selectedMinRvol = AutoBotConfig.DEFAULT_MIN_RVOL
                }
                userEditedForm = true
                syncLiquidityFilterUi()
            }
        }
        binding.chipLiqOff.setOnClickListener {
            selectedEnforceLiquidity = false
            userEditedForm = true
            syncLiquidityFilterUi()
        }
        binding.chipPlaybookGuards.setOnClickListener {
            selectedEnforcePlaybookGuards = !selectedEnforcePlaybookGuards
            userEditedForm = true
            syncDisciplineChipsUi()
        }
        binding.chipStreakCooldown.setOnClickListener {
            selectedEnforceStreakCooldown = !selectedEnforceStreakCooldown
            userEditedForm = true
            syncDisciplineChipsUi()
        }
    }

    private fun applyPreset(
        capitalPct: Double,
        riskPct: Double,
        minScore: Int,
        minWin: Int,
        presetIndex: Int
    ) {
        isProgrammaticFormUpdate = true
        try {
            binding.etAutoCapitalPct.setText(String.format(Locale.US, "%.1f", capitalPct))
            binding.etAutoRiskPct.setText(String.format(Locale.US, "%.1f", riskPct))
            binding.etAutoMinScore.setText(minScore.toString())
            binding.etAutoMinWin.setText(minWin.toString())
            userEditedForm = true
        } finally {
            isProgrammaticFormUpdate = false
        }
        highlightPreset(presetIndex)
        updateDualCapPreview()
        updateFilterThresholdHint()
    }

    private fun resolveMatchingPresetIndex(
        capitalPct: Double,
        riskPct: Double,
        minScore: Int,
        minWin: Int
    ): Int = when {
        abs(capitalPct - 20.0) < 0.05 && abs(riskPct - 1.0) < 0.05 && minScore == 62 && minWin == 72 -> 0
        abs(capitalPct - 30.0) < 0.05 && abs(riskPct - 1.5) < 0.05 && minScore == 55 && minWin == 68 -> 1
        abs(capitalPct - 35.0) < 0.05 && abs(riskPct - 2.5) < 0.05 && minScore == 48 && minWin == 65 -> 2
        else -> -1
    }

    private fun highlightPreset(presetIndex: Int) {
        val b = _binding ?: return
        b.btnPresetSafe.setBackgroundResource(if (presetIndex == 0) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark)
        b.btnPresetStandard.setBackgroundResource(if (presetIndex == 1) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark)
        b.btnPresetAggressive.setBackgroundResource(if (presetIndex == 2) R.drawable.bg_card_selected_gold else R.drawable.bg_card_dark)
    }

    private fun syncPresetHighlightsFromForm() {
        val b = _binding ?: return
        val capPct = UiExtensions.parseDecimalAmount(b.etAutoCapitalPct.text?.toString())
        val riskPct = UiExtensions.parseDecimalAmount(b.etAutoRiskPct.text?.toString())
        val minScore = b.etAutoMinScore.text?.toString()?.trim()?.toIntOrNull()
        val minWin = b.etAutoMinWin.text?.toString()?.trim()?.toIntOrNull()
        val idx = if (capPct != null && riskPct != null && minScore != null && minWin != null) {
            resolveMatchingPresetIndex(capPct, riskPct, minScore, minWin)
        } else {
            -1
        }
        highlightPreset(idx)
    }

    private fun setupActions() {
        binding.btnAutoMasterToggle.setOnClickListener {
            val currentlyOn = latestState.status.enabled
            if (!currentlyOn) {
                val cfg = readConfigFromForm()
                if (latestState.env == AccountEnv.MAINNET) {
                    confirmMainnetEnable {
                        if (!isAdded || _binding == null) return@confirmMainnetEnable
                        userEditedForm = false
                        viewModel.onEvent(AutoBotUiEvent.SaveConfig(cfg, enable = true))
                    }
                } else {
                    userEditedForm = false
                    viewModel.onEvent(AutoBotUiEvent.SaveConfig(cfg, enable = true))
                }
            } else {
                viewModel.onEvent(AutoBotUiEvent.ToggleMaster)
            }
        }

        binding.btnScanAutoNow.setOnClickListener {
            viewModel.onEvent(AutoBotUiEvent.ScanNow)
        }

        binding.btnSaveAutoOnly.setOnClickListener {
            val cfg = readConfigFromForm()
            userEditedForm = false
            viewModel.onEvent(AutoBotUiEvent.SaveConfig(cfg, enable = null))
        }

        binding.btnSaveAndEnableAuto.setOnClickListener {
            val cfg = readConfigFromForm()
            if (latestState.env == AccountEnv.MAINNET && !latestState.status.enabled) {
                confirmMainnetEnable {
                    if (!isAdded || _binding == null) return@confirmMainnetEnable
                    userEditedForm = false
                    viewModel.onEvent(AutoBotUiEvent.SaveConfig(cfg, enable = true))
                }
            } else {
                userEditedForm = false
                viewModel.onEvent(AutoBotUiEvent.SaveConfig(cfg, enable = true))
            }
        }
    }

    private fun confirmMainnetEnable(onConfirm: () -> Unit) {
        UiExtensions.showConfirmDialog(
            context = requireContext(),
            title = "⚠️ Cảnh Báo Bật AUTO BOT Trên TIỀN THẬT",
            message = "Bạn đang ở môi trường ${latestState.env.labelFor(latestState.platform)}.\n\n" +
                "Khi bật Auto Bot, hệ thống sẽ TỰ ĐỘNG mở lệnh thật theo quy tắc Dual-Cap Risk Sizing và tín hiệu 8 Lớp + ICT.\n\n" +
                "Xác nhận bật Auto Bot tự động?",
            positiveText = "Xác Nhận Bật Auto Bot",
            onConfirm = onConfirm
        )
    }

    private fun readConfigFromForm(): AutoBotConfig {
        val maxPos = (binding.etAutoMaxPos.text?.toString()?.trim()?.toIntOrNull() ?: 2).coerceIn(1, 10)
        val maxCoins = (binding.etAutoMaxCoins.text?.toString()?.trim()?.toIntOrNull() ?: 40).coerceIn(5, 60)
        val capPct = (UiExtensions.parseDecimalAmount(binding.etAutoCapitalPct.text?.toString()) ?: 30.0).coerceIn(5.0, 90.0)
        val riskPct = (UiExtensions.parseDecimalAmount(binding.etAutoRiskPct.text?.toString()) ?: 1.5).coerceIn(0.2, 10.0)
        val minScore = (binding.etAutoMinScore.text?.toString()?.trim()?.toIntOrNull() ?: 55).coerceIn(25, 95)
        val minWin = (binding.etAutoMinWin.text?.toString()?.trim()?.toIntOrNull() ?: 68).coerceIn(45, 95)
        val allocatedCap = (UiExtensions.parseDecimalAmount(binding.etAutoAllocatedCapital.text?.toString()) ?: 0.0)
            .coerceIn(0.0, 100_000_000.0)
        val dailyTargetPct = (UiExtensions.parseDecimalAmount(binding.etAutoDailyTargetPct.text?.toString()) ?: 0.0)
            .coerceIn(0.0, 100.0)
        val dailyMaxLossPct = (UiExtensions.parseDecimalAmount(binding.etAutoDailyMaxLossPct.text?.toString()) ?: 0.0)
            .coerceIn(0.0, 50.0)

        val allowed = binding.etAutoAllowedSymbols.text?.toString().orEmpty()
            .split(",", ";", "\n", " ")
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()

        return AutoBotConfig(
            maxPositions = maxPos,
            maxCoins = maxCoins,
            allowedSymbols = allowed,
            capitalPerTradePct = capPct,
            riskPerTradePct = riskPct,
            minConfluenceScore = minScore,
            minWinProbability = minWin,
            allocatedCapitalUsd = allocatedCap,
            tradingTimeframe = AutoBotConfig.normalizeTradingTimeframe(selectedBotTimeframe),
            mtfFilterMode = selectedMtfFilterMode,
            minVolume24hUsd = selectedMinVolume24hUsd.coerceIn(0.0, 10_000_000_000.0),
            minRvol = selectedMinRvol.coerceIn(0.0, 10.0),
            enforceLiquidityFilter = selectedEnforceLiquidity,
            enforcePlaybookGuards = selectedEnforcePlaybookGuards,
            enforceStreakCooldown = selectedEnforceStreakCooldown,
            dailyProfitTargetPct = dailyTargetPct,
            dailyMaxLossPct = dailyMaxLossPct
        )
    }

    private fun render(state: AutoBotUiState) {
        val status = state.status
        val ctx = requireContext()

        val sessionKey = "${state.platform.id}_${state.env.id}"
        val sessionChanged = syncedSessionKey.isNotEmpty() && syncedSessionKey != sessionKey
        val configChangedExternally = lastSyncedConfig != status.config
        if ((!initializedFormFromState || sessionChanged || (configChangedExternally && !userEditedForm)) &&
            !hasAnyFormFocus() &&
            (!userEditedForm || sessionChanged)
        ) {
            initializedFormFromState = true
            syncedSessionKey = sessionKey
            lastSyncedConfig = status.config
            userEditedForm = false
            val cfg = status.config
            isProgrammaticFormUpdate = true
            try {
                binding.etAutoMaxPos.setText(cfg.maxPositions.toString())
                binding.etAutoMaxCoins.setText(cfg.maxCoins.toString())
                binding.etAutoAllowedSymbols.setText(cfg.allowedSymbols.joinToString(", "))
                binding.etAutoAllocatedCapital.setText(
                    if (cfg.allocatedCapitalUsd > 0.0) formatCleanAmount(cfg.allocatedCapitalUsd) else ""
                )
                binding.etAutoCapitalPct.setText(String.format(Locale.US, "%.1f", cfg.capitalPerTradePct))
                binding.etAutoRiskPct.setText(String.format(Locale.US, "%.1f", cfg.riskPerTradePct))
                binding.etAutoMinScore.setText(cfg.minConfluenceScore.toString())
                binding.etAutoMinWin.setText(cfg.minWinProbability.toString())
                selectedBotTimeframe = AutoBotConfig.normalizeTradingTimeframe(cfg.tradingTimeframe)
                selectedMtfFilterMode = cfg.mtfFilterMode
                selectedMinVolume24hUsd = cfg.minVolume24hUsd.takeIf { it.isFinite() && it >= 0.0 }
                    ?: AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD
                selectedMinRvol = cfg.minRvol.takeIf { it.isFinite() && it >= 0.0 }
                    ?: AutoBotConfig.DEFAULT_MIN_RVOL
                selectedEnforceLiquidity = cfg.enforceLiquidityFilter
                selectedEnforcePlaybookGuards = cfg.enforcePlaybookGuards
                selectedEnforceStreakCooldown = cfg.enforceStreakCooldown
                binding.etAutoDailyTargetPct.setText(
                    if (cfg.dailyProfitTargetPct > 0.0) formatCleanAmount(cfg.dailyProfitTargetPct) else ""
                )
                binding.etAutoDailyMaxLossPct.setText(
                    if (cfg.dailyMaxLossPct > 0.0) formatCleanAmount(cfg.dailyMaxLossPct) else ""
                )
            } finally {
                isProgrammaticFormUpdate = false
            }
            highlightPreset(
                resolveMatchingPresetIndex(
                    capitalPct = cfg.capitalPerTradePct,
                    riskPct = cfg.riskPerTradePct,
                    minScore = cfg.minConfluenceScore,
                    minWin = cfg.minWinProbability
                )
            )
        }

        val allowedHint = if (state.platform.isMt5) "VD: XAU/USD, EUR/USD, US30" else "VD: BTC, ETH, SOL"
        if (binding.etAutoAllowedSymbols.hint?.toString() != allowedHint) {
            binding.etAutoAllowedSymbols.hint = allowedHint
        }

        if (status.enabled) {
            binding.tvAutoStatusBadge.text = "AUTO BOT: BẬT (${status.openPositionsCount}/${status.config.maxPositions})"
            binding.tvAutoStatusBadge.setBackgroundResource(R.drawable.bg_pill_bull)
            binding.tvAutoStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            binding.btnAutoMasterToggle.text = "⏹ TẮT AUTO BOT (VỀ ĐÁNH TAY)"
            binding.btnAutoMasterToggle.backgroundTintList = ContextCompat.getColorStateList(ctx, R.color.bear_red)
            binding.btnAutoMasterToggle.setTextColor(ContextCompat.getColor(ctx, R.color.white))
        } else {
            binding.tvAutoStatusBadge.text = "CHẾ ĐỘ: ĐÁNH TAY"
            binding.tvAutoStatusBadge.setBackgroundResource(R.drawable.bg_pill_muted)
            binding.tvAutoStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            binding.btnAutoMasterToggle.text = "⚡ BẬT AUTO BOT TỰ ĐỘNG"
            binding.btnAutoMasterToggle.backgroundTintList = ContextCompat.getColorStateList(ctx, R.color.binance_gold)
            binding.btnAutoMasterToggle.setTextColor(ContextCompat.getColor(ctx, R.color.text_on_gold))
        }

        binding.progressAutoScan.visibility = if (state.isScanning) View.VISIBLE else View.GONE
        binding.btnScanAutoNow.isEnabled = !state.isScanning
        binding.btnScanAutoNow.text = if (state.isScanning) "⏳ Đang quét thị trường..." else "🔍 Quét & Đánh Giá Ngay"

        binding.tvAutoLastRun.text = "Quét lúc: ${status.lastRunAt}"
        val decisionText = status.lastDecision
        val decisionTrimmed = decisionText.trimStart()
        binding.tvAutoDecision.text = decisionText
        val decisionColorRes = when {
            decisionTrimmed.startsWith("❌") -> R.color.bear_red
            decisionTrimmed.startsWith("✅") -> R.color.bull_green
            decisionTrimmed.startsWith("🔍") || state.isScanning -> R.color.binance_gold
            else -> R.color.text_primary
        }
        binding.tvAutoDecision.setTextColor(ContextCompat.getColor(ctx, decisionColorRes))

        updateDualCapPreview()
        syncPosChipHighlights()
        syncCapitalChipHighlights()
        syncBotTimeframeUi()
        syncMtfFilterUi()
        syncLiquidityFilterUi()
        syncDisciplineChipsUi()
        renderDisciplineSummary(state)
        updateFilterThresholdHint()

        val cands = if (status.topCandidates.size <= 8) status.topCandidates else status.topCandidates.take(8)
        candidateAdapter?.submitList(cands)
        binding.tvCandidatesEmpty.visibility = if (cands.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateFilterThresholdHint() {
        val b = _binding ?: return
        val ctx = context ?: return
        val score = (b.etAutoMinScore.text?.toString()?.trim()?.toIntOrNull() ?: 55).coerceIn(25, 95)
        val minWin = (b.etAutoMinWin.text?.toString()?.trim()?.toIntOrNull() ?: 68).coerceIn(45, 95)
        val winFromScore = round((42.0 + score * 0.48).coerceIn(45.0, 89.0)).toInt()
        if (winFromScore > minWin) {
            val maxAlignedScore = floor((minWin - 42.0) / 0.48).toInt().coerceAtLeast(25)
            b.tvFilterThresholdHint.text =
                "⚠️ Điểm ≥ $score tương đương Win ≥ $winFromScore% (cao hơn ngưỡng Win $minWin% — giảm Điểm xuống ≤ $maxAlignedScore nếu muốn lọc theo $minWin%)."
            b.tvFilterThresholdHint.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            b.tvFilterThresholdHint.text =
                "ℹ️ Chuẩn lọc hiện tại: Điểm ≥ $score • Win ≥ $minWin% • Chế độ: ${latestState.marketMode.id}"
            b.tvFilterThresholdHint.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
    }

    private fun updateDualCapPreview() {
        val b = _binding ?: return
        val ctx = context ?: return
        val acc = latestState.account
        val safeTotal = acc.totalEquity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val safeBal = acc.walletBalance.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val walletEquity = maxOf(safeTotal, safeBal)
        val quote = acc.quoteCurrency
        val maxPos = (b.etAutoMaxPos.text?.toString()?.trim()?.toIntOrNull() ?: 2).coerceIn(1, 10)
        val capPct = (UiExtensions.parseDecimalAmount(b.etAutoCapitalPct.text?.toString()) ?: 30.0).coerceIn(1.0, 100.0)
        val riskPct = (UiExtensions.parseDecimalAmount(b.etAutoRiskPct.text?.toString()) ?: 1.5).coerceIn(0.1, 25.0)
        val rawAlloc = (UiExtensions.parseDecimalAmount(b.etAutoAllocatedCapital.text?.toString()) ?: 0.0)
            .coerceIn(0.0, 100_000_000.0)

        val isCapped = rawAlloc > 0.0
        val effectiveCapital = if (isCapped) minOf(rawAlloc, walletEquity) else walletEquity

        if (!isCapped) {
            b.tvAutoWalletCapRatio.text = "Toàn bộ ví (${PriceFormatter.formatUsdt(walletEquity)} $quote)"
            b.tvAutoWalletCapRatio.setBackgroundResource(R.drawable.bg_pill_info)
            b.tvAutoWalletCapRatio.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
        } else if (walletEquity <= 1e-6) {
            b.tvAutoWalletCapRatio.text =
                "Vốn cấp: ${PriceFormatter.formatUsdt(rawAlloc)} $quote (Chờ đồng bộ ví)"
            b.tvAutoWalletCapRatio.setBackgroundResource(R.drawable.bg_pill_gold)
            b.tvAutoWalletCapRatio.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else if (rawAlloc > walletEquity + 0.009) {
            b.tvAutoWalletCapRatio.text =
                "Giới hạn theo ví thực: ${PriceFormatter.formatUsdt(walletEquity)} $quote"
            b.tvAutoWalletCapRatio.setBackgroundResource(R.drawable.bg_pill_gold)
            b.tvAutoWalletCapRatio.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            b.tvAutoWalletCapRatio.text =
                "Đang cấp: ${PriceFormatter.formatUsdt(effectiveCapital)} / ${PriceFormatter.formatUsdt(walletEquity)} $quote"
            b.tvAutoWalletCapRatio.setBackgroundResource(R.drawable.bg_pill_gold)
            b.tvAutoWalletCapRatio.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        }

        val marginPerTrade = effectiveCapital * (capPct / 100.0)
        val lossPerTrade = effectiveCapital * (riskPct / 100.0)
        val totalLoss = lossPerTrade * maxPos
        val totalRiskPct = riskPct * maxPos

        b.tvDualCapMarginPerTrade.text = "${PriceFormatter.formatUsdt(marginPerTrade)} $quote"
        b.tvDualCapLossPerTrade.text = "-${PriceFormatter.formatUsdt(lossPerTrade)} $quote"

        if (isCapped && walletEquity > 1e-6) {
            val walletRiskPct = ((totalLoss / walletEquity) * 100.0).takeIf { it.isFinite() } ?: 0.0
            b.tvDualCapTotalPortfolio.text = String.format(
                Locale.US,
                "Vốn tính toán: %s / %s %s • Tổng rủi ro tối đa (%d vị thế): -%s %s (%.1f%% Vốn cấp | %.2f%% Ví)",
                PriceFormatter.formatUsdt(effectiveCapital),
                PriceFormatter.formatUsdt(walletEquity),
                quote,
                maxPos,
                PriceFormatter.formatUsdt(totalLoss),
                quote,
                totalRiskPct,
                walletRiskPct
            )
        } else {
            b.tvDualCapTotalPortfolio.text = String.format(
                Locale.US,
                "Tổng rủi ro tối đa (%d vị thế): -%s %s (%.1f%% Equity)",
                maxPos,
                PriceFormatter.formatUsdt(totalLoss),
                quote,
                totalRiskPct
            )
        }
    }

    private fun syncPosChipHighlights() {
        val b = _binding ?: return
        val v = b.etAutoMaxPos.text?.toString()?.toIntOrNull()
        UiExtensions.applySelectablePill(b.chipPos1, v == 1)
        UiExtensions.applySelectablePill(b.chipPos2, v == 2)
        UiExtensions.applySelectablePill(b.chipPos3, v == 3)
        UiExtensions.applySelectablePill(b.chipPos5, v == 5)
    }

    private fun syncCapitalChipHighlights() {
        val b = _binding ?: return
        val raw = b.etAutoAllocatedCapital.text?.toString()?.trim()
        val v = UiExtensions.parseDecimalAmount(raw) ?: 0.0
        val isFull = raw.isNullOrEmpty() || v <= 0.0
        UiExtensions.applySelectablePill(b.chipCap100, !isFull && abs(v - 100.0) < 0.01)
        UiExtensions.applySelectablePill(b.chipCap500, !isFull && abs(v - 500.0) < 0.01)
        UiExtensions.applySelectablePill(b.chipCap1000, !isFull && abs(v - 1000.0) < 0.01)
        UiExtensions.applySelectablePill(b.chipCapFull, isFull)
    }

    private fun syncBotTimeframeUi() {
        val b = _binding ?: return
        val tf = AutoBotConfig.normalizeTradingTimeframe(selectedBotTimeframe)
        UiExtensions.applySelectablePill(b.chipBotTfFollow, tf == AutoBotConfig.FOLLOW_CHART_TIMEFRAME)
        UiExtensions.applySelectablePill(b.chipBotTf1m, tf == "1m")
        UiExtensions.applySelectablePill(b.chipBotTf5m, tf == "5m")
        UiExtensions.applySelectablePill(b.chipBotTf15m, tf == "15m")
        UiExtensions.applySelectablePill(b.chipBotTf30m, tf == "30m")
        UiExtensions.applySelectablePill(b.chipBotTf1h, tf == "1h")
        UiExtensions.applySelectablePill(b.chipBotTf4h, tf == "4h")
        UiExtensions.applySelectablePill(b.chipBotTf1d, tf == "1d")

        val chartTf = context?.appContainer?.marketRepository?.session?.value?.timeframe
            ?.uppercase(Locale.US)?.ifBlank { "4H" } ?: "4H"
        b.tvAutoBotTfHint.text = when (tf) {
            AutoBotConfig.FOLLOW_CHART_TIMEFRAME ->
                "🔄 Đánh theo khung Chart hiện tại ($chartTf) • Tự ghép khung lớn HTF & Cooldown tương ứng"
            "1m" -> "⚡ Chế độ Scalp siêu nhanh 1m • HTF lọc xu hướng: 15M + 1H • Cooldown 2 phút"
            "3m" -> "⚡ Chế độ Scalp nhanh 3m • HTF lọc xu hướng: 15M + 1H • Cooldown 2 phút"
            "5m" -> "⚡ Chế độ Scalp 5m • HTF lọc xu hướng: 1H + 4H • Cooldown 2 phút"
            "15m" -> "🎯 Chế độ Intraday 15m • HTF lọc xu hướng: 1H + 4H • Cooldown 5 phút"
            "30m" -> "🎯 Chế độ Intraday 30m • HTF lọc xu hướng: 1H + 4H • Cooldown 5 phút"
            "1h" -> "📈 Chế độ Swing ngắn 1h • HTF lọc xu hướng: 4H + 1D • Cooldown 5 phút"
            "4h" -> "🌊 Chế độ Swing chuẩn 4h • HTF lọc xu hướng: 1D • Cooldown 5 phút"
            "1d" -> "🏛️ Chế độ Position 1d • HTF lọc xu hướng: 1W • Cooldown 5 phút"
            else -> "🔄 Khung thời gian Bot: ${tf.uppercase(Locale.US)}"
        }
    }

    private fun syncMtfFilterUi() {
        val b = _binding ?: return
        UiExtensions.applySelectablePill(b.chipMtfStrict, selectedMtfFilterMode == MtfFilterMode.STRICT_HTF_ALIGN)
        UiExtensions.applySelectablePill(b.chipMtfAdvisory, selectedMtfFilterMode == MtfFilterMode.ADVISORY_ONLY)
        UiExtensions.applySelectablePill(b.chipMtfOff, selectedMtfFilterMode == MtfFilterMode.OFF)
    }

    private fun syncLiquidityFilterUi() {
        val b = _binding ?: return
        val ctx = context ?: return
        val on = selectedEnforceLiquidity
        val vol = selectedMinVolume24hUsd
        UiExtensions.applySelectablePill(b.chipLiq10m, on && abs(vol - 10_000_000.0) < 1_000.0)
        UiExtensions.applySelectablePill(b.chipLiq20m, on && abs(vol - 20_000_000.0) < 1_000.0)
        UiExtensions.applySelectablePill(b.chipLiq50m, on && abs(vol - 50_000_000.0) < 1_000.0)
        UiExtensions.applySelectablePill(b.chipLiq100m, on && abs(vol - 100_000_000.0) < 1_000.0)
        UiExtensions.applySelectablePill(b.chipLiqOff, !on)

        if (on) {
            val volLabel = PriceFormatter.formatCompactUsd(vol)
            val rvolStr = String.format(Locale.US, "%.2fx", selectedMinRvol.coerceAtLeast(0.0))
            val mt5Note = if (latestState.platform.isMt5) " (MT5 Forex/Vàng tự áp dụng bộ lọc riêng)" else ""
            b.tvAutoLiqHint.text =
                "🛡️ Ưu tiên coin thanh khoản cao • Tự loại coin Volume 24h < $$volLabel & RVOL < $rvolStr$mt5Note"
            b.tvAutoLiqHint.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        } else {
            b.tvAutoLiqHint.text =
                "⚠️ Đã TẮT lọc thanh khoản — Bot có thể quét cả coin thanh khoản mỏng / dễ trượt giá."
            b.tvAutoLiqHint.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        }
    }

    private fun syncDisciplineChipsUi() {
        val b = _binding ?: return
        UiExtensions.applySelectablePill(b.chipPlaybookGuards, selectedEnforcePlaybookGuards)
        UiExtensions.applySelectablePill(b.chipStreakCooldown, selectedEnforceStreakCooldown)
    }

    private fun renderDisciplineSummary(state: AutoBotUiState) {
        val b = _binding ?: return
        val ctx = context ?: return
        val d = state.discipline
        val quote = state.account.quoteCurrency.ifBlank { "USDT" }
        val dayStr = PriceFormatter.formatUsdt(d.todayPnlUsd, signed = true)
        val wkStr = PriceFormatter.formatUsdt(d.weekPnlUsd, signed = true)
        val moStr = PriceFormatter.formatUsdt(d.monthPnlUsd, signed = true)
        val statusPart = when {
            d.isPaused -> d.pauseReasonVi
            d.consecutiveLosses >= 2 -> "⚠️ Chuỗi thua: ${d.consecutiveLosses} lệnh"
            d.consecutiveWins >= 2 -> "🔥 Chuỗi thắng: ${d.consecutiveWins} lệnh"
            else -> "Chuỗi: Ổn định"
        }
        b.tvAutoDisciplineSummary.text =
            "📅 Ngày: $dayStr • Tuần: $wkStr • Tháng: $moStr $quote | $statusPart"
        val colorRes = when {
            d.isPaused && d.todayPnlUsd < 0.0 -> R.color.bear_red
            d.isPaused -> R.color.binance_gold
            d.todayPnlUsd > 0.0 -> R.color.bull_green
            else -> R.color.text_secondary
        }
        b.tvAutoDisciplineSummary.setTextColor(ContextCompat.getColor(ctx, colorRes))
    }

    private fun formatCleanAmount(value: Double): String {
        if (!value.isFinite() || value <= 0.0) return ""
        val asLong = value.toLong()
        return if (abs(value - asLong.toDouble()) < 0.0001) {
            asLong.toString()
        } else {
            String.format(Locale.US, "%.2f", value)
        }
    }

    override fun onDestroyView() {
        binding.rvAutoCandidates.adapter = null
        candidateAdapter = null
        latestState = AutoBotUiState()
        initializedFormFromState = false
        syncedSessionKey = ""
        lastSyncedConfig = null
        userEditedForm = false
        selectedBotTimeframe = AutoBotConfig.FOLLOW_CHART_TIMEFRAME
        selectedMtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN
        selectedMinVolume24hUsd = AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD
        selectedMinRvol = AutoBotConfig.DEFAULT_MIN_RVOL
        selectedEnforceLiquidity = true
        selectedEnforcePlaybookGuards = true
        selectedEnforceStreakCooldown = true
        _binding = null
        super.onDestroyView()
    }
}
