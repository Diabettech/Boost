# Boost in AAPS 4.0

Boost is an independently maintained variant of [AAPS](https://github.com/nightscout/AndroidAPS)
4.0.0 that adds the Boost APS plugin. It is not a release of, or supported by, the AAPS project.
You build it yourself and you are responsible for how you use it. AGPL-3.0, as AAPS.

This line is Boost 6.4.5.2: the V6 meal logic and the Boost high temp, with each SMB sized by the
Boost tiers as in Boost 6.2.0 for AAPS 3.4.2.6.

6.4.5.2 changes two doses around exercise.

The velocity-budget floor gives up to 0.5 U when glucose is above 180 mg/dL (10.0 mmol/L) and oref
calculates that no insulin is needed. It did not look at exercise. Now it gives nothing while Boost
sees exercise or stress, and up to 0.25 U in the post-exercise recovery window (0.2 U on a pump with
0.1 U steps). It is off unless you or auto-config switched it on.

The other change is for the loop run in which exercise ends. Boost set its recovery target in that
run, but still dosed to the target from before. With a profile target of 80 mg/dL (4.4 mmol/L) and a
recovery target of 144 mg/dL (8.0 mmol/L), it gave one dose aimed at 80. Now that run aims at 144,
and its SMB and temp basal have the recovery limits. A temp target you set yourself stays in charge,
as before. This change matters only with Post-Exercise Recovery on, or after an endurance bout. After an endurance
bout with Post-Exercise Recovery off, Boost is switched off in that run, as it was in the runs after it.

6.4.5.1 counts your own profile switch once. Before, Boost used a profile that already had your
percentage in it and then applied the percentage again. With a basal of 1.0 U/h and an ISF of
60 mg/dL (3.3 mmol/L), a 50% switch should give 0.5 U/h and 120 mg/dL (6.7 mmol/L). Boost used
0.25 U/h and 240 mg/dL (13.3 mmol/L). The basal was wrong in every case. The ISF was wrong when it
came from your profile: with TDD-based ISF off, or with it on and too little insulin history.

SMB sizes were wrong too. Tiers 3, 4 and 6 start from the basal times the Standard dose scale, and
the percentage was applied to both, so in the example above they started from 0.125 U and now start
from 0.5 U. The percent scale, which sets how much of the insulin need some SMBs give, also took the
percentage: 200% became 100% on a 50% switch, and now stays at 200%.

The caps you set in units are not changed. The limits that Boost works out from your basal follow the
corrected basal. On that 50% switch the largest SMB from Tier 8 was 0.1 U and is now 0.2 U, with the
20 minutes of basal that Boost sets on its first run. The limit on a temp basal can also be higher.

If you use profile switches, your doses change:

| Your switch | With 6.4.5.1, in most cases |
|---|---|
| Below 100% | More insulin than 6.4.5 gave at the same percentage |
| 100% | No change |
| Above 100% | Less insulin than 6.4.5 gave at the same percentage |

The exception is a high Standard dose scale. Tiers 3 and 4 stop when the scale reaches 3, and your
percentage no longer counts towards that. With the scale at 2, a 150% switch used to stop them, and
now they can run and give more. With the scale at 3, a 50% switch used to let them run, and now they
stay off.

Look at your switches before you update, and at any automation that starts one. A percentage you
chose because it worked with an older version is now too strong or too weak. For example, a 70%
switch gave 49% of your basal before, and now gives 70%. The activity and inactivity percentages
that Boost sets itself work as before, and Boost still does not add them to a switch of yours.

6.4.5 corrects the low temp that Boost sets with an SMB. With each SMB, Boost works out how many
minutes of basal to hold back in case the glucose turns out lower than predicted. When that is under
30 minutes, it sets a 30-minute temp at a lower rate. The rate was the wrong way round. To hold back
10 minutes it set one third of your basal, where two thirds was meant. To hold back 25 minutes it set
five sixths, where one sixth was meant. The line came from oref, and AAPS 4.0.0 corrected it in its
own SMB and AutoISF engines. With 6.4.5 the temp is higher than in 6.4.4 when under 15 minutes are
held back, and lower when over 15 minutes are held back. So Boost gives less basal than before after
an SMB when the low end of its prediction is further under your target, and more when it is close.

6.4.5 also stops a loop run when a value in it is not a number. This could happen when carbs were
still counted as on board after their entry had left the absorption window. The prediction then was
not a number, and the checks that set a low temp on a low prediction do not work on such a value.
Boost now ends the run and gives no SMB. A running high temp goes back to your basal (with autosens
applied), a zero temp with over 30 minutes left is cut to 30 minutes, and any other temp is left as
it is. The reason line says "Aborting run:" and names the value. Boost also
does not start a run when the ISF, the carb ratio or the autosens ratio is not a number above zero.
AAPS 4.0.0 had these checks in its own engines. Runs with normal values dose as before.

6.4.5 also renames five settings, because the old names did not say which doses each one limits.
Boost Bolus Cap limits the doses of the Boost tiers. It does not limit the dose V6 gives when it
confirms a meal, which has its own caps. Only the names and the summaries change. Your values are
kept, and the fields in the Nightscout Boost record keep their names.

| Up to 6.4.4 | From 6.4.5 |
|---|---|
| Boost Bolus Cap | Standard dose cap (U) |
| Boost Scale Value | Standard dose scale |
| Boost Insulin Required % | Standard dose insulin required % |
| Confirmed dose cap (U) | Meal dose cap, confirmed (U) |
| Committed dose cap (U) | Meal dose cap, committed (U) |

The first three are now under Advanced Settings, then Standard dose sizing (no meal confirmed).

6.4.4 keeps the inactivity raise off for the whole post-exercise recovery window. The raise puts
the profile at 130% after an hour with few steps. Before, only Boost's own recovery target kept it
off, so if you cancelled the target by hand, the window went on reducing SMBs while an hour of
sitting could raise the profile. It is now also off in the cycle an exercise bout ends. This gives
less insulin than 6.4.3 whenever Boost is on in the window without its own target, for example after
you cancel it or with a temp target of your own.

6.4.3 ends the morning lie-in when you get up, for everything that reads it. In 6.4.1 and 6.4.2
getting up kept the lie-in failsafe from switching Boost off again, but the lie-in itself came back
whenever your steps in the last hour fell below the lie-in step setting. So when you got up and then
sat still for an hour inside the lie-in hours, night mode stopped SMBs again while glucose was below
your profile target plus the night mode BG offset, and the inactivity raise was held back. Now the
lie-in is over for the rest of that morning once steps taken after night end reach the setting, or
once the sleep detector confirms a wake on steps or on heart rate and steps. The time you got up is
stored, so a restart of AAPS no longer brings the lie-in back. Sitting still after you are up can
now bring the inactivity raise, as at any other time of day. This can give more insulin than 6.4.2
did. It also holds when you get up after night end and go back to bed: the lie-in does not come
back that morning. After that only the sleep detector can bring back the night-mode SMB rules and
the hold on the inactivity raise, and it cannot start a new sleep after your learned night end.

6.4.3 also stops the early meal primer from opening on a rise that is slowing. The primer is the
small early bolus Boost gives when glucose starts to rise and no meal is confirmed yet. It opened
when the last 5-minute change and the short average change were both 3 mg/dL (0.17 mmol/L) or more.
It now also needs the last change to be at least the short average, so a rise that is flattening
gets no primer. It can still open on a later reading of the same rise.

6.4.3 also corrects the Boost record in Nightscout for a low suspend at night. While Night Mode had
stopped SMBs, the record put a zero temp down to Night Mode. Night Mode only stops SMBs and never
zeroes the temp, so a low suspend is now named as one, with the lowest forecast and the suspend
level. The Boost meal widget shows it as a low as well. The record shows "dosing ISF" only when it
differs from ISF, and the oref text under it no longer repeats the dosing sensitivity. No dose
changes.

6.4.2 removes the hypo-rebound cancel of the post-exercise recovery target. When exercise ends,
Boost sets its own recovery target and doses at the reduced recovery scale until the window ends.
The cancel ended that target when the lowest glucose of the last hour was below 100 mg/dL
(5.6 mmol/L) and glucose was now 20 mg/dL (1.1 mmol/L) above it. That held often, also after a dip
to 80 to 99 mg/dL that was not a low. It then took Boost to
full doses toward the profile target. When it held in the same loop as the target was set, the
cancel failed but Boost forgot the target was its own, so the target switched Boost off for its
whole length. Now the recovery target and its reduced doses run to the end of the window. A target
you cancel by hand ends as before.

6.4.2 also puts Boost Bolus Cap back on a screen you can open, with Simple Mode off: Advanced
Settings, then Boost base-engine SMB sizing. In 6.4.1 it was only on the old Boost screen, so settings search found it
but could not open it.

6.4.1 fixes faults in the lie-in failsafe and in the sleep detector. The lie-in failsafe switches
Boost off in the morning while your step count stays below the lie-in step setting.

In 6.4.0 the failsafe started at your night end moved later by your learned wake time, by up to 90
minutes. With a night end of 07:00 and a learned wake near 09:00 it ran from 08:30, so from 07:00 to
08:30 nothing held Boost off while you were still in bed, unless the sleep detector did. It now
starts at the night end in your settings and ends where it did, 08:30 plus the lie-in hours in that
example. In the added time, while your steps in the last hour stay below the setting, the inactivity raise
is also held back and, with night mode on, night-mode SMB rules apply. Lie-in hours of 0 still switch
the failsafe off.

In 6.4.0 it also switched Boost off again whenever the steps of the last 60 minutes fell below the
setting, so sitting still after breakfast read as still being in bed. Now, once steps taken after
night end reach the setting, the failsafe stays off for the rest of that morning, also if you go
back to bed. Until 6.4.3 a restart of AAPS brought it back until steps cleared it again. Steps taken
before night end do not count.

In the sleep detector, a watch that sends heart rate in a batch every 5 minutes, such as a Garmin,
can send it just after the loop runs. The detector's 5-minute heart-rate average was then empty on
every loop, so it could not confirm sleep and stayed awake all night. Now, when the last 5 minutes
are empty but heart rate is still arriving, it averages the 5 minutes up to the newest reading, once
for each batch, so with such a watch and a loop every 5 minutes the detector can find sleep again.
With a loop that runs every minute this does not yet help. A watch that sends a reading every minute,
or no heart rate at all, works as in 6.4.0. Otherwise it doses as 6.4.0.

6.4.0 removes Circadian ISF. With it on, ISF was multiplied by a fixed curve that did not depend on
the person: by 0.49 to 0.84 from 02:00 to 12:59, which gave more insulin, and by more than 1 at 13:00,
14:00 and 23:00 to 01:59, which gave less. It was off by default. If you had it on, ISF no longer
changes with the hour, so you get less insulin from 02:00 to 12:59 and more at 13:00 to 14:59 and
23:00 to 01:59 than before.

6.4.0 also adds two entries under Boost V6 Advanced settings. Reset auto-config values puts every
auto-config setting that has been raised, by hand or by auto-config, back to its auto-config default,
and leaves settings that have been lowered where they are. Re-run auto-config then sets the settings
that are at their default from your last 14 days, as auto-config does on a new install, and keeps the
others. A 60-minute cumulative cap that auto-config set is worked out again from the new caps. Re-run
is allowed straight after a reset, or 5 days after auto-config last ran. Each first shows every
setting with its value now and its new value, and changes nothing until you confirm. Max IOB, Boost
max IOB and your other settings are not changed. Export your settings first if you may want your
current values back.

6.4.0 also keeps Boost on under its own post-exercise recovery target. That target is a high temp
target, so in 6.3.3 it switched Boost off, and with "Enable SMB with high temp target" off there was
no SMB at all, so the SMB Reduction Factor never acted. Now, inside the recovery window, every SMB is
held to the Standard dose cap times the SMB Reduction Factor and a temp basal above the current basal
is multiplied by it. If you use Post-Exercise Recovery with "Allow Boost with High Temp Targets" and
"Enable SMB with high temp target" both off, the defaults, this gives more insulin after exercise than
6.3.3. With either of them on, SMBs already ran under the target and were not capped, so they are now
smaller, and for everyone the temp basal under the target is lower than in 6.3.3. A temp target you
set yourself still switches Boost off. 6.4.0 also ends the morning lie-in hold when no step source can be read. Otherwise it
doses as 6.3.3.

6.3.3 changes the default of Boost max IOB to 12 U, which makes Boost use your max IOB (up to 12 U), and stops
auto-config copying max IOB into it. A value you set lower is kept. It also lets the committed meal dose cap go
up to 5.0 U, keeps the sleep detector from starting sleep before your night start when no heart rate
reaches the phone, adds a light version of the Boost overview, and logs a night insulin-need check
that never notifies. It otherwise doses as 6.3.2.

6.3.2 sets the two SMB minutes settings to 15 (standard) and 20 (UAM) once, the first time Boost
runs, and then leaves them to you. 6.3.1 lowered a higher value on every loop cycle, so neither
could be raised. A value 6.3.1 lowered stays as it is until you change it. Settings imported from
AAPS without Boost have both reset, so they start at 15 and 20 in the same way; settings from a
Boost build keep theirs. 6.3.2 also keeps the night mode BG offset correction from 6.3.1, and
otherwise doses as 6.3.1.

> This is the `boost-endurance-4.0.0` branch, Boost 6.4.5.1.E. It is the Boost 6.4.5.1 release with
> changes for long, low-step endurance exercise such as cycling, rowing or paddling, all live and all
> able only to reduce insulin, ported from the `Boost-endurance` line on AAPS 3.4. Compared with the
> release, it adds an Endurance activity state that holds a ride together as one bout and reduces
> the profile while it lasts, makes the post-exercise recovery window grow with the length of the
> bout up to 12 hours, and applies that recovery after an endurance bout even when Post-Exercise
> Recovery is switched off. In that case the recovery target switches Boost off, as in 6.3.3.E. Since
> 6.4.2 a rise after a low no longer ends it, so Boost stays off until the window ends, up to 12 hours.
> Since 6.4.4.E the inactivity raise stays off for the whole of that window, also when "Allow Boost
> with High Temp Targets" is on or the target is cancelled, and in the cycle the ride ends.
> Since 6.4.5.1.E your own profile switch also counts once during an endurance bout. With a 50% switch
> and a basal of 1.0 U/h, Boost gave 0.25 U/h on the ride before and gives 0.5 U/h now. Boost still does
> not add the Endurance Profile Percent to a switch of yours.
> It needs heart-rate integration. Nothing else differs from the release.
> The details are in [Boost-endurance](docs/boost-endurance.md). To build it with Boost CI, select
> the release `4.0.0-boost-6.4.5.1.E`.

## Dosing changes from Boost 6.2.0

- There is one Boost plugin, and it runs V6. If you ran plain Boost on 3.4, you move to V6 dosing
  when you install this, and your sensitivity settings are converted once on the first loop cycle.
- Percent scale is on at 200 % and no longer has a setting. Where 3.4 had stored it as off, it
  stays off.
- The two "Max minutes of basal to limit SMB" settings are set to 15 (standard) and 20 (UAM) the
  first time Boost runs, and you can change them after that. These settings limit only the SMB that
  oref sizes: Tier 8, and every SMB while Boost is off, such as at night. V6's meal doses and Boost's
  other tiers are not limited by them.
- In a meal state, V6 used to give its dose on a cycle where V1 had suspended for a low. It no
  longer does. V6's rapid-rise check now takes the largest of the latest change, the short average
  and the long average, as V1 does, where it used to take the latest change only.
- The lowering of the low-glucose threshold on an accelerating rise needs glucose to be rising, and
  never goes below your low-glucose setting.
- Hypo Caution above 1.0 lowers the smallest dose V6 keeps when the hypo risk is high.
- Sleep detection:
  - A sleep that begins in the 90 minutes before your night window is held, unless steps, or heart
    rate with steps, show you are up again.
  - In the 90 minutes before your night ends, walking ends sleep: steps over the last hour reaching
    your sleep-in steps setting, with at least 100 of them in the last 15 minutes.
  - Watch steps are assessed more conservatively, each step being counted once.
  - Health Connect step top-ups no longer count as a reason to wake.
- The insulin-need watch compares the last 5 days with your usual, at 1.5 standard deviations.
- During a meal, V6 used to move to its cautious state (RECOVERING, 0.4× of the dose) as soon as a
  rise slowed, while glucose was still climbing. It now stays in the meal state until the rise is
  below 3 mg/dL (0.17 mmol/L) per 5 minutes, and returns to it when glucose rises faster than
  8 mg/dL (0.44 mmol/L) per 5 minutes.
- The early primer starts on a sustained rise, a short average of at least 3 mg/dL (0.17 mmol/L) per
  5 minutes, where it used to need acceleration. It no longer fires on a second rise once a meal has
  been committed.
- RECOVERING is capped at the committed meal dose cap, so it never gives more in one cycle than the meal state
  does.
- Boost max IOB defaults to 12 U, its maximum. Every Boost dose is already held to your max IOB, so at
  12 Boost uses your max IOB and follows it when it changes, stopping at 12 U when max IOB is higher.
  Set a lower value to keep Boost doses below it. Auto-config no longer copies max IOB into it. When you install this, a value nobody chose
  is moved to 12 once: the old default of 1.0, or the copy auto-config made. Any other value is kept.
  For anyone who had 1.0 or an old copy, Boost can now give more insulin, up to their max IOB.
- The committed meal dose cap can be set up to 5.0 U, where it stopped at 2.5 U, and auto-config uses the same
  range. Auto-config sets it from your history as the larger of your typical SMB and a fortieth of
  your total daily dose, so it goes above 2.5 U only when your daily dose is above about 100 U or
  your typical SMB is above 2.5 U. The weekly re-derivation moves the cap you have, including one you
  set, with changes in that derivation, up to 5.0 U at most. The primer stays at 2.5 U at most. Its
  default (0.5 U) is unchanged.
- Without heart rate (no reading in the last 24 hours), the sleep detector starts sleep no earlier than
  your night start. In 6.3.2 it could start up to 90 minutes before it, through an evening meal, and
  while it reads sleeping the V6 meal logic and the Boost tiers do not dose. A bedtime learned from
  past nights can still move night start later, but not earlier. With heart rate it works as before.

## Other changes

- The APS screen has a Heart rate section and an Auto config section, which shows Boost's automatic
  settings in words.
- With "Open the Boost overview at start" on, the app opens on the Boost overview and stays there
  when a dialog such as Maintenance opens.
- The Boost overview and widget no longer show a loop result older than 15 minutes as current.
  Low-glucose suspend shows as LGS, and delta acceleration and profile % are shown again.
- The tab row on the Boost overview holds Manage and the pump, APS, loop, BG source and NSClient
  pages; every other screen is in the menu and search. "Show tabs on the Boost overview" hides it.
- The V6 pre-meal target is shown and entered in your profile's units.
- On the watch, the ranged glucose and DynISF complications go blank when the phone is out of
  contact or the reading is old.
- "Meal-detection Sensitivity" is renamed "Insulin budget scale". It works as before.
- The Boost overview has a light version, which follows the AAPS colour scheme setting.
- The insulin-need watch also checks insulin from midnight to 6 am over the last 3 nights against the
  14 before. It only writes the result to the log (ndn= in the reason) and never notifies.

## Auto-config

Auto-config sets Boost's V6 settings from your own history, so you do not have to tune them at the
start. The first setup needs at least 7 days with a total daily dose and 1,500 glucose readings in
the last 14 days, and uses those 14 days. It is tried at most once an hour until there is enough
history. Straight after it, and then every 7 days, a weekly check runs on the last 28 days. The
first weekly check only records where the meal dose caps, Aggression and Hypo Caution sit, so it does
not move them. The Auto config
section on the APS screen shows what was set and why.

It reads your time below 70 mg/dL (3.9 mmol/L) and below 54 mg/dL (3.0 mmol/L), your median total
daily dose, the size of your SMBs and your manual boluses.

At the first setup, a setting you have changed yourself is kept. A value counts as yours when it is
different from every default Boost has shipped. The weekly check does not replace Aggression, Hypo
Caution or the two meal dose caps. It moves them with the change in the value it derives: Aggression and
Hypo Caution by the same amount, and the confirmed and committed meal dose caps by the same proportion. A
value you set therefore keeps its distance (or, for a cap, its ratio) to the derived one. The
cumulative SMB cap and the primer are worked out again from the caps, unless you have set them
yourself. A switch or a release threshold you have set is never changed.

### Low-glucose bands

| Band | Your time below range |
|---|---|
| Well controlled | below 70 under 1.5 % and below 54 under 0.3 % |
| Default | neither of the other two |
| Hypo-prone | below 70 over 6 %, or below 54 over 1.5 % |

### What it sets

| Setting | How it is set | Range at first setup | At the weekly check |
|---|---|---|---|
| Aggression | 1.0; 0.92 when time below 70 is over 4 %; 0.85 when hypo-prone | 0.85 to 1.0 | Moves by the same amount as the derived value. A new value must come out twice in a row. Never raised above 1.0. |
| Hypo Caution | 1.0, plus 0.25 for each point that time below 70 is over 4 %, plus 0.5 for each point that time below 54 is over 1 %, rounded to 0.1 | 1.0 to 2.0 | As Aggression |
| Meal dose cap, confirmed | The larger of your 90th percentile manual bolus (with at least 10 of them) and your 95th percentile SMB | 1.5 to 7.5 U | Moves in proportion to the derived value, at most 25 % in one check. A change of 0.47 U or less is not written. |
| Meal dose cap, committed | The larger of your 75th percentile SMB and your daily dose divided by 40 | 0.25 to 5.0 U | As the confirmed meal dose cap. A change of 0.07 U or less is not written. |
| Cumulative SMB cap (60 min) | Confirmed meal dose cap plus twice the committed meal dose cap | 1.0 to 10.0 U | Worked out again from the two caps |
| Acceleration primer | Committed meal dose cap times 0.75 (well controlled), 0.6 (default) or 0.375 (hypo-prone) | Up to the committed meal dose cap, and at most 2.5 U | Worked out again from the committed meal dose cap. A change of 0.056 U or less is not written. |
| Primer delivery (bolus or temp basal) | Bolus when well controlled, temp basal otherwise | | Temp basal after one check that is not well controlled. Bolus again only after two well-controlled checks in a row. "Force bolus primer" overrides it, and auto-config never changes that setting. |
| Fast-carb fast-path | On, except when hypo-prone | | Off on the first check that does not allow it. On again only after two checks in a row that allow it. |
| Aggressive early confirm | On only when well controlled | | As the fast-carb fast-path |
| Velocity-budget floor (high tail) | On only when well controlled | | Not checked again |
| Confirm tranche: release threshold | Measured from your own confirm episodes in the last 45 days. Needs at least 15, with 5 small and 5 large. | 0.20 to 0.80 | Raised when the measured value is higher. Never lowered in this release, because lowering it releases more insulin. |
| Standard dose cap | Copied from your AAPS maximum bolus | 0.1 to 10.0 U | Not checked again |

A check with less than 7 days or 1,500 glucose readings changes nothing and is skipped. It does
not reset a run of two checks.
After the first setup, the weekly check can move a setting outside the range of the first setup, as
far as the setting's own limits. Auto-config also sets the two "Max minutes of basal to limit SMB"
settings once, and moved Boost max IOB to 12 U once (see Dosing changes above).

### Limits on adding insulin

Your time below range decides whether auto-config may add insulin, not only how much.

- When time below 70 is over 4 %, or time below 54 is 1 % or more, auto-config holds changes that
  add insulin.
  - At the first setup the confirmed, committed and cumulative caps are not raised. The new value
    is shown as a suggestion only and is not written later. The primer is still set up, and it is
    given as a temp basal.
  - At the weekly check a rise in any cap, the primer or Aggression is held, and so is a fall in
    Hypo Caution. The held change is kept and is written at a later check when time below range is
    back under these limits.
  - The fast-carb fast-path and aggressive early confirm are not switched on while this holds.
  - Changes that give less insulin always go through.
- Aggressive early confirm and the velocity-budget floor also have a live check. They work only
  while your time below 63 mg/dL (3.5 mmol/L) over the last 14 days is under 2 % and your time
  below 70 is under 3.5 %. The check is done every hour. With fewer than 1,000 glucose readings in
  the 14 days, both stay off.
- Auto-config never raises Aggression above 1.0.

Your time below range does not change how the caps are sized. That comes from your SMB sizes and
your daily dose. It decides whether a higher value may be written, and the size of the primer.

## Installing over your current build

Android installs over an existing AAPS only when the new APK is signed with the same key. The
workflow below uses the signing key already held in your repository's secrets. Android 12 or later
is required.

Before you start, export your settings in AAPS and keep your current APK. The move to 4.0 changes
the database and the settings store, and neither can be read by an older build. To go back, you
reinstall the older APK after uninstalling and import the export.

The same applies to a standard AAPS 4.0 build. It installs over Boost, because the package and
version code are the same, but it cannot open Boost's database and the app stops at start, so the
loop does not run. To move from Boost to standard AAPS, export your settings, uninstall Boost,
install AAPS and import the export.

### You already build AAPS in the browser

1. In your existing AndroidAPS fork on GitHub, choose Add file, Create new file, and name it
   `.github/workflows/boost-ci.yml`.
2. Paste in the contents of [boost-ci.yml](.github/workflows/boost-ci.yml) and commit.
3. Under Actions, run Boost CI and select the release.
4. Install `boost-<release>.apk` from the `AAPS/<release>` folder in your Google Drive, over your
   current app.

Your fork's `KEYSTORE_SET` and `GDRIVE_OAUTH2` secrets are used as they are.

### You have a fork of Boost-in-AAPS_3.4

This repository was Boost-in-AAPS_3.4. Its Boost 6.2.0 for AAPS 3.4.2.6 is now on the branch
`dev-3.4.2.6`, and the earlier 6.1.2 line that was `master` is on `master-3.4.2.6`. `master` and
`dev` are both this 4.0 line. A fork of it already holds the secrets Boost CI needs, including the
separate keystore secrets.

- To stay on 3.4, do not sync your fork's `master` or `dev`. Branch CI builds them as before.
- To move to 4.0, sync your fork. GitHub says your `master` has diverged and offers to discard your
  commits; accepting replaces it with this `master`, which brings Boost CI. Then run Boost CI and
  install as above. After the sync, Branch CI is gone from your fork and 3.4 can no longer be built
  from it, so keep your current APK and a settings export.

### You are new to browser builds

Fork this repository, enable Actions, and create the two secrets with the
[AAPS browser build instructions](https://androidaps.readthedocs.io/en/latest/SettingUpAaps/BrowserBuild.html).
Then run Boost CI. To reuse the key from another repository, run CI Keystore Export there first.

### You build in Android Studio

Check out the release tag and build `fullRelease` with your existing keystore.

## After installing

Open Config Builder and check that OpenAPS Boost is the selected APS. Check your maximum IOB and
SMB settings, then watch the first cycles in the APS tab before relying on it.

[Advanced settings](_docs/advanced-settings.md) lists every setting under Advanced Settings and how each one changes dosing.

## Tools

The [Simulator](https://diabettech.github.io/Boost/boost_simulator.html) shows how Boost sizes a dose
from a glucose level, trend and IOB. The
[Analyser](https://diabettech.github.io/Boost/boost_analyser.html) reads your own Nightscout data and
compares Boost 6.4.5 with what you used before it, or the system you use now. The
[Tuning Guide](https://diabettech.github.io/Boost/boost_tuning_guide.html) explains each setting. The
[Settings Map](https://diabettech.github.io/Boost/boost_settings_map.html) shows every setting at the step
of the dose it acts on, and which way it moves the insulin. All four are for Boost 6.4.5.
