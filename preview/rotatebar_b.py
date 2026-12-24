#!/usr/bin/env python3
# CamPort 旋转控制条 方案 B（弧面 0–270）细化：每 5° 一根刻度，两种加长策略对比
import math, os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rotatebar import (base, Layer, buttons, xy, A, px, font, CYAN, WHITE, LAB, RED,
                       W, H, ROW_W, BTN_TOP, OUT)
from PIL import Image, ImageDraw

FAN_A = 36
ARC_A = 118


def draw_b(title, sub, deg, minor_step, long_step, main_step, deg_small=3.0, deg_mid=6.5,
           deg_main=12.0):
    img = base()
    ov = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d, o = Layer(img), Layer(ov)
    d.text("未连接", 16, 30, 12, (200, 208, 216))

    cx, cy = W / 2, BTN_TOP - 26
    r = ROW_W / 2
    span = 270.0

    o.d.chord([px(cx - r), px(cy - r), px(cx + r), px(cy + r)], 180, 360, fill=A(CYAN, FAN_A))
    o.arc(cx, cy, r, 180, 360, A(CYAN, ARC_A), 1.8)
    o.line([(cx - r + 12, cy), (cx + r - 12, cy)], A(CYAN, 40), 1.0, cap=False)

    v = 0.0
    while v <= span + 0.01:
        a = 180 - 180 * v / span
        x1, y1 = xy(cx, cy, r, a)
        is_main = abs(v - 0) < 0.01 or abs(v % main_step) < 0.01 or abs(v - span) < 0.01
        is_long = abs(v % long_step) < 0.01
        if is_main:
            ln, w, al = deg_main, 1.5, 225
        elif is_long:
            ln, w, al = deg_mid, 1.15, 170
        else:
            ln, w, al = deg_small, 1.0, 105
        x2, y2 = xy(cx, cy, r - ln, a)
        o.line([(x1, y1), (x2, y2)], A(CYAN, al), w, cap=False)
        if is_main:
            ra = math.radians(a)
            tx, ty = xy(cx, cy, r + 12, a)
            if math.sin(ra) < 0.12:
                d.text(f"{int(v)}°", tx, ty + 9, 10, LAB, anchor="mm")
            else:
                d.text(f"{int(v)}°", tx + math.cos(ra) * 3, ty - 1, 10, LAB, anchor="mm")
        v += minor_step

    ex, ey = xy(cx, cy, r, 180 - 180 * deg / span)
    o.line([(cx, cy), (ex, ey)], A(CYAN, 248), 1.8)
    o.circle(cx, cy, 2.8, fill=CYAN)
    d.text(f"{int(deg)}°", cx, cy - 40, 26, WHITE, bold=True, anchor="mm")

    buttons(o, d)
    img = Image.alpha_composite(img, ov).convert("RGB")

    bar = 58
    out = Image.new("RGB", (img.width, img.height + px(bar)), (10, 13, 16))
    out.paste(img, (0, px(bar)))
    dd = ImageDraw.Draw(out)
    dd.text((px(14), px(9)), title, font=font(13, True), fill=(230, 237, 243))
    dd.text((px(14), px(31)), sub, font=font(10), fill=(138, 151, 163))
    return out


def main():
    panels = [
        draw_b("B1 · 每 5° 短刻度", "5° 短 3dp / 15° 加长 6.5dp / 90° 主刻度带数字", 0, 5, 15, 90),
        draw_b("B2 · 每 5° 短刻度（45° 加长）", "5° 短 3dp / 45° 加长 6.5dp / 90° 主刻度带数字", 0, 5, 45, 90),
        draw_b("B1 · 转到 90°", "指针线 + 读数同步，档位仍是 5° 一档", 90, 5, 15, 90),
        draw_b("B1 · 转到 45°", "细档实测位置示意", 45, 5, 15, 90),
    ]
    gap = px(12)
    Wt = sum(p.width for p in panels) + gap * (len(panels) - 1)
    Ht = max(p.height for p in panels)
    out = Image.new("RGB", (Wt, Ht), (16, 20, 24))
    x = 0
    for p in panels:
        out.paste(p, (x, 0))
        x += p.width + gap
    path = os.path.join(OUT, "06-rotate-bar-b5.png")
    out.save(path)
    print(path, out.size)


if __name__ == "__main__":
    main()
