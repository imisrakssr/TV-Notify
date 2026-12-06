"""Draws the launcher icons, the Android TV banner and the small notification chime (so the repo holds no binaries)."""
import math, os, struct, sys, wave
from PIL import Image, ImageDraw, ImageFont

RES = sys.argv[1]
ACCENT = (76, 194, 255, 255)
FONTS = ["/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
         "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf"]


def font(size):
    for f in FONTS:
        if os.path.exists(f):
            return ImageFont.truetype(f, size)
    return ImageFont.load_default(size=size)


def grad(w, h, top=(22, 30, 44), bottom=(8, 10, 16)):
    img = Image.new("RGBA", (w, h))
    d = ImageDraw.Draw(img)
    for y in range(h):
        t = y / max(1, h - 1)
        d.line([(0, y), (w, y)], fill=tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3)) + (255,))
    return img


def mark(d, cx, cy, s):
    """A TV outline with a small notification toast in its top-right corner."""
    w, h = s, s * 0.66
    x0, y0 = cx - w / 2, cy - h / 2
    lw = max(2, int(s * .06))
    d.rounded_rectangle([x0, y0, x0 + w, y0 + h], radius=s * .1, outline=(235, 240, 248, 255), width=lw)
    d.line([(cx - s * .16, y0 + h + s * .1), (cx + s * .16, y0 + h + s * .1)], fill=(235, 240, 248, 255), width=lw)
    # toast card
    tx0, ty0 = x0 + w * .44, y0 + h * .16
    d.rounded_rectangle([tx0, ty0, x0 + w * .9, y0 + h * .48], radius=s * .05, fill=ACCENT)
    d.ellipse([tx0 + s * .04, ty0 + s * .05, tx0 + s * .11, ty0 + s * .12], fill=(255, 255, 255, 255))
    d.line([(tx0 + s * .14, ty0 + s * .07), (x0 + w * .84, ty0 + s * .07)], fill=(255, 255, 255, 255), width=max(1, int(s * .03)))
    d.line([(tx0 + s * .14, ty0 + s * .13), (x0 + w * .76, ty0 + s * .13)], fill=(255, 255, 255, 200), width=max(1, int(s * .03)))


def icon(px, round_):
    big = px * 4
    img = grad(big, big)
    d = ImageDraw.Draw(img)
    mark(d, big / 2, big * .46, big * .62)
    mask = Image.new("L", (big, big), 0)
    md = ImageDraw.Draw(mask)
    if round_:
        md.ellipse([0, 0, big, big], fill=255)
    else:
        md.rounded_rectangle([0, 0, big, big], radius=big * .22, fill=255)
    img.putalpha(mask)
    return img.resize((px, px), Image.LANCZOS)


for dens, px in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
    out = os.path.join(RES, "mipmap-" + dens)
    os.makedirs(out, exist_ok=True)
    icon(px, False).save(os.path.join(out, "ic_launcher.png"))
    icon(px, True).save(os.path.join(out, "ic_launcher_round.png"))

# TV banner 320x180 (xhdpi)
W, H = 320 * 3, 180 * 3
b = grad(W, H)
d = ImageDraw.Draw(b)
mark(d, W * .22, H * .48, H * .55)
d.text((W * .40, H * .28), "TV Notify", font=font(int(H * .16)), fill=(255, 255, 255, 255))
d.text((W * .405, H * .56), "Phone alerts on your TV", font=font(int(H * .062)), fill=ACCENT)
out = os.path.join(RES, "drawable-xhdpi")
os.makedirs(out, exist_ok=True)
b.convert("RGB").resize((320, 180), Image.LANCZOS).save(os.path.join(out, "tv_banner.png"))

# Soft two-note chime (E6 → B6), 0.45 s, 22.05 kHz mono
out = os.path.join(RES, "raw")
os.makedirs(out, exist_ok=True)
rate, frames = 22050, []
for i in range(int(rate * .45)):
    t = i / rate
    v = 0.0
    for start, f in ((0.0, 1318.5), (0.11, 1975.5)):
        if t >= start:
            tt = t - start
            v += math.sin(2 * math.pi * f * tt) * math.exp(-tt * 9) * min(1, tt * 400)
    frames.append(struct.pack("<h", int(max(-1, min(1, v * .35)) * 32767)))
with wave.open(os.path.join(out, "chime.wav"), "wb") as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate); w.writeframes(b"".join(frames))
print("icons + banner + chime done")
