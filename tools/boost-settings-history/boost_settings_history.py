#!/usr/bin/env python3
"""Show the history of the Boost settings that Boost uploads to Nightscout.

Boost (6.4.5 and later) puts every value of its settings screens in the device status, in
`openaps.suggested.boost.settings`, together with a short hash of them in `settingsHash`. It does
not send them on every loop run: only when a setting changed, at least once a day, and on the runs
in the 15 minutes after that.

This script reads those records from Nightscout and prints:

    Setting <date time> <hash>             then every setting, grouped as on the Boost screens
    Setting change <date time> <hash>      then only the settings that changed: old => new

Names are the ones the Boost 6.4.5 settings screens show, with the preference key in brackets.

Usage:

    python boost_settings_history.py --url https://your-nightscout.example.com --token <token>
    python boost_settings_history.py --days 14 --tz Europe/Amsterdam

Times are shown in the time zone of your Nightscout profile (Nightscout uses that one too), or in
the one you give with --tz. On Windows a time zone name needs the tzdata package:
python -m pip install tzdata

The URL and token can also come from the NS_URL and NS_TOKEN environment variables, which keeps the
token out of your shell history. Only the Python standard library is used (Python 3.9 or newer).

How far back you can look depends on your Nightscout. By default it keeps device status records
for ever, unless API3_AUTOPRUNE_DEVICESTATUS is set or your hosting deletes old records.

Glucose settings: Boost uploads a value you have set in your own units, but a value you never set
as its mg/dL default. So a mmol/L user can see both units. This script shows each value in the
unit it was uploaded in. For targets the unit is clear from the number. For the Night Mode BG
Offset it is not, so the script uses your Nightscout display units (or --units).
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone

try:
    from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
except ImportError:  # Python 3.8 or older
    ZoneInfo = None
    ZoneInfoNotFoundError = LookupError

MGDL_PER_MMOL = 18.0156

# ---------------------------------------------------------------------------------------------
# Setting names, types and units as in Boost 6.4.5.
# Generated from the Boost source (key enums in core/keys, English strings.xml, and the order of
# OpenAPSBoostV5Plugin.getPreferenceScreenContent + OpenAPSBoostPlugin.boostEngineCategories).
# Each entry: key -> (title, type, unit, isOffset). type is Boolean, Int, Double, UnitDouble or
# String. unit is the AAPS UnitType name, or None.
# ---------------------------------------------------------------------------------------------
SECTIONS = [
    ('Boost', [
        'boost_v5_aggression',
        'boost_v5_hypo_caution',
        'boost_max_iob',
        'openapsma_max_basal',
        'boost_night_mode_enabled',
        'boost_night_mode_bg_offset',
        'use_smb',
        'use_uam',
    ]),
    ('Boost > Advanced Settings', [
        'boost_v5_sensitivity',
        'boost_v5_confirmed_cap_u',
        'boost_v5_committed_cap_u',
        'boost_v5_fast_carb_confirm',
        'boost_v5_aggressive_early_confirm',
        'boost_v5_composed_floor_active',
        'boost_v5_velocity_budget_active',
        'boost_v5_primer_cap_u',
        'boost_v5_primer_bolus_mode',
        'boost_v5_confirm_tranche',
        'boost_v5_tranche_fraction',
        'boost_v5_tranche_threshold',
        'boost_v6_pre_meal_target',
        'boost_v6_pre_meal_target_mgdl',
        'boost_v6_pre_meal_lead_min',
        'enableBoost_with_high_temptarget',
    ]),
    ('Boost > Advanced Settings > Standard dose sizing (no meal confirmed)', [
        'boost_insulin_req_pct',
        'boost_bolus_cap',
        'boost_scale_value',
    ]),
    ('Boost > Advanced Settings > Default AAPS Settings', [
        'openapsmb_max_iob',
        'openapsama_useautosens',
        'high_temptarget_raises_sensitivity',
        'low_temptarget_lowers_sensitivity',
    ]),
    ('Boost > Advanced Settings > Dynamic ISF (TDD-based)', [
        'boost_use_tdd',
        'boost_adjust_sensitivity',
        'boost_autosens_when_no_tdd',
        'boost_dynisf_normal_target',
        'boost_dynisf_velocity',
        'boost_dynisf_bg_cap',
        'boost_DynISFAdjust',
    ]),
    ('Boost > Advanced Settings > Exercise Settings > Step Count Settings', [
        'boost_inactivity_steps',
        'boost_inactivity_pct',
        'boost_sleep_in_hrs',
        'boost_sleep_in_steps',
        'boost_activity_steps_5',
        'boost_activity_steps_15',
        'boost_activity_steps_30',
        'boost_activity_steps_60',
        'boost_activity_pct',
    ]),
    ('Boost > Advanced Settings > Exercise Settings > Heart Rate Integration', [
        'boost_hr_integration_enabled',
        'boost_hr_max_bpm',
        'boost_hr_resting_bpm',
        'boost_hr_window_minutes',
        'boost_hr_stress_detection',
    ]),
    ('Boost > Advanced Settings > Exercise Settings > Post-Exercise Recovery', [
        'boost_post_exercise_recovery_enabled',
        'boost_post_exercise_recovery_hours',
        'boost_post_exercise_recovery_target',
        'boost_post_exercise_recovery_scale',
        'boost_post_exercise_min_duration',
    ]),
    ('Boost > Advanced Settings > Night Mode', [
        'boost_night_mode_start',
        'boost_night_mode_end',
        'boost_night_mode_disable_with_cob',
        'boost_night_mode_disable_with_low_tt',
        'boost_night_mode_auto_by_sleep',
        'boost_pre_sleep_lead_min',
        'boost_sleep_hysteresis_min',
        'boost_wake_hr_hysteresis_min',
        'boost_health_connect_hr_enabled',
        'boost_health_connect_poll_min',
        'boost_activity_shadow_enabled',
    ]),
    ('Boost > Advanced Settings > Safety Settings', [
        'enableSMB_with_high_temptarget',
        'enableSMB_always',
        'enableSMB_with_COB',
        'enableSMB_with_temptarget',
        'enableSMB_after_carbs',
        'smbinterval',
        'loop_at_native_cadence',
        'smbmaxminutes',
        'uamsmbmaxminutes',
        'carbsReqThreshold',
        'boost_cumulative_smb_cap_60min',
    ]),
    ('Boost > Advanced Settings > Advanced Settings', [
        'always_use_shortavg',
        'openapsama_max_daily_safety_multiplier',
        'openapsama_current_basal_safety_multiplier',
    ]),
]

SETTINGS = {
    'boost_v5_aggression': ('Aggression', 'Double', 'DOUBLE', False),
    'boost_v5_hypo_caution': ('Hypo Caution', 'Double', 'DOUBLE', False),
    'boost_max_iob': ('Boost Max IOB', 'Double', 'INSULIN', False),
    'openapsma_max_basal': ('Maximum basal rate', 'Double', 'INSULIN_RATE', False),
    'boost_night_mode_enabled': ('Enable Night Mode', 'Boolean', None, False),
    'boost_night_mode_bg_offset': ('Night Mode BG Offset', 'UnitDouble', None, True),
    'use_smb': ('Enable SMB', 'Boolean', None, False),
    'use_uam': ('Enable UAM', 'Boolean', None, False),
    'boost_v5_sensitivity': ('Insulin budget scale', 'Double', 'DOUBLE', False),
    'boost_v5_confirmed_cap_u': ('Meal dose cap, confirmed (U)', 'Double', 'INSULIN', False),
    'boost_v5_committed_cap_u': ('Meal dose cap, committed (U)', 'Double', 'INSULIN', False),
    'boost_v5_fast_carb_confirm': ('Fast-carb fast-path', 'Boolean', None, False),
    'boost_v5_aggressive_early_confirm': ('Aggressive early confirm', 'Boolean', None, False),
    'boost_v5_composed_floor_active': ('Phase-3 composed brake floor', 'Boolean', None, False),
    'boost_v5_velocity_budget_active': ('Velocity-budget floor (high tail)', 'Boolean', None, False),
    'boost_v5_primer_cap_u': ('Acceleration primer (U)', 'Double', 'DOUBLE_2', False),
    'boost_v5_primer_bolus_mode': ('Force bolus primer', 'Boolean', None, False),
    'boost_v5_confirm_tranche': ('Confirm tranche', 'Boolean', None, False),
    'boost_v5_tranche_fraction': ('Confirm tranche: fraction given immediately', 'Double', 'DOUBLE_2', False),
    'boost_v5_tranche_threshold': ('Confirm tranche: release threshold', 'Double', 'DOUBLE_2', False),
    'boost_v6_pre_meal_target': ('Anticipatory pre-meal target', 'Boolean', None, False),
    'boost_v6_pre_meal_target_mgdl': ('Pre-meal target', 'UnitDouble', None, False),
    'boost_v6_pre_meal_lead_min': ('Pre-meal lead time (min)', 'Double', 'DOUBLE', False),
    'enableBoost_with_high_temptarget': ('Allow Boost with High Temp Targets', 'Boolean', None, False),
    'boost_insulin_req_pct': ('Standard dose insulin required %', 'Double', 'PERCENT', False),
    'boost_bolus_cap': ('Standard dose cap (U)', 'Double', 'INSULIN', False),
    'boost_scale_value': ('Standard dose scale', 'Double', 'DOUBLE', False),
    'openapsmb_max_iob': ('Max IOB for SMB', 'Double', 'INSULIN', False),
    'openapsama_useautosens': ('Use Autosens', 'Boolean', None, False),
    'high_temptarget_raises_sensitivity': ('High temp target raises sensitivity', 'Boolean', None, False),
    'low_temptarget_lowers_sensitivity': ('Low temp target lowers sensitivity', 'Boolean', None, False),
    'boost_use_tdd': ('Enable TDD-based ISF', 'Boolean', None, False),
    'boost_adjust_sensitivity': ('Enable TDD sensitivity adjustment', 'Boolean', None, False),
    'boost_autosens_when_no_tdd': ('Use traditional Autosens when TDD is off', 'Boolean', None, False),
    'boost_dynisf_normal_target': ('DynISF normal target', 'UnitDouble', None, False),
    'boost_dynisf_velocity': ('BG impact on ISF (%)', 'Double', 'PERCENT', False),
    'boost_dynisf_bg_cap': ('DynISF BG cap', 'UnitDouble', None, False),
    'boost_DynISFAdjust': ('TDD adjustment factor (%)', 'Int', 'PERCENT', False),
    'boost_inactivity_steps': ('Inactivity Step Count', 'Int', None, False),
    'boost_inactivity_pct': ('Inactivity Profile Percent', 'Double', 'PERCENT', False),
    'boost_sleep_in_hrs': ('Sleep-in Hours', 'Double', 'HOURS_DOUBLE', False),
    'boost_sleep_in_steps': ('Sleep-in Steps', 'Int', None, False),
    'boost_activity_steps_5': ('5-Minute Activity Steps', 'Int', None, False),
    'boost_activity_steps_15': ('15-Minute Activity Steps', 'Int', None, False),
    'boost_activity_steps_30': ('30-Minute Activity Steps', 'Int', None, False),
    'boost_activity_steps_60': ('60-Minute Activity Steps', 'Int', None, False),
    'boost_activity_pct': ('Activity Profile Percent', 'Double', 'PERCENT', False),
    'boost_hr_integration_enabled': ('Enable HR Integration', 'Boolean', None, False),
    'boost_hr_max_bpm': ('Maximum Heart Rate (HRmax)', 'Int', None, False),
    'boost_hr_resting_bpm': ('Resting Heart Rate', 'Int', None, False),
    'boost_hr_window_minutes': ('HR Averaging Window (minutes)', 'Int', 'MIN', False),
    'boost_hr_stress_detection': ('Enable Stress Detection', 'Boolean', None, False),
    'boost_post_exercise_recovery_enabled': ('Enable Post-Exercise Recovery', 'Boolean', None, False),
    'boost_post_exercise_recovery_hours': ('Recovery Window Duration (hours)', 'Double', 'HOURS_DOUBLE', False),
    'boost_post_exercise_recovery_target': ('Recovery TempTarget', 'UnitDouble', None, False),
    'boost_post_exercise_recovery_scale': ('SMB Reduction Factor', 'Double', 'DOUBLE', False),
    'boost_post_exercise_min_duration': ('Minimum Exercise Duration (min)', 'Int', 'MIN', False),
    'boost_night_mode_start': ('Night Mode Start Time', 'String', None, False),
    'boost_night_mode_end': ('Night Mode End Time', 'String', None, False),
    'boost_night_mode_disable_with_cob': ('Disable Night Mode when COB > 0', 'Boolean', None, False),
    'boost_night_mode_disable_with_low_tt': ('Disable Night Mode with low temp target', 'Boolean', None, False),
    'boost_night_mode_auto_by_sleep': ('Auto-detect sleep (HR + steps)', 'Boolean', None, False),
    'boost_pre_sleep_lead_min': ('Pre-sleep lead time (minutes)', 'Int', 'MIN', False),
    'boost_sleep_hysteresis_min': ('Sleep confirmation window (minutes)', 'Int', 'MIN', False),
    'boost_wake_hr_hysteresis_min': ('Wake confirmation window (minutes)', 'Int', 'MIN', False),
    'boost_health_connect_hr_enabled': ('Use Health Connect for HR', 'Boolean', None, False),
    'boost_health_connect_poll_min': ('Health Connect poll interval (minutes)', 'Int', 'MIN', False),
    'boost_activity_shadow_enabled': ('Activity-load shadow (steps)', 'Boolean', None, False),
    'enableSMB_with_high_temptarget': ('Enable SMB with high temp target', 'Boolean', None, False),
    'enableSMB_always': ('Enable SMB always', 'Boolean', None, False),
    'enableSMB_with_COB': ('Enable SMB with COB', 'Boolean', None, False),
    'enableSMB_with_temptarget': ('Enable SMB with low temp target', 'Boolean', None, False),
    'enableSMB_after_carbs': ('Enable SMB after carbs', 'Boolean', None, False),
    'smbinterval': ('SMB interval', 'Int', 'MIN', False),
    'loop_at_native_cadence': ('Loop at sensor cadence', 'Boolean', None, False),
    'smbmaxminutes': ('Max minutes of basal to limit SMB', 'Int', 'MIN', False),
    'uamsmbmaxminutes': ('UAM max minutes of basal to limit SMB', 'Int', 'MIN', False),
    'carbsReqThreshold': ('Carbs required threshold', 'Int', 'GRAMS', False),
    'boost_cumulative_smb_cap_60min': ('Cumulative SMB cap (60 min)', 'Double', 'INSULIN', False),
    'always_use_shortavg': ('Always use short average delta', 'Boolean', None, False),
    'openapsama_max_daily_safety_multiplier': ('Max daily safety multiplier', 'Double', 'DOUBLE', False),
    'openapsama_current_basal_safety_multiplier': ('Current basal safety multiplier', 'Double', 'DOUBLE', False),
}

# The app shows no unit for these, but the value is a heart rate.
KEY_UNIT_TEXT = {"boost_hr_max_bpm": " bpm", "boost_hr_resting_bpm": " bpm"}

UNIT_TEXT = {
    "GRAMS": " g", "MIN": " min", "SEC": " sec", "HOURS": " h", "HOURS_DOUBLE": " h", "DAYS": " days",
    "PERCENT": "%", "INSULIN": " U", "INSULIN_INT": " U", "INSULIN_RATE": " U/h", "MGDL": " mg/dL",
}

# The decimals the app shows (UnitType.decimalPlaces). Values are shown with at least these, and with
# up to 4 when the stored value has more, so a small change made by auto-config is not hidden.
MIN_DECIMALS = {"DOUBLE_3": 3, "DOUBLE_2": 2, "INSULIN": 1, "INSULIN_RATE": 1, "DOUBLE": 1, "HOURS_DOUBLE": 1}


# --------------------------------------------------------------------------------------------- HTTP

def get_json(base_url, path, token, params=None):
    query = dict(params or {})
    if token:
        query["token"] = token
    url = base_url.rstrip("/") + path + "?" + urllib.parse.urlencode(query)
    req = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "boost-settings-history"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def nightscout_profile(base_url, token):
    """The newest profile record and its default profile, as two dicts (empty when not found)."""
    try:
        profiles = get_json(base_url, "/api/v1/profile.json", token)
        rec = (profiles[0] if isinstance(profiles, list) and profiles else profiles) or {}
        store = rec.get("store") or {}
        default = store.get(rec.get("defaultProfile")) or next(iter(store.values()), {})
        return rec, default or {}
    except (urllib.error.URLError, ValueError, AttributeError, TypeError):
        return {}, {}


def nightscout_units(base_url, token, profile_rec, profile):
    """'mmol' or 'mgdl' from status.json (settings.units), then from the profile, else None."""
    try:
        status = get_json(base_url, "/api/v1/status.json", token)
        units = str((status.get("settings") or {}).get("units") or "")
        if units:
            return "mmol" if "mmol" in units.lower() else "mgdl"
    except (urllib.error.URLError, ValueError, AttributeError):
        pass
    units = str(profile_rec.get("units") or profile.get("units") or "")
    if units:
        return "mmol" if "mmol" in units.lower() else "mgdl"
    return None


def choose_time_zone(asked, profile_tz):
    """(tz or None for this computer's, the line that says which time zone the times are in)."""
    if asked:
        if ZoneInfo is None:
            sys.exit("--tz needs Python 3.9 or newer")
        try:
            tz = ZoneInfo(asked)
        except (ZoneInfoNotFoundError, ValueError):
            sys.exit("Unknown time zone " + asked + ". On Windows, first run: python -m pip install tzdata")
        if profile_tz == asked:
            why = "same as your Nightscout profile"
        elif profile_tz:
            why = "set with --tz; your Nightscout profile uses " + profile_tz
        else:
            why = "set with --tz"
        return tz, "Times are shown in the " + asked + " time zone (" + why + ")."
    if profile_tz and ZoneInfo is not None:
        try:
            return ZoneInfo(profile_tz), "Times are shown in the " + profile_tz + " time zone (same as your Nightscout profile)."
        except (ZoneInfoNotFoundError, ValueError):
            local = datetime.now().astimezone().tzname()
            return None, ("Times are shown in this computer's time zone (" + local + "). Your Nightscout profile uses "
                          + profile_tz + ", but Python does not know it. On Windows: python -m pip install tzdata")
    local = datetime.now().astimezone().tzname()
    return None, "Times are shown in this computer's time zone (" + local + ")."


def fetch_records(base_url, token, since, max_records):
    params = {
        "find[openaps.suggested.boost.settings][$exists]": "true",
        "find[created_at][$gte]": since.strftime("%Y-%m-%dT%H:%M:%S.000Z"),
        "count": str(max_records),
    }
    return get_json(base_url, "/api/v1/devicestatus.json", token, params)


# --------------------------------------------------------------------------------------------- formatting

def number(v, min_decimals=0, max_decimals=4):
    """v with at least min_decimals and at most max_decimals, without needless trailing zeros."""
    text = ("%." + str(max_decimals) + "f") % v
    if "." not in text:
        return text
    whole, frac = text.split(".")
    frac = frac.rstrip("0").ljust(min_decimals, "0")
    return whole + ("." + frac if frac else "")


def glucose_unit(key, value, units_hint):
    """The unit a glucose setting was uploaded in: 'mgdl' or 'mmol'."""
    is_offset = SETTINGS[key][3]
    if is_offset:
        # An offset is at most 90 mg/dL (5 mmol/L). In mmol/L a value above that can only be the
        # mg/dL default of a setting that was never changed.
        return "mgdl" if units_hint != "mmol" or value > 90 / MGDL_PER_MMOL else "mmol"
    # Every glucose target is at least 65 mg/dL and at most about 11 mmol/L.
    return "mgdl" if value >= 30 else "mmol"


def to_mgdl(key, value, units_hint):
    return value if glucose_unit(key, value, units_hint) == "mgdl" else value * MGDL_PER_MMOL


def fmt_value(key, value, units_hint, with_unit=True):
    if value is None:
        return "(not set)"
    meta = SETTINGS.get(key)
    if isinstance(value, bool):
        return "on" if value else "off"
    if isinstance(value, str):
        return '"' + value + '"'
    if isinstance(value, (list, dict)):
        return json.dumps(value)
    if meta and meta[1] == "UnitDouble":
        unit = glucose_unit(key, value, units_hint)
        text = number(value, 1 if unit == "mmol" else 0, 2 if unit == "mmol" else 1)
        return text + ((" mmol/L" if unit == "mmol" else " mg/dL") if with_unit else "")
    unit = (meta[2] if meta else None) or ""
    text = number(value, MIN_DECIMALS.get(unit, 0) if isinstance(value, float) else 0)
    return text + ((UNIT_TEXT.get(unit) or KEY_UNIT_TEXT.get(key, "")) if with_unit else "")


def label(key):
    meta = SETTINGS.get(key)
    return (meta[0] if meta else "Setting not on the Boost 6.4.5 screens") + " (" + key + ")"


def fmt_change(key, old, new, units_hint):
    """'X => Y UNIT' with the unit once when both sides share it, else on each side."""
    old_full, new_full = fmt_value(key, old, units_hint), fmt_value(key, new, units_hint)
    old_bare = fmt_value(key, old, units_hint, with_unit=False)
    new_bare = fmt_value(key, new, units_hint, with_unit=False)
    old_suffix, new_suffix = old_full[len(old_bare):], new_full[len(new_bare):]
    if old is not None and new is not None and old_suffix == new_suffix:
        text = old_bare + " => " + new_full
    else:
        text = old_full + " => " + new_full
    meta = SETTINGS.get(key)
    if meta and meta[1] == "UnitDouble" and isinstance(old, (int, float)) and isinstance(new, (int, float)):
        if old_suffix != new_suffix and abs(to_mgdl(key, old, units_hint) - to_mgdl(key, new, units_hint)) < 1:
            text += " (same value, only the upload unit changed)"
    return text


# --------------------------------------------------------------------------------------------- output

def parse_time(text):
    """An ISO 8601 time from Nightscout. Older Pythons read only 3 or 6 digits of fractions."""
    text = text.strip().replace("Z", "+00:00")
    if "." in text:
        head, rest = text.split(".", 1)
        digits = len(rest) - len(rest.lstrip("0123456789"))
        text = head + "." + rest[:digits][:6].ljust(6, "0") + rest[digits:]
    return datetime.fromisoformat(text)


def local_time(created_at, tz):
    try:
        t = parse_time(created_at)
    except ValueError:
        return created_at or "(no time)"
    if t.tzinfo is None:
        t = t.replace(tzinfo=timezone.utc)
    t = t.astimezone(tz) if tz else t.astimezone()
    return t.strftime("%Y-%m-%d %H:%M:%S")


def split_settings(settings):
    values = {k: v for k, v in settings.items() if k != "autoConfigSet"}
    auto = set(settings.get("autoConfigSet") or [])
    return values, auto


def print_full(time_text, hash_text, values, auto, units_hint):
    print("Setting " + time_text + " " + hash_text)
    shown = set()
    for section, keys in SECTIONS:
        lines = []
        for key in keys:
            if key in values:
                shown.add(key)
                mark = "  [set by auto-config]" if key in auto else ""
                lines.append("    " + label(key) + ": " + fmt_value(key, values[key], units_hint) + mark)
        if lines:
            print("  " + section)
            for line in lines:
                print(line)
    other = sorted(k for k in values if k not in shown)
    if other:
        print("  Other (not on the Boost 6.4.5 screens)")
        for key in other:
            print("    " + key + ": " + fmt_value(key, values[key], units_hint))
    print()


def print_change(time_text, hash_text, old_values, old_auto, values, auto, units_hint):
    print("Setting change " + time_text + " " + hash_text)
    order = [k for _, keys in SECTIONS for k in keys]
    keys = order + sorted((set(values) | set(old_values)) - set(order))
    lines = 0
    for key in keys:
        if key not in values and key not in old_values:
            continue
        old, new = old_values.get(key), values.get(key)
        auto_note = ""
        if key in auto and key not in old_auto:
            auto_note = "  [set by auto-config]"
        elif key in old_auto and key not in auto:
            auto_note = "  [no longer the auto-config value]"
        if old != new or type(old) is not type(new):
            print("  " + label(key) + ": " + fmt_change(key, old, new, units_hint) + auto_note)
            lines += 1
        elif auto_note:
            print("  " + label(key) + ": " + fmt_value(key, new, units_hint) + ", unchanged" + auto_note)
            lines += 1
    if not lines:
        print("  (no setting value changed; the hash changed for another reason)")
    print()


def history(records, tz, units_hint):
    """records: oldest first, all from one device."""
    previous = None  # (hash, values, auto)
    for rec in records:
        boost = rec["openaps"]["suggested"]["boost"]
        settings = boost.get("settings") or {}
        hash_text = boost.get("settingsHash") or "(no hash)"
        if previous and previous[0] == hash_text:
            continue  # the same settings again: the 15-minute repeat or the daily resend
        values, auto = split_settings(settings)
        time_text = local_time(rec.get("created_at") or "", tz)
        if previous is None:
            print_full(time_text, hash_text, values, auto, units_hint)
        elif (values, auto) != (previous[1], previous[2]):
            print_change(time_text, hash_text, previous[1], previous[2], values, auto, units_hint)
        previous = (hash_text, values, auto)


def main():
    parser = argparse.ArgumentParser(description="Show the history of the Boost settings stored in Nightscout.")
    parser.add_argument("--url", default=os.environ.get("NS_URL"), help="Nightscout URL (or set NS_URL)")
    parser.add_argument("--token", default=os.environ.get("NS_TOKEN"), help="Nightscout access token (or set NS_TOKEN)")
    parser.add_argument("--days", type=float, default=4, help="how many days to look back (default 4)")
    parser.add_argument("--tz", help="time zone for the times shown, for example Europe/Amsterdam "
                                     "(default: the one of your Nightscout profile, else this computer's)")
    parser.add_argument("--units", choices=["auto", "mgdl", "mmol"], default="auto",
                        help="your glucose units, used only for the Night Mode BG Offset (default: from Nightscout)")
    parser.add_argument("--max-records", type=int, default=2000, help="most device status records to read (default 2000)")
    args = parser.parse_args()

    if not args.url:
        parser.error("give the Nightscout URL with --url or NS_URL")
    since = datetime.now(timezone.utc) - timedelta(days=args.days)
    try:
        records = fetch_records(args.url, args.token, since, args.max_records)
    except urllib.error.HTTPError as e:
        sys.exit("Nightscout answered " + str(e.code) + " " + str(e.reason) + ". Check the URL and the token.")
    except urllib.error.URLError as e:
        sys.exit("Cannot reach Nightscout: " + str(e.reason))

    if not isinstance(records, list):
        sys.exit("Unexpected answer from Nightscout: " + json.dumps(records)[:200])

    profile_rec, profile = nightscout_profile(args.url, args.token)
    units_hint = args.units if args.units != "auto" else nightscout_units(args.url, args.token, profile_rec, profile)
    tz, tz_line = choose_time_zone(args.tz, profile.get("timezone"))
    if len(records) >= args.max_records:
        print("Warning: read the maximum of " + str(args.max_records) + " records; older changes may be missing. "
              "Use --max-records or fewer --days.", file=sys.stderr)
    if not records:
        print("No device status with Boost settings in the last " + number(args.days, 2) + " days.", file=sys.stderr)
        return

    print("Read " + str(len(records)) + " device status records with settings since "
          + local_time(since.isoformat(), tz) + ". Glucose units: " + (units_hint or "unknown") + ".", file=sys.stderr)
    print(tz_line)
    print()

    records.sort(key=lambda r: r.get("created_at") or "")
    by_device = {}
    for rec in records:
        by_device.setdefault(rec.get("device") or "(unknown device)", []).append(rec)
    for device, recs in by_device.items():
        if len(by_device) > 1:
            print("=== Device: " + device + " ===")
        history(recs, tz, units_hint)


if __name__ == "__main__":
    main()
