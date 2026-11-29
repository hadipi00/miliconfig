#!/usr/bin/env python3
"""Generate MiliConfig brand assets from the brand palette.

NOTE: the master spec requires the *supplied shield logo* — which was not present
in upload/. These assets are a clean hand-drawn shield placeholder in the exact
brand palette; replace assets/logo.svg + rerun this script when the real logo arrives.
Outputs:
  assets/logo.svg, assets/logo-192.png
  android/app/src/main/res/mipmap-*/ic_launcher.png (48..192)
  windows/MiliConfig.App/Assets/app.ico (16..256)
"""
import os, math
from PIL import Image, ImageDraw

ROOT = "/home/z/my-project/MiliConfig"
LIME = (183, 227, 74, 255)      # #B7E34A
BG = (8, 15, 11, 255)           # #080F0B
DARKGREEN = (38, 61, 27, 255)   # #263D1B

def shield_points(cx, cy, w, h, n=48):
    """Parametric classic shield outline (width w, height h centered at cx,cy)."""
    pts = []
    hw, top, bot = w / 2.0, cy - h / 2.0, cy + h / 2.0
    mid = top + 0.42 * h
    # top edge left->right
    for i in range(n // 4):
        x = cx - hw + (2 * hw) * i / (n // 4 - 1)
        pts.append((x, top))
    # right side straight then curve to bottom point
    for i in range(n // 4):
        t = i / (n // 4 - 1)
        x = cx + hw * math.cos((math.pi / 2) * t)  # quarter arc
        y = mid + (bot - mid) * math.sin((math.pi / 2) * t) ** 1.15
        pts.append((x, y))
    # bottom point -> left side mirrored
    for i in range(n // 4):
        t = i / (n // 4 - 1)
        x = cx - hw * math.cos((math.pi / 2) * (1 - t))
        y = mid + (bot - mid) * math.sin((math.pi / 2) * (1 - t)) ** 1.15
        pts.append((x, y))
    return pts

def render(size):
    S = 4  # supersample
    px = size * S
    img = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    rad = int(px * 0.22)
    # rounded dark background
    d.rounded_rectangle([0, 0, px - 1, px - 1], radius=rad, fill=BG)
    # subtle radial glow (concentric alpha circles)
    for i in range(6, 0, -1):
        r = int(px * 0.44 * i / 6)
        alpha = int(26 * (1 - i / 7))
        d.ellipse([px/2 - r, px/2 - r, px/2 + r, px/2 + r],
                  fill=(183, 227, 74, alpha))
    # shield outlines (outer lime, inner dark green)
    ow = int(px * 0.055)
    outer = shield_points(px/2, px*0.52, px*0.56, px*0.64)
    d.line(outer + [outer[0]], fill=LIME, width=ow, joint="curve")
    for (x, y) in [outer[0], outer[len(outer)//4], outer[len(outer)//2]]:
        r = ow/2
        d.ellipse([x-r, y-r, x+r, y+r], fill=LIME)
    inner = shield_points(px/2, px*0.53, px*0.38, px*0.44)
    d.line(inner + [inner[0]], fill=DARKGREEN, width=int(px*0.03), joint="curve")
    # keyhole-free minimal center: lime dot
    r = px*0.045
    d.ellipse([px/2-r, px*0.47-r, px/2+r, px*0.47+r], fill=LIME)
    return img.resize((size, size), Image.LANCZOS)

def main():
    os.makedirs(f"{ROOT}/assets", exist_ok=True)
    render(192).save(f"{ROOT}/assets/logo-192.png")
    # android mipmaps
    mips = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for dpi, s in mips.items():
        p = f"{ROOT}/android/app/src/main/res/mipmap-{dpi}"
        os.makedirs(p, exist_ok=True)
        render(s).save(f"{p}/ic_launcher.png")
    # windows ico
    ico_path = f"{ROOT}/windows/MiliConfig.App/Assets/app.ico"
    os.makedirs(os.path.dirname(ico_path), exist_ok=True)
    imgs = [render(s) for s in (16, 24, 32, 48, 64, 128, 256)]
    imgs[-1].save(ico_path, format="ICO", sizes=[(s, s) for s in (16, 24, 32, 48, 64, 128, 256)],
                  append_images=imgs[:-1])
    print("brand assets written")

if __name__ == "__main__":
    main()
