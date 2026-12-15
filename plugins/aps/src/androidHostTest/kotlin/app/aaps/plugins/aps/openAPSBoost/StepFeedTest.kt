package app.aaps.plugins.aps.openAPSBoost

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * F1 — step-source availability guard.
 *
 * These exercise the exact predicates calculateBoostActivity now evaluates (extracted to StepFeed
 * so they're unit-testable): a NONE feed (phone never reported this boot, no fresh wear row) must
 * suppress the INACTIVE profile drop and the steps-based sleep-in backstop — 0 steps from a dead
 * feed is "unknown", not "sedentary" — while a LIVE feed with genuinely zero steps behaves exactly
 * as before.
 */
class StepFeedTest {

    private val FRESH = WearStepSource.FRESH_MS

    // ── Feed labels + availability (RT boostSteps_feed) ─────────────────────────────────────────

    @Test fun `both feeds live - phone+wear`() {
        val s = StepFeed.State(phoneLive = true, wearAgeMs = 3 * 60_000L)
        assertThat(s.available).isTrue()
        assertThat(s.label).isEqualTo("phone+wear")
    }

    @Test fun `phone only`() {
        val s = StepFeed.State(phoneLive = true, wearAgeMs = null)
        assertThat(s.available).isTrue()
        assertThat(s.label).isEqualTo("phone")
        // stale wear doesn't count towards the label either
        assertThat(StepFeed.State(true, FRESH + 60_000L).label).isEqualTo("phone")
    }

    @Test fun `wear only`() {
        val s = StepFeed.State(phoneLive = false, wearAgeMs = FRESH)   // exactly at the window edge = fresh
        assertThat(s.available).isTrue()
        assertThat(s.label).isEqualTo("wear")
    }

    @Test fun `no feed - none`() {
        val s = StepFeed.State(phoneLive = false, wearAgeMs = null)
        assertThat(s.available).isFalse()
        assertThat(s.label).isEqualTo("none")
        val stale = StepFeed.State(phoneLive = false, wearAgeMs = FRESH + 1)
        assertThat(stale.available).isFalse()
        assertThat(stale.label).isEqualTo("none")
    }

    @Test fun `unavailable breadcrumb names the failure per feed`() {
        assertThat(StepFeed.State(false, null).unavailableNote())
            .isEqualTo("steps:UNAVAILABLE(phone=none-this-boot, wear=none)")
        assertThat(StepFeed.State(false, 47 * 60_000L).unavailableNote())
            .isEqualTo("steps:UNAVAILABLE(phone=none-this-boot, wear=stale 47m)")
    }

    // ── INACTIVE branch guard ────────────────────────────────────────────────────────────────────

    @Test fun `NONE feed - INACTIVE never fires, even at zero steps`() {
        assertThat(StepFeed.inactivityEligible(stepsAvailable = false, currentProfileSwitch = 100, recentSteps60Min = 0, inactivitySteps = 200, sleepInActive = false, asleep = false, inNightWindow = false)).isFalse()
    }

    @Test fun `LIVE feed with zero steps - INACTIVE fires as today (real sedentary unchanged)`() {
        assertThat(StepFeed.inactivityEligible(stepsAvailable = true, currentProfileSwitch = 100, recentSteps60Min = 0, inactivitySteps = 200, sleepInActive = false, asleep = false, inNightWindow = false)).isTrue()
    }

    @Test fun `LIVE feed with steps above threshold or non-100 profile - not eligible`() {
        assertThat(StepFeed.inactivityEligible(true, 100, 250, 200, false, false, false)).isFalse()
        assertThat(StepFeed.inactivityEligible(true, 80, 0, 200, false, false, false)).isFalse()
    }

    // ── Sleep-in backstop guard ──────────────────────────────────────────────────────────────────

    private val nightEnd = 1_000_000_000L
    private val sleepInMs = 2 * 3_600_000L

    @Test fun `NONE feed - sleep-in gate never engages`() {
        assertThat(StepFeed.sleepInActive(stepsAvailable = false, nowMs = nightEnd + 60_000L, windowStartMs = nightEnd, windowMs = sleepInMs, recentSteps60Min = 0, sleepInSteps = 75)).isFalse()
    }

    @Test fun `LIVE feed - sleep-in fires inside the window below threshold, as today`() {
        assertThat(StepFeed.sleepInActive(true, nightEnd + 60_000L, nightEnd, sleepInMs, 10, 75)).isTrue()
        // steps at/above threshold → awake
        assertThat(StepFeed.sleepInActive(true, nightEnd + 60_000L, nightEnd, sleepInMs, 75, 75)).isFalse()
        // outside the window (before night end / after window close) → no gate
        assertThat(StepFeed.sleepInActive(true, nightEnd - 1, nightEnd, sleepInMs, 10, 75)).isFalse()
        assertThat(StepFeed.sleepInActive(true, nightEnd + sleepInMs, nightEnd, sleepInMs, 10, 75)).isFalse()
    }

    // ── Lie-in FAILSAFE decision (false-AWAKE gap) ───────────────────────────────────────────────

    @Test fun `sleep-in window inactive - failsafe never engages regardless of detector`() {
        assertThat(StepFeed.lieInFailsafeEngages(sleepInActive = false, nightModeEnabled = true, autoBySleepActive = false, detectorSleeping = false)).isFalse()
        assertThat(StepFeed.lieInFailsafeEngages(sleepInActive = false, nightModeEnabled = true, autoBySleepActive = true, detectorSleeping = true)).isFalse()
    }

    @Test fun `auto-by-sleep OFF - failsafe engages on low steps (clock-only night mode, unchanged)`() {
        assertThat(StepFeed.lieInFailsafeEngages(sleepInActive = true, nightModeEnabled = true, autoBySleepActive = false, detectorSleeping = false)).isTrue()
        // detector state is irrelevant when auto-by-sleep is off
        assertThat(StepFeed.lieInFailsafeEngages(sleepInActive = true, nightModeEnabled = true, autoBySleepActive = false, detectorSleeping = true)).isTrue()
    }

    @Test fun `auto-by-sleep ON and detector SLEEPING - failsafe stands down (detector drives)`() {
        assertThat(StepFeed.lieInFailsafeEngages(sleepInActive = true, nightModeEnabled = true, autoBySleepActive = true, detectorSleeping = true)).isFalse()
    }

    @Test fun `auto-by-sleep ON but detector AWAKE in the lie-in window - failsafe ENGAGES (false-AWAKE gap closed)`() {
        // The regression the fix targets: a dawn false-AWAKE with the user still in bed (low 60m steps)
        // previously left BOTH protections off. Steps are ground truth → the failsafe must re-engage.
        assertThat(StepFeed.lieInFailsafeEngages(sleepInActive = true, nightModeEnabled = true, autoBySleepActive = true, detectorSleeping = false)).isTrue()
    }

    // ── sleep-in and INACTIVE must be mutually exclusive ──────────────────────────
    // A sleeping user has near-zero steps by definition, so the step test passes every night. The
    // INACTIVE branch ADDS insulin (profile 130%), so without an explicit exclusion it runs the user
    // hot until morning. Reported live: INACTIVE-130% at BG 71 and falling, during sleep-in.

    @Test
    fun `inactivity is suppressed during the morning lie-in`() {
        assertThat(
            StepFeed.inactivityEligible(
                stepsAvailable = true, currentProfileSwitch = 100, recentSteps60Min = 0,
                inactivitySteps = 500, sleepInActive = true, asleep = false
            , inNightWindow = false)
        ).isFalse()
    }

    @Test
    fun `inactivity is suppressed while the detector reports sleep`() {
        // The core night, which the lie-in window cannot reach: it opens AT night end, so before
        // dawn sleepInActive is false by construction. The detector is what covers this.
        assertThat(
            StepFeed.inactivityEligible(
                stepsAvailable = true, currentProfileSwitch = 100, recentSteps60Min = 0,
                inactivitySteps = 500, sleepInActive = false, asleep = true
            , inNightWindow = false)
        ).isFalse()
    }

    @Test
    fun `inactivity still fires for a genuinely sedentary waking user`() {
        // The raise is intended behaviour when awake and sedentary; the fix must not remove it.
        assertThat(
            StepFeed.inactivityEligible(
                stepsAvailable = true, currentProfileSwitch = 100, recentSteps60Min = 40,
                inactivitySteps = 500, sleepInActive = false, asleep = false
            , inNightWindow = false)
        ).isTrue()
    }

    @Test
    fun `the 250 to 499 step band cannot leave both protections off`() {
        // sleepInSteps ships at 250 and inactivitySteps at 500, both read from the same blended
        // count, so in this band the lie-in stands down as awake-enough while INACTIVE fires as
        // sedentary-enough. The detector closes it.
        assertThat(
            StepFeed.inactivityEligible(
                stepsAvailable = true, currentProfileSwitch = 100, recentSteps60Min = 300,
                inactivitySteps = 500, sleepInActive = false, asleep = true
            , inNightWindow = false)
        ).isFalse()
    }

    @Test
    fun `failsafe engages when night mode is off even though the detector sleeps`() {
        // isInNightSleepPeriod() returns false on its FIRST line when night mode is disabled, so the
        // detector is never consulted. Deferring to it there disarmed both protections at once.
        assertThat(
            StepFeed.lieInFailsafeEngages(
                sleepInActive = true, nightModeEnabled = false,
                autoBySleepActive = true, detectorSleeping = true
            )
        ).isTrue()
    }

    @Test
    fun `failsafe still stands down when night mode is genuinely suppressing`() {
        assertThat(
            StepFeed.lieInFailsafeEngages(
                sleepInActive = true, nightModeEnabled = true,
                autoBySleepActive = true, detectorSleeping = true
            )
        ).isFalse()
    }

    @Test
    fun `inactivity is suppressed inside the configured night window`() {
        // The point of the clock guard: this holds whatever ApsBoostNightModeEnabled
        // says, and needs no HR, no steps and no sleep detector.
        assertThat(
            StepFeed.inactivityEligible(
                stepsAvailable = true, currentProfileSwitch = 100, recentSteps60Min = 0,
                inactivitySteps = 500, sleepInActive = false, asleep = false, inNightWindow = true
            )
        ).isFalse()
    }

    @Test fun `a genuine wake this morning ends the lie-in for every reader`() {
        // Night end 07:00, learned 08:30, 4 h lie-in, threshold 30. Up at 08:15, then sitting: at 11:40 the
        // 60-min steps are 0, inside the window. Night mode and the inactivity hold read `active` too.
        val min = 60_000L
        val now = (11 * 60 + 40) * min
        fun at(lastWakeMs: Long) = StepFeed.lieIn(
            stepsAvailable = true, nowMs = now, configuredEndMs = 7 * 60 * min, learnedEndMs = (8 * 60 + 30) * min,
            sleepInMs = 4 * 60 * min, recentSteps60Min = 0, sleepInSteps = 30,
            counts = listOf(StepFeed.StepCount(now, 0, 0)), lastWakeMs = lastWakeMs
        )
        val wake = (8 * 60 + 15) * min
        assertThat(at(wake).active).isFalse()
        assertThat(at(wake).lastWakeMs).isEqualTo(wake)
        // Yesterday's wake is not this morning's (a boundary or resume-burst AWAKE stores none): still a lie-in.
        assertThat(at(wake - 24 * 60 * min).active).isTrue()
        assertThat(StepFeed.lieInFailsafeEngages(at(wake - 24 * 60 * min).active, nightModeEnabled = true,
            autoBySleepActive = true, detectorSleeping = false)).isTrue()
    }

    @Test fun `the lie-in window starts at the configured night end and ends after the learned one`() {
        val h = 3_600_000L
        // Configured 07:00, learned wake 08:58 held to 08:30 by the band, 4 h lie-in.
        val w = StepFeed.lieInWindow(configuredEndMs = 7 * h, learnedEndMs = 8 * h + h / 2, sleepInMs = 4 * h)
        assertThat(w.first).isEqualTo(7 * h)
        assertThat(w.last + 1).isEqualTo(12 * h + h / 2)
        // 07:00 to 08:30 is covered: before 6.4.1 it was not, and Boost ran with no steps there.
        val len = w.last + 1 - w.first
        for (m in listOf(0L, 45L, 89L))
            assertThat(StepFeed.sleepInActive(true, 7 * h + m * 60_000L, w.first, len, recentSteps60Min = 0, sleepInSteps = 30)).isTrue()
        assertThat(StepFeed.sleepInActive(true, 7 * h - 60_000L, w.first, len, 0, 30)).isFalse()
        // With no learned shift the window is the configured one, as before.
        assertThat(StepFeed.lieInWindow(7 * h, 7 * h, 4 * h)).isEqualTo(7 * h until 11 * h)
        // Lie-in hours of 0 turn the failsafe off, also between the configured and the learned end.
        assertThat(StepFeed.lieInWindow(7 * h, 8 * h + h / 2, 0L).isEmpty()).isTrue()
    }

    @Test fun `a lie-in morning end to end`() {
        // The field log of December 2026: night end 07:00, learned 08:30, 4 h lie-in, threshold 30. Phone
        // steps per 5 min: 69, 7, 48, 14 counted from 10:33, then none. Detector falsely AWAKE, auto-by-sleep on.
        val min = 60_000L
        val bins = mapOf(633 to 69, 638 to 7, 643 to 48, 648 to 14)   // minute of day the 5 min ends -> steps
        fun steps(nowMin: Int, span: Int) = bins.filterKeys { it in (nowMin - span + 1)..nowMin }.values.sum()
        var lastWake = 0L
        val boostOff = mutableMapOf<Int, Boolean>()
        val lieInOn = mutableMapOf<Int, Boolean>()                     // what night mode and the inactivity hold read
        for (m in (6 * 60 + 53)..(12 * 60 + 38) step 5) {
            val now = m * min
            val r = StepFeed.lieIn(
                stepsAvailable = true, nowMs = now, configuredEndMs = 7 * 60 * min, learnedEndMs = 8 * 60 * min + 30 * min,
                sleepInMs = 4 * 60 * min, recentSteps60Min = steps(m, 60), sleepInSteps = 30,
                counts = listOf(StepFeed.StepCount(now, steps(m, 15), steps(m, 60))), lastWakeMs = lastWake
            )
            lastWake = r.lastWakeMs
            lieInOn[m] = r.active
            boostOff[m] = StepFeed.lieInFailsafeEngages(r.active, nightModeEnabled = true, autoBySleepActive = true,
                detectorSleeping = false)
        }
        assertThat(boostOff[6 * 60 + 58]).isFalse()                    // the clock night window covers this
        assertThat(boostOff[7 * 60 + 3]).isTrue()                      // 6.4.0 left Boost on until 08:30
        assertThat(boostOff[8 * 60 + 28]).isTrue()
        assertThat(boostOff[10 * 60 + 28]).isTrue()
        assertThat(boostOff[10 * 60 + 33]).isFalse()                   // 69 steps clear it
        assertThat(boostOff[11 * 60 + 43]).isFalse()                   // 60-min steps 14: 6.4.0 switched Boost off again here
        assertThat(boostOff.filterKeys { it >= 10 * 60 + 33 }.values.none { it }).isTrue()
        assertThat(lieInOn[10 * 60 + 28]).isTrue()
        assertThat(lieInOn[11 * 60 + 43]).isFalse()                    // 6.4.1 put night-mode SMB rules back on here
        assertThat(lieInOn.filterKeys { it >= 10 * 60 + 33 }.values.none { it }).isTrue()
        assertThat(lastWake).isEqualTo((10 * 60 + 33) * min)           // the first clearing; later steps do not move it
    }

    @Test fun `only steps taken inside the lie-in window clear it`() {
        val min = 60_000L
        val end = 7 * 60 * min
        val win = 4 * 60 * min
        fun at(m: Long) = end + m * min
        fun cleared(nowMin: Long, vararg counts: StepFeed.StepCount, available: Boolean = true) =
            StepFeed.lieInClearedBySteps(available, at(nowMin), end, win, sleepInSteps = 30, counts = counts.toList())
        fun phone(nowMin: Long, s15: Int, s60: Int) = StepFeed.StepCount(at(nowMin), s15, s60)
        // Up at 06:00 for 300 steps, asleep again by night end: the counts still hold those steps.
        assertThat(cleared(0, phone(0, 0, 300))).isFalse()
        assertThat(cleared(59, phone(59, 0, 300))).isFalse()
        // Up at 07:00, 300 steps by 07:14, then breakfast: the 15-min count at 07:15 is all in the window.
        assertThat(cleared(15, phone(15, 300, 300))).isTrue()
        assertThat(cleared(14, phone(14, 300, 300))).isFalse()
        // Slow steps over the first hour: the 60-min count clears at 08:00.
        assertThat(cleared(60, phone(60, 10, 30))).isTrue()
        assertThat(cleared(60, phone(60, 10, 29))).isFalse()
        // A watch row is judged by its own time, not the cycle's: a 07:10 row read at 07:20 still reaches before 07:00.
        assertThat(cleared(20, phone(20, 0, 0), StepFeed.StepCount(at(10), 300, 300))).isFalse()
        assertThat(cleared(20, phone(20, 0, 0), StepFeed.StepCount(at(15), 300, 300))).isTrue()
        assertThat(cleared(120, phone(120, 300, 300), available = false)).isFalse()
        assertThat(cleared(-1, phone(-1, 300, 300))).isFalse()       // the core night
        assertThat(cleared(240, phone(240, 300, 300))).isFalse()     // the lie-in is over anyway
    }
}
