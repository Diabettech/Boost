package app.aaps.ui.widget.boost

import androidx.annotation.ColorInt
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.ui.UiStrings
import app.aaps.ui.compose.overview.boost.BoostOverviewDataProvider
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Closer
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Dose
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Limit
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Phase
import dev.zacsweers.metro.Inject
import java.util.Locale

/** Everything one Boost meal widget shows. The bobble, IOB, DynISF and target are those of the Boost widget. */
data class BoostMealWidgetState(
    val base: BoostWidgetState,
    val phaseText: String,
    @ColorInt val phaseColor: Int,
    val doseText: String,
    @ColorInt val doseColor: Int,
    val scorePercent: Int,
    val scoreText: String,
    /** The first part of the Boost reason, for the large widget; empty without a record. */
    val reasonText: String
)

/**
 * Gathers the Boost meal widgets' values from the `boost` record. [BoostOverviewDataProvider] gives the
 * record of this phone's loop, or on AAPSClient the one in the Nightscout device status, so the widgets
 * work the same for a loop user and a follower.
 */
@Inject
class BoostMealWidgetStateLoader(
    private val boostWidgetStateLoader: BoostWidgetStateLoader,
    private val boostOverviewDataProvider: BoostOverviewDataProvider,
    private val rh: TextResolver
) {

    suspend fun loadState(appWidgetId: Int): BoostMealWidgetState {
        val base = boostWidgetStateLoader.loadState(appWidgetId)
        val status = boostOverviewDataProvider.getBoostStatus()
        val record = BoostMealWidgetFormat.read(status.boostRecord)
        val phase = BoostMealWidgetFormat.phase(record)
        return BoostMealWidgetState(
            base = base,
            phaseText = phaseText(phase, record),
            phaseColor = BoostMealWidgetFormat.phaseColor(phase),
            doseText = record?.let { doseText(it, phase) } ?: "--",
            doseColor = record?.let { BoostMealWidgetFormat.doseColor(it) } ?: BoostWidgetFormat.WHITE,
            scorePercent = BoostMealWidgetFormat.scorePercent(record),
            scoreText = record?.score?.let { String.format(Locale.getDefault(), "%.2f", it) } ?: "--",
            reasonText = status.boostHeadline
        )
    }

    private fun phaseText(phase: Phase, record: BoostMealWidgetFormat.Record?): String = when (phase) {
        Phase.NO_RECORD          -> rh.gs(UiStrings.boost_meal_no_record)
        Phase.OFF                -> rh.gs(UiStrings.boost_meal_off, closerText(BoostMealWidgetFormat.closer(record?.closedBy)))
        Phase.ENGINE_UNAVAILABLE -> rh.gs(UiStrings.boost_meal_engine_unavailable)
        Phase.IDLE               -> rh.gs(UiStrings.boost_meal_idle)
        Phase.OBSERVING          -> rh.gs(UiStrings.boost_meal_observing)
        Phase.CONFIRMED          -> rh.gs(UiStrings.boost_meal_confirmed)
        Phase.COMMITTED          -> rh.gs(UiStrings.boost_meal_committed)
        Phase.RECOVERING         -> rh.gs(UiStrings.boost_meal_recovering)
    }

    private fun closerText(closer: Closer): String = rh.gs(
        when (closer) {
            Closer.NIGHT_WINDOW -> UiStrings.boost_meal_off_night_window
            Closer.NIGHT_MODE   -> UiStrings.boost_meal_off_night_mode
            Closer.SLEEP        -> UiStrings.boost_meal_off_sleep
            Closer.LIE_IN       -> UiStrings.boost_meal_off_lie_in
            Closer.HIGH_TT      -> UiStrings.boost_meal_off_high_tt
            Closer.CLOSED       -> UiStrings.boost_meal_off_closed
        }
    )

    private fun units(u: Double): String = rh.gs(InterfacesStrings.format_insulin_units, u)

    private fun doseText(r: BoostMealWidgetFormat.Record, phase: Phase): String {
        val (kind, u) = BoostMealWidgetFormat.dose(r)
        val dose = when (kind) {
            Dose.GAVE     -> rh.gs(UiStrings.boost_meal_gave, units(u))
            Dose.PROPOSES -> rh.gs(UiStrings.boost_meal_proposes, units(u))
            Dose.NONE     -> rh.gs(UiStrings.boost_meal_no_smb)
        }
        val limit = BoostMealWidgetFormat.limit(r)
        val why = when {
            // The phase line already says why Boost is off.
            phase == Phase.OFF && limit in setOf(Limit.NIGHT, Limit.HIGH_TT) -> return dose
            limit != Limit.NONE -> limitText(limit, r)
            r.raised            -> rh.gs(UiStrings.boost_meal_raised)
            else                -> return dose
        }
        return rh.gs(UiStrings.boost_meal_dose_line, dose, why)
    }

    private fun limitText(limit: Limit, r: BoostMealWidgetFormat.Record): String = when (limit) {
        // The hold names its amount in heldU only; limitU is the cap, not what was held.
        Limit.HELD         -> r.heldU?.let { rh.gs(UiStrings.boost_meal_limit_held, units(it)) } ?: rh.gs(UiStrings.boost_meal_limit_part_held)
        Limit.MAX_IOB      -> rh.gs(UiStrings.boost_meal_limit_max_iob)
        Limit.PER_DOSE     -> rh.gs(UiStrings.boost_meal_limit_per_dose)
        Limit.HOURLY       -> rh.gs(UiStrings.boost_meal_limit_hourly)
        Limit.MEAL_CAP     -> rh.gs(UiStrings.boost_meal_limit_meal_cap)
        Limit.STANDARD_CAP -> rh.gs(UiStrings.boost_meal_limit_standard_cap)
        Limit.LOW          -> rh.gs(UiStrings.boost_meal_limit_low)
        Limit.AFTER_LOW    -> rh.gs(UiStrings.boost_meal_limit_after_low)
        Limit.NIGHT        -> rh.gs(UiStrings.boost_meal_limit_night)
        Limit.SMB_OFF      -> rh.gs(UiStrings.boost_meal_limit_smb_off)
        Limit.SMB_INTERVAL -> rh.gs(UiStrings.boost_meal_limit_smb_interval)
        Limit.BRAKES       -> rh.gs(UiStrings.boost_meal_limit_brakes)
        Limit.IOB_CEILING  -> rh.gs(UiStrings.boost_meal_limit_iob_ceiling)
        Limit.RECOVERY     -> rh.gs(UiStrings.boost_meal_limit_recovery)
        Limit.HIGH_TT      -> rh.gs(UiStrings.boost_meal_limit_high_tt)
        Limit.OTHER, Limit.NONE -> rh.gs(UiStrings.boost_meal_limit_other)
    }
}
