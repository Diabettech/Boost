package app.aaps.ui.widget.boost

import app.aaps.core.interfaces.overview.BoostV5State
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

/**
 * The pure rules of the Boost meal widgets, read from the `boost` record (schema 1) that Boost writes
 * into its result and the device status. Kept apart from the RemoteViews code so they can be tested on
 * the host. The widget never reads the flat `boostV5_*` fields, which are dropped after one release.
 */
object BoostMealWidgetFormat {

    private const val GREY: Int = 0xFF78909C.toInt()
    private const val BLUE: Int = 0xFF42A5F5.toInt()

    /** The parts of the record the widgets show. */
    data class Record(
        val mealState: String?,
        val score: Double?,
        val gateOpen: Boolean,
        val closedBy: String?,
        val limitedBy: String?,
        val limitU: Double?,
        val heldU: Double?,
        val raised: Boolean,
        val proposedSmbU: Double?,
        val deliveredSmbU: Double?
    )

    fun read(boost: JsonObject?): Record? {
        boost ?: return null
        val dose = boost["dose"] as? JsonObject
        val meal = boost["meal"] as? JsonObject
        val gate = boost["gate"] as? JsonObject
        fun JsonObject?.num(key: String) = runCatching { this?.get(key)?.jsonPrimitive?.doubleOrNull }.getOrNull()
        fun JsonObject?.str(key: String) = runCatching { this?.get(key)?.jsonPrimitive?.contentOrNull }.getOrNull()
        return Record(
            mealState = meal.str("state"),
            score = meal.num("score"),
            // A record without a gate cannot say Boost is off, so it is taken as open.
            gateOpen = runCatching { gate?.get("open")?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: true,
            closedBy = gate.str("closedBy"),
            limitedBy = dose.str("limitedBy"),
            limitU = dose.num("limitU"),
            heldU = dose.num("heldU"),
            raised = ((dose?.get("raisedBy") as? JsonArray)?.size ?: 0) > 0,
            proposedSmbU = dose.num("proposedSmbU"),
            deliveredSmbU = dose.num("deliveredSmbU")
        )
    }

    enum class Phase { NO_RECORD, OFF, ENGINE_UNAVAILABLE, IDLE, OBSERVING, CONFIRMED, COMMITTED, RECOVERING }

    fun phase(r: Record?): Phase = when {
        r == null          -> Phase.NO_RECORD
        !r.gateOpen        -> Phase.OFF
        r.mealState == null -> Phase.ENGINE_UNAVAILABLE
        else               -> Phase.entries.firstOrNull { it.name == r.mealState } ?: Phase.ENGINE_UNAVAILABLE
    }

    /** The meal state's colour from the Boost overview; grey while Boost is off or has no meal engine. */
    fun phaseColor(phase: Phase): Int = when (phase) {
        Phase.NO_RECORD, Phase.OFF, Phase.ENGINE_UNAVAILABLE -> GREY
        else                                                -> BoostV5State.fromName(phase.name).colorHex.toInt()
    }

    /** Why Boost is off, in the order the gate checks it. */
    enum class Closer { NIGHT_WINDOW, NIGHT_MODE, SLEEP, LIE_IN, HIGH_TT, CLOSED }

    fun closer(by: String?): Closer = when (by) {
        "night_window" -> Closer.NIGHT_WINDOW
        "night_mode"   -> Closer.NIGHT_MODE
        "sleep"        -> Closer.SLEEP
        "lie_in"       -> Closer.LIE_IN
        "high_tt"      -> Closer.HIGH_TT
        else           -> Closer.CLOSED
    }

    enum class Dose { GAVE, PROPOSES, NONE }

    /** What the dose part says, with the amount: delivered once the pump reports it, else proposed. */
    fun dose(r: Record): Pair<Dose, Double> = when {
        (r.deliveredSmbU ?: 0.0) > 0.0 -> Dose.GAVE to r.deliveredSmbU!!
        (r.proposedSmbU ?: 0.0) > 0.0  -> Dose.PROPOSES to r.proposedSmbU!!
        else                           -> Dose.NONE to 0.0
    }

    /**
     * What held the dose back, by the `limitedBy` codes of `BoostRecord.limitWords`. NONE for the sizing
     * outcomes, which are not limits.
     */
    enum class Limit {
        NONE, HELD, MAX_IOB, PER_DOSE, HOURLY, MEAL_CAP, STANDARD_CAP, LOW, AFTER_LOW, NIGHT, SMB_OFF,
        SMB_INTERVAL, BRAKES, IOB_CEILING, RECOVERY, HIGH_TT, OTHER
    }

    fun limit(r: Record): Limit = when (r.limitedBy) {
        null, "none", "v6_sizing"                                       -> if ((r.heldU ?: 0.0) > 0.0) Limit.HELD else Limit.NONE
        "tranche_hold"                                                  -> Limit.HELD
        "max_iob"                                                       -> Limit.MAX_IOB
        "max_bolus", "smb_minutes"                                      -> Limit.PER_DOSE
        "cumulative_60m"                                                -> Limit.HOURLY
        "committed_cap", "confirmed_cap"                                -> Limit.MEAL_CAP
        "non_meal_cap"                                                  -> Limit.STANDARD_CAP
        "low_suspend", "predicted_low", "lgs_threshold"                 -> Limit.LOW
        "post_rescue"                                                   -> Limit.AFTER_LOW
        "sleep", "night_window", "lie_in", "gate_closed", "night_mode" -> Limit.NIGHT
        "smb_off"                                                       -> Limit.SMB_OFF
        "smb_interval"                                                  -> Limit.SMB_INTERVAL
        "v6_brake"                                                      -> Limit.BRAKES
        "max_iob_headroom"                                              -> Limit.IOB_CEILING
        "recovery_tt"                                                   -> Limit.RECOVERY
        "high_tt"                                                       -> Limit.HIGH_TT
        else                                                            -> Limit.OTHER
    }

    /** Amber when something held the dose back, blue when Boost raised it, white otherwise. */
    fun doseColor(r: Record): Int = when {
        limit(r) != Limit.NONE -> BoostWidgetFormat.RIBBON_WARNING
        r.raised               -> BLUE
        else                   -> BoostWidgetFormat.WHITE
    }

    /** The meal score as a percentage for the bar; 0 without one. */
    fun scorePercent(r: Record?): Int = ((r?.score ?: 0.0) * 100).roundToInt().coerceIn(0, 100)

    data class TextSizes(val phase: Float, val line: Float, val label: Float, val value: Float, val timeAgo: Float)

    /**
     * Text sizes in sp, set from the size the launcher reports, as `autoSizeTextType` does nothing inside
     * RemoteViews. [baseHeightDp] is the widget's minimum height, where the base sizes fit.
     */
    fun computeTextSizes(widthDp: Int, heightDp: Int, baseHeightDp: Int): TextSizes {
        val scale = minOf(widthDp / 250f, heightDp / baseHeightDp.toFloat()).coerceIn(0.8f, 2.0f)
        return TextSizes(
            phase = (15f * scale).coerceIn(12f, 26f),
            line = (12f * scale).coerceIn(10f, 20f),
            label = (10f * scale).coerceIn(9f, 15f),
            value = (13f * scale).coerceIn(11f, 22f),
            timeAgo = (11f * scale).coerceIn(9f, 16f)
        )
    }
}
