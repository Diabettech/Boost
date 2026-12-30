package app.aaps.plugins.aps.openAPSBoost

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * audit #11 and #12.
 *
 * #11: the overnight gate fix closed the Boost gate across the night window, and the whole activity
 * classification sat inside `if (boostActive)`, so an exercise session inside the window lost its
 * reduced profile and raised target (38 decisions over 60 days in the field), and an evening session
 * was cut off at night start. Classification now runs whatever the gate says; only the INACTIVE raise,
 * which adds insulin, still needs the gate open.
 *
 * #12: with HR integration on, a missing or stuck heart rate (classification null) let the INACTIVE
 * +30% raise through. It now needs positive HR evidence of rest.
 */
class ActivityGateClassificationTest {

    private fun inputs(
        raiseGateOpen: Boolean,
        isActive: Boolean = false,
        hr: HrActivityCalculator.HrClassificationResult? = null,
        hrIntegrationEnabled: Boolean = false,
        inactivityEligible: Boolean = false,
        tempTargetSet: Boolean = false,
        profilePercent: Int = 100,
    ) = BoostActivityInputs(
        raiseGateOpen = raiseGateOpen,
        isActive = isActive,
        hr = hr,
        hrIntegrationEnabled = hrIntegrationEnabled,
        hrStressDetection = false,
        inactivityEligible = inactivityEligible,
        stepsAvailable = true,
        tempTargetSet = tempTargetSet,
        profilePercent = profilePercent,
        activityPct = 80.0,
        inactivityPct = 130.0,
        minBg = 100.0,
        maxBg = 100.0,
        targetBg = 100.0,
        recentSteps60Min = 40,
        inactivitySteps = 400,
    )

    private fun hrResult(zone: HrActivityCalculator.HrZone, state: HrActivityCalculator.ExerciseState) =
        HrActivityCalculator.HrClassificationResult(
            exerciseState = state, hrZone = zone, averageHrBpm = 70.0, hrrPercent = 10.0,
            confidence = HrActivityCalculator.Confidence.HIGH, debugInfo = "test"
        )

    // ── #11 ──

    @Test fun `gate closed - exercise inside the night window keeps the reduced profile and raised target`() {
        val r = classifyBoostActivity(inputs(raiseGateOpen = false, isActive = true))
        assertThat(r.state).isEqualTo("ACTIVE")
        assertThat(r.profileSwitch).isEqualTo(80)
        assertThat(r.targetBg).isEqualTo(150.0)
    }

    @Test fun `gate closed - vigorous aerobic still reduces the profile further`() {
        val hr = hrResult(HrActivityCalculator.HrZone.ZONE_4_HARD, HrActivityCalculator.ExerciseState.VIGOROUS_AEROBIC)
        val r = classifyBoostActivity(inputs(raiseGateOpen = false, isActive = true, hr = hr, hrIntegrationEnabled = true))
        assertThat(r.state).isEqualTo("VIGOROUS_AEROBIC")
        assertThat(r.profileSwitch).isEqualTo(70)
    }

    @Test fun `gate closed - the INACTIVE raise stays withheld`() {
        val r = classifyBoostActivity(inputs(raiseGateOpen = false, inactivityEligible = true))
        assertThat(r.state).isNotEqualTo("INACTIVE")
        assertThat(r.profileSwitch).isEqualTo(100)
    }

    @Test fun `gate open - the INACTIVE raise is unchanged for step-only users`() {
        val r = classifyBoostActivity(inputs(raiseGateOpen = true, inactivityEligible = true))
        assertThat(r.state).isEqualTo("INACTIVE")
        assertThat(r.profileSwitch).isEqualTo(130)
    }

    @Test fun `a user temp target is never overridden by the activity target`() {
        val r = classifyBoostActivity(inputs(raiseGateOpen = false, isActive = true, tempTargetSet = true))
        assertThat(r.targetBg).isEqualTo(100.0)
        assertThat(r.profileSwitch).isEqualTo(80)
    }

    // ── #12 ──

    @Test fun `HR integration on, no usable HR - INACTIVE raise withheld`() {
        val r = classifyBoostActivity(inputs(raiseGateOpen = true, inactivityEligible = true, hrIntegrationEnabled = true, hr = null))
        assertThat(r.state).isEqualTo("HR_UNAVAILABLE")
        assertThat(r.profileSwitch).isEqualTo(100)
    }

    @Test fun `HR integration on, resting zone 1 - INACTIVE raise allowed`() {
        val hr = hrResult(HrActivityCalculator.HrZone.ZONE_1_VERY_LIGHT, HrActivityCalculator.ExerciseState.INACTIVE)
        val r = classifyBoostActivity(inputs(raiseGateOpen = true, inactivityEligible = true, hrIntegrationEnabled = true, hr = hr))
        assertThat(r.state).isEqualTo("INACTIVE")
        assertThat(r.profileSwitch).isEqualTo(130)
    }

    // ── A user's profile switch counts once ──

    // The profile's ISF and the pump's basal already hold the switch. Returning it scaled both a second time:
    // a 50% switch gave 4 times the ISF and a quarter of the basal.
    @Test fun `a user profile switch is not returned as an activity percentage`() {
        for (percent in listOf(50, 80, 120)) {
            val normal = classifyBoostActivity(inputs(raiseGateOpen = true, profilePercent = percent))
            assertThat(normal.state).isEqualTo("normal")
            assertThat(normal.profileSwitch).isEqualTo(100)
        }
    }

    @Test fun `activity adds no percentage to a user profile switch but still raises the target`() {
        val vigorous = hrResult(HrActivityCalculator.HrZone.ZONE_4_HARD, HrActivityCalculator.ExerciseState.VIGOROUS_AEROBIC)
        val inconclusive = hrResult(HrActivityCalculator.HrZone.ZONE_1_VERY_LIGHT, HrActivityCalculator.ExerciseState.INACTIVE)
        for (hr in listOf(null, vigorous, inconclusive)) {
            val r = classifyBoostActivity(inputs(raiseGateOpen = true, isActive = true, hr = hr, hrIntegrationEnabled = hr != null, profilePercent = 50))
            assertThat(r.profileSwitch).isEqualTo(100)
            assertThat(r.targetBg).isEqualTo(150.0)
        }
    }

    // An ISF from TDD does not come from the profile, so it needs the user's percentage once.
    @Test fun `an ISF from TDD takes the user switch or the activity percentage`() {
        assertThat(effectiveProfilePercent(userSwitchPercent = 50, activityPercent = 100)).isEqualTo(50)
        assertThat(effectiveProfilePercent(userSwitchPercent = 100, activityPercent = 80)).isEqualTo(80)
        assertThat(effectiveProfilePercent(userSwitchPercent = 100, activityPercent = 100)).isEqualTo(100)
    }

    // Reads the source, since nothing here runs the plugin's whole loop. The ISF from TDD and the shown percentage
    // take the user's switch. The engine takes the activity percentage only.
    @Test fun `the plugin passes each reader the right percentage`() {
        val plugin = File("src/androidMain/kotlin/app/aaps/plugins/aps/openAPSBoost/OpenAPSBoostPlugin.kt")
        assertThat(plugin.isFile).isTrue()
        val lines = plugin.readLines().map { it.trim() }
        val effective = "effectiveProfilePercent(profilePercent, activityResult.profileSwitch)"
        assertThat(lines).containsAtLeast(
            "profilePercent = $effective,",
            "it.boostProfileSwitch = $effective",
            "profileSwitch = activityResult.profileSwitch,",
            "val profileScale = activityResult.profileSwitch.toDouble() / 100.0"
        )
    }
}
