package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.objects.aps.BoostDelivered
import app.aaps.plugins.aps.openAPSBoostV5.GateReductions
import app.aaps.plugins.aps.openAPSBoostV5.MealHypothesis
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test

/**
 * The Nightscout record names the limit that decided the SMB at each seam branch, and the raises. These
 * drive [BoostDoseTrace] through the calls each branch of the seam in OpenAPSBoostPlugin makes, in order.
 */
class BoostRecordTest {

    private fun v6Limit(
        r: GateReductions = GateReductions(),
        state: MealHypothesis = MealHypothesis.COMMITTED,
        sizedU: Double = 1.0,
        velocityFactor: Double = 1.0,
        stateCappedU: Double = 1.0,
        iobU: Double = 2.0,
    ) = BoostRecord.v6EngineLimit(r, state, sizedU, velocityFactor, stateCappedU, iobU, confirmedCapU = 2.5, committedCapU = 1.0, boostMaxIobU = 8.0)

    // ---- V1's own result ----

    @Test fun `SMB off by night mode and by other means are told apart`() {
        assertThat(BoostDoseTrace().apply { v1(0.0, smbAllowed = false, nightMode = true, v1Limit = null, boostScaleRaised = false, inactive = false) }.limitedBy).isEqualTo("night_mode")
        assertThat(BoostDoseTrace().apply { v1(0.0, smbAllowed = false, nightMode = false, v1Limit = null, boostScaleRaised = false, inactive = false) }.limitedBy).isEqualTo("smb_off")
    }

    @Test fun `V1's tags name its limit`() {
        assertThat(BoostRecord.v1Limit("x ${DetermineBasalBoost.LOW_SUSPEND_TAG}", 0.0, 0.05, 8.0, 3.0)).isEqualTo("low_suspend" to null)
        assertThat(BoostRecord.v1Limit("minGuardBG 4,1 (IOB) < 4,4${DetermineBasalBoost.LOW_SUSPEND_TAG}", 0.0, 0.05, 8.0, 3.0)).isEqualTo("lgs_threshold" to null)
        // The summary line also names minGuardBG, but the eventual-below-target zero temp is not the threshold.
        assertThat(BoostRecord.v1Limit("minPredBG 70, minGuardBG 85 (IOB), IOBpredBG 90; Eventual BG 75 < 100, naive_eventualBG < 40. ${DetermineBasalBoost.LOW_SUSPEND_TAG}", 0.0, 0.05, 8.0, 3.0)).isEqualTo("low_suspend" to null)
        assertThat(BoostRecord.v1Limit("Cumulative SMB cap 3.1U/3.0U reached — SMB suspended; ", 0.0, 0.05, 8.0, 3.0)).isEqualTo("cumulative_60m" to 3.0)
        assertThat(BoostRecord.v1Limit("max_iob 8.0, Microbolusing 0.4U. ", 0.4, 0.05, 8.0, 3.0)).isEqualTo("max_iob" to 8.0)
        assertThat(BoostRecord.v1Limit("IOB 8.2 > max_iob 8.0", null, 0.05, 8.0, 3.0)).isEqualTo("max_iob" to 8.0)
        assertThat(BoostRecord.v1Limit("insulinReq 2.5; standardMaxBolus 0.5. Microbolusing 0.5U. ", 0.5, 0.05, 8.0, 3.0)).isEqualTo("max_bolus" to 0.5)
        assertThat(BoostRecord.v1Limit("Eventual BG 120 >= 100, insulinReq 0.4. Microbolusing 0.2U. ", 0.2, 0.05, 8.0, 3.0)).isNull()
    }

    @Test fun `the per-dose limit V1 applies after the max IOB clamp wins over it`() {
        assertThat(BoostRecord.v1Limit("max_iob 8.0, insulinReq 1.2; standardMaxBolus 0.5. Microbolusing 0.5U. ", 0.5, 0.05, 8.0, 3.0)).isEqualTo("max_bolus" to 0.5)
    }

    @Test fun `a Boost tier dose above the oref per-dose cap is not that limit`() {
        assertThat(BoostRecord.v1Limit("insulinReq 3.0; standardMaxBolus 0.5. Microbolusing 1.5U. ", 1.5, 0.05, 8.0, 3.0)).isNull()
    }

    @Test fun `a per-dose cap on a cycle that gave no SMB is not a limit`() {
        // V1 writes the per-dose tag before it checks the SMB interval, which can then withhold the SMB.
        assertThat(BoostRecord.v1Limit("insulinReq 2.5; standardMaxBolus 0.5. waiting 2m ", null, 0.05, 8.0, 3.0)).isNull()
        assertThat(BoostRecord.v1Limit("max_iob 8.0, insulinReq 0.1. ", 0.0, 0.05, 8.0, 3.0)).isNull()
    }

    @Test fun `V1's raises are recorded`() {
        val t = BoostDoseTrace().apply { v1(0.6, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = true, inactive = true) }
        assertThat(t.raisedBy).containsExactly("boost_scale", "inactivity").inOrder()
        assertThat(t.limitedBy).isEqualTo("none")
        assertThat(t.v1SmbU).isEqualTo(0.6)
    }

    // ---- V6's own sizing ----

    @Test fun `V6 sizing with nothing binding`() {
        assertThat(v6Limit()).isEqualTo(Triple("v6_sizing", null, null))
    }

    @Test fun `the state cap names the confirmed or the committed cap`() {
        assertThat(v6Limit(state = MealHypothesis.CONFIRMED, sizedU = 4.0, stateCappedU = 2.5)).isEqualTo(Triple("confirmed_cap", 2.5, null))
        assertThat(v6Limit(state = MealHypothesis.COMMITTED, sizedU = 1.6, stateCappedU = 1.0)).isEqualTo(Triple("committed_cap", 1.0, null))
    }

    @Test fun `a brake applied after the state cap decides the dose`() {
        val r = GateReductions(iobHeadroomBrake = 0.6, decelerationBrake = 0.85)
        assertThat(v6Limit(r = r, sizedU = 1.6, stateCappedU = 1.0)).isEqualTo(Triple("v6_brake", null, "iob_headroom"))
    }

    @Test fun `the engine's order decides, hard gate, then spike cap, then soft brakes, then the max IOB clamp`() {
        assertThat(v6Limit(r = GateReductions(hardGateFired = "min_guard_bg", maxIobClampApplied = true))).isEqualTo(Triple("v6_brake", null, "hard_gate:min_guard_bg"))
        assertThat(v6Limit(r = GateReductions(maxIobClampApplied = true, iobHeadroomBrake = 0.4, dynamicSpikeCapped = true))).isEqualTo(Triple("v6_brake", null, "spike_cap"))
        assertThat(v6Limit(r = GateReductions(maxIobClampApplied = true, iobHeadroomBrake = 0.4))).isEqualTo(Triple("v6_brake", null, "iob_headroom"))
        assertThat(v6Limit(r = GateReductions(maxIobClampApplied = true))).isEqualTo(Triple("max_iob_headroom", 8.0, null))
    }

    @Test fun `a clamp to no headroom decides, since the brakes after it act on zero`() {
        assertThat(v6Limit(r = GateReductions(maxIobClampApplied = true, iobHeadroomBrake = 0.4), iobU = 8.5)).isEqualTo(Triple("max_iob_headroom", 8.0, null))
    }

    @Test fun `a brake on a dose that was already zero decides nothing`() {
        assertThat(v6Limit(r = GateReductions(iobHeadroomBrake = 0.85), state = MealHypothesis.IDLE, sizedU = 0.0, stateCappedU = 0.0)).isEqualTo(Triple("v6_sizing", null, null))
    }

    @Test fun `the velocity factor alone is a brake`() {
        assertThat(v6Limit(velocityFactor = 0.4, sizedU = 0.4, stateCappedU = 0.4)).isEqualTo(Triple("v6_brake", null, "velocity"))
    }

    // ---- The seam branches ----

    @Test fun `V6 drove, uncapped, keeps the engine's limit and records V1's dose`() {
        val t = BoostDoseTrace().apply {
            v1(2.0, smbAllowed = true, nightMode = false, v1Limit = "max_bolus" to 2.0, boostScaleRaised = false, inactive = false)
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 1.0, cappedU = 1.0, inMealState = true, v1WouldU = 2.0)
        }
        assertThat(t.doser).isEqualTo("v6")
        assertThat(t.limitedBy).isEqualTo("v6_sizing")
        assertThat(t.v1SmbU).isEqualTo(2.0)
    }

    @Test fun `V1's Boost scale is dropped when V6 replaced V1's dose, and kept when the cap to V1 bound`() {
        val replaced = BoostDoseTrace().apply {
            v1(1.0, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = true, inactive = true)
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 0.6, cappedU = 0.6, inMealState = true, v1WouldU = 1.0)
        }
        assertThat(replaced.raisedBy).containsExactly("inactivity")
        val capped = BoostDoseTrace().apply {
            v1(0.4, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = true, inactive = false)
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 1.2, cappedU = 0.4, inMealState = false, v1WouldU = 0.4)
        }
        assertThat(capped.raisedBy).containsExactly("boost_scale")
    }

    @Test fun `V6 drove in a non-meal state above V1 is the non-meal cap`() {
        val t = BoostDoseTrace().apply { v6Override(Triple("v6_sizing", null, null), v6FinalU = 1.2, cappedU = 0.4, inMealState = false, v1WouldU = 0.4) }
        assertThat(t.limitedBy).isEqualTo("non_meal_cap")
        assertThat(t.limitU).isEqualTo(0.4)
    }

    @Test fun `V6 drove in a meal state inside the post-rescue window is the post-rescue cap`() {
        val t = BoostDoseTrace().apply { v6Override(Triple("confirmed_cap", 2.5, null), v6FinalU = 2.5, cappedU = 0.3, inMealState = true, v1WouldU = 0.3) }
        assertThat(t.limitedBy).isEqualTo("post_rescue")
    }

    @Test fun `the tranche hold decides the dose and records what is held`() {
        val t = BoostDoseTrace().apply {
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 2.0, cappedU = 2.0, inMealState = true, v1WouldU = 1.0)
            tranche(beforeU = 2.0, afterU = 1.2, stillHeldU = 0.8)
        }
        assertThat(t.limitedBy).isEqualTo("tranche_hold")
        assertThat(t.heldU).isEqualTo(0.8)
    }

    @Test fun `a tranche release does not count as a limit`() {
        val t = BoostDoseTrace().apply {
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 0.5, cappedU = 0.5, inMealState = true, v1WouldU = 1.0)
            tranche(beforeU = 0.5, afterU = 1.3, stillHeldU = 0.0)
        }
        assertThat(t.limitedBy).isEqualTo("v6_sizing")
        assertThat(t.heldU).isNull()
        assertThat(t.releasedU).isWithin(1e-9).of(0.8)
    }

    @Test fun `the headline states the tranche split, held and released`() {
        val held = BoostDoseTrace().apply {
            v1(1.0, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = false, inactive = false)
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 2.0, cappedU = 2.0, inMealState = true, v1WouldU = 1.0)
            tranche(beforeU = 2.0, afterU = 1.2, stillHeldU = 0.8)
        }
        assertThat(BoostRecord.headline(inputs(held, smb = 1.2).copy(mealState = "CONFIRMED")))
            .isEqualTo("Proposes 1.20 U now. Meal confirmed. 0.80 U held to see if the rise continues (standard dose would be 1.00 U).")
        val released = BoostDoseTrace().apply {
            v1(1.0, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = false, inactive = false)
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 0.5, cappedU = 0.5, inMealState = true, v1WouldU = 1.0)
            tranche(beforeU = 0.5, afterU = 1.3, stillHeldU = 0.0)
        }
        assertThat(BoostRecord.headline(inputs(released, smb = 1.3)))
            .isEqualTo("Proposes 1.30 U now. Meal under way. Boost's meal sizing (standard dose would be 1.00 U). Includes 0.80 U released from the earlier hold.")
        assertThat(BoostRecord.json(inputs(released, smb = 1.3))["dose"]!!.jsonObject["releasedU"]).isEqualTo(JsonPrimitive(0.8))
    }

    @Test fun `a release is never shown larger than the dose a later cap left`() {
        val t = BoostDoseTrace().apply {
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 0.5, cappedU = 0.5, inMealState = true, v1WouldU = 1.0)
            tranche(beforeU = 0.5, afterU = 1.3, stillHeldU = 0.0)
            limit("recovery_tt", 0.5)
        }
        assertThat(BoostRecord.headline(inputs(t, smb = 0.5))).endsWith("Includes 0.50 U released from the earlier hold.")
        assertThat(BoostRecord.json(inputs(t, smb = 0.5))["dose"]!!.jsonObject["releasedU"]).isEqualTo(JsonPrimitive(0.5))
    }

    @Test fun `a hold still shows when a later limit decided the dose`() {
        val t = BoostDoseTrace().apply {
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 2.0, cappedU = 2.0, inMealState = true, v1WouldU = 2.0)
            tranche(beforeU = 2.0, afterU = 1.2, stillHeldU = 0.8)
            limit("recovery_tt", 0.5)
        }
        assertThat(BoostRecord.headline(inputs(t, smb = 0.5))).endsWith(
            "Meal under way. The limit under Boost's post-exercise recovery target (0.50 U, settings: SMB Reduction Factor and Standard dose cap (U)). 0.80 U held to see if the rise continues."
        )
    }

    @Test fun `V6 standing aside names why, unless V1 stated its own limit`() {
        assertThat(BoostDoseTrace().apply { standAside("sleep", smbAllowed = true) }.limitedBy).isEqualTo("sleep")
        assertThat(BoostDoseTrace().apply { standAside("high_tt", smbAllowed = true) }.limitedBy).isEqualTo("high_tt")
        val keeps = BoostDoseTrace().apply {
            v1(0.5, smbAllowed = true, nightMode = false, v1Limit = "max_bolus" to 0.5, boostScaleRaised = false, inactive = false)
            standAside("lie_in", smbAllowed = true)
        }
        assertThat(keeps.limitedBy).isEqualTo("max_bolus")
        val off = BoostDoseTrace().apply {
            v1(0.0, smbAllowed = false, nightMode = true, v1Limit = null, boostScaleRaised = false, inactive = false)
            standAside("night_window", smbAllowed = false)
        }
        assertThat(off.limitedBy).isEqualTo("night_mode")
    }

    @Test fun `a later seam limit replaces an earlier one`() {
        val t = BoostDoseTrace().apply {
            v6Override(Triple("v6_sizing", null, null), v6FinalU = 1.0, cappedU = 1.0, inMealState = true, v1WouldU = 1.0)
            limit("recovery_tt", 0.3)
        }
        assertThat(t.limitedBy).isEqualTo("recovery_tt")
        assertThat(t.limitU).isEqualTo(0.3)
    }

    // ---- Text and object ----

    private fun inputs(trace: BoostDoseTrace, smb: Double? = 1.0, rate: Double? = null, min: Int? = null, mmol: Boolean = false, settings: JsonObject? = null) = BoostRecordInputs(
        version = "6.4.0", mmol = mmol, trace = trace, proposedSmbU = smb, tempRateUh = rate, tempMin = min, currentBasal = 1.0,
        bg = 180.0, delta = 12.0, eventualBg = 300.0, iobU = 4.204, cobG = 60.4, profileIsf = 50.0, isfAtTarget = 40.0, currentIsf = 36.0,
        dosingIsf = 34.56, useTdd = true, tdd = 40.0, velocityPct = 100.0, autosens = 1.0, activityPct = 100,
        mealState = "COMMITTED", mealScore = 0.8, mealAgeCycles = 5, gateOpen = true, closedBy = null, sleepState = "AWAKE",
        lieIn = false, postRescue = false, maxIobU = 8.0, boostMaxIobU = 8.0, committedCapU = 1.0, confirmedCapU = 2.5,
        smb60mU = 2.0, cumulativeCapU = 10.0, mlHypoRisk = 0.02, mlMealLikely = null, stepsFeed = "phone", steps60 = 800,
        debug = "tranche=1,1,0,-,COMMITTED; ", settingsHash = "0123456789abcdef", settings = settings, lgsThresholdMgdl = 80.0,
    )

    private fun v6Trace() = BoostDoseTrace().apply {
        v6SmbU = 1.0
        v1(2.0, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = false, inactive = false)
        v6Override(Triple("v6_sizing", null, null), v6FinalU = 1.0, cappedU = 1.0, inMealState = true, v1WouldU = 2.0)
    }

    @Test fun `the summary leads with the proposed dose, the phase and the reason, as in the spec`() {
        val s = BoostRecord.summary(inputs(v6Trace(), rate = 3.5, min = 30))
        assertThat(s).isEqualTo(
            "Proposes 1.00 U now + 3.50 U/h for 30 min. Meal under way. Boost's meal sizing (standard dose would be 2.00 U). | " +
                "Glucose: 180 ↑ +12/5min, heading to 300 | Insulin: IOB 4.20 U, COB 60 g | " +
                "Sensitivity: ISF 36.0 (profile 50.0), dosing ISF 34.6"
        )
        assertThat(BoostRecord.headline(inputs(v6Trace(), rate = 3.5, min = 30)).length).isLessThan(160)
        assertThat(s.length).isLessThan(400)
    }

    @Test fun `the headline names a raise and a limit`() {
        val t = BoostDoseTrace().apply {
            v1(0.6, smbAllowed = true, nightMode = false, v1Limit = "max_bolus" to 0.6, boostScaleRaised = false, inactive = true)
        }
        val h = BoostRecord.headline(inputs(t, smb = 0.6).copy(mealState = "IDLE", activityPct = 130))
        assertThat(h).isEqualTo("Proposes 0.60 U now. No meal seen. The per-dose limit of 0.60 U (settings: Max minutes of basal to limit SMB, or UAM max minutes of basal to limit SMB). Raised to 130% for low activity (setting: Inactivity Profile Percent).")
    }

    @Test fun `no SMB and a zero temp read as no extra insulin and stopped insulin`() {
        val none = BoostDoseTrace().apply { v1(0.0, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = false, inactive = false) }
        assertThat(BoostRecord.headline(inputs(none, smb = 0.0))).isEqualTo("No extra insulin: no dose needed.")
        val low = BoostDoseTrace().apply { v1(0.0, smbAllowed = true, nightMode = false, v1Limit = "low_suspend" to null, boostScaleRaised = false, inactive = false) }
        assertThat(BoostRecord.headline(inputs(low, smb = 0.0, rate = 0.0, min = 30))).isEqualTo("Stopped insulin: Low predicted.")
        val cum = BoostDoseTrace().apply { limit("cumulative_60m", 3.0) }
        assertThat(BoostRecord.headline(inputs(cum, smb = 0.0))).isEqualTo("No extra insulin: 3.00 U given in the last hour, the hourly limit (setting: Cumulative SMB cap (60 min)).")
    }

    @Test fun `the suspend threshold names its setting and value, in the user's units`() {
        val t = BoostDoseTrace().apply { v1(0.0, smbAllowed = true, nightMode = false, v1Limit = "lgs_threshold" to null, boostScaleRaised = false, inactive = false) }
        assertThat(BoostRecord.headline(inputs(t, smb = 0.0, rate = 0.0, min = 30))).isEqualTo(
            "Stopped insulin: Glucose below or predicted below the suspend level (setting: Low glucose suspend threshold, 80, or higher from the target)."
        )
        assertThat(BoostRecord.headline(inputs(t, smb = 0.0, rate = 0.0, min = 30, mmol = true))).contains("Low glucose suspend threshold, 4.4,")
        assertThat(BoostRecord.json(inputs(t))["limits"]!!.jsonObject["lgsThresholdMgdl"]).isEqualTo(JsonPrimitive(80.0))
    }

    @Test fun `the suspend headline names the lowest forecast and the level, and the setting's value only when the level differs`() {
        val t = BoostDoseTrace().apply { v1(0.0, smbAllowed = true, nightMode = false, v1Limit = "lgs_threshold" to null, boostScaleRaised = false, inactive = false) }
        val atSetting = inputs(t, smb = 0.0, rate = 0.0, min = 30, mmol = true).copy(lgsThresholdMgdl = 81.0, suspendLevels = "4.0" to "4.5")
        assertThat(BoostRecord.headline(atSetting))
            .isEqualTo("Stopped insulin: Glucose now or its lowest forecast (4.0) is below the suspend level 4.5 (setting: Low glucose suspend threshold).")
        assertThat(BoostRecord.headline(atSetting.copy(suspendLevels = "4,0" to "4,5"))).endsWith("(setting: Low glucose suspend threshold).")
        assertThat(BoostRecord.headline(inputs(t, smb = 0.0, rate = 0.0, min = 30).copy(suspendLevels = "79" to "90")))
            .isEqualTo("Stopped insulin: Glucose now or its lowest forecast (79) is below the suspend level 90 (setting: Low glucose suspend threshold, 80, or the level from the target).")
        // Glucose now below the level with the forecast above it: the headline does not claim the forecast is below.
        assertThat(BoostRecord.headline(inputs(t, smb = 0.0, rate = 0.0, min = 30).copy(suspendLevels = "85" to "80")))
            .isEqualTo("Stopped insulin: Glucose now or its lowest forecast (85) is below the suspend level 80 (setting: Low glucose suspend threshold).")
    }

    @Test fun `a low suspend under night mode or SMB off is named as the low suspend`() {
        for (nightMode in listOf(true, false)) {
            val t = BoostDoseTrace().apply { v1(0.0, smbAllowed = false, nightMode = nightMode, v1Limit = "lgs_threshold" to null, boostScaleRaised = false, inactive = false) }
            assertThat(t.limitedBy).isEqualTo("lgs_threshold")
        }
        val low = BoostDoseTrace().apply { v1(0.0, smbAllowed = false, nightMode = true, v1Limit = "low_suspend" to null, boostScaleRaised = false, inactive = false) }
        assertThat(low.limitedBy).isEqualTo("low_suspend")
        // Another V1 limit on a cycle with SMB off is still SMB off.
        val capped = BoostDoseTrace().apply { v1(0.0, smbAllowed = false, nightMode = true, v1Limit = "max_iob" to 8.0, boostScaleRaised = false, inactive = false) }
        assertThat(capped.limitedBy).isEqualTo("night_mode")
    }

    @Test fun `the dosing ISF is shown only when it differs from the ISF`() {
        assertThat(BoostRecord.summary(inputs(v6Trace()).copy(dosingIsf = 36.04))).endsWith("Sensitivity: ISF 36.0 (profile 50.0)")
    }

    @Test fun `each limit names the setting a user can find`() {
        // The titles as the settings screen shows them; the rate cap under the recovery target uses the reduction factor only.
        assertThat(BoostRecord.limitWords("confirmed_cap", 2.5, null, null)).isEqualTo("The meal-dose limit of 2.50 U (setting: Meal dose cap, confirmed (U))")
        assertThat(BoostRecord.limitWords("committed_cap", 1.0, null, null)).isEqualTo("The meal-dose limit of 1.00 U (setting: Meal dose cap, committed (U))")
        assertThat(BoostRecord.limitWords("max_iob", 8.0, null, null)).isEqualTo("Insulin on board at its limit (8.00 U, setting: Max IOB for SMB)")
        assertThat(BoostRecord.limitWords("max_iob_headroom", 6.0, null, null))
            .isEqualTo("Boost's insulin-on-board ceiling (6.00 U, settings: the lower of Boost Max IOB and Max IOB for SMB)")
        assertThat(BoostRecord.limitWords("night_mode", null, null, null)).isEqualTo("Night or sleep rules (setting: Enable Night Mode)")
        assertThat(BoostRecord.limitWords("recovery_tt", null, null, null))
            .isEqualTo("The limit under Boost's post-exercise recovery target (setting: SMB Reduction Factor)")
        assertThat(BoostRecord.raiseWords("boost_scale", 100)).isEqualTo("Raised by V1's Boost scale (setting: Standard dose scale)")
    }

    @Test fun `a closed gate says why once`() {
        val t = BoostDoseTrace().apply {
            v1(0.3, smbAllowed = true, nightMode = false, v1Limit = null, boostScaleRaised = false, inactive = false)
            standAside("night_window", smbAllowed = true)
        }
        val night = inputs(t, smb = 0.3).copy(gateOpen = false, closedBy = "night_window")
        assertThat(BoostRecord.headline(night)).isEqualTo("Proposes 0.30 U now. Night or sleep rules (standard dosing).")
        assertThat(BoostRecord.summary(night)).endsWith("| Boost off: night window")
        val tt = BoostDoseTrace().apply { standAside("high_tt", smbAllowed = true) }
        assertThat(BoostRecord.headline(inputs(tt, smb = 0.3).copy(gateOpen = false, closedBy = "high_tt")))
            .isEqualTo("Proposes 0.30 U now. Boost off for a high temp target (standard dosing).")
    }

    @Test fun `mmol users read glucose and ISF in mmol per litre`() {
        val s = BoostRecord.summary(inputs(v6Trace(), mmol = true))
        assertThat(s).contains("Glucose: 10.0 ↑ +0.7/5min, heading to 16.7")
        assertThat(s).contains("ISF 2.0 (profile 2.8), dosing ISF 1.9")
    }

    @Test fun `the object carries the spec keys and leaves absent values out`() {
        val j = BoostRecord.json(inputs(v6Trace()))
        assertThat(j["schema"]!!.jsonPrimitive.content).isEqualTo("1")
        assertThat(j["app"]!!.jsonPrimitive.content).isEqualTo("aaps")
        val dose = j["dose"]!!.jsonObject
        assertThat(dose.keys).containsExactly("proposedSmbU", "v1SmbU", "v6SmbU", "doser", "limitedBy", "raisedBy")
        assertThat(dose["doser"]!!.jsonPrimitive.content).isEqualTo("v6")
        assertThat(dose["raisedBy"]).isEqualTo(JsonArray(emptyList()))
        assertThat(j["meal"]!!.jsonObject.keys).containsExactly("state", "score", "ageCycles")
        assertThat(j["glucose"]!!.jsonObject.keys).containsExactly("bg", "delta", "eventual", "iobU", "cobG")
        assertThat(j["ml"]!!.jsonObject.keys).containsExactly("hypoRisk")
        assertThat(j["settingsHash"]!!.jsonPrimitive.content).isEqualTo("0123456789abcdef")
        assertThat(j.containsKey("settings")).isFalse()
        assertThat(j.keys).containsAtLeast("gate", "isf", "limits", "steps", "debug")
    }

    @Test fun `settings ride along only when given, and the hash follows the content`() {
        val a = buildJsonObject { put("boost_v5_committed_cap_u", 1.0) }
        val b = buildJsonObject { put("boost_v5_committed_cap_u", 1.1) }
        assertThat(BoostRecord.json(inputs(v6Trace(), settings = a))["settings"]).isEqualTo(a)
        assertThat(BoostRecord.hash(a)).hasLength(16)
        assertThat(BoostRecord.hash(a)).isEqualTo(BoostRecord.hash(buildJsonObject { put("boost_v5_committed_cap_u", 1.0) }))
        assertThat(BoostRecord.hash(a)).isNotEqualTo(BoostRecord.hash(b))
    }

    @Test fun `settings stay on the record for 15 minutes after they fall due, so a re-run cannot drop them`() {
        assertThat(BoostRecord.carriesSettings(due = true, now = 0L, lastDueMs = 0L)).isTrue()
        // A fallback re-run a second later, with the hash unchanged
        assertThat(BoostRecord.carriesSettings(due = false, now = 1_000L, lastDueMs = 0L)).isTrue()
        assertThat(BoostRecord.carriesSettings(due = false, now = BoostRecord.SETTINGS_REPEAT_MS, lastDueMs = 0L)).isFalse()
        // A clock set back does not keep them on every record
        assertThat(BoostRecord.carriesSettings(due = false, now = 0L, lastDueMs = 3_600_000L)).isFalse()
    }

    @Test fun `V1's oref text is shown with the SMB line renamed and without what the summary states`() {
        assertThat(BoostRecord.orefText("Dosing sensitivity: 152.95362330094756 using lowest predicted BG;COB: 0, Microbolusing 0.4U. "))
            .isEqualTo("COB: 0, Standard dose 0.4U. ")
        // The suspend line and tag stay as written, since boost-safety-monitor's C14 rule matches them.
        val suspended = "Dosing sensitivity: 60.0 weighted on predicted BG due to delta;COB: 0, minGuardBG 4.0 (UAM), " +
            "IOBpredBG 4.0; minGuardBG 4.0 (UAM) < 4.5${DetermineBasalBoost.LOW_SUSPEND_TAG}"
        assertThat(BoostRecord.orefText(suspended))
            .isEqualTo("COB: 0, minGuardBG 4.0 (UAM), IOBpredBG 4.0; minGuardBG 4.0 (UAM) < 4.5${DetermineBasalBoost.LOW_SUSPEND_TAG}")
    }

    @Test fun `the suspend numbers are read as V1 wrote them, decimal comma included`() {
        assertThat(BoostRecord.suspendLevels("IOBpredBG 4.0; minGuardBG 4.0 (UAM) < 4.5${DetermineBasalBoost.LOW_SUSPEND_TAG}")).isEqualTo("4.0" to "4.5")
        assertThat(BoostRecord.suspendLevels("minGuardBG 4,1 (IOB) < 4,4${DetermineBasalBoost.LOW_SUSPEND_TAG}")).isEqualTo("4,1" to "4,4")
        assertThat(BoostRecord.suspendLevels("minPredBG 70, minGuardBG 85 (IOB), IOBpredBG 90; Eventual BG 75 < 100. ${DetermineBasalBoost.LOW_SUSPEND_TAG}")).isNull()
    }

    @Test fun `V1's SMB line is renamed and the dosing ISF is read from it`() {
        assertThat(BoostRecord.renameStandardDose("insulinReq 2.5. Microbolusing 2U. ")).isEqualTo("insulinReq 2.5. Standard dose 2U. ")
        assertThat(BoostRecord.dosingIsf("Dosing sensitivity: 34.56 weighted on predicted BG due to COB;")).isEqualTo(34.56)
        assertThat(BoostRecord.dosingIsf("no such tag")).isNull()
    }

    // ---- Delivered, filled by the loop ----

    @Test fun `the loop turns Proposes into Gave with the delivered amount`() {
        assertThat(BoostDelivered.reason("Proposes 1.00 U now. Meal under way. | x || y", 0.95)).isEqualTo("Gave 0.95 U now. Meal under way. | x || y")
        assertThat(BoostDelivered.reason("Proposes 1.00 U now. x", null)).isEqualTo("Proposes 1.00 U now. x")
        assertThat(BoostDelivered.reason("Proposes 1.20 U/h for 30 min. x", 0.5)).isEqualTo("Proposes 1.20 U/h for 30 min. x")
    }

    @Test fun `the loop adds deliveredSmbU to the dose object`() {
        val boost = BoostRecord.json(inputs(v6Trace()))
        val filled = BoostDelivered.record(boost, 0.95)
        assertThat(filled["dose"]!!.jsonObject["deliveredSmbU"]).isEqualTo(JsonPrimitive(0.95))
        assertThat(filled["dose"]!!.jsonObject["proposedSmbU"]).isEqualTo(JsonPrimitive(1.0))
        assertThat(BoostDelivered.record(boost, null)).isEqualTo(boost)
    }
}
