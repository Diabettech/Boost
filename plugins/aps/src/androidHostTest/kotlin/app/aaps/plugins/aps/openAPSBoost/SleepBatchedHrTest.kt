package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.HR
import app.aaps.plugins.aps.openAPSBoost.SleepStateDetector.SleepState
import app.aaps.plugins.aps.openAPSBoost.SleepStateDetector.State
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * A watch that sends one-minute HR samples in a batch every 5 minutes, 11 s after the loop runs (seen on
 * a Garmin in December 2026). When the detector runs, the newest sample is 5 min 38 s old. A 5-min HR
 * window is then always empty, the feed still counts as reliable, so neither the HR rule nor the drought
 * rule can start sleep. The plugin passes 10 min from 6.4.1. Night 23:00 to 07:00, HR 55 at rest 60, no steps.
 */
class SleepBatchedHrTest {

    private val MIN = 60_000L
    private val T0 = 1_000_000_000_000L - 1_000_000_000_000L % MIN + 38_000L   // cycles at :38 s
    private val START_MIN = 23 * 60

    /** One-minute samples up to the last minute mark at least 5 min 38 s before [now]. */
    private fun storedSamples(now: Long): List<HR> {
        val newest = (now - 5 * MIN - 38_000L) / MIN * MIN
        return (0 until 30).map { HR(duration = 60_000, timestamp = newest - it * MIN, beatsPerMinute = 55.0, device = "watch") }
    }

    private fun sleepsWithin3h(hrWindowMinutes: Int): Boolean {
        var state = State()
        for (c in 0 until 36) {
            val now = T0 + c * 5 * MIN
            state = SleepStateDetector.evaluate(
                state, SleepStateDetector.Inputs(
                    nowMs = now, minuteOfDay = ((START_MIN + c * 5) % 1440), hrReadings = storedSamples(now),
                    hrWindowMinutes = hrWindowMinutes, hrResting = 60, stepsLast15Min = 0, mlMealLikely = null,
                    nightStartMin = 23 * 60, nightEndMin = 7 * 60, stepsToday = 3000,
                    cycleSpacingMinutes = 5.0, hrFeedPresent = true
                )
            ).newState
            if (state.state == SleepState.SLEEPING) return true
        }
        return false
    }

    @Test fun `a 5-min HR window never confirms sleep with a late batch`() {
        assertThat(sleepsWithin3h(hrWindowMinutes = 5)).isFalse()
    }

    @Test fun `a 10-min HR window confirms sleep with the same batches`() {
        assertThat(sleepsWithin3h(hrWindowMinutes = 10)).isTrue()
    }
}
