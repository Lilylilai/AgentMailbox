"""Check the editable SVG masters and copy only the approved print rasters."""
import hashlib
import json
import shutil
import sys
from pathlib import Path

destination = Path(sys.argv[1])
stickers = Path("design/original-stickers-v0.1/print-v1")
frames = Path("design/original-borders-v0.1")
def verify(path, digest):
    if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise ValueError(f"Artwork changed: {path}")
def include(path):
    (destination / path.parent).mkdir(parents=True,exist_ok=True)
    shutil.copyfile(path, destination / path)
for folder in (stickers,frames):
    include(folder / "manifest.json")
items = json.loads((stickers / "manifest.json").read_text())["assets"]
if len({x["asset_id"] for x in items}) != 16:
    raise ValueError("Sticker catalog")
for asset in items:
    verify(stickers / asset["master"], asset["master_sha256"])
    if sorted(x["width_dots"] for x in asset["rasters"]) != [96,144,192]:
        raise ValueError(asset["name"])
    for image in asset["rasters"]:
        path = stickers / image["path"]
        verify(path, image["png_sha256"])
        include(path)
locked = json.loads(Path("tools/borders.json").read_text())
borders = json.loads((frames / "manifest.json").read_text())["borders"]
if len({x["border_id"] for x in borders}) != 6:
    raise ValueError("Border catalog")
for border in borders:
    for piece in border["components"].values():
        for key in ("thermal_svg", "selector_svg", "thermal_png"):
            verify(frames / piece[key], locked[piece[key]])
        include(frames / piece["thermal_png"])
print("Verified 16 stickers and 6 modular borders")
