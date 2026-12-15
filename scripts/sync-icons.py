#!/usr/bin/env python3
"""Regenerate the desktop icon list and Android vectors from assets/icons, or verify with --check."""

import argparse
import json
import re
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "mobile/android/app/src/main"
ICONS = ROOT / "assets/icons"
REGISTRY = ANDROID / "java/dev/sillyplayer/ui/Icons.kt"


def path_data(element):
    kind = element.tag.split("}")[-1]
    a = element.attrib
    if kind == "path":
        return a["d"]
    if kind == "line":
        return f'M{a["x1"]},{a["y1"]}L{a["x2"]},{a["y2"]}'
    if kind in ("polygon", "polyline"):
        return "M" + ",".join(a["points"].split()) + ("z" if kind == "polygon" else "")
    if kind == "circle":
        x, y, r = (float(a[k]) for k in ("cx", "cy", "r"))
        return f"M{x-r},{y}a{r},{r} 0,1 0,{2*r},0a{r},{r} 0,1 0,{-2*r},0"
    if kind == "rect":
        x, y = float(a.get("x", 0)), float(a.get("y", 0))
        w, h = float(a["width"]), float(a["height"])
        r = min(float(a.get("rx", a.get("ry", 0))), w / 2, h / 2)
        if r <= 0:
            return f"M{x},{y}h{w}v{h}h{-w}z"
        return (f"M{x+r},{y}h{w-2*r}q{r},0 {r},{r}v{h-2*r}q0,{r} {-r},{r}"
                f"h{-w+2*r}q{-r},0 {-r},{-r}v{-h+2*r}q0,{-r} {r},{-r}z")
    raise ValueError(f"Unsupported icon shape {kind}")


def vector(source):
    svg = ET.parse(source).getroot()
    if svg.get("viewBox") != "0 0 24 24" or svg.get("stroke-width") != "2":
        raise ValueError(f"Expected 24x24 icon with a 2px stroke in {source}")
    result = ET.Element("vector", {
        "xmlns:android": "http://schemas.android.com/apk/res/android",
        "android:width": "24dp", "android:height": "24dp",
        "android:viewportWidth": "24", "android:viewportHeight": "24",
    })
    for shape in svg:
        filled = shape.get("fill", svg.get("fill")) == "currentColor"
        ET.SubElement(result, "path", {
            "android:strokeColor": "#ff000000", "android:strokeWidth": "2",
            "android:strokeLineCap": "round", "android:strokeLineJoin": "round",
            "android:fillColor": "#ff000000" if filled else "@android:color/transparent",
            "android:pathData": path_data(shape),
        })
    return ET.tostring(result, encoding="unicode").replace(" />", "/>") + "\n"


def check_references(actions):
    icons = {svg.stem for svg in ICONS.glob("*.svg")}
    for path in [*(ROOT / "qml").glob("*.qml"), *REGISTRY.parent.glob("*.kt")]:
        source = path.read_text()
        for name in re.findall(r'(?:\bglyph:|\bicon\s*=|(?:IconAction|Glyph)\()\s*"([\w-]+)"', source):
            if name not in icons:
                raise ValueError(f"{path.name} refers to missing icon {name}")
        # catch ternary icon expressions in QML like glyph: cond ? "a" : "b"
        for a, b in re.findall(r'\bglyph:[^;\n]*\?\s*"([\w-]+)"\s*:\s*"([\w-]+)"', source):
            for name in (a, b):
                if name and name not in icons:
                    raise ValueError(f"{path.name} refers to missing icon {name}")
        # catch single and ternary menu label keys across QML and kotlin
        for key in re.findall(r'(?:labelKey:|MenuIcons\.glyphs\[|(?:ActionMenuItem|menuIcon|menuIcons\.getValue)\(|menuIcons\[|CollectionAction\(\s*key\s*=)\s*"([\w.]+)"', source):
            if key not in actions:
                raise ValueError(f"{path.name} needs a menu icon for {key}")
        for a, b in re.findall(r'(?:labelKey:|ActionMenuItem\(|CollectionAction\(\s*key\s*=)[^;\n]*?(?:\?|else)\s*"([\w.]+)"[^;\n]*?(?::|else)\s*"([\w.]+)"', source):
            for key in (a, b):
                if key not in actions:
                    raise ValueError(f"{path.name} needs a menu icon for {key}")
        for a, b in re.findall(r'(?:ActionMenuItem\(|CollectionAction\(\s*key\s*=)\s*if\s*\([^)]*\)\s*"([\w.]+)"\s*else\s*"([\w.]+)"', source):
            for key in (a, b):
                if key not in actions:
                    raise ValueError(f"{path.name} needs a menu icon for {key}")


# handwritten android status-bar icon not generated from assets/icons
KEEP_DRAWABLES = {"ic_notification.xml"}


def outputs():
    files = []
    entries = []
    expected_drawables = set(KEEP_DRAWABLES)
    for svg in sorted(ICONS.glob("*.svg"), key=lambda path: path.stem):
        resource = "ic_" + svg.stem.replace("-", "_")
        expected_drawables.add(f"{resource}.xml")
        yield ANDROID / f"res/drawable/{resource}.xml", vector(svg)
        entries.append(f'        "{svg.stem}" to R.drawable.{resource},\n')
        files.append(f"  <file>assets/icons/{svg.name}</file>\n")
    for existing in sorted((ANDROID / "res/drawable").glob("ic_*.xml")):
        if existing.name not in expected_drawables:
            yield existing, None

    qrc = ROOT / "assets.qrc"
    text = qrc.read_text()
    first = text.index("  <file>assets/icons/")
    last = text.index("\n", text.rindex("  <file>assets/icons/")) + 1
    yield qrc, text[:first] + "".join(files) + text[last:]
    labels = json.loads((ROOT / "i18n/en.json").read_text())
    menu = (ROOT / "qml/MenuIcons.js").read_text()
    actions = json.loads(menu[menu.index("{"):menu.rindex("}") + 1])
    check_references(actions)
    entries.append("    )\n\ninternal val menuIcons =\n    mapOf(\n")
    for key, name in actions.items():
        if key not in labels or not (ICONS / f"{name}.svg").is_file():
            raise ValueError(f"Missing menu label or icon: {key} -> {name}")
        entries.append(f'        "{key}" to "{name}",\n')

    text = REGISTRY.read_text()
    marker = "private val icons =\n    mapOf(\n"
    first = text.index(marker) + len(marker)
    last = text.index("    )\n\n@Composable", first)
    yield REGISTRY, text[:first] + "".join(entries) + text[last:]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    changed = False
    for path, data in outputs():
        if data is None:
            changed = True
            print(f"remove {path.relative_to(ROOT)}")
            if not args.check:
                path.unlink()
            continue
        if path.exists() and path.read_text() == data:
            continue
        changed = True
        print(path.relative_to(ROOT))
        if not args.check:
            path.write_text(data)
    if changed and args.check:
        raise SystemExit("Run python3 scripts/sync-icons.py to refresh shared icons")


if __name__ == "__main__":
    main()
