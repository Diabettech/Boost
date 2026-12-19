# Simulator checks

Checks for `boost_simulator.html` and the engine it loads, `boost_engine.js`: the mg/dL and mmol/L
toggle, the Boost 6.4.x dosing rules, the replay API, and movement against the previous commit.

```
cd tools/simulator-tests
npm install
npm test
```

## What is being checked

The simulator holds every value internally in mg/dL and converts only for display, so the setting
cannot change a result. That claim is checked directly: `calcAll` is run over one fixed set of
inputs under both settings and the outputs must be identical.

Everything else follows from a range input showing a coarser grid in mmol than in mg/dL. A value
written in one unit and read back in the other lands on the nearest step the control offers, so the
checks bound that error at half a step and require it to settle rather than accumulate over repeated
switches.

## Why five harnesses

`units_test.js` runs in jsdom, which is quick and can call the page's own functions. It is not
sufficient on its own: jsdom does not implement the value sanitisation a range input performs, so it
keeps a value that is not on a step where a browser would snap it to the nearest one.

`chrome_check.js` repeats the invariants that depend on that inside headless Chrome. It is what
found the display grid sitting off-centre, offering 7.82 mmol/L where a reader expects 7.8, because
a converted bound is not a round number and the grid is counted from the minimum.

`rules_test.js` checks the Boost 6.4.x rules the simulator models, each on a hand-built input where
the rule decides the result, in the direction the Kotlin gives. The rules are the primer not opening
on a slowing rise (6.4.3), the inactivity raise being held back for the whole post-exercise recovery
window (6.4.4), the recovery window reducing the Standard dose cap and the Standard dose scale (6.4.0), and the
setting ranges 6.3.2 and 6.3.3 changed. Running it with `--show-what-breaks` prints, for each check,
what the page reads with the rule and what it read before it.

`engine_test.js` drives `BoostEngine.step` over a synthetic meal rise and compares it cycle by cycle
with the page's own composition of `v6Measurement`, `v6Decide` and `v6Override`, which is what its
projection runs through `step`. It also asserts the state path, that a non-meal state is held to the
base tier dose, that the primer fires once per meal session and is cleared on IDLE, that the ML-null
count carries and renormalises the score after three null cycles, and that `step` refuses a cycle
with no `hour`.

`regress.js` drives the working copy and `HEAD` over inputs where no 6.4.x rule applies, with the
SMB basal minutes written to the same value on both because their defaults changed on purpose. The
results must be identical in mg/dL, so any other movement shows.

`load.js` is shared: it reads the page and inlines the local `<script src>` files, since jsdom
cannot fetch them and the Chrome probe runs from a temporary directory.

Chrome is skipped with a warning if it is not installed. The others always run.

## What is deliberately not converted

The ISF derivation panel is shown in mg/dL whatever the setting, and says so. It transcribes the
algorithm's own arithmetic, and the constants in it — 1800, 2300, the insulin divisor — are mg/dL
quantities. Converting the operands would leave a sum on screen that no longer adds up.
