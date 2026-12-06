package io.github.gcbond.openhc.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothAddressCandidate
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.connection.UsbAutoConnect
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.platform.media.AudioPreview
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.media.DecoderCatalog
import io.github.gcbond.openhc.platform.bluetooth.BleBeacon
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.settings.AppLog
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.PcmPhoneRecord
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.settings.WiredNetworkMode
import io.github.gcbond.openhc.settings.WiredNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootOutcome
import io.github.gcbond.openhc.startup.BootRecord
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.wireless.LePairingFailure
import io.github.gcbond.openhc.wireless.LePairingRules
import io.github.gcbond.openhc.wireless.LePairingSession
import io.github.gcbond.openhc.wireless.LePairingStage
import io.github.gcbond.openhc.wireless.LePairingStatus
import io.github.gcbond.openhc.wireless.PairedPhones
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessNetworkPlan
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * 设置页：画面、方向盘按键、连接方式、启动、声音（实验）、诊断。
 *
 * android4-support 分支：从 Compose 改成原生 View。结构与原版一致：
 * 顶栏「设置」+ 生效说明 + 「返回」；宽屏两列（左：画面、方向盘按键；右：连接方式、启动、声音、诊断），窄屏一列。
 * 每次 [render] 重建整页 —— 设置项都是即时生效的，重建最简单可靠。
 */
/** 内容宽到这个值才在左边排分类目录（和 main 的 RAIL_MIN 一致）。 */
private const val RAIL_MIN = 700f

/** 设置的分类：左边目录的一项，对应一类设置。 */
private enum class SettingsCategory(val label: Int, val glyph: String) {
    PICTURE(R.string.settings_group_picture, Glyphs.Monitor),
    CONNECTION(R.string.settings_group_connection, Glyphs.Wifi),
    STARTUP(R.string.settings_boot_title, Glyphs.Power),
    AUDIO(R.string.settings_audio, Glyphs.Speaker),
    KEYS(R.string.settings_media_keys, Glyphs.Wheel),
    DIAGNOSTICS(R.string.settings_group_diagnostic, Glyphs.Document),
}

internal class SettingsView(context: Context) : ScrollView(context) {

    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var onBackAction: () -> Unit = {}
    private var renderFn: (() -> Unit)? = null
    private var pendingLePairing = false

    /** 宽屏目录里选中的那一类（页面重建时保留，不跟着 render 重置）。 */
    private var selectedCategory = SettingsCategory.PICTURE

    /** 现在是不是「左边有目录」的排法：有目录时组名不重复写（目录已经写了分类名）。 */
    private var railMode = false

    /** 「让车机连这台手机」点了以后回调给 Activity：车机主动拨这台手机。 */
    private var reconnectPhoneAction: (String) -> Unit = {}

    init {
        setBackgroundColor(Palette.Background)
        isFillViewport = true
        addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun render(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        onBack: () -> Unit,
        onReconnectPhone: (String) -> Unit = {},
        onToggleTheme: (Boolean) -> Unit = {},
    ) {
        onBackAction = onBack
        reconnectPhoneAction = onReconnectPhone
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val heightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        compactPage = heightDp < Dimens.CompactHeight
        val compact = compactPage
        val side = context.dp(if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow)
        // 内容够宽才在左边排分类目录（和 main 的 RAIL_MIN 一致）。
        val rail = widthDp - 2 * (if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow) >= RAIL_MIN
        railMode = rail

        // 重画用同一个入口：设置项改完调 rebuild() 刷新界面。
        val rebuild = {
            render(settings, systemBluetoothAddress, onReadCandidates, onBack, onReconnectPhone, onToggleTheme)
        }
        renderFn = rebuild

        root.removeAllViews()
        setBackgroundColor(Palette.Background)
        root.setPadding(side, 0, side, 0)
        root.addView(
            topBar(rail, onToggleTheme),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 10f else 18f)
            },
        )

        if (rail) {
            // 宽屏：左边分类目录，右边只显示选中的那一类。
            root.addView(
                railLayout(settings, systemBluetoothAddress, onReadCandidates, rebuild, compact),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(if (compact) 12f else 20f)
                },
            )
            return
        }

        // 窄屏：不排目录，各组从上到下排一列。
        root.addView(
            context.textView(context.getString(R.string.settings_apply_hint), sizeSp = UiType.footer(compact), color = Palette.Muted),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8f)
            },
        )
        val column = context.column()
        SettingsCategory.entries.forEachIndexed { index, category ->
            column.addView(
                categoryContent(category, settings, systemBluetoothAddress, onReadCandidates, rebuild, compact),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = context.dp(if (compact) 12f else 20f)
                },
            )
        }
        column.addView(footer(compact), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(20f)
            bottomMargin = context.dp(16f)
        })
        root.addView(column, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12f)
        })
    }

    private fun rebuild() {
        renderFn?.invoke()
    }

    /**
     * 宽屏：左边分类目录（画面、连接方式、启动、声音、方向盘按键、诊断），右边只显示选中的那一类。
     * 目录单独滚动，内容单独滚动（各自一个 ScrollView），车机屏幕矮时也能一屏看到。
     */
    private fun railLayout(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        rebuild: () -> Unit,
        compact: Boolean,
    ): View {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val nav = context.column().apply {
            setPadding(0, 0, context.dp(if (compact) 16f else 24f), 0)
        }
        SettingsCategory.entries.forEach { category ->
            nav.addView(navItem(category, category == selectedCategory, compact), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4f) })
        }
        row.addView(
            ScrollView(context).apply { addView(nav) },
            LinearLayout.LayoutParams(context.dp(if (compact) 180f else 220f), ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val content = context.column()
        content.addView(categoryContent(selectedCategory, settings, systemBluetoothAddress, onReadCandidates, rebuild, compact))
        content.addView(footer(compact), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(20f)
            bottomMargin = context.dp(16f)
        })
        row.addView(
            ScrollView(context).apply { addView(content) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    /** 目录里的一项：图标和名称，选中的那项底色高亮。 */
    private fun navItem(category: SettingsCategory, selected: Boolean, compact: Boolean): LinearLayout {
        val item = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.roundedBackground(if (selected) Palette.NavSelected else 0x00000000, 14f)
            val v = context.dp(if (compact) 12f else 15f)
            setPadding(context.dp(16f), v, context.dp(16f), v)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selectedCategory = category
                rebuild()
            }
        }
        item.addView(
            IconView(context, category.glyph, if (selected) Palette.Accent else Palette.Muted, context.dp(22f)),
            LinearLayout.LayoutParams(context.dp(22f), context.dp(22f)).apply { rightMargin = context.dp(12f) },
        )
        item.addView(
            context.textView(
                context.getString(category.label),
                sizeSp = UiType.nav(compact),
                color = if (selected) Palette.NavSelectedText else Palette.Text2,
                bold = selected,
            ).apply { maxLines = 1 },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        return item
    }

    /** 一类设置的内容（和 main 的 CategoryContent 一一对应）。 */
    private fun categoryContent(
        category: SettingsCategory,
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        rebuild: () -> Unit,
        compact: Boolean,
    ): View = when (category) {
        SettingsCategory.PICTURE -> pictureGroup(settings, rebuild, compact)
        SettingsCategory.CONNECTION -> connectionGroup(settings, systemBluetoothAddress, onReadCandidates, rebuild, compact)
        SettingsCategory.STARTUP -> bootGroup(settings, rebuild, compact)
        SettingsCategory.AUDIO -> audioGroup(rebuild, compact)
        SettingsCategory.KEYS -> mediaKeyGroup(rebuild)
        SettingsCategory.DIAGNOSTICS -> diagnosticGroup()
    }

    /**
     * 顶栏：左边「返回」和「设置」，正中深浅色切换，右边一句生效说明（窄屏放到顶栏下面）。
     */
    private fun topBar(showHint: Boolean, onToggleTheme: (Boolean) -> Unit): View {
        val back = topBarButton(context, context.getString(R.string.action_back), glyph = Glyphs.Back, onClick = { onBackAction() })
        val title = pageTitle(context, context.getString(R.string.settings_title))
        val hint = context.textView(context.getString(R.string.settings_apply_hint), sizeSp = UiType.footer(compactPage), color = Palette.Muted).apply {
            gravity = Gravity.RIGHT
            maxLines = 2
        }
        return topBar(
            context,
            start = listOf(back, title),
            end = if (showHint) listOf(hint) else emptyList(),
            onToggleTheme = onToggleTheme,
        ).apply {
            // 左边「返回」和标题之间留 16dp。
            ((getChildAt(0) as? LinearLayout)?.getChildAt(1))?.let { t ->
                (t.layoutParams as? LinearLayout.LayoutParams)?.leftMargin = context.dp(16f)
            }
        }
    }

    private fun spacer(heightDp: Int, horizontal: Boolean = false): View = View(context).apply {
        layoutParams = if (horizontal) {
            LinearLayout.LayoutParams(context.dp(heightDp.toFloat()), 1)
        } else {
            LinearLayout.LayoutParams(1, context.dp(heightDp.toFloat()))
        }
    }

    private fun footer(compact: Boolean): View =
        context.textView(
            context.getString(R.string.home_version, BuildConfig.VERSION_NAME) + "\n" + context.getString(R.string.home_tagline),
            sizeSp = if (compact) 11f else 12f,
            color = Palette.Muted,
        ).apply { gravity = Gravity.CENTER_HORIZONTAL }

    // ---------- 画面 ----------

    private fun pictureGroup(settings: AppSettings, rebuild: () -> Unit, compact: Boolean): View {
        val rows = mutableListOf<View>()

        // 帧率：自动 + 固定几档。
        val fpsValues = listOf(0) + DisplayPlan.FPS_CHOICES
        val fpsLabels = fpsValues.map {
            if (it == 0) context.getString(R.string.settings_choice_auto) else context.getString(R.string.settings_fps_fixed, it)
        }
        val videoPrefs = VideoPreferences(context)
        val softwareDecode = videoPrefs.softwareDecode
        rows += choiceRow(
            title = context.getString(R.string.settings_fps),
            options = fpsLabels,
            selected = fpsValues.indexOf(settings.fps).coerceAtLeast(0),
            description = if (softwareDecode) {
                context.getString(R.string.settings_fps_hint) + " " + context.getString(R.string.settings_fps_software_hint)
            } else {
                context.getString(R.string.settings_fps_hint)
            },
        ) { index ->
            settings.fps = fpsValues[index]
            rebuild()
        }

        // 解码方式：硬件优先 / 软件解码。硬件解不动时换软件，帧率低一点但不会把连接拖垮。
        val decodeModes = DecoderCatalog.Mode.entries
        rows += choiceRow(
            title = context.getString(R.string.settings_decode_mode),
            options = decodeModes.map {
                context.getString(
                    if (it == DecoderCatalog.Mode.AUTO) {
                        R.string.settings_decode_mode_auto
                    } else {
                        R.string.settings_decode_mode_software
                    },
                )
            },
            selected = decodeModes.indexOf(videoPrefs.decodeMode).coerceAtLeast(0),
            description = context.getString(
                if (softwareDecode) R.string.settings_decode_mode_hint_software else R.string.settings_decode_mode_hint_auto,
            ),
        ) { index ->
            videoPrefs.decodeMode = decodeModes[index]
            rebuild()
        }

        // 清晰度。
        val clarityPrefs = ClarityPreferences(context)
        val clarities = VideoClarity.entries
        rows += choiceRow(
            title = context.getString(R.string.settings_clarity),
            options = clarities.map { context.getString(clarityShort(it)) },
            selected = clarities.indexOf(clarityPrefs.clarity).coerceAtLeast(0),
            description = clarityLabel(clarityPrefs.clarity),
        ) { index ->
            clarityPrefs.clarity = clarities[index]
            rebuild()
        }

        // 界面大小：只缩小（100 / 85 / 75 / 65%）。
        val scaleValues = DisplayPlan.UI_SCALE_CHOICES
        rows += choiceRow(
            title = context.getString(R.string.settings_ui_scale),
            options = scaleValues.map { context.getString(R.string.settings_ui_scale_value, it) },
            selected = scaleValues.indexOf(settings.uiScalePercent).coerceAtLeast(0),
            description = context.getString(R.string.settings_ui_scale_hint),
        ) { index ->
            settings.uiScalePercent = scaleValues[index]
            rebuild()
        }

        // 全屏显示。
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_full_screen),
            description = context.getString(R.string.settings_full_screen_hint),
            checked = settings.fullScreen,
        ) {
            settings.fullScreen = it
            rebuild()
        }

        return settingsGroup(context, context.getString(R.string.settings_group_picture), showTitle = !railMode, rows = rows)
    }

    private fun clarityShort(clarity: VideoClarity): Int = when (clarity) {
        VideoClarity.STANDARD -> R.string.settings_clarity_standard_short
        VideoClarity.HIGH -> R.string.settings_clarity_high_short
        VideoClarity.HIGHEST -> R.string.settings_clarity_highest_short
    }

    private fun clarityLabel(clarity: VideoClarity): String {
        val mbps = (clarity.bitrate ?: 0) / 1_000_000
        return when (clarity) {
            VideoClarity.STANDARD -> context.getString(R.string.settings_clarity_standard)
            VideoClarity.HIGH -> context.getString(R.string.settings_clarity_high, mbps)
            VideoClarity.HIGHEST -> context.getString(R.string.settings_clarity_highest, mbps)
        }
    }

    /** 一行标题 + 说明 + 一排分段选项。 */
    private fun choiceRow(
        title: String,
        options: List<String>,
        selected: Int,
        description: String?,
        onSelect: (Int) -> Unit,
    ): View {
        val inner = context.column()
        inner.addView(context.textView(title, sizeSp = 15f))
        if (description != null) {
            inner.addView(context.textView(description, sizeSp = 13f, color = Palette.Muted).apply {
                setPadding(0, context.dp(3f), 0, 0)
            })
        }
        inner.addView(segmented(context, options, selected, onSelect), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(8f) })
        // 行内边距和 settingsRow 一致：自绘的行（分段选择、地址、声道等）文字左边界才对得上。
        return inner.apply { rowPadding(context) }
    }

    // ---------- 方向盘按键 ----------

    private fun mediaKeyGroup(rebuild: () -> Unit): View {
        val prefs = MediaKeyPreferences(context)
        val row = switchRow(
            context = context,
            title = context.getString(R.string.settings_media_keys_enabled),
            description = context.getString(R.string.settings_media_keys_hint),
            checked = prefs.enabled,
        ) {
            prefs.enabled = it
            rebuild()
        }
        return settingsGroup(context, context.getString(R.string.settings_media_keys), showTitle = !railMode, rows = listOf(row))
    }

    // ---------- 连接方式 ----------

    private fun connectionGroup(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        rebuild: () -> Unit,
        compact: Boolean,
    ): View {
        val wirelessPrefs = WirelessPreferences(context)
        val rows = mutableListOf<View>()

        // 只用数据线连接。
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_wireless_wired_only),
            description = context.getString(R.string.settings_wireless_wired_only_hint),
            checked = wirelessPrefs.wiredOnly,
        ) { value ->
            wirelessPrefs.wiredOnly = value
            (context.applicationContext as? io.github.gcbond.openhc.OpenHcApp)?.wireless?.onWiredOnlyChanged()
            rebuild()
        }

        // 首页显示「快速回连」（默认开）。
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_wireless_quick_connect),
            description = context.getString(R.string.settings_wireless_quick_connect_hint),
            checked = wirelessPrefs.quickConnect,
        ) { value ->
            wirelessPrefs.quickConnect = value
            rebuild()
        }

        // 车机蓝牙地址。
        rows += bluetoothAddressRow(settings, systemBluetoothAddress, onReadCandidates, rebuild)

        // 外置 USB 蓝牙后端选择、适配器状态与自检。
        rows += buildUsbBluetoothRows(context, wirelessPrefs, rebuild)

        // 车机主动去连手机（RFCOMM 客户端方向）：车机不让开蓝牙服务端时唯一的连法。
        rows += reconnectPhoneRow()

        // 补全手机蓝牙配对。
        rows += settingsRow(
            context,
            context.getString(R.string.settings_le_pair),
            context.getString(R.string.settings_le_pair_hint),
            actionButton(context, context.getString(R.string.settings_le_pair_value)) { openLePairingDialog() },
        )

        // 插线时不再弹窗。
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_usb_auto),
            description = context.getString(
                if (UsbAutoConnect.isEnabled(context)) R.string.settings_usb_auto_hint_on else R.string.settings_usb_auto_hint_off,
            ),
            checked = UsbAutoConnect.isEnabled(context),
        ) { value ->
            UsbAutoConnect.setEnabled(context, value)
            rebuild()
        }

        // 退出后恢复车机 WiFi。
        val netPrefs = WirelessNetworkPreferences(context)
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_wireless_restore),
            description = context.getString(R.string.settings_wireless_restore_hint),
            checked = netPrefs.restoreWifiOnExit,
        ) { value ->
            netPrefs.restoreWifiOnExit = value
            rebuild()
        }

        // 有线连接方式：自动 / 总是 TUN / 总是用户态协议栈（默认自动，保持老行为）。
        rows += wiredModeRow(rebuild)

        // 无线方式：车机开热点 / 5 GHz 直连 / 车机自带热点（三选，和 main 一致）。
        rows += wirelessModeRow(wirelessPrefs, rebuild)

        return settingsGroup(context, context.getString(R.string.settings_group_connection), showTitle = !railMode, rows = rows)
    }

    /**
     * 有线连接方式：自动 / 总是 TUN / 总是用户态协议栈。默认「自动」保持老行为（有 VPN 授权走 TUN，没有降级）。
     * 车机上常开代理（Clash 之类）时选「用户态协议栈」，两者不抢 VPN。下次有线连接生效。
     */
    private fun wiredModeRow(rebuild: () -> Unit): View {
        val prefs = WiredNetworkPreferences(context)
        val modes = WiredNetworkMode.entries
        val labels = listOf(
            context.getString(R.string.settings_wired_mode_auto),
            context.getString(R.string.settings_wired_mode_tun),
            context.getString(R.string.settings_wired_mode_user_stack),
        )
        val selected = modes.indexOf(prefs.mode).coerceAtLeast(0)
        val vpnGranted = VpnConsent.isGranted(context)
        // 「自动」时把这次会走哪条路直接写出来，车主不用去猜自己的授权状态。
        val autoNote = context.getString(
            R.string.settings_wired_mode_note_auto,
            context.getString(
                if (vpnGranted) R.string.settings_wired_mode_tun else R.string.settings_wired_mode_user_stack,
            ),
        )
        return cardChoiceRow(
            context = context,
            title = context.getString(R.string.settings_wired_mode),
            options = listOf(
                CardOption(context.getString(R.string.settings_wired_mode_auto), autoNote),
                CardOption(
                    context.getString(R.string.settings_wired_mode_tun),
                    context.getString(R.string.settings_wired_mode_note_tun),
                ),
                CardOption(
                    context.getString(R.string.settings_wired_mode_user_stack),
                    context.getString(R.string.settings_wired_mode_note_user_stack),
                ),
            ),
            selected = selected,
            description = context.getString(R.string.settings_wired_mode_hint),
        ) { index ->
            prefs.mode = modes[index]
            rebuild()
        }
    }

    /**
     * 无线方式（和 main 的三选卡片一致）：车机开热点 / 5 GHz 直连 / 车机自带热点。三项互斥，选中的那一项
     * 下面展开它自己的设置。下次无线连接生效。
     */
    private fun wirelessModeRow(wirelessPrefs: WirelessPreferences, rebuild: () -> Unit): View {
        val selected = when {
            wirelessPrefs.carHotspot -> 2
            wirelessPrefs.wifiDirect -> 1
            else -> 0
        }
        val options = listOf(
            CardOption(
                context.getString(R.string.settings_wireless_mode_hotspot),
                context.getString(R.string.settings_wireless_mode_hotspot_text),
            ),
            CardOption(
                context.getString(R.string.settings_wireless_mode_direct),
                context.getString(R.string.settings_wireless_mode_direct_text),
                tag = context.getString(R.string.settings_tag_experimental),
            ),
            CardOption(
                context.getString(R.string.settings_wireless_mode_car),
                context.getString(R.string.settings_wireless_mode_car_text),
                tag = context.getString(R.string.settings_tag_experimental),
            ),
        )
        return cardChoiceRow(
            context = context,
            title = context.getString(R.string.settings_wireless_mode),
            options = options,
            selected = selected,
            description = context.getString(R.string.settings_wireless_mode_hint),
            detail = { index ->
                when (index) {
                    1 -> detailNote(context, context.getString(R.string.settings_wireless_mode_direct_note))
                    2 -> carHotspotFields(wirelessPrefs, rebuild)
                    else -> null
                }
            },
        ) { index ->
            // 三项互斥：选一个就把另外两个关掉。
            wirelessPrefs.wifiDirect = index == 1
            wirelessPrefs.carHotspot = index == 2
            rebuild()
        }
    }

    /**
     * 「车机自带热点」选中时展开的设置：热点名 / 密码 / 频段。开着这一项时 OpenHC 不再自己开热点，
     * 用车主在车机设置里开好的那个。安卓 4.x～7.x 上反射调 setWifiApEnabled 成功率低，这条路最稳。
     */
    private fun carHotspotFields(wirelessPrefs: WirelessPreferences, rebuild: () -> Unit): View {
        val inner = context.column()
        inner.addView(detailNote(context, context.getString(R.string.settings_wireless_mode_car_note)))

        val nameInput = EditText(context).apply {
            hint = context.getString(R.string.settings_car_hotspot_name)
            setText(wirelessPrefs.carHotspotName)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setTextColor(Palette.Text)
            setHintTextColor(Palette.Muted)
        }
        val passwordInput = EditText(context).apply {
            hint = context.getString(R.string.settings_car_hotspot_password)
            setText(wirelessPrefs.carHotspotPassword)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setTextColor(Palette.Text)
            setHintTextColor(Palette.Muted)
        }
        inner.addView(nameInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(14f)
            rightMargin = context.dp(14f)
        })
        inner.addView(passwordInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(14f)
            rightMargin = context.dp(14f)
            topMargin = context.dp(6f)
        })

        val saveRow = context.row()
        saveRow.addView(actionButton(context, context.getString(R.string.settings_car_hotspot_save)) {
            val name = nameInput.text.toString().trim()
            val password = passwordInput.text.toString()
            if (name.isEmpty() || password.isEmpty()) {
                Toast.makeText(context, R.string.settings_car_hotspot_save, Toast.LENGTH_SHORT).show()
            } else {
                wirelessPrefs.carHotspotName = name
                wirelessPrefs.carHotspotPassword = password
                Toast.makeText(context, R.string.settings_car_hotspot_saved, Toast.LENGTH_SHORT).show()
                rebuild()
            }
        })
        inner.addView(saveRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(14f)
            topMargin = context.dp(8f)
        })

        inner.addView(
            switchRow(
                context,
                context.getString(R.string.settings_car_hotspot_5g),
                null,
                wirelessPrefs.carHotspotFiveGhz,
            ) { value -> wirelessPrefs.carHotspotFiveGhz = value },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6f)
            },
        )
        return inner
    }

    /** 车机蓝牙地址：显示当前值 + 来源；点开展开手动填写、保存、清除、自动读取。 */
    private fun bluetoothAddressRow(
        settings: AppSettings,
        systemBluetoothAddress: String?,
        onReadCandidates: () -> List<BluetoothAddressCandidate>,
        rebuild: () -> Unit,
    ): View {
        val savedManual = settings.manualBluetoothAddress
        val current = BluetoothAddressPolicy.choose(systemBluetoothAddress, savedManual)
        val address = current.address

        val inner = context.column()
        val titleRow = context.row()
        titleRow.addView(
            context.column().apply {
                addView(context.textView(context.getString(R.string.settings_bt), sizeSp = 15f))
                addView(
                    context.textView(address ?: context.getString(R.string.settings_bt_value_missing), sizeSp = 14f, color = if (address == null) Palette.Warn else Palette.Text).apply {
                        setPadding(0, context.dp(2f), 0, 0)
                    },
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        inner.addView(titleRow)

        val source = when (current.source) {
            BluetoothSource.SYSTEM_PROPERTY -> context.getString(R.string.settings_bt_current_property, address ?: "")
            BluetoothSource.MANUAL -> context.getString(R.string.settings_bt_current_manual, address ?: "")
            BluetoothSource.USB_DONGLE -> context.getString(R.string.settings_bt_current_usb_dongle, address ?: "")
            BluetoothSource.UNAVAILABLE -> context.getString(R.string.settings_bt_current_unavailable)
        }
        inner.addView(context.textView(source + "\n" + context.getString(R.string.settings_bt_hint), sizeSp = 12f, color = Palette.Muted).apply {
            setPadding(0, context.dp(4f), 0, 0)
        })

        // 手动填写。
        val input = EditText(context).apply {
            hint = context.getString(R.string.settings_bt_manual_label)
            setText(savedManual ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(17))
            setSingleLine(true)
            setTextColor(Palette.Text)
            setHintTextColor(Palette.Muted)
        }
        inner.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })

        val buttonRow = context.row()
        buttonRow.addView(actionButton(context, context.getString(R.string.action_save)) {
            val normalized = BluetoothAddressPolicy.normalize(input.text.toString())
            if (normalized != null) {
                settings.manualBluetoothAddress = normalized
                rebuild()
            } else {
                Toast.makeText(context, R.string.settings_bt_invalid, Toast.LENGTH_SHORT).show()
            }
        })
        buttonRow.addView(actionButton(context, context.getString(R.string.action_clear)) {
            settings.manualBluetoothAddress = null
            rebuild()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(12f)
        })
        buttonRow.addView(actionButton(context, context.getString(R.string.action_read_bt_address)) {
            val found = onReadCandidates()
            if (found.isEmpty()) {
                Toast.makeText(context, R.string.settings_bt_read_not_found, Toast.LENGTH_LONG).show()
            } else {
                // 列出所有候选值让车主对着「关于本机」挑。
                showCandidates(found, input)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(12f)
        })
        inner.addView(buttonRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })
        // 行内边距和 settingsRow 一致：自绘的行（分段选择、地址、声道等）文字左边界才对得上。
        return inner.apply { rowPadding(context) }
    }

    /**
     * 「车机主动连接」：车机主动去连手机的蓝牙控制服务（RFCOMM 客户端方向）。
     *
     * 给开不了蓝牙服务端的车机用（有些车机拒绝 listenUsingInsecureRfcommWithServiceRecord，扫码那条路走不通）。
     * 点开列出车机蓝牙里已配对的手机让车主选，也可以手填蓝牙地址；点了马上拨，不看「连成功过的手机」记录。
     */
    private fun reconnectPhoneRow(): View {
        return settingsRow(
            context,
            context.getString(R.string.settings_reconnect_phone),
            context.getString(R.string.settings_reconnect_phone_hint),
            actionButton(context, context.getString(R.string.settings_reconnect_phone_value)) { showReconnectPhoneDialog() },
        )
    }

    private fun showReconnectPhoneDialog() {
        val inner = context.column()
        inner.addView(
            context.textView(context.getString(R.string.settings_reconnect_phone_dialog_hint), sizeSp = 13f, color = Palette.Muted),
        )

        // 对话框要先建出来：点手机时要先关掉它，否则它会盖在首页上，车主看不到连接进度和连接码。
        var dialog: android.app.AlertDialog? = null
        fun dial(address: String) {
            dialog?.dismiss()
            dialFromDialog(address)
        }

        val paired = PairedPhones.list(context)
        val listBox = context.column()
        if (paired.isEmpty()) {
            listBox.addView(
                context.textView(context.getString(R.string.settings_reconnect_phone_none), sizeSp = 13f, color = Palette.Warn).apply {
                    setPadding(0, context.dp(8f), 0, 0)
                },
            )
        } else {
            paired.forEach { phone ->
                listBox.addView(
                    context.textView("${phone.name}\n${phone.address}", sizeSp = 14f).apply {
                        setPadding(context.dp(4f), context.dp(9f), context.dp(4f), context.dp(9f))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { dial(phone.address) }
                    },
                )
            }
        }
        // 列表高度按内容算：手机多才需要滚动，没配对时别让空列表占满屏幕把手填地址挤出可视区。
        val listHeight = if (paired.isEmpty()) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            minOf(context.dp(220f), context.dp(56f) * paired.size + context.dp(8f))
        }
        inner.addView(ScrollView(context).apply {
            addView(listBox)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight)
        })

        // 没配对过、或列表里没有要连的那台：手填地址。
        inner.addView(context.textView(context.getString(R.string.settings_reconnect_phone_manual), sizeSp = 13f, color = Palette.Muted).apply {
            setPadding(0, context.dp(10f), 0, context.dp(4f))
        })
        val input = EditText(context).apply {
            hint = context.getString(R.string.settings_bt_manual_label)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(17))
            setSingleLine(true)
            setTextColor(Palette.Text)
            setHintTextColor(Palette.Muted)
        }
        inner.addView(input)

        val alert = android.app.AlertDialog.Builder(context)
            .setTitle(R.string.settings_reconnect_phone)
            // 不再套一层 ScrollView：里层列表自己滚，外层再滚一次在老车机上容易点不动输入框。
            .setView(inner.apply {
                setPadding(context.dp(16f), context.dp(8f), context.dp(16f), context.dp(8f))
            })
            .setPositiveButton(R.string.settings_reconnect_phone_value, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog = alert
        // 手填地址点「连接」：格式对才拨，对话框留着让车主改。
        alert.setOnShowListener {
            alert.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val normalized = BluetoothAddressPolicy.normalize(input.text.toString())
                if (normalized == null) {
                    Toast.makeText(context, R.string.settings_bt_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    dial(normalized)
                }
            }
        }
        alert.show()
    }

    private fun dialFromDialog(address: String) {
        Toast.makeText(context, context.getString(R.string.settings_reconnect_phone_dialing, PhoneLabel.of(context, address)), Toast.LENGTH_LONG).show()
        reconnectPhoneAction(address)
    }

    /** 自动读到的候选值：点一个填进输入框。 */
    private fun showCandidates(candidates: List<BluetoothAddressCandidate>, input: EditText) {
        val text = candidates.joinToString("\n") {
            context.getString(
                if (it.usable) R.string.settings_bt_candidate else R.string.settings_bt_candidate_unusable,
                it.address,
                it.source,
            )
        }
        android.app.AlertDialog.Builder(context)
            .setTitle(R.string.settings_bt_read_verify)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                candidates.firstOrNull { it.usable }?.let { input.setText(it.address) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------- 启动 ----------

    private fun bootGroup(settings: AppSettings, rebuild: () -> Unit, compact: Boolean): View {
        val rows = mutableListOf<View>()

        val enabled = BootStart.isEnabled(context)
        val silent = BootStart.isSilent(context)
        val wirelessPrefs = WirelessPreferences(context)

        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_boot),
            description = context.getString(R.string.settings_boot_hint),
            checked = enabled,
        ) { value ->
            BootStart.setEnabled(context, value)
            rebuild()
        }

        // 自动连接手机：四种模式（默认车机客户端模式，即快速回连）。
        rows += autoConnectModeRow(wirelessPrefs, rebuild)

        // 开机静默连接。
        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_boot_silent),
            description = context.getString(R.string.settings_boot_silent_hint),
            checked = silent,
        ) { value ->
            BootStart.setSilent(context, value)
            rebuild()
        }

        // 悬浮窗权限状态。
        if (BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT)) {
            if (BootStart.canDrawOverlays(context)) {
                rows += rowDescription(context, context.getString(R.string.settings_boot_overlay_granted))
            } else {
                rows += settingsRow(
                    context,
                    context.getString(R.string.settings_boot_overlay_missing),
                    null,
                    actionButton(context, context.getString(R.string.settings_boot_open_app_settings)) {
                        openFirstAvailable(listOf(BootStart.overlaySettingsIntent(context), BootStart.appDetailsIntent(context)))
                    },
                )
            }
        } else {
            rows += rowDescription(context, context.getString(R.string.settings_boot_overlay_not_needed, Build.VERSION.RELEASE))
        }

        // 自启动管理。
        val byd = BootStart.bydAutostartIntent(context)
        if (byd != null) {
            rows += settingsRow(
                context,
                context.getString(R.string.settings_boot_byd_title),
                context.getString(R.string.settings_boot_byd_note),
                actionButton(context, context.getString(R.string.settings_boot_open_byd)) {
                    openFirstAvailable(listOf(byd, BootStart.appDetailsIntent(context)))
                },
            )
        } else {
            rows += settingsRow(
                context,
                context.getString(R.string.settings_boot_autostart_title),
                context.getString(R.string.settings_boot_autostart_note),
                actionButton(context, context.getString(R.string.settings_boot_open_app_settings)) {
                    openFirstAvailable(listOf(BootStart.appDetailsIntent(context)))
                },
            )
        }

        // 上次开机的结果。
        val record = BootStart.lastRecord(context)
        if (enabled && record != null) {
            rows += rowDescription(context, lastBootText(record))
        }

        return settingsGroup(context, context.getString(R.string.settings_boot_title), showTitle = !railMode, rows = rows)
    }

    /**
     * 自动连接手机：四张卡片选一个（自动 / 车机客户端模式 / BLE 广播 / 关闭），默认车机客户端模式（快速回连）。
     * 选中的模式在应用启动、回到前台时按它自动连；「自动」按车机能不能发 BLE 广播分流。改完立即生效。
     */
    private fun autoConnectModeRow(wirelessPrefs: WirelessPreferences, rebuild: () -> Unit): View {
        val modes = AutoConnectMode.entries
        val current = wirelessPrefs.autoConnectMode
        val selected = modes.indexOf(current).coerceAtLeast(0)
        val adapter = BluetoothStatus.adapter(context)
        val bleSupported = BleBeacon.support(adapter) is BleBeacon.Support.Available
        // 「自动」这张卡把这次会走哪条路直接写出来，车主不用自己判断车机支不支持广播。
        val autoText = context.getString(
            if (bleSupported) R.string.settings_auto_mode_auto_ble else R.string.settings_auto_mode_auto_client,
        )
        return cardChoiceRow(
            context = context,
            title = context.getString(R.string.settings_auto_mode),
            options = listOf(
                CardOption(context.getString(R.string.settings_auto_mode_auto), autoText),
                CardOption(
                    context.getString(R.string.settings_auto_mode_client),
                    context.getString(R.string.settings_auto_mode_client_text),
                ),
                CardOption(
                    context.getString(R.string.settings_auto_mode_beacon),
                    context.getString(R.string.settings_auto_mode_beacon_text),
                ),
                CardOption(
                    context.getString(R.string.settings_auto_mode_off),
                    context.getString(R.string.settings_auto_mode_off_text),
                ),
            ),
            selected = selected,
            description = context.getString(R.string.settings_auto_mode_hint),
            detail = { index ->
                when (modes[index]) {
                    AutoConnectMode.CLIENT -> detailNote(context, context.getString(R.string.settings_auto_mode_client_note))
                    AutoConnectMode.BEACON -> detailNote(context, context.getString(R.string.settings_auto_mode_beacon_note))
                    AutoConnectMode.AUTO -> detailNote(context, context.getString(R.string.settings_auto_mode_auto_note))
                    AutoConnectMode.OFF -> null
                }
            },
        ) { index ->
            wirelessPrefs.autoConnectMode = modes[index]
            (context.applicationContext as? io.github.gcbond.openhc.OpenHcApp)?.wireless?.onAutoConnectChanged()
            rebuild()
        }
    }

    private fun lastBootText(record: BootRecord): String {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(record.atMillis))
        val kind = if (BootStartPolicy.isFreshBoot(record.sinceBootMillis)) {
            context.getString(R.string.settings_boot_fresh)
        } else {
            context.getString(R.string.settings_boot_resent, record.sinceBootMillis / 60_000)
        }
        val outcome = context.getString(
            when (record.outcome) {
                BootOutcome.PENDING -> R.string.settings_boot_outcome_pending
                BootOutcome.OPENED -> R.string.settings_boot_outcome_opened
                BootOutcome.COVERED -> R.string.settings_boot_outcome_covered
                BootOutcome.BLOCKED_NO_OVERLAY -> R.string.settings_boot_outcome_no_overlay
                BootOutcome.NOT_SHOWN -> R.string.settings_boot_outcome_not_shown
                BootOutcome.FAILED -> R.string.settings_boot_outcome_failed
                BootOutcome.SILENT_WIRED -> R.string.settings_boot_outcome_silent_wired
                BootOutcome.SILENT_WIRELESS -> R.string.settings_boot_outcome_silent_wireless
                BootOutcome.SILENT_STANDBY -> R.string.settings_boot_outcome_silent_standby
            },
        )
        return context.getString(R.string.settings_boot_last, time, kind, outcome)
    }

    /** 依次尝试打开几个系统页，都打不开就提示。 */
    private fun openFirstAvailable(intents: List<Intent>) {
        for (intent in intents) {
            try {
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                // 换下一个。
            } catch (e: SecurityException) {
                // 同上。
            }
        }
        Toast.makeText(context, R.string.settings_boot_no_settings_page, Toast.LENGTH_LONG).show()
    }

    // ---------- 声音（实验） ----------

    private fun audioGroup(rebuild: () -> Unit, compact: Boolean): View {
        val prefs = AudioPreferences(context)
        val rows = mutableListOf<View>()

        rows += switchRow(
            context = context,
            title = context.getString(R.string.settings_audio_enabled),
            description = context.getString(R.string.settings_audio_hint),
            checked = prefs.enabled,
        ) { value ->
            prefs.enabled = value
            rebuild()
        }

        // 声音延后。
        val delays = AudioPreferences.DELAY_CHOICES
        rows += choiceRow(
            title = context.getString(R.string.settings_audio_delay),
            options = delays.map {
                if (it == 0) context.getString(R.string.settings_audio_delay_min) else context.getString(R.string.settings_audio_delay_plus, it)
            },
            selected = delays.indexOf(prefs.delayMillis).coerceAtLeast(0),
            description = context.getString(R.string.settings_audio_delay_hint),
        ) { index ->
            prefs.delayMillis = delays[index]
            rebuild()
        }

        // 导航声道、音乐声道（带试听）。
        rows += streamRow(
            title = context.getString(R.string.settings_audio_navigation_stream),
            description = context.getString(R.string.settings_audio_navigation_stream_hint),
            usage = AudioUsage.NAVIGATION,
            selected = prefs.navigationStream,
            lowLatency = prefs.lowLatency,
        ) { prefs.navigationStream = it; rebuild() }

        rows += streamRow(
            title = context.getString(R.string.settings_audio_media_stream),
            description = context.getString(R.string.settings_audio_media_stream_hint),
            usage = AudioUsage.MEDIA,
            selected = prefs.mediaStream,
            lowLatency = prefs.lowLatency,
        ) { prefs.mediaStream = it; rebuild() }

        // 已自动改用 AAC 的手机。
        val fallbacks = prefs.pcmFallbacks().records.filter { it.useAac }
        if (fallbacks.isEmpty()) {
            rows += rowDescription(context, context.getString(R.string.settings_audio_fallback_none))
        } else {
            fallbacks.forEach { record ->
                rows += settingsRow(
                    context,
                    context.getString(R.string.settings_audio_fallback_title),
                    fallbackText(record),
                    actionButton(context, context.getString(R.string.settings_audio_fallback_reset)) {
                        prefs.forgetPcmFallback(record.key)
                        rebuild()
                    },
                )
            }
        }

        return settingsGroup(context, context.getString(R.string.settings_audio), showTitle = !railMode, rows = rows)
    }

    private fun fallbackText(record: PcmPhoneRecord): String {
        val name = record.name ?: context.getString(R.string.settings_audio_fallback_unnamed)
        val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(record.updatedAtMillis))
        return context.getString(
            R.string.settings_audio_fallback_item,
            name,
            record.key.take(6),
            record.lastFailure ?: "",
            date,
        )
    }

    /** 一路声音放到哪个声道：标题/说明/「试听」+ 一排能左右滑的声道。 */
    private fun streamRow(
        title: String,
        description: String,
        usage: AudioUsage,
        selected: Int,
        lowLatency: Boolean,
        onSelect: (Int) -> Unit,
    ): View {
        val inner = context.column()
        val head = context.row()
        head.addView(
            context.column().apply {
                addView(context.textView(title, sizeSp = 15f))
                addView(context.textView(description, sizeSp = 12f, color = Palette.Muted).apply {
                    setPadding(0, context.dp(2f), 0, 0)
                })
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val note = context.textView("", sizeSp = 12f, color = Palette.Muted)
        note.visibility = View.GONE
        head.addView(actionButton(context, context.getString(R.string.settings_audio_preview)) {
            AudioPreview.play(usage, selected, lowLatency) { result ->
                AppLog.i("OpenHC-Audio", "试听${usage.label}：声道 ${AudioStreamChoice.label(result.stream)}")
                Handler(Looper.getMainLooper()).post {
                    note.text = previewText(result)
                    note.visibility = View.VISIBLE
                }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(12f)
        })
        inner.addView(head)
        inner.addView(note)

        // 声道：自动 + 1..20，横向可滑。
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            background = context.roundedBackground(Palette.SegmentBackground, 8f)
        }
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(3f), context.dp(3f), context.dp(3f), context.dp(3f))
        }
        val choices = listOf(AudioStreamChoice.AUTO) + (AudioStreamChoice.MIN..AudioStreamChoice.MAX)
        choices.forEach { value ->
            val on = value == selected
            chips.addView(
                context.textView(
                    if (value == AudioStreamChoice.AUTO) context.getString(R.string.settings_audio_stream_auto) else value.toString(),
                    sizeSp = 13f,
                    color = if (on) Palette.Text else Palette.Muted,
                    bold = on,
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(context.dp(14f), context.dp(7f), context.dp(14f), context.dp(7f))
                    if (on) background = context.roundedBackground(Palette.On, 6f)
                    isClickable = true
                    setOnClickListener { onSelect(value) }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = context.dp(2f)
                },
            )
        }
        scroll.addView(chips)
        inner.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })
        // 行内边距和 settingsRow 一致：自绘的行（分段选择、地址、声道等）文字左边界才对得上。
        return inner.apply { rowPadding(context) }
    }

    private fun previewText(result: AudioPreview.Result): String = when {
        result.error != null -> context.getString(R.string.settings_audio_preview_failed, result.error)
        result.streamRejected -> context.getString(R.string.settings_audio_preview_rejected, result.stream)
        result.stream == AudioStreamChoice.AUTO -> context.getString(R.string.settings_audio_preview_auto)
        else -> context.getString(R.string.settings_audio_preview_stream, result.stream)
    }

    // ---------- 诊断 ----------

    private fun diagnosticGroup(): View {
        // 日志总开关（默认开）。关掉后一行都不记：文件不写、logcat 也不打，投屏时省掉全部日志开销。
        // 出了问题再打开，重现一次就能拿到现场。
        val enabledRow = switchRow(
            context = context,
            title = context.getString(R.string.settings_log_enabled),
            description = context.getString(R.string.settings_log_enabled_hint),
            checked = io.github.gcbond.openhc.settings.DiagnosticLog.isEnabled(),
        ) { value ->
            io.github.gcbond.openhc.settings.DiagnosticLog.setEnabled(value)
            io.github.gcbond.openhc.platform.compat.DiagLog.enabled = value
            AppSettings(context).diagnosticLogEnabled = value
            rebuild()
        }
        val view = settingsRow(
            context,
            context.getString(R.string.settings_log_open),
            context.getString(R.string.settings_log_summary),
            actionButton(context, context.getString(R.string.settings_log_open)) { openDiagnosticLog() },
        )
        // 日志写在应用私有目录里（别的应用和文件管理器进不去），所以要给两条路把它弄出来：
        // 「导出日志」直接落到固定的 /sdcard/OpenHC/（安卓 4.1～5.1 上靠安装即授予的写权限，不依赖文件选择器）；
        // 「另存到指定目录」走系统的「另存为」，让车主自己挑（U 盘、内部存储都行）。
        val export = settingsRow(
            context,
            context.getString(R.string.settings_log_export),
            context.getString(R.string.settings_log_export_summary),
            actionButton(context, context.getString(R.string.settings_log_export)) { exportDiagnosticLog() },
        )
        val saveAs = settingsRow(
            context,
            context.getString(R.string.settings_log_save_as),
            if (io.github.gcbond.openhc.settings.LogExport.canSaveToChosenFolder(context)) {
                context.getString(R.string.settings_log_save_as_summary)
            } else {
                context.getString(R.string.settings_log_save_as_fallback_summary)
            },
            actionButton(context, context.getString(R.string.settings_log_save_as)) { saveLogToChosenFolder() },
        )
        val share = settingsRow(
            context,
            context.getString(R.string.log_share),
            context.getString(R.string.log_share_subject),
            actionButton(context, context.getString(R.string.log_share)) {
                io.github.gcbond.openhc.settings.LogExport.share(context)
            },
        )
        val bluetooth = settingsRow(
            context,
            context.getString(R.string.settings_bluetooth_test),
            context.getString(R.string.settings_bluetooth_test_summary),
            actionButton(context, context.getString(R.string.settings_bluetooth_test)) { runBluetoothTest() },
        )
        // 日志一直自动记，超过 512 KB 会自动裁掉前面一半；想自己清一遍、从头记一次时用这个。
        val clear = settingsRow(
            context,
            context.getString(R.string.settings_log_clear),
            context.getString(R.string.settings_log_clear_summary),
            actionButton(context, context.getString(R.string.settings_log_clear)) { clearDiagnosticLog() },
        )
        return settingsGroup(
            context,
            context.getString(R.string.settings_group_diagnostic),
            showTitle = !railMode,
            rows = listOf(enabledRow, view, export, saveAs, share, bluetooth, clear),
        )
    }

    /** 「清空日志」：删掉日志文件，之后重新开始记。清完给一句话说明清掉了多少。 */
    private fun clearDiagnosticLog() {
        val size = io.github.gcbond.openhc.settings.DiagnosticLog.file()?.length() ?: 0L
        io.github.gcbond.openhc.settings.DiagnosticLog.clear()
        val message = if (size <= 0L) {
            context.getString(R.string.settings_log_clear_empty)
        } else {
            context.getString(R.string.settings_log_cleared, size / 1024)
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /**
     * 蓝牙能力自检：不开连接、不连手机，直接把「开 RFCOMM 监听」这件事试一遍，看这台车机给不给开。
     * 安卓 4.4 上失败只有一句 `Error: -1`，所以要一次把几种开法和环境都试出来，结果直接显示给用户看。
     */
    private fun runBluetoothTest() {
        // 开监听、试通道号都要走系统蓝牙服务，最坏情况要几秒，放后台线程，别卡住界面。
        val handler = Handler(Looper.getMainLooper())
        Toast.makeText(context, R.string.settings_bluetooth_test_running, Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                io.github.gcbond.openhc.platform.bluetooth.RfcommListeners.selfTest(context)
            } catch (e: Exception) {
                "自检出错：${e.javaClass.simpleName}：${e.message}"
            }
            io.github.gcbond.openhc.settings.DiagnosticLog.log("OpenHC-Wireless", "蓝牙自检：$result")
            handler.post {
                android.app.AlertDialog.Builder(context)
                    .setTitle(R.string.settings_bluetooth_test)
                    .setMessage(result)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }, "OpenHC-BluetoothTest").start()
    }

    /** 「导出日志」：直接写到固定的 /sdcard/OpenHC/，不弹任何界面。 */
    private fun exportDiagnosticLog() {
        val message = io.github.gcbond.openhc.settings.LogExport.saveToLegacyDir(context)
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /**
     * 「另存到指定目录」：
     * - 系统有「另存为」界面时交给它，车主在文件选择器里自己挑；
     * - 没有时（老车机常被 ROM 裁掉）改用应用自己的目录列表，把能写的存储位置列出来让车主挑。
     * 两种情况都不偷偷改写到固定目录——车主点了「挑地方」就得真的让他挑。
     */
    private fun saveLogToChosenFolder() {
        val activity = context as? Activity
        if (activity != null && io.github.gcbond.openhc.settings.LogExport.launchSave(activity)) return
        chooseFolderAndSave()
    }

    /** 应用自带的目录选择器：没有系统文件选择器时用。 */
    private fun chooseFolderAndSave() {
        val volumes = io.github.gcbond.openhc.settings.LogExport.writableVolumes(context)
        if (volumes.isEmpty()) {
            Toast.makeText(context, R.string.settings_log_save_as_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val labels = volumes.map { "${it.label}\n${it.dir.absolutePath}" }.toTypedArray()
        android.app.AlertDialog.Builder(context)
            .setTitle(R.string.settings_log_save_as)
            .setItems(labels) { _, which ->
                val volume = volumes[which]
                Toast.makeText(
                    context,
                    io.github.gcbond.openhc.settings.LogExport.saveToVolume(context, volume),
                    Toast.LENGTH_LONG,
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openDiagnosticLog() {
        val text = try {
            io.github.gcbond.openhc.settings.DiagnosticLog.read()
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
        val scroll = ScrollView(context).apply {
            setPadding(context.dp(12f), context.dp(8f), context.dp(12f), context.dp(8f))
        }
        scroll.addView(
            context.textView(text, sizeSp = 11f, color = Palette.Text).apply {
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
            },
        )
        android.app.AlertDialog.Builder(context)
            .setTitle(R.string.settings_log_open)
            .setMessage(context.getString(R.string.settings_log_path, io.github.gcbond.openhc.settings.DiagnosticLog.location()))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.log_export) { _, _ -> exportDiagnosticLog() }
            .show()
    }

    // ---------- 补全蓝牙配对对话框 ----------

    private fun openLePairingDialog() {
        // checkSelfPermission / requestPermissions 都是 API 23 才有，走 Compat：安卓 4.1 上权限装即授予，
        // missing 会是空的，直接弹对话框。
        val missing = LePairingRules.requiredPermissions(Build.VERSION.SDK_INT).filter {
            !io.github.gcbond.openhc.compat.Compat.granted(context, it)
        }
        val activity = context as? Activity
        if (missing.isNotEmpty() && activity != null) {
            io.github.gcbond.openhc.compat.Compat.requestPermissions(activity, missing.toTypedArray(), REQ_LE_PAIRING)
            pendingLePairing = true
            return
        }
        showLePairingDialog()
    }

    fun showLePairingDialog() {
        val session = LePairingSession(context)
        val message = context.textView(context.getString(R.string.le_pair_preparing), sizeSp = 15f)
        val dialog = android.app.AlertDialog.Builder(context)
            .setTitle(R.string.le_pair_title)
            .setView(ScrollView(context).apply {
                setPadding(context.dp(16f), context.dp(8f), context.dp(16f), context.dp(8f))
                addView(message)
            })
            .setNegativeButton(R.string.le_pair_cancel) { _, _ -> session.close("对话框关了") }
            .setPositiveButton(R.string.le_pair_done) { _, _ -> session.close("对话框关了") }
            .setCancelable(false)
            .create()

        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main)
        scope.launch {
            session.status.collect { status ->
                message.text = pairingMessage(status)
                message.setTextColor(if (status.stage == LePairingStage.FAILED) Palette.Warn else Palette.Text)
            }
        }
        dialog.setOnDismissListener { session.close("对话框关了") }
        session.start()
        dialog.show()
    }

    private fun pairingMessage(status: LePairingStatus): String {
        val name = LePairingRules.PAIRING_NAME
        val detail = status.detail ?: context.getString(R.string.le_pair_reason_unknown)
        return when (status.stage) {
            LePairingStage.PREPARING -> context.getString(R.string.le_pair_preparing)
            LePairingStage.ADVERTISING -> context.getString(R.string.le_pair_advertising, name)
            LePairingStage.BONDING -> context.getString(R.string.le_pair_bonding)
            LePairingStage.PAIRED -> context.getString(R.string.le_pair_paired)
            LePairingStage.BOND_FAILED -> context.getString(R.string.le_pair_bond_failed, name)
            LePairingStage.EXPIRED -> context.getString(R.string.le_pair_expired)
            LePairingStage.FAILED -> when (status.failure) {
                LePairingFailure.NO_BLUETOOTH -> context.getString(R.string.le_pair_failed_no_bluetooth)
                LePairingFailure.BLUETOOTH_OFF -> context.getString(R.string.le_pair_failed_bluetooth_off)
                LePairingFailure.PERMISSIONS -> context.getString(R.string.le_pair_failed_permissions)
                LePairingFailure.NAME_UNKNOWN -> context.getString(R.string.le_pair_failed_name_unknown, name)
                LePairingFailure.NAME_NOT_SAVED -> context.getString(R.string.le_pair_failed_name_not_saved)
                LePairingFailure.RENAME_REFUSED -> context.getString(R.string.le_pair_failed_rename)
                LePairingFailure.GATT -> context.getString(R.string.le_pair_failed_gatt, detail)
                LePairingFailure.ADVERTISING_UNSUPPORTED -> context.getString(R.string.le_pair_failed_unsupported)
                LePairingFailure.ADVERTISING_BUSY -> context.getString(R.string.le_pair_failed_busy)
                LePairingFailure.ADVERTISING, null -> context.getString(R.string.le_pair_failed_advertising, detail)
            }
        }
    }

    /** 权限申请回来后才打开配对对话框。 */
    fun onPermissionResult() {
        if (pendingLePairing) {
            pendingLePairing = false
            showLePairingDialog()
        }
    }

    internal companion object {
        /** 「补全手机蓝牙配对」申请权限用的请求码；Activity 的 onRequestPermissionsResult 里按它回调 [onPermissionResult]。 */
        const val REQ_LE_PAIRING = 2001
    }
}
