package io.github.gcbond.openhc.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.platform.usbbt.UsbBtManager
import io.github.gcbond.openhc.settings.BluetoothBackendMode
import io.github.gcbond.openhc.settings.WirelessPreferences

/**
 * 「连接方式」组里的外置 USB 蓝牙设置（Android 4.1+ 原生 View 版本）：
 * 1. 选择无线蓝牙来源（自动 / 车机自带蓝牙 / 外置 USB 蓝牙）；
 * 2. 展示当前检测到的 USB 蓝牙适配器状态、硬件 MAC、连接与配对数量；
 * 3. 提供「检测并启用外置蓝牙」「外置蓝牙自检」「清除外置配对记录」三个操作，原位更新状态文本不丢失自检输出。
 */
internal fun buildUsbBluetoothRows(
    context: Context,
    wirelessPrefs: WirelessPreferences,
    rebuild: () -> Unit,
): List<View> {
    val rows = ArrayList<View>(2)
    val usbBt = (context.applicationContext as? OpenHcApp)?.usbBt

    val modes = BluetoothBackendMode.entries
    val selected = modes.indexOf(wirelessPrefs.bluetoothBackendMode).coerceAtLeast(0)
    rows += cardChoiceRow(
        context = context,
        title = context.getString(R.string.settings_usbbt_backend_title),
        options = listOf(
            CardOption(
                context.getString(R.string.settings_usbbt_mode_auto),
                context.getString(R.string.settings_usbbt_mode_auto_text),
            ),
            CardOption(
                context.getString(R.string.settings_usbbt_mode_system),
                context.getString(R.string.settings_usbbt_mode_system_text),
            ),
            CardOption(
                context.getString(R.string.settings_usbbt_mode_usb),
                context.getString(R.string.settings_usbbt_mode_usb_text),
            ),
        ),
        selected = selected,
        description = context.getString(R.string.settings_usbbt_backend_hint),
    ) { index ->
        wirelessPrefs.bluetoothBackendMode = modes[index]
        rebuild()
    }

    if (usbBt == null) return rows

    val mainHandler = Handler(Looper.getMainLooper())
    var busy = false

    val inner = context.column().apply { rowPadding(context) }
    inner.addView(context.textView(context.getString(R.string.settings_usbbt_status_title), sizeSp = UiType.rowTitle(compactPage), color = Palette.Text))
    inner.addView(
        context.textView(context.getString(R.string.settings_usbbt_status_summary), sizeSp = UiType.rowSummary(compactPage), color = Palette.Muted).apply {
            setPadding(0, context.dp(3f), 0, 0)
        },
    )
    inner.addView(
        context.textView(context.getString(R.string.settings_usbbt_status_hint), sizeSp = UiType.rowDesc(compactPage), color = Palette.Text2).apply {
            setPadding(0, context.dp(4f), 0, 0)
        },
    )

    val statusBox = context.textView("", sizeSp = UiType.rowNote(compactPage), color = Palette.Text2).apply {
        background = context.roundedBackground(Palette.SegmentBackground, 12f)
        setPadding(context.dp(14f), context.dp(10f), context.dp(14f), context.dp(10f))
    }
    inner.addView(
        statusBox,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        },
    )

    val outputBox = context.textView("", sizeSp = UiType.rowNote(compactPage), color = Palette.Text2).apply {
        background = context.roundedBackground(Palette.SegmentBackground, 12f)
        setPadding(context.dp(14f), context.dp(10f), context.dp(14f), context.dp(10f))
        visibility = View.GONE
    }

    lateinit var enableBtn: android.widget.TextView
    lateinit var selfTestBtn: android.widget.TextView
    lateinit var clearBtn: android.widget.TextView

    fun refreshUi(latestStatus: UsbBtManager.StatusInfo?, isBusy: Boolean, result: Pair<String, Boolean>? = null) {
        statusBox.text = formatUsbBtStatus(context, latestStatus)
        statusBox.setTextColor(if (latestStatus?.enabled == true) Palette.On else Palette.Text2)

        enableBtn.text = context.getString(if (isBusy) R.string.settings_usbbt_action_enabling else R.string.settings_usbbt_action_enable)
        selfTestBtn.text = context.getString(if (isBusy) R.string.settings_usbbt_action_testing else R.string.settings_usbbt_action_selftest)

        val enableActive = !isBusy
        val clearActive = !isBusy && (latestStatus?.pairedCount ?: 0) > 0
        for ((btn, active) in listOf(enableBtn to enableActive, selfTestBtn to enableActive, clearBtn to clearActive)) {
            btn.alpha = if (active) 1f else 0.4f
            btn.isEnabled = active
            btn.isClickable = active
            btn.isFocusable = active
        }

        if (result != null) {
            outputBox.text = result.first
            outputBox.setTextColor(if (result.second) Palette.Warn else Palette.Text2)
            outputBox.visibility = View.VISIBLE
        }
    }

    enableBtn = actionButton(context, context.getString(R.string.settings_usbbt_action_enable), kind = ActionKind.PRIMARY) {
        if (busy) return@actionButton
        busy = true
        outputBox.visibility = View.GONE
        refreshUi(usbBt.getStatus(), isBusy = true)
        Thread({
            val ok = runCatching { usbBt.enable() }.getOrDefault(false)
            val latest = usbBt.getStatus()
            val msg = if (ok) {
                context.getString(R.string.settings_usbbt_enable_ok, latest.localBdAddr ?: "-")
            } else {
                context.getString(R.string.settings_usbbt_enable_failed, latest.lastError ?: "-")
            }
            mainHandler.post {
                busy = false
                refreshUi(latest, isBusy = false, result = msg to !ok)
            }
        }, "OpenHC-UsbBtEnable").start()
    }

    selfTestBtn = actionButton(context, context.getString(R.string.settings_usbbt_action_selftest)) {
        if (busy) return@actionButton
        busy = true
        outputBox.visibility = View.GONE
        refreshUi(usbBt.getStatus(), isBusy = true)
        Thread({
            val pair = try {
                val report = usbBt.selfTest()
                val text = buildString {
                    append(report.message)
                    if (report.details.isNotEmpty()) {
                        append('\n')
                        append(report.details.joinToString("\n"))
                    }
                }
                text to !report.ok
            } catch (e: Exception) {
                context.getString(R.string.settings_usbbt_selftest_failed, e.message ?: e.javaClass.simpleName) to true
            }
            val latest = usbBt.getStatus()
            mainHandler.post {
                busy = false
                refreshUi(latest, isBusy = false, result = pair)
            }
        }, "OpenHC-UsbBtSelfTest").start()
    }

    clearBtn = actionButton(context, context.getString(R.string.settings_usbbt_action_clear_keys)) {
        if (busy) return@actionButton
        usbBt.clearPairedPeers()
        refreshUi(usbBt.getStatus(), isBusy = false, result = context.getString(R.string.settings_usbbt_cleared_keys) to false)
    }

    val widthDp = context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density
    val buttonHolder = if (widthDp >= 520f) {
        context.row().apply {
            listOf(enableBtn, selfTestBtn, clearBtn).forEachIndexed { idx, btn ->
                addView(
                    btn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) leftMargin = context.dp(10f)
                    },
                )
            }
        }
    } else {
        context.column().apply {
            listOf(enableBtn, selfTestBtn, clearBtn).forEachIndexed { idx, btn ->
                addView(
                    btn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = context.dp(8f)
                    },
                )
            }
        }
    }
    inner.addView(
        buttonHolder,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10f)
        },
    )
    inner.addView(
        outputBox,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        },
    )

    refreshUi(usbBt.getStatus(), isBusy = false)
    rows += inner
    return rows
}

private fun formatUsbBtStatus(context: Context, status: UsbBtManager.StatusInfo?): String {
    if (status == null || !status.donglePresent) {
        return context.getString(R.string.settings_usbbt_none)
    }
    return buildString {
        append(
            context.getString(
                R.string.settings_usbbt_detected,
                status.vendorLabel ?: "USB Bluetooth",
                status.vendorId ?: 0,
                status.productId ?: 0,
            ),
        )
        append('\n')
        append(
            when {
                status.enabled -> context.getString(
                    R.string.settings_usbbt_state_enabled,
                    status.localBdAddr ?: "-",
                    status.aclCount,
                    status.pairedCount,
                )
                status.awaitingPermission -> context.getString(R.string.settings_usbbt_state_awaiting_perm)
                !status.hasPermission -> context.getString(R.string.settings_usbbt_state_need_perm)
                else -> context.getString(R.string.settings_usbbt_state_standby, status.pairedCount)
            },
        )
        status.lastError?.takeIf { !status.enabled && it.isNotBlank() }?.let { err ->
            append('\n')
            append(context.getString(R.string.settings_usbbt_last_error, err))
        }
    }
}
