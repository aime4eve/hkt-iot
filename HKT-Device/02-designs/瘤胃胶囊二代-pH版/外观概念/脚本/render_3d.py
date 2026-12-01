#!/usr/bin/env python3
"""RBC-100 pH 瘤胃胶囊 3D 概念渲染（SDF raymarching，离线无依赖网页）。

几何按硬件设计规划 v1.1 §5/§6 真实尺寸：总长120mm、φ28mm 圆柱+半球端、
头部 9.5mm 栅网带（8 道圆头槽，深1.3mm）、电极凸头（φ6.8，伸出1.5mm）、
尾部 12mm 识别色环（x∈[38,50]）、标识区（DataMatrix+文字条占位）。
输出：外观概念/01-设计基准/2026-10-01-RBC100pH-3D效果图.png 与 旋转预览.gif
"""
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageSequence

F32 = np.float32
HEAD = "glass"  # "glass"=玻璃复合电极版（栅网+球泡凸头） "isfet"=固态版（平头端面窗+浅缝+双细环）
# ---------- 几何参数（mm） ----------
BODY_R, HALF_SEG = 14.0, 46.0        # φ28，柱段 x∈[-46,46]
GROOVE_X0, GROOVE_X1, GDEPTH = -58.5, -49.0, 1.3   # 栅网带
N_SLOTS, SLOT_HALF_DEG = 8, 7.0      # 8 道槽，角宽 ~14°
NUB_A, NUB_B, NUB_R = -61.2, -58.6, 3.4            # 电极凸头（尖到 -61.2，球端面在 -60）
RING_X0, RING_X1 = 32.0, 44.0        # 色环
GROUND_Y = -24.0

def sdf_obj(px, py, pz):
    """物体 SDF（不含地面）。栅槽用半径调制近似，步进系数已保守。"""
    ax = np.clip(px, -HALF_SEG, HALF_SEG)
    qx, qy, qz = px - ax, py, pz
    # 栅槽：带内 × 角向槽位 → 有效半径下凹
    r_eff = np.full_like(px, BODY_R)
    in_band = (px > GROOVE_X0) & (px < GROOVE_X1)
    th = np.degrees(np.arctan2(pz, qy))                    # -180..180，0=+Y
    tw = np.abs(((th + 22.5) % 45.0) - 22.5)               # 到最近槽中心角距
    slot = np.clip((SLOT_HALF_DEG - tw) / 4.0, 0, 1)       # 圆头槽截面
    groove = in_band.astype(F32) * slot * np.clip((px - (GROOVE_X0 - 1.5)) / 2.0, 0, 1) \
             * np.clip(((GROOVE_X1 + 1.5) - px) / 2.0, 0, 1)
    r_eff = BODY_R - GDEPTH * groove
    d_body = np.sqrt(qx * qx + qy * qy + qz * qz) - r_eff
    if HEAD == "isfet":
        # 平头端面（敏感窗 φ≈13 平齐安装）+ 6 道浅轴向防堵缝
        in_band2 = (px > -58.6) & (px < -53.0)
        tw2 = np.abs(((th + 30.0) % 60.0) - 30.0)
        slot2 = np.clip((5.0 - tw2) / 2.5, 0, 1) * \
                np.clip((px + 58.6) / 1.5, 0, 1) * np.clip((-52.0 - px) / 1.5, 0, 1)
        r_eff = BODY_R - 0.55 * in_band2.astype(F32) * slot2
        d_body = np.sqrt(qx * qx + qy * qy + qz * qz) - r_eff
        d_body = np.maximum(d_body, (-58.6) - px)  # 削平端面
        groove = np.maximum(groove, in_band2.astype(F32) * slot2)
        return d_body, th, groove
    # 电极凸头（胶囊）
    bx = np.clip(px, NUB_A, NUB_B)
    d_nub = np.sqrt((px - bx) ** 2 + py * py + pz * pz) - NUB_R
    return np.minimum(d_body, d_nub), th, groove

def normal(px, py, pz, e=0.12):
    n = np.empty((*px.shape, 3), F32)
    d1, _, _ = sdf_obj(px+e, py, pz); d2, _, _ = sdf_obj(px-e, py, pz); n[..., 0] = d1 - d2
    d1, _, _ = sdf_obj(px, py+e, pz); d2, _, _ = sdf_obj(px, py-e, pz); n[..., 1] = d1 - d2
    d1, _, _ = sdf_obj(px, py, pz+e); d2, _, _ = sdf_obj(px, py, pz-e); n[..., 2] = d1 - d2
    n /= np.maximum(np.linalg.norm(n, axis=-1, keepdims=True), 1e-6)
    return n

def cam_basis(pos, tgt, fov_deg, w, h):
    f = np.tan(np.radians(fov_deg/2), dtype=F32)
    fwd = tgt - pos; fwd = fwd / np.linalg.norm(fwd)
    right = np.cross(fwd, np.array([0,1,0], F32)); right /= np.linalg.norm(right)
    up = np.cross(right, fwd)
    ys, xs = np.mgrid[0:h, 0:w].astype(F32)
    u = (xs/(w-1)*2-1) * f * (w/h)
    v = (1 - ys/(h-1)*2) * f
    d = fwd + u[...,None]*right + v[...,None]*up
    return d / np.linalg.norm(d, axis=-1, keepdims=True)

KEY = np.array([-0.42, 0.78, 0.46], F32); KEY /= np.linalg.norm(KEY)
FILL = np.array([0.62, 0.18, 0.52], F32); FILL /= np.linalg.norm(FILL)

def soft_shadow(px, py, pz, steps=22):
    t = np.full(px.shape, 0.8, F32); res = np.full(px.shape, 1.0, F32)
    alive = np.ones(px.shape, bool)
    for _ in range(steps):
        x = px + KEY[0]*t; y = py + KEY[1]*t; z = pz + KEY[2]*t
        d, _, _ = sdf_obj(x, y, z)
        m = alive & (d < 0.6)
        res = np.where(m, np.minimum(res, np.clip(9*d/np.maximum(t,1e-3), 0, 1)), res)
        t = np.where(alive, t + np.maximum(d, 0.05)*0.9, t)
        alive &= (t < 160) & (d > 0.05)
    return res

def material(px, py, pz, th, groove, view):
    dark, white, band, slotc = (0.16,0.19,0.24), (0.955,0.965,0.975), (0.87,0.905,0.93), (0.52,0.6,0.68)
    teal = (0.055,0.486,0.525); glass = (0.36,0.44,0.52)
    A = np.stack([np.full(px.shape, white[i], F32) for i in range(3)], -1)
    gloss = np.full(px.shape, 0.25, F32); shin = np.full(px.shape, 18.0, F32)
    # 栅网带
    m = px < -47.5
    for i in range(3): A[..., i] = np.where(m, band[i], A[..., i])
    ms = m & (groove > 0.2)
    for i in range(3): A[..., i] = np.where(ms, slotc[i], A[..., i])
    gloss = np.where(ms, 0.12, gloss)
    # 电极凸头
    axis_r = np.sqrt(py*py + pz*pz)
    mn = (px < -59.2) & (axis_r < NUB_R + 0.5)
    for i in range(3): A[..., i] = np.where(mn, glass[i], A[..., i])
    gloss = np.where(mn, 0.85, gloss); shin = np.where(mn, 60, shin)
    if HEAD == "isfet":
        # 固态版：平头端面=敏感窗（深青灰高光），双细环（32-36 / 40-44）
        mwin = (px < -58.55)
        win = (0.13, 0.28, 0.31)
        for i in range(3): A[..., i] = np.where(mwin, win[i], A[..., i])
        gloss = np.where(mwin, 0.75, gloss); shin = np.where(mwin, 50, shin)
        mr = ((px >= 32) & (px <= 36)) | ((px >= 40) & (px <= 44))
    else:
        mr = (px >= RING_X0) & (px <= RING_X1)
    for i in range(3): A[..., i] = np.where(mr, teal[i], A[..., i])
    gloss = np.where(mr, 0.5, gloss); shin = np.where(mr, 34, shin)
    # 标识区：DataMatrix 方块阵 + 两条文字占位条（顶面 θ∈[-32,32]）
    mtop = np.abs(th) < 34
    ci = np.floor((px - 2) / 2.2).astype(int); cj = np.floor((th + 34) / 5.0).astype(int)
    mdm = mtop & (px > 0) & (px < 18) & (((ci + cj) % 2) == 0)
    mb1 = mtop & (px > 21) & (px < 29) & (np.abs(th - 6) < 2.2)
    mb2 = mtop & (px > 21) & (px < 29) & (np.abs(th + 10) < 2.2)
    mk = mdm | mb1 | mb2
    for i in range(3): A[..., i] = np.where(mk, dark[i], A[..., i])
    return A, gloss, shin

def render(cam_pos, tgt, fov, w, h, chunk=90000):
    img = np.zeros((h, w, 3), F32); depth = np.zeros((h, w), F32)
    O = np.array(cam_pos, F32)
    dirs_full = cam_basis(O, np.array(tgt, F32), fov, w, h)
    for r0 in range(0, h, 256):
        for c0 in range(0, w, 256):
            rh, wc = min(256, h - r0), min(256, w - c0)
            D = dirs_full[r0:r0+rh, c0:c0+wc].reshape(-1, 3)
            Nn = D.shape[0]
            t = np.zeros(Nn, F32); hit = np.zeros(Nn, bool)
            ox, oy, oz = O
            for _ in range(110):
                x = ox + D[:,0]*t; y = oy + D[:,1]*t; z = oz + D[:,2]*t
                d, _, _ = sdf_obj(x, y, z)
                adv = d * 0.75
                step = np.maximum(adv, 0.02)
                t = np.where(hit, t, t + step)
                hit |= (d < 0.02) & (t < 700)
                if hit.all(): break
            # 地面
            tp = np.where(D[:,1] < -1e-6, (GROUND_Y - oy) / D[:,1], 1e9)
            use_g = (~hit) | (tp < t)
            t = np.where(use_g, tp, t)
            x = ox + D[:,0]*t; y = oy + D[:,1]*t; z = oz + D[:,2]*t
            d, th, gr = sdf_obj(x, y, z)
            nrm = normal(x, y, z)
            on_obj = ~use_g
            sh = soft_shadow(x.copy(), y.copy(), z.copy())
            A, gl, sn = material(x, y, z, th, gr, D)
            lam_k = np.clip(nrm @ KEY, 0, 1); lam_f = np.clip(nrm @ FILL, 0, 1)
            hv = KEY + D; hv /= np.maximum(np.linalg.norm(hv, axis=-1, keepdims=True), 1e-6)
            spec = np.clip(np.einsum('ij,ij->i', nrm, hv), 0, 1) ** sn * gl
            lit = 0.16 + 1.02*lam_k*(0.35 + 0.65*sh) + 0.16*lam_f
            fres = (1 - np.clip(np.einsum('ij,ij->i', nrm, -D), 0, 1)) ** 3 * 0.18
            col = A * lit[...,None] + spec[...,None] + fres[...,None]
            # 地面材质
            floor = np.array([0.905, 0.925, 0.94], F32)
            grad = np.clip((x - (-250)) / 500, 0, 1) * 0.08
            col = np.where(use_g[...,None], floor*(0.9 - grad[...,None]*0.0) * (0.55 + 0.45*sh)[...,None], col)
            # 背景（未命中任何）
            miss = (t > 690)
            bg_t = np.clip(D[:,1]*0.5+0.5, 0, 1)
            bg = np.stack([0.945 - 0.05*bg_t, 0.955 - 0.04*bg_t, 0.965 - 0.03*bg_t], -1).astype(F32)
            col = np.where(miss[...,None], bg, np.clip(col, 0, 1))
            img[r0:r0+rh, c0:c0+wc] = col.reshape(rh, wc, 3)
    return (img * 255).astype(np.uint8)

def render_cutout(cam_pos, tgt, fov, w, h):
    """透明底产品抠图：无地面、无背景，输出 RGBA（miss=透明）。供海报合成。"""
    img = np.zeros((h, w, 4), F32)
    O = np.array(cam_pos, F32)
    dirs_full = cam_basis(O, np.array(tgt, F32), fov, w, h)
    for r0 in range(0, h, 256):
        for c0 in range(0, w, 256):
            rh, wc = min(256, h - r0), min(256, w - c0)
            D = dirs_full[r0:r0+rh, c0:c0+wc].reshape(-1, 3)
            t = np.zeros(D.shape[0], F32); hit = np.zeros(D.shape[0], bool)
            ox, oy, oz = O
            for _ in range(110):
                x = ox + D[:,0]*t; y = oy + D[:,1]*t; z = oz + D[:,2]*t
                d, _, _ = sdf_obj(x, y, z)
                t = np.where(hit, t, t + np.maximum(d * 0.75, 0.02))
                hit |= (d < 0.02) & (t < 700)
                if hit.all(): break
            x = ox + D[:,0]*t; y = oy + D[:,1]*t; z = oz + D[:,2]*t
            d, th, gr = sdf_obj(x, y, z)
            nrm = normal(x, y, z)
            sh = soft_shadow(x.copy(), y.copy(), z.copy())
            A, gl, sn = material(x, y, z, th, gr, D)
            lam_k = np.clip(nrm @ KEY, 0, 1); lam_f = np.clip(nrm @ FILL, 0, 1)
            hv = KEY + D; hv /= np.maximum(np.linalg.norm(hv, axis=-1, keepdims=True), 1e-6)
            spec = np.clip(np.einsum('ij,ij->i', nrm, hv), 0, 1) ** sn * gl
            lit = 0.18 + 1.05*lam_k*(0.35 + 0.65*sh) + 0.18*lam_f
            fres = (1 - np.clip(np.einsum('ij,ij->i', nrm, -D), 0, 1)) ** 3 * 0.22
            col = np.clip(A * lit[...,None] + spec[...,None] + fres[...,None], 0, 1)
            alpha = (t < 700).astype(F32)
            img[r0:r0+rh, c0:c0+wc] = np.concatenate([col, alpha[...,None]], -1).reshape(rh, wc, 4)
    return Image.fromarray((img * 255).astype(np.uint8), "RGBA")

FONT = "/System/Library/Fonts/STHeiti Medium.ttc"
def caption(im, xy, size, text, fill=(40,50,62), anchor="la"):
    im.draw.text(xy, text, font=ImageFont.truetype(FONT, size), fill=fill, anchor=anchor)
    return im

if __name__ == "__main__":
    import time
    t0 = time.time()
    hero = Image.fromarray(render((-158, 78, 172), (2, 0, 0), 33, 1560, 1080))
    print("hero", round(time.time()-t0, 1), "s")
    head = Image.fromarray(render((-98, 26, 66), (-52, 0, 0), 30, 760, 470))
    tail = Image.fromarray(render((118, 44, 74), (40, 0, 0), 30, 760, 470))
    top = Image.fromarray(render((4, 235, 2), (0, 0, 0), 30, 760, 470))
    print("views", round(time.time()-t0, 1), "s")

    W, H, PAD = 2440, 1620, 30
    sheet = Image.new("RGB", (W, H), (253, 253, 252))
    d = ImageDraw.Draw(sheet)
    d.text((PAD, 26), "RBC-100 pH 瘤胃胶囊 · 3D 外观效果图 v0.1", font=ImageFont.truetype(FONT, 40), fill=(26,32,44))
    d.text((PAD, 78), "程序化渲染（尺寸=设计目标 φ28×120mm）：白哑光筒身 · 头部8道栅槽+电极凸头 · 尾部12mm识别色环 · 顶面标识区（DataMatrix+文字占位）",
           font=ImageFont.truetype(FONT, 22), fill=(113,128,150))
    sheet.paste(hero, (PAD, 118))
    d.text((PAD+10, 118+1080-42), "① 3/4 主视图", font=ImageFont.truetype(FONT, 26), fill=(26,32,44))
    x2 = PAD + 1560 + 22
    for i, (im, cap) in enumerate([(top, "② 俯视（标识区布局）"), (head, "③ 头部传感窗特写"), (tail, "④ 尾部色环与天线圆顶")]):
        y = 118 + i * (470 + 14)
        sheet.paste(im, (x2, y))
        d.text((x2+12, y+470-38), cap, font=ImageFont.truetype(FONT, 24), fill=(26,32,44))
    d.text((PAD, H-26), "2026-10-01 · 瘤胃pH胶囊调研/外观概念 · 依据硬件设计规划 v1.1 §5/§6 · 概念渲染非工程图纸",
           font=ImageFont.truetype(FONT, 18), fill=(160,170,182))
    sheet.save("/Volumes/DEV/00-products-dev/硬件产品研发规划/01-研发规划/瘤胃pH胶囊调研/外观概念/01-设计基准/2026-10-01-RBC100pH-3D效果图.png")
    print("sheet done", round(time.time()-t0, 1), "s")

    # 旋转预览 GIF
    frames = []
    for k in range(24):
        a = np.radians(k * 15)
        pos = (235*np.cos(a) - 40, 88, 235*np.sin(a))
        frames.append(Image.fromarray(render(pos, (0, 0, 0), 33, 640, 420)).quantize(colors=128))
    frames[0].save("/Volumes/DEV/00-products-dev/硬件产品研发规划/01-研发规划/瘤胃pH胶囊调研/外观概念/01-设计基准/2026-10-01-RBC100pH-旋转预览.gif",
                   save_all=True, append_images=frames[1:], duration=140, loop=0)
    print("gif done", round(time.time()-t0, 1), "s")
