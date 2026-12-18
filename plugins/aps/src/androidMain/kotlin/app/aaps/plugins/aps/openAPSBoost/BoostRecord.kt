package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.configuration.Constants
import app.aaps.core.keys.interfaces.BooleanPreferenceKey
import app.aaps.core.keys.interfaces.DoublePreferenceKey
import app.aaps.core.keys.interfaces.IntPreferenceKey
import app.aaps.core.keys.interfaces.LongPreferenceKey
import app.aaps.core.keys.interfaces.PreferenceItem
import app.aaps.core.keys.interfaces.PreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.StringPreferenceKey
import app.aaps.core.keys.interfaces.UnitDoublePreferenceKey
import app.aaps.core.ui.compose.preference.PreferenceSubScreenDef
import app.aaps.core.objects.aps.BoostDelivered.units2
import app.aaps.plugins.aps.openAPSBoostV5.MealHypothesis
import app.aaps.plugins.aps.openAPSBoostV5.GateReductions
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Which limit decided this cycle's SMB, and what raised it. The seam sets it where each limit or raise is
 * applied; the last limit that lowered the dose is the one that decided it. Recording only: nothing here
 * changes a dose.
 */
internal class BoostDoseTrace {

    var doser = "v1"
    var limitedBy = "none"
        private set
    var limitU: Double? = null
        private set
    var brake: String? = null
        private set
    val raisedBy = mutableListOf<String>()
    var heldU: Double? = null
    var releasedU: Double? = null
    var v1SmbU: Double? = null
    var v6SmbU: Double? = null

    fun limit(by: String, u: Double? = null, brake: String? = null) {
        limitedBy = by
        limitU = u
        this.brake = brake
    }

    fun raise(by: String) {
        if (by !in raisedBy) raisedBy += by
    }

    /** V1's own result: a low suspend, SMB off (by night mode or otherwise), or the limit V1 stated, and V1's raises. */
    fun v1(units: Double?, smbAllowed: Boolean, nightMode: Boolean, v1Limit: Pair<String, Double?>?, boostScaleRaised: Boolean, inactive: Boolean) {
        v1SmbU = units
        // A low suspend zeroes the temp as well, which SMB off alone never does, so it is the one to name.
        if (v1Limit?.first == "lgs_threshold" || v1Limit?.first == "low_suspend") limit(v1Limit.first)
        else if (!smbAllowed) limit(if (nightMode) "night_mode" else "smb_off")
        else v1Limit?.let { (by, u) -> limit(by, u) }
        if (boostScaleRaised) raise("boost_scale")
        if (inactive) raise("inactivity")
    }

    /** V6 replaced V1's SMB: its own sizing limit, then the seam's non-meal or post-rescue cap if that lowered it. */
    fun v6Override(engine: Triple<String, Double?, String?>, v6FinalU: Double, cappedU: Double, inMealState: Boolean, v1WouldU: Double) {
        doser = "v6"
        limit(engine.first, engine.second, engine.third)
        if (cappedU < v6FinalU) limit(if (inMealState) "post_rescue" else "non_meal_cap", v1WouldU)
        // V1's Boost scale sized V1's dose, which decides V6's only when the cap to V1 bound.
        else raisedBy.remove("boost_scale")
    }

    /** The confirm tranche held part of the dose back, or released an earlier hold into it. */
    fun tranche(beforeU: Double, afterU: Double, stillHeldU: Double) {
        if (afterU < beforeU) limit("tranche_hold")
        heldU = stillHeldU.takeIf { it > 0.0 }
        releasedU = (afterU - beforeU).takeIf { it > 0.0 }
    }

    /** V6 stood aside (asleep or gate closed) and V1's SMB stands; a limit V1 stated still decides it. */
    fun standAside(closedBy: String, smbAllowed: Boolean) {
        if (smbAllowed && limitedBy == "none") limit(closedBy)
    }
}

/** What one cycle stated, for the readable reason and the `boost` object. Glucose values in mg/dL. */
internal data class BoostRecordInputs(
    val version: String,
    val mmol: Boolean,
    val trace: BoostDoseTrace,
    val proposedSmbU: Double?,
    val tempRateUh: Double?,
    val tempMin: Int?,
    val currentBasal: Double,
    val bg: Double?,
    val delta: Double,
    val eventualBg: Double?,
    val iobU: Double?,
    val cobG: Double?,
    val profileIsf: Double,
    val isfAtTarget: Double?,
    val currentIsf: Double?,
    val dosingIsf: Double?,
    val useTdd: Boolean,
    val tdd: Double?,
    val velocityPct: Double,
    val autosens: Double?,
    val activityPct: Int,
    val mealState: String?,
    val mealScore: Double?,
    val mealAgeCycles: Int?,
    val gateOpen: Boolean,
    val closedBy: String?,
    val sleepState: String?,
    val lieIn: Boolean,
    val postRescue: Boolean,
    val maxIobU: Double,
    val boostMaxIobU: Double,
    val committedCapU: Double,
    val confirmedCapU: Double,
    val smb60mU: Double,
    val cumulativeCapU: Double,
    val mlHypoRisk: Double?,
    val mlMealLikely: Double?,
    val stepsFeed: String,
    val steps60: Int?,
    val debug: String,
    val settingsHash: String?,
    val settings: JsonObject?,
    /** The low glucose suspend threshold setting, in mg/dL. */
    val lgsThresholdMgdl: Double?,
    /** The lowest forecast and the suspend level it fell below, as V1 wrote them, or null when V1 did not suspend there. */
    val suspendLevels: Pair<String, String>? = null,
)

internal object BoostRecord {

    const val SCHEMA = 1
    const val SEPARATOR = " || "

    /** V1's SMB line, renamed where it survives so that it is not read as the dose given. */
    fun renameStandardDose(reason: String): String = reason.replace("Microbolusing ", "Standard dose ")

    /**
     * V1's oref text as shown under the summary: its SMB line renamed, and without the dosing sensitivity, which
     * is in mg/dL and in the summary already. The suspend line and tag stay: the safety monitor reads them.
     */
    fun orefText(v1Reason: String): String = renameStandardDose(v1Reason).replace(DOSING_SENS_SENTENCE, "")

    private val DOSING_SENS = Regex("Dosing sensitivity: (-?[0-9]+(\\.[0-9]+)?)")
    private val DOSING_SENS_SENTENCE = Regex("Dosing sensitivity: [^;]*;\\s*")
    /** V1's suspend line, read as text since its numbers are in the user's locale and units. */
    private val SUSPEND_LINE = Regex("minGuardBG ([-0-9.,]+) \\([^)]*\\) < ([-0-9.,]+)${Regex.escape(DetermineBasalBoost.LOW_SUSPEND_TAG)}")

    /** The lowest forecast and the suspend level from V1's suspend line, or null when V1 did not suspend on it. */
    fun suspendLevels(reason: String): Pair<String, String>? = SUSPEND_LINE.find(reason)?.let { it.groupValues[1] to it.groupValues[2] }
    private val STANDARD_MAX_BOLUS = Regex("standardMaxBolus ([0-9]+(\\.[0-9]+)?)")
    private val MAX_IOB_CAPPED = Regex("max_iob [0-9.]+, ")
    /** V1's text where glucose, or the lowest predicted, is below the suspend threshold. Read without its numbers, which are in the user's locale. */
    private val BELOW_THRESHOLD = Regex("minGuardBG \\S+ \\([^)]*\\) < ")

    /** V1's dosing ISF, which it states only in its reason. */
    fun dosingIsf(reason: String): Double? = DOSING_SENS.find(reason)?.groupValues?.get(1)?.toDoubleOrNull()

    /**
     * The limit V1 applied to its own SMB, read from the tags V1 already writes at that point, so V1's engine
     * is untouched. V1 clamps insulinReq to max IOB and then the SMB to the per-dose limit, so the later one
     * wins. A cap counts only when V1 still gave a dose; V1 writes the per-dose tag before it checks the SMB
     * interval, and also when a Boost tier sized above it, so the per-dose limit counts only when the dose is
     * that limit. Null when V1 stated none.
     */
    fun v1Limit(reason: String, units: Double?, bolusStepU: Double, maxIobU: Double, cumulativeCapU: Double): Pair<String, Double?>? {
        val dosed = (units ?: 0.0) > 0.0
        val maxBolus = STANDARD_MAX_BOLUS.find(reason)?.groupValues?.get(1)?.toDoubleOrNull()
        return when {
            reason.contains(DetermineBasalBoost.LOW_SUSPEND_TAG) -> (if (BELOW_THRESHOLD.containsMatchIn(reason)) "lgs_threshold" else "low_suspend") to null
            reason.contains("Cumulative SMB cap") && reason.contains("reached") -> "cumulative_60m" to cumulativeCapU
            reason.contains("> max_iob ") -> "max_iob" to maxIobU
            dosed && maxBolus != null && abs(units!! - maxBolus) < bolusStepU + 1e-9 -> "max_bolus" to maxBolus
            dosed && MAX_IOB_CAPPED.containsMatchIn(reason) -> "max_iob" to maxIobU
            else -> null
        }
    }

    /**
     * The limit inside V6's own sizing. The engine applies, in order: the velocity factor, the state cap, then
     * `applyPhase3`'s hard gates (which return zero), the max IOB clamp, the soft brakes and the spike cap. The
     * latest that lowered a dose decides it, and a brake on a dose that was already zero decides nothing.
     */
    fun v6EngineLimit(
        r: GateReductions,
        state: MealHypothesis,
        sizedU: Double,
        velocityFactor: Double,
        stateCappedU: Double,
        iobU: Double,
        confirmedCapU: Double,
        committedCapU: Double,
        boostMaxIobU: Double,
    ): Triple<String, Double?, String?> {
        val softBrakes = listOf(
            "iob_headroom" to r.iobHeadroomBrake,
            "post_action_risk" to r.postActionRiskCheck,
            "deceleration" to r.decelerationBrake,
            "sensor_quality" to r.sensorQualityCheck,
        ).filter { it.second < 1.0 }
        val headroomU = maxOf(0.0, boostMaxIobU - iobU)
        return when {
            r.hardGateFired != null -> Triple("v6_brake", null, "hard_gate:${r.hardGateFired}")
            stateCappedU <= 0.0 -> Triple("v6_sizing", null, null)
            r.maxIobClampApplied && headroomU <= 0.0 -> Triple("max_iob_headroom", boostMaxIobU, null)
            r.dynamicSpikeCapped -> Triple("v6_brake", null, "spike_cap")
            softBrakes.isNotEmpty() -> Triple("v6_brake", null, softBrakes.minBy { it.second }.first)
            r.maxIobClampApplied -> Triple("max_iob_headroom", boostMaxIobU, null)
            stateCappedU < sizedU - 1e-9 && state == MealHypothesis.CONFIRMED -> Triple("confirmed_cap", confirmedCapU, null)
            stateCappedU < sizedU - 1e-9 -> Triple("committed_cap", committedCapU, null)
            velocityFactor < 1.0 -> Triple("v6_brake", null, "velocity")
            else -> Triple("v6_sizing", null, null)
        }
    }

    private val NIGHT_RULES = setOf("sleep", "night_window", "night_mode", "lie_in", "gate_closed")

    private fun closedByWords(by: String?): String = when (by) {
        "night_window" -> "night window"
        "night_mode" -> "night mode"
        "sleep" -> "asleep"
        "lie_in" -> "lie-in"
        "high_tt" -> "high temp target"
        else -> "closed"
    }

    fun phaseWords(state: String?, gateOpen: Boolean, closedBy: String? = null): String = when {
        !gateOpen && closedBy == "high_tt" -> "Boost off for a high temp target (standard dosing)"
        !gateOpen -> "Night or sleep rules (standard dosing)"
        state == null -> "Boost's meal engine unavailable (standard dosing)"
        state == MealHypothesis.IDLE.name -> "No meal seen"
        state == MealHypothesis.OBSERVING.name -> "Watching a rise"
        state == MealHypothesis.CONFIRMED.name -> "Meal confirmed"
        state == MealHypothesis.COMMITTED.name -> "Meal under way"
        state == MealHypothesis.RECOVERING.name -> "After the meal"
        else -> state
    }

    /**
     * What held the dose back. Where a setting decides the limit, its name as the settings screen shows it
     * follows, so a user can find what to change. [lgsThreshold] is the threshold setting, formatted, and
     * [suspend] the lowest forecast and the suspend level from V1's text.
     */
    fun limitWords(by: String, u: Double?, brake: String?, lgsThreshold: String?, suspend: Pair<String, String>? = null): String {
        val x = u?.let { units2(it) } ?: "?"
        return when (by) {
            "none" -> "The full calculated amount"
            "v6_sizing" -> "Boost's meal sizing"
            "non_meal_cap" -> "No more than the standard dose until a meal is confirmed"
            "confirmed_cap" -> "The meal-dose limit of $x U (setting: Meal dose cap, confirmed (U))"
            "committed_cap" -> "The meal-dose limit of $x U (setting: Meal dose cap, committed (U))"
            "post_rescue" -> "Held back after a recent low"
            "max_iob" -> "Insulin on board at its limit ($x U, setting: Max IOB for SMB)"
            "max_bolus", "smb_minutes" -> "The per-dose limit of $x U (settings: Max minutes of basal to limit SMB, or UAM max minutes of basal to limit SMB)"
            "cumulative_60m" -> "$x U given in the last hour, the hourly limit (setting: Cumulative SMB cap (60 min))"
            "tranche_hold" -> "${u?.let { "$x U" } ?: "Part"} held to see if the rise continues"
            "low_suspend", "predicted_low" -> "Low predicted"
            // Glucose now or its lowest forecast; the engine suspends at the higher of the setting and a level from the target.
            // V1 suspends on glucose now as well, and its forecast can sit above that, so the text names both.
            // The setting's value is named only when the level differs from it. V1's numbers may use a decimal comma.
            "lgs_threshold" -> suspend?.let { (lowest, level) ->
                val fromTarget = lgsThreshold != null && lgsThreshold != level.replace(',', '.')
                "Glucose now or its lowest forecast ($lowest) is below the suspend level $level (setting: Low glucose suspend threshold${if (fromTarget) ", $lgsThreshold, or the level from the target" else ""})"
            } ?: "Glucose below or predicted below the suspend level (setting: Low glucose suspend threshold${lgsThreshold?.let { ", $it" } ?: ""}, or higher from the target)"
            "night_mode" -> "Night or sleep rules (setting: Enable Night Mode)"
            "sleep", "night_window", "lie_in", "gate_closed" -> "Night or sleep rules"
            "smb_off" -> "Microboluses off (setting, schedule or temp target)"
            "smb_interval" -> "Too soon after the last bolus (the SMB interval)"
            "v6_brake" -> "Boost's brakes${brake?.let { " ($it)" } ?: ""}"
            "max_iob_headroom" -> "Boost's insulin-on-board ceiling (${u?.let { "$x U, " } ?: ""}settings: the lower of Boost Max IOB and Max IOB for SMB)"
            "recovery_tt" -> "The limit under Boost's post-exercise recovery target (${u?.let { "$x U, settings: SMB Reduction Factor and Standard dose cap (U)" } ?: "setting: SMB Reduction Factor"})"
            "high_tt" -> "A high temp target switched Boost off"
            else -> by
        }
    }

    fun raiseWords(by: String, activityPct: Int): String = when (by) {
        "inactivity" -> "Raised to $activityPct% for low activity (setting: Inactivity Profile Percent)"
        "brake_floor" -> "Raised by the composed brake floor"
        "velocity_budget" -> "Raised by the high-glucose hold"
        "primer_bolus", "primer_temp" -> "Raised by the early meal primer"
        "boost_scale" -> "Raised by V1's Boost scale (setting: Standard dose scale)"
        else -> by
    }

    private fun glucose(mgdl: Double, mmol: Boolean): String =
        if (mmol) String.format(Locale.ROOT, "%.1f", mgdl * Constants.MGDL_TO_MMOLL) else mgdl.roundToLong().toString()

    private fun signedGlucose(mgdl: Double, mmol: Boolean): String = (if (mgdl >= 0) "+" else "") + glucose(mgdl, mmol)

    private fun isf(mgdl: Double, mmol: Boolean): String =
        if (mmol) String.format(Locale.ROOT, "%.1f", mgdl * Constants.MGDL_TO_MMOLL) else String.format(Locale.ROOT, "%.1f", mgdl)

    private fun arrow(delta: Double): String = when {
        delta > 5 -> "↑"
        delta > 2 -> "↗"
        delta >= -2 -> "→"
        delta >= -5 -> "↘"
        else -> "↓"
    }

    /** The release, never more than the dose, since a later cap (the recovery target) can lower the dose after it. */
    private fun releasedU(i: BoostRecordInputs): Double? = i.trace.releasedU?.let { minOf(it, i.proposedSmbU ?: 0.0) }?.takeIf { it > 0.0 }

    /** True when the limit is one of the sizing outcomes rather than a safety limit holding the dose back. */
    private fun isSizing(by: String) = by == "none" || by == "v6_sizing"

    fun headline(i: BoostRecordInputs): String {
        val t = i.trace
        val smb = i.proposedSmbU ?: 0.0
        val highTemp = i.tempRateUh != null && i.tempMin != null && i.tempMin > 0 && i.tempRateUh > i.currentBasal
        val zeroTemp = i.tempRateUh != null && i.tempMin != null && i.tempMin > 0 && i.tempRateUh == 0.0
        // The tranche hold names its amount, which is in heldU rather than limitU.
        val why = limitWords(t.limitedBy, if (t.limitedBy == "tranche_hold") t.heldU else t.limitU, t.brake, i.lgsThresholdMgdl?.let { glucose(it, i.mmol) }, i.suspendLevels)
        // On a closed gate the phase already says why V6 stood aside.
        val whyAfterPhase = if (!i.gateOpen && (t.limitedBy in NIGHT_RULES || t.limitedBy == "high_tt")) "" else " $why."
        val raises = t.raisedBy.joinToString("") { " ${raiseWords(it, i.activityPct)}." } +
            (t.heldU?.takeIf { t.limitedBy != "tranche_hold" }?.let { " ${units2(it)} U held to see if the rise continues." } ?: "") +
            (releasedU(i)?.let { " Includes ${units2(it)} U released from the earlier hold." } ?: "")
        val phase = phaseWords(i.mealState, i.gateOpen, i.closedBy)
        val temp = if (highTemp) "${units2(i.tempRateUh!!)} U/h for ${i.tempMin} min" else null
        return when {
            smb > 0.0 -> {
                val standard = t.v1SmbU?.takeIf { t.doser == "v6" && abs(it - smb) >= 0.005 }?.let { " (standard dose would be ${units2(it)} U)" } ?: ""
                "Proposes ${units2(smb)} U now${temp?.let { " + $it" } ?: ""}. $phase.${if (whyAfterPhase.isEmpty()) "" else " $why$standard."}$raises"
            }
            zeroTemp -> "Stopped insulin: ${if (isSizing(t.limitedBy)) "glucose predicted below target" else why}."
            temp != null -> "Proposes $temp. $phase.$whyAfterPhase$raises"
            else -> "No extra insulin: ${if (isSizing(t.limitedBy)) "no dose needed" else why}."
        }
    }

    /** The readable summary: the headline, then the labelled parts, separated by " | ". */
    fun summary(i: BoostRecordInputs): String {
        val parts = mutableListOf(headline(i))
        if (i.bg != null) {
            parts += "Glucose: ${glucose(i.bg, i.mmol)} ${arrow(i.delta)} ${signedGlucose(i.delta, i.mmol)}/5min" +
                (i.eventualBg?.let { ", heading to ${glucose(it, i.mmol)}" } ?: "")
        }
        parts += "Insulin: IOB ${i.iobU?.let { units2(it) } ?: "?"} U, COB ${i.cobG?.roundToLong() ?: 0} g"
        val currentIsf = i.currentIsf?.let { isf(it, i.mmol) } ?: "?"
        parts += "Sensitivity: ISF $currentIsf (profile ${isf(i.profileIsf, i.mmol)})" +
            (i.dosingIsf?.let { isf(it, i.mmol) }?.takeIf { it != currentIsf }?.let { ", dosing ISF $it" } ?: "")
        // With the gate open the headline's phase says it all; the headline also names what held the dose.
        if (!i.gateOpen) parts += "Boost off: ${closedByWords(i.closedBy)}"
        return parts.joinToString(" | ")
    }

    private fun JsonObjectBuilder.num(key: String, v: Double?, decimals: Int = 3) {
        if (v == null || !v.isFinite()) return
        val f = Math.pow(10.0, decimals.toDouble())
        put(key, (v * f).roundToLong() / f)
    }

    private fun JsonObjectBuilder.num(key: String, v: Int?) {
        if (v != null) put(key, v)
    }

    private fun JsonObjectBuilder.str(key: String, v: String?) {
        if (v != null) put(key, v)
    }

    /** The `boost` object. Absent values are left out rather than written as zero. */
    fun json(i: BoostRecordInputs): JsonObject = buildJsonObject {
        val t = i.trace
        put("schema", SCHEMA)
        put("app", "aaps")
        put("version", i.version)
        put("mode", "active")
        put("dose", buildJsonObject {
            num("proposedSmbU", i.proposedSmbU)
            num("v1SmbU", t.v1SmbU)
            num("v6SmbU", t.v6SmbU)
            num("tempRateUh", i.tempRateUh)
            num("tempMin", i.tempMin)
            put("doser", t.doser)
            put("limitedBy", t.limitedBy)
            num("limitU", t.limitU)
            str("brake", t.brake)
            putJsonArray("raisedBy") { t.raisedBy.forEach { add(it) } }
            num("heldU", t.heldU)
            num("releasedU", releasedU(i))
        })
        if (i.mealState != null) put("meal", buildJsonObject {
            put("state", i.mealState)
            num("score", i.mealScore)
            num("ageCycles", i.mealAgeCycles)
        })
        put("gate", buildJsonObject {
            put("open", i.gateOpen)
            str("closedBy", i.closedBy)
            str("sleepState", i.sleepState)
            put("lieIn", i.lieIn)
            put("postRescue", i.postRescue)
        })
        if (i.bg != null) put("glucose", buildJsonObject {
            num("bg", i.bg, 0)
            num("delta", i.delta, 1)
            num("eventual", i.eventualBg, 0)
            num("iobU", i.iobU)
            num("cobG", i.cobG, 1)
        })
        put("isf", buildJsonObject {
            num("profile", i.profileIsf, 1)
            num("atTarget", i.isfAtTarget, 1)
            num("current", i.currentIsf, 1)
            num("dosing", i.dosingIsf, 1)
            put("useTdd", i.useTdd)
            num("tdd", i.tdd, 2)
            num("velocityPct", i.velocityPct, 0)
            num("autosens", i.autosens, 2)
            put("activityPct", i.activityPct)
        })
        put("limits", buildJsonObject {
            num("maxIobU", i.maxIobU)
            num("boostMaxIobU", i.boostMaxIobU)
            num("committedCapU", i.committedCapU)
            num("confirmedCapU", i.confirmedCapU)
            num("smb60mU", i.smb60mU)
            num("cumulativeCapU", i.cumulativeCapU)
            num("lgsThresholdMgdl", i.lgsThresholdMgdl, 0)
        })
        if (i.mlHypoRisk != null || i.mlMealLikely != null) put("ml", buildJsonObject {
            num("hypoRisk", i.mlHypoRisk)
            num("mealLikely", i.mlMealLikely)
        })
        put("steps", buildJsonObject {
            put("available", i.stepsFeed != "none")
            put("feed", i.stepsFeed)
            num("last60", i.steps60)
        })
        put("debug", i.debug)
        str("settingsHash", i.settingsHash)
        i.settings?.let { put("settings", it) }
    }

    /**
     * Every value on the Boost screens, by preference key, sorted so the hash is stable. A key auto-config
     * wrote, and which still holds the value it wrote, is listed under `autoConfigSet`.
     */
    fun settings(items: List<PreferenceItem>, preferences: Preferences, autoConfigWritten: Map<String, Double>): JsonObject {
        val values = sortedMapOf<String, JsonPrimitive>()
        fun walk(list: List<PreferenceItem>) {
            for (item in list) when (item) {
                is PreferenceSubScreenDef -> walk(item.items)
                is PreferenceKey -> value(item, preferences)?.let { values[item.key] = it }
            }
        }
        walk(items)
        val auto = values.filter { (k, v) ->
            val written = autoConfigWritten[k] ?: return@filter false
            val now = v.content.toBooleanStrictOrNull()?.let { if (it) 1.0 else 0.0 } ?: v.content.toDoubleOrNull()
            now != null && abs(now - written) < 1e-9
        }.keys
        return buildJsonObject {
            values.forEach { (k, v) -> put(k, v) }
            putJsonArray("autoConfigSet") { auto.forEach { add(it) } }
        }
    }

    private fun value(key: PreferenceKey, p: Preferences): JsonPrimitive? = when (key) {
        is BooleanPreferenceKey -> JsonPrimitive(p.getIfExists(key) ?: key.defaultValue)
        is DoublePreferenceKey -> JsonPrimitive(p.getIfExists(key) ?: key.defaultValue)
        is UnitDoublePreferenceKey -> JsonPrimitive(p.getIfExists(key) ?: key.defaultValue)
        is IntPreferenceKey -> JsonPrimitive(p.getIfExists(key) ?: key.defaultValue)
        is LongPreferenceKey -> JsonPrimitive(p.getIfExists(key) ?: key.defaultValue)
        is StringPreferenceKey -> JsonPrimitive(p.getIfExists(key) ?: key.defaultValue)
        else -> null
    }

    /** First 16 hex characters of the SHA-256 of the settings JSON. */
    fun hash(settings: JsonObject): String =
        MessageDigest.getInstance("SHA-256").digest(settings.toString().toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    /** How long the full settings ride on every record after they fall due. */
    const val SETTINGS_REPEAT_MS = 15 * 60 * 1000L

    /**
     * Whether this record carries the full settings. The device status is debounced and built from the
     * newest run, so a re-run seconds after the one that carried them would otherwise replace them.
     */
    fun carriesSettings(due: Boolean, now: Long, lastDueMs: Long): Boolean = due || now - lastDueMs in 0 until SETTINGS_REPEAT_MS
}
