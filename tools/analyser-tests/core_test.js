// Checks for the pure-function block of boost_analyser.html. The block and boost_engine.js are run in
// a vm context, so no page is needed. Every record here is made up: no person's data is used.
// Usage: node tools/analyser-tests/core_test.js [path/to/boost_analyser.html]
const fs = require("fs");
const path = require("path");
const vm = require("vm");
const assert = require("assert");

const root = path.join(__dirname, "../..");
const html = fs.readFileSync(process.argv[2] || path.join(root, "boost_analyser.html"), "utf8");
assert(!/Boost\s*V1/i.test(html), "the page still names Boost V1");
const start = html.indexOf("/* ================================ CORE");
const end = html.indexOf("/* =============================== ENDCORE");
assert(start > 0 && end > start, "could not find the CORE block");
const A = vm.createContext({});
vm.runInContext(fs.readFileSync(path.join(root, "boost_engine.js"), "utf8"), A);
vm.runInContext(html.slice(start, end), A);

const MIN = 60000, DAY = 1440;
const T0 = new Date(2026, 0, 5).getTime();   // a local midnight, since night and profile times are local
const at = min => T0 + min * MIN;
const iso = min => new Date(at(min)).toISOString();
const near = (a, b, tol, what) => assert(Math.abs(a - b) <= tol, `${what}: ${a}, wanted ${b}`);

// Glucose is flat at 110 and climbs to 200 after 08:00, 13:00 and 19:00, then comes back over 2 hours.
function bgAt(min) {
  const m = min % DAY;
  for (const meal of [480, 780, 1140]) {
    const d = m - meal;
    if (d >= 0 && d < 60) return 110 + 1.5 * d;
    if (d >= 60 && d < 180) return 200 - 0.75 * (d - 60);
  }
  return 110;
}
// The made-up loop predicts as oref does in outline: glucose, less 1 U on board at an ISF of 50, plus
// 30 minutes of the present trend. Its insulinReq is what that prediction needs to reach 100.
const predicted = min => bgAt(min) - 50 + 6 * (bgAt(min) - bgAt(min - 5));
const aaps = (min, sug) => ({ device: "openaps://phone", created_at: iso(min), openaps: { iob: { iob: 1 },
  suggested: Object.assign({ timestamp: iso(min), bg: bgAt(min), COB: 0, targetBG: 100, variable_sens: 50,
    eventualBG: predicted(min), insulinReq: Math.max(0, (predicted(min) - 100) / 50) }, sug) } });
const boost = (min, b) => aaps(min, { boostVersion: "6.4.5+dev.abc1234", boost: Object.assign({ version: "6.4.5",
  dose: { proposedSmbU: 0 }, meal: { state: "IDLE", ageCycles: 0 }, glucose: { bg: bgAt(min), iobU: 1, cobG: 0 },
  isf: { profile: 50, dosing: 50 } }, b) });
const flat = v => [{ time: "00:00", timeAsSeconds: 0, value: v }];
const profile = (units, sens, target) => ({ startDate: iso(-DAY), defaultProfile: "P",
  store: { P: { units, sens: flat(sens), basal: flat(1), carbratio: flat(10), target_low: flat(target), target_high: flat(target) } } });

let n = 0;
const check = (name, fn) => { fn(); n++; console.log("ok  " + name); };

check("each record is named by the system that wrote it", () => {
  assert.strictEqual(A.systemOf(aaps(0)), "AAPS");
  assert.strictEqual(A.systemOf(boost(0)), "Boost 6.4.5");
  assert.strictEqual(A.systemOf(aaps(0, { boostVersion: "6.3.2+master.1" })), "Boost 6.3.2");
  assert.strictEqual(A.systemOf(aaps(0, { boostV5_state: "IDLE" })), "Boost (older version)");
  assert.strictEqual(A.systemOf(Object.assign(aaps(0), { device: "Trio" })), "Trio");
  assert.strictEqual(A.systemOf({ device: "loop://iPhone", loop: { timestamp: iso(0) } }), "Loop");
  assert.strictEqual(A.systemOf({ device: "openaps://phone", pump: {} }), null);
  assert.strictEqual(A.systemOf(Object.assign(aaps(0), { device: "other" })), "unknown");
  // Only 6.4.5 itself is Boost 6.4.5.
  assert.strictEqual(A.systemOf(aaps(0, { boostVersion: "6.4.5" })), "Boost 6.4.5");
  assert.strictEqual(A.systemOf(aaps(0, { boostVersion: "6.4.50+dev.1" })), "Boost 6.4.50");
});

check("a short flip to another system does not start a new period", () => {
  const recs = [];
  for (let m = 0; m < 2 * DAY; m += 5) recs.push({ ts: at(m), sys: m >= 600 && m < 660 ? "Trio" : "AAPS" });
  for (let m = 2 * DAY; m < 4 * DAY; m += 5) recs.push({ ts: at(m), sys: "Boost 6.4.5" });
  const eras = A.buildEras(recs);
  assert.deepStrictEqual(Array.from(eras, e => e.sys), ["AAPS", "Boost 6.4.5"]);
  assert.strictEqual(eras[0].n, 2 * DAY / 5);
  const pick = A.chooseComparator(eras);
  assert.strictEqual(pick.mode, "switched");
  assert.strictEqual(pick.comparator.sys, "AAPS");
  // Somebody who does not use Boost: their own system is the one replayed against.
  const other = A.chooseComparator(A.buildEras(recs.slice(0, 2 * DAY / 5)));
  assert.strictEqual(other.mode, "replay-only");
  assert.strictEqual(other.comparator.sys, "AAPS");
  assert.strictEqual(other.boostEra, null);
  assert.strictEqual(A.chooseComparator(A.buildEras(recs.slice(2 * DAY / 5))).mode, "no-earlier");
});

check("glucose change is worked out per 5 minutes", () => {
  const es = [];
  for (let m = 0; m <= 60; m += 5) es.push({ t: at(m), bg: 100 + 2 * m / 5 });
  const gs = A.glucoseStatusAt(es, at(61));
  assert.strictEqual(gs.bg, 124);
  near(gs.delta, 2, 1e-9, "delta");
  near(gs.shortAvgDelta, 2, 1e-9, "short average");
  near(gs.longAvgDelta, 2, 1e-9, "long average");
  assert.strictEqual(A.glucoseStatusAt(es, at(70)), null);   // the newest reading is too old
});

check("the profile is read in mg/dL whatever units it was written in", () => {
  const p = A.makeProfileLookup([profile("mmol", 3, 5.5)])(at(600));
  near(p.isf, 54.05, 0.01, "ISF");
  near(p.target, 99.09, 0.01, "target");
  assert.strictEqual(p.basal, 1);
  assert.strictEqual(A.makeProfileLookup([])(at(0)), null);
});

check("insulin is summed from boluses, temp basals and the profile basal", () => {
  const tr = A.prepareTreatments([
    { eventType: "Correction Bolus", insulin: 0.4, isSMB: true, created_at: iso(100) },
    { eventType: "Correction Bolus", insulin: 0.4, isSMB: true, created_at: iso(100) },   // sent twice
    { eventType: "Meal Bolus", insulin: 5, carbs: 40, created_at: iso(480) },
    { eventType: "Temp Basal", absolute: 2, duration: 60, created_at: iso(600) },
    { eventType: "Temp Basal", percent: -100, durationInMilliseconds: 30 * MIN, created_at: iso(900) },
  ]);
  const x = A.insulinTotals(tr, at(0), at(DAY), A.makeProfileLookup([profile("mg/dl", 50, 100)]));
  near(x.bolus, 5.4, 1e-9, "bolus");
  near(x.auto, 0.4, 1e-9, "automatic bolus");
  near(x.basal, 24 + 1 - 0.5, 1e-9, "basal");
  assert.strictEqual(tr.carbs.length, 1);
});

check("an automatic bolus goes to the cycle that decided it", () => {
  const cycles = [0, 5, 10].map(m => ({ ts: at(m) }));
  const got = A.attributeAutoBoluses(cycles, [
    { ts: at(5) + 20000, u: 0.3, auto: true }, { ts: at(8), u: 0.2, auto: true },
    { ts: at(11), u: 1, auto: false }, { ts: at(40), u: 0.5, auto: true }]);
  near(got[1], 0.5, 1e-9, "second cycle");
  assert.strictEqual(got[0] + got[2], 0);   // the bolus 30 minutes after the last cycle goes nowhere
});

check("one cycle is kept for each 5 minutes, and an AAPS ISF is read as mg/dL", () => {
  const cs = A.buildCycles([aaps(0, { variable_sens: 12 }), aaps(1), aaps(5)]);
  assert.strictEqual(cs.length, 2);
  assert.strictEqual(cs[0].isfLogged, 12);   // a Trio ISF this small is taken for mmol/L; this one is not
});

check("70 mg/dL is in range and 69 is below it", () => {
  const g = A.glycaemia([69, 70, 100, 180, 181].map(bg => ({ bg })));
  assert.strictEqual([g.below70, g.tir, g.above180].join(), "20,60,20");
  assert.strictEqual(A.median([1, 2, 3, 10]), 2.5);
});

// Field names as Trio (Determination.swift, PumpHistoryStorage.swift) and Loop (NightscoutKit) write them.
check("Trio and Loop records are read by the names those apps write", () => {
  const trio = { device: "Trio", created_at: iso(0), openaps: { iob: { iob: 1 },
    suggested: { timestamp: iso(0), bg: 150, eventualBG: 140, insulinReq: 0.4, units: 0.2, ISF: 2.8, current_target: 5.5 } } };
  const loop = { device: "loop://iPhone", created_at: iso(5), loop: { timestamp: iso(5), iob: { iob: 1 },
    predicted: { values: [150, null, 120, 135] }, automaticDoseRecommendation: { bolusVolume: 0.15 } } };
  const [c1, c2] = A.buildCycles([trio, loop]);
  near(c1.target, 99.09, 0.01, "Trio target"); near(c1.isfLogged, 50.45, 0.01, "Trio ISF");
  assert.deepStrictEqual([c1.eventual, c1.insulinReq, c1.units], [140, 0.4, 0.2]);
  assert.deepStrictEqual([c2.units, c2.predMin, c2.eventual], [0.15, 120, 135]);
  const { bol } = A.prepareTreatments([{ eventType: "SMB", insulin: 0.2, created_at: iso(1), enteredBy: "Trio" },
    { eventType: "Correction Bolus", insulin: 0.15, automatic: true, created_at: iso(6) },
    { eventType: "Bolus", insulin: 2, created_at: iso(7) }]);
  assert.strictEqual(bol.map(b => b.auto).join(), "true,true,false");
});

check("Boost settings are read into the engine's units", () => {
  const raw = { boost_insulin_req_pct: 70, boost_dynisf_velocity: 60, boost_use_tdd: true, boost_night_mode_start: "23:00",
    boost_dynisf_normal_target: 5.5, boost_dynisf_bg_cap: 210, boost_night_mode_bg_offset: 1.5, some_other_key: 1, autoConfigSet: [] };
  const m = A.mapSettings(raw, true);
  near(m.settings.insulinReqPct, 0.7, 1e-9, "insulin required");
  near(m.settings.velocity, 0.6, 1e-9, "velocity");
  assert.strictEqual(m.settings.useTdd, true);
  assert.strictEqual(m.settings.nightStart, "23:00");
  near(m.settings.normTarget, 99.09, 0.01, "normal target set in mmol/L");
  assert.strictEqual(m.settings.bgCap, 210);                    // not set, so still the mg/dL default
  near(m.settings.nightOffset, 27.02, 0.01, "night offset set in mmol/L");
  assert.deepStrictEqual(Array.from(m.unmapped), ["some_other_key"]);
  // The same small offset from somebody who works in mg/dL is left alone.
  assert.strictEqual(A.mapSettings({ boost_night_mode_bg_offset: 5 }, false).settings.nightOffset, 5);
  assert.strictEqual(A.mapSettings(null).settings.bolusMax, 2.5);
});

// A stand-in engine: it counts its calls through the state it is handed back.
const counting = { freshState: () => 0, step: (state, cycle) => { counting.last = cycle;
  return { state: state + 1, decision: { dose: cycle.bg > 150 ? 0.2 : 0, state: "IDLE" } }; } };
check("the replay runs the engine once for each cycle it can use", () => {
  const es = [];
  for (let m = -60; m < 600; m += 5) if (m < 300 || m >= 330) es.push({ t: at(m), bg: m >= 400 ? 160 : 110 });
  const cycles = [];
  for (let m = 0; m < 600; m += 5) cycles.push({ ts: at(m) + 30000, iob: m === 100 ? null : 1.3, cob: 0, target: 110,
    eventual: m === 200 ? null : 130, insulinReq: 0.4, isfLogged: 40, profileIsf: 50, boost: { dose: { proposedSmbU: m >= 400 && m < 500 ? 0.2 : 0 }, meal: { state: m < 300 ? "IDLE" : "RISING" } } });
  const ctx = { es, profileAt: A.makeProfileLookup([profile("mg/dl", 50, 100)]), tddAt: null, carbs: [] };
  const rep = A.replayCycles(cycles, ctx, A.mapSettings(null).settings, counting);
  // 120 cycles: 1 has no IOB, 1 has no prediction, and the sensor gap leaves 5 with no reading in the last 7 minutes.
  assert.deepStrictEqual(Object.assign({}, rep.skipped), { glucose: 5, iob: 1, profile: 0, prediction: 1 });
  assert.strictEqual(rep.rows.length, 113);
  // The record says target 110 and ISF 40, the profile 100 and 50. 0.4 U at the logged ISF is
  // 16 mg/dL above the record's target.
  assert.strictEqual(counting.last.target, 110);
  assert.strictEqual(counting.last.sizingBg, 126);
  assert.strictEqual(counting.last.profIsf, 50);
  assert.strictEqual(rep.rows[0].isf, 40);
  assert.strictEqual(counting.last.iob, 1.3);
  assert.strictEqual(counting.last.eventualBG, 130);
  // The last cycle sees the replay's own 11 doses of the 55 minutes before it.
  near(counting.last.recentSmbVolume60Min, 2.2, 1e-9, "replayed insulin in the last 60 minutes");
  assert.strictEqual(rep.rows.filter(r => r.replay > 0).length, 40);
  const f = A.fidelitySummary(rep.rows);
  assert.strictEqual(f.n, 113);
  // One side or the other doses on 40 cycles, and the replay doses on 20 that Boost did not. The 73
  // cycles where neither dosed are not counted.
  assert.strictEqual(f.dosed, 40);
  near(f.withinPct, 50, 1e-6, "cycles within 0.05 U");
  near(f.statePct, 100 * 58 / 113, 1e-6, "same meal state");
});

// The same rise of 120 mg/dL in an hour, replayed by the real engine from 02:00 and from 12:00.
check("in the night window only the base dose is left", () => {
  const riseAt = (start, nightMode) => {
    const bg = m => m < start ? 110 : 110 + 2 * (m - start);
    const es = [], cycles = [];
    for (let m = start - 60; m <= start + 60; m += 5) {
      es.push({ t: at(m), bg: bg(m) });
      if (m >= start) cycles.push({ ts: at(m) + 30000, iob: 0.5, cob: 0, target: 100, eventual: bg(m) + 40,
        insulinReq: (bg(m) - 60) / 50, isfLogged: 50, profileIsf: 50, predMin: null, boost: null });
    }
    const ctx = { es, profileAt: A.makeProfileLookup([profile("mg/dl", 50, 100)]), tddAt: null, carbs: [] };
    return Array.from(A.replayCycles(cycles, ctx, Object.assign(A.mapSettings(null).settings, { nightMode })).rows, r => r.replay);
  };
  const base = 1 * 20 / 60;   // basal 1 U/h for the 20 minutes base oref allows
  const night = riseAt(120, false), day = riseAt(720, false);
  assert(night.every(u => u > 0 && u <= base), "night doses: " + night);
  assert(Math.max(...day) > 2 * base, "day doses: " + day);
  // Night mode also blocks the base dose until glucose is 27 mg/dL above target.
  assert.strictEqual(riseAt(120, true).slice(0, 3).join(), "0,0," + night[2]);
});

// Made-up history. sysAt(m) names the system at each minute: "aaps", "boost", "trio" or "other" (a
// device this page cannot name). Glucose is boostShift higher while Boost 6.4.5 runs.
function history(days, sysAt, boostShift) {
  const data = { entries: [], ds: [], treatments: [], profiles: [profile("mg/dl", 50, 100)] };
  for (let m = 0; m < days * DAY; m += 5) {
    const sys = sysAt(m);
    data.entries.push({ sgv: bgAt(m) + (sys === "boost" ? boostShift || 0 : 0), date: at(m) });
    data.ds.push(sys === "boost" ? boost(m + 1)
      : Object.assign(aaps(m + 1), sys === "aaps" ? {} : { device: sys === "trio" ? "Trio" : "other" }));
    if (sys === "aaps" && [500, 800, 1160].includes(m % DAY))
      data.treatments.push({ eventType: "Correction Bolus", insulin: 0.3, isSMB: true, created_at: iso(m + 1) });
  }
  const last = data.ds[data.ds.length - 1].openaps.suggested.boost;
  if (last) last.settings = { boost_bolus_cap: 1.5, autoConfigSet: [] };
  return data;
}
// AAPS for the first aapsDays, then Boost 6.4.5.
const madeUpDays = (days, aapsDays, boostShift) => history(days, m => m < aapsDays * DAY ? "aaps" : "boost", boostShift);

check("6 made-up days, 3 on AAPS and then 3 on Boost 6.4.5, go through from start to end", () => {
  const m = A.analyseAll(madeUpDays(6, 3), null);
  assert.strictEqual(m.pick.mode, "switched");
  assert.strictEqual(m.cf.L.act, "AAPS");
  assert.strictEqual(m.settings.bolusMax, 1.5);
  near(m.outcomes.w.nDays, 3, 0.01, "days compared");
  assert.strictEqual(m.outcomes.cmp.meals.n, 9);
  assert.strictEqual(m.outcomes.boost.meals.n, 9);
  near(m.outcomes.cmp.gly.tir, m.outcomes.boost.gly.tir, 0.2, "time in range, same glucose in both periods");
  near(m.outcomes.cmp.insulin.basalPerDay, 24, 0.1, "basal a day");
  near(m.outcomes.cmp.insulin.bolusPerDay, 0.9, 0.01, "bolus a day before");
  near(m.outcomes.boost.insulin.bolusPerDay, 0, 1e-9, "bolus a day after");
  assert.strictEqual(m.cf.fromTreatments, true);
  near(m.cf.totals.act, 2.7, 1e-9, "what AAPS gave");
  assert(m.cf.rows.length > 850 && m.cf.rows.every(r => Number.isFinite(r.replay) && r.replay >= 0), "replayed doses");
  assert(m.cf.totals.rep > 0, "Boost 6.4.5 doses on the rises");
  assert(m.cf.netDiff > 0 && m.cf.netDiff < m.cf.totals.rep - m.cf.totals.act, "the difference is smaller once the replay's own insulin on board is counted: " + m.cf.netDiff);
  assert(m.cf.rows.filter(r => r.replay > 0).every(r => r.bg > 110), "and only on the rises");
  assert(m.fidelity.n > 850 && m.work.n === 864 && m.cf.cycles === 864);
  // Each cycle's difference is Boost 6.4.5 minus AAPS.
  near(m.cf.deltas.reduce((a, d) => a + d, 0), m.cf.totals.rep - m.cf.totals.act, 1e-9, "sum of the differences");
  if (process.env.SHOW) console.log(JSON.stringify({ totals: m.cf.totals, skipped: m.cf.skipped, fidelity: m.fidelity,
    cmp: m.outcomes.cmp, nearMiss: m.cf.nearMiss.length, peaks: m.cf.cfPeaks.length, states: m.work.states }, null, 1));
});

// 2 days of AAPS, 2 of Boost 6.4.5, then 2 of AAPS again with an hour of Trio and half an hour of a
// device with no name inside them.
check("only the period's own cycles are replayed", () => {
  const sysAt = m => m < 2 * DAY ? "aaps" : m < 4 * DAY ? "boost"
    : m >= 5 * DAY + 600 && m < 5 * DAY + 660 ? "trio" : m >= 5 * DAY + 900 && m < 5 * DAY + 930 ? "other" : "aaps";
  const m = A.analyseAll(history(6, sysAt), null);
  assert.strictEqual(Array.from(m.eras, e => e.sys).join(), "AAPS,Boost 6.4.5,AAPS");
  assert.strictEqual(m.pick.mode, "replay-only");
  assert.strictEqual(m.unknownN, 6);
  assert.strictEqual(m.cf.cycles, 2 * 288 - 12 - 6);   // the last AAPS period, less the Trio hour and the 6 with no name
  assert.strictEqual(m.work.n, 2 * 288);
});

// 2 days of Boost 6.4.3, 1 of Boost 6.4.4 and 3 of Boost 6.4.5: the replay covers both earlier versions.
const olderBoost = (days, days643, days644) => {
  const data = madeUpDays(days, days643 + days644);
  data.ds.slice(0, (days643 + days644) * 288).forEach((d, i) => { d.openaps.suggested.boostVersion = i < days643 * 288 ? "6.4.3" : "6.4.4"; });
  return data;
};
check("every earlier version before Boost 6.4.5 is replayed, taken together", () => {
  // An hour of Trio inside the Boost 6.4.3 days is left out. Boost 6.4.3 has no bolus treatments, only the
  // 0.1 U its loop record decided at 08:20 each day; Boost 6.4.4 has its 3 treatments of 0.3 U.
  const data = olderBoost(6, 2, 1);
  data.ds.slice(120, 132).forEach(d => { delete d.openaps.suggested.boostVersion; d.device = "Trio"; });
  data.treatments = data.treatments.filter(t => Date.parse(t.created_at) >= at(2 * DAY));
  [100, 388].forEach(i => { data.ds[i].openaps.suggested.units = 0.1; });
  const m = A.analyseAll(data, null);
  assert.strictEqual(Array.from(m.eras, e => e.sys).join(), "Boost 6.4.3,Boost 6.4.4,Boost 6.4.5");
  assert.strictEqual(m.pick.comparator.sys, "Boost 6.4.3 and Boost 6.4.4");
  assert.strictEqual(m.cf.cycles, 3 * 288 - 12);
  assert.strictEqual(m.cf.L.act, "Boost 6.4.3 and Boost 6.4.4");
  assert.strictEqual(m.cf.fromTreatments, "some");
  near(m.cf.totals.act, 0.2 + 0.9, 1e-9, "doses from the loop records of one version and the treatments of the other");
  near(m.outcomes.w.nDays, 3, 0.01, "days compared");
  const era = (sys, d) => ({ sys, from: at(d * DAY), to: at((d + 1) * DAY - 5), n: 288 });
  const cmp = (...list) => A.chooseComparator(list.concat([era("Boost 6.4.5", 9)])).comparator;
  // An earlier stretch of Boost 6.4.5 ends the comparison: what came before it is left out.
  assert.strictEqual(cmp(era("AAPS", 5), era("Boost 6.4.5", 6), era("Boost 6.4.4", 7), era("Boost 6.4.3", 8)).sys, "Boost 6.4.4 and Boost 6.4.3");
  // So does a gap of more than 6 hours, here the whole of day 6.
  const afterGap = cmp(era("AAPS", 5), era("Trio", 7), era("Boost 6.4.4", 8));
  assert.strictEqual(afterGap.sys, "Trio and Boost 6.4.4");
  assert.strictEqual(afterGap.from, at(7 * DAY));
  // Each system is named once, and the period just before the change is used whatever the gap before Boost 6.4.5.
  assert.strictEqual(cmp(era("AAPS", 5), era("Trio", 6), era("AAPS", 7), era("Loop", 8)).sys, "AAPS, Trio and Loop");
  assert.strictEqual(cmp(era("AAPS", 5)).sys, "AAPS");
});

// The page itself, in jsdom (borrowed from the simulator tests).
check("the page draws each kind of history, and says which it is", () => {
  const w = require("../simulator-tests/load.js").loadWindow(process.argv[2] || path.join(root, "boost_analyser.html"));
  const el = id => w.document.getElementById(id);
  const cells = (id, label) => Array.from(Array.from(el(id).rows).find(r => r.cells[0].textContent === label).cells, c => c.textContent);
  const draw = (data, eraText, shown) => {
    w.render(w.analyseAll(data, null));
    const text = el("results").textContent;
    assert(!/NaN|undefined|\[object|Boost\s*V1/.test(text), eraText + ": " + (/.{40}(NaN|undefined|\[object|Boost\s*V1).{40}/.exec(text) || [])[0]);
    assert(el("eraLine").textContent.includes(eraText), el("eraLine").textContent);
    for (const id of ["secOutcomes", "secFidelity", "secCf", "fidNone", "cfNone"])
      assert.strictEqual(el(id).style.display !== "none", shown.includes(id), eraText + ": " + id);
  };
  // Moved to Boost 6.4.5, where glucose then ran 20 mg/dL higher.
  draw(madeUpDays(6, 3, 20), "It is compared with AAPS, the system you used before it", ["secOutcomes", "secFidelity", "secCf"]);
  assert.strictEqual(cells("outTable", "Mean glucose (mg/dL)")[3], "+20");
  const [, , act, rep, diff] = cells("splitTable", "Day");
  assert(+rep > +act && diff === "+" + (rep - act).toFixed(2), `Day row: ${act}, ${rep}, ${diff}`);
  // Two earlier versions. The 2 days set beside Boost 6.4.5 were all Boost 6.4.4, and are named so.
  draw(olderBoost(5, 1, 2), "It is compared with Boost 6.4.3 and Boost 6.4.4, the systems you used before it, taken together", ["secOutcomes", "secFidelity", "secCf"]);
  assert(el("outWindow").textContent.includes("days from each: Boost 6.4.4 from"), el("outWindow").textContent);
  for (const v of ["Boost 6.4.3", "Boost 6.4.4"]) assert.strictEqual(cells("eraTable", v)[4], "compared with Boost 6.4.5");
  // Never used Boost 6.4.5.
  draw(madeUpDays(3, 3), "Boost 6.4.5 is replayed on your AAPS history", ["secCf", "fidNone"]);
  // No earlier system.
  draw(madeUpDays(3, 0), "there is no earlier system in this period", ["secFidelity", "cfNone"]);
  // One AAPS record 7 hours before Boost 6.4.5 starts: a period with no length.
  const short = madeUpDays(2, 0);
  short.ds.unshift(aaps(-420));
  draw(short, "less than 1 day on one side of the change", ["secFidelity", "secCf"]);
});

console.log(n + " checks passed");
