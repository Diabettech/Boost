package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.TT
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.inactivityRaiseGateOpen
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.isBoostRecoveryTt
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Only the post-exercise recovery target Boost inserted keeps Boost on. A user's own Activity target
 * has the same reason, so the match is on the start time Boost recorded at insert.
 */
class BoostRecoveryTtMatchTest {

    private val boostStart = 1_790_000_000_000L

    @Test fun `Boost's own recovery target is recognised`() {
        assertThat(isBoostRecoveryTt(boostStart, TT.Reason.ACTIVITY, boostStart)).isTrue()
    }

    @Test fun `a user's Activity target is never treated as Boost's`() {
        assertThat(isBoostRecoveryTt(boostStart + 60_000L, TT.Reason.ACTIVITY, boostStart)).isFalse()
        assertThat(isBoostRecoveryTt(boostStart, TT.Reason.ACTIVITY, null)).isFalse()
    }

    @Test fun `other reasons and no target are left alone`() {
        assertThat(isBoostRecoveryTt(boostStart, TT.Reason.CUSTOM, boostStart)).isFalse()
        assertThat(isBoostRecoveryTt(boostStart, TT.Reason.HYPOGLYCEMIA, boostStart)).isFalse()
        assertThat(isBoostRecoveryTt(null, null, boostStart)).isFalse()
    }

    @Test fun `the inactivity raise stays closed for the whole recovery window`() {
        val end = boostStart + 2 * 3_600_000L
        // Boost on, target cancelled by hand: the window still closes the raise, up to its end.
        assertThat(inactivityRaiseGateOpen(true, false, true, end, false, boostStart + 60_000L)).isFalse()
        assertThat(inactivityRaiseGateOpen(true, false, true, end, false, end - 1)).isFalse()
        assertThat(inactivityRaiseGateOpen(true, false, true, end, false, end)).isTrue()
        // The cycle a bout ends in reads the window from before it opened; the bout closes the raise.
        assertThat(inactivityRaiseGateOpen(true, false, true, 0L, true, boostStart)).isFalse()
        // Boost's own target closes it; with recovery off an old window end or bout state does not.
        assertThat(inactivityRaiseGateOpen(true, true, true, end, false, boostStart)).isFalse()
        assertThat(inactivityRaiseGateOpen(true, false, false, end, true, boostStart)).isTrue()
        assertThat(inactivityRaiseGateOpen(false, false, false, 0L, false, boostStart)).isFalse()
    }
}
