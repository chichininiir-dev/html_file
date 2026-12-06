#!/usr/bin/env python3
"""Builds the launcher icon and the TV banner from the logo.

Source (replace it to change the icon):  app/src/main/assets/icon.png (falls back to logomeno.png)
Outputs (committed, overwritten by this script):
  app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png   (app list icon)
  app/src/main/res/drawable-xhdpi/banner.png                                  (Android TV home banner, 640x360)

Usage:  pip install pillow   &&   python tools/make_icons.py [path/to/logo.png]
"""
import os, sys
from PIL import Image

root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
assets = os.path.join(root, "app/src/main/assets")
src = sys.argv[1] if len(sys.argv) > 1 else os.path.join(assets, "icon.png")
if not os.path.exists(src):
    src = os.path.join(assets, "logomeno.png")
res = os.path.join(root, "app/src/main/res")
logo = Image.open(src).convert("RGBA")
bbox = logo.getbbox()
if bbox:
    logo = logo.crop(bbox)

def plate(w, h, fill):
    canvas = Image.new("RGBA", (w, h), (255, 255, 255, 255))
    scale = min(w * fill / logo.width, h * fill / logo.height)
    img = logo.resize((max(1, int(logo.width * scale)), max(1, int(logo.height * scale))), Image.LANCZOS)
    canvas.alpha_composite(img, ((w - img.width) // 2, (h - img.height) // 2))
    return canvas.convert("RGB")

for name, size in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
    d = os.path.join(res, "mipmap-" + name)
    os.makedirs(d, exist_ok=True)
    plate(size, size, 0.86).save(os.path.join(d, "ic_launcher.png"))
d = os.path.join(res, "drawable-xhdpi")
os.makedirs(d, exist_ok=True)
plate(640, 360, 0.80).save(os.path.join(d, "banner.png"))
print("icons written under", res)
