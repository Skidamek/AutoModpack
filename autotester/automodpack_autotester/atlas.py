"""UI atlas: every AutoModpack screen captured at several window shapes, stored for before/after comparison.

Layout only depends on the GUI-scaled size, so each shape is a GUI size rendered at GUI scale 2 (the scale rendered
clients get in options.txt). Shots land in `<atlas dir>/<label>/<target>/<screen>/<size>.png`; set
`AMP_ATLAS_LABEL` (default `latest`) and optionally `AMP_ATLAS_DIR` (default `<repo>/.agents/ui-atlas`).

Each capture also writes `violations.json` next to the shots: widgets off screen, overlapping widgets, and English
copy that does not fit (a button label that would scroll, a page header that gets cut). Only layout breaks fail a run;
copy breaks are listed for review. Translations may still scroll.
"""
from __future__ import annotations

import json
import os
import shutil
import time
from pathlib import Path
from typing import Any

from .bridge import BridgeClient, layout_problems

GUI_SCALE = 2

# (GUI width, GUI height, what real setup produces it)
SIZES: tuple[tuple[int, int, str], ...] = (
    (341, 256, "1024x768 auto scale, 4:3"),
    (427, 240, "smallest: 854x480 window, or 2560x1440 auto scale"),
    (480, 270, "1920x1080 auto scale (most players)"),
    (573, 240, "3440x1440 ultrawide auto scale"),
    (640, 360, "1280x720 at scale 2, 1920x1080 at scale 3"),
    (640, 512, "1280x1024 at scale 2, tall"),
    (960, 540, "1920x1080 at scale 2, roomy"),
)
DEFAULT_SIZE = (640, 360)
MAX_WINDOW = (max(w for w, _, _ in SIZES) * GUI_SCALE, max(h for _, h, _ in SIZES) * GUI_SCALE)

_REPO_ROOT = Path(__file__).resolve().parents[2]


def atlas_root() -> Path:
    return Path(os.environ.get("AMP_ATLAS_DIR") or _REPO_ROOT / ".agents" / "ui-atlas")


def atlas_label() -> str:
    return os.environ.get("AMP_ATLAS_LABEL") or "latest"


def _shot_name(screen: str, width: int, height: int) -> str:
    return f"{screen}__{width}x{height}"


def resize(bridge: BridgeClient, width: int, height: int, *, timeout: float = 10.0) -> None:
    bridge.window(width * GUI_SCALE, height * GUI_SCALE)
    bridge.wait_until(
        lambda g: g.get("screenWidth") == width and g.get("screenHeight") == height,
        timeout=timeout,
        desc=f"GUI size {width}x{height}",
    )


def violations(gui: dict[str, Any]) -> list[str]:
    """Layout and copy rule breaks in one GUI snapshot; other drawn text is not a widget, so the shots cover that."""
    return layout_problems(gui) + copy_problems(gui)


def copy_problems(gui: dict[str, Any]) -> list[str]:
    """English copy that does not fit: scrolling labels and cut headers are the fallback for long translations only."""
    if (gui.get("language") or "en_us") != "en_us":
        return []
    widgets = [e for e in gui.get("buttons") or () if e.get("visible", True)]
    problems = [f"Label {w.get('text')!r} runs {w['labelOverflow']}px past its {w['width']}px button" for w in widgets if int(w.get("labelOverflow") or 0) > 0]
    return problems + [f"Header {text!r} is cut to fit" for text in gui.get("cutText") or ()]


def capture(bridge: BridgeClient, screen: str, *, settle: float = 0.3) -> dict[str, list[str]]:
    """Screenshots the current screen at every atlas size and records its rule breaks, then restores the default size."""
    if bridge.game_dir is None:
        raise RuntimeError("the UI atlas needs a local client")
    report: dict[str, list[str]] = {}
    hard: dict[str, list[str]] = {}
    try:
        for width, height, _ in SIZES:
            resize(bridge, width, height)
            time.sleep(settle)
            bridge.screenshot(_shot_name(screen, width, height))
            gui = bridge.gui()
            size = f"{width}x{height}"
            report[size] = violations(gui)
            if _hard_checked(size) and layout_problems(gui):
                hard[size] = layout_problems(gui)
    finally:
        resize(bridge, *DEFAULT_SIZE)
    (_shots_dir(bridge.game_dir) / f"{screen}__violations.json").write_text(json.dumps(report, indent=1), encoding="utf-8")
    if hard:
        raise AssertionError(f"{screen} breaks layout rules: {hard}")
    return report


# Players run 1920x1080 at auto GUI scale (480x270) or larger; smaller shapes are reported, never failed.
HARD_CHECK_FROM = (480, 270)


def _hard_checked(size: str) -> bool:
    width, height = (int(part) for part in size.split("x"))
    return width >= HARD_CHECK_FROM[0] and height >= HARD_CHECK_FROM[1]


def _shots_dir(game_dir: Path) -> Path:
    return game_dir / "automodpack" / "autotest" / "screenshots"


def collect(game_dir: Path, target_id: str) -> Path:
    """Moves this client's atlas shots into the atlas folder, one directory per screen."""
    out = atlas_root() / atlas_label() / target_id
    shots = _shots_dir(game_dir)
    if not shots.is_dir():
        return out
    for png in shots.glob("*__*x*.png"):
        screen, size = png.stem.rsplit("__", 1)
        dest = out / screen / f"{size}.png"
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(png, dest)
    for report in shots.glob("*__violations.json"):
        dest = out / report.name.rsplit("__", 1)[0] / "violations.json"
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(report, dest)
    write_index()
    return out


def write_index() -> Path:
    """Rewrites `<atlas dir>/index.html`: pick two labels and a size to compare every screen side by side."""
    root = atlas_root()
    manifest: dict[str, dict[str, dict[str, list[str]]]] = {}
    for png in sorted(root.glob("*/*/*/*.png")):
        size, screen, target, label = png.stem, png.parent.name, png.parent.parent.name, png.parent.parent.parent.name
        manifest.setdefault(label, {}).setdefault(target, {}).setdefault(screen, []).append(size)
    problems: dict[str, list[str]] = {}
    for report in root.glob("*/*/*/violations.json"):
        try:
            sizes = json.loads(report.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            continue
        screen_dir = report.parent.relative_to(root).as_posix()
        for size, found in sizes.items():
            if found:
                problems[f"{screen_dir}/{size}"] = found
    root.mkdir(parents=True, exist_ok=True)
    index = root / "index.html"
    index.write_text(_INDEX_HTML.replace("__MANIFEST__", json.dumps(manifest)).replace("__PROBLEMS__", json.dumps(problems)).replace("__SIZES__", json.dumps([f"{w}x{h}" for w, h, _ in SIZES])), encoding="utf-8")
    return index


_INDEX_HTML = """<!doctype html>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>UI Atlas</title>
<style>
:root{--bg:#16181c;--fg:#e8e8e8;--muted:#9aa0a6;--card:#202329;--line:#33373e}
body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.4 system-ui,sans-serif}
header{position:sticky;top:0;background:var(--bg);border-bottom:1px solid var(--line);padding:10px 16px;display:flex;flex-wrap:wrap;gap:10px;align-items:center;z-index:1}
select,input{background:var(--card);color:var(--fg);border:1px solid var(--line);border-radius:6px;padding:4px 6px}
main{padding:16px;display:grid;gap:18px}
section h2{font-size:14px;margin:0 0 6px;color:var(--muted);font-weight:600}
.row{display:grid;gap:8px;grid-template-columns:repeat(auto-fit,minmax(320px,1fr))}
figure{margin:0;background:var(--card);border:1px solid var(--line);border-radius:6px;padding:6px}
figcaption{color:var(--muted);font-size:12px;margin-bottom:4px}
img{width:100%;height:auto;display:block;image-rendering:pixelated;cursor:zoom-in}
.missing{color:var(--muted);padding:40px 0;text-align:center}
.bad{color:#ff6b6b;font-size:12px;margin:4px 0 0;padding-left:16px}
#sum{color:var(--muted)}
</style>
<header>
 <label>A <select id="a"></select></label>
 <label>B <select id="b"></select></label>
 <label>Target <select id="t"></select></label>
 <label>Size <select id="s"></select></label>
 <input id="q" placeholder="filter screens">
 <label><input type="checkbox" id="v"> only rule breaks</label>
 <span id="sum"></span>
</header>
<main id="m"></main>
<script>
const M=__MANIFEST__, P=__PROBLEMS__, SIZES=__SIZES__, $=id=>document.getElementById(id);
const labels=Object.keys(M).sort();
function opts(el,vals,keep){const v=el.value;el.innerHTML=vals.map(x=>`<option>${x}</option>`).join('');if(keep&&vals.includes(v))el.value=v;}
opts($('a'),labels);opts($('b'),['(none)',...labels]);$('b').value=labels.length>1?labels[labels.length-1]:'(none)';
if(labels.length>1)$('a').value=labels.includes('baseline')?'baseline':labels[0];
opts($('s'),['all',...SIZES]);$('s').value='480x270';
function targets(){const t=new Set();for(const l of labels)for(const k in M[l])t.add(k);return [...t].sort();}
opts($('t'),targets());
function render(){
 const a=$('a').value,b=$('b').value==='(none)'?null:$('b').value,t=$('t').value,s=$('s').value,q=$('q').value.toLowerCase();
 const screens=new Set();for(const l of [a,b])if(l&&M[l]&&M[l][t])Object.keys(M[l][t]).forEach(x=>screens.add(x));
 const sizes=s==='all'?SIZES:[s];let html='';const bad=(l,sc,sz)=>P[`${l}/${t}/${sc}/${sz}`]||[];
 const count=l=>l?[...screens].reduce((n,sc)=>n+sizes.reduce((m,sz)=>m+bad(l,sc,sz).length,0),0):0;
 $('sum').textContent=`rule breaks: ${a} ${count(a)}`+(b?`, ${b} ${count(b)}`:'');
 for(const sc of [...screens].sort()){ if(q&&!sc.toLowerCase().includes(q))continue;
  if($('v').checked&&!sizes.some(sz=>bad(a,sc,sz).length||(b&&bad(b,sc,sz).length)))continue;
  html+=`<section><h2>${sc}</h2><div class="row">`;
  for(const sz of sizes)for(const l of [a,b]){ if(!l)continue;
   const has=M[l]?.[t]?.[sc]?.includes(sz);
   html+=`<figure><figcaption>${l} · ${sz}</figcaption>${has?`<a href="${l}/${t}/${sc}/${sz}.png" target="_blank"><img loading="lazy" src="${l}/${t}/${sc}/${sz}.png"></a>`:'<div class="missing">not captured</div>'}${bad(l,sc,sz).length?`<ul class="bad">${bad(l,sc,sz).map(x=>`<li>${x.replace(/</g,'&lt;')}</li>`).join('')}</ul>`:''}</figure>`;}
  html+='</div></section>';}
 $('m').innerHTML=html||'<p class="missing">No screens.</p>';
 try{localStorage.setItem('atlas',JSON.stringify({a,b:$('b').value,t,s,q}))}catch(e){}
}
try{const st=JSON.parse(localStorage.getItem('atlas')||'null');if(st){for(const k of ['a','b','t','s','q'])if(st[k]!==undefined&&[...($(k).options||[])].some(o=>o.value===st[k])||k==='q')$(k).value=st[k]??'';}}catch(e){}
for(const id of ['a','b','t','s','v'])$(id).onchange=render;$('q').oninput=render;render();
</script>
"""
