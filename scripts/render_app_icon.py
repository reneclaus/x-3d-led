# /// script
# requires-python = ">=3.12"
# dependencies = ["resvg-py>=0.2"]
# ///
"""Render the app icon PNGs from the SVG sources in android/app/icon/.

Run after editing either SVG:  uv run scripts/render_app_icon.py

- ic_launcher-adaptive.svg is the 108 dp adaptive-icon canvas (badge scaled into the
  safe zone). Its full-bleed `outerBg` rect becomes the background layer and its
  `badgeGroup` the foreground layer, rendered per density into res/mipmap-*/.
- ic_launcher-playstore.svg is the tighter crop, rendered at 512 x 512 for the
  Play Console listing (Play applies its own rounded mask).
"""

import copy
import xml.etree.ElementTree as ET
from pathlib import Path

import resvg_py

ROOT = Path(__file__).resolve().parent.parent
ICON_DIR = ROOT / "android/app/icon"
RES_DIR = ROOT / "android/app/src/main/res"
SVG_NS = "http://www.w3.org/2000/svg"

# Adaptive-icon layers are 108 dp square.
DENSITIES = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}


def without(tree: ET.ElementTree, element_id: str) -> str:
    """The SVG as a string with the top-level element `element_id` removed."""
    root = copy.deepcopy(tree.getroot())
    matches = [el for el in root if el.get("id") == element_id]
    if len(matches) != 1:
        raise SystemExit(f"expected one top-level #{element_id}, found {len(matches)}")
    root.remove(matches[0])
    return ET.tostring(root, encoding="unicode")


def render(svg: str, size: int, out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(bytes(resvg_py.svg_to_bytes(svg_string=svg, width=size, height=size)))
    print(f"{out.relative_to(ROOT)}  {size}x{size}")


def main() -> None:
    ET.register_namespace("", SVG_NS)
    adaptive = ET.parse(ICON_DIR / "ic_launcher-adaptive.svg")
    background = without(adaptive, "badgeGroup")
    foreground = without(adaptive, "outerBg")
    for density, size in DENSITIES.items():
        render(background, size, RES_DIR / f"mipmap-{density}/ic_launcher_background.png")
        render(foreground, size, RES_DIR / f"mipmap-{density}/ic_launcher_foreground.png")

    playstore = (ICON_DIR / "ic_launcher-playstore.svg").read_text()
    render(playstore, 512, ICON_DIR / "ic_launcher-playstore.png")


if __name__ == "__main__":
    main()
