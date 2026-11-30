#!/usr/bin/env python3
"""注释版 3D 效果图 v2：三稿方案各出一版（图上零文字块，只有数字热点）。

方案A 编号热点+右侧图例列 · 方案B 杂志环绕式（单主图+圆形放大镜） · 方案C 主图+特写列+底部图例带
公共：特征点投影定位的青色数字圆点；图例瑞士网格对齐；布局断言（内容不出界、热点不重叠）。
"""
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageFilter
from render_3d import render
from annotate_3d import project

FONT = "/System/Library/Fonts/STHeiti Medium.ttc"
FONTL = "/System/Library/Fonts/STHeiti Light.ttc"
FD = "/Users/hkt/.agents/skills/canvas-design/canvas-fonts"
TEAL = (14, 124, 134); INK = (26, 34, 44); GRAY = (110, 126, 142); LINE = (224, 232, 236)
def z(s, light=False): return ImageFont.truetype(FONTL if light else FONT, s)
def mono(s, b=False): return ImageFont.truetype(f"{FD}/{'JetBrainsMono-Bold' if b else 'DMMono-Regular'}.ttf", s)

HERO = dict(cam=(-158, 78, 172), tgt=(2, 0, 0), fov=33, w=1560, h=1080)
SUBS = [
    dict(name="头部 · 传感窗特写", cam=(-98, 26, 66), tgt=(-52, 0, 0), fov=30, w=760, h=470,
         pts=[((-61.3, 0, 0), "⑥"), ((-54, 0, 13.6), "⑦"), ((-48.5, 0, 13.0), "⑧")]),
    dict(name="尾部 · 色环与圆顶", cam=(118, 44, 74), tgt=(40, 0, 0), fov=30, w=760, h=470,
         pts=[((38, 0, 13.6), "⑨"), ((56.5, 0, 5), "⑩")]),
    dict(name="俯视 · 标识区布局", cam=(4, 235, 2), tgt=(0, 0, 0), fov=30, w=760, h=470,
         pts=[((9, 13.8, 0), "⑪"), ((25, 13.8, 0), "⑫"), ((38, 13.8, 0), "⑬")]),
]
HERO_PTS = [((-61.3, 0, 0), "①"), ((-53, 6, 12.7), "②"), ((-25, 13.8, 0), "③"),
            ((10, 13.8, 0), "④"), ((38, 6, 12.7), "⑤")]
LEGEND = [
    ("①", "pH 电极凸头", "玻璃复合电极 · 伸出端面 1.5mm（防撞/防堵平衡）", "hero"),
    ("②", "防护栅网带", "8 道圆头槽 · 挡草料护膜、瘤胃液自由接触", "hero"),
    ("③", "医疗白哑光筒身", "PP/PEEK · 洁净观感 + 湿手防滑纹理", "hero"),
    ("④", "标识区（激光直刻 DPM）", "瘤胃液泡 5 年仍可扫码 · 禁油墨（会溶）", "hero"),
    ("⑤", "pH 版识别色环", "x∈32-44 · 距尾曲面 2mm 净空 · 防错发", "hero"),
    ("⑥", "电极凸头（头部特写）", "伸出 1.5mm 的量值出处", "sub"),
    ("⑦", "圆头栅槽（头部特写）", "槽深 1.3mm · 护膜+液流", "sub"),
    ("⑧", "端盖密封界面", "电极径向限位 · 锥形密封+灌封双重（最高漏水风险点）", "sub"),
    ("⑨", "识别色环（尾部特写）", "12mm 宽 · 双色注塑，禁涂装", "sub"),
    ("⑩", "尾部圆顶", "内置共形天线区 · 无金属遮挡", "sub"),
    ("⑪", "DataMatrix", "10×10mm · 扫码调出厂标定档案", "sub"),
    ("⑫", "型号 / S.N.", "激光刻印 · 与标定系数绑定", "sub"),
    ("⑬", "色环避让（俯视）", "与标识区留 3mm 间隙 · 刻印区不跨色环", "sub"),
]

def draw_chips(d, cam, tgt, fov, w, h, pts, r=15):
    """在投影锚点画青色数字圆点；断言热点两两不重叠。"""
    anchors = project(cam, tgt, fov, w, h, [p[0] for p in pts])
    for i in range(len(anchors)):
        for j in range(i + 1, len(anchors)):
            dist = ((anchors[i][0]-anchors[j][0])**2 + (anchors[i][1]-anchors[j][1])**2) ** 0.5
            assert dist > 2*r + 6, f"热点重叠 {pts[i][1]}{pts[j][1]} dist={dist:.0f}"
    for (x, y), (_, num) in zip(anchors, pts):
        x, y = int(x), int(y)
        d.ellipse([x-r, y-r, x+r, y+r], fill=TEAL, outline=(255,255,255), width=2)
        f = z(int(r*1.15))
        d.text((x, y), num, font=f, fill=(255,255,255), anchor="mm")
    return anchors

def legend_row(d, x, y, num, title, desc, num_f, t_f, d_f, desc_x=None, w_max=760):
    d.text((x, y), num, font=num_f, fill=TEAL, anchor="lm")
    tx = x + 44
    d.text((tx, y - t_f.size // 2 - 2), title, font=t_f, fill=INK, anchor="lm")
    if desc:
        dx = desc_x or tx
        d.text((dx, y + t_f.size // 2 + 4), desc, font=d_f, fill=GRAY, anchor="lm")
    return y

def sheet_head(d, W, subtitle):
    d.text((30, 26), "RBC-100 pH · 3D 外观注释", font=z(40), fill=INK)
    d.text((660, 40), subtitle, font=z(22, True), fill=GRAY)
    d.line([(30, 96), (W-30, 96)], fill=LINE, width=2)

def sheet_foot(d, W, H):
    d.text((30, H-34), f"2026-10-02 · 瘤胃pH胶囊调研/外观概念 · 方案稿 · 概念渲染非工程图纸",
           font=z(18, True), fill=(165, 176, 186))

# ============ 方案A：编号热点 + 右侧图例列 ============
def build_A():
    W, H = 2440, 1620
    img = Image.new("RGB", (W, H), (252, 253, 253))
    d = ImageDraw.Draw(img)
    sheet_head(d, W, "方案 A · 图上仅编号热点，13 条说明右列对齐")
    hero = Image.fromarray(render(HERO["cam"], HERO["tgt"], HERO["fov"], HERO["w"], HERO["h"])).convert("RGB")
    hd = ImageDraw.Draw(hero)
    draw_chips(hd, HERO["cam"], HERO["tgt"], HERO["fov"], HERO["w"], HERO["h"], HERO_PTS, r=17)
    img.paste(hero, (30, 118)); assert 118 + HERO["h"] <= 1240
    # 右侧图例列（13 行，行高 76）
    lx, ly = 1626, 130
    d.line([(1612, 118), (1612, 1198)], fill=LINE, width=2)
    for i, (num, t, s, _) in enumerate(LEGEND):
        legend_row(d, lx, ly + i*76, num, t, s, mono(30, True), z(26), z(19, True), w_max=760)
        assert lx + 780 < W - 20
    # 底部三特写
    sw, sh = 520, 322
    x0 = (W - 3*sw - 2*24) // 2
    for i, s in enumerate(SUBS):
        v = Image.fromarray(render(s["cam"], s["tgt"], s["fov"], sw, sh)).convert("RGB")
        vd = ImageDraw.Draw(v)
        draw_chips(vd, s["cam"], s["tgt"], s["fov"], sw, sh, s["pts"], r=11)
        px = x0 + i*(sw+24); py = 1250
        img.paste(v, (px, py)); assert py + sh <= 1588
        fc = z(20)
        d.rounded_rectangle([px+10, py+sh-38, px+10+d.textlength(s["name"], font=fc)+20, py+sh-4], 8,
                            fill=(255,255,255,230), outline=(200,210,220))
        d.text((px+20, py+sh-33), s["name"], font=fc, fill=(60,74,92))
    sheet_foot(d, W, H)
    return img

# ============ 方案C：主图 + 特写列 + 底部图例带 ============
def build_C():
    W, H = 2440, 2080
    img = Image.new("RGB", (W, H), (252, 253, 253))
    d = ImageDraw.Draw(img)
    sheet_head(d, W, "方案 C · 主图与特写列 + 底部三列图例带")
    hero = Image.fromarray(render(HERO["cam"], HERO["tgt"], HERO["fov"], HERO["w"], HERO["h"])).convert("RGB")
    hd = ImageDraw.Draw(hero)
    draw_chips(hd, HERO["cam"], HERO["tgt"], HERO["fov"], HERO["w"], HERO["h"], HERO_PTS, r=17)
    img.paste(hero, (30, 118))
    for i, s in enumerate(SUBS):
        v = Image.fromarray(render(s["cam"], s["tgt"], s["fov"], s["w"], s["h"])).convert("RGB")
        vd = ImageDraw.Draw(v)
        draw_chips(vd, s["cam"], s["tgt"], s["fov"], s["w"], s["h"], s["pts"], r=13)
        px = 1622; py = 118 + i*(s["h"] + 16)
        img.paste(v, (px, py)); assert py + s["h"] <= 118 + 3*470 + 32
        fc = z(20)
        d.rounded_rectangle([px+10, py+s["h"]-38, px+10+d.textlength(s["name"], font=fc)+20, py+s["h"]-4], 8,
                            fill=(255,255,255,230), outline=(200,210,220))
        d.text((px+20, py+s["h"]-33), s["name"], font=fc, fill=(60,74,92))
    # 底部图例带：3 列 × 5 行（13 项）
    gy = 1560
    d.line([(30, gy - 24), (W-30, gy - 24)], fill=LINE, width=2)
    cols = [(30, 780), (830, 780), (1630, 780)]
    for i, (num, t, s, _) in enumerate(LEGEND):
        c, r = divmod(i, 5)
        x, wmax = cols[c]
        y = gy + r*82
        legend_row(d, x, y, num, t, s, mono(30, True), z(25), z(18, True), w_max=wmax)
        assert y + 60 < H - 60
    sheet_foot(d, W, H)
    return img

# ============ 方案B：杂志环绕式（单主图 + 圆形放大镜） ============
def build_B():
    W, H = 2480, 1640
    img = Image.new("RGB", (W, H), (250, 252, 252))
    d = ImageDraw.Draw(img)
    d.text((30, 26), "RBC-100 pH · 3D 外观注释", font=z(40), fill=INK)
    d.text((660, 40), "方案 B · 杂志环绕式：单主图 + 左右标签 + 圆形放大镜", font=z(22, True), fill=GRAY)
    d.line([(30, 96), (W-30, 96)], fill=LINE, width=2)
    # 大主图
    hw, hh = 1600, 1000
    hcam, htgt, hfov = (-158, 70, 176), (2, 0, 0), 32
    hero = Image.fromarray(render(hcam, htgt, hfov, hw, hh)).convert("RGB")
    hd = ImageDraw.Draw(hero)
    anchors = draw_chips(hd, hcam, htgt, hfov, hw, hh, HERO_PTS, r=18)
    hx, hy = 440, 130
    img.paste(hero, (hx, hy)); assert hx+hw <= W-440 and hy+hh <= 1210
    # 左右标签（左=①②③ 右=④⑤，按锚点在图内的左右分侧）
    cx = hx + hw/2
    left = [(a, p) for a, p in zip(anchors, HERO_PTS) if a[0] < cx]
    right = [(a, p) for a, p in zip(anchors, HERO_PTS) if a[0] >= cx]
    legend_map = {num: (t, s) for num, t, s, _ in LEGEND}
    def side_labels(items, x_text, align_right):
        for k, (a, (p3d, num)) in enumerate(items):
            t, s = legend_map[num]
            ly = 190 + k * 180
            ax = align_right and "rm" or "lm"
            tx = x_text
            d.text((tx, ly), f"{num}  {t}", font=z(30), fill=INK, anchor=f"{'r' if align_right else 'l'}m")
            d.text((tx, ly + 44), s, font=z(20, True), fill=GRAY, anchor=f"{'r' if align_right else 'l'}m")
            # 肘形引线：文字 → 水平 → 热点
            ex = tx + (18 if not align_right else -18)
            mx = a[0] + hx + (-46 if not align_right else 46)
            d.line([(ex, ly), (mx, ly), (a[0]+hx - (18 if not align_right else -18), a[1]+hy)],
                   fill=(160, 176, 188), width=2)
            assert 120 < ly < hy + hh - 40
    side_labels(left, 400, True)      # 左列右对齐
    side_labels(right, W - 400, False) # 右列左对齐
    # 三个圆形放大镜（取特写图特征区域）
    inset_specs = [("头部", SUBS[0], 0.32), ("尾部", SUBS[1], 0.30), ("标识", SUBS[2], 0.35)]
    for i, (label, s, fx) in enumerate(inset_specs):
        v = Image.fromarray(render(s["cam"], s["tgt"], s["fov"], 760, 470)).convert("RGB")
        vd = ImageDraw.Draw(v)
        ans = draw_chips(vd, s["cam"], s["tgt"], s["fov"], 760, 470, s["pts"], r=12)
        cxp = int(ans[0][0]); cyp = int(ans[0][1])
        R = 140
        cxp = min(max(cxp, R), 760 - R); cyp = min(max(cyp, R), 470 - R)
        circ = v.crop((cxp-R, cyp-R, cxp+R, cyp+R)).resize((2*R, 2*R)).convert("RGBA")
        mask = Image.new("L", (2*R, 2*R), 0)
        ImageDraw.Draw(mask).ellipse([0, 0, 2*R, 2*R], fill=255)
        circ.putalpha(mask)
        px = 380 + i * 860; py = 1206
        sh = Image.new("RGBA", (2*R+40, 2*R+40), (0,0,0,0))
        ImageDraw.Draw(sh).ellipse([20, 20, 20+2*R, 20+2*R], fill=(20, 40, 50, 45))
        sh = sh.filter(ImageFilter.GaussianBlur(14))
        img.paste(Image.alpha_composite(img.crop((px-20, py-20, px+2*R+20, py+2*R+20)).convert("RGBA"), sh).convert("RGB"), (px-20, py-20))
        img.paste(circ, (px, py), circ)
        d.ellipse([px, py, px+2*R, py+2*R], outline=(255,255,255), width=4)
        d.ellipse([px-1, py-1, px+2*R+1, py+2*R+1], outline=(190, 202, 212), width=2)
        d.text((px + R, py + 2*R + 22), label, font=z(24), fill=INK, anchor="mm")
        assert py + 2*R + 50 < H - 40, f'inset overflow py={py} R={R}'
    sheet_foot(d, W, H)
    return img

if __name__ == "__main__":
    import time; t0 = time.time()
    base = "/Volumes/DEV/00-products-dev/硬件产品研发规划/01-研发规划/瘤胃pH胶囊调研/外观概念"
    for tag, fn in [("A", build_A), ("B", build_B), ("C", build_C)]:
        im = fn()
        p = f"{base}/2026-10-02-注释版{tag}-{dict(A='编号热点+图例列', B='杂志环绕式', C='主图特写+图例带')[tag]}.png"
        im.save(p)
        print(f"方案{tag} saved {im.size} {round(time.time()-t0,1)}s")
