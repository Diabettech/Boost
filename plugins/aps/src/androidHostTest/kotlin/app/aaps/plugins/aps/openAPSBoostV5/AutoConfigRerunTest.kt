package app.aaps.plugins.aps.openAPSBoostV5

import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.DoubleKey
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Reset auto-config values ([BoostV5AutoConfigApply.resetValue], [BoostV5AutoConfigApply.resetSwitch]) puts
 * raised settings back to their defaults and leaves lowered ones. Re-run auto-config is allowed by
 * [BoostV5AutoConfigApply.rerunAllowed] and runs onboarding again ([BoostV5AutoConfigApply.previewRerun]).
 */
class AutoConfigRerunTest {
    private val day = 24L * 60 * 60 * 1000

    private fun suggestion(tbr70: Double, sev54: Double) = BoostV5AutoConfig.compute(
        BoostV5AutoConfig.V1Profile(
            daysWithData = 14,
            bgReadingCount = 3500,
            tddMedianU = 49.6,
            manualBolusesU = listOf(4.0, 4.0, 5.0, 5.0, 5.0, 6.0, 6.0, 6.0, 6.0, 6.0),
            smbAmountsU = listOf(0.5, 0.5, 0.5, 0.5, 0.5),
            tbrBelow70Pct = tbr70,
            timeBelow54Pct = sev54,
            meanGlucoseMgdl = 130.0,
            currentMaxBolusU = 10.0,
            tranche = TrancheThresholdDeriver.Derivation(
                emptyList(), nSmall = 20, nLarge = 20, threshold = 0.60, youdenJ = 0.7,
                shortfall = TrancheThresholdDeriver.Shortfall.NONE
            )
        )
    )!!

    @Test fun `reset puts a raised value back to its default and leaves a lowered one`() {
        val committed = DoubleKey.ApsBoostV5CommittedCapU // default 0.5
        assertThat(BoostV5AutoConfigApply.resetValue(committed, 1.85)).isEqualTo(committed.defaultValue)
        assertThat(BoostV5AutoConfigApply.resetValue(committed, 0.4)).isEqualTo(0.4)
        assertThat(BoostV5AutoConfigApply.resetValue(committed, null)).isEqualTo(committed.defaultValue)
        val aggression = DoubleKey.ApsBoostV5Aggression // default 1.0
        assertThat(BoostV5AutoConfigApply.resetValue(aggression, 1.6)).isEqualTo(1.0)
        assertThat(BoostV5AutoConfigApply.resetValue(aggression, 0.7)).isEqualTo(0.7)
        val primer = DoubleKey.ApsBoostV5PrimerCapU // default 0.0
        assertThat(BoostV5AutoConfigApply.resetValue(primer, 0.75)).isEqualTo(0.0)
    }

    @Test fun `for Hypo Caution and the tranche threshold a raise is a lower value`() {
        val tranche = DoubleKey.ApsBoostV5TrancheThreshold // default 0.48; lower releases more insulin
        assertThat(BoostV5AutoConfigApply.resetValue(tranche, 0.30)).isEqualTo(tranche.defaultValue)
        assertThat(BoostV5AutoConfigApply.resetValue(tranche, 0.65)).isEqualTo(0.65)
        val caution = DoubleKey.ApsBoostV5HypoCaution // default 1.0, its minimum
        assertThat(BoostV5AutoConfigApply.resetValue(caution, 1.8)).isEqualTo(1.8)
    }

    @Test fun `reset turns off a switch set to its more-insulin side and leaves the rest`() {
        // default off, on adds insulin
        assertThat(BoostV5AutoConfigApply.resetSwitch(BooleanKey.ApsBoostV5AggressiveEarlyConfirm, true)).isFalse()
        // default on, turned off by hand: less insulin, kept
        assertThat(BoostV5AutoConfigApply.resetSwitch(BooleanKey.ApsBoostV5FastCarbConfirm, false)).isFalse()
        // primer temp-basal route: on is the less-insulin side, kept
        assertThat(BoostV5AutoConfigApply.resetSwitch(BooleanKey.ApsBoostV5PrimerTbrFallback, true)).isTrue()
    }

    @Test fun `re-run is allowed after a reset with nothing raised, or 5 days after auto-config last ran`() {
        val now = 100 * day

        fun allowed(lastRun: Long, lastRerun: Long, lastReset: Long, nothingRaised: Boolean) =
            BoostV5AutoConfigApply.rerunAllowed(now, lastRun, lastRerun, lastReset, nothingRaised)
        assertThat(allowed(now - day, now - 50 * day, now - 1000, nothingRaised = true)).isTrue()
        assertThat(allowed(now - day, now - 50 * day, now - 1000, nothingRaised = false)).isFalse()
        assertThat(allowed(now - day, now - day, now - 2 * day, nothingRaised = true)).isFalse() // reset already used by a re-run
        assertThat(allowed(now - 5 * day, now - 50 * day, 0L, nothingRaised = false)).isTrue()
        assertThat(allowed(now - 4 * day, now - 50 * day, 0L, nothingRaised = true)).isFalse()
        assertThat(allowed(0L, 0L, 0L, nothingRaised = false)).isTrue() // never ran
    }

    @Test fun `re-run sets values at their default from history and keeps lowered ones`() {
        val s = suggestion(2.0, 0.2)
        val (after, _) = BoostV5AutoConfigApply.previewRerun(
            s, 2.0, 0.2, mapOf(DoubleKey.ApsBoostV5CommittedCapU to 0.5, DoubleKey.ApsBoostV5ConfirmedCapU to 1.6)
        )
        assertThat(after[DoubleKey.ApsBoostV5CommittedCapU]).isEqualTo(s.committedCapU)
        assertThat(after[DoubleKey.ApsBoostV5ConfirmedCapU]).isEqualTo(1.6)
    }

    @Test fun `re-run keeps a value lowered to an old factory default`() {
        // 1.0 was the confirmed cap's factory default in an earlier build, so onboarding alone would set it.
        val s = suggestion(2.0, 0.2)
        assertThat(BoostV5AutoConfigApply.resetValue(DoubleKey.ApsBoostV5ConfirmedCapU, 1.0)).isEqualTo(1.0)
        val (after, _) = BoostV5AutoConfigApply.previewRerun(s, 2.0, 0.2, mapOf(DoubleKey.ApsBoostV5ConfirmedCapU to 1.0))
        assertThat(after[DoubleKey.ApsBoostV5ConfirmedCapU]).isEqualTo(1.0)
    }

    @Test fun `re-run marks every setting it keeps as resolved, also one that never had a mark`() {
        // Onboarding with these marks writes what the preview shows: a cap at an old factory value is kept.
        val s = suggestion(2.0, 0.2)
        val doubles = mapOf<DoubleKey, Double?>(DoubleKey.ApsBoostV5ConfirmedCapU to 1.0, DoubleKey.ApsBoostV5CommittedCapU to 0.5)
        val marks = BoostV5AutoConfigApply.rerunMarks(doubles, mapOf(BooleanKey.ApsBoostV5FastCarbConfirm to false))
        assertThat(marks).containsExactly(
            DoubleKey.ApsBoostV5ConfirmedCapU.key, true,
            DoubleKey.ApsBoostV5CommittedCapU.key, false,
            BooleanKey.ApsBoostV5FastCarbConfirm.key, true
        )
        val store = doubles.filterValues { it != null }.mapValues { it.value!! }.toMutableMap()
        BoostV5AutoConfigApply.applyAutoConfig(
            s, 2.0, 0.2,
            isResolved = { marks[it.key] ?: false },
            storedValue = { store[it] },
            put = { k, v -> store[k] = v },
            markResolved = {}
        )
        val (shown, _) = BoostV5AutoConfigApply.previewRerun(s, 2.0, 0.2, doubles)
        assertThat(store[DoubleKey.ApsBoostV5ConfirmedCapU]).isEqualTo(1.0)
        assertThat(store[DoubleKey.ApsBoostV5CommittedCapU]).isEqualTo(shown[DoubleKey.ApsBoostV5CommittedCapU])
    }

    private val cum = DoubleKey.ApsBoostCumulativeSmbCap60Min

    // The caps after a reset from confirmed 5.28 and committed 5.0, with a cumulative cap of 8.0 left over.
    private val afterReset = mapOf<DoubleKey, Double?>(
        DoubleKey.ApsBoostV5ConfirmedCapU to 2.5, DoubleKey.ApsBoostV5CommittedCapU to 0.5, cum to 8.0
    )

    @Test fun `re-run works out again a cumulative cap that auto-config wrote, from the new caps`() {
        val s = suggestion(2.0, 0.2)
        val (after, _) = BoostV5AutoConfigApply.previewRerun(s, 2.0, 0.2, afterReset) { if (it == cum) 8.0 else null }
        val expected = BoostV5AutoConfig.cumulativeCap60Min(
            after.getValue(DoubleKey.ApsBoostV5ConfirmedCapU), after.getValue(DoubleKey.ApsBoostV5CommittedCapU)
        )
        assertThat(expected).isNotEqualTo(8.0)
        assertThat(after[cum]).isEqualTo(expected)
    }

    @Test fun `re-run keeps a cumulative cap the person set`() {
        val s = suggestion(2.0, 0.2)
        val (after, _) = BoostV5AutoConfigApply.previewRerun(s, 2.0, 0.2, afterReset) { if (it == cum) 6.5 else null }
        assertThat(after[cum]).isEqualTo(8.0)
    }

    @Test fun `under the TBR guard re-run does not raise a cumulative cap that auto-config wrote`() {
        val s = suggestion(2.0, 1.1)
        val low = afterReset + (cum to 1.2)
        val (after, res) = BoostV5AutoConfigApply.previewRerun(s, 2.0, 1.1, low) { if (it == cum) 1.2 else null }
        assertThat(after[cum]).isEqualTo(1.2)
        assertThat(res.single { it.key == cum }.outcome).isEqualTo(BoostV5AutoConfigApply.Outcome.SUGGESTED_NOT_APPLIED_TBR)
    }

    @Test fun `after a reset, a re-run under the TBR guard leaves a cap at its default`() {
        val s = suggestion(2.0, 1.1) // severe lows over the guard line
        val reset = mapOf(DoubleKey.ApsBoostV5CommittedCapU to BoostV5AutoConfigApply.resetValue(DoubleKey.ApsBoostV5CommittedCapU, 1.85))
        val (after, res) = BoostV5AutoConfigApply.previewRerun(s, 2.0, 1.1, reset)
        assertThat(s.committedCapU).isGreaterThan(DoubleKey.ApsBoostV5CommittedCapU.defaultValue)
        assertThat(after[DoubleKey.ApsBoostV5CommittedCapU]).isEqualTo(DoubleKey.ApsBoostV5CommittedCapU.defaultValue)
        assertThat(res.single { it.key == DoubleKey.ApsBoostV5CommittedCapU }.outcome)
            .isEqualTo(BoostV5AutoConfigApply.Outcome.SUGGESTED_NOT_APPLIED_TBR)
    }
}
