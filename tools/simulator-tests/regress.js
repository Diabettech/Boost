// The working copy against HEAD, on inputs where no Boost 6.4.x rule applies.
//
// On an input with no exercise, no recovery window and the primer off, a change to a 6.4.x rule
// should leave the dose where it was. Anything that moves is either a rule this file deliberately
// leaves out of the grid, or an unintended change, and a difference is printed with the input that
// produced it.
//
// The meal score reads the clock for its time-of-day term, in both files, so both are driven in the
// same run and the term is the same on each side.
//
// Two settings are written on both pages before the comparison, because their defaults changed
// on purpose: the SMB basal minutes now start at 15 and 20 (BoostV5AutoConfigApply), which moves
// Tier 8's cap. Holding them equal keeps the comparison on the dosing rules.
const { JSDOM } = require('jsdom');
const { simHtml, stubCanvas } = require('./load.js');

const load = f => new JSDOM(simHtml(f),
  { runScripts: 'dangerously', pretendToBeVisual: true, url: 'https://example.invalid/', beforeParse: stubCanvas }).window;
const A = load(process.argv[2]), B = load(process.argv[3]);
for (const w of [A, B]) {
  w.document.getElementById('s-smbMin').value = '30';
  w.document.getElementById('s-uamSmbMin').value = '30';
}

// The fields both files compute. V2's ISF is left out: 6.4.4 never runs it and the working copy no
// longer derives it.
const CALC_KEYS = ['isfV1', 'sensNTV1', 'insulinReqV1', 'microBolus', 'tier', 'maxBasalBolus',
  'baseReqDivisor', 'scaledDivisor', 'scale_pct', 'delta_accl', 'eventualBG', 'profilePct',
  'effectiveBasal', 'nightSuppressed', 'ioBlock', 'boostDisabledScale', 'fastCarbScale',
  'inPostRescueWindow', 'boost_scale', 'aggScore'];
const V6_KEYS = ['state', 'score', 'budget', 'actionMult', 'rawDose', 'velScaled', 'capped',
  'prospectiveShot', 'confirmDoseAdequate', 'primerBolusU', 'finalDose'];

const v6Run = (w, inp, r) => {
  const prior = w.v6FreshState(); prior.state = inp.v6PriorState;
  if (prior.state === 'OBSERVING') prior.age = 2;
  if (prior.state !== 'IDLE' && prior.state !== 'OBSERVING') { prior.committed = true; prior.age = 1; }
  const d = w.v6Decide(r.insulinReqV1, w.v6Measurement(inp, r), prior, w.v6Knobs(inp));
  const ov = w.v6Override(d, r.tier === 'BLOCKED' ? 0 : r.microBolus, { recentLowBg: inp.recentLowBg, bg: inp.bg, cumSmbCap: 0 });
  return { ...Object.fromEntries(V6_KEYS.map(k => [k, d[k]])), overrideDose: ov.dose };
};

// No exercise, no recovery window and the primer off, so none of the 6.4.x rules can fire.
const FIXED = { activityState: 'normal', postExercise: false, primerCapU: 0, primerUsed: false };
const GRID = [
  {bg:60,delta:-6,iob:2}, {bg:90,delta:0,iob:0}, {bg:140,delta:2,iob:0.5},
  {bg:180,delta:8,iob:1}, {bg:250,delta:12,iob:3}, {bg:340,delta:-2,iob:0.2},
];
let diffs = 0, n = 0;
for (const g of GRID) {
  for (const state of ['IDLE','OBSERVING','CONFIRMED','COMMITTED','RECOVERING']) {
    for (const tdd of [25, 40, 70]) {
      const run = w => {
        const inp = Object.assign(w.getInputs(), FIXED, g, { tdd, v6PriorState: state });
        const r = w.calcAll(inp);
        return JSON.stringify(Object.fromEntries(CALC_KEYS.map(k => [k, r[k]])))
          + JSON.stringify(v6Run(w, inp, r));
      };
      const a = run(A), b = run(B);
      n++;
      if (a !== b) { diffs++; if (diffs <= 3) console.log(`  DIFF bg=${g.bg} ${state} tdd=${tdd}\n    was ${a}\n    now ${b}`); }
    }
  }
}
console.log(diffs === 0 ? `PASS — ${n} input combinations identical in mg/dL (tiers and the meal engine)` : `${diffs}/${n} DIFFER`);
process.exit(diffs === 0 ? 0 : 1);
