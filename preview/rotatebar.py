#!/usr/bin/env python3
# CamPort 旋转控制条改稿 v2：半圆放大到与四枚胶囊等宽、去圆钮、指针线 + 5° 刻度
# 注意：Pillow 的 ImageDraw 不做 alpha 混合，半透明元素统一画在独立 overlay 上再合成
import math, os
from PIL import Image, ImageDraw, ImageFont

OUT = os.path.dirname(os.path.abspath(__file__))
S = 4
W, H = 378, 822                       # dp
CAP_W, CAP_H, CAP_GAP = 64, 40, 12
ROW_W = 4 * CAP_W + 3 * CAP_GAP       # 292dp
LEFT = (W - ROW_W) / 2
BTN_CY = H - 28 - CAP_H / 2
BTN_TOP = BTN_CY - CAP_H / 2

CYAN = (53, 198, 212, 255)
WHITE = (230, 237, 243, 255)
LAB = (118, 130, 140, 255)
GREY = (138, 151, 163, 255)
FAN_A = 36
ARC_A = 110
TICK_MIN_A = 120
TICK_MAJ_A = 225
RED = (255, 93, 93, 255)

FS = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
FB = "/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc"


def px(v):
    return int(round(v * S))


def font(size, bold=False):
    return ImageFont.truetype(FB if bold else FS, int(size * S))


def A(c, a):
    return (c[0], c[1], c[2], a)


class Layer:
    def __init__(self, img):
        self.img = img
        self.d = ImageDraw.Draw(img)

    def text(self, txt, x, y, size, color, bold=False, anchor="la"):
        self.d.text((px(x), px(y)), txt, font=font(size, bold), fill=color, anchor=anchor)

    def rrect(self, x0, y0, x1, y1, r, fill=None, outline=None, ow=1.0):
        self.d.rounded_rectangle([px(x0), px(y0), px(x1), px(y1)], radius=px(r), fill=fill,
                                 outline=outline, width=max(1, px(ow)))

    def ellipse(self, x0, y0, x1, y1, fill=None, outline=None, ow=1.0):
        self.d.ellipse([px(x0), px(y0), px(x1), px(y1)], fill=fill, outline=outline,
                       width=max(1, px(ow)))

    def circle(self, x, y, r, fill=None, outline=None, ow=1.7):
        self.ellipse(x - r, y - r, x + r, y + r, fill=fill, outline=outline, ow=ow)

    def line(self, pts, color, w=1.7, cap=True):
        p = [(px(x), px(y)) for x, y in pts]
        self.d.line(p, fill=color, width=max(1, px(w)), joint="curve")
        if cap:
            rr = px(w) / 2
            for x, y in (p[0], p[-1]):
                self.d.ellipse([x - rr, y - rr, x + rr, y + rr], fill=color)

    def arc(self, cx, cy, r, a0, a1, color, w=1.7):
        self.d.arc([px(cx - r), px(cy - r), px(cx + r), px(cy + r)], 180, 360,
                   fill=color, width=max(1, px(w)))


def base():
    img = Image.new("RGBA", (px(W), px(H)), (6, 9, 12, 255))
    d = ImageDraw.Draw(img)
    for i in range(px(H)):
        t = i / px(H)
        d.line([(0, i), (px(W), i)],
               fill=(int(7 + 9 * (1 - t)), int(10 + 12 * (1 - t)), int(13 + 13 * (1 - t)), 255))
    return img


def icon(d, i, x, y, record_on=False):
    if i == 0:                                                 # 相机
        d.rrect(x - 8, y - 5.5, x + 8, y + 6, 2, outline=CYAN, ow=1.7)
        d.rrect(x - 3.4, y - 8.4, x + 3.4, y - 5.2, 1.2, outline=CYAN, ow=1.7)
        d.circle(x, y + 0.3, 3.6, outline=CYAN, ow=1.7)
    elif i == 1:                                               # 录制
        col = RED if record_on else CYAN
        d.circle(x, y, 7.6, outline=col, ow=1.7)
        d.circle(x, y, 3.4, fill=col)
    elif i == 2:                                               # 旋转
        d.rrect(x - 4.4, y - 3.8, x + 4.4, y + 5.2, 1.2, outline=CYAN, ow=1.6)
        d.d.arc([px(x - 8.4), px(y - 8.6), px(x + 8.0), px(y + 7.8)], -142, 218,
                fill=CYAN, width=px(1.6))
    else:                                                      # 设置
        for k, yy in enumerate((-4.4, 0, 4.4)):
            d.line([(x - 7.4, y + yy), (x + 7.4, y + yy)], CYAN, 1.6)
            cx = x + (4.2 if k == 0 else (-4.2 if k == 2 else 1.0))
            d.circle(cx, y + yy, 1.9, fill=CYAN)


def buttons(ov, d, record_on=False):
    for i in range(4):
        x = LEFT + CAP_W / 2 + i * (CAP_W + CAP_GAP)
        ov.rrect(x - CAP_W / 2, BTN_CY - CAP_H / 2, x + CAP_W / 2, BTN_CY + CAP_H / 2, 20,
                 fill=A(RED if record_on else CYAN, 25), outline=RED if record_on else CYAN, ow=1.0)
        icon(d, i, x, BTN_CY, record_on)


def xy(cx, cy, r, a):
    ra = math.radians(a)
    return cx + math.cos(ra) * r, cy - math.sin(ra) * r


def fan(ov, d, cx, cy, r, deg, span, taps, minor=15, show_major_num=True):
    ov.d.chord([px(cx - r), px(cy - r), px(cx + r), px(cy + r)], 180, 360, fill=A(CYAN, FAN_A))
    ov.arc(cx, cy, r, 180, 360, A(CYAN, ARC_A), 1.8)
    ov.line([(cx - r + 10, cy), (cx + r - 10, cy)], A(CYAN, 45), 1.0, cap=False)

    n = int(span // minor)
    for k in range(n + 1):
        v = k * minor
        a = 180 - 180 * v / span
        x1, y1 = xy(cx, cy, r, a)
        major = v in taps
        ln = 12 if major else 5.5
        x2, y2 = xy(cx, cy, r - ln, a)
        ov.line([(x1, y1), (x2, y2)], A(CYAN, TICK_MAJ_A if major else TICK_MIN_A),
                1.5 if major else 1.05, cap=False)
        if major and show_major_num:
            ra = math.radians(a)
            if math.sin(ra) < 0.12:                      # 基线上的两端标签放到线下方
                tx, ty = xy(cx, cy, r - 2, a)
                d.text(f"{int(v)}°", tx, ty + 9, 10, LAB, anchor="mm")
            else:
                tx, ty = xy(cx, cy, r + 12, a)
                tx += math.cos(ra) * 3
                ty -= 1
                d.text(f"{int(v)}°", tx, ty, 10, LAB, anchor="mm")

    # 指针线：圆心 → 弧边
    ex, ey = xy(cx, cy, r, 180 - 180 * deg / span)
    ov.line([(cx, cy), (ex, ey)], A(CYAN, 245), 1.8)
    ov.circle(cx, cy, 2.8, fill=CYAN)


def panel(title, subtitle, mode, deg, record_on=False):
    img = base()
    ov = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d, o = Layer(img), Layer(ov)
    d.text("未连接", 16, 30, 12, (200, 208, 216))

    cx, cy0 = W / 2, H * 0.43
    d.rrect(cx - 34, cy0 - 24, cx + 34, cy0 + 24, 5, outline=(62, 74, 84, 255), ow=2.2)
    d.rrect(cx - 13, cy0 - 33, cx + 13, cy0 - 23, 3, outline=(62, 74, 84, 255), ow=2.2)
    d.circle(cx, cy0, 15, outline=(62, 74, 84, 255), ow=2.2)
    d.text("连接 USB 相机或采集卡", cx, cy0 + 50, 15, (235, 240, 245, 255), bold=True, anchor="ma")
    d.text("插上后自动开始预览", cx, cy0 + 76, 12, (140, 152, 162, 255), anchor="ma")

    if mode == "now":
        r, cy = 74, BTN_TOP - 30
        o.d.chord([px(cx - r), px(cy - r), px(cx + r), px(cy + r)], 180, 360, fill=A(CYAN, FAN_A))
        o.arc(cx, cy, r, 180, 360, A(CYAN, ARC_A), 1.8)
        for i, v in enumerate((0, 90, 180, 270)):
            a = 180 - i * 60
            o.line([xy(cx, cy, r - 7, a), xy(cx, cy, r + 7, a)], A(CYAN, TICK_MAJ_A), 1.0, cap=False)
            tx, ty = xy(cx, cy, r + 17, a)
            d.text(f"{v}°", tx, ty + (9 if math.sin(math.radians(a)) < 0.12 else 1), 10, LAB, anchor="mm")
        o.circle(cx + r, cy, 11, fill=(7, 11, 14, 242), outline=CYAN, ow=1.6)
        o.circle(cx + r, cy, 3.2, fill=CYAN)
        d.text("0°", cx, cy - 34, 26, WHITE, bold=True, anchor="mm")
    else:
        r = ROW_W / 2
        cy = BTN_TOP - 26
        span = 360 if mode == "a" else 270
        taps = [0, 90, 180, 270, 360] if mode == "a" else [0, 90, 180, 270]
        fan(o, d, cx, cy, r, deg, span, taps)
        d.text(f"{int(deg)}°", cx, cy - 40, 26, WHITE, bold=True, anchor="mm")

    buttons(o, d, record_on)
    img = Image.alpha_composite(img, ov).convert("RGB")

    bar = 58
    out = Image.new("RGB", (img.width, img.height + px(bar)), (10, 13, 16))
    out.paste(img, (0, px(bar)))
    dd = ImageDraw.Draw(out)
    dd.text((px(14), px(9)), title, font=font(13, True), fill=(230, 237, 243))
    dd.text((px(14), px(31)), subtitle, font=font(10), fill=(138, 151, 163))
    return out


def main():
    panels = [
        panel("现状 v0.3.14", "半径仅 74dp · 圆钮拖动 · 四档吸附 · 每档 60° 弧距", "now", 0),
        panel("方案 A · 弧面 0–360°", "半圆左右对齐胶囊 · 指针线 + 每 5° 一档 · 四分主刻度", "a", 0),
        panel("方案 B · 弧面 0–270°", "沿用原 0/90/180/270 标注位置 · 同样 5° 一档", "b", 0),
        panel("A · 转 90° 示意", "指针线指向 90°，中心读数同步", "a", 90),
    ]
    gap = px(12)
    Wt = sum(p.width for p in panels) + gap * (len(panels) - 1)
    Ht = max(p.height for p in panels)
    out = Image.new("RGB", (Wt, Ht), (16, 20, 24))
    x = 0
    for p in panels:
        out.paste(p, (x, 0))
        x += p.width + gap
    path = os.path.join(OUT, "05-rotate-bar.png")
    out.save(path)
    print(path, out.size)


if __name__ == "__main__":
    main()
