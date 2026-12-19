// ════════════════════════════════════════════════════════════
// Boost 6.4.5 dosing engine
// ════════════════════════════════════════════════════════════
// A port of the dosing path in the Boost plugin for AAPS 4.0.0, written so that a page can either
// show one cycle or replay a run of them. There is no page markup and no DOM access here, so the
// simulator and the analyser can load the same file.
//
// Every glucose value, every change over 5 minutes and every sensitivity factor in this file is in
// mg/dL. A page that shows mmol/L converts on the way out and never on the way in.
//
// Boost 6.4.5 doses in two parts. The Boost tiers size a base SMB from insulinReq (calcAll below),
// and the V6 meal state machine decides the dose that is actually given (v6Decide, v6Override). The
// base dose still matters in 6.4.5: it caps V6 outside a meal state, it is what a sleeping cycle
// falls back to, and it bounds the early primer.
//
// BoostEngine.step() at the end of the file replays one 5-minute cycle and is the API a page uses.
// ════════════════════════════════════════════════════════════

function calcInsulinDivisor(peak) {
  // From OpenAPSBoostPlugin.kt line 594
  return peak < 60 ? (90 - peak) + 30 : (90 - peak) + 40;
}

function capBg(bg, cap) {
  return bg > cap ? cap + (bg - cap) / 3.0 : bg;
}

// ISF at normalTarget (1800/TDD·ln), the formula 6.4.5 runs
function calcSensNormalTargetV1(tdd, normalTarget, divisor) {
  if (tdd <= 0) return null;
  const logTerm = Math.log(normalTarget / divisor + 1);
  if (logTerm <= 0) return null;
  return 1800.0 / (tdd * logTerm);
}

// ISF at a given BG using getIsfByProfile (DetermineBasalBoost.kt line 60-68)
// sensNT = sensNormalTarget, velocity: 0-1
function calcIsfAtBg(bg, sensNT, normalTarget, divisor, velocity, bgCap) {
  let bgAdj = capBg(bg, bgCap);
  bgAdj = Math.max(bgAdj, 1);
  const sensBG = Math.log(bgAdj / divisor + 1);
  if (sensBG <= 0) return sensNT;
  const scaler = Math.log(normalTarget / divisor + 1) / sensBG;
  return sensNT * (1 - (1 - scaler) * velocity);
}

// ════════════════════════════════════════════════════════════
// Boost V6 meal engine (port of openAPSBoostV5)
// ────────────────────────────────────────────────────────────
// V6 overrides the SMB the Boost tiers sized. It does NOT recompute
// ISF/sensitivity — it consumes the base insulinReq (baseInsulinReq,
// which already carries DynISF + TDD + autosens) and replaces the
// 8-tier SMB with: finalDose = aggression_budget × action_multiplier(state)
// → velocity-scale → state-cap → ordered safety gates.
// Ports: DetermineBasalBoostV5 / MealSignalScore / MealHypothesis /
//        AggressionBudget / MealActionMultiplier / SafetyGates.
// ════════════════════════════════════════════════════════════
const V6 = {
  // ── MealSignalScore.kt weights (sum 1.07) ──
  W_DELTA: 0.30, W_DELTA_ACCL: 0.16, W_ML: 0.20, W_NOT_LOW: 0.12,
  W_MEAL_TOD: 0.10, W_NOT_EX: 0.04, W_SUSTAINED: 0.15,
  ML_RENORM_FACTOR: 1.07 / (1.07 - 0.20), // ≈1.2299 — weights sum to 1.07 not 1.0 (2026-07-06 parity fix; matches Kotlin/Trio)
  ML_RENORM_AFTER_CYCLES: 3,             // renorm only after ≥3 consecutive null-ML cycles
  NOT_LOW_FLOOR: 0.4,                    // notRecentlyLow floor (continuous term, MealSignalScore.kt:183-186)
  // ── MealHypothesis.kt thresholds ──
  ENTER_OBSERVING: 0.44, CONFIRM_SCORE: 0.55, CONFIRM_OFFSET: 30.0,
  CONFIRM_MIN_AGE: 2, FALLBACK_IDLE_SCORE: 0.36, FALLBACK_IDLE_AGE: 2,
  RECOVER_DECEL: -5.0, RECOVER_IDLE_SCORE: 0.18,
  RECOVER_REENGAGE_ACCL: 10.0, RECOVER_REENGAGE_DELTA: 3.0,
  RECOVER_REENGAGE_OFFSET: 20.0, RECOVER_REENGAGE_MIN_AGE: 1,
  // MealHypothesis.kt RECOVERING_ENTRY_MAX_DELTA / RECOVERING_REENGAGE_RISE_DELTA
  RECOVER_ENTRY_MAX_DELTA: 3.0, RECOVER_REENGAGE_RISE_DELTA: 8.0,
  // fast-carb fast-path (2026-06-16) + post-hypo rescue guard (2026-07-02)
  // 2026-07-03 retune: Δ 8→6, accl 15→10, score 0.60→0.65 (replay sweep: +21 meals ~9 min earlier, false fires 39%→32%)
  FC_DELTA: 6.0, FC_ACCL: 10.0, FC_SCORE: 0.65, FC_MIN_RECENT_LOW: 80.0,
  // 2026-07-02 confirm dose-adequacy gate (DetermineBasalBoostV5.kt:166-169, MealHypothesis.kt:109)
  CONFIRM_FLOOR_FRAC_OF_CONFIRMED_CAP: 0.8,
  // 2026-07-06 pin: the committedCap term of the confirm floor is capped at the factory 0.5 so a
  // user-raised committed Meal dose cap can't tighten the confirm gate (MealHypothesis.kt:140,151-155).
  CONFIRM_FLOOR_COMMITTED_TERM_MAX: 0.5,
  // ── MealActionMultiplier.kt ──
  ACTION: { IDLE: 1.0, OBSERVING: 0.3, CONFIRMED: 1.8, COMMITTED: 1.0, RECOVERING: 0.4 },
  // ── AggressionBudget.kt ──
  BUDGET_FLOOR: 0.30, ML_HYPO_THRESHOLD: 0.30, ML_HYPO_FLOOR: 0.50, POST_EX_SCALE: 0.50,
  // ── DetermineBasalBoostV5.kt dose calibration ──
  VEL_RISE_HI: 50.0, VEL_RISE_LO: 25.0, VEL_FLOOR: 0.40,
  // Kotlin constant DEFAULTS (MAX_CONFIRMED_COMMIT_DOSE_U / MAX_COMMITTED_DOSE_U); the RUNTIME
  // caps are the user prefs DoubleKey.ApsBoostV5ConfirmedCapU (default 2.5, 0–7.5) and
  // ApsBoostV5CommittedCapU (default 0.5, 0–5.0) — surfaced as sliders in this simulator.
  DEFAULT_CAP_CONFIRMED: 1.0, DEFAULT_CAP_COMMITTED: 0.25,
  // Early primer (DetermineBasalBoostV5 PRIMER_* constants, sizing as reworked 2026-07-30).
  PRIMER_RISE_SHORT_AVG_MIN: 3.0,    // trigger: shortAvgDelta at or above this
  PRIMER_MIN_RECENT_LOW_MGDL: 80.0,  // no low below this in the recent window
  PRIMER_DELTA_MIN: 3.0,             // delta floor for the gate
  PRIMER_DELTA_RAMP_LO: 1.5, PRIMER_DELTA_FULL: 8.0,   // fRise ramp
  PRIMER_BG_LO: 90.0, PRIMER_BG_LO_SPAN: 20.0,         // fBg lower shoulder
  PRIMER_BG_CEIL: 220.0, PRIMER_BG_FADE: 40.0,         // fBg upper fade
  // ── SafetyGates.kt ──
  IOB_T0: 0.50, IOB_T1: 0.70, IOB_T2: 0.85,
  IOB_S1: 0.85, IOB_S2: 0.60, IOB_S3: 0.40,
  DECEL_FULL: -15.0, DECEL_FLOOR: 0.30, DECEL_VEL_FALLBACK: 8.0,
  MAX_DELTA_RATIO: 0.30,           // maxDelta > 0.30 × bg hard-disables (SafetyGates.kt:121-123)
  DEFAULT_LGS_THRESHOLD: 80.0,     // minGuard threshold = lgsThreshold (default 80)
  SPIKE_CAP_MULT: 2.5,
  AGE_TICK_MS: 4 * 60 * 1000,      // DetermineBasalBoostV5 AGE_TICK_MS, the ML-null count's tick
  // The SMB Reduction Factor the recovery window applies to the Standard dose cap and the
  // Standard dose scale (DoubleKey.ApsBoostPostExerciseRecoveryScale, default 0.5; OpenAPSBoostPlugin.kt:1809-1820).
  RECOVERY_SMB_SCALE: 0.50,
};

function clamp01(x) { return Math.max(0, Math.min(1, x)); }
function clipNorm(v, lo, hi) { return hi <= lo ? 0 : Math.max(0, Math.min(1, (v - lo) / (hi - lo))); }

// Phase 1.a — meal_signal_score (MealSignalScore.kt)
// Returns { score, renorm, terms }. ML weight is dropped + renormalized ONLY after ≥3
// consecutive null-ML cycles (mlNullStreak); a briefly-null model contributes 0 at full weights.
function v6MealScore(m) {
  const deltaTerm    = clipNorm(m.delta, 0, 20.0);
  const deltaAcclTerm= clipNorm(m.deltaAccl, 0, 30.0);
  // Continuous notRecentlyLow: max(0.4, clipNormalize(recentLowBg, 70, 100))
  const notLowTerm   = Math.max(V6.NOT_LOW_FLOOR, clipNorm(m.recentLowBg, 70.0, 100.0));
  const todTerm      = v6MealTimeOfDay(m.hour);
  const notExTerm    = m.exercising ? 0.0 : 1.0;
  const sustainedTerm= clipNorm(m.cumRise30, 20.0, 60.0);
  const mlNull = (m.mlMealLikely == null);
  const renorm = mlNull && (m.mlNullStreak || 0) >= V6.ML_RENORM_AFTER_CYCLES;
  // 6-feature partial sum (everything except ML)
  const partial = V6.W_DELTA*deltaTerm + V6.W_DELTA_ACCL*deltaAcclTerm
    + V6.W_NOT_LOW*notLowTerm + V6.W_MEAL_TOD*todTerm
    + V6.W_NOT_EX*notExTerm + V6.W_SUSTAINED*sustainedTerm;
  const raw = renorm
    ? V6.ML_RENORM_FACTOR * partial                       // drop ML, rescale the rest
    : partial + V6.W_ML * (mlNull ? 0.0 : m.mlMealLikely); // null-but-<3-cycles: term = 0, no rescale
  return {
    score: clamp01(raw), renorm,
    terms: { deltaTerm, deltaAcclTerm, notLowTerm, todTerm, notExTerm, sustainedTerm },
  };
}

// Gaussian meal-time-of-day bumps at 08:00, 13:00, 19:00 (width 2h — MealSignalScore.kt:195-205)
function v6MealTimeOfDay(hour) {
  const peaks = [8, 13, 19], sigma = 2.0;
  let best = 0;
  peaks.forEach(p => {
    const g = Math.exp(-Math.pow(hour - p, 2) / (2 * sigma * sigma));
    if (g > best) best = g;
  });
  return best;
}

// deltaDeclining helper (MealHypothesis.kt:315-322): strict monotonic decline over the window.
// The plugin feeds [longAvgDelta, shortAvgDelta, delta] as its 3-point history.
function v6DeltaDeclining(history) {
  if (!history || history.length < 3) return false;
  const tail = history.slice(-3);
  for (let i = 0; i < tail.length - 1; i++) {
    if (tail[i] <= tail[i + 1]) return false;
  }
  return true;
}

// Phase 1.b — state machine step (MealHypothesis.kt step()). st carries hysteresis:
// { state, age, maxScore, maxOffset, committed }.
// NOTE age semantics match Kotlin: all age gates check the PRE-increment age (age enters a state
// at 0 and increments on each non-transition cycle), so OBSERVING→CONFIRMED is first possible on
// the 4th OBSERVING cycle (age ≥ 2 seen on the cycle after the 2nd increment).
function v6MealStep(st, m) {
  const score = m.score;
  const offset = m.eventualBgOffset;  // eventualBg − targetBg (signed)
  // fast-carb fast-path: pref toggle AND post-hypo rescue guard (recentLowBg ≥ 80) AND awake,
  // not exercising, sharp + accelerating + score-corroborated rise.
  const fcEnabled = m.fastCarbConfirmEnabled && m.recentLowBg >= V6.FC_MIN_RECENT_LOW;
  const fastPath = fcEnabled && !m.asleep && !m.exercising
    && m.delta >= V6.FC_DELTA && m.deltaAccl >= V6.FC_ACCL && score >= V6.FC_SCORE;
  // confirmDoseAdequate: 2026-07-02 dose-adequacy gate, computed by the caller (v6Decide).
  // Defaults true (fast path and legacy callers unaffected).
  const doseAdequate = m.confirmDoseAdequate !== false;

  switch (st.state) {
    case 'IDLE':
      if (fastPath) return { state:'CONFIRMED', age:0, maxScore:0, maxOffset:0, committed:true };
      if (score >= V6.ENTER_OBSERVING) return { state:'OBSERVING', age:0, maxScore:score, maxOffset:offset, committed:false, prevScore:score };
      return { state:'IDLE', age:st.age + 1, maxScore:0, maxOffset:0, committed:false };
    case 'OBSERVING': {
      const newMaxScore = Math.max(st.maxScore, score);
      const newMaxOffset = Math.max(st.maxOffset, offset);
      // 2026-07-03 sustained-score early-confirm (MealHypothesis.kt:237-239): the age gate opens one
      // cycle early when the CURRENT score is ≥ CONFIRM_SCORE and it was also ≥ CONFIRM_SCORE on the
      // previous cycle (scoreReadyStreak) — a sustained-ready score, not a transient peak.
      const scoreReadyStreak = st.prevScore != null && st.prevScore >= V6.CONFIRM_SCORE;
      const ageEligible = st.age >= V6.CONFIRM_MIN_AGE
        || (st.age >= V6.CONFIRM_MIN_AGE - 1 && score >= V6.CONFIRM_SCORE && scoreReadyStreak);
      const confirmEligible = ageEligible
        && newMaxScore >= V6.CONFIRM_SCORE
        && newMaxOffset >= V6.CONFIRM_OFFSET
        && doseAdequate
        && !st.committed;
      if (fastPath && !st.committed) return { state:'CONFIRMED', age:0, maxScore:0, maxOffset:0, committed:true };
      if (confirmEligible) return { state:'CONFIRMED', age:0, maxScore:0, maxOffset:0, committed:true };
      if (score < V6.FALLBACK_IDLE_SCORE && st.age >= V6.FALLBACK_IDLE_AGE)
        return { state:'IDLE', age:0, maxScore:0, maxOffset:0, committed:false };
      return { state:'OBSERVING', age:st.age + 1, maxScore:newMaxScore, maxOffset:newMaxOffset, committed:st.committed, prevScore:score };
    }
    case 'CONFIRMED':
      // CONFIRMED_TO_COMMITTED_AGE = 0 → true single-cycle commit (Fix 6)
      return { state:'COMMITTED', age:0, maxScore:0, maxOffset:0, committed:true };
    case 'COMMITTED': {
      // All three required: delta_accl < −5, delta strictly declining over 2 cycles, and delta
      // below 3, so a rise that only slows stays COMMITTED.
      const backOff = m.deltaAccl < V6.RECOVER_DECEL && m.deltaDeclining
        && m.delta < V6.RECOVER_ENTRY_MAX_DELTA;
      if (backOff) return { state:'RECOVERING', age:0, maxScore:0, maxOffset:0, committed:true };
      return { state:'COMMITTED', age:st.age + 1, maxScore:0, maxOffset:0, committed:true };
    }
    case 'RECOVERING': {
      // Re-engages on acceleration, or on a fast rise (delta > 8) without acceleration.
      const reEngage = st.age >= V6.RECOVER_REENGAGE_MIN_AGE
        && offset > V6.RECOVER_REENGAGE_OFFSET
        && ((m.deltaAccl > V6.RECOVER_REENGAGE_ACCL && m.delta > V6.RECOVER_REENGAGE_DELTA)
          || m.delta > V6.RECOVER_REENGAGE_RISE_DELTA);
      if (reEngage) return { state:'COMMITTED', age:0, maxScore:0, maxOffset:0, committed:true };
      if (m.delta < 0 || score < V6.RECOVER_IDLE_SCORE)
        return { state:'IDLE', age:0, maxScore:0, maxOffset:0, committed:false };
      return { state:'RECOVERING', age:st.age + 1, maxScore:0, maxOffset:0, committed:true };
    }
  }
  return { ...st };
}

// Phase 1.c — aggression budget (AggressionBudget.kt)
function v6MlHypoScale(mlHypoRisk, hypoCautionKnob) {
  if (mlHypoRisk == null || mlHypoRisk <= V6.ML_HYPO_THRESHOLD) return 1.0;
  const span = 1.0 - V6.ML_HYPO_THRESHOLD;          // 0.70
  const knob = Math.max(1.0, hypoCautionKnob);      // [1,2]
  const reduction = Math.min(1.0, Math.max(0.0, (mlHypoRisk - V6.ML_HYPO_THRESHOLD) / span * knob));
  const floor = V6.ML_HYPO_FLOOR / knob;            // 0.50 @1.0 → 0.25 @2.0
  return Math.max(floor, 1.0 - reduction);
}
function v6Budget(baseInsulinReq, mlHypoRisk, inPostEx, knobs) {
  const mlScale  = v6MlHypoScale(mlHypoRisk, knobs.hypoCaution);
  const postEx   = inPostEx ? V6.POST_EX_SCALE : 1.0;
  const sens     = Math.max(0.8, Math.min(1.2, knobs.sensitivity));
  const modified = baseInsulinReq * mlScale * postEx * sens;
  // The floor is divided by Hypo Caution (AggressionBudget.kt floorBudget).
  const floorFrac = V6.BUDGET_FLOOR / Math.max(1.0, knobs.hypoCaution);
  return { budget: Math.max(floorFrac * baseInsulinReq, modified), mlScale, postEx, sens, floorFrac };
}

// Phase 2 — action multiplier (aggression knob scales only CONFIRMED)
function v6ActionMult(state, aggKnob) {
  const base = V6.ACTION[state];
  return state === 'CONFIRMED' ? base * aggKnob : base;
}

// Phase 2.5 — velocity-scaled dose factor
function v6VelocityFactor(cumRise30) {
  if (cumRise30 >= V6.VEL_RISE_HI) return 1.0;
  if (cumRise30 <= V6.VEL_RISE_LO) return V6.VEL_FLOOR;
  const frac = (cumRise30 - V6.VEL_RISE_LO) / (V6.VEL_RISE_HI - V6.VEL_RISE_LO);
  return V6.VEL_FLOOR + (1.0 - V6.VEL_FLOOR) * frac;
}
// State-specific dose caps. Runtime caps come from the user prefs / sliders
// (confirmedCapU default 2.5, committedCapU default 0.5) — NOT the Kotlin constant defaults.
// RECOVERING is held to the committed cap as well.
function v6StateCap(state, dose, confirmedCapU, committedCapU) {
  if (state === 'CONFIRMED') return Math.min(dose, confirmedCapU);
  if (state === 'COMMITTED' || state === 'RECOVERING') return Math.min(dose, committedCapU);
  return dose;
}

// Phase 3 — ordered safety gates (SafetyGates.kt applyPhase3, order load-bearing).
// NOTE: sleep is NOT a Phase-3 gate — it's handled at the override site (v6Override), where the
// result falls back to V1's base SMB, not 0.
function v6Gates(dose, m) {
  const gates = [];
  // ── HARD gates (short-circuit to 0) ──
  if (!m.microBolusAllowed)
    return { dose: 0, hard: 'enable_smb_pre_checks (SMBs not allowed)', gates };
  const lgs = m.lgsThreshold != null ? m.lgsThreshold : V6.DEFAULT_LGS_THRESHOLD;
  if (m.minGuardBg < lgs)
    return { dose: 0, hard: `minGuardBG ${Math.round(m.minGuardBg)} < lgsThreshold ${Math.round(lgs)}`, gates };
  if (m.maxDelta > V6.MAX_DELTA_RATIO * m.bg)
    return { dose: 0, hard: `maxDelta ${m.maxDelta.toFixed(1)} > 0.30×BG ${(V6.MAX_DELTA_RATIO * m.bg).toFixed(1)}`, gates };
  // ── IOB headroom clamp: dose = min(dose, maxIob − iob) (SafetyGates.kt:125-131) ──
  let d = dose;
  const headroom = Math.max(0, m.maxIob - m.iob);
  let maxIobClamped = false;
  if (d > headroom) {
    d = headroom; maxIobClamped = true;
    gates.push(`maxIOB headroom clamp → ${headroom.toFixed(2)}U`);
  }
  // ── SOFT gates (ordered, multiplicative) — iobHeadroomBrake FIRST ──
  const frac = m.maxIob > 0 ? m.iob / m.maxIob : 0;
  const iobBrake = frac < V6.IOB_T0 ? 1.0 : frac < V6.IOB_T1 ? V6.IOB_S1 : frac < V6.IOB_T2 ? V6.IOB_S2 : V6.IOB_S3;
  if (iobBrake < 1.0) { gates.push(`IOB-headroom brake ×${iobBrake.toFixed(2)}`); d *= iobBrake; }
  // postActionRiskCheck runs here in Kotlin (wired live via riskAtProjectedIob, OpenAPSBoostV5Plugin
  // :407-412) but with the v12 risk model it effectively never fires — the projected-risk delta
  // never exceeds the +0.15 trigger at SMB-scale IOB changes — so the simulator omits it.
  // deceleration brake (V1-anchored ease-off)
  let decel = 1.0;
  if (!(m.delta > V6.DECEL_VEL_FALLBACK || m.deltaAccl >= 0)) {
    const a = Math.max(V6.DECEL_FULL, m.deltaAccl);
    decel = V6.DECEL_FLOOR + (a - V6.DECEL_FULL) / (0 - V6.DECEL_FULL) * (1 - V6.DECEL_FLOOR);
    decel = Math.max(V6.DECEL_FLOOR, Math.min(1.0, decel));
    gates.push(`decel-brake ×${decel.toFixed(2)}`); d *= decel;
  }
  // sensor-quality
  if (m.flatBGs) { gates.push('sensor-quality ×0.70'); d *= 0.7; }
  // ── FINAL clamp: pump rounding → spike cap → floor ──
  d = Math.floor(d / 0.05 + 1e-9) * 0.05;
  const spikeCap = V6.SPIKE_CAP_MULT * m.baseInsulinReq;
  let spikeCapped = false;
  if (d > spikeCap) { d = spikeCap; spikeCapped = true; gates.push(`spike-cap ${spikeCap.toFixed(2)}U`); }
  d = Math.max(0, d);
  return { dose: d, hard: null, gates, iobBrake, decel, spikeCapped, maxIobClamped };
}

// Top-level V6 decision. baseInsulinReq = V1's insulinReq (same starting point as the tiers).
// prevState = MealHypothesisState; returns the new state so the projection can chain cycles.
// knobs = { aggression, hypoCaution, sensitivity, confirmedCap, committedCap }.
// Mirrors DetermineBasalBoostV5.decide(): budget is hoisted BEFORE the state step so the
// OBSERVING→CONFIRMED dose-adequacy gate can size the prospective (velocity-scaled) commit-shot.
function v6Decide(baseInsulinReq, m, prevState, knobs) {
  const confirmedCap = knobs.confirmedCap != null ? knobs.confirmedCap : V6.DEFAULT_CAP_CONFIRMED;
  const committedCap = knobs.committedCap != null ? knobs.committedCap : V6.DEFAULT_CAP_COMMITTED;
  const scoreRes = v6MealScore(m);
  const score = scoreRes.score;
  const bud = v6Budget(baseInsulinReq, m.mlHypoRisk, m.inPostEx, knobs);
  const velFactor = v6VelocityFactor(m.cumRise30);
  // 2026-07-02 confirm dose-adequacy gate: the DELIVERED shot (incl. velocity scaling) must beat
  // min(committedCapU, 0.8 × confirmedCapU) or the per-session confirm token isn't spent.
  const prospectiveShot = bud.budget * v6ActionMult('CONFIRMED', knobs.aggression) * velFactor;
  const confirmFloor = Math.min(Math.min(committedCap, V6.CONFIRM_FLOOR_COMMITTED_TERM_MAX), V6.CONFIRM_FLOOR_FRAC_OF_CONFIRMED_CAP * confirmedCap);
  const confirmDoseAdequate = prospectiveShot > confirmFloor;
  const deltaDeclining = m.deltaDeclining != null ? m.deltaDeclining : v6DeltaDeclining(m.deltaHistory);
  const stepIn = { ...m, score, confirmDoseAdequate, deltaDeclining };
  const newState = v6MealStep(prevState, stepIn);
  const st = newState.state;
  const actionMult = v6ActionMult(st, knobs.aggression);
  const rawDose = bud.budget * actionMult;
  const velScaled = rawDose * velFactor;
  const capped = v6StateCap(st, velScaled, confirmedCap, committedCap);
  const stateCapped = capped < velScaled - 1e-9;
  const gated = v6Gates(capped, m);
  // ===== Early primer (DetermineBasalBoostV5.primerSizing) =====
  // Computed once the state is known and applied after the dose is finalised. It fires once per meal
  // session: primerAppliedU is carried in the state, cleared when the new state is IDLE
  // (DetermineBasalBoostV5.kt:416-418, 572-578, 694). The simulator's manual toggle
  // (primerAlreadyApplied) still forces it closed. primerCapU is a ceiling, scaled down by rise, BG,
  // IOB headroom and the ML hypo damper. The netting of primer insulin off a later commit-shot is
  // not modelled.
  const primerCap = knobs.primerCapU || 0;
  const alreadyPrimedU = prevState.primerAppliedU || 0;
  let primerBolusU = 0, primerReason = null;
  if (primerCap <= 0) {
    primerReason = 'off (cap 0)';
  } else if (st !== 'OBSERVING') {
    primerReason = `state ${st} (primer fires in OBSERVING only)`;
  } else if (m.primerAlreadyApplied || alreadyPrimedU > 0) {
    primerReason = 'already primed this session';
  } else if (newState.committed) {
    primerReason = 'a meal was already committed this session';
  } else if (!(m.delta >= V6.PRIMER_DELTA_MIN)) {
    primerReason = `delta ${m.delta.toFixed(1)} below ${V6.PRIMER_DELTA_MIN}`;
  } else if (!(m.shortAvgDelta >= V6.PRIMER_RISE_SHORT_AVG_MIN)) {
    primerReason = `short avg delta ${m.shortAvgDelta.toFixed(1)} below ${V6.PRIMER_RISE_SHORT_AVG_MIN}`;
  // 6.4.3: no primer on a rise that is slowing, so the last change has to be at least the short
  // average (DetermineBasalBoostV5.kt:702). It can still open on a later cycle of the same rise.
  } else if (!(m.delta >= m.shortAvgDelta)) {
    primerReason = `rise slowing: delta ${m.delta.toFixed(1)} below short avg ${m.shortAvgDelta.toFixed(1)}`;
  } else if (m.recentLowBg < V6.PRIMER_MIN_RECENT_LOW_MGDL) {
    primerReason = `recent low ${Math.round(m.recentLowBg)} < ${V6.PRIMER_MIN_RECENT_LOW_MGDL}`;
  } else if (m.asleep) {
    primerReason = 'asleep';
  } else if (m.exercising) {
    primerReason = 'exercising';
  } else if (m.recentLowBg < 75) {
    primerReason = 'post-rescue window';
  } else if (gated.hard) {
    primerReason = 'a hard gate fired';
  } else {
    const fRise = clamp01((m.delta - V6.PRIMER_DELTA_RAMP_LO) / (V6.PRIMER_DELTA_FULL - V6.PRIMER_DELTA_RAMP_LO));
    const fBg = clamp01((m.bg - V6.PRIMER_BG_LO) / V6.PRIMER_BG_LO_SPAN) * clamp01((V6.PRIMER_BG_CEIL - m.bg) / V6.PRIMER_BG_FADE);
    const fIob = m.maxIob > 0 ? clamp01(1 - m.iob / m.maxIob) : 0;
    const fMl = clamp01(bud.mlScale);
    const target = primerCap * fRise * fBg * fIob * fMl;
    let amt = Math.min(target, Math.max(0, m.maxIob - m.iob));
    if (m.roundSmbTo > 0) amt = Math.floor(amt / m.roundSmbTo + 1e-9) * m.roundSmbTo;
    amt = Math.min(amt, target);
    const why = `ceiling ${primerCap.toFixed(2)}U × rise ${fRise.toFixed(2)} × BG ${fBg.toFixed(2)} × IOB ${fIob.toFixed(2)} × ML ${fMl.toFixed(2)}`;
    if (amt > 0) { primerBolusU = amt; primerReason = why; }
    else primerReason = `sized to 0 (${why})`;
  }
  const doseWithPrimer = Math.min(gated.dose + primerBolusU, Math.max(0, m.maxIob - m.iob));
  // Carry the session's primer into the state the caller feeds back: cleared on IDLE, replaced by
  // this cycle's primer when one fires (DetermineBasalBoostV5.kt:572-578).
  newState.primerAppliedU = st === 'IDLE' ? 0 : alreadyPrimedU;
  if (primerBolusU > 0) newState.primerAppliedU = primerBolusU;
  // The ML-null count rides along unchanged unless the caller recomputed it (step does).
  newState.mlNullStreak = m.mlNullStreak != null ? m.mlNullStreak : (prevState.mlNullStreak || 0);
  newState.mlNullLastMs = m.mlNullLastMs != null ? m.mlNullLastMs : (prevState.mlNullLastMs || 0);
  return {
    primerBolusU, primerReason, doseBeforePrimer: gated.dose,
    state: st, prevState: prevState.state, score, scoreTerms: scoreRes.terms, renorm: scoreRes.renorm,
    budget: bud.budget, floorFrac: bud.floorFrac, mlScale: bud.mlScale, postEx: bud.postEx, sens: bud.sens,
    actionMult, rawDose, velFactor, velScaled, capped, stateCapped, confirmedCap, committedCap,
    prospectiveShot, confirmFloor, confirmDoseAdequate,
    finalDose: doseWithPrimer, hard: gated.hard, gates: gated.gates,
    spikeCapped: gated.spikeCapped, maxIobClamped: gated.maxIobClamped,
    eventualBgOffset: m.eventualBgOffset, newStateObj: newState,
  };
}

// The state a run starts from. primerAppliedU, the ML-null count and the time that count last
// ticked are carried between cycles, as the Kotlin keeps them in its persisted V5 state.
function v6FreshState() {
  return { state: 'IDLE', age: 0, maxScore: 0, maxOffset: 0, committed: false,
           primerAppliedU: 0, mlNullStreak: 0, mlNullLastMs: 0 };
}

// The ML-null count for this cycle (DetermineBasalBoostV5.kt:315-327). A null model raises the count
// once per tick of AGE_TICK_MS (4 minutes); a cycle with no time of its own counts as one tick. Any
// cycle where the model answers clears it.
function v6MlNullStreak(prevState, mlNull, nowMs) {
  const last = prevState.mlNullLastMs || 0;
  if (!mlNull) return { streak: 0, lastMs: last };
  const ticked = !(nowMs > 0) || last <= 0 || (nowMs - last) >= V6.AGE_TICK_MS;
  return ticked
    ? { streak: (prevState.mlNullStreak || 0) + 1, lastMs: nowMs > 0 ? nowMs : last }
    : { streak: prevState.mlNullStreak || 0, lastMs: last };
}

// ── Override site (OpenAPSBoostPlugin.runEngine) ────────────────────────────
// The shipped V6 is an SMB OVERRIDE on top of V1: V1 computes its own SMB first (v1WouldDose)
// and V6 replaces it only when allowed. Consequences modelled here:
//  • asleep / boost-inactive → the override is SKIPPED and V1's base SMB is delivered (NOT 0 U);
//  • rolling-60-min cumulative SMB cap reached → 0 U this cycle (cap 0 = disabled);
//  • non-meal-state cap (2026-07-02): unless state is CONFIRMED or COMMITTED, the V6 dose is
//    clamped to V1's would-dose — V6 may only OUT-dose V1 when it holds a meal hypothesis;
//  • post-rescue meal-state cap (2026-07-04): inside the post-rescue window the meal-state
//    exemption is suppressed — CONFIRMED/COMMITTED are ALSO clamped to V1's would-dose, which
//    V1's aligned tier guard (same 75 mg/dL threshold) has already hypo-restrained. NOTE: the
//    app computes the window from a 45-min rolling BG minimum (recentLowBG45Min); the sim only
//    has the 60-min "Lowest BG" slider, so we model it as recentLowBg < 75. That approximates in the
//    conservative direction (a low 45-60 min ago keeps the sim's cap on slightly longer).
function v6Override(v6dec, v1WouldDose, opts) {
  opts = opts || {};
  // The cap comes first: in the app it stops the base dose as well, asleep or with the gate closed.
  if (opts.cumSmbCap > 0 && (opts.recentSmbVolume60Min || 0) >= opts.cumSmbCap) {
    return { dose: 0, mode: 'cum-cap', overridden: true, nonMealCapped: false, postRescueCapped: false,
             note: `V6 suppressed, cumulative 60-min SMB cap reached (${(opts.recentSmbVolume60Min || 0).toFixed(2)}U ≥ ${opts.cumSmbCap.toFixed(2)}U)` };
  }
  if (opts.asleep) {
    return { dose: v1WouldDose, mode: 'sleep', overridden: false, nonMealCapped: false, postRescueCapped: false,
             note: `V6 override suppressed (sleep/night engaged). Base tier dose ${v1WouldDose.toFixed(2)}U delivered` };
  }
  if (opts.boostInactive) {
    return { dose: v1WouldDose, mode: 'boost-inactive', overridden: false, nonMealCapped: false, postRescueCapped: false,
             note: `V6 override skipped (Boost inactive). Base tier dose ${v1WouldDose.toFixed(2)}U retained` };
  }
  const inMealState = v6dec.state === 'CONFIRMED' || v6dec.state === 'COMMITTED';
  const inPostRescueWindow = opts.recentLowBg != null && opts.recentLowBg < 75;
  // A bolus primer is exempt from the non-meal cap; only the dose it was added to is held to the base
  // (OpenAPSBoostPlugin inMealState with primerBolusU > 0, DetermineBasalBoostV5.primerNonMealBound).
  // The primer never fires in the post-rescue window, so base + primer is the bound there as well.
  const primerU = v6dec.primerBolusU || 0;
  let dose = (inMealState && !inPostRescueWindow) ? v6dec.finalDose : Math.min(v6dec.finalDose, v1WouldDose + primerU);
  const capped = dose < v6dec.finalDose - 1e-9;
  const postRescueCapped = capped && inMealState;
  const nonMealCapped = capped && !inMealState;
  // Composed rebound guard (late July 2026, DetermineBasalBoost): inside the post-rescue window the
  // fallback-tier SMB is scaled DOWN by BG — ~30% below 120 mg/dL, ramping back to full by 170 — to
  // close the confirm-crash (a modest rebound after a low being over-treated, then crashing again).
  // It only ever removes insulin. Applied after the cap, so it composes with the restraint above.
  let reboundScale = 1.0;
  if (inPostRescueWindow && opts.bg != null && opts.bg < 170 && dose > 0) {
    reboundScale = opts.bg < 120 ? 0.30 : 0.30 + 0.70 * (opts.bg - 120) / 50;
    dose = Math.floor(dose * reboundScale / 0.05 + 1e-9) * 0.05;
  }
  const reboundScaled = reboundScale < 1.0 - 1e-9;
  return { dose, mode: 'override', overridden: true, inMealState, inPostRescueWindow, nonMealCapped, postRescueCapped, reboundScaled, reboundScale,
           note: reboundScaled ? `post-rescue rebound guard: SMB scaled ×${reboundScale.toFixed(2)} (BG ${opts.bg.toFixed(0)}, recent low ${opts.recentLowBg.toFixed(0)}) → ${dose.toFixed(2)}U`
               : postRescueCapped ? `post-rescue capped from ${v6dec.finalDose.toFixed(2)}U to the base tier dose ${v1WouldDose.toFixed(2)}U (recent low ${opts.recentLowBg.toFixed(0)})`
               : nonMealCapped   ? `non-meal-capped from ${v6dec.finalDose.toFixed(2)}U to the base tier dose ${v1WouldDose.toFixed(2)}U (state ${v6dec.state})` : null };
}

// Build the per-cycle V6 measurement bundle from sim inputs + a calcAll result.
function v6Measurement(inp, r, opts) {
  opts = opts || {};
  const bg          = opts.bg          != null ? opts.bg          : inp.bg;
  const eventualBG  = opts.eventualBG  != null ? opts.eventualBG  : r.eventualBG;
  const delta       = opts.delta       != null ? opts.delta       : inp.delta;
  const shortAvg    = opts.shortAvgDelta != null ? opts.shortAvgDelta : inp.shortAvgDelta;
  // cumRise30 derived from shortAvgDelta × 6 (OpenAPSBoostV5Plugin.kt:356), clamped ≥ 0
  const cumRise30   = opts.cumRise30   != null ? opts.cumRise30   : Math.max(0, shortAvg * 6);
  const baseInsReq  = opts.baseInsulinReq != null ? opts.baseInsulinReq : r.insulinReqV1;
  return {
    bg,
    delta,
    shortAvgDelta: shortAvg,
    deltaAccl: opts.deltaAccl != null ? opts.deltaAccl : r.delta_accl,
    // maxDelta from the plugin: max(|delta|, shortAvg, longAvg) (SafetyGates.kt v5MaxDelta)
    maxDelta: opts.maxDelta != null ? opts.maxDelta
      : Math.max(Math.abs(delta), shortAvg, inp.longAvgDelta),
    roundSmbTo: 0.05,   // pump bolus step, as the gates' rounding assumes
    // signed eventualBg − targetBg (MealHypothesis peak-tracks the raw offset)
    eventualBgOffset: opts.eventualBgOffset != null ? opts.eventualBgOffset : (eventualBG - inp.target),
    cumRise30,
    // 3-point delta history [longAvg, shortAvg, delta] for deltaDeclining, as the plugin feeds it
    deltaHistory: opts.deltaHistory != null ? opts.deltaHistory : [inp.longAvgDelta, shortAvg, delta],
    deltaDeclining: opts.deltaDeclining,
    mlMealLikely: inp.noMl ? null : inp.mlMealLikely,
    // The count is carried in the state when a page replays cycles (step passes it here). The
    // simulator has no history, so its two toggles stand in for a brief null and a long one.
    mlNullStreak: opts.mlNullStreak != null ? opts.mlNullStreak
      : (inp.noMl ? (inp.mlNull3 ? V6.ML_RENORM_AFTER_CYCLES : 1) : 0),
    mlNullLastMs: opts.mlNullLastMs,
    mlHypoRisk: inp.mlHypoRisk,
    recentLowBg: inp.recentLowBg,
    fastCarbConfirmEnabled: inp.fastCarbConfirm,
    primerAlreadyApplied: inp.primerUsed,
    hour: opts.hour != null ? opts.hour : new Date().getHours(),
    exercising: inp.activityState === 'active',
    inPostEx: inp.postExercise,
    asleep: inp.nightMode && inp.nightActive,
    microBolusAllowed: !r.boostDisabledScale,
    iob: opts.iob != null ? opts.iob : inp.iob,
    maxIob: inp.maxIob,   // represents min(boostMaxIob, aapsMaxIob) — OpenAPSBoostV5Plugin.kt:401
    minGuardBg: Math.min(bg, eventualBG),
    lgsThreshold: V6.DEFAULT_LGS_THRESHOLD,
    flatBGs: false,
    baseInsulinReq: baseInsReq,
  };
}
function v6Knobs(inp) {
  return {
    aggression: inp.v6Aggression, hypoCaution: inp.v6HypoCaution, sensitivity: inp.v6Sensitivity,
    confirmedCap: inp.confirmedCap, committedCap: inp.committedCap,
    primerCapU: inp.primerCapU,
  };
}

function fmt(v, dp=1) {
  if (v == null || Number.isNaN(v)) return '—';
  return v.toFixed(dp);
}

// Post-exercise recovery window: the Standard dose cap and the Standard dose scale are both multiplied by the
// SMB Reduction Factor while the window is open (OpenAPSBoostPlugin.kt:1809-1820). Returns a copy, so
// the settings the page shows stay as the user set them. Apply it once, before calcAll.
function applyPostExerciseRecovery(inp) {
  if (!inp.postExercise || inp.recoveryApplied) return inp;
  const k = V6.RECOVERY_SMB_SCALE;
  return Object.assign({}, inp, {
    bolusMax: inp.bolusMax * k, scale: inp.scale * k,
    bolusMaxSetting: inp.bolusMax, scaleSetting: inp.scale, recoveryApplied: true,
  });
}

// The same reduction, decided by this cycle rather than by the settings. A cycle that closes the
// window puts the user's own Standard dose cap and Standard dose scale back, so a page that pre-applied the
// reduction (the simulator does, to show the values in force) cannot carry it into a cycle where the
// window is shut, and nothing is reduced twice.
function recoveryAdjusted(inp) {
  if (!inp.postExercise && inp.recoveryApplied) {
    return Object.assign({}, inp, {
      bolusMax: inp.bolusMaxSetting != null ? inp.bolusMaxSetting : inp.bolusMax,
      scale: inp.scaleSetting != null ? inp.scaleSetting : inp.scale,
      recoveryApplied: false,
    });
  }
  return applyPostExerciseRecovery(inp);
}

function calcAll(inp) {
  const divisor = calcInsulinDivisor(inp.peak);

  // ── Profile % from activity state ─────────────────────────
  // 6.4.4: the inactivity raise adds insulin, so it is held back for the whole post-exercise
  // recovery window, whether or not Boost's own recovery target is still running
  // (OpenAPSBoostPlugin.kt inactivityRaiseGateOpen). The activity
  // raise and the reduced profile during exercise are not gated and still apply.
  const inactivityRaiseOpen = !inp.postExercise;
  let profilePct;
  switch (inp.activityState) {
    case 'active':   profilePct = inp.activityPct;   break;
    case 'inactive': profilePct = inactivityRaiseOpen ? inp.inactivityPct : 100; break;
    default:         profilePct = 100;               break;
  }
  const profileScale = profilePct / 100.0;
  // globalScale mirrors OpenAPSBoostPlugin.kt line 256: 100.0 / profilePercent
  const globalScale  = 100.0 / profilePct;
  const effectiveBasal = inp.basal * profileScale;

  // ── TDD & ISF at normal target ────────────────────────────
  const adjustedTdd = inp.tdd * inp.tddAdj;
  const scaledProfileIsf = inp.profIsf * profileScale;

  let sensNTV1;
  if (inp.useTdd && adjustedTdd > 0) {
    sensNTV1 = calcSensNormalTargetV1(adjustedTdd, inp.normTarget, divisor);
  } else {
    sensNTV1 = scaledProfileIsf;
  }

  // Apply globalScale (profile %) — mirrors plugin line 310: sensNormalTarget *= globalScale
  if (sensNTV1 != null) sensNTV1 *= globalScale;

  // ── TDD Sensitivity Adjustment ────────────────────────────
  // mirrors plugin lines 313-316: sensNormalTarget /= ratio  (ratio = 24H/7D)
  if (inp.adjustSens && inp.sensRatio > 0) {
    const ratio = Math.max(0.7, Math.min(1.3, inp.sensRatio));
    if (sensNTV1) sensNTV1 /= ratio;
  }

  // ── Temp target ISF adjustment ────────────────────────────
  // mirrors plugin lines 331-340
  const halfBasalTarget = 160; // SMBDefaults.half_basal_exercise_target
  let ttRatioApplied = 1.0;
  if (inp.tempTarget) {
    const tt = inp.tempTargetBg;
    const c  = halfBasalTarget - inp.normTarget;
    const doAdjust = (inp.highTtSens && tt > inp.normTarget) ||
                     (inp.lowTtSens  && tt < inp.normTarget);
    if (doAdjust && c !== 0) {
      const denom = c + tt - inp.normTarget;
      if (denom !== 0 && c * denom > 0) {
        ttRatioApplied = Math.max(0.7, Math.min(1.3, c / denom));
        if (sensNTV1) sensNTV1 /= ttRatioApplied;
      }
    }
  }

  // ── ISF at current BG ─────────────────────────────────────
  const bgCapped = capBg(inp.bg, inp.bgCap);
  const isfV1 = (sensNTV1 != null)
    ? calcIsfAtBg(inp.bg, sensNTV1, inp.normTarget, divisor, inp.velocity, inp.bgCap)
    : scaledProfileIsf;

  // ── SMB max bolus (Tier 8 / IOB-branch selection) ────────
  // mirrors DetermineBasalBoost.kt lines 1035-1041
  const smbMinToUse = (inp.iob > -0.2) ? inp.uamSmbMin : inp.smbMin;
  const maxBasalBolus = effectiveBasal * smbMinToUse / 60.0;  // used ONLY by Tier 8

  // ── insulinReq ────────────────────────────────────────────
  // The app sizes this from predicted glucose, (min(minPredBG, eventualBG) - target) / ISF, so insulin
  // on board is already counted. A page with no prediction has only the current glucose. A replay of
  // real history must give sizingBg, or every cycle above target gets a dose whatever the IOB.
  const insulinReqV1 = Math.max(0, ((inp.sizingBg != null ? inp.sizingBg : inp.bg) - inp.target) / isfV1);

  // ── Percent scaling divisors ──────────────────────────────
  // mirrors DetermineBasalBoost.kt lines 1049-1068
  const baseReqDivisor = 1.0 / inp.insulinReqPct;  // insulinReqPCT in Kotlin
  // scale_pct: always computed; falls back to baseReqDivisor if percent scale disabled
  const scale_pct = inp.percentScale
    ? 100.0 / (inp.percentScaleVal * profileScale)
    : baseReqDivisor;
  let scaledDivisor = baseReqDivisor;  // insulinDivisor in Kotlin
  if (inp.percentScale) {
    scaledDivisor = inp.bg < 108
      ? scale_pct
      : baseReqDivisor - ((Math.abs(inp.bg - 180) / 72) * (baseReqDivisor - scale_pct));
  }

  // ── Night mode suppression ────────────────────────────────
  const nightSuppressed = inp.nightMode && inp.nightActive &&
    (inp.bg < (inp.target + inp.nightOffset)) &&
    !(inp.nightModeCob && inp.cob > 0);

  // ── Derived dynamics (for tier decision tree) ─────────────
  // mirrors DetermineBasalBoost.kt — denominator floored at 2.0 to prevent near-zero amplification
  const delta_accl = Math.abs(inp.shortAvgDelta) > 0.001
    ? Math.round(100 * (inp.delta - inp.shortAvgDelta) / Math.max(Math.abs(inp.shortAvgDelta), 2.0) * 100) / 100
    : 0;
  const uamBoost1 = Math.abs(inp.shortAvgDelta) > 0.001 ? inp.delta / inp.shortAvgDelta : 0;
  const uamBoost2 = Math.abs(inp.longAvgDelta) > 0.001 ? Math.abs(inp.delta / inp.longAvgDelta) : 0;
  // Simplified eventualBG: 30-min trend projection using longAvgDelta (6 × 5-min intervals),
  // unless the caller has the real one.
  const eventualBG = inp.eventualBG != null ? inp.eventualBG : inp.bg + inp.longAvgDelta * 6;
  // Graduated fast-carb rebound detection (mirrors DetermineBasalBoost.kt:1342-1398)
  const lowTriggered = inp.recentLowBg < 100;                 // recentLowBG < 100 (60-min low)
  const reversalScore = (inp.longAvgDelta < 0 && inp.delta > 0)
    ? inp.delta * Math.abs(inp.longAvgDelta) : 0;
  const fastCarbConditions = (lowTriggered || reversalScore > 30)
    && inp.cob === 0 && delta_accl > 25;
  let fastCarbScale = 1.0;
  let fastCarbRebound = false;
  if (fastCarbConditions && inp.bg < 170) {
    // Overrides (Layer D + v4.4.3 Fix D): genuine-spike escapes release the damping
    const velocityOverride = inp.delta > 10;
    const eventualBgOverride = eventualBG > inp.target + 100 && inp.recentLowBg >= 75;
    if ((velocityOverride || eventualBgOverride) && inp.bg > inp.target + 20) {
      fastCarbScale = 1.0;
      fastCarbRebound = false;
    } else {
      fastCarbScale = inp.bg < 120 ? 0.3 : 0.3 + 0.7 * (inp.bg - 120) / 50;
      fastCarbRebound = true;
    }
  }
  // v4.4.4 Fix A v2: post-rescue tier block — blocks T3/T4/T5 while the 45-min rolling-min BG
  // is < 75 (DetermineBasalBoost.kt:1434-1437). The sim's single "lowest BG in last 60 min"
  // input stands in for the 45-min window.
  const inPostRescueWindow = inp.recentLowBg < 75;

  // boost_scale = profile.boost_scale × (profileSwitch/100)
  const boost_scale = inp.scale * profileScale;

  // ── Blocking conditions ───────────────────────────────────
  const ioBlock          = inp.iob > inp.maxIob;
  const boostDisabledScale = inp.scale >= 3.0;

  // ── 8-tier SMB decision tree ──────────────────────────────
  // Mirrors DetermineBasalBoost.kt lines 1133-1240
  // Caps: Tiers 1-7 → bolusMax (boost_max); Tier 8 → maxBasalBolus AND bolusMax
  const R = 20; // roundSMBTo = 1/bolus_increment (0.05 U)
  // The app's Boost gate (OpenAPSBoostPlugin.boostGateOpen): closed by the night window
  // (boostInactive) and by the night or sleep period. A closed gate leaves Tier 8 only.
  const boostActive = !boostDisabledScale && !inp.boostInactive && !(inp.nightMode && inp.nightActive);
  const boostMaxIOB = inp.maxIob;
  let tier = 'BLOCKED', microBolus = 0;

  if (!ioBlock && !boostDisabledScale && !nightSuppressed) {
    // Tier 1: Primary COB (< 25 min since carbs)
    if (boostActive && inp.cob > 0 && inp.lastCarbAge < 25) {
      tier = 'T1_COB_PRIMARY';
      microBolus = Math.floor(Math.min(insulinReqV1 / baseReqDivisor, insulinReqV1) * R) / R;
    }
    // Tier 2: Secondary COB (< 40 min, delta > 5)
    else if (boostActive && inp.cob > 0 && inp.lastCarbAge < 40 && inp.delta > 5) {
      tier = 'T2_COB_SECONDARY';
      const cobBoostMax = Math.max((inp.cob / inp.cr) / baseReqDivisor, inp.bolusMax);
      microBolus = Math.floor(Math.min(insulinReqV1 / baseReqDivisor, cobBoostMax) * R) / R;
    }
    // Tier 3: UAM Boost (strong acceleration) — blocked in the post-rescue window
    else if (!inPostRescueWindow && inp.delta >= 5 && inp.shortAvgDelta >= 3
        && uamBoost1 > 1.2 && uamBoost2 > 2
        && boostActive && inp.iob < boostMaxIOB && boost_scale < 3
        && eventualBG > inp.target && inp.bg > 80 && insulinReqV1 > 0) {
      tier = 'T3_UAM_BOOST';
      let boostInsReq = Math.min(boost_scale * effectiveBasal, inp.bolusMax);
      if (boostInsReq > boostMaxIOB - inp.iob) boostInsReq = boostMaxIOB - inp.iob;
      const t3div = delta_accl > 1 ? scaledDivisor : baseReqDivisor;
      if (boostInsReq < insulinReqV1 / t3div) {
        microBolus = Math.floor(Math.min(insulinReqV1 / t3div, inp.bolusMax) * R) / R;
      } else {
        microBolus = Math.floor(Math.min(boostInsReq, inp.bolusMax) * R) / R;
      }
      if (fastCarbRebound) microBolus = Math.floor(microBolus * fastCarbScale * R) / R;
    }
    // Tier 4: UAM High Boost (BG > 180, accelerating OR sustained velocity delta > 8)
    // — blocked in the post-rescue window (DetermineBasalBoost.kt:1505)
    else if (!inPostRescueWindow && (delta_accl > 5 || inp.delta > 8) && inp.bg > 180
        && boostActive && inp.iob < boostMaxIOB
        && boost_scale < 3 && eventualBG > inp.target && inp.bg > 80 && insulinReqV1 > 0) {
      tier = 'T4_UAM_HIGH_BOOST';
      let boostInsReq = Math.min(boost_scale * effectiveBasal, inp.bolusMax);
      if (boostInsReq > boostMaxIOB - inp.iob) boostInsReq = boostMaxIOB - inp.iob;
      if (boostInsReq < insulinReqV1 / baseReqDivisor) {
        boostInsReq = Math.min(boostInsReq + 0.5 * (insulinReqV1 / baseReqDivisor), insulinReqV1 / baseReqDivisor);
        microBolus = Math.floor(Math.min(boostInsReq / baseReqDivisor, inp.bolusMax) * R) / R;
      } else {
        microBolus = Math.floor(Math.min(boostInsReq, inp.bolusMax) * R) / R;
      }
    }
    // Tier 5: Percent Scale (BG 110-180, delta > 3, any acceleration)
    // — blocked in the post-rescue window (DetermineBasalBoost.kt:1526)
    else if (!inPostRescueWindow && inp.bg > 110 && inp.bg < 181 && inp.delta > 3
        && delta_accl > 0 && eventualBG > inp.target && inp.iob < boostMaxIOB && boostActive) {
      tier = 'T5_PERCENT_SCALE';
      let insReq = insulinReqV1;
      if (insReq > boostMaxIOB - inp.iob) insReq = boostMaxIOB - inp.iob;
      let div5 = scaledDivisor;
      if (insReq < 0) {
        div5 = baseReqDivisor - ((Math.abs(inp.bg - 180) / 72) * (baseReqDivisor - 2 * scale_pct));
        insReq = effectiveBasal;
      }
      microBolus = Math.floor(Math.min(insReq / div5, inp.bolusMax) * R) / R;
      if (fastCarbRebound) microBolus = Math.floor(microBolus * fastCarbScale * R) / R;
    }
    // Tier 6: Acceleration Bolus (delta_accl > 25, delta > 4, BG > 110)
    else if (delta_accl > 25 && inp.delta > 4 && inp.bg > 110
        && inp.iob < boostMaxIOB && boostActive && eventualBG > inp.target) {
      tier = 'T6_ACCELERATION';
      let boostInsReq = Math.min(boost_scale * effectiveBasal, inp.bolusMax);
      if (boostInsReq > boostMaxIOB - inp.iob) boostInsReq = boostMaxIOB - inp.iob;
      const div6 = baseReqDivisor - ((Math.abs(inp.bg - 180) / 72) * (baseReqDivisor - 2 * scale_pct));
      microBolus = Math.floor(Math.min(boostInsReq / div6, inp.bolusMax) * R) / R;
      if (fastCarbRebound) microBolus = Math.floor(microBolus * fastCarbScale * R) / R;
    }
    // Tier 7: Enhanced oref1 (mild rise, slight acceleration)
    else if (boostActive && inp.delta > 0 && delta_accl >= 0.5) {
      tier = 'T7_ENHANCED_OREF1';
      let insReq = insulinReqV1;
      if (insReq > boostMaxIOB - inp.iob) insReq = boostMaxIOB - inp.iob;
      microBolus = Math.floor(Math.min(insReq / baseReqDivisor, inp.bolusMax) * R) / R;
    }
    // Tier 8: Regular oref1 (fallback) — only tier that uses maxBasalBolus cap
    else {
      tier = 'T8_REGULAR_OREF1';
      microBolus = Math.floor(Math.min(insulinReqV1 / baseReqDivisor, maxBasalBolus) * R) / R;
    }

    // Spike override: when BG > 180, delta > 5, and insulinReq vastly exceeds
    // the basal-derived cap, raise the SMB ceiling to boost_max
    if (boostActive && inp.bg > 180 && inp.delta > 5 && insulinReqV1 > 3 * maxBasalBolus
        && microBolus >= maxBasalBolus - 0.05 && inp.iob < boostMaxIOB) {
      const spikeOverrideCap = Math.min(inp.bolusMax, boostMaxIOB - inp.iob);
      const overrideBolus = Math.floor(Math.min(insulinReqV1 / baseReqDivisor, spikeOverrideCap) * R) / R;
      if (overrideBolus > microBolus) microBolus = overrideBolus;
    }
  }

  const rawMicroBolus = microBolus; // kept for compatibility with existing UI code
  // For percent-scale comparison panel: before/after using bolusMax cap only
  const rawMicroBolusUnscaled = Math.max(0, Math.min(insulinReqV1 / baseReqDivisor, inp.bolusMax));

  const aggScore = computeAggScore(inp, isfV1, inp.profIsf, profilePct, nightSuppressed);

  return {
    divisor, adjustedTdd, profilePct, effectiveBasal, globalScale,
    scaledProfileIsf, sensNTV1,
    isfV1, bgCapped,
    smbMinToUse, maxBasalBolus,
    insulinReqV1, scaledDivisor, baseReqDivisor, scale_pct, rawMicroBolus, rawMicroBolusUnscaled, microBolus,
    ioBlock, boostDisabledScale, boostActive, nightSuppressed,
    ttRatioApplied,
    delta_accl, uamBoost1, uamBoost2, eventualBG, fastCarbRebound, fastCarbScale, inPostRescueWindow, tier,
    boost_scale,
    aggScore,
  };
}

function computeAggScore(inp, isfV1, profIsf, profilePct, nightSuppressed) {
  let score = 0.5;
  const isfRatio = profIsf / Math.max(isfV1, 1);
  score += (isfRatio - 1) * 0.15;
  score += (inp.scale - 1.0) * 0.12;
  score += (inp.insulinReqPct - 0.5) * 0.2;
  const iobHead = inp.maxIob > 0 ? (inp.maxIob - inp.iob) / inp.maxIob : 0;
  score += (iobHead - 0.5) * 0.1;
  score += (inp.bolusMax - 2.5) / 15.0 * 0.1;
  score += (inp.uamSmbMin - 30) / 90.0 * 0.08;
  score += (inp.velocity - 0.5) * 0.05;
  score += (profilePct - 100) / 100 * 0.1;
  if (nightSuppressed) score -= 0.15;
  return Math.max(0.02, Math.min(0.98, score));
}

// ════════════════════════════════════════════════════════════
// Replay API
// ════════════════════════════════════════════════════════════
// freshState() gives the state a run starts from, and step() takes one 5-minute cycle:
//
//   let state = BoostEngine.freshState();
//   for (const cycle of history) {
//     const out = BoostEngine.step(state, cycle, settings);
//     state = out.state;                 // feed back into the next cycle
//     record(out.decision.dose);
//   }
//
// settings holds what the user has set and changes rarely. step applies the post-exercise recovery
// reduction itself, per cycle, so pass the Standard dose cap and the Standard dose scale as the user set them.
// Fields, all mg/dL where they are glucose:
//   tdd (U), tddAdj (1.0 = 100%), useTdd, profIsf (mg/dL per U), basal (U/hr), peak (min),
//   normTarget, bgCap, velocity (0-1), adjustSens, sensRatio,
//   scale, maxIob (U), bolusMax (U), insulinReqPct (0-1), smbMin (min), uamSmbMin (min),
//   percentScale (always true in 6.4.5), percentScaleVal (200),
//   activityState ('normal' | 'active' | 'inactive'), activityPct, inactivityPct, postExercise,
//   nightMode, nightActive, nightOffset, nightModeCob, cr (g/U), cumSmbCap (U),
//   tempTarget, tempTargetBg, highTtSens, lowTtSens,
//   v6Aggression, v6HypoCaution, v6Sensitivity, confirmedCap (U), committedCap (U),
//   primerCapU (U), fastCarbConfirm, noMl, mlNull3.
//
// cycle holds this cycle's readings. Anything named in settings may also be given here, and the
// cycle value wins, so a replay can move the target, the activity state or the temp target as the
// history did. Fields:
//   bg, delta, shortAvgDelta, longAvgDelta (all mg/dL, deltas per 5 min), target,
//   iob (U), cob (g), lastCarbAge (min), recentLowBg (mg/dL, lowest of the last 60 min),
//   mlMealLikely (0-1, or null when the model did not answer), mlHypoRisk (0-1),
//   hour (0-23, required: the meal time-of-day term reads it, and a replay must not read the clock),
//   nowMs (optional, epoch ms: with it the ML-null count ticks every 4 minutes as the app does,
//     without it every cycle counts as one tick),
//   postExercise (the recovery window was open on this cycle),
//   recentSmbVolume60Min (U given in the last 60 min, what the cumulative cap counts),
//   boostInactive (Boost's gate was closed this cycle, as in the night window: only the base
//     oref dose, Tier 8, is given).
// Optional, for a page that has already done the work:
//   calc (a calcAll result to reuse), baseInsulinReq (U), baseDose (U, the tier SMB),
//   eventualBG, deltaAccl (%), cumRise30 (mg/dL over 30 min), deltaHistory, maxDelta,
//   sizingBg (mg/dL, the predicted glucose the base dose is sized against: the lower of minPredBG
//     and eventualBG in the app. Without it the current glucose is used, which ignores IOB).
// There is no "minutes since the last SMB": the engine holds the rolling 60-minute volume instead,
// which is what the cumulative cap in 6.4.5 enforces, so give recentSmbVolume60Min.
//
// The state carries what runs across cycles: the meal state and its hysteresis, the primer already
// given this session, and the ML-null count. Feed back the state step returns and nothing else.
// primerUsed in settings or in a cycle still forces the primer closed, which is what the
// simulator's manual toggle does.
//
// The decision reports:
//   baseDose (U)      what the Boost tiers sized, the cap outside a meal state
//   tier              which tier sized it
//   state / prevState the V6 meal state after and before this cycle
//   v6Dose (U)        what V6 asked for
//   dose (U)          what 6.4.5 delivers this cycle
//   limit             the rule that bound the dose, or null
//   score, budget (U), primerBolusU (U), gates, hardGate, mode
function freshState() { return v6FreshState(); }

function step(state, cycle, settings) {
  cycle = cycle || {};
  if (cycle.hour == null) {
    throw new Error('BoostEngine.step: cycle.hour is required (0-23). The meal score reads the hour, '
      + 'and a replay must take it from the cycle rather than from the clock.');
  }
  // The recovery window is decided per cycle, so the reduction is applied to the merged inputs here
  // rather than to the settings (OpenAPSBoostPlugin.kt:1809-1820).
  const inp = recoveryAdjusted(Object.assign({}, settings, cycle));
  const r = cycle.calc || calcAll(inp);
  const mlNull = (inp.noMl ? null : inp.mlMealLikely) == null;
  const nullRun = v6MlNullStreak(state, mlNull, cycle.nowMs != null ? cycle.nowMs : 0);
  const m = v6Measurement(inp, r, Object.assign({}, cycle,
    { mlNullStreak: nullRun.streak, mlNullLastMs: nullRun.lastMs }));
  const baseInsulinReq = cycle.baseInsulinReq != null ? cycle.baseInsulinReq : r.insulinReqV1;
  const dec = v6Decide(baseInsulinReq, m, state, v6Knobs(inp));
  const baseDose = cycle.baseDose != null ? cycle.baseDose
    : (r.tier === 'BLOCKED' ? 0 : r.microBolus);
  const ov = v6Override(dec, baseDose, {
    asleep: m.asleep, boostInactive: cycle.boostInactive === true,
    cumSmbCap: inp.cumSmbCap, recentSmbVolume60Min: cycle.recentSmbVolume60Min || 0,
    recentLowBg: inp.recentLowBg, bg: m.bg,
  });
  const limit = dec.hard ? dec.hard
    : ov.mode === 'sleep' ? 'asleep, so the base tier dose is given'
    : ov.mode === 'boost-inactive' ? 'Boost off, so the base tier dose is kept'
    : ov.mode === 'cum-cap' ? 'cumulative 60-minute SMB cap'
    : ov.reboundScaled ? 'post-rescue rebound guard'
    : ov.postRescueCapped ? 'post-rescue window, held to the base tier dose'
    : ov.nonMealCapped ? 'not a meal state, so held to the base tier dose'
    : dec.stateCapped ? (dec.state === 'CONFIRMED' ? 'Meal dose cap, confirmed' : 'Meal dose cap, committed')
    : dec.spikeCapped ? 'spike cap'
    : dec.maxIobClamped ? 'max IOB headroom'
    : null;
  return {
    state: dec.newStateObj,
    decision: {
      baseDose, tier: r.tier, state: dec.state, prevState: dec.prevState,
      v6Dose: dec.finalDose, dose: ov.dose, limit,
      score: dec.score, budget: dec.budget, primerBolusU: dec.primerBolusU,
      gates: dec.gates, hardGate: dec.hard, mode: ov.mode,
    },
    v6: dec, override: ov, calc: r, measurement: m,
  };
}

// Aggregate engine surface. Nothing in this file touches the DOM; the node test harnesses load it
// directly and assert against BoostEngine.
const BoostEngine = {
  calcInsulinDivisor, capBg,
  calcSensNormalTargetV1, calcIsfAtBg,
  V6, clamp01, clipNorm,
  v6MealScore, v6MealTimeOfDay, v6DeltaDeclining, v6MealStep, v6MlHypoScale, v6Budget,
  v6ActionMult, v6VelocityFactor, v6StateCap, v6Gates, v6Decide, v6FreshState, v6Override,
  v6Measurement, v6Knobs,
  fmt, calcAll, computeAggScore, applyPostExerciseRecovery, recoveryAdjusted, v6MlNullStreak,
  freshState, step,
};
if (typeof module !== 'undefined' && module.exports) module.exports = BoostEngine;
if (typeof window !== 'undefined') window.BoostEngine = BoostEngine;
