package app.aaps.plugins.aps.openAPSBoost

/**
 * StepFeed — step-source availability guard (F1).
 *
 * Boost's INACTIVE detection and the steps-based sleep-in backstop both read the phone pedometer's
 * rolling windows and treat 0 as "the user is not moving". But 0 is ALSO what a dead feed reports:
 * the hardware TYPE_STEP_COUNTER delivers nothing until its first event after boot (StepService's
 * previousStepCount stays -1 and every window reads 0), so a phone that rebooted overnight — or a
 * user whose only step source is a watch that died — was classified INACTIVE (profile lowered to
 * inactivityPct, i.e. MORE aggressive dosing) and could trip the sleep-in gate on pure absence of
 * data.
 *
 * This model makes "no data" explicit: the step feed is AVAILABLE when the phone pedometer has
 * reported at least once this boot ([StepService.feedState] == LIVE) OR the AAPS Wear watch has
 * written an SC row within [WearStepSource.FRESH_MS]. When unavailable, the caller
 * (calculateBoostActivity) must:
 *  (a) skip the INACTIVE branch (stay at 100%, activityState = "steps-unknown"),
 *  (b) skip the steps-based sleep-in backstop (the night window + HR sleep detection still
 *      protect), and
 *  (c) breadcrumb the outage into the debug reason + the `boostSteps_feed` RT field.
 * `isActive` needs no guard — false is the correct answer when steps are unknown (activity must be
 * positively evidenced).
 *
 * Pure / no I/O — unit-testable without the plugin.
 */
internal object StepFeed {

    /**
     * Snapshot of the two live-capable step feeds this cycle.
     * @param phoneLive  phone pedometer has reported this boot ([StepService.FeedState.LIVE]).
     * @param wearAgeMs  age of the newest wear SC row, or null when the SC table has none in the
     *                   queried window.
     */
    data class State(val phoneLive: Boolean, val wearAgeMs: Long?) {

        val wearFresh: Boolean get() = wearAgeMs != null && wearAgeMs <= WearStepSource.FRESH_MS

        /** At least one source is actually feeding — 0-step windows are trustworthy. */
        val available: Boolean get() = phoneLive || wearFresh

        /**
         * Steps can still end the morning lie-in. The watch side uses [WearStepSource.RESOLVE_GRACE_MS]:
         * its cadence crosses [WearStepSource.FRESH_MS] overnight, and one late row would otherwise end
         * the lie-in for good, since sleep cannot start again after night end.
         */
        val availableForLieIn: Boolean get() = phoneLive || (wearAgeMs != null && wearAgeMs <= WearStepSource.RESOLVE_GRACE_MS)

        /** RT `boostSteps_feed` value: "phone+wear" | "phone" | "wear" | "none". */
        val label: String
            get() = when {
                phoneLive && wearFresh -> "phone+wear"
                phoneLive              -> "phone"
                wearFresh              -> "wear"
                else                   -> "none"
            }

        /** Debug-reason breadcrumb for the unavailable case. */
        fun unavailableNote(): String {
            val phone = if (phoneLive) "live" else "none-this-boot"
            val wear = wearAgeMs?.let { "stale ${it / 60_000L}m" } ?: "none"
            return "steps:UNAVAILABLE(phone=$phone, wear=$wear)"
        }
    }

    /**
     * The INACTIVE branch may only fire when the feed is available — this is the exact predicate
     * calculateBoostActivity evaluates (extracted so the guard is unit-testable).
     *
     * INACTIVE raises the profile (ApsBoostInactivityPct, factory 130%), which lowers DynISF, lifts
     * basal and scales the Boost SMB tiers — it ADDS insulin. That is the intended behaviour for a
     * genuinely sedentary waking user, and is left alone here.
     *
     * It must never coincide with sleep. A sleeping user has near-zero steps by definition, so the
     * step test below is satisfied every night; without an explicit exclusion the branch reads
     * "asleep" as "sedentary" and runs the user 30% hot until morning. That was the
     * report: INACTIVE-130% at BG 71 and falling, during sleep-in.
     *
     * The exclusion is placed HERE rather than on the boostActive gate deliberately. That gate has
     * several defeat paths — ApsBoostNightModeEnabled ships false, which makes isInNightSleepPeriod()
     * return false on its first line and discards the detector entirely; and the lie-in failsafe can
     * stand down. Guarding the branch itself makes "sleep-in and INACTIVE are mutually exclusive" a
     * property of the predicate, independent of how the gate above it was configured.
     *
     * Three independent exclusions, because no one of them covers every user:
     *
     * @param sleepInActive  the morning lie-in, [LieIn.active]. Since 6.4.3 a wake ends it for the morning,
     *                       so a person who gets up and goes back to bed after night end is no longer
     *                       covered by this exclusion; the detector cannot start a sleep after the learned night end.
     * @param asleep         the sleep detector reports SLEEPING or PRE_SLEEP. Covers sleep OUTSIDE
     *                       the configured window — shift work, naps, a late night — but needs the
     *                       detector to be producing a state, which it does on roughly two thirds of
     *                       cycles in the field and not at all for some users.
     * @param inNightWindow  the configured night clock window, [NightWindow]. Read regardless of
     *                       ApsBoostNightModeEnabled, because the times are a fact about the user
     *                       while the flag is a policy about dosing. Needs no sensor at all, so it
     *                       is the one exclusion that always works, and it is what makes "INACTIVE
     *                       never fires overnight" true by default rather than by configuration.
     */
    fun inactivityEligible(
        stepsAvailable: Boolean,
        currentProfileSwitch: Int,
        recentSteps60Min: Int,
        inactivitySteps: Int,
        sleepInActive: Boolean,
        asleep: Boolean,
        inNightWindow: Boolean
    ): Boolean =
        inactivityStepsMet(stepsAvailable, currentProfileSwitch, recentSteps60Min, inactivitySteps) &&
            !sleepInActive && !asleep && !inNightWindow

    /**
     * The step half of [inactivityEligible], without the sleep exclusion. Split out so the caller can
     * tell "the user is moving" apart from "the user is sedentary because they are asleep", and
     * breadcrumb the second case instead of falling through silently.
     */
    fun inactivityStepsMet(stepsAvailable: Boolean, currentProfileSwitch: Int, recentSteps60Min: Int, inactivitySteps: Int): Boolean =
        stepsAvailable && currentProfileSwitch == 100 && recentSteps60Min < inactivitySteps

    /**
     * Steps-based sleep-in (lie-in) backstop — as above, gated on feed availability so absence of
     * step data can never read as "still in bed". Window: [windowStartMs, windowStartMs + windowMs), from
     * [lieInWindow].
     */
    fun sleepInActive(stepsAvailable: Boolean, nowMs: Long, windowStartMs: Long, windowMs: Long, recentSteps60Min: Int, sleepInSteps: Int): Boolean =
        stepsAvailable && nowMs in windowStartMs until (windowStartMs + windowMs) && recentSteps60Min < sleepInSteps

    /**
     * The lie-in failsafe's window: from the configured night end to [sleepInMs] after the learned one (the
     * configured end moved later by the learned wake), both in ms today. Empty when [sleepInMs] is 0, the
     * setting that turns the lie-in off.
     */
    fun lieInWindow(configuredEndMs: Long, learnedEndMs: Long, sleepInMs: Long): LongRange =
        if (sleepInMs <= 0) LongRange.EMPTY else minOf(configuredEndMs, learnedEndMs) until learnedEndMs + sleepInMs

    /** The lie-in's state for one cycle. [lastWakeMs] is what the caller keeps for the next cycle. */
    data class LieIn(val active: Boolean, val lastWakeMs: Long)

    /**
     * The whole lie-in decision for one cycle, so a morning can be tested end to end. The window is
     * [lieInWindow]. The first steps that clear it ([lieInClearedBySteps]) set [LieIn.lastWakeMs] to now;
     * later steps do not move it, so the caller stores it once a morning. A last wake, from those steps
     * or from the detector on steps or HR + steps, that falls on or after the learned end less the
     * schedule tolerance ends the lie-in for the rest of the morning, also when the person goes back to
     * bed. Without one, [LieIn.active] is [sleepInActive].
     *
     * Since 6.4.3 the wake ends it for every reader of [LieIn.active]: the Boost gate, night mode and the
     * inactivity hold. In 6.4.1 and 6.4.2 it ended it for the gate only, so night-mode SMB rules came back
     * when the 60-min steps fell under the setting, hours after the person got up. A resume burst alone
     * is not a wake here: a burst with no steps is the false-AWAKE the lie-in exists for.
     */
    fun lieIn(
        stepsAvailable: Boolean, nowMs: Long, configuredEndMs: Long, learnedEndMs: Long, sleepInMs: Long,
        recentSteps60Min: Int, sleepInSteps: Int, counts: List<StepCount>, lastWakeMs: Long
    ): LieIn {
        val w = lieInWindow(configuredEndMs, learnedEndMs, sleepInMs)
        val len = w.last + 1 - w.first
        val wakeFromMs = learnedEndMs - SleepStateDetector.SLEEP_SCHEDULE_TOLERANCE_MIN * 60_000L
        val wake = if (lastWakeMs < wakeFromMs && lieInClearedBySteps(stepsAvailable, nowMs, w.first, len, sleepInSteps, counts)) nowMs else lastWakeMs
        return LieIn(
            active = wake < wakeFromMs && sleepInActive(stepsAvailable, nowMs, w.first, len, recentSteps60Min, sleepInSteps),
            lastWakeMs = wake
        )
    }

    /** One source's trailing step counts, as they stood at [endMs]. */
    data class StepCount(val endMs: Long, val steps15Min: Int, val steps60Min: Int)

    /**
     * True when steps taken inside the lie-in window reach the threshold. The caller keeps this as a wake
     * for the rest of the morning (6.4.1). Before, the failsafe came back once those steps left the 60-min
     * count, so sitting still after getting up read as still in bed. A count clears only when it starts at
     * or after night end, judged from its own end time (the phone's is now; a watch row's can be up to
     * 15 min old). Steps from before night end, such as a trip at 06:00 followed by more sleep, never clear it.
     */
    fun lieInClearedBySteps(
        stepsAvailable: Boolean, nowMs: Long, windowStartMs: Long, windowMs: Long, sleepInSteps: Int, counts: List<StepCount>
    ): Boolean =
        stepsAvailable && nowMs in windowStartMs until (windowStartMs + windowMs) && counts.any {
            (it.steps15Min >= sleepInSteps && it.endMs - 15 * 60_000L >= windowStartMs) ||
                (it.steps60Min >= sleepInSteps && it.endMs - 60 * 60_000L >= windowStartMs)
        }

    /**
     * The steps-based lie-in FAILSAFE decision (extracted so the false-AWAKE gap is unit-testable).
     *
     * Boost is disabled during a morning lie-in when [sleepInActive] AND the sleep detector is NOT
     * currently holding sleep for us. The detector holds sleep only when auto-by-sleep is ON and its
     * state is SLEEPING — then its night-mode already suppresses, so the failsafe stands down. But if
     * auto-by-sleep is OFF, OR the detector has (falsely) WOKEN during the lie-in window, the failsafe
     * must engage: near-zero 60-min steps are the ground truth that the user is still in bed, and we
     * must not amplify a dawn rise into a full meal-SMB on a false-AWAKE. Prior shadow-branch code gated
     * this on `!autoBySleepActive` alone, which stood the failsafe down for the ENTIRE lie-in whenever
     * auto-by-sleep was on — leaving both protections off exactly in the detector's false-AWAKE mode.
     *
     * [nightModeEnabled] joined the stand-down condition . The clause defers to the
     * detector's night-mode suppression, but that suppression only runs when ApsBoostNightModeEnabled
     * is true: isInNightSleepPeriod() returns false on its FIRST line otherwise, before the
     * auto-by-sleep branch is reached. So with night mode off, a correctly-SLEEPING detector caused
     * the failsafe to defer to a suppressor that was not running, and both protections disengaged at
     * once — the detector being right was what disarmed the backstop. Requiring the master switch
     * makes the deferral conditional on the thing it defers to actually existing.
     */
    fun lieInFailsafeEngages(
        sleepInActive: Boolean,
        nightModeEnabled: Boolean,
        autoBySleepActive: Boolean,
        detectorSleeping: Boolean
    ): Boolean =
        sleepInActive && !(nightModeEnabled && autoBySleepActive && detectorSleeping)
}
