package com.example.mybot.core.contracts

import androidx.fragment.app.Fragment
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags

enum class FeatureSlot {
    BOTTOM_TAB,
    DRAWER
}

data class FeatureNavMeta(
    val id: String,
    val menuItemId: Int,
    val title: String,
    val iconRes: Int,
    val slot: FeatureSlot,
    val order: Int
)

/**
 * Pluggable feature descriptor registered at app startup into [FeatureRegistry].
 * Decouples the Activity shell from concrete feature Fragment classes (Open/Closed Principle).
 */
interface FeatureEntry {
    val id: String
    val flagKey: FeatureFlagKey
    val meta: FeatureNavMeta
    fun createFragment(): Fragment
}

/**
 * Pluggable first-launch Onboarding flow descriptor.
 */
interface OnboardingEntry {
    val flagKey: FeatureFlagKey
    fun isRequired(): Boolean
    fun createFragment(onCompleted: () -> Unit): Fragment
}

class FeatureRegistry(
    private val flags: FeatureFlags,
    initialEntries: List<FeatureEntry> = emptyList(),
    initialOnboardingEntry: OnboardingEntry? = null
) {
    private val lock = Any()
    private val entries = mutableListOf<FeatureEntry>().apply { addAll(initialEntries) }

    @Volatile
    private var onboardingEntry: OnboardingEntry? = initialOnboardingEntry

    fun register(
        newEntries: List<FeatureEntry>,
        onboarding: OnboardingEntry? = null
    ) = synchronized(lock) {
        entries.clear()
        entries.addAll(newEntries)
        if (onboarding != null) {
            onboardingEntry = onboarding
        }
    }

    fun registerEntry(entry: FeatureEntry) = synchronized(lock) {
        entries.removeAll { it.id == entry.id }
        entries.add(entry)
    }

    fun registerOnboarding(entry: OnboardingEntry?) = synchronized(lock) {
        onboardingEntry = entry
    }

    fun activeEntries(): List<FeatureEntry> = synchronized(lock) {
        entries
            .filter { flags.isEnabled(it.flagKey) }
            .sortedBy { it.meta.order }
    }

    fun bottomTabEntries(): List<FeatureEntry> =
        activeEntries().filter { it.meta.slot == FeatureSlot.BOTTOM_TAB }

    fun drawerEntries(): List<FeatureEntry> =
        activeEntries().filter { it.meta.slot == FeatureSlot.DRAWER }

    fun findById(id: String): FeatureEntry? =
        activeEntries().firstOrNull { it.id == id }

    fun findByMenuId(menuItemId: Int): FeatureEntry? =
        activeEntries().firstOrNull { it.meta.menuItemId == menuItemId }

    fun isEnabled(key: FeatureFlagKey): Boolean = flags.isEnabled(key)

    fun shouldShowOnboarding(): Boolean {
        val entry = onboardingEntry ?: return false
        return flags.isEnabled(entry.flagKey) && entry.isRequired()
    }

    fun createOnboardingFragment(onCompleted: () -> Unit): Fragment? {
        val entry = onboardingEntry ?: return null
        if (!flags.isEnabled(entry.flagKey)) return null
        return entry.createFragment(onCompleted)
    }
}
