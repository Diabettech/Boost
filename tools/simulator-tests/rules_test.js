// The Boost 6.4.x rules the simulator models, each on a hand-built input where the rule decides the
// result. Every check names the Kotlin it is taken from, and each one is written so that removing
// the rule from boost_engine.js makes it fail: run
//
//   node rules_test.js ../../boost_simulator.html --show-what-breaks
//
// to print, for each check, what the engine gives now and what a copy of the engine with that one
// rule taken out gives on the same input. The copy is built by patching the engine source and
// running it in its own context, so the figures are computed rather than quoted.
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const { loadWindow } = require('./load.js');

const w = loadWindow(process.argv[2]);
const doc = w.document;
let fails = 0;
const check = (ok, msg) => { if (!ok) { fails++; console.log('  FAIL ' + msg); } };

// A full input set with the given fields replaced.
const inputs = over => Object.assign(w.getInputs(), over);

// ── 1. The primer does not open on a rise that is slowing (6.4.3) ────────────
// DetermineBasalBoostV5.kt:702 — `inputs.delta >= inputs.shortAvgDelta`. Both floors are 3.0, so the
// case that separates the rules is delta at the floor with a larger short average: the rise is
// flattening, and 6.4.3 gives no primer where 6.4.2 sized one.
const primer = over => {
  const inp = inputs(Object.assign({
    bg: 140, iob: 0, maxIob: 3, primerCapU: 0.5, fastCarbConfirm: false,
    recentLowBg: 120, mlHypoRisk: 0, primerUsed: false, v6PriorState: 'OBSERVING',
  }, over));
  const r = w.calcAll(inp);
  const m = w.v6Measurement(inp, r, { delta: inp.delta, shortAvgDelta: inp.shortAvgDelta, deltaAccl: 0 });
  const st = Object.assign(w.v6FreshState(), { state: 'OBSERVING', age: 0 });
  return w.v6Decide(r.insulinReqV1, m, st, w.v6Knobs(inp));
};
const slowing = primer({ delta: 3, shortAvgDelta: 5 });
const rising  = primer({ delta: 5, shortAvgDelta: 4 });
check(slowing.primerBolusU === 0 && /rise slowing/.test(slowing.primerReason),
  `primer on a slowing rise: ${slowing.primerBolusU} U (${slowing.primerReason})`);
check(rising.primerBolusU > 0,
  `primer on a rise that is not slowing: ${rising.primerBolusU} U (${rising.primerReason})`);

// ── 2. No inactivity raise in the post-exercise recovery window (6.4.4) ──────
// OpenAPSBoostPlugin.kt:447-450 (inactivityRaiseGateOpen), used at line 1297. Sitting still raises
// the profile to 130% normally, and not while the recovery window is open, so the profile stays at
// 100% and the dose is smaller.
const sedentary = over => w.calcAll(inputs(Object.assign(
  { activityState: 'inactive', inactivityPct: 130, bg: 160, delta: 4, shortAvgDelta: 3 }, over)));
const raised = sedentary({ postExercise: false });
const inWindow = sedentary({ postExercise: true });
check(raised.profilePct === 130, `inactivity raise outside the window: profile ${raised.profilePct}%`);
check(inWindow.profilePct === 100, `inactivity raise inside the window: profile ${inWindow.profilePct}%`);
check(inWindow.insulinReqV1 < raised.insulinReqV1,
  `the raise adds insulin, so holding it back must remove some: insulinReq ${raised.insulinReqV1.toFixed(3)} -> ${inWindow.insulinReqV1.toFixed(3)} U`);

// ── 3. The recovery window reduces the Standard dose cap and the Standard dose scale (6.4.0) ─
// OpenAPSBoostPlugin.kt:1809-1820 — boost_bolus and boost_scale are multiplied by the SMB Reduction
// Factor while the window is open. The cap is what binds a Tier 3 rise, so the SMB is smaller.
const scaled = w.BoostEngine.applyPostExerciseRecovery(
  inputs({ postExercise: true, bolusMax: 2.0, scale: 1.0 }));
check(Math.abs(scaled.bolusMax - 1.0) < 1e-9 && Math.abs(scaled.scale - 0.5) < 1e-9,
  `bolus cap and scale in the window: ${scaled.bolusMax} U, scale ${scaled.scale}`);
const bigRise = { bg: 200, delta: 8, shortAvgDelta: 4, longAvgDelta: 2, iob: 0, maxIob: 5,
  bolusMax: 2.0, insulinReqPct: 1.0, basal: 1.0, tdd: 40 };
const capFull = w.calcAll(inputs(Object.assign({ postExercise: false }, bigRise)));
const capHalf = w.calcAll(w.BoostEngine.applyPostExerciseRecovery(
  inputs(Object.assign({ postExercise: true }, bigRise))));
check(capHalf.microBolus < capFull.microBolus,
  `SMB in the recovery window: ${capFull.microBolus.toFixed(2)} U -> ${capHalf.microBolus.toFixed(2)} U`);

// The window is decided per cycle, so step applies the reduction to the cycle, not to the settings.
const cycleCap = postExercise => {
  const settings = inputs({ postExercise: false, bolusMax: 2.0, scale: 1.0, maxIob: 5, primerCapU: 0 });
  const out = w.BoostEngine.step(w.BoostEngine.freshState(),
    Object.assign({ hour: 13, postExercise }, bigRise), settings);
  return out.decision.baseDose;
};
check(cycleCap(true) < cycleCap(false),
  `a cycle inside the window: base tier dose ${cycleCap(false).toFixed(2)} U open, ${cycleCap(true).toFixed(2)} U in the window`);
// And a cycle that closes the window puts the user's own cap back, even when the page pre-applied it.
const reopened = w.BoostEngine.recoveryAdjusted(Object.assign(
  w.BoostEngine.applyPostExerciseRecovery(inputs({ postExercise: true, bolusMax: 2.0, scale: 1.0 })),
  { postExercise: false }));
check(Math.abs(reopened.bolusMax - 2.0) < 1e-9 && Math.abs(reopened.scale - 1.0) < 1e-9,
  `cap and scale after the window closes: ${reopened.bolusMax} U, scale ${reopened.scale}`);
// Nothing is reduced twice when the page has already applied it.
const twice = w.BoostEngine.recoveryAdjusted(
  w.BoostEngine.applyPostExerciseRecovery(inputs({ postExercise: true, bolusMax: 2.0, scale: 1.0 })));
check(Math.abs(twice.bolusMax - 1.0) < 1e-9 && Math.abs(twice.scale - 0.5) < 1e-9,
  `cap and scale after two passes: ${twice.bolusMax} U, scale ${twice.scale}`);

// ── 4. The committed cap can be set up to 5.0 U (6.3.3) ─────────────────────
// DoubleKey.ApsBoostV5CommittedCapU, min 0.0, max 5.0.
check(parseFloat(doc.getElementById('s-committedCap').max) === 5,
  `committed cap slider maximum: ${doc.getElementById('s-committedCap').max}`);
check(w.v6StateCap('COMMITTED', 9, 7.5, 4.0) === 4.0,
  `a committed cap above 2.5 U binds: ${w.v6StateCap('COMMITTED', 9, 7.5, 4.0)}`);

// ── 5. The SMB minutes start at 15 and 20 (6.3.2) ───────────────────────────
// BoostV5AutoConfigApply.smbBasalMinutesSeeds. The simulator starts where a new install does.
const started = w.getInputs();
check(started.smbMin === 15 && started.uamSmbMin === 20,
  `SMB minutes at start: ${started.smbMin} and ${started.uamSmbMin}`);
check(parseFloat(doc.getElementById('s-primerCapU').max) === 2.5,
  `primer ceiling slider maximum: ${doc.getElementById('s-primerCapU').max}`);

// ── What each check reads without its rule ───────────────────────────────────
// A copy of the engine with one rule patched out, run in its own context. Nothing on disk changes.
function engineWithout(find, replace) {
  const src = fs.readFileSync(path.resolve(__dirname, '../../boost_engine.js'), 'utf8');
  if (!src.includes(find)) throw new Error('the rule to patch out is no longer in boost_engine.js: ' + find.slice(0, 40));
  const sandbox = { module: { exports: {} }, console };
  sandbox.exports = sandbox.module.exports;
  vm.runInNewContext(src.replace(find, replace), sandbox);
  return sandbox.module.exports;
}

if (process.argv.includes('--show-what-breaks')) {
  const slowingInput = { bg: 140, iob: 0, maxIob: 3, primerCapU: 0.5, fastCarbConfirm: false,
    recentLowBg: 120, mlHypoRisk: 0, primerUsed: false, delta: 3, shortAvgDelta: 5, v6PriorState: 'OBSERVING' };
  const noGateEngine = engineWithout(
    // biome-ignore lint/suspicious/noTemplateCurlyInString: this is the engine's own source text
    "  } else if (!(m.delta >= m.shortAvgDelta)) {\n    primerReason = `rise slowing: delta ${m.delta.toFixed(1)} below short avg ${m.shortAvgDelta.toFixed(1)}`;\n",
    '');
  const inpP = inputs(slowingInput);
  const rP = noGateEngine.calcAll(inpP);
  const mP = noGateEngine.v6Measurement(inpP, rP, { delta: 3, shortAvgDelta: 5, deltaAccl: 0, hour: 13 });
  const stP = Object.assign(noGateEngine.v6FreshState(), { state: 'OBSERVING', age: 0 });
  const noGatePrimer = noGateEngine.v6Decide(rP.insulinReqV1, mP, stP, noGateEngine.v6Knobs(inpP));
  console.log(`  without the slowing-rise gate, delta 3 on a short average of 5 primes `
    + `${noGatePrimer.primerBolusU.toFixed(2)} U; with it ${slowing.primerBolusU.toFixed(2)} U`);

  const noRaiseEngine = engineWithout(
    "    case 'inactive': profilePct = inactivityRaiseOpen ? inp.inactivityPct : 100; break;",
    "    case 'inactive': profilePct = inp.inactivityPct; break;");
  const noRaise = noRaiseEngine.calcAll(inputs({ activityState: 'inactive', inactivityPct: 130,
    bg: 160, delta: 4, shortAvgDelta: 3, postExercise: true }));
  console.log(`  without the raise gate, the profile inside the window reads ${noRaise.profilePct}%;`
    + ` with it ${inWindow.profilePct}%`);

  const noScaleEngine = engineWithout(
    '  if (!inp.postExercise || inp.recoveryApplied) return inp;',
    '  return inp; // rule removed');
  const noScale = noScaleEngine.calcAll(noScaleEngine.applyPostExerciseRecovery(
    inputs(Object.assign({ postExercise: true }, bigRise))));
  console.log(`  without the cap reduction, the SMB inside the window reads ${noScale.microBolus.toFixed(2)} U;`
    + ` with it ${capHalf.microBolus.toFixed(2)} U`);
}

console.log(fails === 0 ? 'PASS — all Boost 6.4.x rule checks' : `${fails} check(s) FAILED`);
process.exit(fails === 0 ? 0 : 1);
