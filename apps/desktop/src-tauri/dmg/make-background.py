#!/usr/bin/env python3
"""The macOS installer window's background (tauri.conf.json > bundle >
macOS > dmg). Run from anywhere with Pillow installed; macOS's `tiffutil`
packs the 1x and 2x images into one background.tiff so Retina screens get
the sharp one.

    python3 apps/desktop/src-tauri/dmg/make-background.py

Layout (points, 660 x 440 window), to match tauri.conf.json:
  app icon centre (180, 200), Applications link centre (480, 200).

Everything that matters sits in the top ~320 points: Finder takes the
title bar out of the window's height, plus the tab bar and path bar when
someone has those switched on (a global Finder setting a DMG can't change).

Finder draws the icon labels itself, white in Dark Mode and black in Light
Mode, and the DMG can't change that. So the icons sit on a mid-tone glass
card (about 18% luminance), where both colours stay readable (~4.5:1).
"""
import subprocess
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
SPACE = REPO / "apps/desktop/ui/public/space.webp"  # Gemini mark painted out
LOGO = REPO / "docs/brand/logo-1024.png"
FONT = "/System/Library/Fonts/SFNS.ttf"

W, H = 660, 440
APP, APPS = (180, 200), (480, 200)
CARD = (70, 112, 590, 316)


def font(size: int, weight: str):
    f = ImageFont.truetype(FONT, size)
    try:
        f.set_variation_by_name(weight)
    except Exception:
        pass
    return f


def cover(img: Image.Image, w: int, h: int) -> Image.Image:
    """Scale to fill w x h, cropped around the middle."""
    s = max(w / img.width, h / img.height)
    img = img.resize((round(img.width * s), round(img.height * s)), Image.LANCZOS)
    x, y = (img.width - w) // 2, (img.height - h) // 2
    return img.crop((x, y, x + w, y + h))


def draw(scale: int) -> Image.Image:
    w, h = W * scale, H * scale
    s = lambda v: round(v * scale)  # noqa: E731
    sky = cover(Image.open(SPACE).convert("RGB"), w, h)
    # A little darker, so the white title reads.
    sky = Image.blend(sky, Image.new("RGB", sky.size, (4, 8, 14)), 0.25)

    # The glass card: the sky behind it blurred and lifted to a mid tone.
    box = tuple(s(v) for v in CARD)
    glass = sky.crop(box).filter(ImageFilter.GaussianBlur(s(18)))
    glass = Image.blend(glass, Image.new("RGB", glass.size, (118, 130, 146)), 0.78)
    mask = Image.new("L", glass.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, *glass.size), s(22), fill=255)
    sky.paste(glass, box[:2], mask)

    d = ImageDraw.Draw(sky, "RGBA")
    d.rounded_rectangle(box, s(22), outline=(255, 255, 255, 70), width=max(1, s(1)))

    # Logo and name, as-is (the logo is never redrawn; only resized and rounded).
    lsz = s(34)
    logo = Image.open(LOGO).convert("RGB").resize((lsz, lsz), Image.LANCZOS)
    lmask = Image.new("L", (lsz, lsz), 0)
    ImageDraw.Draw(lmask).rounded_rectangle((0, 0, lsz, lsz), s(8), fill=255)
    title = "my-domain"
    tf = font(s(26), "Semibold")
    tw = d.textlength(title, font=tf)
    gap = s(10)
    x0 = (w - (lsz + gap + tw)) / 2
    sky.paste(logo, (round(x0), s(22)), lmask)
    d.text((x0 + lsz + gap, s(39)), title, font=tf, fill=(244, 247, 250), anchor="lm")

    sub = "Drag my-domain into Applications to install it"
    d.text((w / 2, s(80)), sub, font=font(s(14), "Regular"), fill=(214, 222, 230), anchor="mm")

    # The arrow between the two icons.
    y = s(APP[1])
    x1, x2 = s(APP[0] + 82), s(APPS[0] - 82)
    col = (255, 255, 255, 230)
    lw = max(2, s(2.5))
    d.line((x1, y, x2, y), fill=col, width=lw)
    hd = s(11)
    d.line((x2 - hd, y - hd, x2, y), fill=col, width=lw)
    d.line((x2 - hd, y + hd, x2, y), fill=col, width=lw)
    return sky


def main() -> None:
    one, two = HERE / "background.png", HERE / "background@2x.png"
    draw(1).save(one)
    draw(2).save(two)
    out = HERE / "background.tiff"
    subprocess.run(["tiffutil", "-cathidpicheck", str(one), str(two), "-out", str(out)], check=True)
    one.unlink()
    two.unlink()
    print(out)


if __name__ == "__main__":
    main()
