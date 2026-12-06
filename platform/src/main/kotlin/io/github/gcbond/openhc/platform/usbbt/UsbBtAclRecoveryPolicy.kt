package io.github.gcbond.openhc.platform.usbbt

import java.util.concurrent.atomic.AtomicInteger

/**
 * Recovery policy for HCI `Create_Connection` failures caused by `status=0x0d`
 * (Connection Rejected due to Limited Resources) on external USB Bluetooth dongles.
 *
 * Ported from DiPlay Legacy (GPL-3.0).
 */
internal class UsbBtAclRecoveryPolicy(
    private val resetThreshold: Int = DEFAULT_RESET_THRESHOLD,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    companion object {
        const val HCI_ERR_LIMITED_RESOURCES = 0x0d
        const val DEFAULT_RESET_THRESHOLD = 3
        const val DEFAULT_COOLDOWN_MS = 1_500L
    }

    sealed class Action {
        object None : Action()
        data class Cooldown(val consecutiveCount: Int, val delayMs: Long) : Action()
        data class RecoverController(val consecutiveCount: Int, val delayMs: Long) : Action()
    }

    private val consecutiveLimitedResources = AtomicInteger(0)

    fun recordSuccess() {
        consecutiveLimitedResources.set(0)
    }

    fun reset() {
        consecutiveLimitedResources.set(0)
    }

    fun recordFailure(hciStatus: Int): Action {
        if (hciStatus != HCI_ERR_LIMITED_RESOURCES) {
            consecutiveLimitedResources.set(0)
            return Action.None
        }
        val count = consecutiveLimitedResources.incrementAndGet()
        return if (count >= resetThreshold) {
            consecutiveLimitedResources.set(0)
            Action.RecoverController(consecutiveCount = count, delayMs = cooldownMs)
        } else {
            Action.Cooldown(consecutiveCount = count, delayMs = cooldownMs)
        }
    }
}
