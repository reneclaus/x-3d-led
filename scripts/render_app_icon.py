# /// script
# requires-python = ">=3.12"
# dependencies = ["resvg-py>=0.2"]
# ///
"""Render the 512 x 512 Play Store icon from android/app/icon/ic_launcher-playstore.svg.

Run after editing that SVG:  uv run scripts/render_app_icon.py

The launcher icon itself needs no rendering: res/drawable/ic_launcher_{background,
foreground}.xml are VectorDrawables of ic_launcher-adaptive.svg (supplied by the
designer, split at the SVG's full-bleed `outerBg` rect).
"""

from pathlib import Path

import resvg_py

ICON_DIR = Path(__file__).resolve().parent.parent / "android/app/icon"


def main() -> None:
    svg = ICON_DIR / "ic_launcher-playstore.svg"
    out = ICON_DIR / "ic_launcher-playstore.png"
    out.write_bytes(bytes(resvg_py.svg_to_bytes(svg_path=str(svg), width=512, height=512)))
    print(out)


if __name__ == "__main__":
    main()
