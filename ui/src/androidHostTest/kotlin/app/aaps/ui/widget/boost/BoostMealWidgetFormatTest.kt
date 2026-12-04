package app.aaps.ui.widget.boost

import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Closer
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Dose
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Limit
import app.aaps.ui.widget.boost.BoostMealWidgetFormat.Phase
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class BoostMealWidgetFormatTest {

    private fun record(json: String) = BoostMealWidgetFormat.read(Json.parseToJsonElement(json) as JsonObject)!!

    @Test
    fun `reads the parts of a record the widget shows`() {
        val r = record(
            """{"dose":{"proposedSmbU":1.2,"deliveredSmbU":0.95,"limitedBy":"tranche_hold","heldU":0.8,"raisedBy":["inactivity"]},
               "meal":{"state":"CONFIRMED","score":0.62,"ageCycles":3},"gate":{"open":true}}"""
        )
        assertThat(r.mealState).isEqualTo("CONFIRMED")
        assertThat(r.score).isEqualTo(0.62)
        assertThat(r.heldU).isEqualTo(0.8)
        assertThat(r.raised).isTrue()
        assertThat(BoostMealWidgetFormat.dose(r)).isEqualTo(Dose.GAVE to 0.95)
        assertThat(BoostMealWidgetFormat.limit(r)).isEqualTo(Limit.HELD)
        assertThat(BoostMealWidgetFormat.scorePercent(r)).isEqualTo(62)
    }

    @Test
    fun `no record and a closed gate show as such, before the meal state`() {
        assertThat(BoostMealWidgetFormat.read(null)).isNull()
        assertThat(BoostMealWidgetFormat.phase(null)).isEqualTo(Phase.NO_RECORD)
        val off = record("""{"meal":{"state":"COMMITTED"},"gate":{"open":false,"closedBy":"night_window"}}""")
        assertThat(BoostMealWidgetFormat.phase(off)).isEqualTo(Phase.OFF)
        assertThat(BoostMealWidgetFormat.closer(off.closedBy)).isEqualTo(Closer.NIGHT_WINDOW)
        assertThat(BoostMealWidgetFormat.closer(null)).isEqualTo(Closer.CLOSED)
        assertThat(BoostMealWidgetFormat.phaseColor(Phase.OFF)).isEqualTo(BoostMealWidgetFormat.phaseColor(Phase.NO_RECORD))
    }

    @Test
    fun `a record without a meal engine or with an unknown state says so`() {
        assertThat(BoostMealWidgetFormat.phase(record("""{"gate":{"open":true}}"""))).isEqualTo(Phase.ENGINE_UNAVAILABLE)
        assertThat(BoostMealWidgetFormat.phase(record("""{"meal":{"state":"NEW_STATE"}}"""))).isEqualTo(Phase.ENGINE_UNAVAILABLE)
        assertThat(BoostMealWidgetFormat.phase(record("""{"meal":{"state":"OBSERVING"}}"""))).isEqualTo(Phase.OBSERVING)
    }

    @Test
    fun `the meal phases take the overview colours`() {
        assertThat(BoostMealWidgetFormat.phaseColor(Phase.CONFIRMED)).isEqualTo(0xFFFF6E40.toInt())
        assertThat(BoostMealWidgetFormat.phaseColor(Phase.RECOVERING)).isEqualTo(0xFF26C6DA.toInt())
    }

    @Test
    fun `the dose is what the pump gave once it reports, else what was proposed`() {
        assertThat(BoostMealWidgetFormat.dose(record("""{"dose":{"proposedSmbU":1.2}}"""))).isEqualTo(Dose.PROPOSES to 1.2)
        assertThat(BoostMealWidgetFormat.dose(record("""{"dose":{"proposedSmbU":0.0}}"""))).isEqualTo(Dose.NONE to 0.0)
        assertThat(BoostMealWidgetFormat.dose(record("""{}"""))).isEqualTo(Dose.NONE to 0.0)
    }

    @Test
    fun `sizing outcomes are not limits, safety limits are, and a raise is blue`() {
        val sized = record("""{"dose":{"limitedBy":"v6_sizing"}}""")
        assertThat(BoostMealWidgetFormat.limit(sized)).isEqualTo(Limit.NONE)
        assertThat(BoostMealWidgetFormat.doseColor(sized)).isEqualTo(BoostWidgetFormat.WHITE)

        val maxIob = record("""{"dose":{"limitedBy":"max_iob","limitU":3.0,"raisedBy":["inactivity"]}}""")
        assertThat(BoostMealWidgetFormat.limit(maxIob)).isEqualTo(Limit.MAX_IOB)
        // A limit wins over a raise: what held the dose back is what matters at a glance.
        assertThat(BoostMealWidgetFormat.doseColor(maxIob)).isEqualTo(BoostWidgetFormat.RIBBON_WARNING)

        val raised = record("""{"dose":{"limitedBy":"none","raisedBy":["boost_scale"]}}""")
        assertThat(BoostMealWidgetFormat.doseColor(raised)).isEqualTo(0xFF42A5F5.toInt())
    }

    @Test
    fun `a hold under a sizing outcome still shows as held, and unknown codes as limited`() {
        assertThat(BoostMealWidgetFormat.limit(record("""{"dose":{"limitedBy":"none","heldU":0.4}}"""))).isEqualTo(Limit.HELD)
        assertThat(BoostMealWidgetFormat.limit(record("""{"dose":{"limitedBy":"cumulative_60m"}}"""))).isEqualTo(Limit.HOURLY)
        assertThat(BoostMealWidgetFormat.limit(record("""{"dose":{"limitedBy":"night_mode"}}"""))).isEqualTo(Limit.NIGHT)
        assertThat(BoostMealWidgetFormat.limit(record("""{"dose":{"limitedBy":"lgs_threshold"}}"""))).isEqualTo(Limit.LOW)
        assertThat(BoostMealWidgetFormat.limit(record("""{"dose":{"limitedBy":"something_new"}}"""))).isEqualTo(Limit.OTHER)
    }

    @Test
    fun `a malformed value is read as absent rather than throwing`() {
        val r = record("""{"dose":{"proposedSmbU":"x","raisedBy":"inactivity"},"meal":{"state":["CONFIRMED"]},"gate":{"open":"yes"}}""")
        assertThat(r.proposedSmbU).isNull()
        assertThat(r.raised).isFalse()
        assertThat(r.mealState).isNull()
        assertThat(r.gateOpen).isTrue()
    }

    @Test
    fun `the score bar is clamped to 0 to 100`() {
        assertThat(BoostMealWidgetFormat.scorePercent(null)).isEqualTo(0)
        assertThat(BoostMealWidgetFormat.scorePercent(record("""{"meal":{"state":"IDLE","score":1.7}}"""))).isEqualTo(100)
        assertThat(BoostMealWidgetFormat.scorePercent(record("""{"meal":{"state":"IDLE","score":-0.2}}"""))).isEqualTo(0)
    }

    @Test
    fun `text grows with the widget and stays within its limits`() {
        val small = BoostMealWidgetFormat.computeTextSizes(250, 110, 110)
        assertThat(small.phase).isWithin(1e-4f).of(15f)
        val large = BoostMealWidgetFormat.computeTextSizes(500, 360, 180)
        assertThat(large.phase).isWithin(1e-4f).of(26f)
        val tiny = BoostMealWidgetFormat.computeTextSizes(50, 20, 110)
        assertThat(tiny.label).isWithin(1e-4f).of(9f)
    }
}
