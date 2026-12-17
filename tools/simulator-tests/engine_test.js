// BoostEngine.step over a short synthetic meal rise.
//
// Two chains are run over the same cycles. The first calls BoostEngine.step, the way the analyser
// will. The second calls v6Measurement, v6Decide and v6Override in turn, which is how the page
// composed a cycle before the engine was a file of its own, and is what its projection still does
// through step. The dose and the meal state must agree cycle for cycle, so a mis-wired argument in
// step (the wrong base dose, a state not fed back, the cumulative volume dropped) shows up here.
//
// The state path is asserted as well, since a chain that never leaves IDLE would compare equal and
// test nothing.
const { loadWindow } = require('./load.js');

const w = loadWindow(process.argv[2]);
let fails = 0;
const check = (ok, msg) => { if (!ok) { fails++; console.log('  FAIL ' + msg); } };

// Settings: a meal-sized rise with room to dose. Primer off, so this is the state machine alone.
const settings = Object.assign(w.getInputs(), {
  bg: 120, target: 100, iob: 0.2, maxIob: 4, basal: 1.0, tdd: 40, profIsf: 50,
  mlMealLikely: 0.9, mlHypoRisk: 0, primerCapU: 0, fastCarbConfirm: false,
  activityState: 'normal', postExercise: false, nightMode: false, nightActive: false,
  confirmedCap: 2.5, committedCap: 0.5, cumSmbCap: 10,
});

// A 12-cycle rise: 8 mg/dL per 5 min for 40 minutes, then flattening. hour is fixed at 13:00 so the
// meal time-of-day term does not depend on when the test runs.
const series = [];
let bg = settings.bg;
for (let i = 0; i < 12; i++) {
  const rising = i < 8;
  const delta = rising ? 8 : 1;
  bg += delta;
  series.push({
    bg, delta, shortAvgDelta: rising ? 6 : 1, longAvgDelta: rising ? 5 : 1,
    iob: settings.iob + 0.1 * i, hour: 13,
  });
}

// ── chain A: BoostEngine.step ────────────────────────────────────────────────
let stateA = w.BoostEngine.freshState();
let givenA = 0;
const a = series.map(c => {
  const out = w.BoostEngine.step(stateA, Object.assign({ recentSmbVolume60Min: givenA }, c), settings);
  stateA = out.state;
  givenA += out.decision.dose;
  return { state: out.decision.state, dose: out.decision.dose, base: out.decision.baseDose };
});

// ── chain B: the page's own composition ──────────────────────────────────────
let stateB = w.v6FreshState();
let givenB = 0;
const b = series.map(c => {
  const inp = Object.assign({}, settings, c);
  const r = w.calcAll(inp);
  const m = w.v6Measurement(inp, r, c);
  const dec = w.v6Decide(r.insulinReqV1, m, stateB, w.v6Knobs(inp));
  const base = r.tier === 'BLOCKED' ? 0 : r.microBolus;
  const ov = w.v6Override(dec, base, {
    asleep: m.asleep, boostInactive: false,
    cumSmbCap: inp.cumSmbCap, recentSmbVolume60Min: givenB,
    recentLowBg: inp.recentLowBg, bg: m.bg,
  });
  stateB = dec.newStateObj;
  givenB += ov.dose;
  return { state: dec.state, dose: ov.dose, base };
});

a.forEach((x, i) => {
  check(x.state === b[i].state, `cycle ${i}: state ${x.state} from step, ${b[i].state} from the page`);
  check(Math.abs(x.dose - b[i].dose) < 1e-9,
    `cycle ${i}: dose ${x.dose.toFixed(3)} U from step, ${b[i].dose.toFixed(3)} U from the page`);
  check(Math.abs(x.base - b[i].base) < 1e-9,
    `cycle ${i}: base tier dose ${x.base.toFixed(3)} U from step, ${b[i].base.toFixed(3)} U from the page`);
});

// ── the rise is actually followed through the states ─────────────────────────
const path = a.map(x => x.state);
check(path[0] === 'OBSERVING', `first cycle of a rise: ${path[0]}`);
check(path.includes('CONFIRMED'), `the rise never confirmed: ${path.join(' → ')}`);
check(path.indexOf('COMMITTED') === path.indexOf('CONFIRMED') + 1,
  `CONFIRMED is not followed by COMMITTED: ${path.join(' → ')}`);
const confirmDose = path.includes('CONFIRMED') ? a[path.indexOf('CONFIRMED')].dose : 0;
const commitDose = path.includes('COMMITTED') ? a[path.indexOf('COMMITTED')].dose : 0;
check(confirmDose > commitDose,
  `the catch-up dose should be the largest: CONFIRMED ${confirmDose.toFixed(2)} U, COMMITTED ${commitDose.toFixed(2)} U`);
check(commitDose <= settings.committedCap + 1e-9,
  `COMMITTED above its cap: ${commitDose.toFixed(2)} U > ${settings.committedCap} U`);

// Outside a meal state the dose is held to what the tiers sized.
a.forEach((x, i) => {
  if (x.state !== 'CONFIRMED' && x.state !== 'COMMITTED') {
    check(x.dose <= x.base + 1e-9,
      `cycle ${i} in ${x.state}: ${x.dose.toFixed(2)} U above the base tier dose ${x.base.toFixed(2)} U`);
  }
});

// ── the primer fires once per meal session ───────────────────────────────────
// A rise that stays in OBSERVING with the primer open: the first qualifying cycle primes, the rest
// read "already primed this session" from the state (DetermineBasalBoostV5.kt:572-578, 694).
const primerSettings = Object.assign(w.getInputs(), {
  target: 100, maxIob: 4, basal: 1.0, tdd: 40, profIsf: 50, primerCapU: 0.5, primerUsed: false,
  mlMealLikely: 0, mlHypoRisk: 0, fastCarbConfirm: false, confirmedCap: 2.5, committedCap: 0.5,
  activityState: 'normal', postExercise: false, nightMode: false, nightActive: false, cumSmbCap: 0,
});
let primerState = w.BoostEngine.freshState();
const primed = [];
for (let i = 0; i < 5; i++) {
  const out = w.BoostEngine.step(primerState, {
    hour: 13, bg: 130 + 4 * i, delta: 6, shortAvgDelta: 4, longAvgDelta: 1, iob: 0.1,
  }, primerSettings);
  primerState = out.state;
  primed.push(out.decision.primerBolusU);
}
check(primed[0] > 0, `the first qualifying cycle did not prime: ${primed.join(', ')} U`);
check(primed.slice(1).every(x => x === 0),
  `the primer fired more than once in a session: ${primed.join(', ')} U`);
check(primerState.primerAppliedU > 0, `the session's primer was not carried: ${primerState.primerAppliedU}`);
// Back to IDLE clears it, so the next session can prime again.
const idled = w.BoostEngine.step(primerState,
  { hour: 13, bg: 100, delta: -2, shortAvgDelta: -2, longAvgDelta: -2, iob: 0.1 }, primerSettings);
check(idled.decision.state === 'IDLE' && idled.state.primerAppliedU === 0,
  `IDLE did not clear the session primer: state ${idled.decision.state}, ${idled.state.primerAppliedU} U`);

// ── the ML-null count is carried, and renormalises after three cycles ────────
// MealSignalScore drops the ML weight and rescales the rest once the model has been null for three
// cycles. Without a count in the state, history with no model never gets there.
let nullState = w.BoostEngine.freshState();
const renorms = [];
for (let i = 0; i < 4; i++) {
  const out = w.BoostEngine.step(nullState, {
    hour: 13, bg: 150, delta: 5, shortAvgDelta: 5, longAvgDelta: 4, iob: 0.2, mlMealLikely: null,
  }, Object.assign({}, settings, { mlMealLikely: null }));
  nullState = out.state;
  renorms.push(out.v6.renorm);
}
check(renorms.join() === 'false,false,true,true',
  `ML-null renormalisation by cycle: ${renorms.join(', ')}`);
check(nullState.mlNullStreak === 4, `ML-null count after four null cycles: ${nullState.mlNullStreak}`);
// A cycle where the model answers clears the count.
const answered = w.BoostEngine.step(nullState,
  { hour: 13, bg: 150, delta: 5, shortAvgDelta: 5, longAvgDelta: 4, iob: 0.2, mlMealLikely: 0.5 },
  settings);
check(answered.state.mlNullStreak === 0, `the count after an answer: ${answered.state.mlNullStreak}`);
// With a cycle time, the count ticks every 4 minutes rather than on every call.
const t0 = 1764000000000;
const fast = w.BoostEngine.v6MlNullStreak({ mlNullStreak: 1, mlNullLastMs: t0 }, true, t0 + 60000);
const slow = w.BoostEngine.v6MlNullStreak({ mlNullStreak: 1, mlNullLastMs: t0 }, true, t0 + 300000);
check(fast.streak === 1 && slow.streak === 2,
  `the 4-minute tick: one minute on gives ${fast.streak}, five minutes on gives ${slow.streak}`);

// ── a closed Boost gate leaves the base oref tier ────────────────────────────
// The night window (boostInactive) and the night or sleep period both close the app's gate
// (OpenAPSBoostPlugin.boostGateOpen).
const gateTier = extra => w.calcAll(Object.assign({}, settings, series[7], extra)).tier;
check(gateTier({}) !== 'T8_REGULAR_OREF1', `gate open: ${gateTier({})}`);
for (const closed of [{ boostInactive: true }, { nightMode: true, nightActive: true }]) {
  check(gateTier(closed) === 'T8_REGULAR_OREF1', `gate closed by ${Object.keys(closed)}: ${gateTier(closed)}`);
  check(w.calcAll(Object.assign({}, settings, series[7], closed)).boostActive === false, 'the page is told the gate is closed');
}
// The two carb tiers sit behind the gate as well.
for (const [carbs, tier] of [[{ cob: 30, lastCarbAge: 10 }, 'T1_COB_PRIMARY'], [{ cob: 30, lastCarbAge: 30 }, 'T2_COB_SECONDARY']]) {
  check(gateTier(carbs) === tier, `gate open with carbs: ${gateTier(carbs)}`);
  check(gateTier(Object.assign({ boostInactive: true }, carbs)) === 'T8_REGULAR_OREF1', `gate closed with carbs: ${tier}`);
}
// The 60-minute cap stops the base dose too, asleep or with the gate closed.
for (const mode of [{}, { asleep: true }, { boostInactive: true }]) {
  const capped = w.v6Override({ state: 'IDLE', finalDose: 0.5 }, 0.3, Object.assign({ cumSmbCap: 10, recentSmbVolume60Min: 10 }, mode));
  check(capped.dose === 0, `cap reached, ${Object.keys(mode)[0] || 'gate open'}: ${capped.dose} U`);
}

// ── hour is required, so a replay cannot read the clock ─────────────────────
let threw = false;
try { w.BoostEngine.step(w.BoostEngine.freshState(), { bg: 150, delta: 2 }, settings); }
catch (e) { threw = /hour is required/.test(e.message); }
check(threw, 'step accepted a cycle with no hour');

console.log(fails === 0
  ? `PASS — step and the page agree over ${series.length} cycles (${path.join(' → ')})`
  : `${fails} check(s) FAILED`);
process.exit(fails === 0 ? 0 : 1);
