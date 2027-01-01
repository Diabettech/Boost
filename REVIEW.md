# REVIEW.md

The checks a change to this repository is reviewed against before it is committed. Each item is
written so that a reviewer can test a diff against it and name the item a finding breaks. Findings
are labelled important (fix before commit), nit (optional) or pre-existing (present before this
change; record it, do not block on it).

CLAUDE.md here is upstream's working guide with additions. The table at the end maps each correction
found in this work to what now catches it.

## What this repository is

Boost on upstream AndroidAPS 4.0.0. Boost is one selectable plugin: the V6 observe, confirm and commit
pipeline on the engine (`DetermineBasalBoost`, the ML risk and meal models, sleep and step tracking),
with the base SMB sized by the V1 Boost tiers (1 to 8), which also bound V6 outside a meal. Dependency injection is Metro rather than Dagger, the project is Kotlin
Multiplatform, and the Boost engine sits in `plugins/aps/src/androidMain` with its tests in
`androidHostTest`.

## Tiers in this repository

High: anything that can change a dose, a safety limit or whether the loop runs.

| Area | Paths |
|---|---|
| Boost and upstream APS engines, the loop | `plugins/aps/**` (`openAPSBoost`, `openAPSBoostV5`, `loop/LoopPlugin.kt`, the SMB, AMA and AutoISF engines, `GlucoseStatusCalculatorSMB.kt`, the LightGBM model assets) |
| When the loop runs | `workflow/**` (`CalculationLoopTrigger.kt`, `PostCalculationRunner`, `PrepareGraphDataRunner`) |
| Glucose and IOB inputs | `plugins/main/**/iob/**` (`AutosensDataStoreObject`), `plugins/smoothing/**`, `plugins/sensitivity/**`, `plugins/source/**`, `plugins/calibration/**`, `core/data/**/model/ICfg.kt` and `InsulinModel.kt` (the insulin curve) |
| Limits and constraints | `plugins/constraints/**` (including `VersionCheckerPlugin`), `core/interfaces/**/utils/HardLimits.kt`, the Boost `BOOST_LIMIT_*` ranges, `core/keys/**` where a default changes dosing |
| Interfaces the engine writes through | `core/interfaces/**/aps/**` (including `RT.kt` and `AutosensDataStore.kt`) |
| Data that feeds the sleep detector or history | the Garmin `/hr` and `/steps` endpoints and `LoopHub` storage in `plugins/sync`, the NSClientV3 history backfill, the wear `HeartRateListener`, the Health Connect ingest |
| Persistence and drivers | `database/**` (schema and migrations), `pump/**` |
| Wiring | any `@SingleIn`, `@Inject`, `@AssistedInject` or plugin-map change touching the above, and `MetroGraphs` |

Before commit at this tier: the CI unit suite with `--continue` (item 17), the guard tests named
below, the checklist, a replay against real history when engine behaviour changes, `iosSimulatorArm64Test` on the Mac when `commonMain` changed, and a
fresh-context review of the diff. Before an APK is used: a clean committed tree, the build with its
exit code captured, a launch on the emulator checked for `VerifyError` and `FATAL EXCEPTION`, a
soak when dosing behaviour changes, and the previous APK named as
the way back. A build that raises `DATABASE_VERSION` has no in-place way back, since installing an
older build over it triggers Room's destructive fallback and drops the database; the way back for
such a build is stated before it is installed.

Medium: user interface (the Boost V2 overview, preference screens, the widget), wear complications
and data sent to the watch, telemetry, background services. Unit tests where they exist and the
checklist; the emulator launch when it ships in an APK.

Low: `_docs/`, this file and other documents. The items below on personal data.

## Dosing code and builds

1. Nothing sits between an annotation and the declaration it belongs to. `@SingleIn(AppScope::class)`
   stays directly above `open class OpenAPSBoostPlugin` and above `OpenAPSBoostV5Plugin`. Guard:
   `BoostEngineScopeTest`.
2. A collaborator shared between a writer and a reader is injected as `kotlin.Lazy`, not
   `Provider`; `OpenAPSBoostV5Plugin` holds the engine as `Lazy<OpenAPSBoostPlugin>`. Guard:
   `BoostEngineScopeTest`.
3. `RT` gains no field. New telemetry goes into the reason string as `tag=value; `. Tags the Boost
   seam appends after `determine_basal` leave the uploaded reason for `boost.debug` in the Nightscout
   record, where the extractor reads them (`reason_with_boost_debug`). `DetermineBasalBoost.determine_basal` constructs `RT` twice,
   so each field costs it a register. Guard: `RtFieldCountTest` in core/interfaces. The comment in `RT.kt` names `DetermineBasalBoostV3MLG3`,
   which this port does not contain; the method at risk here is `DetermineBasalBoost.determine_basal`.
4. Nothing is added to `DetermineBasalBoost.determine_basal`; new logic goes in a separate function
   that it calls. Guard: an emulator launch only, since the register limit fails at ART
   verification and no unit test loads the class on ART.
5. A change to Boost dosing behaviour is named in its commit message with the reason.
6. A change to a hard limit, a constraint or a Boost range states the previous value, the upstream
   value and the new one, and checks that profile validation, the profile editor and the loop
   accept the same range. A limit loosened is important.
7. Anything ordered by position grows at the end: `EventData.Status` fields (the watch stores it as
   ProtoBuf, numbered by declaration order), `NotificationId` entries (upstream ordinals stay
   fixed), constructor and data-class parameters. A new plugin order key does not collide with an
   upstream one (230 is AutoISF; Boost is 232 and Boost V6 236). A new parameter gets a real
   Mockito matcher, preferably `eq(<default>)`.
8. A schema change carries a migration, a default that records what existing rows were computed
   with, and a migration test of the `Migration36To37Test` form that fails when the default is
   changed. `DATABASE_VERSION` never goes down.
9. A key added to JSON or to the Nightscout objects is omitted at its default value and read
   leniently when missing, so older readers and older stored data are unaffected.
10. Code that reads a glucose series names which one it reads: the five-minute `bucketedData` that
    the sensitivity chain indexes by position, or the native-cadence series. A change here is
    tested on a one-minute feed and on a five-minute feed, and five-minute behaviour is shown to be
    unchanged.
11. Insulin amounts are stored in IU at every concentration in 4.0, where 3.4 stored pump units.
    Any formula from 3.4 that scales by concentration is re-derived for IU, with a test that
    the same physical dose gives the same result at U100 and U200.
12. A value shown or entered in glucose units reads the unit from `ProfileUtil`, never infers it
    from a number, and is tested in mmol/L. A preference key's `UnitType` matches its value type
    (`PERCENT` is for Int keys).
13. A new or renamed key appears in `prefs-schema.txt`, keeps its stored name so that a
    3.4 export imports it, and a rename is grepped case-insensitively. Golden lists:
    `GraphScopeStabilityTest`, `prefs-schema.txt`, `PluginLifetimeWorkScanTest`.
14. A test that reads fixtures or scenario files fails or reports skipped when they are absent, and
    never passes on zero cases. A skipped backtest is not a pass. A test added for a fix is shown to
    fail without the fix.
15. A test that sends an event on a `SharedFlow` without replay waits for the collector, and a
    coroutine test does not call `advanceUntilIdle()` on a scheduler that re-arms itself.
16. The loop runs in `CalculationLoopTrigger`, after IOB and COB are published and before the
    graph-only data. An upstream merge that changes the loop start moves its change there, with its
    tests. Guard: the order test in `CalculationLoopTriggerTest`.
17. Gradle runs on a clean, committed tree with `--no-daemon`, one build at a time, and its exit
    code is captured by redirecting to a log (`./gradlew ... > log 2>&1; echo $?`), never through
    a pipe. `BoostBuildInfo` stamps the branch and commit hash, so a dirty build would report
    a hash whose code it does not contain.
18. A change to `commonMain` code is run under `iosSimulatorArm64Test` on the Mac before it is
    described as tested on iOS. An interface whose implementation does nothing on a target is
    reported, since a feature that silently stops on one platform is a safety problem here.
19. A mechanism described in a comment, commit message or reply has been read in the function, not
    inferred from logs or behaviour.
20. A soak or field log is read for outcomes: the `OpenAPSBoostPlugin.runEngine` "Result:" lines,
    what was enacted and the count of `NO APS SELECTED OR PROVIDED RESULT`. `LoopPlugin`'s "invoke
    end" is absent from some runs and is not counted on.

## Repository and publishing

21. The branch's upstream is read before any push (`git rev-parse --abbrev-ref @{u}`). Nothing is
    pushed to nightscout/AndroidAPS from a checkout of this repository.
22. Files are staged by explicit path. `git add -A` and `git add <directory>` are not used; the
    working tree can carry untracked tool directories that stay out of commits.
23. Personal data never enters the tree: backtest fixtures, soak output, decrypted settings exports
    and Nightscout tokens. Comments, tests and commit messages carry no person's glucose, doses, times
    or location.
24. An upstream merge lists its conflicts and their resolution in the merge commit, updates the
    upstream inventory tests for Boost, and is followed by the full CI unit suite.

## Incident record and what catches each

| Incident | Caught by |
|---|---|
| `@Singleton` drifted off the engine class and the loop discarded every result for five days (on 3.4, before the port) | Items 1 and 2, `BoostEngineScopeTest` |
| An `RT` field crashed the app at start (on 3.4) | Item 3; nothing in this repository yet. |
| Two APKs failed ART verification after code was added to `determine_basal` (on 3.4) | Item 4; nothing in this repository yet, no launch-check script here |
| July port had no BOOST result mapping, so saving a Boost result threw | Item 5; no test pins it |
| July port had lost the `runEngine` seam | Item 5 |
| Five Double keys typed `PERCENT` crashed three settings screens | Item 12; nothing yet |
| Night-mode offset unit inferred from its minimum, so mmol/L input was stored wrongly | Item 12; nothing yet |
| Night-mode offset (27 mg/dL) unit-detected by magnitude as 27 mmol/L on read and entry, so night mode disabled SMBs below target + 486 mg/dL | Item 12, `UnitDoubleConversionTest`; an offset key sets `isOffset` |
| Overview glucose circle labelled mg/dL for every mmol/L reading | Item 12; nothing yet |
| Nested preference sub-screens drawn empty, hiding every Boost engine group | Nothing yet |
| Boost profile missing from the APS screen | `OpenAPSViewModelTest` |
| Expired-version check set max IOB to 0, which would stop Boost dosing on a beta | Item 6, `VersionCheckerPluginTest` |
| Lyumjev peak-time dose swapped between U100 and U200 since 2022 | Item 11, `LyumjevPdCurveTest` |
| A shared native-series reference would have left deltas unsmoothed on five-minute feeds | Item 10, `AutosensDataStoreTest` |
| Without the spacing rule, 120 one-minute readings gave 120 decisions | Item 10, `LoopTriggerCadenceTest` |
| UKF copied raw values through on a one-minute series | Item 10, `UnscentedKalmanFilterPluginTest` |
| A reading waited for the graph-only data before reaching the loop | Item 16, `CalculationLoopTriggerTest` |
| `ExerciseRegressionTest` returned no cases when its directory was missing | Item 14 |
| `CalibrationBlockTest` relied on synchronous Rx delivery | Item 15 |
| Overview insulin divisor read the empty `oapsProfile` | Item 19; nothing automated |
| Boost complications lagged the face by up to one 300 s period | Nothing yet |
| `LoopPlugin` "invoke end" absent from some soak runs | Item 20 |
| Three red CI rounds for one commit without `--continue` (CLAUDE.md) | Item 17 |
| Work shipped as "compiles for iOS" when it could have been run (CLAUDE.md) | Item 18 |
| A dead function hid a lost caller in the Bluetooth device picker (CLAUDE.md) | Item 19 |
| A piped gradle reported `tail`'s exit code (CLAUDE.md) | Item 17 |
| Insulin-need watch ran during a history download, and `TddCalculator` kept the partial days it computed for auto-config to read | Nothing automated; the `historyDownloadHolds` check in `scheduleConfigEvaluation` |
| The VWA-TDD shadow folded the 4.0 upgrade day into its curve as a whole day, read delivery over whole hours since the anchor, and warmed from days cut at the phone's current hour | Five `BoostVwaTddShadowTest` cases; nothing tests the caller's live interval |
| SMB minutes ceiling read a Simple Mode mask of 30, rewrote every cycle and stacked notices; 4.0 defaults differ from 3.4 | Nothing automated for the Simple Mode read; emulator check in Simple Mode |
| The same ceiling locked both SMB minutes settings at 15 and 20, when they were meant only as the values a person starts Boost with | `SmbBasalMinutesSeedTest` (stored values kept, a second run writes nothing); nothing tests that the plugin reads with `getIfExists` |
| The Boost overview and widget showed the last loop result with no age check | `BoostOverviewDataProviderTest` |
| Without a heart-rate feed the sleep detector qualified 90 min before night start, so evening meals ran as SLEEPING with V6 and the Boost tiers off | `SleepNoHrFeedTest`; for the class, `BoostConfigurationMatrixTest` block 6 (night starts and meal likelihoods without a feed); nothing tests the plugin's 24 h feed lookup or its cached answer |
| Re-derivation took the primer fraction as primer / committed cap, which stops being the fraction once the primer is held to its 2.5 U max | `RedriveCommittedCapCeilingTest` (primer follows a rising cap at the policy fraction) |
| A draft of Re-run auto-config reset values and ran onboarding in one action, so a loop cycle could run on the defaults mid-way and, under the TBR guard, a hand-lowered cap could rise to its default. Caught in review and in the cohort replay, before commit. Reset and Re-run are now separate, and Reset only lowers | `AutoConfigRerunTest` (reset never raises; re-run keeps lowered values and holds cap raises under the guard) |
| Released on 3.4: with Simple Mode on, every Boost dosing setting read as its factory default (max IOB 1.0 U, caps 2.5 and 0.5 U) for 132 days; it came back for the auto-config ledgers | `BoostDosingPreferencesTest`, `BoostMaxIobMaskBypassTest`, `AutoConfigLedgerSimpleModeTest`; for the class, `BoostConfigurationMatrixTest` block 1 (no Boost key hidden by Simple Mode is read with `get` or `observe`). Block 1 does not cover a Boost rule that reads an upstream key (row above on SMB minutes). One masked read is accepted in the test: the lie-in failsafe's read of auto-by-sleep, which can only switch Boost off |
| Released on 3.4: Tiers 7 and 8 applied no fast-carb scale, so after rescue carbs a collapsed ISF gave a large dose within 30 min and a second low | `PostRescueReboundScaleTest`; for the class (a scale applied on some dosing paths and not others), nothing yet |
| Released on 3.4: auto-config treated any stored value as user-set and one done flag blocked knobs added later, so derived caps stayed at factory values on existing installs | `BoostV5AutoConfigTest` apply and migration cases; for the class (apply on an install that already holds values), nothing yet |
| Released on 3.4: the ML ring buffer expired by length only, so after a data gap it fed pre-gap readings as the last five cycles | `BoostMlRingBufferStalenessTest`; for the class (inputs after a gap or restart), nothing yet |
| Released on 3.4: the rebound auto-cancel removed any Activity temp target, including one a user set to keep Boost off after a low | `BoostRecoveryTtMatchTest`; for the class, `BoostConfigurationMatrixTest` block 4 (a user's target is never Boost's own) |
| Released on 3.4: announced meals were meant to go to COMMITTED but V6 never read COB or boluses, so they got the CONFIRMED catch-up shot on top of a pre-bolus. Announcing meals was a habit the developer's phone did not have, so testing there could not show it | `MealAnnouncedTest`; for the class (behaviour only a user's own habits reach), nothing yet |
| Released on 3.4: with night mode off the Boost gate stayed open all night and V6's sleep stand-down fell back to V1's tiers (133 U over 30 days across users) | `V6StandDownTest`; for the class, `BoostConfigurationMatrixTest` block 2 (gate over every sleep and night-mode setting) |
| Released on 3.4: the opt-in pre-meal 72 mg/dL target applied while asleep and over a user's high temp target | `SeamSafetyGatesTest`; for the class, `BoostConfigurationMatrixTest` block 4 |
| Released on 3.4: the primer temp replaced a protective zero temp when V1 returned no rate, and ignored the hard gates and mlHypoRisk | `SeamSafetyGatesTest`, `PrimerSafetyGateTest`; for the class, `BoostConfigurationMatrixTest` block 5 (any protective temp, returned or running) |
| Released on 3.4: the HR guard on the INACTIVE +30% raise passed with HR missing or stuck; the test written with the change asserted that as intended | `ActivityGateClassificationTest`; for the class, `BoostConfigurationMatrixTest` block 3 (raise end to end over sleep, steps, gate and HR states) |
| Released on 3.4: a sleep begun before the night window ended after one cycle, and on the AWAKE cycle the INACTIVE raise and the gate reopened | `SeamSafetyGatesTest`; for the class, `BoostConfigurationMatrixTest` blocks 2 and 3, which work out the expected boundary-exit hold themselves rather than reading it from `sleepSignals` |
| Released on 3.4: Boost's own recovery target is a high temp target, so it switched Boost off and the recovery scale applied only after it ended | `BoostRecoveryTtDosingTest`; for the class, `BoostConfigurationMatrixTest` block 4 (Boost's own recovery target never switches Boost off, at function level) |
| Released on 6.4.0: the rebound auto-cancel fired in the cycle that inserted the recovery target, so its cancel at the target's own start made a zero-length target and threw; Boost cleared its record of the target anyway, and the target it no longer knew as its own switched Boost off for its whole length (field log, December 2026). The cancel was removed in 6.4.2 | Nothing automated; the cancel was inline in `runEngine` with no test seam. Review check: code that ends a temp target must not run in the cycle that started it, and state that records the target must be cleared only when the cancel changed something |
| Under the full CI suite on 30 November 2026, `EncryptedStoreFileTest` (`:shared:impl`) and `NsSdkErrorBodyContractTest` (`:core:nssdk`) each failed once; both passed run alone, on that commit and on its parent, so they fail under load and not from the change. On 6 December 2026 `EmulatorBleTransportTest` (`:pump:dana:danars:emulator`, `deferredPairingKeyIsDroppedWhenTheConnectionEndedFirst`) failed once under the suite on the 6.4.1 branch and passed three times alone there and once on 6.4.0; so did `PumpIOTest` (`:pump:combov2:comboctl`, `eventsOfConfirmedBlocksAreKeptWhenTheReadFails`) on a later run. Neither module is touched by 6.4.1. On 9 December 2026 `NsSdkResponseContractTest` (`:core:nssdk`, `entries update reports only the status and never an identifier`) ran past its 1-min `runTest` limit under the suite on the 6.4.2 commit; alone it took about 1 s, three times there and once on its parent, and 6.4.2 does not touch the module. On 15 December 2026 `DanaRSServiceIntegrationTest` (`:pump:dana:danars`, `updateBasalsInPump sends basal profile to emulator`) failed once under the suite on the second 6.4.3 commit; it passed alone there and on the commit before 6.4.3, and 6.4.3 does not touch the module | Nothing yet; run a failing test alone and on the parent commit before treating it as real or as a flake |
| Importing a file from AAPS without Boost removed the SMB minutes, so OpenAPSSMB, which such a file selects, read the default of 30 until V6 seeded 15 and 20 (range review, 4 Dec 2026) | `PreferenceImportApplierTest` (both values written; the import publishes when nothing else changed); nothing tests 15 and 20 against `smbBasalMinutesSeeds` |
| Released in 6.4.0: the lie-in failsafe came back on once the steps that cleared it left the 60-min count, so a person sitting after breakfast had Boost switched off again (field log, December 2026) | `StepFeedTest` (`lieInClearedBySteps`: only steps taken inside the window clear it; `a lie-in morning end to end` runs a lie-in morning through `StepFeed.lieIn`, which the plugin only stores) |
| Released in 6.4.0: the lie-in failsafe started at the learned night end (up to 90 min after the configured one), so with the detector falsely AWAKE nothing held Boost off from the configured end to the learned one (field log, December 2026) | `StepFeedTest` (`lieInWindow` covers 07:00 to 08:30 for a 07:00 end held to 08:30, and the end-to-end morning); nothing tests that the plugin passes the configured end rather than the learned one as `configuredEndMs`. A step clearance from the configured end counts as a genuine wake only while `LEARNED_WINDOW_BAND_MIN` is no more than `SLEEP_SCHEDULE_TOLERANCE_MIN` (both 90); nothing ties them |
| Released before 6.4.1: a watch whose 5-min HR batch landed seconds after the loop left the detector's 5-min HR average empty on every cycle, so it never reached SLEEPING on those nights (7 of 16 for one user) | `SleepBatchedHrTest`; for the class (a feed whose arrival timing differs from its sample timing), the replay in `boost-experiments` `2026-12-sleep-hr-window`. Nothing yet for such a watch on a one-minute loop: four cycles in five see a batch already seen and get no average. Averaging seen batches again changed four users with other watches by 16 to 87 min of SLEEPING a night in that replay, so it was reverted; the HR rules need to count sample time, not cycles |
| Released in 6.4.1: Boost Bolus Cap (Standard dose cap (U) from 6.4.5) was only on the old Boost screen, which cannot be opened since V6 became the only Boost plugin. Settings search found it but could not open it, and a user could not accept an auto-config suggestion to raise it (user report, 10 Dec 2026) | `BoostConfigurationMatrixTest` checks that every number setting auto-config manages, and the fast-carb switch, is on the V6 screen or the engine screens it includes. Review check: a setting moved off a screen is still on one that can be opened |
| The early meal primer opened on a rise that was slowing, with delta under shortAvgDelta, and gave a bolus as the rise ended (field record, 15 December 2026). The gate now also needs delta >= shortAvgDelta | `PrimerTest` (`a slowing rise does not open the primer`) |
| Released in 6.4.3.E and before (endurance only): after an endurance bout with Post-Exercise Recovery off, the 130% inactivity raise could apply inside the recovery window when "Allow Boost with High Temp Targets" was on or the target was cancelled by hand, because only Boost's own recovery target closed it; it could also apply in the cycle a ride ended, before the window opened (review, 15 December 2026) | `RecoveryWindowTransitionTest` (`the inactivity raise stays closed for the whole endurance window with recovery off`). Nothing tests that the plugin passes `recovery` to `inactivityRaiseGateOpen`; the window is in memory, so after a restart the raise can apply again |
| Released before 6.4.4: only Boost's own recovery target closed the 130% inactivity raise, so with the target cancelled by hand the raise could apply while the recovery window still reduced SMBs; it could also apply in the cycle a bout ended, before the window opened (review, 15 December 2026) | `RecoveryWindowTransitionTest` (`the inactivity raise stays closed for the whole recovery window with the target cancelled`); `BoostRecoveryTtMatchTest` on dev. Nothing tests that the plugin passes the window end and the bout state to `inactivityRaiseGateOpen`; the window end is in memory, so after a restart the window and its closing of the raise are gone |
| Released in 6.4.1: a wake stood down only the lie-in failsafe, so the lie-in came back for night mode and the inactivity hold when the 60-min steps fell under the setting. A person who was up and sitting had SMBs stopped by night mode late in the morning (field log, 15 December 2026). 6.4.3 ends the lie-in at the wake for every reader and stores the wake time | `StepFeedTest` (`a genuine wake this morning ends the lie-in for every reader`; `a lie-in morning end to end` now asserts `LieIn.active`). Nothing tests that night mode and the inactivity hold read `LieIn.active` in the plugin, or the stored wake time across a restart |
| Released up to 6.4.4: the low temp set with an SMB, when under 30 minutes of basal had to be held back, had the rate the wrong way round: `basal * durationReq / 30` gave the share to hold back, not the share to deliver. The line came from oref and was corrected in AAPS 4.0.0 for the SMB and AutoISF engines only (AAPS issue #5082; 18 December 2026) | `BoostV1SafetyEngineTest` (`a low temp shorter than 30 minutes delivers only the basal that is not held back`). Review check: a fix AAPS makes to `DetermineBasalSMB` is looked for in `DetermineBasalBoost` in the same upstream merge |
| Released up to 6.4.4: `DetermineBasalBoost` did not stop on a value that is not a number. `mealCOB / carbs` with carbs at 0 made the blended prediction NaN, every `<` check on it was false, so the low suspend could be skipped; a NaN temp rate passed both limits in `setTempBasal`; and two places threw, which lost the loop run with nothing shown. AAPS 4.0.0 had the guards in the SMB and AutoISF engines only (18 December 2026) | `BoostV1SafetyEngineTest` (`COB left after the carbs aged out still gives a finite dose`, `a value that is not a number stops the run without a dose`, `a prediction that is not a number later in the curve stops the run without a dose`, `setTempBasal uses profile basal for a rate that is not a number`) and `SeamSafetyGatesTest` (`dose inputs - every value must be a number above zero`). Review check: a value that is not a number ends the run, and is not replaced by a floor, wherever a later tier can dose on the floored value. Nothing tests that the plugin calls `usableDoseInputs` before the engine, or that the V6 override stands down on `NON_FINITE_ABORT` |
| Released up to 6.4.4: the name Boost Bolus Cap and its summary said it was the largest bolus from Boost, but a confirmed-meal dose from V6 is held by the meal dose caps only, so a user who lowered it still got a larger meal dose (user report, 17 December 2026) | Renamed in 6.4.5 to Standard dose cap (U), with the meal caps named Meal dose cap. Review check: the summary of a limit names every dose path it does not hold. Nothing tests wording |
| Released up to 6.4.5: Boost took the user's profile switch percentage as its own activity percentage, so it scaled a basal and a profile ISF that already held the switch. A 50% switch gave a quarter of the basal, and 4 times the ISF with TDD-based ISF off. It was recorded on 8 November 2026 as intended, after a question that did not show an example (found from the Trio port, 30 December 2026) | `ActivityGateClassificationTest` (`a user profile switch is not returned as an activity percentage`, `the plugin passes each reader the right percentage`). The second reads the source: nothing runs the plugin's whole loop On the endurance line also `RecoveryWindowTransitionTest`, for the switch during a ride |
| Released up to 6.4.5.1: the velocity-budget floor had no exercise test, so it could give up to 0.5 U while the person was exercising, and the full 0.5 U in the recovery window where the meal budget is halved (found from the Trio port, 31 December 2026) | `VelocityBudgetFloorTest` (the exercise and recovery tests, on the rule and through `decide`). Review check: a new floor that can dose above V1 tests exercise and the recovery window. The composed floor has no exercise test of its own: it acts only in a confirmed meal and uses the halved budget |
| Released up to 6.4.5.1: the loop run that ended a bout set the recovery target but dosed to the target it had read at the start, with no recovery limit on the SMB or the temp rate, so a low profile target gave one full dose before recovery began (found from the Trio port, 31 December 2026) | `BoutEndRecoveryTest`, which runs `runEngine` up to the engine call and reads the profile it is given. Nothing tests the SMB and temp rate limits in that run |

A new correction in this repository adds a row here naming its check, or "nothing yet".
