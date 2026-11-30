#!/usr/bin/env python3
"""在 3D 渲染视图上叠加设计注释（防重叠布局版）。

布局策略（工程图 callout 标准）：标签盒只放上下边距带，不压产品；
按锚点 x 排序 + 间隙装箱（gap packing）保证盒间互不重叠；
引线从特征点直达标签盒边缘。锚点 = 3D 特征点经相机参数精确投影。
输出：2026-10-01-RBC100pH-3D效果图-注释版.png
"""
import numpy as np
from PIL import Image, ImageDraw, ImageFont
from render_3d import render, cam_basis, F32

FONT = "/System/Library/Fonts/STHeisti Medium.ttc"
FONT = "/System/Library/Fonts/STHeiti Medium.ttc"
ACCENT = (14, 124, 134)
INK = (32, 42, 54)

def project(cam_pos, tgt, fov, w, h, pts):
    O = np.array(cam_pos, F32)
    f = np.tan(np.radians(fov / 2), dtype=F32)
    fwd = np.array(tgt, F32) - O; fwd /= np.linalg.norm(fwd)
    right = np.cross(fwd, np.array([0, 1, 0], F32)); right /= np.linalg.norm(right)
    up = np.cross(right, fwd)
    out = []
    for p in pts:
        d = np.array(p, F32) - O; d /= np.linalg.norm(d)
        u = float(d @ right) / float(d @ fwd)
        v = float(d @ up) / float(d @ fwd)
        out.append(((u / (f * (w / h)) + 1) * (w - 1) / 2, (1 - v / f) * (h - 1) / 2))
    return out

def box_size(d, title, sub, ft, fs, pad=12):
    return (max(d.textlength(title, font=ft), d.textlength(sub, font=fs)) + 2*pad,
            ft.size + fs.size + 20)

def place_in_row(row_iv, desired, w, W, margin):
    """在已有区间 row_iv[(x0,x1)] 的真实空隙中找放下 w 的位置，尽量贴近 desired。"""
    occ = sorted(row_iv)
    gaps = []  # 可行起点闭区间 [lo, hi]
    x = margin
    for a, b in occ:
        if a - x >= w:
            gaps.append((x, a - w))
        x = max(x, b)
    if W - margin - x >= w:
        gaps.append((x, W - margin - w))
    best = None
    for lo, hi in gaps:
        c = min(max(desired, lo), hi)
        if best is None or abs(c - desired) < abs(best - desired):
            best = c
    return best

def layout(W, H, anchors, metas, ft, fs, top_y0, top_rows, bot_y1, bot_rows,
           margin=16, row_gap=10, reserved_bottom=None):
    """返回 [(anchor_xy, box(x0,y0,x1,y1), meta, band)]。上带装不下溢出到下带。"""
    d = ImageDraw.Draw(Image.new("RGB", (8, 8)))
    items = sorted(range(len(anchors)), key=lambda i: anchors[i][0])
    sizes = [box_size(d, metas[i][0], metas[i][1], ft, fs) for i in range(len(anchors))]
    rowh = max(s[1] for s in sizes) + row_gap
    top_iv = [[] for _ in range(top_rows)]
    bot_iv = [[] for _ in range(bot_rows)]
    placed = [None] * len(anchors)
    pending = list(items)
    # 绝不丢弃：上带行数可自动扩展，直到全部放下
    while pending:
        progressed = False
        for i in list(pending):
            w, h = sizes[i]
            ax = anchors[i][0]
            got = None
            for r in range(len(top_iv)):
                x = place_in_row(top_iv[r], ax - w/2, w, W, margin)
                if x is not None:
                    top_iv[r].append((x, x + w)); top_iv[r].sort()
                    got = (x, top_y0 + r * rowh, x + w, top_y0 + r * rowh + h, "top")
                    break
            if got is None:
                for r in range(len(bot_iv)):
                    x = place_in_row(bot_iv[r], ax - w/2, w, W, margin)
                    if x is not None:
                        bot_iv[r].append((x, x + w)); bot_iv[r].sort()
                        y1 = bot_y1 - r * rowh - (reserved_bottom if r == 0 and reserved_bottom else 0)
                        got = (x, y1 - h, x + w, y1, "bot")
                        break
            if got is not None:
                placed[i] = got; pending.remove(i); progressed = True
        if not progressed:
            top_iv.append([])  # 所有行都放不下：自动加一行
    result = [(anchors[i], placed[i], metas[i]) for i in items]
    # 硬校验：无丢弃 + 同行盒子互不相交（违反即抛错，禁止带病出图）
    assert len(result) == len(items), "标签被丢弃"
    for a, box, m in result:
        for a2, box2, m2 in result:
            if box is not box2 and box[4] == box2[4] and abs(box[1] - box2[1]) < 1:
                assert box[2] <= box2[0] + 1 or box2[2] <= box[0] + 1, f"盒子重叠: {m[0]} vs {m2[0]}"
    return result

def draw_view(img_arr, cam, tgt, fov, callouts, fs_t, fs_s,
              top_rows, bot_rows, reserved_bottom=None, top_pad=10):
    im = Image.fromarray(img_arr).convert("RGBA")
    W, H = im.size
    ft = ImageFont.truetype(FONT, fs_t); fs = ImageFont.truetype(FONT, fs_s)
    anchors = project(cam, tgt, fov, W, H, [c[0] for c in callouts])
    metas = [(c[1], c[2]) for c in callouts]
    layer = Image.new("RGBA", im.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    bandH = fs_t + fs_s + 30
    lay = layout(W, H, anchors, metas, ft, fs, top_pad, top_rows,
                 H - 8, bot_rows, reserved_bottom=reserved_bottom)
    for a, box, (title, sub) in lay:
        x0, y0, x1, y1, band = box
        # 引线：锚点 → 盒靠近锚点的边中点
        ex, ey = (x0 + x1) / 2, (y1 + 3 if band == "top" else y0 - 3)
        if band == "bot":
            ey = y0 - 3
        d.line([a, (ex, ey)], fill=ACCENT + (200,), width=2)
        d.ellipse([a[0]-4, a[1]-4, a[0]+4, a[1]+4], fill=ACCENT)
    for a, box, (title, sub) in lay:
        x0, y0, x1, y1, band = box
        d.rounded_rectangle([x0, y0, x1, y1], 9, fill=(255, 255, 255, 224),
                            outline=(185, 198, 210), width=1)
        d.text((x0 + 11, y0 + 6), title, font=ft, fill=INK)
        d.text((x0 + 11, y0 + fs_t + 10), sub, font=fs, fill=(92, 108, 126))
    return Image.alpha_composite(im, layer).convert("RGB")

if __name__ == "__main__":
    import time; t0 = time.time()
    HERO_CAM, HERO_TGT, HERO_FOV = (-158, 78, 172), (2, 0, 0), 33
    hero_raw = render(HERO_CAM, HERO_TGT, HERO_FOV, 1560, 1080)
    hero = draw_view(hero_raw, HERO_CAM, HERO_TGT, HERO_FOV, [
        ((-61.3, 0, 0),   "① pH 电极凸头", "玻璃电极 · 伸出端面 1.5mm"),
        ((-53, 6, 12.7),  "② 防护栅网带", "8 道槽 · 挡草料护膜、瘤胃液自由接触"),
        ((-25, 13.8, 0),  "③ 医疗白哑光筒身", "PP/PEEK · 洁净观感 + 湿手防滑"),
        ((10, 13.8, 0),   "④ 标识区（激光直刻 DPM）", "瘤胃液泡 5 年仍可扫码 · 禁油墨"),
        ((38, 6, 12.7),   "⑤ pH 版识别色环", "12mm · 牧场 1 秒防错发"),
    ], 24, 18, top_rows=3, bot_rows=0)
    hero_d = ImageDraw.Draw(hero)
    note = "φ28 × 120 mm · 比竞品 smaXtec（φ35×132）更纤细，适配投喂枪"
    ft = ImageFont.truetype(FONT, 26); tw = hero_d.textlength(note, font=ft)
    W, H = hero.size
    hero_d.rounded_rectangle([W/2-tw/2-14, H-64, W/2+tw/2+14, H-18], 12,
                             fill=(255, 255, 255), outline=(190, 202, 214))
    hero_d.text((W/2-tw/2, H-58), note, font=ft, fill=INK)
    print("hero", round(time.time()-t0, 1))

    HC, HT, HF = (-98, 26, 66), (-52, 0, 0), 30
    head = draw_view(render(HC, HT, HF, 760, 470), HC, HT, HF, [
        ((-61.3, 0, 0),    "⑥ 电极凸头", "伸出 1.5mm · 防撞/防堵平衡"),
        ((-54, 0, 13.6),   "⑦ 圆头栅槽", "槽深 1.3mm · 护膜+液流"),
        ((-48.5, 0, 13.0), "⑧ 端盖密封界面", "径向限位 · 双重密封（内部）"),
    ], 18, 14, top_rows=2, bot_rows=0)
    TC, TT, TF = (118, 44, 74), (40, 0, 0), 30
    tail = draw_view(render(TC, TT, TF, 760, 470), TC, TT, TF, [
        ((38, 0, 13.6), "⑨ 识别色环", "x∈32-44 · 距尾曲面 2mm 净空"),
        ((56.5, 0, 5),  "⑩ 尾部圆顶", "内置天线区 · 无金属遮挡"),
    ], 18, 14, top_rows=1, bot_rows=0)
    PC, PT, PF = (4, 235, 2), (0, 0, 0), 30
    top = draw_view(render(PC, PT, PF, 760, 470), PC, PT, PF, [
        ((9, 13.8, 0),  "⑪ DataMatrix", "10×10mm · 扫码调标定记录"),
        ((25, 13.8, 0), "⑫ 型号 / S.N.", "激光刻印 · 禁油墨（5 年瘤胃液）"),
        ((38, 13.8, 0), "⑬ 色环", "与标识区留 3mm 避让"),
    ], 18, 14, top_rows=1, bot_rows=1)
    print("views", round(time.time()-t0, 1))

    W, H, PAD = 2440, 1620, 30
    sheet = Image.new("RGB", (W, H), (253, 253, 252))
    d = ImageDraw.Draw(sheet)
    d.text((PAD, 26), "RBC-100 pH 瘤胃胶囊 · 3D 外观效果图（设计注释版）v0.3",
           font=ImageFont.truetype(FONT, 40), fill=(26, 32, 44))
    d.text((PAD, 78), "关键设计点直注图上（连续编号 ①-⑬）：①-⑤ 主视图 · ⑥-⑧ 头部 · ⑨-⑩ 尾部 · ⑪-⑬ 标识区俯视",
           font=ImageFont.truetype(FONT, 22), fill=(113, 128, 150))
    sheet.paste(hero, (PAD, 118))
    x2 = PAD + 1560 + 22
    for i, (im, cap) in enumerate([(top, "俯视 · 标识区布局"), (head, "头部 · 传感窗特写"), (tail, "尾部 · 色环与天线圆顶")]):
        y = 118 + i * (470 + 14)
        sheet.paste(im, (x2, y))
        fc = ImageFont.truetype(FONT, 22)
        d.rounded_rectangle([x2 + 10, y + 470 - 44, x2 + 10 + d.textlength(cap, font=fc) + 22, y + 470 - 6],
                            8, fill=(255, 255, 255, 230), outline=(200, 210, 220))
        d.text((x2 + 21, y + 470 - 40), cap, font=fc, fill=(60, 74, 92))
    d.text((PAD, H - 26), "2026-10-02 · 瘤胃pH胶囊调研/外观概念 · 依据硬件设计规划 v1.3 §5/§6 · 程序化渲染+特征点投影注释 · 概念渲染非工程图纸",
           font=ImageFont.truetype(FONT, 18), fill=(160, 170, 182))
    out = "/Volumes/DEV/00-products-dev/硬件产品研发规划/01-研发规划/瘤胃pH胶囊调研/外观概念/05-归档/2026-10-01-RBC100pH-3D效果图-注释版.png"
    sheet.save(out)
    print("saved", round(time.time()-t0, 1), "s")
