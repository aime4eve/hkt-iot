#!/usr/bin/env python3
"""RBC-100 pH 产品宣传海报（设计哲学：精密牧歌 Precision Pastoral）。

竖版 A4 比例 1600×2263：品牌眉线 → 大标题 → 透明底产品抠图（悬浮+软阴影）
→ pH 标度发丝带（3-9，酸→平衡渐变，画面心脏）→ 六卖点卡 3×2 → 页脚。
字体：BigShoulders（展示）+ DMMono（工程数字）+ STHeiti（中文）。
"""
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageFilter
from render_3d import render_cutout

W, H = 1600, 2263
TEAL = (14, 124, 134); INK = (24, 34, 44); GRAY = (122, 138, 152)
F = "/Users/hkt/.agents/skills/canvas-design/canvas-fonts"
ZH = "/System/Library/Fonts/STHeiti Medium.ttc"
ZH_L = "/System/Library/Fonts/STHeiti Light.ttc"
DISP = f"{F}/BigShoulders-Bold.ttf"
MONO = f"{F}/DMMono-Regular.ttf"
MONO_B = f"{F}/JetBrainsMono-Bold.ttf"

def z(size, light=False): return ImageFont.truetype(ZH_L if light else ZH, size)
def disp(size): return ImageFont.truetype(DISP, size)
def mono(size, b=False): return ImageFont.truetype(MONO_B if b else MONO, size)

# ---------- 背景 ----------
img = Image.new("RGB", (W, H), (247, 250, 251))
d = ImageDraw.Draw(img)
for y in range(H):  # 顶部极浅渐变
    t = max(0, 1 - y / 900)
    c = (247 - int(10 * t), 250 - int(6 * t), 251)
    d.line([(0, y), (W, y)], fill=c)

# ---------- 眉线：品牌 + 稿别 ----------
d.text((96, 84), "HKT", font=disp(64), fill=TEAL)
d.text((96 + d.textlength("HKT", font=disp(64)) + 18, 106), "华宽通智能", font=z(30, True), fill=GRAY)
tag = "概念宣传稿 · CONCEPT"
tw = int(d.textlength(tag, font=mono(22)))
d.rounded_rectangle([W-96-tw-36, 92, W-96, 140], 24, outline=(190, 202, 212), width=2)
d.text((W-96-tw-18, 104), tag, font=mono(22), fill=GRAY)
d.line([(96, 196), (W-96, 196)], fill=(224, 232, 236), width=2)

# ---------- 标题区 ----------
d.text((94, 246), "RBC-100 pH", font=disp(190), fill=INK)
d.text((100, 474), "奶牛瘤胃 pH 连续监测智能胶囊", font=z(56), fill=INK)
d.text((100, 566), "Rumen Bolus for Continuous pH Monitoring", font=mono(26), fill=GRAY)
# 标语（竖排点睛）：细线 + 一句
d.text((100, 622), "持续感知瘤胃酸碱，从体内读懂每一头牛", font=z(30, True), fill=TEAL)

# ---------- 产品主图（透明抠图 + 光晕 + 软阴影） ----------
prod = render_cutout((-150, 46, 196), (0, -2, 0), 30, 1500, 1020)
prod = prod.rotate(-7, expand=True, resample=Image.BICUBIC)
pw, ph = prod.size
scale = 1060 / pw
prod = prod.resize((1060, int(ph * scale)), Image.LANCZOS)
pw, ph = prod.size
px, py = (W - pw) // 2, 688
# 青色微光晕
glow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
gd = ImageDraw.Draw(glow)
gd.ellipse([W/2-520, 850, W/2+520, 1460], fill=TEAL + (26,))
glow = glow.filter(ImageFilter.GaussianBlur(110))
img.paste(Image.alpha_composite(img.convert("RGBA"), glow).convert("RGB"), (0, 0))
# 软阴影
shadow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
sd = ImageDraw.Draw(shadow)
sd.ellipse([W/2-360, 1500, W/2+360, 1584], fill=(20, 40, 50, 60))
shadow = shadow.filter(ImageFilter.GaussianBlur(34))
img.paste(Image.alpha_composite(img.convert("RGBA"), shadow).convert("RGB"), (0, 0))
img.paste(prod, (px, py), prod)

# 度量注记（工程回声）：左右两根短刻度线
d.line([(150, 1462), (150, 1522)], fill=(180, 192, 202), width=2)
d.text((162, 1464), "φ28", font=mono(24), fill=GRAY)
d.line([(W-150, 1462), (W-150, 1522)], fill=(180, 192, 202), width=2)
d.text((W-232, 1464), "L 120", font=mono(24), fill=GRAY)

# ---------- pH 标度发丝带（画面心脏：酸 → 平衡） ----------
band_y, band_x0, band_x1 = 1652, 260, W - 260
seg = np.linspace(0, 1, 200)
# 色相映射：pH3 琥珀 → pH6.4 草绿 → pH7+ 青蓝（低饱和、医疗感）
def ph_color(t):
    a = np.array([196, 126, 62]); b = np.array([92, 158, 118]); c = np.array([36, 132, 148])
    return tuple(int(v) for v in (a + (b - a) * np.clip(t / 0.55, 0, 1) + (c - b) * np.clip((t - 0.55) / 0.45, 0, 1)))
step = (band_x1 - band_x0) / 200
for i, t in enumerate(seg):
    d.rectangle([band_x0 + i * step, band_y, band_x0 + (i + 1) * step + 1, band_y + 6], fill=ph_color(t))
for v in (3, 4, 5, 6, 7, 8, 9):
    x = band_x0 + (band_x1 - band_x0) * (v - 3) / 6
    xi = int(x)
    d.line([(xi, band_y - 8), (xi, band_y)], fill=(150, 164, 176), width=2)
    d.text((xi - 5, band_y - 40), str(v), font=mono(24), fill=GRAY)
d.text((band_x0, band_y + 22), "ACID 酸", font=mono(21), fill=(176, 138, 100))
d.text((band_x0 + (band_x1-band_x0)//2 - 90, band_y + 22), "SARA 风险线 5.2", font=z(21, True), fill=(176, 120, 96))
d.text((band_x1 - 112, band_y + 22), "ALKALI 碱", font=mono(21), fill=(120, 160, 172))
# SARA 风险线标记
xr = int(band_x0 + (band_x1 - band_x0) * (5.2 - 3) / 6)
d.line([(xr, band_y - 14), (xr, band_y + 6)], fill=(188, 106, 88), width=2)
d.ellipse([xr-3, band_y-17, xr+3, band_y-11], fill=(188, 106, 88))

# ---------- 六卖点卡 3×2 ----------
cards = [
    ("01", "pH 连续监测", "量程 3–9 · 精度 ±0.2", "droplet"),
    ("02", "多参数一体", "pH / 体温 / 运动 / 饮水", "grid"),
    ("03", "长效设计", "pH 150 天* · 整机 5 年", "battery"),
    ("04", "LoRaWAN 开放生态", "自有平台对接 · 私有化部署", "antenna"),
    ("05", "牧场级可靠", "网胃滞留 · 双重密封 · 投喂枪投放", "shield"),
    ("06", "秒级识别", "色环防错发 · 激光追溯绑标定档案", "dm"),
]
cw, ch, gap = (W - 96*2 - 40*2) // 3, 218, 26
cy = 1748
def icon(draw, kind, x, y, s, col):
    x, y, s = int(x), int(y), int(s)
    w = max(2, s // 14)
    if kind == "droplet":
        draw.polygon([(x, y - s), (int(x - s*.72), int(y + s*.1)), (int(x + s*.72), int(y + s*.1))], outline=col, width=w)
        draw.arc([int(x - s*.72), int(y - s*.5), int(x + s*.72), int(y + s*.9)], 0, 180, fill=col, width=w)
    elif kind == "grid":
        for i in range(2):
            for j in range(2):
                draw.rounded_rectangle([int(x - s + j*s), int(y - s*.8 + i*s), int(x - s*.25 + j*s), int(y - s*.05 + i*s)], 4, outline=col, width=w)
    elif kind == "battery":
        draw.rounded_rectangle([x - s, int(y - s*.45), int(x + s*.8), int(y + s*.45)], 6, outline=col, width=w)
        draw.rectangle([int(x + s*.8), int(y - s*.2), int(x + s), int(y + s*.2)], fill=col)
        for k in range(3):
            draw.rectangle([int(x - s*.8 + k*s*.42), int(y - s*.22), int(x - s*.48 + k*s*.42), int(y + s*.22)], fill=col)
    elif kind == "antenna":
        draw.arc([x - s, y - s, x + s, y + s], 225, 315, fill=col, width=w)
        draw.arc([int(x - s*.55), int(y - s*.55), int(x + s*.55), int(y + s*.55)], 225, 315, fill=col, width=w)
        draw.ellipse([int(x - s*.09), int(y - s*.09), int(x + s*.09), int(y + s*.09)], fill=col)
        draw.line([(x, y), (int(x - s*.5), int(y + s*.8))], fill=col, width=w)
    elif kind == "shield":
        draw.polygon([(x, y - s), (int(x + s*.85), int(y - s*.55)), (int(x + s*.7), int(y + s*.55)), (x, y + s), (int(x - s*.7), int(y + s*.55)), (int(x - s*.85), int(y - s*.55))], outline=col, width=w)
        draw.line([(int(x - s*.32), y), (int(x - s*.06), int(y + s*.3)), (int(x + s*.38), int(y - s*.3))], fill=col, width=w)
    elif kind == "dm":
        draw.rectangle([int(x - s*.7), int(y - s*.7), int(x + s*.7), int(y + s*.7)], outline=col, width=w)
        n = 5
        for i in range(n):
            for j in range(n):
                if (i * 3 + j * 5) % 4 < 2:
                    draw.rectangle([int(x - s*.7 + 4 + j*(s*1.4-8)/n), int(y - s*.7 + 4 + i*(s*1.4-8)/n),
                                    int(x - s*.7 + 4 + (j+1)*(s*1.4-8)/n - 2), int(y - s*.7 + 4 + (i+1)*(s*1.4-8)/n - 2)], fill=col)
for i, (num, t, s, ic) in enumerate(cards):
    r, c = divmod(i, 3)
    x0 = 96 + c * (cw + gap); y0 = cy + r * (ch + 26)
    d.rounded_rectangle([x0, y0, x0 + cw, y0 + ch], 18, fill=(255, 255, 255), outline=(226, 234, 238), width=2)
    d.rectangle([x0, y0 + 18, x0 + 5, y0 + ch - 18], fill=TEAL)
    d.text((x0 + 34, y0 + 22), num, font=mono(24, True), fill=TEAL)
    icon(d, ic, x0 + cw - 62, y0 + 50, 22, TEAL)
    d.text((x0 + 34, y0 + 86), t, font=z(30), fill=INK)
    d.text((x0 + 34, y0 + 142), s, font=z(21, True), fill=GRAY)

# ---------- 页脚 ----------
d.line([(96, H - 88), (W - 96, H - 88)], fill=(224, 232, 236), width=2)
d.text((96, H - 66), "HKT · 华宽通智能 | 精密牧歌设计语言", font=z(22, True), fill=GRAY)
note = "* 规格为设计目标值（2026-10 概念阶段），以量产版本为准"
d.text((W - 96 - d.textlength(note, font=z(20, True)), H - 66), note, font=z(20, True), fill=(168, 180, 190))

out = "/Volumes/DEV/00-products-dev/硬件产品研发规划/01-研发规划/瘤胃pH胶囊调研/外观概念/03-宣传海报/2026-10-02-RBC100pH-产品宣传海报.png"
img.save(out)
print("saved", out, img.size)
