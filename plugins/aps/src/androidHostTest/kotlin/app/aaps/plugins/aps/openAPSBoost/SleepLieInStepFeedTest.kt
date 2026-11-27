package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.HR
import app.aaps.plugins.aps.openAPSBoost.SleepStateDetector.SleepState
import app.aaps.plugins.aps.openAPSBoost.SleepStateDetector.State
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The lie-in hold needs steps to end early, so with no readable steps it ran to its far end, through
 * breakfast, with V6 suppressed. With
 * [SleepStateDetector.Inputs.stepsAvailable] false there is no lie-in, and SLEEPING ends at night end
 * as a boundary exit, which the wake learner ignores. The same as Trio's SleepLieInStepFeedTests.
 */
class SleepLieInStepFeedTest {

    private val MIN = 60_000L
    private val T0 = 1_000_000_000_000L
    private val NIGHT_END = 420           // 07:00
    private val LIE_IN = 120              // two hours

    private fun hrFeed(now: Long) =
        (1..15).map { k -> HR(duration = 60_000, timestamp = now - k * MIN, beatsPerMinute = 64.0, device = "test") }

    private fun at0730(stepsAvailable: Boolean) = SleepStateDetector.evaluate(
        State(state = SleepState.SLEEPING, enteredAtMs = T0 - 8 * 60 * MIN, lastFreshHrSampleMs = T0 - MIN),
        SleepStateDetector.Inputs(
            nowMs = T0, minuteOfDay = 450, hrReadings = hrFeed(T0), hrResting = 63,
            stepsLast15Min = 0, mlMealLikely = null, nightStartMin = 1380, nightEndMin = NIGHT_END,
            stepsToday = 0, sleepInStepsThreshold = 250, sleepInWindowMin = LIE_IN,
            stepsAvailable = stepsAvailable
        )
    )

    @Test fun `at 07-30 with steps unread SLEEPING ends at night end as a boundary exit`() {
        val r = at0730(stepsAvailable = false)
        assertThat(r.newState.state).isEqualTo(SleepState.AWAKE)
        assertThat(r.wakeReason).isEqualTo("boundary")
        assertThat(r.inLieIn).isFalse()
    }

    @Test fun `at 07-30 with steps read and no growth the lie-in still holds SLEEPING`() {
        val r = at0730(stepsAvailable = true)
        assertThat(r.newState.state).isEqualTo(SleepState.SLEEPING)
        assertThat(r.inLieIn).isTrue()
    }

    @Test fun `a watch row up to 30 minutes old still counts for the lie-in, an older one does not`() {
        assertThat(StepFeed.State(phoneLive = false, wearAgeMs = 13 * MIN).available).isFalse()
        assertThat(StepFeed.State(phoneLive = false, wearAgeMs = 13 * MIN).availableForLieIn).isTrue()
        assertThat(StepFeed.State(phoneLive = false, wearAgeMs = 31 * MIN).availableForLieIn).isFalse()
        assertThat(StepFeed.State(phoneLive = false, wearAgeMs = null).availableForLieIn).isFalse()
        assertThat(StepFeed.State(phoneLive = true, wearAgeMs = null).availableForLieIn).isTrue()
    }
}
