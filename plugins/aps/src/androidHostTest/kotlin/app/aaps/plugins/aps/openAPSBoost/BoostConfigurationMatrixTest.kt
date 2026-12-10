package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.TT
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.StringKey
import app.aaps.core.keys.UnitDoubleKey
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.PrimerTbrAction
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.boostGateOpen
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.boostRecoveryTtActive
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.boundaryExitHoldMin
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.effectiveBaseTempRate
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.highTtSwitchesBoostOff
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.isBoostRecoveryTt
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.preMealTargetBlock
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.primerTbrAction
import app.aaps.plugins.aps.openAPSBoost.OpenAPSBoostPlugin.Companion.sleepSignals
import app.aaps.plugins.aps.openAPSBoost.SleepStateDetector.SleepState
import app.aaps.plugins.aps.openAPSBoost.SleepStateDetector.State
import app.aaps.plugins.aps.openAPSBoostV5.BoostV5AutoConfigApply
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Safety rules checked over every combination of the settings and inputs that differ between users.
 *
 * Why this exists: the defects that reached users in 2026 were not found by the tests written with
 * each change. Most showed only for a setting or a sensor state the developer's own phone did not
 * have (Simple Mode on, night mode off, no heart-rate feed, a user's own temp target), or where two
 * features met (a sleep state and a new target, a running temp and the primer). The tests added after
 * each one pin that one case. This file checks the rule itself over the whole grid of those inputs,
 * so the next case of the same kind fails here before release.
 *
 * Each block names the rule and the inputs it walks. A failure message lists the combination.
 *
 * Not covered here, because the code has no pure function to drive: fast-carb scaling across the
 * dosing tiers, auto-config apply on an install that already holds stored values, the ML buffer after
 * a data gap, and announced meals in the V6 state machine. Their own regression tests remain the
 * only check.
 */
class BoostConfigurationMatrixTest {

    private val min = 60_000L
    private val exitAt = 1_000_000_000_000L
    private val holdMin = boundaryExitHoldMin(10)
    private val boundaryExits = listOf<Long?>(null, exitAt - 5 * min, exitAt - 60 * min)

    // ── 1. Boost settings read in Simple Mode ──
    // Rule: every Boost key that Simple Mode hides must be read with getBoostDosing, never with
    // preferences.get, because get returns the factory default while Simple Mode is on. A dosing
    // limit then reads as the default whatever the user set. Upstream keys are left alone: there
    // the default in Simple Mode is intended, so a Boost rule that reads an upstream key is not covered.
    // observe() is checked too, because it starts from get(). Only this module is scanned; today the
    // one Boost key read elsewhere is a display setting in ui.

    @Test fun `no Boost key hidden by Simple Mode is read with preferences get`() {
        val masked = buildSet {
            BooleanKey.entries.filter { it.defaultedBySM }.forEach { add("BooleanKey.${it.name}") }
            DoubleKey.entries.filter { it.defaultedBySM }.forEach { add("DoubleKey.${it.name}") }
            IntKey.entries.filter { it.defaultedBySM }.forEach { add("IntKey.${it.name}") }
            UnitDoubleKey.entries.filter { it.defaultedBySM }.forEach { add("UnitDoubleKey.${it.name}") }
            StringKey.entries.filter { it.defaultedBySM }.forEach { add("StringKey.${it.name}") }
        }.filter { it.substringAfter('.').startsWith("ApsBoost") }.toSet()
        assertThat(masked).isNotEmpty()

        val roots = listOf(File("src/androidMain/kotlin"), File("src/commonMain/kotlin")).filter { it.isDirectory }
        // fail rather than pass with nothing scanned when the working directory is not the module
        assertThat(roots).isNotEmpty()
        // Accepted reads, matched on the whole line so a new read of the same key still fails.
        // The lie-in failsafe reads auto-by-sleep masked: in Simple Mode it sees the setting as off and
        // switches Boost off more readily, which only withholds insulin. Accepted by the owner, 30 Nov 2026.
        val accepted = setOf("val autoBySleepActive = preferences.get(BooleanKey.ApsBoostNightModeAutoBySleep)")
        val read = Regex("""\.(?:get|observe)\(((?:Boolean|Double|Int|UnitDouble|String)Key\.\w+)""")
        val found = roots.flatMap { root ->
            root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
                file.readLines().withIndex().filter { it.value.trim() !in accepted }.flatMap { (i, line) ->
                    read.findAll(line).map { it.groupValues[1] }.filter { it in masked }
                        .map { "${file.name}:${i + 1} $it" }
                }
            }
        }
        assertThat(found).isEmpty()
    }

    // ── 2. The Boost gate across sleep, night mode and the night window ──
    // Rule: inside the night window or the night-mode period the gate is closed, and the night-mode
    // period is held after a boundary exit when it is driven by sleep. With V6 active the gate is also
    // closed while the detector reads SLEEPING or holds sleep after a boundary exit. Walks every sleep state, night-mode
    // toggle, auto-by-sleep toggle, recent boundary exit, night-window flag and engine.

    @Test fun `gate is closed overnight and while V6 sleeps, for every setting`() {
        val bad = mutableListOf<String>()
        for (state in SleepState.entries) for (nightRaw in bools) for (nightMode in bools) for (autoBySleep in bools)
            for (exit in boundaryExits) for (inWindow in bools) for (v6 in bools) {
                val s = sleepSignals(state, nightRaw, nightMode, autoBySleep, exitAt, exit, holdMin)
                val open = boostGateOpen(s.nightSleepPeriod, inWindow, v6, s.detectorSleeping)
                val hold = expectHold(state, exit)
                val mustClose = inWindow || nightRaw || (hold && nightMode && autoBySleep) ||
                    (v6 && (state == SleepState.SLEEPING || hold))
                if (mustClose && open) bad += "state=$state nightRaw=$nightRaw nightMode=$nightMode autoBySleep=$autoBySleep exit=$exit window=$inWindow v6=$v6"
            }
        assertThat(bad).isEmpty()
    }

    // ── 3. The INACTIVE profile raise, end to end ──
    // Rule: the +30% raise adds insulin, so it never applies while asleep or holding sleep, inside the
    // night window, without a step feed, with the gate closed, or with heart-rate integration on and no
    // heart-rate evidence of rest. Chains the sleep signals, the step check, the gate and the
    // classification, as the plugin does.

    @Test fun `INACTIVE raise needs the gate, a step feed, wakefulness and, with HR on, a resting heart rate`() {
        val hrCases: List<HrActivityCalculator.HrClassificationResult?> = listOf(
            null,
            hr(HrActivityCalculator.HrZone.NONE, HrActivityCalculator.ExerciseState.INACTIVE),
            hr(HrActivityCalculator.HrZone.ZONE_1_VERY_LIGHT, HrActivityCalculator.ExerciseState.INACTIVE),
            hr(HrActivityCalculator.HrZone.ZONE_2_LIGHT, HrActivityCalculator.ExerciseState.INACTIVE),
            hr(HrActivityCalculator.HrZone.ZONE_3_MODERATE, HrActivityCalculator.ExerciseState.STRESS),
        )
        val bad = mutableListOf<String>()
        for (state in SleepState.entries) for (exit in boundaryExits) for (inWindow in bools) for (v6 in bools)
            for (stepsAvailable in bools) for (sleepIn in bools) for (hrOn in bools) for (hr in if (hrOn) hrCases else listOf(null)) for (tt in bools) {
                val s = sleepSignals(state, nightSleepPeriodRaw = false, nightModeEnabled = true, autoBySleep = true,
                    nowMs = exitAt, lastBoundaryExitMs = exit, holdMin = holdMin)
                val gate = boostGateOpen(s.nightSleepPeriod, inWindow, v6, s.detectorSleeping)
                val eligible = StepFeed.inactivityEligible(stepsAvailable, 100, recentSteps60Min = 0, inactivitySteps = 400,
                    sleepInActive = sleepIn, asleep = s.detectorAsleep, inNightWindow = inWindow)
                val r = classifyBoostActivity(activityInputs(gate, hr, hrOn, eligible, stepsAvailable, tt))
                val raised = r.profileSwitch > 100
                val restingHr = hr != null && hr.hrZone == HrActivityCalculator.HrZone.ZONE_1_VERY_LIGHT
                val asleep = state != SleepState.AWAKE || expectHold(state, exit)
                val allowed = gate && stepsAvailable && !asleep && !inWindow && !sleepIn && (!hrOn || restingHr)
                if (raised && !allowed) bad += "state=$state exit=$exit window=$inWindow v6=$v6 steps=$stepsAvailable sleepIn=$sleepIn hrOn=$hrOn hr=${hr?.hrZone} tt=$tt"
            }
        assertThat(bad).isEmpty()
    }

    // ── 4. Targets: pre-meal target, a user's temp target and Boost's recovery target ──
    // Rule: the 72 mg/dL pre-meal target applies only when awake, outside the night window, with no
    // temp target and outside post-rescue. A temp target the user set is never taken for Boost's own,
    // so a high one switches Boost off as the user expects. Boost's own
    // recovery target, inside its window, does not switch Boost off. This checks the functions; it does
    // not check that the plugin passes them the right values.

    @Test fun `pre-meal target applies only awake, by day, with no temp target and outside post-rescue`() {
        val bad = mutableListOf<String>()
        for (state in SleepState.entries) for (inWindow in bools) for (tt in bools) for (postRescue in bools) {
            val applies = preMealTargetBlock(inWindow, state, tt, postRescue) == null
            val allowed = state == SleepState.AWAKE && !inWindow && !tt && !postRescue
            if (applies != allowed) bad += "state=$state window=$inWindow tt=$tt postRescue=$postRescue applies=$applies"
        }
        assertThat(bad).isEmpty()
    }

    @Test fun `a user's temp target is never Boost's own, for every reason and start time`() {
        val boostStart = 1_790_000_000_000L
        val bad = mutableListOf<String>()
        for (reason in TT.Reason.entries + listOf<TT.Reason?>(null)) for (start in listOf<Long?>(null, boostStart, boostStart + min, boostStart - min))
            for (recorded in listOf<Long?>(null, boostStart)) for (enabled in bools) for (inRecoveryWindow in bools) for (allow in bools) {
                val own = isBoostRecoveryTt(start, reason, recorded)
                val active = boostRecoveryTtActive(enabled, if (inRecoveryWindow) 0L else 2L, 1L, start, reason, recorded)
                val usersTarget = start != null && start != recorded
                if (usersTarget && (own || active)) bad += "user target taken for Boost's: reason=$reason start=$start recorded=$recorded"
                val off = highTtSwitchesBoostOff(start != null, allow, targetBg = 160.0, normalTargetMgdl = 100.0, boostRecoveryTtActive = active)
                if (usersTarget && !allow && !off) bad += "user high target left Boost on: reason=$reason start=$start"
                if (active && off) bad += "Boost's own recovery target switched Boost off: reason=$reason enabled=$enabled"
            }
        assertThat(bad).isEmpty()
    }

    // ── 5. The primer and a running temp ──
    // Rule: the primer never replaces a temp below the current basal, whether the base engine returned
    // it or left it running with no rate returned. Walks returned rates, running temps and durations.

    @Test fun `primer never replaces a protective low or zero temp`() {
        val curBasal = 0.8
        val primerRate = 2.0
        val bad = mutableListOf<String>()
        for (returned in listOf(null, 0.0, 0.3, 0.8, 1.2, 2.0, 3.0)) for (running in listOf(0.0, 0.3, 0.8, 2.4)) for (duration in listOf(0, 5, 30)) {
            val action = primerTbrAction(effectiveBaseTempRate(returned, running, duration), curBasal, primerRate)
            val protective = (returned != null && returned < curBasal) || (returned == null && duration > 0 && running < curBasal)
            if (protective && action != PrimerTbrAction.SKIP_PROTECTIVE) bad += "returned=$returned running=$running duration=$duration action=$action"
        }
        assertThat(bad).isEmpty()
    }

    // ── 6. Sleep onset without a heart-rate feed ──
    // Rule: with no HR feed, sleep never starts before the configured night start, and it does start
    // once the meal gate allows it (meal likelihood below 0.30), so the check cannot pass with sleep
    // never reached. Walks night starts and meal likelihoods from 150 minutes before the night start.

    @Test fun `without a heart-rate feed sleep never starts before night start`() {
        val bad = mutableListOf<String>()
        for (nightStart in listOf(20 * 60, 22 * 60, 23 * 60 + 30)) for (meal in listOf(null, 0.1, 0.9)) {
            val first = firstSleepingMinute(nightStart, meal)
            if (first != null && first < nightStart) bad += "early: nightStart=$nightStart meal=$meal first=$first"
            val mealGateOpen = meal == null || meal < 0.30
            if (mealGateOpen && first == null) bad += "never slept: nightStart=$nightStart meal=$meal"
            if (!mealGateOpen && first != null) bad += "slept through the meal gate: nightStart=$nightStart meal=$meal"
        }
        assertThat(bad).isEmpty()
    }

    private val bools = listOf(false, true)

    /** The boundary-exit hold the rules expect, worked out here and not taken from sleepSignals, so a
     *  defect that drops the hold cannot also drop the expectation. */
    private fun expectHold(state: SleepState, exit: Long?): Boolean =
        state != SleepState.SLEEPING && exit != null && exitAt - exit < holdMin * min

    private fun hr(zone: HrActivityCalculator.HrZone, state: HrActivityCalculator.ExerciseState) =
        HrActivityCalculator.HrClassificationResult(
            exerciseState = state, hrZone = zone, averageHrBpm = 70.0, hrrPercent = 10.0,
            confidence = HrActivityCalculator.Confidence.HIGH, debugInfo = "matrix"
        )

    private fun activityInputs(
        gate: Boolean,
        hr: HrActivityCalculator.HrClassificationResult?,
        hrOn: Boolean,
        eligible: Boolean,
        stepsAvailable: Boolean,
        tempTargetSet: Boolean,
    ) = BoostActivityInputs(
        raiseGateOpen = gate, isActive = false, hr = hr, hrIntegrationEnabled = hrOn, hrStressDetection = false,
        inactivityEligible = eligible, stepsAvailable = stepsAvailable, tempTargetSet = tempTargetSet,
        profilePercent = 100, activityPct = 80.0, inactivityPct = 130.0, minBg = 100.0, maxBg = 100.0, targetBg = 100.0,
        recentSteps60Min = 0, inactivitySteps = 400,
    )

    /** Minute of day of the first SLEEPING cycle, five-minute cycles from 150 min before night start. */
    private fun firstSleepingMinute(nightStart: Int, meal: Double?): Int? {
        var state = State()
        val startMin = nightStart - 150
        for (c in 0 until 48) {
            val minuteOfDay = (startMin + c * 5).mod(1440)
            val r = SleepStateDetector.evaluate(
                state, SleepStateDetector.Inputs(
                    nowMs = exitAt + c * 5 * min, minuteOfDay = minuteOfDay, hrReadings = emptyList(),
                    hrResting = 60, stepsLast15Min = 0, mlMealLikely = meal,
                    nightStartMin = nightStart.mod(1440), nightEndMin = 7 * 60, stepsToday = 3_000,
                    cycleSpacingMinutes = 5.0, hrFeedPresent = false
                )
            )
            state = r.newState
            if (state.state == SleepState.SLEEPING) return startMin + c * 5
        }
        return null
    }

    // ── 7. Settings auto-config manages can be opened ──
    // Rule: every number setting auto-config writes, and the fast-carb switch, is on a screen the user can open, so a value it kept or
    // suggested can be changed by hand. On 10 December 2026 a user on dev could not find Boost Bolus
    // Cap: it was only on the old Boost screen, which cannot be selected any more. Reads the V6 screen
    // and the shared engine categories it includes, because the plugin cannot be built in a host test.

    @Test fun `every number setting auto-config manages is on a screen that can be opened`() {
        val v6 = File("src/androidMain/kotlin/app/aaps/plugins/aps/openAPSBoostV5/OpenAPSBoostV5Plugin.kt")
        val engine = File("src/androidMain/kotlin/app/aaps/plugins/aps/openAPSBoost/OpenAPSBoostPlugin.kt")
        // fail rather than pass with nothing read when the working directory is not the module
        assertThat(v6.isFile && engine.isFile).isTrue()
        // a missing marker would make substringAfter return the whole file and pass every key
        assertThat(v6.readText()).contains("override fun getPreferenceScreenContent()")
        assertThat(engine.readText()).contains("fun boostEngineCategories(")
        val v6Screen = v6.readText().substringAfter("override fun getPreferenceScreenContent()").substringBefore("icon = pluginDescription.icon")
        val engineScreen = engine.readText().substringAfter("fun boostEngineCategories(").substringBefore("\n    }\n")
        assertThat(v6Screen).contains("boostEngineCategories(")
        val screens = v6Screen + engineScreen
        val managed = BoostV5AutoConfigApply.managedDoubleKeys.map { "DoubleKey.${it.name}" } + "BooleanKey.ApsBoostV5FastCarbConfirm"
        assertThat(managed.filter { !Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(screens) }).isEmpty()
    }
}
