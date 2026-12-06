package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbBtAclRecoveryPolicyTest {

    @Test
    fun `limited resources cools down twice then triggers controller recovery at threshold`() {
        val policy = UsbBtAclRecoveryPolicy(resetThreshold = 3, cooldownMs = 1_500L)

        assertEquals(
            UsbBtAclRecoveryPolicy.Action.Cooldown(consecutiveCount = 1, delayMs = 1_500L),
            policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES),
        )
        assertEquals(
            UsbBtAclRecoveryPolicy.Action.Cooldown(consecutiveCount = 2, delayMs = 1_500L),
            policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES),
        )
        assertEquals(
            UsbBtAclRecoveryPolicy.Action.RecoverController(consecutiveCount = 3, delayMs = 1_500L),
            policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES),
        )

        // Counter resets after RecoverController so subsequent cycles start from 1.
        assertEquals(
            UsbBtAclRecoveryPolicy.Action.Cooldown(consecutiveCount = 1, delayMs = 1_500L),
            policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES),
        )
    }

    @Test
    fun `other HCI failure or success resets consecutive counter`() {
        val policy = UsbBtAclRecoveryPolicy(resetThreshold = 3, cooldownMs = 1_000L)

        assertTrue(policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES) is UsbBtAclRecoveryPolicy.Action.Cooldown)
        assertEquals(UsbBtAclRecoveryPolicy.Action.None, policy.recordFailure(0x04)) // Page Timeout
        assertEquals(
            UsbBtAclRecoveryPolicy.Action.Cooldown(consecutiveCount = 1, delayMs = 1_000L),
            policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES),
        )

        policy.recordSuccess()
        assertEquals(
            UsbBtAclRecoveryPolicy.Action.Cooldown(consecutiveCount = 1, delayMs = 1_000L),
            policy.recordFailure(UsbBtAclRecoveryPolicy.HCI_ERR_LIMITED_RESOURCES),
        )
    }
}
