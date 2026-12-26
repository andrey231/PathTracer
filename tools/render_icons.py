"""Render project icons and a comparison sheet with Pillow."""

import argparse
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

from PIL import Image, ImageColor, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "build" / "Modrinth"
# Each pair contains the background, frame and lettering for LW and V respectively.
PALETTES = {
    "01": (("#4C707A", "#94B8B3", "#FFF1D1", "#CDE9D5"), ("#546F68", "#ADBF98", "#FFE4AC")),
    "02": (("#D6E4DC", "#99B4AA", "#3B5D60", "#56776B"), ("#F2E3C6", "#CFAF8C", "#895D4C")),
    "03": (("#64627B", "#A9A2BC", "#FFF0D7", "#F8C9B6"), ("#865E60", "#D3A492", "#FFE1B7")),
    "04": (("#D1E2E9", "#8FAEBF", "#385571", "#4A748A"), ("#C4DCE1", "#8DAFB3", "#345E69")),
    "05": (("#425C50", "#809983", "#F6EBC7", "#CFDDA8"), ("#596649", "#ABB286", "#F7E5AC")),
    "06": (("#F1D9C9", "#CCA89C", "#685468", "#895E61"), ("#E2DAE7", "#B6A6BF", "#695977")),
}
# Mirror the right half of each symmetric glyph around the pixel grid center.
L = {(x, y) for y in range(9, 22) for x in range(5, 9 if y < 18 else 12)}
W = set()
for y in range(9, 22):
    inset = max(0, (y - 10) // 4)
    for x in range(12 + inset, 16 + inset):
        W.update([(x, y), (39 - x, y)])
    if 12 <= y <= 18:
        W.update((x, y) for x in range(18, 22))
    if 16 <= y <= 20:
        W.update([(17, y), (22, y)])
    if y == 19:
        W.update([(18, y), (21, y)])

V = set()
for y in range(7, 24):
    inset = (y - 7) // 2
    for x in range(5 + inset, min(10 + inset, 16)):
        V.update([(x, y), (31 - x, y)])


def tint(color, amount):
    target = (255, 249, 226) if amount > 0 else (39, 43, 62)
    return tuple(round(c + (t - c) * abs(amount)) for c, t in zip(ImageColor.getrgb(color), target))


def render(background, border, layers):
    image = Image.new("RGB", (32, 32), background)
    draw = ImageDraw.Draw(image)
    draw.rectangle((0, 0, 31, 31), outline=tint(border, -0.42))
    draw.rectangle((1, 1, 30, 30), outline=border, width=2)
    draw.line([(1, 29), (1, 1), (29, 1)], fill=tint(border, 0.38))
    draw.line([(1, 30), (30, 30), (30, 1)], fill=tint(border, -0.22))
    for color, pixels in layers:
        for x, y in pixels:
            image.putpixel((x, y + 2), tint(color, -0.46))
        for x, y in pixels:
            image.putpixel((x, y + 1), tint(color, -0.23))
        for x, y in pixels:
            highlight = 0.30 if (x, y - 1) not in pixels else 0
            image.putpixel((x, y), tint(color, highlight))
    return image.resize((512, 512), Image.Resampling.NEAREST)


def main(selected):
    variants = OUTPUT / "pastel"
    variants.mkdir(parents=True, exist_ok=True)
    sheet = Image.new("RGB", (960, 744), "#292C32")
    draw = ImageDraw.Draw(sheet)
    font = ImageFont.load_default(size=25)
    with ZipFile(OUTPUT / "LW-VOLT-pastel.zip", "w", ZIP_DEFLATED) as archive:
        for i, (key, ((bg, frame, l, w), (sky, rim, v))) in enumerate(PALETTES.items()):
            x, y = 24 + i % 2 * 472, 24 + i // 2 * 248
            draw.text((x, y + 100), key, fill="white", font=font, anchor="lm")
            icons = [render(bg, frame, [(l, L), (w, W)]), render(sky, rim, [(v, V)])]
            for j, (name, icon) in enumerate(zip(("LuxelWave-LW", "VOLT-V"), icons)):
                path = variants / f"{key}-{name}.png"
                icon.save(path)
                archive.write(path, path.name)
                sheet.paste(icon.resize((192, 192), Image.Resampling.NEAREST), (x + 46 + j * 204, y + 8))
                if key == selected:
                    icon.save(OUTPUT / f"{name}.png")
                    if name == "VOLT-V":
                        icon.save(ROOT / "VOLT" / "pack.png")
    sheet.save(OUTPUT / "LW-VOLT-pastel.png")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--palette", choices=PALETTES, default="04")
    main(parser.parse_args().palette)
