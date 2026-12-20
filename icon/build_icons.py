"""Writes SI Camera's app icons: iOS 1024 (full bleed, opaque) and Android mipmaps."""
import os, subprocess, sys
sys.path.insert(0, os.path.dirname(__file__))
import icons
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
t = next(x for x in icons.TOOLS if x[0] == "si-camera")
os.makedirs(os.path.join(HERE, "out"), exist_ok=True)
svgs = {"full": icons.full_svg(t), "small": icons.small_svg(t), "ios": icons.ios_svg(t)}
for k, v in svgs.items():
    open(os.path.join(HERE, f"si-camera-{k}.svg"), "w").write(v)
def render(kind, out, size):
    subprocess.check_call(["node", os.path.join(HERE, "render.js"), os.path.join(HERE, f"si-camera-{kind}.svg"), out, str(size)])
render("ios", os.path.join(ROOT, "ios/SICamera/Assets.xcassets/AppIcon.appiconset/icon-1024.png"), 1024)
for d, px in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
    folder = os.path.join(ROOT, f"android/app/src/main/res/mipmap-{d}"); os.makedirs(folder, exist_ok=True)
    render("small", os.path.join(folder, "ic_launcher.png"), px)
render("full", os.path.join(HERE, "out/si-camera-256.png"), 256)
print("icons ok")
