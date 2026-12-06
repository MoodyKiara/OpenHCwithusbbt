package io.github.gcbond.openhc.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.platform.usbbt.UsbBtManager
import io.github.gcbond.openhc.settings.BluetoothBackendMode
import io.github.gcbond.openhc.settings.WirelessPreferences

/**
 * 「连接方式」组里的外置 USB 蓝牙设置：
 * 1. 选择无线蓝牙来源（自动 / 车机自带蓝牙 / 外置 USB 蓝牙）；
 * 2. 展示当前检测到的 USB 蓝牙适配器状态、硬件 MAC、连接与配对数量；
 * 3. 提供「检测并启用外置蓝牙」「外置蓝牙自检」「清除外置配对记录」三个操作。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UsbBluetoothSettingsSection() {
    val context = LocalContext.current
    val app = context.applicationContext as? OpenHcApp
    val usbBt = app?.usbBt
    val prefs = remember(context) { WirelessPreferences(context) }
    var backendMode by remember { mutableStateOf(prefs.bluetoothBackendMode) }
    var status by remember { mutableStateOf(usbBt?.getStatus()) }
    var busy by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    val modes = BluetoothBackendMode.entries
    CardChoiceRow(
        title = stringResource(R.string.settings_usbbt_backend_title),
        summary = stringResource(R.string.settings_usbbt_backend_summary),
        options = listOf(
            CardOption(
                stringResource(R.string.settings_usbbt_mode_auto),
                stringResource(R.string.settings_usbbt_mode_auto_text),
            ),
            CardOption(
                stringResource(R.string.settings_usbbt_mode_system),
                stringResource(R.string.settings_usbbt_mode_system_text),
            ),
            CardOption(
                stringResource(R.string.settings_usbbt_mode_usb),
                stringResource(R.string.settings_usbbt_mode_usb_text),
            ),
        ),
        selected = modes.indexOf(backendMode).coerceAtLeast(0),
        description = stringResource(R.string.settings_usbbt_backend_hint),
    ) { index ->
        val next = modes[index]
        backendMode = next
        prefs.bluetoothBackendMode = next
        status = usbBt?.getStatus()
    }

    if (usbBt == null) return

    GroupRow(spacing = 8.dp) {
        RowHeader(
            title = stringResource(R.string.settings_usbbt_status_title),
            help = stringResource(R.string.settings_usbbt_status_hint),
            summary = stringResource(R.string.settings_usbbt_status_summary),
        )
        Text(
            text = formatStatusSummary(status),
            style = MaterialTheme.typography.bodySmall,
            color = if (status?.enabled == true) Palette.On else Palette.Text2,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.SegmentBackground)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(
                text = stringResource(if (busy) R.string.settings_usbbt_action_enabling else R.string.settings_usbbt_action_enable),
                kind = ActionKind.PRIMARY,
                enabled = !busy,
                onClick = {
                    busy = true
                    output = null
                    val main = Handler(Looper.getMainLooper())
                    Thread({
                        val ok = runCatching { usbBt.enable() }.getOrDefault(false)
                        val latest = usbBt.getStatus()
                        val msg = if (ok) {
                            context.getString(R.string.settings_usbbt_enable_ok, latest.localBdAddr ?: "-")
                        } else {
                            context.getString(R.string.settings_usbbt_enable_failed, latest.lastError ?: "-")
                        }
                        main.post {
                            status = latest
                            output = msg to !ok
                            busy = false
                        }
                    }, "OpenHC-UsbBtEnable").start()
                },
            )
            ActionButton(
                text = stringResource(if (busy) R.string.settings_usbbt_action_testing else R.string.settings_usbbt_action_selftest),
                enabled = !busy,
                onClick = {
                    busy = true
                    output = null
                    val main = Handler(Looper.getMainLooper())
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
                        main.post {
                            status = latest
                            output = pair
                            busy = false
                        }
                    }, "OpenHC-UsbBtSelfTest").start()
                },
            )
            ActionButton(
                text = stringResource(R.string.settings_usbbt_action_clear_keys),
                enabled = !busy && (status?.pairedCount ?: 0) > 0,
                onClick = {
                    usbBt.clearPairedPeers()
                    status = usbBt.getStatus()
                    output = context.getString(R.string.settings_usbbt_cleared_keys) to false
                },
            )
        }
        output?.let { (text, failed) ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (failed) Palette.Warn else Palette.Text2,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.SegmentBackground)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun formatStatusSummary(status: UsbBtManager.StatusInfo?): String {
    if (status == null || !status.donglePresent) {
        return stringResource(R.string.settings_usbbt_none)
    }
    return buildString {
        append(
            stringResource(
                R.string.settings_usbbt_detected,
                status.vendorLabel ?: "USB Bluetooth",
                status.vendorId ?: 0,
                status.productId ?: 0,
            ),
        )
        append('\n')
        append(
            when {
                status.enabled -> stringResource(
                    R.string.settings_usbbt_state_enabled,
                    status.localBdAddr ?: "-",
                    status.aclCount,
                    status.pairedCount,
                )
                status.awaitingPermission -> stringResource(R.string.settings_usbbt_state_awaiting_perm)
                !status.hasPermission -> stringResource(R.string.settings_usbbt_state_need_perm)
                else -> stringResource(R.string.settings_usbbt_state_standby, status.pairedCount)
            },
        )
        status.lastError?.takeIf { !status.enabled && it.isNotBlank() }?.let { err ->
            append('\n')
            append(stringResource(R.string.settings_usbbt_last_error, err))
        }
    }
}
