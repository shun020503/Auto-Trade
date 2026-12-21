package com.example.mybot.core.updates

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

/**
 * Self-contained ApexQuant In-App "Cập Nhật & Sửa Lỗi" (Release Notes & Changelog) Module.
 *
 * Architectural goals:
 * - Pure-Kotlin SSOT data models ([UpdateChangeCategory], [AppUpdateItem], [AppReleaseNote]) and
 *   [AppReleaseNotesProvider] execute on pure JVM with ZERO Android runtime dependencies.
 * - Zero cross-feature imports; cleanly decoupled from all feature packages.
 * - Pluggable [AppUpdatesFeatureEntry] controlled by [FeatureFlagKey.UPDATES_LOG_ENABLED]
 *   so disabling the flag hides the entry cleanly without breaking any other feature.
 */

enum class UpdateChangeCategory(val badgeVi: String, val hexColor: String) {
    FEATURE("✨ TÍNH NĂNG MỚI", "#F0B90B"),
    FIX("🛠️ SỬA LỖI", "#0ECB81"),
    OPTIMIZATION("⚡ TỐI ƯU HÓA", "#38BDF8"),
    SECURITY("🛡️ BẢO MẬT", "#A78BFA")
}

data class AppUpdateItem(
    val category: UpdateChangeCategory,
    val titleVi: String,
    val detailVi: String
)

data class AppReleaseNote(
    val version: String,
    val dateText: String,
    val headlineVi: String,
    val isLatest: Boolean = false,
    val items: List<AppUpdateItem>
)

/**
 * Pure-Kotlin Single Source of Truth for in-app release notes & changelogs.
 * Safe to invoke directly from JVM unit tests without Robolectric or Android mocks.
 */
object AppReleaseNotesProvider {

    val releases: List<AppReleaseNote> = listOf(
        AppReleaseNote(
            version = "v5.9.0",
            dateText = "Phiên bản hiện tại",
            headlineVi = "Exness Direct Trading API, MT5 Bridge WS 150ms & Hợp nhất Lightweight Charts",
            isLatest = true,
            items = listOf(
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Đăng nhập & giao dịch trực tiếp tài khoản Exness (Song song với MT5)",
                    detailVi = "Tích hợp chính thức Exness Public Trader API (REST + WebSocket exness-ws-protocol 100–500ms, bộ ký Ed25519 chuẩn RFC-8032 & tự đồng bộ lệch đồng hồ máy chủ) dùng ngay API Key + Secret/Private Key + Account ID từ Exness Personal Area mà không cần PC hay trung gian thứ 3."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "WebSocket 150ms trên MT5 PC/VPS Bridge (/ws/mt5/ticks)",
                    detailVi = "Nâng cấp cầu nối Python MT5 đẩy giá mt5.symbol_info_tick() mỗi 150ms kết hợp REST /api/mt5/candles (mt5.copy_rates_from_pos()), giúp nến & râu nến trên app nhảy từng pip khớp bảng Market Watch MT5 Windows."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.OPTIMIZATION,
                    titleVi = "Thay thế hoàn toàn TradingView WebView công khai bằng Lightweight Charts nội bộ",
                    detailVi = "Gỡ bỏ widget s3.tradingview.com/tv.js nặng RAM và công tắc tạm dừng RAM Saver dư thừa; toàn bộ 3 sàn (Binance, Exness, MT5) chạy chung một động cơ TradingView Lightweight Charts v4.2.1 mở tức thì và mượt khi chuyển tab."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FIX,
                    titleVi = "Dọn sạch mã thừa & tinh gọn Cài Đặt MT5",
                    detailVi = "Loại bỏ hoàn toàn phần MetaApi bên thứ 3 dư thừa và các hàm/cờ không sử dụng, giúp ứng dụng nhẹ hơn, rõ ràng hơn và tuân thủ tuyệt đối chuẩn SOLID."
                )
            )
        ),
        AppReleaseNote(
            version = "v5.8.0",
            dateText = "Bản phát hành v5.8",
            headlineVi = "Real-Time MT5 Vàng/Forex, Exness MetaApi Cloud Direct & Bảo vệ SL 15 giây",
            isLatest = false,
            items = listOf(
                AppUpdateItem(
                    category = UpdateChangeCategory.FIX,
                    titleVi = "Chart MT5 Vàng (XAU/USD) & Forex chạy Real-Time mượt mà",
                    detailVi = "Tích hợp nguồn báo giá Spot BBO chuẩn tổ chức (Swissquote), stream Binance WebSocket cho Crypto trên MT5 và đồng bộ đóng/mở nến liên tục, hết tình trạng biểu đồ đứng yên."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Kết nối Exness MT5 Real qua MetaApi Cloud Direct",
                    detailVi = "Đăng nhập tài khoản Exness Real (VD: Exness-MT5Real7) ngay trên Android không cần bật máy tính Windows, song song với tùy chọn Exness PC/VPS Bridge 0ms."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FIX,
                    titleVi = "Chống lỗi độn giá ảo 100.00 & Xác nhận kéo SL về hòa 15 giây",
                    detailVi = "Loại bỏ hoàn toàn giá fallback 100.00, thêm lá chắn chống nhảy giá đột biến đơn tick và hộp thoại đếm ngược 15 giây cho phép chọn Kéo SL về hòa ngay hoặc Giữ SL cũ (hết 15s tự động kéo hòa)."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.OPTIMIZATION,
                    titleVi = "Tối ưu tối đa 2 sàn chủ lực: Binance & MetaTrader 5",
                    detailVi = "Tập trung toàn bộ hiệu năng và bộ nhớ cho Binance + MT5; mã nguồn các sàn phụ (Bybit/OKX/Bitget) được lưu trữ an toàn ngoài tiến trình biên dịch APK để tái sử dụng khi cần."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FIX,
                    titleVi = "Sửa triệt để nút \"⚡ Nạp Chuẩn Bot\"",
                    detailVi = "Phản hồi tức thì mọi lần bấm, tự làm mới kế hoạch khi cần, tự chọn chiều Long/Short, điền đủ khối lượng + SL/TP, tự cuộn tới khung đặt lệnh và hiện thông báo xác nhận rõ ràng."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.OPTIMIZATION,
                    titleVi = "Nâng cấp độ chính xác thuật toán giao dịch",
                    detailVi = "Ổn định chỉ báo chống giật râu nến, lọc coin micro-cap bơm xả bất thường, chặn vùng sideway giằng co và siết chặt chuẩn R:R tối thiểu."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Mục Cập Nhật & Sửa Lỗi ngay trong ứng dụng",
                    detailVi = "Theo dõi minh bạch toàn bộ tính năng mới và bản vá lỗi ngay dưới mục Kỹ Thuật Bot và trong Cài Đặt."
                )
            )
        ),
        AppReleaseNote(
            version = "v5.7.0",
            dateText = "Bản phát hành v5.7",
            headlineVi = "Thông báo sự kiện giao dịch độc lập, R:R trực quan & Nhận diện ApexQuant",
            isLatest = false,
            items = listOf(
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Thông báo sự kiện giao dịch độc lập & Chạy ngầm im lặng",
                    detailVi = "Tắt hoàn toàn spam cập nhật PnL liên tục; chỉ gửi thông báo khi Vào lệnh, Dời Stop-Loss hoặc Đóng lệnh với tùy chỉnh âm thanh & rung riêng ngay trong ứng dụng."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Hiển thị tỷ lệ R:R trên thẻ lệnh & Nhận diện ApexQuant",
                    detailVi = "Gắn trực tiếp chỉ số Risk:Reward lên thẻ vị thế đang mở và lịch sử giao dịch, đồng bộ bộ nhận diện thương hiệu ApexQuant chuẩn dark-terminal."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.SECURITY,
                    titleVi = "Lá chắn chống vào lệnh hàng chờ cũ (EntryFreshnessGuard)",
                    detailVi = "Tự động kiểm duyệt độ tươi của tín hiệu và mức trượt giá trước khi gửi lệnh, ngăn ngừa khớp nhầm các thiết lập đã quá hạn."
                )
            )
        ),
        AppReleaseNote(
            version = "v5.6.0",
            dateText = "Bản phát hành v5.6",
            headlineVi = "Chạy ngầm bền bỉ Android 15/16 & Lệnh thủ công chọn khung thời gian riêng",
            isLatest = false,
            items = listOf(
                AppUpdateItem(
                    category = UpdateChangeCategory.OPTIMIZATION,
                    titleVi = "Nâng cấp chạy ngầm Android 15/16 (BotGuardianService)",
                    detailVi = "Tối ưu dịch vụ chạy nền theo chuẩn Android 15/16, giữ WebSocket và hệ thống bảo vệ SL/TP, Auto-BE & Trailing SL hoạt động liên tục 24/7."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Đồng bộ biểu đồ Exness & Khung thời gian riêng cho lệnh thủ công",
                    detailVi = "Cải thiện độ mượt biểu đồ Exness và cho phép trader tùy chọn khung thời gian phân tích độc lập khi lập kế hoạch giao dịch thủ công."
                )
            )
        ),
        AppReleaseNote(
            version = "v5.5.0",
            dateText = "Bản phát hành v5.5",
            headlineVi = "Phân tích đa khung thời gian (MTF), lọc thanh khoản & Đồng bộ Cloud/VPS 24/7",
            isLatest = false,
            items = listOf(
                AppUpdateItem(
                    category = UpdateChangeCategory.FEATURE,
                    titleVi = "Phân tích đa khung thời gian (MTF) & Bộ lọc thanh khoản",
                    detailVi = "Kết hợp cấu trúc xu hướng đa khung thời gian với bộ lọc vùng thanh khoản, nâng cao chất lượng điểm vào lệnh và hạn chế tín hiệu nhiễu."
                ),
                AppUpdateItem(
                    category = UpdateChangeCategory.OPTIMIZATION,
                    titleVi = "Đồng bộ vận hành Cloud / VPS 24/7",
                    detailVi = "Hỗ trợ kết nối ổn định với trạm Cloud/VPS giúp duy trì quét tín hiệu và giám sát vị thế xuyên suốt ngay cả khi khóa màn hình."
                )
            )
        )
    )

    fun allReleases(): List<AppReleaseNote> = releases

    fun filterByCategory(category: UpdateChangeCategory?): List<AppReleaseNote> {
        if (category == null) return releases
        return releases.mapNotNull { release ->
            val matched = release.items.filter { it.category == category }
            if (matched.isEmpty()) null else release.copy(items = matched)
        }
    }

    fun latestVersion(): String =
        releases.firstOrNull { it.isLatest }?.version ?: releases.first().version

    fun totalFixCount(): Int = countByCategory(UpdateChangeCategory.FIX)

    fun totalFeatureCount(): Int = countByCategory(UpdateChangeCategory.FEATURE)

    fun totalOptimizationCount(): Int = countByCategory(UpdateChangeCategory.OPTIMIZATION)

    fun totalSecurityCount(): Int = countByCategory(UpdateChangeCategory.SECURITY)

    fun countByCategory(category: UpdateChangeCategory): Int =
        releases.sumOf { release -> release.items.count { it.category == category } }

    fun totalChangeCount(): Int =
        releases.sumOf { it.items.size }
}

/**
 * Standalone programmatic dark-theme Release Notes screen matching ApexQuant's Binance-Pro palette.
 * Zero extra layout XML bloat; features summary counters, category filter chips, and versioned cards.
 */
class AppUpdatesFragment : Fragment() {

    private data class FilterChipRef(
        val category: UpdateChangeCategory?,
        val view: TextView
    )

    private class UiRefs(
        val filterChips: List<FilterChipRef>,
        val tvFilterSummary: TextView,
        val releasesContainer: LinearLayout
    )

    private var views: UiRefs? = null
    private var selectedCategory: UpdateChangeCategory? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedName = savedInstanceState?.getString(KEY_SELECTED_CATEGORY)
        selectedCategory = savedName?.let { name ->
            UpdateChangeCategory.entries.firstOrNull { it.name == name }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SELECTED_CATEGORY, selectedCategory?.name)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density + 0.5f).toInt()

        val colorBgRoot = ContextCompat.getColor(ctx, R.color.bg_root)
        val colorBgSurface = ContextCompat.getColor(ctx, R.color.bg_surface)
        val colorBgCard = ContextCompat.getColor(ctx, R.color.bg_card)
        val colorBorderSubtle = ContextCompat.getColor(ctx, R.color.border_subtle)
        val colorGold = ContextCompat.getColor(ctx, R.color.binance_gold)
        val colorGoldDim = ContextCompat.getColor(ctx, R.color.binance_gold_dim)
        val colorBull = ContextCompat.getColor(ctx, R.color.bull_green)
        val colorInfo = ContextCompat.getColor(ctx, R.color.info_blue)
        val colorSecurity = ContextCompat.getColor(ctx, R.color.purple_ict)
        val colorTextSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        val colorTextMuted = ContextCompat.getColor(ctx, R.color.text_muted)

        fun buildRoundedDrawable(
            fill: Int,
            stroke: Int,
            radiusDp: Float = 12f,
            strokeWidthDp: Float = 1f
        ): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(strokeWidthDp), stroke)
        }

        val rootScroll = ScrollView(ctx).apply {
            setBackgroundColor(colorBgRoot)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(14f), dp(14f), dp(28f))
        }

        // 1. Hero Header Card (Version + Summary Counters)
        val headerCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = buildRoundedDrawable(
                fill = colorBgCard,
                stroke = colorGold,
                radiusDp = 14f,
                strokeWidthDp = 1.2f
            )
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        }

        val headerTopRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val headerTitleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        val tvVersionLine = TextView(ctx).apply {
            text = "${AppReleaseNotesProvider.latestVersion()} • ApexQuant"
            setTextColor(colorGold)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.02f
        }
        val tvHeaderSubtitle = TextView(ctx).apply {
            text = "Nhật ký phát hành, tính năng mới & các bản vá lỗi"
            setTextColor(colorTextSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setLineSpacing(0f, 1.2f)
        }
        headerTitleCol.addView(
            tvVersionLine,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        headerTitleCol.addView(
            tvHeaderSubtitle,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3f)
            }
        )

        val tvTotalPill = TextView(ctx).apply {
            text = "${AppReleaseNotesProvider.totalChangeCount()} thay đổi"
            setTextColor(colorGold)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            background = buildRoundedDrawable(
                fill = colorGoldDim,
                stroke = colorGold,
                radiusDp = 999f,
                strokeWidthDp = 1f
            )
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        }

        headerTopRow.addView(
            headerTitleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        )
        headerTopRow.addView(
            tvTotalPill,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        headerCard.addView(
            headerTopRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Summary counters row: Tính năng / Sửa lỗi / Tối ưu / Bảo mật (sums 100% to totalChangeCount)
        val statsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun buildStatTile(count: Int, label: String, accentColor: Int): LinearLayout {
            val tile = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = buildRoundedDrawable(
                    fill = colorBgSurface,
                    stroke = colorBorderSubtle,
                    radiusDp = 10f,
                    strokeWidthDp = 1f
                )
                setPadding(dp(6f), dp(9f), dp(6f), dp(9f))
            }
            val tvCount = TextView(ctx).apply {
                text = count.toString()
                setTextColor(accentColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }
            val tvLabel = TextView(ctx).apply {
                text = label
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
            }
            tile.addView(
                tvCount,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            tile.addView(
                tvLabel,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2f)
                }
            )
            return tile
        }

        val featureTile = buildStatTile(
            count = AppReleaseNotesProvider.totalFeatureCount(),
            label = "Tính năng",
            accentColor = colorGold
        )
        val fixTile = buildStatTile(
            count = AppReleaseNotesProvider.totalFixCount(),
            label = "Sửa lỗi",
            accentColor = colorBull
        )
        val optTile = buildStatTile(
            count = AppReleaseNotesProvider.totalOptimizationCount(),
            label = "Tối ưu",
            accentColor = colorInfo
        )
        val secTile = buildStatTile(
            count = AppReleaseNotesProvider.totalSecurityCount(),
            label = "Bảo mật",
            accentColor = colorSecurity
        )
        statsRow.addView(
            featureTile,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        )
        statsRow.addView(
            fixTile,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        )
        statsRow.addView(
            optTile,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        )
        statsRow.addView(
            secTile,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        headerCard.addView(
            statsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            }
        )

        content.addView(
            headerCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // 2. Category Filter Chips Bar
        val chipScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val chipRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val filterSpecs: List<Pair<UpdateChangeCategory?, String>> = listOf(
            null to "Tất cả (${AppReleaseNotesProvider.totalChangeCount()})",
            UpdateChangeCategory.FEATURE to "✨ Tính năng (${AppReleaseNotesProvider.totalFeatureCount()})",
            UpdateChangeCategory.FIX to "🛠️ Sửa lỗi (${AppReleaseNotesProvider.totalFixCount()})",
            UpdateChangeCategory.OPTIMIZATION to "⚡ Tối ưu (${AppReleaseNotesProvider.totalOptimizationCount()})",
            UpdateChangeCategory.SECURITY to "🛡️ Bảo mật (${AppReleaseNotesProvider.totalSecurityCount()})"
        )

        val chipRefs = ArrayList<FilterChipRef>(filterSpecs.size)
        filterSpecs.forEachIndexed { idx, (category, label) ->
            val chip = TextView(ctx).apply {
                text = label
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = dp(34f)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (selectedCategory != category) {
                        selectedCategory = category
                        renderFilteredReleases()
                    }
                }
            }
            chipRefs.add(FilterChipRef(category = category, view = chip))
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < filterSpecs.lastIndex) {
                        marginEnd = dp(8f)
                    }
                }
            )
        }

        chipScroll.addView(
            chipRow,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        content.addView(
            chipScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            }
        )

        val tvFilterSummary = TextView(ctx).apply {
            setTextColor(colorTextMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.NORMAL)
        }
        content.addView(
            tvFilterSummary,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
                bottomMargin = dp(4f)
            }
        )

        // 3. Versioned Release Cards Container
        val releasesContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(
            releasesContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        rootScroll.addView(
            content,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        views = UiRefs(
            filterChips = chipRefs,
            tvFilterSummary = tvFilterSummary,
            releasesContainer = releasesContainer
        )

        renderFilteredReleases()
        return rootScroll
    }

    override fun onDestroyView() {
        views?.filterChips?.forEach { it.view.setOnClickListener(null) }
        views = null
        super.onDestroyView()
    }

    private fun renderFilteredReleases() {
        val ui = views ?: return
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density + 0.5f).toInt()

        val colorBgSurface = ContextCompat.getColor(ctx, R.color.bg_surface)
        val colorBgCard = ContextCompat.getColor(ctx, R.color.bg_card)
        val colorBorderSubtle = ContextCompat.getColor(ctx, R.color.border_subtle)
        val colorGold = ContextCompat.getColor(ctx, R.color.binance_gold)
        val colorGoldDim = ContextCompat.getColor(ctx, R.color.binance_gold_dim)
        val colorTextPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
        val colorTextSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        val colorTextMuted = ContextCompat.getColor(ctx, R.color.text_muted)
        val colorTextOnGold = ContextCompat.getColor(ctx, R.color.text_on_gold)

        fun roundedRect(
            fill: Int,
            stroke: Int,
            radiusDp: Float,
            strokeWidthDp: Float = 1f
        ): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeWidthDp > 0f) {
                setStroke(dp(strokeWidthDp), stroke)
            }
        }

        // Update filter chip visual state
        ui.filterChips.forEach { ref ->
            val isSelected = ref.category == selectedCategory
            if (isSelected) {
                val (accent, fill) = categoryColors(ctx, ref.category)
                ref.view.background = roundedRect(
                    fill = fill,
                    stroke = accent,
                    radiusDp = 999f,
                    strokeWidthDp = 1.2f
                )
                ref.view.setTextColor(accent)
            } else {
                ref.view.background = roundedRect(
                    fill = colorBgSurface,
                    stroke = colorBorderSubtle,
                    radiusDp = 999f,
                    strokeWidthDp = 1f
                )
                ref.view.setTextColor(colorTextSecondary)
            }
        }

        val filtered = AppReleaseNotesProvider.filterByCategory(selectedCategory)
        val totalMatchedItems = filtered.sumOf { it.items.size }
        val activeCategory = selectedCategory
        ui.tvFilterSummary.text = if (activeCategory == null) {
            "Hiển thị toàn bộ $totalMatchedItems mục cập nhật trong ${filtered.size} phiên bản"
        } else {
            "Đang lọc ${activeCategory.badgeVi}: $totalMatchedItems mục trong ${filtered.size} phiên bản"
        }

        ui.releasesContainer.removeAllViews()

        if (filtered.isEmpty()) {
            val emptyView = TextView(ctx).apply {
                text = "Chưa có mục cập nhật nào thuộc danh mục này."
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                background = roundedRect(fill = colorBgCard, stroke = colorBorderSubtle, radiusDp = 12f)
                setPadding(dp(16f), dp(24f), dp(16f), dp(24f))
            }
            ui.releasesContainer.addView(
                emptyView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8f)
                }
            )
            return
        }

        filtered.forEachIndexed { releaseIdx, release ->
            val releaseCard = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = if (release.isLatest) {
                    roundedRect(
                        fill = colorBgCard,
                        stroke = colorGold,
                        radiusDp = 14f,
                        strokeWidthDp = 1.5f
                    )
                } else {
                    roundedRect(
                        fill = colorBgCard,
                        stroke = colorBorderSubtle,
                        radiusDp = 14f,
                        strokeWidthDp = 1f
                    )
                }
                setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
            }

            // Release header row: version + latest badge + date text
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val versionGroup = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvVersion = TextView(ctx).apply {
                text = release.version
                setTextColor(if (release.isLatest) colorGold else colorTextPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            }
            versionGroup.addView(
                tvVersion,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )

            if (release.isLatest) {
                val tvLatestBadge = TextView(ctx).apply {
                    text = "MỚI NHẤT"
                    setTextColor(colorTextOnGold)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTypeface(typeface, Typeface.BOLD)
                    letterSpacing = 0.04f
                    background = roundedRect(
                        fill = colorGold,
                        stroke = colorGold,
                        radiusDp = 999f,
                        strokeWidthDp = 0f
                    )
                    setPadding(dp(8f), dp(2.5f), dp(8f), dp(2.5f))
                }
                versionGroup.addView(
                    tvLatestBadge,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(8f)
                    }
                )
            } else {
                val tvCountBadge = TextView(ctx).apply {
                    text = "${release.items.size} mục"
                    setTextColor(colorTextSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    background = roundedRect(
                        fill = colorBgSurface,
                        stroke = colorBorderSubtle,
                        radiusDp = 999f,
                        strokeWidthDp = 1f
                    )
                    setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
                }
                versionGroup.addView(
                    tvCountBadge,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(8f)
                    }
                )
            }

            val tvDate = TextView(ctx).apply {
                text = release.dateText
                setTextColor(if (release.isLatest) colorGold else colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(typeface, if (release.isLatest) Typeface.BOLD else Typeface.NORMAL)
            }

            headerRow.addView(
                versionGroup,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                }
            )
            headerRow.addView(
                tvDate,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            releaseCard.addView(
                headerRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )

            // Release headline summary
            val tvHeadline = TextView(ctx).apply {
                text = release.headlineVi
                setTextColor(colorTextSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setLineSpacing(0f, 1.25f)
            }
            releaseCard.addView(
                tvHeadline,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6f)
                }
            )

            // Divider
            val divider = View(ctx).apply {
                setBackgroundColor(if (release.isLatest) colorGoldDim else colorBorderSubtle)
            }
            releaseCard.addView(
                divider,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
                    topMargin = dp(10f)
                    bottomMargin = dp(10f)
                }
            )

            // Individual change items
            release.items.forEachIndexed { itemIdx, item ->
                val (accentColor, pillBgColor) = categoryColors(ctx, item.category)

                val itemBlock = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedRect(
                        fill = colorBgSurface,
                        stroke = colorBorderSubtle,
                        radiusDp = 10f,
                        strokeWidthDp = 1f
                    )
                    setPadding(dp(11f), dp(10f), dp(11f), dp(10f))
                }

                val tvBadge = TextView(ctx).apply {
                    text = item.category.badgeVi
                    setTextColor(accentColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    letterSpacing = 0.03f
                    background = roundedRect(
                        fill = pillBgColor,
                        stroke = accentColor,
                        radiusDp = 6f,
                        strokeWidthDp = 0.8f
                    )
                    setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
                }

                val tvItemTitle = TextView(ctx).apply {
                    text = item.titleVi
                    setTextColor(colorTextPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    setLineSpacing(0f, 1.22f)
                }

                val tvItemDetail = TextView(ctx).apply {
                    text = item.detailVi
                    setTextColor(colorTextSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                    setLineSpacing(0f, 1.32f)
                }

                itemBlock.addView(
                    tvBadge,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
                itemBlock.addView(
                    tvItemTitle,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(7f)
                    }
                )
                itemBlock.addView(
                    tvItemDetail,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4f)
                    }
                )

                releaseCard.addView(
                    itemBlock,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (itemIdx > 0) {
                            topMargin = dp(8f)
                        }
                    }
                )
            }

            ui.releasesContainer.addView(
                releaseCard,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = if (releaseIdx == 0) dp(6f) else dp(12f)
                }
            )
        }
    }

    private fun categoryColors(
        context: Context,
        category: UpdateChangeCategory?
    ): Pair<Int, Int> = when (category) {
        null, UpdateChangeCategory.FEATURE ->
            ContextCompat.getColor(context, R.color.binance_gold) to
                ContextCompat.getColor(context, R.color.binance_gold_dim)
        UpdateChangeCategory.FIX ->
            ContextCompat.getColor(context, R.color.bull_green) to
                ContextCompat.getColor(context, R.color.bull_green_bg)
        UpdateChangeCategory.OPTIMIZATION ->
            ContextCompat.getColor(context, R.color.info_blue) to
                ContextCompat.getColor(context, R.color.info_blue_bg)
        UpdateChangeCategory.SECURITY ->
            ContextCompat.getColor(context, R.color.purple_ict) to
                ContextCompat.getColor(context, R.color.purple_ict_bg)
    }

    companion object {
        private const val KEY_SELECTED_CATEGORY = "selected_update_category"
    }
}

class AppUpdatesFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.UPDATES_LOG_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.drawer_updates,
        title = "🆕 Cập Nhật & Sửa Lỗi",
        iconRes = R.drawable.ic_nav_updates,
        slot = FeatureSlot.DRAWER,
        order = 12
    )

    override fun createFragment(): Fragment = AppUpdatesFragment()

    companion object {
        const val ID = "updates"
    }
}
