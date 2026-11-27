package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.TT
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.boostRecoveryTtActive
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.highTtSwitchesBoostOff
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.recoveryTtRateCap
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.recoveryTtSmbCap
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.smbAllowedWithHighTt
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * 2026-11-24. Boost's own post-exercise recovery target used to switch Boost off like any high
 * target, so the recovery window gave no Boost dose and, with SMB at high targets off, no SMB at all.
 * The reduced recovery dose then applied only after the target was gone. Now Boost's own target,
 * inside its window, keeps Boost on at the recovery scale. Every other high target still switches
 * Boost off.
 */
class BoostRecoveryTtDosingTest {
    private val start = 1_790_000_000_000L
    private val windowEnd = start + 2 * 3_600_000L
    private val normalTarget = 99.0

    private fun active(
        enabled: Boolean = true,
        now: Long = start + 60_000L,
        ttStart: Long? = start,
        reason: TT.Reason? = TT.Reason.ACTIVITY,
        boostStart: Long? = start,
    ) = boostRecoveryTtActive(enabled, now, windowEnd, ttStart, reason, boostStart)

    @Test fun `Boost's own recovery target inside its window is active`() {
        assertThat(active()).isTrue()
    }

    @Test fun `a user's target, recovery off, or a closed window are not`() {
        assertThat(active(ttStart = start + 60_000L)).isFalse() // user's Activity target
        assertThat(active(boostStart = null)).isFalse() // after an app restart
        assertThat(active(reason = TT.Reason.CUSTOM)).isFalse()
        assertThat(active(enabled = false)).isFalse()
        assertThat(active(now = windowEnd)).isFalse()
        assertThat(active(ttStart = null, reason = null)).isFalse() // no target
    }

    @Test fun `Boost's recovery target does not switch Boost off`() {
        assertThat(highTtSwitchesBoostOff(true, false, 144.0, normalTarget, boostRecoveryTtActive = true)).isFalse()
    }

    @Test fun `any other high target still switches Boost off`() {
        assertThat(highTtSwitchesBoostOff(true, false, 144.0, normalTarget, boostRecoveryTtActive = false)).isTrue()
    }

    @Test fun `the existing rules are unchanged`() {
        assertThat(highTtSwitchesBoostOff(true, true, 144.0, normalTarget, false)).isFalse() // allowed with high TT
        assertThat(highTtSwitchesBoostOff(true, false, 99.0, normalTarget, false)).isFalse() // not above normal
        assertThat(highTtSwitchesBoostOff(false, false, 144.0, normalTarget, false)).isFalse() // no target
    }

    @Test fun `SMB is allowed under Boost's recovery target only while Boost is on`() {
        assertThat(smbAllowedWithHighTt(prefOn = false, boostRecoveryTtActive = true, boostActive = true)).isTrue()
        assertThat(smbAllowedWithHighTt(prefOn = false, boostRecoveryTtActive = true, boostActive = false)).isFalse()
        assertThat(smbAllowedWithHighTt(prefOn = false, boostRecoveryTtActive = false, boostActive = true)).isFalse() // user's target
        assertThat(smbAllowedWithHighTt(prefOn = true, boostRecoveryTtActive = false, boostActive = false)).isTrue() // setting on
    }

    @Test fun `every SMB under Boost's recovery target is held to the recovery cap`() {
        assertThat(recoveryTtSmbCap(2.0, boostRecoveryTtActive = true, capU = 1.0)).isEqualTo(1.0)
        assertThat(recoveryTtSmbCap(0.4, boostRecoveryTtActive = true, capU = 1.0)).isEqualTo(0.4)
        assertThat(recoveryTtSmbCap(2.0, boostRecoveryTtActive = false, capU = 1.0)).isEqualTo(2.0)
        assertThat(recoveryTtSmbCap(null, boostRecoveryTtActive = true, capU = 1.0)).isNull()
    }

    @Test fun `a temp basal above basal is scaled under Boost's recovery target`() {
        assertThat(recoveryTtRateCap(4.0, boostRecoveryTtActive = true, currentBasal = 0.8, recoveryScale = 0.5)).isWithin(1e-9).of(2.4)
        assertThat(recoveryTtRateCap(0.3, boostRecoveryTtActive = true, currentBasal = 0.8, recoveryScale = 0.5)).isEqualTo(0.3)
        assertThat(recoveryTtRateCap(4.0, boostRecoveryTtActive = false, currentBasal = 0.8, recoveryScale = 0.5)).isEqualTo(4.0)
        assertThat(recoveryTtRateCap(null, boostRecoveryTtActive = true, currentBasal = 0.8, recoveryScale = 0.5)).isNull()
    }
}
