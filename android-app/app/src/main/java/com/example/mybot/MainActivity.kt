package com.example.mybot

import android.Manifest
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.AnimRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.get
import androidx.core.view.size
import androidx.core.widget.ImageViewCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AutoBotStatus
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureSlot
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.PendingBreakevenRequest
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.service.BotGuardianService
import com.example.mybot.core.ui.TabSwipeGestureHelper
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.ActivityMainBinding
import com.example.mybot.databinding.ItemBottomNavTabBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Memory-Optimized, Decoupled Binance-Pro Application Shell.
 *
 * Architectural guarantees:
 * - ZERO imports from `com.example.mybot.feature.*` (Open/Closed via [com.example.mybot.core.contracts.FeatureRegistry]).
 * - Single-active-Fragment `replace()` transactions so only 1 screen's View hierarchy lives in RAM (40–60% RAM savings).
 * - Zero-overlap custom Binance-Pro Bottom Bar dynamically populated from `featureRegistry.bottomTabEntries()`.
 * - First-launch one-time Onboarding gate via `featureRegistry.shouldShowOnboarding()`.
 * - Direct Top Bar `⚙️` Settings icon + reactive [AppNavigationBus] routing.
 */
class MainActivity : AppCompatActivity() {

    private data class ShellChromeState(
        val session: TradingSessionState,
        val live: LivePriceState,
        val autoStatus: AutoBotStatus,
        val account: AccountSummary,
        val openPositionsCount: Int,
        val backgroundPositionsCount: Int
    )

    private lateinit var binding: ActivityMainBinding
    private val container get() = appContainer
    private val exceptionHandler by lazy {
        createSafeExceptionHandler(container.logger, "SHELL", "MAIN")
    }

    private var activeTabId: String = DEFAULT_TAB_ID
    private var activeDrawerFeatureId: String? = null
    private var isShowingOnboarding: Boolean = false
    private var notificationPermissionRequested: Boolean = false
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        if (!isShowingOnboarding && !isDestroyed) {
            BotGuardianService.syncWithContainer(this)
        }
    }
    private var swipeTransitionGen: Int = 0
    private var pendingSwipeTargetId: String? = null
    private var cachedBottomTabs: List<FeatureEntry> = emptyList()
    private val swipeEaseOutInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private val tabSwipeHelper = TabSwipeGestureHelper()
    private val swipeExcludedViews: List<View> by lazy {
        listOf(binding.topBar, binding.secondaryBar, binding.bottomBarContainer)
    }
    private val canNavigateSwipeCallback: () -> Boolean = ::canSwipeBetweenBottomTabs
    private val canMoveSwipeDirectionCallback: (Float) -> Boolean = ::canMoveSwipeDirection
    private val onSwipeDragOffsetCallback: (Float, Float) -> Unit = ::onSwipeDragOffset
    private val onSwipeDragResetCallback: () -> Unit = ::onSwipeDragReset
    private val onSwipeDirectionCallback: (Float) -> Boolean = ::handleHorizontalTabSwipe
    private val superDispatchTouchCallback: (MotionEvent) -> Boolean = ::dispatchToSuper

    private val bottomTabViews = LinkedHashMap<String, ItemBottomNavTabBinding>()
    private var tvDrawerEquity: TextView? = null
    private var tvDrawerEnvBadge: TextView? = null
    private var tvDrawerPnl: TextView? = null
    private var breakevenConfirmDialog: AlertDialog? = null
    private var breakevenDialogPositionId: String? = null
    private var breakevenCountdownJob: Job? = null
    private var platformSwitcherDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        setupTopBar()
        setupDrawerHeaderAndClicks()
        setupBackNavigation()
        rebuildDynamicNavigationChrome()

        if (savedInstanceState != null) {
            activeTabId = savedInstanceState.getString(KEY_ACTIVE_TAB, DEFAULT_TAB_ID)
            activeDrawerFeatureId = savedInstanceState.getString(KEY_ACTIVE_DRAWER)
            notificationPermissionRequested = savedInstanceState.getBoolean(KEY_NOTIF_PERM_REQUESTED, false)
        }

        if (container.featureRegistry.shouldShowOnboarding()) {
            enterOnboardingMode(restoreIfExists = savedInstanceState != null)
        } else {
            exitOnboardingModeAndRestore(restoreIfExists = savedInstanceState != null)
        }

        observeShellStreams()
    }

    override fun onStart() {
        super.onStart()
        container.isUiInForeground = true
        BotGuardianService.cancelRecoveryAlertNotification(this)
        if (!isShowingOnboarding) {
            container.marketRepository.startRealtimeLoops()
            maybeRequestNotificationPermissionForGuardian()
            BotGuardianService.syncWithContainer(this)
        }
    }

    override fun onStop() {
        super.onStop()
        container.isUiInForeground = false
        dismissBreakevenConfirmDialog()
        dismissPlatformSwitcherDialog()
        if (::binding.isInitialized) {
            cancelAndResetSwipeContainer()
        }
        if (!isShowingOnboarding && container.shouldKeepGuardianAlive()) {
            // Keep WebSocket, SL/TP, Auto-BE & Structure Trailing SL running 24/7 via Foreground Service!
            BotGuardianService.syncWithContainer(this)
        } else {
            BotGuardianService.stop(this)
            container.marketRepository.stopRealtimeLoops()
        }
    }

    override fun onDestroy() {
        dismissBreakevenConfirmDialog()
        dismissPlatformSwitcherDialog()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_ACTIVE_TAB, activeTabId)
        outState.putString(KEY_ACTIVE_DRAWER, activeDrawerFeatureId)
        outState.putBoolean(KEY_NOTIF_PERM_REQUESTED, notificationPermissionRequested)
    }

    private fun maybeRequestNotificationPermissionForGuardian() {
        if (notificationPermissionRequested) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val needsPermission = container.tradeNotificationController.preferences.value.masterEnabled ||
            container.shouldKeepGuardianAlive()
        if (!needsPermission) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        notificationPermissionRequested = true
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!::binding.isInitialized) {
            return super.dispatchTouchEvent(ev)
        }
        return tabSwipeHelper.onDispatchTouchEvent(
            rootView = binding.fragmentContainer,
            ev = ev,
            excludedViews = swipeExcludedViews,
            canNavigateNow = canNavigateSwipeCallback,
            canMoveInDirection = canMoveSwipeDirectionCallback,
            onDragOffset = onSwipeDragOffsetCallback,
            onDragCancelledOrSettled = onSwipeDragResetCallback,
            onSwipeDirection = onSwipeDirectionCallback,
            superDispatch = superDispatchTouchCallback
        )
    }

    private fun dispatchToSuper(ev: MotionEvent): Boolean = super.dispatchTouchEvent(ev)

    private fun activeBottomTabs(): List<FeatureEntry> =
        cachedBottomTabs.ifEmpty { container.featureRegistry.bottomTabEntries() }

    private fun cancelAndResetSwipeContainer() {
        pendingSwipeTargetId = null
        swipeTransitionGen++
        binding.fragmentContainer.animate().withEndAction(null).cancel()
        binding.fragmentContainer.translationX = 0f
        binding.fragmentContainer.alpha = 1f
    }

    private fun canMoveSwipeDirection(deltaX: Float): Boolean {
        val tabs = activeBottomTabs()
        val tabCount = tabs.size
        if (tabCount <= 1) return false
        val currentTabId = pendingSwipeTargetId ?: activeTabId
        var currentIndex = -1
        for (i in 0 until tabCount) {
            if (tabs[i].id == currentTabId) {
                currentIndex = i
                break
            }
        }
        return TabSwipeGestureHelper.computeTargetTabIndex(currentIndex, tabCount, deltaX) != null
    }

    private fun onSwipeDragOffset(translationX: Float, alpha: Float) {
        val pending = pendingSwipeTargetId
        if (pending != null) {
            pendingSwipeTargetId = null
            openBottomTabById(
                featureId = pending,
                forceReplace = false,
                resetContainerTransform = true
            )
        }
        swipeTransitionGen++
        binding.fragmentContainer.animate().withEndAction(null).cancel()
        binding.fragmentContainer.translationX = translationX
        binding.fragmentContainer.alpha = alpha
    }

    private fun onSwipeDragReset() {
        pendingSwipeTargetId = null
        swipeTransitionGen++
        binding.fragmentContainer.animate().withEndAction(null).cancel()
        binding.fragmentContainer.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(SWIPE_SPRING_BACK_DURATION_MS)
            .setInterpolator(swipeEaseOutInterpolator)
            .withEndAction(null)
            .start()
    }

    private fun canSwipeBetweenBottomTabs(): Boolean {
        if (isFinishing || isDestroyed || isShowingOnboarding) return false
        if (breakevenConfirmDialog?.isShowing == true) return false
        if (platformSwitcherDialog?.isShowing == true) return false
        if (activeDrawerFeatureId != null) return false
        if (binding.drawerLayout.isDrawerOpen(GravityCompat.START) ||
            binding.drawerLayout.isDrawerVisible(GravityCompat.START)
        ) {
            return false
        }
        val frags = supportFragmentManager.fragments
        for (i in 0 until frags.size) {
            val f = frags[i]
            if (f is DialogFragment && f.isVisible) return false
            if (f.isAdded) {
                val children = f.childFragmentManager.fragments
                for (j in 0 until children.size) {
                    val child = children[j]
                    if (child is DialogFragment && child.isVisible) return false
                }
            }
        }
        return activeBottomTabs().size > 1
    }

    private fun handleHorizontalTabSwipe(deltaX: Float): Boolean {
        if (!canSwipeBetweenBottomTabs()) return false
        val tabs = activeBottomTabs()
        val currentTabId = pendingSwipeTargetId ?: activeTabId
        var currentIndex = -1
        for (i in 0 until tabs.size) {
            if (tabs[i].id == currentTabId) {
                currentIndex = i
                break
            }
        }
        val targetIndex = TabSwipeGestureHelper.computeTargetTabIndex(
            currentIndex = currentIndex,
            tabCount = tabs.size,
            deltaX = deltaX
        ) ?: return false

        val targetEntry = tabs.getOrNull(targetIndex) ?: return false
        val pending = pendingSwipeTargetId
        if (pending != null) {
            pendingSwipeTargetId = null
            openBottomTabById(
                featureId = pending,
                forceReplace = false,
                resetContainerTransform = true
            )
        }

        val width = binding.fragmentContainer.width.takeIf { it > 0 }?.toFloat()
            ?: resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
        val dirSign = if (deltaX > 0f) 1f else -1f
        val exitTargetX = if (dirSign > 0f) {
            maxOf(binding.fragmentContainer.translationX + width * 0.04f, width * 0.24f)
        } else {
            minOf(binding.fragmentContainer.translationX - width * 0.04f, -width * 0.24f)
        }

        pendingSwipeTargetId = targetEntry.id
        val gen = ++swipeTransitionGen
        binding.fragmentContainer.animate().withEndAction(null).cancel()
        binding.fragmentContainer.animate()
            .translationX(exitTargetX)
            .alpha(0f)
            .setDuration(SWIPE_EXIT_DURATION_MS)
            .setInterpolator(swipeEaseOutInterpolator)
            .withEndAction {
                if (gen != swipeTransitionGen) {
                    return@withEndAction
                }
                if (!canSwipeBetweenBottomTabs()) {
                    cancelAndResetSwipeContainer()
                    return@withEndAction
                }
                pendingSwipeTargetId = null
                openBottomTabById(
                    featureId = targetEntry.id,
                    forceReplace = false,
                    resetContainerTransform = false
                )
                binding.fragmentContainer.post {
                    if (gen != swipeTransitionGen) {
                        return@post
                    }
                    if (!canSwipeBetweenBottomTabs()) {
                        cancelAndResetSwipeContainer()
                        return@post
                    }
                    binding.fragmentContainer.animate().withEndAction(null).cancel()
                    binding.fragmentContainer.translationX = -dirSign * (width * 0.22f)
                    binding.fragmentContainer.alpha = 0.25f
                    binding.fragmentContainer.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(SWIPE_ENTER_DURATION_MS)
                        .setInterpolator(swipeEaseOutInterpolator)
                        .withEndAction(null)
                        .start()
                }
            }
            .start()
        return true
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupTopBar() {
        binding.btnMenuDrawer.setOnClickListener {
            cancelAndResetSwipeContainer()
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.btnPlatformEnvPill.setOnClickListener {
            showPlatformSwitcherDialog()
        }
        binding.tvTopAutoBadge.setOnClickListener {
            openBottomTabById(ID_AUTOBOT)
        }
        binding.btnTopSettings.setOnClickListener {
            openDrawerFeatureById(ID_SETTINGS)
        }
        binding.btnSecondaryBack.setOnClickListener {
            closeDrawerFeature()
        }
    }

    private fun setupDrawerHeaderAndClicks() {
        val header = binding.navigationView.getHeaderView(0)
        tvDrawerEquity = header.findViewById(R.id.tvDrawerEquity)
        tvDrawerEnvBadge = header.findViewById(R.id.tvDrawerEnvBadge)
        tvDrawerPnl = header.findViewById(R.id.tvDrawerPnl)

        binding.navigationView.setNavigationItemSelectedListener { item ->
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            val platform = when (item.itemId) {
                R.id.drawer_platform_binance -> TradingPlatform.BINANCE
                R.id.drawer_platform_exness -> TradingPlatform.EXNESS
                R.id.drawer_platform_mt5 -> TradingPlatform.MT5
                else -> null
            }
            if (platform != null) {
                switchPlatform(platform)
                return@setNavigationItemSelectedListener true
            }

            val entry = container.featureRegistry.findByMenuId(item.itemId)
            if (entry != null) {
                openFeatureEntry(entry)
                return@setNavigationItemSelectedListener true
            }
            false
        }
    }

    private fun showPlatformSwitcherDialog() {
        if (isFinishing || isDestroyed || isShowingOnboarding) return
        dismissPlatformSwitcherDialog()

        val platforms = listOf(
            TradingPlatform.BINANCE,
            TradingPlatform.EXNESS,
            TradingPlatform.MT5
        )
        val labels = arrayOf(
            "🟡 Binance (Spot & Futures)",
            "⚡ Exness (Direct Trading API)",
            "📈 MetaTrader 5 (PC/VPS Bridge)"
        )
        val currentPlatform = container.marketRepository.session.value.platform
        val checkedIdx = platforms.indexOf(currentPlatform).coerceAtLeast(0)

        val dialog = MaterialAlertDialogBuilder(this, R.style.QuantAlertDialog)
            .setTitle("Chuyển Nhanh Sàn Giao Dịch")
            .setSingleChoiceItems(labels, checkedIdx) { dlg, which ->
                dlg.dismiss()
                val chosen = platforms.getOrNull(which) ?: return@setSingleChoiceItems
                if (chosen != container.marketRepository.session.value.platform) {
                    switchPlatform(chosen)
                }
            }
            .setPositiveButton("⚙️ Cài Đặt API / Demo↔Live") { dlg, _ ->
                dlg.dismiss()
                openDrawerFeatureById(ID_SETTINGS)
            }
            .setNegativeButton("Đóng", null)
            .create()
        dialog.setOnDismissListener {
            if (platformSwitcherDialog === dialog) {
                platformSwitcherDialog = null
            }
        }
        platformSwitcherDialog = dialog
        dialog.show()
    }

    private fun dismissPlatformSwitcherDialog() {
        val dlg = platformSwitcherDialog
        platformSwitcherDialog = null
        if (dlg != null && dlg.isShowing) {
            dlg.dismiss()
        }
    }

    private fun switchPlatform(platform: TradingPlatform) {
        lifecycleScope.launch(exceptionHandler) {
            when (val res = container.marketRepository.switchPlatform(platform)) {
                is AppResult.Success -> {
                    UiExtensions.showQuantSnackbar(
                        binding.fragmentContainer,
                        res.data,
                        isError = false,
                        anchorView = binding.bottomBarContainer
                    )
                }
                is AppResult.Failure -> {
                    UiExtensions.showQuantSnackbar(
                        binding.fragmentContainer,
                        res.error.userMessage,
                        isError = true,
                        anchorView = binding.bottomBarContainer
                    )
                }
            }
        }
    }

    private fun rebuildDynamicNavigationChrome() {
        cancelAndResetSwipeContainer()

        // 1. Dynamic Top Bar feature-flag visibility
        val autoEnabled = container.featureFlags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED)
        val settingsEnabled = container.featureFlags.isEnabled(FeatureFlagKey.SETTINGS_ENABLED)
        binding.tvTopAutoBadge.visibility = if (autoEnabled) View.VISIBLE else View.GONE
        binding.btnTopSettings.visibility = if (settingsEnabled) View.VISIBLE else View.GONE

        // 2. Dynamic Custom Zero-Overlap Bottom Bar
        val tabEntries = container.featureRegistry.bottomTabEntries()
        cachedBottomTabs = tabEntries
        binding.bottomBarContainer.removeAllViews()
        bottomTabViews.clear()

        for (entry in tabEntries) {
            val tabBinding = ItemBottomNavTabBinding.inflate(
                layoutInflater,
                binding.bottomBarContainer,
                false
            )
            tabBinding.ivTabIcon.setImageResource(entry.meta.iconRes)
            tabBinding.tvTabLabel.text = entry.meta.title
            tabBinding.root.setOnClickListener {
                openBottomTabById(entry.id)
            }
            binding.bottomBarContainer.addView(tabBinding.root)
            bottomTabViews[entry.id] = tabBinding
        }

        if (tabEntries.none { it.id == activeTabId } && tabEntries.isNotEmpty()) {
            activeTabId = tabEntries.first().id
        }
        updateBottomTabSelectionVisuals()

        // 3. Dynamic Drawer Secondary Features Submenu
        val drawerMenu = binding.navigationView.menu
        if (drawerMenu.size > 1) {
            val subMenu = drawerMenu[1].subMenu
            if (subMenu != null) {
                subMenu.clear()
                container.featureRegistry.drawerEntries().forEach { entry ->
                    subMenu.add(Menu.NONE, entry.meta.menuItemId, entry.meta.order, entry.meta.title)
                        .setIcon(entry.meta.iconRes)
                }
            }
        }

        val openDrawerId = activeDrawerFeatureId
        if (openDrawerId != null && container.featureRegistry.findById(openDrawerId) == null) {
            closeDrawerFeature()
        }
    }

    private fun updateBottomTabSelectionVisuals() {
        val goldColor = ContextCompat.getColor(this, R.color.binance_gold)
        val mutedColor = ContextCompat.getColor(this, R.color.text_muted)
        val goldList = ColorStateList.valueOf(goldColor)
        val mutedList = ColorStateList.valueOf(mutedColor)

        val highlightId = if (activeDrawerFeatureId == null) activeTabId else null
        bottomTabViews.forEach { (id, tabBinding) ->
            val selected = id == highlightId
            // INVISIBLE (never GONE) keeps identical mathematical vertical baseline across all tabs
            tabBinding.viewTabIndicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            ImageViewCompat.setImageTintList(tabBinding.ivTabIcon, if (selected) goldList else mutedList)
            tabBinding.tvTabLabel.setTextColor(if (selected) goldColor else mutedColor)
            tabBinding.tvTabLabel.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isShowingOnboarding -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) -> {
                        binding.drawerLayout.closeDrawer(GravityCompat.START)
                    }
                    activeDrawerFeatureId != null -> {
                        closeDrawerFeature()
                    }
                    activeTabId != firstBottomTabId() -> {
                        openBottomTabById(firstBottomTabId())
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun firstBottomTabId(): String =
        container.featureRegistry.bottomTabEntries().firstOrNull()?.id ?: DEFAULT_TAB_ID

    private fun enterOnboardingMode(restoreIfExists: Boolean) {
        cancelAndResetSwipeContainer()
        isShowingOnboarding = true
        setShellChromeVisible(false)
        binding.drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)

        if (restoreIfExists && supportFragmentManager.findFragmentByTag(TAG_ONBOARDING) != null) {
            return
        }
        val onboardingFragment = container.featureRegistry.createOnboardingFragment {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && isShowingOnboarding) {
                    exitOnboardingModeAndRestore(restoreIfExists = false)
                }
            }
        }
        if (onboardingFragment != null) {
            replaceFragment(onboardingFragment, TAG_ONBOARDING)
        } else {
            exitOnboardingModeAndRestore(restoreIfExists = false)
        }
    }

    private fun exitOnboardingModeAndRestore(restoreIfExists: Boolean) {
        cancelAndResetSwipeContainer()
        isShowingOnboarding = false
        setShellChromeVisible(true)
        binding.drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED)
        rebuildDynamicNavigationChrome()
        container.marketRepository.startRealtimeLoops()
        maybeRequestNotificationPermissionForGuardian()
        BotGuardianService.syncWithContainer(this)

        val drawerId = activeDrawerFeatureId
        if (drawerId != null) {
            val drawerEntry = container.featureRegistry.findById(drawerId)
            if (drawerEntry != null) {
                binding.secondaryBar.visibility = View.VISIBLE
                binding.tvSecondaryTitle.text = drawerEntry.meta.title
                updateBottomTabSelectionVisuals()
                if (!restoreIfExists || supportFragmentManager.findFragmentByTag(drawerEntry.id) == null) {
                    replaceFragment(drawerEntry.createFragment(), drawerEntry.id)
                }
                renderBreakevenPromptDialog(container.portfolioRepository.pendingBreakevenPrompt.value)
                return
            }
            activeDrawerFeatureId = null
        }

        val targetId = container.featureRegistry.findById(activeTabId)?.id ?: firstBottomTabId()
        openBottomTabById(targetId, forceReplace = !restoreIfExists)
        renderBreakevenPromptDialog(container.portfolioRepository.pendingBreakevenPrompt.value)
    }

    private fun setShellChromeVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.topBar.visibility = vis
        binding.topBarDivider.visibility = vis
        binding.bottomDivider.visibility = vis
        binding.bottomBarContainer.visibility = vis
        if (!visible) {
            binding.secondaryBar.visibility = View.GONE
        }
    }

    private fun openBottomTabById(
        featureId: String,
        forceReplace: Boolean = false,
        @AnimRes enterAnim: Int = 0,
        @AnimRes exitAnim: Int = 0,
        resetContainerTransform: Boolean = true
    ) {
        if (isShowingOnboarding) return
        if (resetContainerTransform) {
            cancelAndResetSwipeContainer()
        }
        val entry = container.featureRegistry.findById(featureId)
            ?: container.featureRegistry.bottomTabEntries().firstOrNull()
            ?: return

        val alreadyVisible = !forceReplace &&
            activeDrawerFeatureId == null &&
            activeTabId == entry.id &&
            supportFragmentManager.findFragmentByTag(entry.id) != null

        activeTabId = entry.id
        activeDrawerFeatureId = null
        binding.secondaryBar.visibility = View.GONE
        updateBottomTabSelectionVisuals()

        if (!alreadyVisible) {
            replaceFragment(entry.createFragment(), entry.id, enterAnim, exitAnim)
        }
    }

    private fun openDrawerFeatureById(
        featureId: String,
        args: Bundle? = null
    ) {
        if (isShowingOnboarding) return
        val entry = container.featureRegistry.findById(featureId) ?: return
        openFeatureEntry(entry, args)
    }

    private fun openFeatureEntry(entry: FeatureEntry, args: Bundle? = null) {
        if (entry.meta.slot == FeatureSlot.BOTTOM_TAB) {
            openBottomTabById(entry.id)
            return
        }
        cancelAndResetSwipeContainer()

        val alreadyVisible = args == null &&
            activeDrawerFeatureId == entry.id &&
            supportFragmentManager.findFragmentByTag(entry.id) != null

        activeDrawerFeatureId = entry.id
        binding.secondaryBar.visibility = View.VISIBLE
        binding.tvSecondaryTitle.text = entry.meta.title
        updateBottomTabSelectionVisuals()

        if (!alreadyVisible) {
            val fragment = entry.createFragment().apply {
                if (args != null) arguments = args
            }
            replaceFragment(fragment, entry.id)
        }
    }

    private fun closeDrawerFeature() {
        activeDrawerFeatureId = null
        binding.secondaryBar.visibility = View.GONE
        openBottomTabById(activeTabId, forceReplace = true)
    }

    private fun replaceFragment(
        fragment: Fragment,
        tag: String,
        @AnimRes enterAnim: Int = 0,
        @AnimRes exitAnim: Int = 0
    ) {
        if (isFinishing || isDestroyed) return
        val tx = supportFragmentManager.beginTransaction()
        if (enterAnim != 0 || exitAnim != 0) {
            tx.setCustomAnimations(enterAnim, exitAnim)
        }
        tx.replace(R.id.fragmentContainer, fragment, tag)
        if (supportFragmentManager.isStateSaved) {
            tx.commitAllowingStateLoss()
        } else {
            tx.commit()
        }
    }

    private fun observeShellStreams() {
        val positionCountsFlow = combine(
            container.portfolioRepository.positions,
            container.portfolioRepository.backgroundSessions
        ) { positions, bgSessions ->
            positions.size to bgSessions.sumOf { it.openPositionsCount }
        }

        val chromeFlow = combine(
            container.marketRepository.session,
            container.marketRepository.livePrice,
            container.autoBotRepository.status,
            container.portfolioRepository.accountSummary,
            positionCountsFlow
        ) { sess, live, auto, acc, counts ->
            ShellChromeState(
                session = sess,
                live = live,
                autoStatus = auto,
                account = acc,
                openPositionsCount = counts.first,
                backgroundPositionsCount = counts.second
            )
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    chromeFlow.collect { renderChrome(it) }
                }
                launch {
                    combine(
                        positionCountsFlow,
                        container.autoBotRepository.status,
                        container.settingsRepository.guardianKeepAliveEnabled
                    ) { counts, auto, guardianEnabled ->
                        "${counts.first}|${counts.second}|${auto.enabled}|$guardianEnabled"
                    }.distinctUntilChanged().collect {
                        if (!isShowingOnboarding) {
                            maybeRequestNotificationPermissionForGuardian()
                            BotGuardianService.syncWithContainer(this@MainActivity)
                        }
                    }
                }
                launch {
                    container.featureFlags.config.collect {
                        rebuildDynamicNavigationChrome()
                    }
                }
                launch {
                    container.settingsRepository.onboardingCompleted.collect { completed ->
                        if (completed && isShowingOnboarding) {
                            exitOnboardingModeAndRestore(restoreIfExists = false)
                        }
                    }
                }
                launch {
                    container.navigationBus.commands.collect { cmd ->
                        handleNavCommand(cmd)
                    }
                }
                launch {
                    container.portfolioRepository.pendingBreakevenPrompt.collect { request ->
                        renderBreakevenPromptDialog(request)
                    }
                }
            }
        }
    }

    private fun renderBreakevenPromptDialog(request: PendingBreakevenRequest?) {
        if (request == null || isFinishing || isDestroyed || isShowingOnboarding) {
            dismissBreakevenConfirmDialog()
            return
        }
        if (breakevenDialogPositionId == request.positionId && breakevenConfirmDialog?.isShowing == true) {
            return
        }
        dismissBreakevenConfirmDialog()

        val initialRemainingSec = computeRemainingBreakevenSeconds(request)
        val targetPositionId = request.positionId
        val dialog = MaterialAlertDialogBuilder(this, R.style.QuantAlertDialog)
            .setTitle("🛡️ Xác Nhận Kéo SL Về Hòa (BE)")
            .setMessage(formatBreakevenDialogMessage(request, initialRemainingSec))
            .setCancelable(false)
            .setPositiveButton("✅ Kéo SL Về Hòa Ngay (${initialRemainingSec}s)") { _, _ ->
                dismissBreakevenConfirmDialog()
                lifecycleScope.launch(container.dispatchers.io + exceptionHandler) {
                    container.portfolioRepository.confirmPendingBreakeven(targetPositionId)
                }
            }
            .setNegativeButton("❌ Giữ SL Cũ") { _, _ ->
                dismissBreakevenConfirmDialog()
                lifecycleScope.launch(container.dispatchers.io + exceptionHandler) {
                    container.portfolioRepository.declinePendingBreakeven(targetPositionId)
                }
            }
            .create()

        breakevenConfirmDialog = dialog
        breakevenDialogPositionId = targetPositionId
        dialog.show()

        breakevenCountdownJob = lifecycleScope.launch(exceptionHandler) {
            while (dialog.isShowing && !isFinishing && !isDestroyed) {
                val remainingSec = computeRemainingBreakevenSeconds(request)
                dialog.setMessage(formatBreakevenDialogMessage(request, remainingSec))
                dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.text =
                    "✅ Kéo SL Về Hòa Ngay (${remainingSec}s)"
                if (remainingSec <= 0L) break
                delay(BREAKEVEN_COUNTDOWN_TICK_MS)
            }
        }
    }

    private fun dismissBreakevenConfirmDialog() {
        breakevenCountdownJob?.cancel()
        breakevenCountdownJob = null
        breakevenDialogPositionId = null
        val dlg = breakevenConfirmDialog
        breakevenConfirmDialog = null
        if (dlg != null && dlg.isShowing) {
            dlg.dismiss()
        }
    }

    private fun computeRemainingBreakevenSeconds(request: PendingBreakevenRequest): Long {
        val remainingMs = (request.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val maxSec = request.timeoutSeconds.toLong().coerceAtLeast(1L)
        return ((remainingMs + 999L) / 1000L).coerceIn(0L, maxSec)
    }

    private fun formatBreakevenDialogMessage(
        request: PendingBreakevenRequest,
        remainingSec: Long
    ): String {
        val entryText = PriceFormatter.formatSmartPrice(request.entryPrice)
        val oldSlText = if (request.currentStopLoss > 0.0) {
            PriceFormatter.formatSmartPrice(request.currentStopLoss)
        } else {
            "Chưa đặt"
        }
        val beSlText = PriceFormatter.formatSmartPrice(request.proposedBreakevenSl)
        val triggerText = PriceFormatter.formatSmartPrice(request.triggerPrice)
        val rText = if (request.currentR.isFinite() && request.currentR > 0.0) {
            String.format(Locale.US, " (+%.2fR)", request.currentR)
        } else {
            ""
        }
        return buildString {
            appendLine("${request.symbol} • ${request.side.id}")
            appendLine("Giá vào (Entry): $entryText")
            appendLine("SL hiện tại: $oldSlText  →  SL hòa vốn: $beSlText")
            appendLine("Giá hiện tại: $triggerText$rText")
            appendLine()
            append("⏱️ Tự động kéo SL về hòa sau: ${remainingSec}s")
        }
    }

    private fun handleNavCommand(cmd: AppNavCommand) {
        when (cmd) {
            is AppNavCommand.OpenTrade -> openBottomTabById(ID_TRADE)
            AppNavCommand.OpenAdvisor -> openBottomTabById(ID_ADVISOR)
            AppNavCommand.OpenWallet -> openBottomTabById(ID_WALLET)
            AppNavCommand.OpenNotifications -> openDrawerFeatureById(ID_NOTIFICATIONS)
            AppNavCommand.OpenUpdates -> openDrawerFeatureById(ID_UPDATES)
            is AppNavCommand.OpenSettings -> {
                val args = cmd.focusPlatform?.let { plat ->
                    Bundle().apply { putString(ARG_FOCUS_PLATFORM, plat.id) }
                }
                openDrawerFeatureById(ID_SETTINGS, args)
            }
            is AppNavCommand.ShowSnackbar -> {
                if (!isFinishing && !isDestroyed) {
                    UiExtensions.showQuantSnackbar(
                        rootView = binding.fragmentContainer,
                        message = cmd.message,
                        isError = cmd.isError,
                        anchorView = if (isShowingOnboarding) null else binding.bottomBarContainer
                    )
                }
            }
        }
    }

    private fun renderChrome(state: ShellChromeState) {
        val sess = state.session

        // 1. Compact Platform & Env Pill (never clips `▾`)
        binding.btnPlatformEnvPill.text = UiExtensions.platformPillLabel(sess.platform, sess.env)
        if (sess.env.isTestnet) {
            binding.btnPlatformEnvPill.setBackgroundResource(R.drawable.bg_pill_gold)
            binding.btnPlatformEnvPill.setTextColor(ContextCompat.getColor(this, R.color.binance_gold))
        } else {
            binding.btnPlatformEnvPill.setBackgroundResource(R.drawable.bg_pill_bear)
            binding.btnPlatformEnvPill.setTextColor(ContextCompat.getColor(this, R.color.bear_red))
        }

        // 2. Live Feed / WS Badge
        if (state.live.wsConnected) {
            binding.tvTopWsBadge.text = "● LIVE"
            binding.tvTopWsBadge.setBackgroundResource(R.drawable.bg_pill_bull)
            binding.tvTopWsBadge.setTextColor(ContextCompat.getColor(this, R.color.bull_green))
        } else {
            binding.tvTopWsBadge.text = "● SYNC"
            binding.tvTopWsBadge.setBackgroundResource(R.drawable.bg_pill_gold)
            binding.tvTopWsBadge.setTextColor(ContextCompat.getColor(this, R.color.binance_gold))
        }

        // 3. Auto Bot Status Pill
        val auto = state.autoStatus
        if (auto.enabled) {
            binding.tvTopAutoBadge.text = "AUTO ${auto.openPositionsCount}/${auto.config.maxPositions}"
            binding.tvTopAutoBadge.setBackgroundResource(R.drawable.bg_pill_bull)
            binding.tvTopAutoBadge.setTextColor(ContextCompat.getColor(this, R.color.bull_green))
        } else {
            binding.tvTopAutoBadge.text = "AUTO"
            binding.tvTopAutoBadge.setBackgroundResource(R.drawable.bg_pill_muted)
            binding.tvTopAutoBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        // 4. Sync checked platform in Drawer
        val platformItemId = when (sess.platform) {
            TradingPlatform.BINANCE -> R.id.drawer_platform_binance
            TradingPlatform.EXNESS -> R.id.drawer_platform_exness
            TradingPlatform.MT5 -> R.id.drawer_platform_mt5
        }
        binding.navigationView.setCheckedItem(platformItemId)

        // 5. Update Drawer Header live equity
        val acc = state.account
        val quote = acc.quoteCurrency
        tvDrawerEquity?.text = "${PriceFormatter.formatUsdt(acc.totalEquity)} $quote"
        tvDrawerEnvBadge?.text = "${sess.platform.shortBadge} • ${if (sess.env.isTestnet) "DEMO" else "LIVE"}"
        val pnlSigned = PriceFormatter.formatUsdt(acc.unrealizedPnl, signed = true)
        val bgCount = state.backgroundPositionsCount
        tvDrawerPnl?.text = if (bgCount > 0) {
            "PnL tạm tính: $pnlSigned $quote • ${state.openPositionsCount} vị thế (+$bgCount chạy nền)"
        } else {
            "PnL tạm tính: $pnlSigned $quote • ${state.openPositionsCount} vị thế mở"
        }
        tvDrawerPnl?.setTextColor(UiExtensions.pnlColor(this, acc.unrealizedPnl))
    }

    companion object {
        private const val DEFAULT_TAB_ID = "markets"
        private const val ID_TRADE = "trade"
        private const val ID_ADVISOR = "advisor"
        private const val ID_AUTOBOT = "autobot"
        private const val ID_WALLET = "wallet"
        private const val ID_SETTINGS = "settings"
        private const val ID_NOTIFICATIONS = "notifications"
        private const val ID_UPDATES = "updates"

        private const val TAG_ONBOARDING = "first_launch_onboarding"
        private const val ARG_FOCUS_PLATFORM = "focus_platform"
        private const val KEY_ACTIVE_TAB = "active_tab_id"
        private const val KEY_ACTIVE_DRAWER = "active_drawer_id"
        private const val KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested"
        private const val SWIPE_EXIT_DURATION_MS = 85L
        private const val SWIPE_ENTER_DURATION_MS = 220L
        private const val SWIPE_SPRING_BACK_DURATION_MS = 200L
        private const val BREAKEVEN_COUNTDOWN_TICK_MS = 250L
    }
}
