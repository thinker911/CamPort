#!/usr/bin/env python3
# CamPort 胶囊栏改稿预览（矢量绘制，4x 超采样）
import math, os
from PIL import Image, ImageDraw, ImageFont

OUT = os.path.dirname(os.path.abspath(__file__))
S = 4
CYAN = (53, 198, 212)
WHITE = (230, 237, 243)
GREY = (138, 151, 163)
DIM = (118, 130, 140)
FS = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
FB = "/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc"


def px(v):
    return int(round(v * S))


def font(size, bold=False):
    return ImageFont.truetype(FB if bold else FS, int(size * S))


def label(d, text, x, y, size=11, color=GREY, bold=False, anchor="la"):
    d.text((px(x), px(y)), text, font=font(size, bold), fill=color, anchor=anchor)


def capsule(d, cx, cy, w, h, r, fill=(53, 198, 212, 20), outline=CYAN, ow=1.0):
    d.rounded_rectangle([px(cx - w / 2), px(cy - h / 2), px(cx + w / 2), px(cy + h / 2)],
                        radius=px(r), fill=fill, outline=outline, width=max(1, px(ow)))


def line(d, pts, color=CYAN, w=1.7, cap=True):
    p = [(px(x), px(y)) for x, y in pts]
    d.line(p, fill=color, width=max(1, px(w)), joint="curve")
    if cap:
        rr = px(w) / 2
        for x, y in (p[0], p[-1]):
            d.ellipse([x - rr, y - rr, x + rr, y + rr], fill=color)


def circle(d, x, y, r, fill=None, outline=None, ow=1.7):
    d.ellipse([px(x - r), px(y - r), px(x + r), px(y + r)], fill=fill, outline=outline,
              width=max(1, px(ow)))


def arc_m(d, cx, cy, r, a0, a1, color=CYAN, w=1.7):
    d.arc([px(cx - r), px(cy - r), px(cx + r), px(cy + r)], -a1, -a0,
          fill=color, width=max(1, px(w)))


def bg(W, H):
    img = Image.new("RGB", (px(W), px(H)), (6, 9, 12))
    d = ImageDraw.Draw(img)
    for i in range(px(H)):
        t = i / px(H)
        d.line([(0, i), (px(W), i)],
               fill=(int(8 + 18 * (1 - t)), int(13 + 24 * (1 - t)), int(17 + 27 * (1 - t))))
    d.ellipse([px(W * 0.02), px(-H * 0.52), px(W * 0.98), px(H * 0.46)], fill=(10, 27, 31))
    return img


def icon_camera(d, ox, oy, u=1.0):
    T = lambda x, y: (ox + x * u, oy + y * u)
    line(d, [T(3.6, 8.6), T(6.9, 8.6), T(8.8, 5.8), T(15.2, 5.8), T(17.1, 8.6), T(20.4, 8.6),
             T(20.4, 18.4), T(3.6, 18.4), T(3.6, 8.6)], w=1.7 * u)
    c = T(12, 13.4)
    circle(d, c[0], c[1], 3.4 * u, outline=CYAN, ow=1.7 * u)


def icon_gauge(d, ox, oy, u=1.0):
    """帧率表：半圆表盘 + 指针；半径放大到 8.4，光心抬到 y=12"""
    T = lambda x, y: (ox + x * u, oy + y * u)
    cx, cy, r = 12, 15.65, 8.4
    arc_m(d, ox + cx * u, oy + cy * u, r * u, 180, 360, w=1.7 * u)
    for ang in (33, 147):
        a = math.radians(ang)
        line(d, [T(cx + (r - 3.4) * math.cos(a), cy - (r - 3.4) * math.sin(a)),
                 T(cx + (r - 1.0) * math.cos(a), cy - (r - 1.0) * math.sin(a))], w=1.5 * u, cap=False)
    a = math.radians(62)
    line(d, [T(cx, cy), T(cx + 6.6 * math.cos(a), cy - 6.6 * math.sin(a))], w=1.7 * u)
    c = T(cx, cy)
    circle(d, c[0], c[1], 1.2 * u, fill=CYAN)


def tri(d, tip, dir_deg, size=4.0, color=CYAN, **kw):
    """实心三角箭头，dir_deg 为指向（数学角）"""
    a = math.radians(dir_deg)
    # 底边中点
    bx, by = tip[0] - size * math.cos(a), tip[1] + size * math.sin(a)
    pa = a + math.radians(90)
    p1 = (bx + size * 0.62 * math.cos(pa), by - size * 0.62 * math.sin(pa))
    p2 = (bx - size * 0.62 * math.cos(pa), by + size * 0.62 * math.sin(pa))
    d.polygon([(px(tip[0]), px(tip[1])), (px(p1[0]), px(p1[1])), (px(p2[0]), px(p2[1]))], fill=color)


def chev(d, tip, dir_deg, u=1.0, size=4.4, w=1.8):
    for dd in (150, -150):
        a = math.radians(dir_deg + dd)
        line(d, [tip, (tip[0] + size * math.cos(a), tip[1] - size * math.sin(a))], w=w * u)


def icon_rotate_a(d, ox, oy, u=1.0):
    T = lambda x, y: (ox + x * u, oy + y * u)
    cx, cy, r = 12, 12, 7.2
    arc_m(d, ox + cx * u, oy + cy * u, r * u, 58, 318, w=1.8 * u)
    a = math.radians(58)
    tip = T(cx + r * math.cos(a), cy - r * math.sin(a))
    # 实心箭头，沿切向（逆时针续接）
    b = math.radians(58 + 90)
    tri(d, tip, 58 + 90, 4.6 * u, color=CYAN)


def icon_rotate_b(d, ox, oy, u=1.0):
    T = lambda x, y: (ox + x * u, oy + y * u)
    line(d, [T(4.8, 5.6), T(14.8, 5.6), T(14.8, 12.2)], w=1.7 * u)
    line(d, [T(4.8, 5.6), T(4.8, 18.4), T(14.8, 18.4), T(14.8, 12.2)], w=1.7 * u)
    arc_m(d, ox + 14.8 * u, oy + 12.2 * u, 5.6 * u, -95, 95, w=1.6 * u)
    a = math.radians(95)
    chev(d, T(14.8 + 5.6 * math.cos(a), 12.2 - 5.6 * math.sin(a)), -95, u, size=3.8)


def icon_rotate_c(d, ox, oy, u=1.0):
    T = lambda x, y: (ox + x * u, oy + y * u)
    cx, cy, hw, ang = 12, 12.4, 4.5, math.radians(-15)
    pts = []
    for sx, sy in ((-1, -1), (1, -1), (1, 1), (-1, 1), (-1, -1)):
        x, y = sx * hw, sy * hw
        pts.append((cx + x * math.cos(ang) - y * math.sin(ang),
                    cy + x * math.sin(ang) + y * math.cos(ang)))
    line(d, [T(*p) for p in pts], w=1.6 * u)
    arc_m(d, ox + cx * u, oy + cy * u, 8.5 * u, 55, 415, w=1.6 * u)
    a = math.radians(55)
    chev(d, T(cx + 8.5 * math.cos(a), cy - 8.5 * math.sin(a)), -35, u, size=3.8)


def icon_settings(d, ox, oy, u=1.0):
    T = lambda x, y: (ox + x * u, oy + y * u)
    line(d, [T(3.8, 9), T(20.2, 9)], w=1.7 * u)
    line(d, [T(3.8, 15.4), T(20.2, 15.4)], w=1.7 * u)
    for (x, y) in ((9, 9), (15, 15.4)):
        c = T(x, y)
        circle(d, c[0], c[1], 2.0 * u, fill=CYAN)


def bar(d, cx, cy, rotate=icon_rotate_a, u=None, w=64, h=40, gap=12, flash=None):
    total = 4 * w + 3 * gap
    x0 = cx - total / 2 + w / 2
    u = (h - 18) / 24.0 if u is None else u
    for i, fn in enumerate([icon_camera, icon_gauge, rotate, icon_settings]):
        bx = x0 + i * (w + gap)
        capsule(d, bx, cy, w, h, 20, fill=(53, 198, 212, 64) if flash == i else (53, 198, 212, 20))
        iw = 24 * u
        fn(d, bx - iw / 2, cy - iw / 2, u)


def sheet_icons():
    W, H = 360, 320
    img = bg(W, H)
    d = ImageDraw.Draw(img, "RGBA")
    label(d, "① ②  胶囊图标定稿", 18, 14, 14, WHITE, True)
    label(d, "四枚墨迹等高，光心落在同一条水平线", 18, 36, 11, GREY)
    cy = 104
    bar(d, W / 2, cy, u=22 / 24.0)
    d.line([px(18), px(cy), px(W - 18), px(cy)], fill=(255, 255, 255, 46), width=max(1, px(0.5)))
    label(d, "光心线", W - 18, cy - 15, 9, (150, 160, 170), anchor="ra")
    label(d, "单枚放大", 20, 156, 11, GREY)
    for i, fn in enumerate([icon_camera, icon_gauge, icon_rotate_a, icon_settings]):
        cx = 66 + i * 76
        capsule(d, cx, 206, 62, 62, 20)
        fn(d, cx - 17, 206 - 17, 34 / 24.0)
    label(d, "② 表盘半径 8 → 8.4，宽度与相机图标对齐（16.8 单位）", 20, 262, 10, GREY)
    label(d, "② 光心由 y=14.2 上移到 y=12.0，与左右落在同一条水平线", 20, 282, 10, GREY)
    img.resize((W, H), Image.LANCZOS).save(os.path.join(OUT, "01-icons.png"))


def sheet_rotate():
    W, H = 360, 250
    img = bg(W, H)
    d = ImageDraw.Draw(img, "RGBA")
    label(d, "③ 旋转图标三案（选一个）", 18, 14, 14, WHITE, True)
    cands = [(icon_rotate_a, "A  圆环箭头", "最通用 22dp 仍清楚"),
             (icon_rotate_b, "B  画框 + 弧箭头", "语义最贴 小尺寸偏碎"),
             (icon_rotate_c, "C  斜框 + 环箭头", "取景旋转感 线条偏密")]
    for i, (fn, name, note) in enumerate(cands):
        cx = 68 + i * 112
        capsule(d, cx, 96, 76, 76, 24)
        fn(d, cx - 23, 96 - 23, 46 / 24.0)
        label(d, name, cx, 146, 10, WHITE, True, anchor="ma")
        label(d, note, cx, 164, 8.5, GREY, anchor="ma")
        capsule(d, cx, 204, 64, 40, 20)
        fn(d, cx - 11, 204 - 11, 22 / 24.0)
        label(d, "实际尺寸", cx, 232, 8.5, DIM, anchor="ma")
    img.resize((W, H), Image.LANCZOS).save(os.path.join(OUT, "02-rotate-icon.png"))


def sheet_control(variant):
    W, H = 360, 430
    img = bg(W, H)
    d = ImageDraw.Draw(img, "RGBA")
    is_a = variant == "A"
    label(d, "方案 A · 270° 弧形拨盘" if is_a else "方案 B · 半圆扇形刻度", 18, 14, 14, WHITE, True)
    label(d, "点第三枚胶囊弹出，浮在四枚胶囊上方", 18, 36, 10.5, GREY)

    cx, cy = W / 2, 216
    if is_a:
        R = 78
        arc_m(d, cx, cy, R, -45, 225, color=(53, 198, 212, 72), w=1.8)
        for ang, txt in [(-45, "0°"), (45, "90°"), (135, "180°"), (225, "270°")]:
            a = math.radians(ang)
            line(d, [(cx + (R - 7) * math.cos(a), cy - (R - 7) * math.sin(a)),
                     (cx + (R + 7) * math.cos(a), cy - (R + 7) * math.sin(a))],
                 color=(53, 198, 212, 130), w=1.0, cap=False)
            label(d, txt, cx + (R + 21) * math.cos(a), cy - (R + 21) * math.sin(a), 9, DIM, anchor="mm")
        a = math.radians(45)
        kx, ky = cx + R * math.cos(a), cy - R * math.sin(a)
        circle(d, kx, ky, 11, fill=(7, 11, 14, 240), outline=CYAN, ow=1.6)
        circle(d, kx, ky, 3.2, fill=CYAN)
        label(d, "90°", cx, cy - 2, 28, WHITE, True, anchor="mm")
        label(d, "拖动圆点旋转 · 四档吸附", cx, cy + 40, 9.5, GREY, anchor="mm")
    else:
        R = 80
        pts = [(cx, cy)]
        for ang in range(0, 181, 2):
            pts.append((cx + R * math.cos(math.radians(ang)), cy - R * math.sin(math.radians(ang))))
        d.polygon([(px(x), px(y)) for x, y in pts], fill=(53, 198, 212, 18))
        arc_m(d, cx, cy, R, 0, 180, color=(53, 198, 212, 110), w=1.8)
        for ang, txt in [(180, "0°"), (120, "90°"), (60, "180°"), (0, "270°")]:
            a = math.radians(ang)
            line(d, [(cx + (R - 7) * math.cos(a), cy - (R - 7) * math.sin(a)),
                     (cx + (R + 7) * math.cos(a), cy - (R + 7) * math.sin(a))],
                 color=(53, 198, 212, 130), w=1.0, cap=False)
            label(d, txt, cx + (R + 18) * math.cos(a), cy - (R + 18) * math.sin(a), 9, DIM, anchor="mm")
        a = math.radians(120)
        kx, ky = cx + R * math.cos(a), cy - R * math.sin(a)
        circle(d, kx, ky, 11, fill=(7, 11, 14, 240), outline=CYAN, ow=1.6)
        circle(d, kx, ky, 3.2, fill=CYAN)
        label(d, "90°", cx, cy - 40, 26, WHITE, True, anchor="mm")
        label(d, "半圆贴合胶囊上沿 · 竖向最省", cx, cy + 26, 9.5, GREY, anchor="mm")

    bar(d, W / 2, cy + 150, u=22 / 24.0, flash=2)
    label(d, "再点第三枚收起" if is_a else "同一控制条的另一版式", 18, H - 24, 10, GREY)
    img.resize((W, H), Image.LANCZOS).save(
        os.path.join(OUT, "03-dial.png" if is_a else "04-fan.png"))


sheet_icons()
sheet_rotate()
sheet_control("A")
sheet_control("B")
print("ok")
