#!/usr/bin/env python3
"""双路线外观设计（玻璃版/固态版）渲染与组版。
输出：①双版对比图 ②玻璃版头部注释图 ③固态版头部注释图
风格：方案 A（编号热点+图例列）；布局断言沿用。
"""
import numpy as np
from PIL import Image, ImageDraw, ImageFont
import render_3d
from render_3d import render
from annotate_3d import project

render_3d.HEAD = "glass"  # 运行时切换
FONT = "/System/Library/Fonts/STHeiti Medium.ttc"
FONTL = "/System/Library/Fonts/STHeiti Light.ttc"
FD = "/Users/hkt/.agents/skills/canvas-design/canvas-fonts"
TEAL = (14, 124, 134); INK = (26, 34, 44); GRAY = (110, 126, 142); LINE = (224, 232, 236)
def z(s, light=False): return ImageFont.truetype(FONTL if light else FONT, s)
def mono(s, b=False): return ImageFont.truetype(f"{FD}/{'JetBrainsMono-Bold' if b else 'DMMono-Regular'}.ttf", s)

HERO_CAM, HERO_TGT, HERO_FOV = (-158, 78, 172), (2, 0, 0), 33
HEAD_CAM, HEAD_TGT, HEAD_FOV = (-104, 30, 72), (-52, 0, 0), 26
BIG_CAM, BIG_TGT, BIG_FOV = (-106, 30, 74), (-52, 0, 0), 24

def chips(d, cam, tgt, fov, w, h, pts, r=15):
    anchors = project(cam, tgt, fov, w, h, [p[0] for p in pts])
    for i in range(len(anchors)):
        for j in range(i+1, len(anchors)):
            dist = ((anchors[i][0]-anchors[j][0])**2 + (anchors[i][1]-anchors[j][1])**2) ** .5
            assert dist > 2*r+6, f"热点重叠 {pts[i][1]}{pts[j][1]}"
    for (x, y), (_, num) in zip(anchors, pts):
        x, y = int(x), int(y)
        d.ellipse([x-r, y-r, x+r, y+r], fill=TEAL, outline=(255,255,255), width=2)
        d.text((x, y), num, font=z(int(r*1.15)), fill=(255,255,255), anchor="mm")

def legend_rows(d, x, y0, rh, items):
    for k, (num, t, s) in enumerate(items):
        y = y0 + k*rh
        d.text((x, y), num, font=mono(28, True), fill=TEAL, anchor="lm")
        d.text((x+44, y-16), t, font=z(24), fill=INK, anchor="lm")
        d.text((x+44, y+18), s, font=z(18, True), fill=GRAY, anchor="lm")
        assert x + 720 < 2500 and y + 30 < 2000

def variant_head(style):
    render_3d.HEAD = style

# ============ 渲染素材 ============
if __name__ == "__main__":
    import time; t0 = time.time()
    base = "/Volumes/DEV/00-products-dev/硬件产品研发规划/01-研发规划/瘤胃pH胶囊调研/外观概念"

    variant_head("glass")
    g_hero = render(HERO_CAM, HERO_TGT, HERO_FOV, 1170, 700)
    g_head = render(HEAD_CAM, HEAD_TGT, HEAD_FOV, 1170, 620)
    g_big = render(BIG_CAM, BIG_TGT, BIG_FOV, 1160, 860)
    variant_head("isfet")
    f_hero = render(HERO_CAM, HERO_TGT, HERO_FOV, 1170, 700)
    f_head = render(HEAD_CAM, HEAD_TGT, HEAD_FOV, 1170, 620)
    f_big = render(BIG_CAM, BIG_TGT, BIG_FOV, 1160, 860)
    print("renders", round(time.time()-t0, 1), "s")

    # ============ ① 双版对比图 ============
    W, H = 2440, 2040
    img = Image.new("RGB", (W, H), (252, 253, 253))
    d = ImageDraw.Draw(img)
    d.text((30, 24), "RBC-100 pH · 双电极路线外观对比", font=z(40), fill=INK)
    d.text((880, 38), "玻璃版（Glass） vs 固态版（ISFET）· 同机位渲染，差异集中在头部 · 主体壳体/标识/尾顶共用", font=z(21, True), fill=GRAY)
    d.line([(30, 94), (W-30, 94)], fill=LINE, width=2)
    col = [(30, "玻璃版 Glass · 单色环", g_hero, g_head, (-59, 0, 0), "球泡凸头 ×4.5"),
           (1240, "固态版 ISFET · 双细环", f_hero, f_head, (-58.2, 0, 0), "平面窗平齐 ×4.5")]
    R = 120
    for x, cap, hero, head, nose3d, mcap in col:
        d.text((x+8, 112), cap, font=z(26), fill=TEAL)
        img.paste(Image.fromarray(hero), (x, 156)); assert 156+700 <= 870
        img.paste(Image.fromarray(head), (x, 886)); assert 886+620 <= 1520
        # 鼻端放大镜：从头部特写渲染取圆裁片，贴到整机面板右下角
        hsrc = Image.fromarray(head)
        nax, nay = project(HEAD_CAM, HEAD_TGT, HEAD_FOV, 1170, 620, [nose3d])[0]
        cx, cy = max(R, min(int(nax), 1170-R)), max(R, min(int(nay), 620-R))
        circ = hsrc.crop((cx-R, cy-R, cx+R, cy+R)).convert("RGBA")
        mask = Image.new("L", (2*R, 2*R), 0)
        ImageDraw.Draw(mask).ellipse([0, 0, 2*R, 2*R], fill=255)
        circ.putalpha(mask)
        px, py = x + 1170 - 2*R - 24, 156 + 700 - 2*R - 24
        img.paste(circ, (px, py), circ)
        d.ellipse([px, py, px+2*R, py+2*R], outline=(255,255,255), width=4)
        d.ellipse([px-1, py-1, px+2*R+1, py+2*R+1], outline=(190,202,212), width=2)
        # 引线：放大镜 → 整机鼻端
        nose_hero = project(HERO_CAM, HERO_TGT, HERO_FOV, 1170, 700, [nose3d])[0]
        d.line([px+R*0.2, py, x+int(nose_hero[0])+8, 156+int(nose_hero[1])], fill=TEAL, width=2)
        fc = z(18)
        d.text((px+R, py+2*R+16), mcap, font=fc, fill=TEAL, anchor="mm")
    d.text((30, 858), "整机侧视（同机位）", font=z(18, True), fill=GRAY)
    d.text((1240, 858), " ", font=z(18, True))
    d.text((30, 1530), "头部特写（同机位）", font=z(18, True), fill=GRAY)
    # 差异热点（两版头部图上同位编号）
    variant_head("glass")
    gd = ImageDraw.Draw(Image.fromarray(g_head))  # placeholder no-op
    gh = Image.fromarray(g_head); hd = ImageDraw.Draw(gh)
    chips(hd, HEAD_CAM, HEAD_TGT, HEAD_FOV, 1170, 620, [(p, n) for p, n in [
        ((-59, 0, 0), "①"), ((-53, 0, 13.5), "②"), ((-40, 8, 11.5), "③"), ((34, 0, 13.5), "④")]], r=13)
    img.paste(gh, (30, 886))
    fh = Image.fromarray(f_head); fd2 = ImageDraw.Draw(fh)
    chips(fd2, HEAD_CAM, HEAD_TGT, HEAD_FOV, 1170, 620, [(p, n) for p, n in [
        ((-58.2, 0, 0), "①"), ((-56, 0, 13.0), "②"), ((-40, 8, 11.5), "③"), ((34, 0, 13.5), "④")]], r=13)
    img.paste(fh, (1240, 886))
    # 底部图例（差异 4 项 + 共用 2 项）
    gy = 1580
    d.line([(30, gy-20), (W-30, gy-20)], fill=LINE, width=2)
    diffs = [
        ("①", "传感窗形态", "玻璃版：球泡膜伸出端面 1.5mm（凸） ｜ 固态版：φ13 平面敏感窗平齐安装（平）"),
        ("②", "防护结构", "玻璃版：8 道深栅槽（1.3mm，防撞击） ｜ 固态版：6 道浅缝（0.55mm，防颗粒覆盖）"),
        ("③", "头部轴向", "玻璃版端盖 12-16mm（间断式参比液再 +3-6mm） ｜ 固态版更短更平"),
        ("④", "色环规则", "玻璃版：单条 12mm 实环 ｜ 固态版：双 4mm 细环（牧场目视分辨技术路线）"),
    ]
    for k, (num, t, s) in enumerate(diffs):
        legend_rows(d, 40, gy + 24 + k*98, 98, [(num, t, s)])
    d.text((30, H-40), "2026-10-02 · 双路线外观设计 v1 · 差异仅头部组件，主体共用一套 ID · 色环规则见硬件规划 §6.7",
           font=z(18, True), fill=(165, 176, 186))
    img.save(f"{base}/2026-10-02-双版外观对比图-玻璃vs固态.png")
    print("对比图 saved", round(time.time()-t0, 1), "s")

    # ============ ②③ 两版头部注释图（方案A风格） ============
    GL = [
        ("①", "球泡敏感膜", "伸出端面 1.5mm · 防撞/防堵平衡点"),
        ("②", "深栅网带", "8 道槽 × 深 1.3mm · 挡草料护玻璃膜"),
        ("③", "端盖密封界面", "电极径向限位 · 锥形密封+灌封双重"),
        ("④", "保护帽接口", "运输/投喂前可摘保护帽（玻璃膜脆性）"),
        ("⑤", "单色识别环", "12mm 实环 = 玻璃版专属形态"),
        ("⑥", "间断式参比液腔位", "端盖内预留（+3-6mm 轴长），2 年寿命路径"),
    ]
    FL = [
        ("①", "平面敏感窗", "φ13 平齐安装 · 感应面积大防颗粒糊堵"),
        ("②", "浅缝防堵带", "6 道 × 0.55mm · 无深槽易冲洗"),
        ("③", "平头端面", "无外凸易碎件 · 可裸装投喂（无需保护帽）"),
        ("④", "固态参比位", "芯片环形密封（外观不可见）"),
        ("⑤", "双细识别环", "4mm × 2 = 固态版专属形态"),
        ("⑥", "姿态配重", "头部极轻 · 姿态全靠尾部配重块设计"),
    ]
    for tag, big, legend, cap in [
        ("玻璃版", g_big, GL, "球泡凸头 · 深栅网 · 单色环 · 保护帽接口 · 参比液腔位"),
        ("固态版", f_big, FL, "平面窗 · 浅缝 · 平头端面 · 双细环 · 配重设计"),
    ]:
        W2, H2 = 2100, 1300
        im2 = Image.new("RGB", (W2, H2), (252, 253, 253))
        dd = ImageDraw.Draw(im2)
        dd.text((30, 24), f"RBC-100 pH {tag} · 头部设计注释", font=z(38), fill=INK)
        dd.text((30, 74), cap, font=z(21, True), fill=GRAY)
        dd.line([(30, 104), (W2-30, 104)], fill=LINE, width=2)
        bv = Image.fromarray(big)
        bd = ImageDraw.Draw(bv)
        pts3d = [((-59, 0, 0), "①"), ((-53, 0, 13.5), "②"), ((-48.5, 0, 13.0), "③"),
                 ((-44, 0, 13.4), "④"), ((34, 0, 13.5), "⑤"), ((-36, 10, 9.0), "⑥")]
        chips(bd, BIG_CAM, BIG_TGT, BIG_FOV, 1160, 860, pts3d, r=15)
        im2.paste(bv, (30, 130)); assert 130+860 <= 1020
        lx = 1230
        dd.line([(1216, 130), (1216, 990)], fill=LINE, width=2)
        legend_rows(dd, lx, 180, 130, legend)
        dd.text((30, H2-44), "2026-10-02 · 双路线外观设计 v1 · 依据硬件规划 §6.6/§6.7", font=z(18, True), fill=(165,176,186))
        nm = "玻璃" if tag == "玻璃版" else "固态"
        im2.save(f"{base}/2026-10-02-{nm}版头部设计注释图.png")
        print(f"{tag}注释图 saved", round(time.time()-t0, 1), "s")
