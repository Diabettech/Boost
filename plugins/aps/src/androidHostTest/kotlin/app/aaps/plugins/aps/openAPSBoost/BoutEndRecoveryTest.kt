package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.TT
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.GlucoseStatusSMB
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.OapsProfileBoost
import app.aaps.core.interfaces.bgQualityCheck.BgQualityCheck
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.profiling.Profiler
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.interfaces.BooleanPreferenceKey
import app.aaps.core.keys.interfaces.DoublePreferenceKey
import app.aaps.core.keys.interfaces.IntPreferenceKey
import app.aaps.core.keys.interfaces.StringPreferenceKey
import app.aaps.core.keys.interfaces.UnitDoublePreferenceKey
import app.aaps.core.objects.constraints.ConstraintObject
import app.aaps.core.objects.profile.ProfileSealed
import app.aaps.plugins.aps.openAPSBoostV5.OpenAPSBoostV5Plugin
import app.aaps.plugins.aps.openAPSSMB.GlucoseStatusCalculatorSMB
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.TimeZone

/**
 * The cycle in which exercise ends must dose to the recovery target it has just set. It used to dose to the
 * target read at the start of the cycle, so a low profile target gave one full dose before recovery began.
 *
 * Runs the real [OpenAPSBoostPlugin.runEngine] as far as the call to the engine and reads the profile it was given.
 */
class BoutEndRecoveryTest : TestBaseWithProfile() {

    @Mock lateinit var persistenceLayer: PersistenceLayer
    @Mock lateinit var bgQualityCheck: BgQualityCheck
    @Mock lateinit var tddCalculator: TddCalculator
    @Mock lateinit var profiler: Profiler
    @Mock lateinit var determineBasalBoost: DetermineBasalBoost
    @Mock lateinit var boostRiskModel: BoostRiskModel
    @Mock lateinit var boostMealModel: BoostMealModel
    @Mock lateinit var healthConnectHrIngest: HealthConnectHrIngest
    @Mock lateinit var healthConnectStepsIngest: HealthConnectStepsIngest
    @Mock lateinit var glucoseStatusCalculator: GlucoseStatusCalculatorSMB
    @Mock lateinit var boostV5: OpenAPSBoostV5Plugin

    private lateinit var plugin: OpenAPSBoostPlugin
    private var seen: OapsProfileBoost? = null

    private class EngineReached : RuntimeException()

    private fun set(field: String, value: Any) =
        OpenAPSBoostPlugin::class.java.getDeclaredField(field).apply { isAccessible = true }.set(plugin, value)

    private val machineZone = TimeZone.getDefault()

    @AfterEach fun restoreZone() = TimeZone.setDefault(machineZone)

    @BeforeEach fun prepare() {
        // Boost's active hours are in local time.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        whenever(preferences.get(any<BooleanPreferenceKey>())).thenAnswer { it.getArgument<BooleanPreferenceKey>(0).defaultValue }
        whenever(preferences.get(any<StringPreferenceKey>())).thenAnswer { it.getArgument<StringPreferenceKey>(0).defaultValue }
        whenever(preferences.get(any<DoublePreferenceKey>())).thenAnswer { it.getArgument<DoublePreferenceKey>(0).defaultValue }
        whenever(preferences.get(any<IntPreferenceKey>())).thenAnswer { it.getArgument<IntPreferenceKey>(0).defaultValue }
        whenever(preferences.get(any<UnitDoublePreferenceKey>())).thenAnswer { it.getArgument<UnitDoublePreferenceKey>(0).defaultValue }
        // A null here is "never set", and getBoostDosing then takes the default.
        whenever(preferences.getIfExists(any<BooleanPreferenceKey>())).thenReturn(null)
        whenever(preferences.getIfExists(any<StringPreferenceKey>())).thenReturn(null)
        whenever(preferences.getIfExists(any<DoublePreferenceKey>())).thenReturn(null)
        whenever(preferences.getIfExists(any<IntPreferenceKey>())).thenReturn(null)
        whenever(preferences.getIfExists(any<UnitDoublePreferenceKey>())).thenReturn(null)
        whenever(preferences.getIfExists(BooleanKey.ApsBoostPostExerciseRecoveryEnabled)).thenReturn(true)
        whenever(preferences.get(BooleanKey.ApsUseSmb)).thenReturn(true)
        whenever(preferences.get(BooleanKey.ApsUseSmbWithHighTt)).thenReturn(false)

        whenever(boostV5.isEnabled()).thenReturn(true)
        whenever(glucoseStatusCalculator.glucoseStatusData).thenReturn(GlucoseStatusSMB(glucose = 140.0, date = now))
        whenever(ch.fromPump(any<PumpRate>())).thenReturn(1.0)
        whenever(activePlugin.activeAPS).thenReturn(mock())
        val profile = ProfileSealed.EPS(effectiveProfileSwitch, activePlugin)
        whenever(iobCobCalculator.ads).thenReturn(mock())

        plugin = OpenAPSBoostPlugin(
            aapsLogger, rxBus, constraintsChecker, rh,
            profileFunction, profileUtil, config, activePlugin,
            iobCobCalculator, hardLimits, preferences, dateUtil,
            processedTbrEbData, persistenceLayer, glucoseStatusCalculator,
            bgQualityCheck, notificationManager, tddCalculator, determineBasalBoost,
            boostRiskModel, boostMealModel,
            profiler, apsResultProvider,
            { boostV5 }, healthConnectHrIngest, healthConnectStepsIngest, ch, context
        )
        runBlocking {
            whenever(constraintsChecker.isAutosensModeEnabled()).thenReturn(ConstraintObject(false, aapsLogger))
            whenever(constraintsChecker.isUAMEnabled()).thenReturn(ConstraintObject(true, aapsLogger))
            whenever(constraintsChecker.getMaxIOBAllowed()).thenReturn(ConstraintObject(10.0, aapsLogger))
            whenever(constraintsChecker.getMaxBasalAllowed(any())).thenReturn(ConstraintObject(5.0, aapsLogger))
            whenever(constraintsChecker.isSMBModeEnabled(any())).thenReturn(ConstraintObject(true, aapsLogger))
            // No heart rate stub: the sleep check then gives no answer, so the wall clock cannot change the result.
            whenever(persistenceLayer.getStepsCountFromTimeToTime(any(), any())).thenReturn(emptyList())
            whenever(persistenceLayer.getBgReadingsDataFromTimeToTime(any(), any(), any())).thenReturn(emptyList())
            whenever(persistenceLayer.getBolusesFromTimeToTime(any(), any(), any())).thenReturn(emptyList())
            whenever(profileFunction.getProfile()).thenReturn(profile)
            whenever(iobCobCalculator.calculateIobArrayForSMB(any(), any(), any(), any())).thenReturn(arrayOf(IobTotal(now)))
            whenever(iobCobCalculator.getMealDataWithWaitingForCalculationFinish()).thenReturn(MealData())
        }
        whenever(
            determineBasalBoost.determine_basal(
                any(), any(), any(), any(), any<AutosensResult>(), any(), any(), any(), any(),
                anyOrNull(), anyOrNull(), any(), any(), any(), any()
            )
        ).thenAnswer {
            seen = it.getArgument(3)
            throw EngineReached()
        }
    }

    /** One cycle with no steps and no heart rate, after [boutMin] minutes of exercise. */
    private fun cycleAfterBout(boutMin: Int, endurance: Boolean = false): OapsProfileBoost {
        set("recovery", RecoveryWindowState(wasExerciseActive = true, exerciseStartMs = now - boutMin * 60_000L, sawEndurance = endurance))
        assertThrows<EngineReached> { runBlocking { plugin.runEngine("test", false) } }
        return checkNotNull(seen)
    }

    @Test fun `the cycle that ends the bout doses to the recovery target`() {
        val p = cycleAfterBout(30)
        assertThat(p.target_bg).isWithin(1e-9).of(144.0)
        assertThat(p.min_bg).isWithin(1e-9).of(144.0)
        assertThat(p.max_bg).isWithin(1e-9).of(144.0)
        assertThat(p.temptargetSet).isTrue()
        // Boost's own recovery target keeps SMB allowed, as in the cycles after it.
        assertThat(p.allowSMB_with_high_temptarget).isTrue()
        assertThat(p.v5_inPostExerciseWindow).isTrue()
        runBlocking { verify(persistenceLayer).insertAndCancelCurrentTemporaryTarget(any(), any(), any(), anyOrNull(), any()) }
    }

    @Test fun `the cycle doses to the recovery target when the target cannot be stored`() {
        runBlocking { whenever(persistenceLayer.insertAndCancelCurrentTemporaryTarget(any(), any(), any(), anyOrNull(), any())).thenThrow(IllegalStateException("database")) }
        assertThat(cycleAfterBout(30).target_bg).isWithin(1e-9).of(144.0)
    }

    @Test fun `a target the user set stays in charge`() {
        val user = TT(timestamp = now - 60_000L, duration = 3_600_000L, reason = TT.Reason.CUSTOM, lowTarget = 110.0, highTarget = 110.0)
        runBlocking { whenever(persistenceLayer.getTemporaryTargetActiveAt(any())).thenReturn(user) }
        val p = cycleAfterBout(30)
        assertThat(p.target_bg).isWithin(1e-9).of(110.0)
        assertThat(p.allowSMB_with_high_temptarget).isFalse()
    }

    @Test fun `a bout too short for recovery leaves the profile target`() {
        val p = cycleAfterBout(5)
        assertThat(p.target_bg).isLessThan(110.0)
        assertThat(p.temptargetSet).isFalse()
        assertThat(p.v5_inPostExerciseWindow).isFalse()
    }

    @Test fun `an endurance bout with the recovery switch off ends with Boost off`() {
        whenever(preferences.getIfExists(BooleanKey.ApsBoostPostExerciseRecoveryEnabled)).thenReturn(false)
        whenever(preferences.getIfExists(BooleanKey.ApsBoostEnduranceEnabled)).thenReturn(true)
        whenever(preferences.getIfExists(BooleanKey.ApsBoostHrIntegrationEnabled)).thenReturn(true)
        runBlocking { whenever(persistenceLayer.getHeartRatesFromTime(any())).thenReturn(emptyList()) }
        val p = cycleAfterBout(90, endurance = true)
        assertThat(p.target_bg).isWithin(1e-9).of(144.0)
        assertThat(p.boostActive).isFalse()
        assertThat(p.allowSMB_with_high_temptarget).isFalse()
    }
}
