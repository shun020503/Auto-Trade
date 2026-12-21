package com.example.mybot

import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureRegistry
import com.example.mybot.core.contracts.FeatureSlot
import com.example.mybot.core.notifications.NotificationFeatureEntry
import com.example.mybot.core.updates.AppReleaseNotesProvider
import com.example.mybot.core.updates.AppUpdatesFeatureEntry
import com.example.mybot.core.updates.UpdateChangeCategory
import com.example.mybot.feature.advisor.presentation.AdvisorFeatureEntry
import com.example.mybot.feature.autobot.presentation.AutoBotFeatureEntry
import com.example.mybot.feature.logs.presentation.LogsFeatureEntry
import com.example.mybot.feature.markets.presentation.MarketsFeatureEntry
import com.example.mybot.feature.settings.presentation.SettingsFeatureEntry
import com.example.mybot.feature.techdocs.presentation.TechDocsFeatureEntry
import com.example.mybot.feature.trade.presentation.TradeFeatureEntry
import com.example.mybot.feature.wallet.presentation.WalletFeatureEntry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive unit, feature-isolation, navigation-bus, and static-boundary verification suite
 * for Track 6: Standalone In-App "Cập Nhật & Sửa Lỗi" Module (`AppUpdatesModule.kt`).
 */
class AppUpdatesFeatureTest {

    private fun resolveAppMainDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "src/main"),
            File(cwd, "app/src/main"),
            File(cwd.parentFile ?: cwd, "app/src/main")
        )
        return candidates.firstOrNull { it.exists() && it.isDirectory }
            ?: error("Unable to locate app/src/main from working directory: ${cwd.absolutePath}")
    }

    private fun parseSemverTuple(version: String): Triple<Int, Int, Int> {
        val match = Regex("""^v(\d+)\.(\d+)\.(\d+)$""").matchEntire(version)
            ?: error("Invalid semver format: $version")
        return Triple(
            match.groupValues[1].toInt(),
            match.groupValues[2].toInt(),
            match.groupValues[3].toInt()
        )
    }

    private fun compareSemver(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int {
        if (a.first != b.first) return a.first.compareTo(b.first)
        if (a.second != b.second) return a.second.compareTo(b.second)
        return a.third.compareTo(b.third)
    }

    private fun allProductionEntriesInAppOrder(): List<FeatureEntry> = listOf(
        MarketsFeatureEntry(),
        TradeFeatureEntry(),
        AdvisorFeatureEntry(),
        AutoBotFeatureEntry(),
        WalletFeatureEntry(),
        SettingsFeatureEntry(),
        TechDocsFeatureEntry(),
        AppUpdatesFeatureEntry(),
        LogsFeatureEntry(),
        NotificationFeatureEntry()
    )

    // =========================================================================
    // 1. Pure-Kotlin AppReleaseNotesProvider SSOT & Data Integrity
    // =========================================================================

    @Test
    fun releaseNotesProvider_latestIsV590_singleLatestFlag_andStrictDescendingSemver() {
        val releases = AppReleaseNotesProvider.allReleases()
        assertEquals(AppReleaseNotesProvider.releases, releases)
        assertTrue("Expected at least 5 release history entries", releases.size >= 5)

        // Latest release invariants
        assertEquals("v5.9.0", AppReleaseNotesProvider.latestVersion())
        val latestMarked = releases.filter { it.isLatest }
        assertEquals("Exactly ONE release must have isLatest == true", 1, latestMarked.size)
        assertEquals("v5.9.0", latestMarked.single().version)
        assertEquals("Latest release must appear first in releases list", latestMarked.single(), releases.first())

        // Unique versions in strictly descending semver order + non-blank Vietnamese content
        val versions = releases.map { it.version }
        assertEquals("Release versions must be unique", versions.size, versions.toSet().size)
        val parsed = versions.map(::parseSemverTuple)
        assertTrue(
            "Releases must be ordered in strictly descending semver order: $versions",
            parsed.zipWithNext().all { (newer, older) -> compareSemver(newer, older) > 0 }
        )

        for (release in releases) {
            assertTrue("dateText must be non-blank for ${release.version}", release.dateText.isNotBlank())
            assertTrue("headlineVi must be non-blank for ${release.version}", release.headlineVi.isNotBlank())
            assertTrue("items must be non-empty for ${release.version}", release.items.isNotEmpty())
            for (item in release.items) {
                assertTrue("titleVi must be non-blank in ${release.version}", item.titleVi.isNotBlank())
                assertTrue("detailVi must be non-blank in ${release.version}", item.detailVi.isNotBlank())
            }
        }
    }

    @Test
    fun releaseNotesProvider_v590DocumentsAllFourArchitectureEvolutionItemsInVietnamese() {
        val v590 = AppReleaseNotesProvider.allReleases().first { it.version == "v5.9.0" }
        assertTrue("v5.9.0 must be marked isLatest = true", v590.isLatest)
        assertEquals("v5.9.0 must document all 4 v5.9.0 architecture evolution items", 4, v590.items.size)

        val titles = v590.items.map { it.titleVi.trim() }
        assertEquals("All 4 v5.9.0 titles must be unique", 4, titles.toSet().size)

        val combinedItems = v590.items.map { "${it.titleVi} ${it.detailVi}" }
        val expectedTopics: List<Pair<String, (String) -> Boolean>> = listOf(
            "Exness Direct Trading API (Ed25519 + exness-ws-protocol parallel with MT5)" to { text ->
                text.contains("Exness Public Trader API", ignoreCase = true) &&
                    text.contains("Ed25519", ignoreCase = true)
            },
            "MT5 PC/VPS Bridge 150ms WebSocket (/ws/mt5/ticks)" to { text ->
                text.contains("150ms", ignoreCase = true) &&
                    text.contains("/ws/mt5/ticks", ignoreCase = true)
            },
            "Unified offline Lightweight Charts replacing TradingView WebView & RAM Saver" to { text ->
                text.contains("Lightweight Charts", ignoreCase = true) &&
                    text.contains("TradingView WebView", ignoreCase = true)
            },
            "Dead-code & third-party MetaApi cleanup" to { text ->
                text.contains("MetaApi", ignoreCase = true) &&
                    text.contains("SOLID", ignoreCase = true)
            }
        )

        val matchedIndices = mutableSetOf<Int>()
        for ((topicName, matcher) in expectedTopics) {
            val matchingIdx = combinedItems.indexOfFirst(matcher)
            assertTrue("Missing documented v5.9.0 item for: $topicName", matchingIdx >= 0)
            assertTrue(
                "Topic '$topicName' unexpectedly matched an already-claimed item index $matchingIdx",
                matchedIndices.add(matchingIdx)
            )
        }
        assertEquals("Every one of the 4 v5.9.0 items must map 1-to-1 to a required topic", 4, matchedIndices.size)
    }

    @Test
    fun releaseNotesProvider_v580DocumentsAllSevenUserRequestedImprovementsInVietnamese() {
        val v580 = AppReleaseNotesProvider.allReleases().first { it.version == "v5.8.0" }
        assertFalse("v5.8.0 is now superseded by v5.9.0 so isLatest must be false", v580.isLatest)
        assertEquals("v5.8.0 must document all 7 user-requested improvements/fixes", 7, v580.items.size)

        val titles = v580.items.map { it.titleVi.trim() }
        assertEquals("All 7 v5.8.0 titles must be unique", 7, titles.toSet().size)

        val combinedItems = v580.items.map { "${it.titleVi} ${it.detailVi}" }
        val expectedTopics: List<Pair<String, (String) -> Boolean>> = listOf(
            "MT5 Real-Time Gold (XAU/USD) & Forex chart (Swissquote + Binance WS)" to { text ->
                text.contains("XAU/USD", ignoreCase = true) &&
                    text.contains("Swissquote", ignoreCase = true) &&
                    text.contains("Real-Time", ignoreCase = true)
            },
            "Exness MT5 Real via MetaApi Cloud Direct" to { text ->
                text.contains("Exness", ignoreCase = true) &&
                    text.contains("MetaApi Cloud Direct", ignoreCase = true)
            },
            "Anti-100.00 fake price & 15s breakeven SL confirmation dialog" to { text ->
                text.contains("100.00") &&
                    text.contains("15 giây", ignoreCase = true) &&
                    text.contains("SL", ignoreCase = true)
            },
            "2-exchange optimization (Binance & MetaTrader 5 only; Bybit/OKX/Bitget archived)" to { text ->
                text.contains("Binance", ignoreCase = true) &&
                    text.contains("MetaTrader 5", ignoreCase = true) &&
                    text.contains("Bybit", ignoreCase = true)
            },
            "Complete fix for '⚡ Nạp Chuẩn Bot' button" to { text ->
                text.contains("Nạp Chuẩn Bot", ignoreCase = true) &&
                    text.contains("SL/TP", ignoreCase = true)
            },
            "Trading algorithm accuracy upgrade (wick noise / micro-cap / sideway / R:R)" to { text ->
                text.contains("thuật toán", ignoreCase = true) &&
                    text.contains("micro-cap", ignoreCase = true) &&
                    text.contains("R:R", ignoreCase = true)
            },
            "Standalone in-app 'Cập Nhật & Sửa Lỗi' module" to { text ->
                text.contains("Cập Nhật & Sửa Lỗi", ignoreCase = true) &&
                    text.contains("Kỹ Thuật Bot", ignoreCase = true)
            }
        )

        val matchedIndices = mutableSetOf<Int>()
        for ((topicName, matcher) in expectedTopics) {
            val matchingIdx = combinedItems.indexOfFirst(matcher)
            assertTrue("Missing documented v5.8.0 item for: $topicName", matchingIdx >= 0)
            assertTrue(
                "Topic '$topicName' unexpectedly matched an already-claimed item index $matchingIdx",
                matchedIndices.add(matchingIdx)
            )
        }
        assertEquals("Every one of the 7 v5.8.0 items must map 1-to-1 to a required topic", 7, matchedIndices.size)
    }

    @Test
    fun releaseNotesProvider_categoryMetadataIsValidAndEveryCategoryIsRepresented() {
        val categories = UpdateChangeCategory.entries
        assertEquals(4, categories.size)
        assertEquals(
            setOf(
                UpdateChangeCategory.FEATURE,
                UpdateChangeCategory.FIX,
                UpdateChangeCategory.OPTIMIZATION,
                UpdateChangeCategory.SECURITY
            ),
            categories.toSet()
        )

        val hexRegex = Regex("""^#[0-9A-Fa-f]{6}$""")
        val badges = categories.map { it.badgeVi }
        assertEquals("Category badges must be unique", categories.size, badges.toSet().size)

        for (category in categories) {
            assertTrue("badgeVi must be non-blank for $category", category.badgeVi.isNotBlank())
            assertTrue(
                "hexColor '${category.hexColor}' for $category must be valid #RRGGBB",
                hexRegex.matches(category.hexColor)
            )
            assertTrue(
                "Category $category should have at least 1 documented item across releases",
                AppReleaseNotesProvider.countByCategory(category) >= 1
            )
        }
    }

    @Test
    fun releaseNotesProvider_filterByCategory_nullReturnsAllAndCategoryFiltersStrictlyWithoutMutation() {
        val originalSnapshot = AppReleaseNotesProvider.allReleases().map { it.copy(items = it.items.toList()) }
        val unfiltered = AppReleaseNotesProvider.filterByCategory(null)
        assertEquals("filterByCategory(null) must return all releases", originalSnapshot, unfiltered)

        for (category in UpdateChangeCategory.entries) {
            val filtered = AppReleaseNotesProvider.filterByCategory(category)
            val expectedVersions = originalSnapshot
                .filter { rel -> rel.items.any { it.category == category } }
                .map { it.version }

            assertEquals(
                "filterByCategory($category) must include ONLY releases containing that category in order",
                expectedVersions,
                filtered.map { it.version }
            )

            for (filteredRel in filtered) {
                assertTrue(
                    "Filtered release ${filteredRel.version} for $category must have non-empty items",
                    filteredRel.items.isNotEmpty()
                )
                assertTrue(
                    "Every item in filtered ${filteredRel.version} must match $category",
                    filteredRel.items.all { it.category == category }
                )

                val sourceRel = originalSnapshot.first { it.version == filteredRel.version }
                assertEquals(sourceRel.dateText, filteredRel.dateText)
                assertEquals(sourceRel.headlineVi, filteredRel.headlineVi)
                assertEquals(sourceRel.isLatest, filteredRel.isLatest)
                assertEquals(
                    sourceRel.items.filter { it.category == category },
                    filteredRel.items
                )
            }

            assertEquals(
                "Total filtered items for $category must equal countByCategory($category)",
                AppReleaseNotesProvider.countByCategory(category),
                filtered.sumOf { it.items.size }
            )
        }

        // Confirm filtering never mutated the underlying SSOT releases list
        assertEquals(originalSnapshot, AppReleaseNotesProvider.allReleases())
    }

    @Test
    fun releaseNotesProvider_counterHelpersSumAccuratelyToTotalChangeCount() {
        val releases = AppReleaseNotesProvider.allReleases()
        val expectedFix = releases.sumOf { r -> r.items.count { it.category == UpdateChangeCategory.FIX } }
        val expectedFeature = releases.sumOf { r -> r.items.count { it.category == UpdateChangeCategory.FEATURE } }
        val expectedOpt = releases.sumOf { r -> r.items.count { it.category == UpdateChangeCategory.OPTIMIZATION } }
        val expectedSec = releases.sumOf { r -> r.items.count { it.category == UpdateChangeCategory.SECURITY } }
        val expectedTotal = releases.sumOf { it.items.size }

        assertEquals(expectedFix, AppReleaseNotesProvider.totalFixCount())
        assertEquals(expectedFeature, AppReleaseNotesProvider.totalFeatureCount())
        assertEquals(expectedOpt, AppReleaseNotesProvider.totalOptimizationCount())
        assertEquals(expectedSec, AppReleaseNotesProvider.totalSecurityCount())
        assertEquals(expectedTotal, AppReleaseNotesProvider.totalChangeCount())

        assertEquals(expectedFix, AppReleaseNotesProvider.countByCategory(UpdateChangeCategory.FIX))
        assertEquals(expectedFeature, AppReleaseNotesProvider.countByCategory(UpdateChangeCategory.FEATURE))
        assertEquals(expectedOpt, AppReleaseNotesProvider.countByCategory(UpdateChangeCategory.OPTIMIZATION))
        assertEquals(expectedSec, AppReleaseNotesProvider.countByCategory(UpdateChangeCategory.SECURITY))

        val categorySum = AppReleaseNotesProvider.totalFixCount() +
            AppReleaseNotesProvider.totalFeatureCount() +
            AppReleaseNotesProvider.totalOptimizationCount() +
            AppReleaseNotesProvider.totalSecurityCount()
        assertEquals(
            "Sum of all 4 category counters must equal totalChangeCount()",
            AppReleaseNotesProvider.totalChangeCount(),
            categorySum
        )
        assertEquals(
            "Sum over UpdateChangeCategory.entries must equal totalChangeCount()",
            AppReleaseNotesProvider.totalChangeCount(),
            UpdateChangeCategory.entries.sumOf { AppReleaseNotesProvider.countByCategory(it) }
        )
        assertTrue("totalChangeCount must be >= 7 (v5.8.0 alone has 7 items)", expectedTotal >= 7)
    }

    // =========================================================================
    // 2. FeatureEntry Metadata, Strict Drawer Ordering & Feature-Flag Isolation
    // =========================================================================

    @Test
    fun appUpdatesFeatureEntry_metadataAndStrictDrawerOrderingRightBelowTechDocs() {
        val settingsEntry = SettingsFeatureEntry()
        val techDocsEntry = TechDocsFeatureEntry()
        val updatesEntry = AppUpdatesFeatureEntry()
        val logsEntry = LogsFeatureEntry()
        val notifEntry = NotificationFeatureEntry()

        // Metadata contract verification
        assertEquals("updates", AppUpdatesFeatureEntry.ID)
        assertEquals(AppUpdatesFeatureEntry.ID, updatesEntry.id)
        assertEquals(AppUpdatesFeatureEntry.ID, updatesEntry.meta.id)
        assertEquals(FeatureFlagKey.UPDATES_LOG_ENABLED, updatesEntry.flagKey)
        assertEquals(FeatureSlot.DRAWER, updatesEntry.meta.slot)
        assertEquals(R.id.drawer_updates, updatesEntry.meta.menuItemId)
        assertEquals(R.drawable.ic_nav_updates, updatesEntry.meta.iconRes)
        assertTrue(
            "Drawer title must be non-blank Vietnamese containing 'Cập Nhật'",
            updatesEntry.meta.title.contains("Cập Nhật")
        )

        // Strict monotonic drawer order (no order collisions!) so updates ALWAYS sits
        // immediately below techdocs regardless of FeatureRegistry registration order.
        assertEquals(11, techDocsEntry.meta.order)
        assertEquals(12, updatesEntry.meta.order)
        assertTrue(
            "settings (${settingsEntry.meta.order}) must strictly precede techdocs (${techDocsEntry.meta.order})",
            settingsEntry.meta.order < techDocsEntry.meta.order
        )
        assertTrue(
            "techdocs (${techDocsEntry.meta.order}) must strictly precede updates (${updatesEntry.meta.order})",
            techDocsEntry.meta.order < updatesEntry.meta.order
        )
        assertTrue(
            "updates (${updatesEntry.meta.order}) must strictly precede logs (${logsEntry.meta.order}) — bump LogsFeatureEntry.order to 13 to prevent order=12 collision!",
            updatesEntry.meta.order < logsEntry.meta.order
        )
        assertTrue(
            "logs (${logsEntry.meta.order}) must strictly precede notifications (${notifEntry.meta.order})",
            logsEntry.meta.order < notifEntry.meta.order
        )

        val expectedDrawerOrder = listOf("settings", "techdocs", "updates", "logs", "notifications")

        // Verify with production registration order
        val forwardRegistry = FeatureRegistry(
            flags = FeatureFlags(FeatureFlagConfig()),
            initialEntries = allProductionEntriesInAppOrder()
        )
        val forwardDrawer = forwardRegistry.drawerEntries()
        assertEquals(expectedDrawerOrder, forwardDrawer.map { it.id })
        assertTrue(
            "All drawer entries must have strictly increasing order values: ${forwardDrawer.map { it.id to it.meta.order }}",
            forwardDrawer.zipWithNext().all { (a, b) -> a.meta.order < b.meta.order }
        )

        // Verify with REVERSED registration order (guarantees order independence, not TimSort luck!)
        val reversedRegistry = FeatureRegistry(
            flags = FeatureFlags(FeatureFlagConfig()),
            initialEntries = allProductionEntriesInAppOrder().reversed()
        )
        val reversedDrawer = reversedRegistry.drawerEntries()
        assertEquals(
            "Drawer order must NOT depend on registration order; 'updates' must sit immediately beneath 'techdocs' even when registered after 'logs'",
            expectedDrawerOrder,
            reversedDrawer.map { it.id }
        )
        val techIdx = reversedDrawer.indexOfFirst { it.id == TechDocsFeatureEntry.ID }
        val updatesIdx = reversedDrawer.indexOfFirst { it.id == AppUpdatesFeatureEntry.ID }
        assertEquals("AppUpdatesFeatureEntry must be immediately below TechDocsFeatureEntry", techIdx + 1, updatesIdx)

        // All 10 entries have distinct IDs and distinct menuItemIds
        val allActive = forwardRegistry.activeEntries()
        assertEquals(10, allActive.size)
        assertEquals("All 10 feature IDs must be unique", 10, allActive.map { it.id }.toSet().size)
        val menuIds = allActive.map { it.meta.menuItemId }
        if (menuIds.all { it != 0 }) {
            assertEquals("All 10 feature menuItemIds must be unique", 10, menuIds.toSet().size)
        }
    }

    @Test
    fun featureFlagKillSwitch_disablingUpdatesLogHidesOnlyUpdatesAndKeepsAllOtherFeaturesIntact() {
        val flags = FeatureFlags(FeatureFlagConfig())
        val registry = FeatureRegistry(
            flags = flags,
            initialEntries = allProductionEntriesInAppOrder()
        )

        val expectedBottomTabs = listOf("markets", "trade", "advisor", "autobot", "wallet")

        // Enabled by default -> appears immediately after techdocs
        assertTrue(flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertTrue(registry.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertNotNull(registry.findById(AppUpdatesFeatureEntry.ID))
        assertNotNull(registry.findByMenuId(R.id.drawer_updates))
        val enabledDrawerIds = registry.drawerEntries().map { it.id }
        val techDocsIdx = enabledDrawerIds.indexOf(TechDocsFeatureEntry.ID)
        assertTrue(techDocsIdx >= 0)
        assertEquals(
            "When UPDATES_LOG_ENABLED=true, 'updates' must appear immediately after 'techdocs'",
            AppUpdatesFeatureEntry.ID,
            enabledDrawerIds.getOrNull(techDocsIdx + 1)
        )
        assertEquals(expectedBottomTabs, registry.bottomTabEntries().map { it.id })

        // Flip Kill Switch OFF -> updates vanishes immediately; every other feature stays intact
        flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, false)
        assertFalse(flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertFalse(registry.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertNull("Disabled updates entry must not be found by id", registry.findById(AppUpdatesFeatureEntry.ID))
        assertNull("Disabled updates entry must not be found by menuItemId", registry.findByMenuId(R.id.drawer_updates))

        val disabledDrawerIds = registry.drawerEntries().map { it.id }
        assertFalse("'updates' must be absent from drawerEntries()", disabledDrawerIds.contains(AppUpdatesFeatureEntry.ID))
        assertEquals(
            "All other drawer features must remain intact in exact order",
            listOf("settings", "techdocs", "logs", "notifications"),
            disabledDrawerIds
        )
        assertEquals(
            "All 5 bottom tabs must remain completely unaffected",
            expectedBottomTabs,
            registry.bottomTabEntries().map { it.id }
        )
        assertNotNull(registry.findById(TechDocsFeatureEntry.ID))
        assertNotNull(registry.findById(LogsFeatureEntry.ID))
        assertNotNull(registry.findById(NotificationFeatureEntry.ID))

        // Flip Kill Switch back ON -> updates reappears right beneath techdocs
        flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, true)
        assertTrue(registry.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertNotNull(registry.findById(AppUpdatesFeatureEntry.ID))
        assertNotNull(registry.findByMenuId(R.id.drawer_updates))
        val reenabledDrawerIds = registry.drawerEntries().map { it.id }
        assertEquals(
            reenabledDrawerIds.indexOf(TechDocsFeatureEntry.ID) + 1,
            reenabledDrawerIds.indexOf(AppUpdatesFeatureEntry.ID)
        )
    }

    // =========================================================================
    // 3. Navigation Bus Delivery (`AppNavCommand.OpenUpdates`)
    // =========================================================================

    @Test
    fun navigationBus_deliversOpenUpdatesCommandAndPreservesPendingTradePlan() = runBlocking {
        val bus = DefaultAppNavigationBus()

        // Single delivery of AppNavCommand.OpenUpdates
        val singleDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000L) { bus.commands.first() }
        }
        bus.emit(AppNavCommand.OpenUpdates)
        val received = singleDeferred.await()
        assertEquals(AppNavCommand.OpenUpdates, received)
        assertNull("Emitting OpenUpdates must not populate pendingTradePlan", bus.pendingTradePlan.value)

        // Buffered sequence preserving FIFO order and leaving existing pendingTradePlan intact
        val batchDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000L) { bus.commands.take(3).toList() }
        }
        val pendingTrade = AppNavCommand.OpenTrade(symbol = "XAU/USD", tpTier = 2, autoFillPlan = true)
        bus.emit(pendingTrade)
        bus.emit(AppNavCommand.OpenUpdates)
        bus.emit(AppNavCommand.OpenNotifications)

        assertEquals(
            listOf(pendingTrade, AppNavCommand.OpenUpdates, AppNavCommand.OpenNotifications),
            batchDeferred.await()
        )
        assertEquals(
            "Emitting OpenUpdates must NOT overwrite or clear an existing pendingTradePlan",
            pendingTrade,
            bus.pendingTradePlan.value
        )
    }

    // =========================================================================
    // 4. Static Source-Boundary & Wiring Audit
    // =========================================================================

    @Test
    fun sourceBoundaryAudit_appUpdatesModuleHasZeroCrossFeatureImportsCleanCodeAndValidWiring() {
        val mainDir = resolveAppMainDir()
        val javaRoot = File(mainDir, "java/com/example/mybot")

        val updatesModuleFile = File(javaRoot, "core/updates/AppUpdatesModule.kt")
        val myBotAppFile = File(javaRoot, "MyBotApplication.kt")
        val mainActivityFile = File(javaRoot, "MainActivity.kt")
        val settingsFragFile = File(javaRoot, "feature/settings/presentation/SettingsFragment.kt")
        val settingsVmFile = File(javaRoot, "feature/settings/presentation/SettingsViewModel.kt")
        val settingsLayoutFile = File(mainDir, "res/layout/fragment_settings.xml")
        val iconFile = File(mainDir, "res/drawable/ic_nav_updates.xml")
        val idsFile = File(mainDir, "res/values/ids.xml")

        assertTrue("AppUpdatesModule.kt must exist", updatesModuleFile.exists())
        assertTrue("MyBotApplication.kt must exist", myBotAppFile.exists())
        assertTrue("MainActivity.kt must exist", mainActivityFile.exists())
        assertTrue("SettingsFragment.kt must exist", settingsFragFile.exists())
        assertTrue("fragment_settings.xml must exist", settingsLayoutFile.exists())
        assertTrue("ic_nav_updates.xml must exist", iconFile.exists())
        assertTrue("ids.xml must exist", idsFile.exists())

        // 1. AppUpdatesModule.kt isolation & cleanliness
        val moduleLines = updatesModuleFile.readLines()
        val moduleSource = updatesModuleFile.readText()

        val featureImportViolations = moduleLines.mapIndexedNotNull { idx, line ->
            if (line.trimStart().startsWith("import com.example.mybot.feature.")) {
                "AppUpdatesModule.kt:${idx + 1} -> ${line.trim()}"
            } else {
                null
            }
        }
        assertTrue(
            "AppUpdatesModule.kt must have ZERO feature.* imports:\n${featureImportViolations.joinToString("\n")}",
            featureImportViolations.isEmpty()
        )

        val todoRegex = Regex("""\b(TODO|FIXME)\b""")
        val todoViolations = moduleLines.mapIndexedNotNull { idx, line ->
            if (todoRegex.containsMatchIn(line)) "AppUpdatesModule.kt:${idx + 1} -> ${line.trim()}" else null
        }
        assertTrue(
            "AppUpdatesModule.kt must contain zero TODO/FIXME:\n${todoViolations.joinToString("\n")}",
            todoViolations.isEmpty()
        )

        val emptyCatchRegex = Regex("""catch\s*\([^)]*\)\s*\{\s*\}""")
        assertFalse(
            "AppUpdatesModule.kt must contain zero empty catch {} blocks",
            emptyCatchRegex.containsMatchIn(moduleSource)
        )

        assertTrue(
            "AppUpdatesFragment must clean up view listeners and view references in onDestroyView()",
            moduleSource.contains("override fun onDestroyView()") &&
                moduleSource.contains("setOnClickListener(null)") &&
                moduleSource.contains("views = null")
        )
        assertTrue(
            "AppUpdatesFeatureEntry must instantiate AppUpdatesFragment",
            moduleSource.contains("override fun createFragment(): Fragment = AppUpdatesFragment()")
        )

        // 2. Resource checks
        val iconXml = iconFile.readText()
        assertTrue("ic_nav_updates.xml must be a valid vector drawable", iconXml.contains("<vector") && iconXml.contains("<path"))
        val idsXml = idsFile.readText()
        assertTrue(
            "ids.xml must declare drawer_updates ID",
            idsXml.contains("""name="drawer_updates"""") && idsXml.contains("""type="id"""")
        )

        // 3. Composition root & Shell & Settings wiring checks
        val appSource = myBotAppFile.readText()
        assertTrue("MyBotApplication must register AppUpdatesFeatureEntry()", appSource.contains("AppUpdatesFeatureEntry()"))

        val mainSource = mainActivityFile.readText()
        assertTrue(
            "MainActivity must route AppNavCommand.OpenUpdates to ID_UPDATES",
            mainSource.contains("AppNavCommand.OpenUpdates -> openDrawerFeatureById(ID_UPDATES)")
        )
        assertTrue(
            "MainActivity ID_UPDATES constant must equal 'updates'",
            mainSource.contains("""ID_UPDATES = "updates"""")
        )
        assertFalse(
            "MainActivity must NEVER import com.example.mybot.feature.*",
            mainActivityFile.readLines().any { it.trimStart().startsWith("import com.example.mybot.feature.") }
        )

        val settingsSource = settingsFragFile.readText()
        val settingsVmSource = settingsVmFile.readText()
        assertTrue(
            "SettingsFragment must emit AppNavCommand.OpenUpdates on btnOpenAppUpdates click",
            settingsSource.contains("binding.btnOpenAppUpdates.setOnClickListener") &&
                settingsSource.contains("AppNavCommand.OpenUpdates")
        )
        assertTrue(
            "SettingsViewModel must reactively expose FeatureFlagKey.UPDATES_LOG_ENABLED via updatesLogEnabled",
            settingsVmSource.contains("FeatureFlagKey.UPDATES_LOG_ENABLED") &&
                settingsVmSource.contains("updatesLogEnabled")
        )
        assertTrue(
            "SettingsFragment must gate cardOpenUpdates visibility on state.updatesLogEnabled",
            settingsSource.contains("state.updatesLogEnabled") &&
                settingsSource.contains("binding.cardOpenUpdates.visibility")
        )

        val settingsXml = settingsLayoutFile.readText()
        assertTrue("fragment_settings.xml must define cardOpenUpdates", settingsXml.contains("""@+id/cardOpenUpdates"""))
        assertTrue("fragment_settings.xml must define btnOpenAppUpdates", settingsXml.contains("""@+id/btnOpenAppUpdates"""))

        // 4. Anti-duplication check across all other production Kotlin files
        val allKt = javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        for (file in allKt) {
            if (file.canonicalPath == updatesModuleFile.canonicalPath) continue
            val text = file.readText()
            assertFalse("Duplicate AppReleaseNotesProvider in ${file.name}", text.contains("object AppReleaseNotesProvider"))
            assertFalse("Duplicate AppUpdatesFragment in ${file.name}", text.contains("class AppUpdatesFragment"))
            assertFalse("Duplicate AppUpdatesFeatureEntry in ${file.name}", text.contains("class AppUpdatesFeatureEntry"))
        }
    }
}
