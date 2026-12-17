"""Builds the Boost settings map page.

Usage: python3 build.py            writes boost_settings_map.html at the top of the repository
       python3 build.py --check    fails when that page is not what the build gives now

Run it after any change to _docs/advanced-settings.md, annotations.py or template.html.

Default, range, "what it does" and "effect on dosing" come from _docs/advanced-settings.md.
The stage, the direction of the insulin change, the dose arithmetic and the likely outcome come
from annotations.py. The build stops when a setting in the reference has no annotation, or an
annotation names a setting the reference does not have, so the two cannot drift apart.
"""
import sys
from html import escape
from pathlib import Path

from annotations import BASIC, TRIO_ORDER, A

HERE = Path(__file__).resolve().parent
REFERENCE = HERE.parents[1] / "_docs" / "advanced-settings.md"
PAGE = HERE.parents[1] / "boost_settings_map.html"
BASIC_SCREEN = "Boost main screen"
# The second heading is a sub-screen with the same title as the screen that holds it.
NESTED = "Advanced Settings (inside the Boost advanced screen)"

# Presentation order. It follows the dose from "is Boost on" to delivery; the code does not run
# these as separate steps.
STAGES = [
    ("gate", "When Boost and SMBs can run",
     "Boost doses go only while Boost is active, and SMBs only when they are allowed. Night mode and temp targets act here."),
    ("sens", "Sensitivity and targets",
     "How far one unit is taken to lower glucose, and the glucose aimed for. Every dose worked out later uses both."),
    ("exercise", "Exercise and activity",
     "Steps and heart rate change the profile percentage. After exercise, recovery raises the target and shrinks doses for a while."),
    ("base", "Base SMB size",
     "The base dose, sized by the Boost tiers from oref's insulin need."),
    ("meal", "Meal doses (V6)",
     "V6 watches a rise, confirms a meal and sizes the meal doses from its insulin budget."),
    ("limits", "Caps and limits",
     "Ceilings on whatever the earlier steps asked for: insulin on board, one dose, SMBs over an hour and the temp basal rate."),
    ("delivery", "How doses are delivered",
     "Bolus or temp basal, one dose or two parts, the gap between SMBs and how often the loop runs."),
    ("info", "No effect on dosing",
     "These are in the app, but they change nothing in the dose."),
]
WHAT = {"size": "Dose size", "timing": "Timing", "when": "When it runs"}
DIRECTION = {"more": "more insulin", "less": "less insulin", "either": "can go either way",
             "none": "no change to the dose"}
ARROW = {
    "more": '<path d="M12 4l7 8h-4.5v8h-5v-8H5z"/>',
    "less": '<path d="M12 20l7-8h-4.5V4h-5v8H5z"/>',
    "either": '<path d="M12 2l5 6h-3.2v8H17l-5 6-5-6h3.2V8H7z"/>',
    "none": '<path d="M5 10.5h14v3H5z"/>',
}


def reference_rows():
    """Yields (screen, name, default, range, does, effect) for each five-column table row."""
    screen = None
    for line in REFERENCE.read_text(encoding="utf-8").splitlines():
        if line.startswith("## "):
            screen = line[3:].strip()
        if not line.startswith("|") or line.startswith("|---"):
            continue
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        # The exercise-type table has four columns and is not a list of settings.
        if len(cells) == 5 and cells[0] != "Setting":
            yield (screen, *cells)


def lead(range_text, up):
    """The words before the arrow: what the user does to get the stated direction."""
    if up == "none":
        return ""
    if range_text == "On/off":
        return "On"
    if range_text == "HH:mm":
        return "Later"
    if range_text in ("", "Opens a screen"):
        return "Using it"
    return "Higher"


def tile(s):
    chips = "".join(f'<li>{WHAT[w]}</li>' for w in s["what"])
    lead_text = lead(s["range"], s["up"])
    direction = f'{lead_text} → {DIRECTION[s["up"]]}' if lead_text else DIRECTION[s["up"]].capitalize()
    facts = " · ".join(escape(x) for x in (
        s["screen"],
        f'Default {s["default"]}' if s["default"] not in ("", "–") else "",
        f'Range {s["range"]}' if s["range"] not in ("", "On/off", "HH:mm", "Opens a screen") else "",
    ) if x)
    search = escape(" ".join((s["name"], s["screen"], s["maths"], s["outcome"])).lower(), quote=True)
    return f"""<article class="tile {s['up']}" data-up="{s['up']}" data-screen="{escape(s['screen'], quote=True)}" data-text="{search}">
<svg class="badge" viewBox="0 0 24 24" aria-hidden="true">{ARROW[s['up']]}</svg>
<div class="body">
<h3>{escape(s['name'])}</h3>
<p class="facts">{facts}</p>
<p class="dir">{escape(direction)}</p>
<ul class="chips">{chips}</ul>
<p class="maths">{escape(s['maths'])}</p>
<p class="outcome"><span class="label">Likely outcome</span> {escape(s['outcome'])}</p>
<details><summary>What it does</summary><p>{escape(s['does'])}</p><p>{escape(s['effect'])}</p></details>
</div>
</article>"""


def main(check):
    rows = list(reference_rows())
    names = [r[1] for r in rows]
    missing = [n for n in names if n not in A]
    extra = [n for n in A if n not in names]
    assert not missing and not extra, f"no annotation for {missing}; not in the reference: {extra}"

    settings = [dict(b, screen=BASIC_SCREEN) for b in BASIC]
    settings += [dict(A[name], name=name, default=default, range=rng, does=does, effect=effect,
                      screen="Advanced Settings › Advanced Settings" if screen == NESTED else screen.replace(": ", " › "))
                 for screen, name, default, rng, does, effect in rows]
    screens = list(dict.fromkeys(s["screen"] for s in settings))
    unknown = set(TRIO_ORDER) - {s["name"] for s in settings}
    assert not unknown and len(set(TRIO_ORDER)) == len(TRIO_ORDER), f"TRIO_ORDER: not a setting {unknown}, or a name twice"
    settings.sort(key=lambda s: TRIO_ORDER.index(s["name"]) if s["name"] in TRIO_ORDER else len(TRIO_ORDER))

    lost = [s["name"] for s in settings if s["stage"] not in [key for key, _, _ in STAGES]]
    assert not lost, f"stage not in STAGES: {lost}"
    pipe, sections = [], []
    for number, (key, title, text) in enumerate(STAGES, 1):
        mine = [s for s in settings if s["stage"] == key]
        step = "" if key == "info" else f'<span class="num">{number}</span>'
        pipe.append(f'<li><a href="#{key}">{step}<span class="q">{title}</span>'
                    f'<span class="count">{len(mine)} settings</span></a></li>')
        sections.append(f'<section class="stage" id="{key}"><header>{step}<div><h2>{title}</h2><p>{text}</p></div></header>'
                        f'<div class="tiles">{"".join(tile(s) for s in mine)}</div></section>')

    page = (HERE / "template.html").read_text(encoding="utf-8")
    page = page.replace("<!--PIPE-->", "".join(pipe))
    page = page.replace("<!--SCREENS-->", "".join(f"<option>{escape(s)}</option>" for s in screens))
    page = page.replace("<!--SECTIONS-->", "".join(sections))
    page = page.replace("<!--TOTAL-->", str(len(settings)))
    if check:
        assert PAGE.read_text(encoding="utf-8") == page, f"{PAGE.name} is stale: run build.py"
    else:
        PAGE.write_text(page, encoding="utf-8")
    print(f"{len(settings)} settings ({len(BASIC)} basic, {len(rows)} advanced) -> {PAGE.name}")


if __name__ == "__main__":
    main("--check" in sys.argv)
