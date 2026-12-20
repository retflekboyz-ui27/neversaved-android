#!/usr/bin/env python3
"""Generate Neversaved launcher icons and splash screens without external deps.

Logo geometry follows public/icon.svg in the web repo:
dark gradient rounded square + white upload arrow + baseline.
"""
import math
import os
import struct
import zlib

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "android", "app", "src", "main", "res")

STOPS = [
    (0.0, (0x3A, 0x3A, 0x41)),
    (0.55, (0x14, 0x14, 0x17)),
    (1.0, (0x05, 0x05, 0x06)),
]
FG = (0xF6, 0xF6, 0xF7)
ARROW = [(256, 96), (150, 208), (218, 208), (218, 344), (294, 344), (294, 208), (362, 208)]
BASE_A = (128, 360)
BASE_B = (384, 360)
BASE_R = 13.0


def grad_color(t):
    t = max(0.0, min(1.0, t))
    for i in range(len(STOPS) - 1):
        t0, c0 = STOPS[i]
        t1, c1 = STOPS[i + 1]
        if t <= t1:
            f = 0.0 if t1 == t0 else (t - t0) / (t1 - t0)
            return tuple(int(round(c0[k] + (c1[k] - c0[k]) * f)) for k in range(3))
    return STOPS[-1][1]


def in_poly(x, y, poly):
    inside = False
    n = len(poly)
    j = n - 1
    for i in range(n):
        xi, yi = poly[i]
        xj, yj = poly[j]
        if (yi > y) != (yj > y):
            if x < (xj - xi) * (y - yi) / (yj - yi) + xi:
                inside = not inside
        j = i
    return inside


def seg_dist(x, y, ax, ay, bx, by):
    dx, dy = bx - ax, by - ay
    t = ((x - ax) * dx + (y - ay) * dy) / (dx * dx + dy * dy)
    t = max(0.0, min(1.0, t))
    return math.hypot(x - (ax + t * dx), y - (ay + t * dy))


def in_fg(x, y):
    if in_poly(x, y, ARROW):
        return True
    return seg_dist(x, y, BASE_A[0], BASE_A[1], BASE_B[0], BASE_B[1]) <= BASE_R


def in_round_rect(x, y, rx, ry, hw, hh, r):
    dx = abs(x - rx) - (hw - r)
    dy = abs(y - ry) - (hh - r)
    if dx <= 0 and dy <= 0:
        return True
    if dx > 0 and dy <= 0:
        return dx <= r
    if dx <= 0 and dy > 0:
        return dy <= r
    return dx * dx + dy * dy <= r * r


def render_icon(size, shape="square", foreground_only=False, logo_scale=1.0):
    """Render icon as RGBA bytes. Coordinates are evaluated in 512 viewBox space."""
    ss = 3
    out = bytearray(size * size * 4)
    scale = 512.0 / size
    # logo_scale < 1 shrinks logo around center (for adaptive foreground safe zone)
    inv = 1.0 / logo_scale if logo_scale != 1.0 else 1.0
    n = ss * ss
    for py in range(size):
        for px in range(size):
            acc_r = acc_g = acc_b = acc_a = 0.0
            for sy in range(ss):
                for sx in range(ss):
                    vx = (px + (sx + 0.5) / ss) * scale
                    vy = (py + (sy + 0.5) / ss) * scale
                    if foreground_only:
                        alpha = 1.0 if in_fg(vx, vy) else 0.0
                        if alpha:
                            acc_r += FG[0]
                            acc_g += FG[1]
                            acc_b += FG[2]
                            acc_a += 1.0
                        continue
                    if logo_scale != 1.0:
                        cx = cy = 256.0
                        vx = cx + (vx - cx) * inv
                        vy = cy + (vy - cy) * inv
                    if shape == "circle":
                        inside = (vx - 256) ** 2 + (vy - 256) ** 2 <= 256 ** 2
                    else:
                        inside = in_round_rect(vx, vy, 256, 256, 256, 256, 112)
                    if not inside:
                        continue
                    if in_fg(vx, vy):
                        acc_r += FG[0]
                        acc_g += FG[1]
                        acc_b += FG[2]
                    else:
                        c = grad_color((vx + vy) / 1024.0)
                        acc_r += c[0]
                        acc_g += c[1]
                        acc_b += c[2]
                    acc_a += 1.0
            if acc_a > 0:
                i = (py * size + px) * 4
                out[i] = int(round(acc_r / acc_a))
                out[i + 1] = int(round(acc_g / acc_a))
                out[i + 2] = int(round(acc_b / acc_a))
                out[i + 3] = int(round(255 * acc_a / n))
    return out


def png_bytes(w, h, rgba):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    stride = w * 4
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        raw.extend(rgba[y * stride : (y + 1) * stride])
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(bytes(raw), 9))
        + chunk(b"IEND", b"")
    )


def write(path, w, h, rgba):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png_bytes(w, h, rgba))


def render_splash(w, h):
    bg = bytearray(bytes((5, 5, 6, 255)) * (w * h))
    logo = max(48, min(w, h) * 34 // 100)
    icon = render_icon(logo, "square")
    ox = (w - logo) // 2
    oy = (h - logo) // 2
    for y in range(logo):
        for x in range(logo):
            si = (y * logo + x) * 4
            a = icon[si + 3] / 255.0
            if a <= 0:
                continue
            di = ((oy + y) * w + ox + x) * 4
            for k in range(3):
                bg[di + k] = int(round(icon[si + k] * a + bg[di + k] * (1 - a)))
    return bg


def main():
    densities = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for d, sz in densities.items():
        mdir = os.path.join(ROOT, f"mipmap-{d}")
        write(os.path.join(mdir, "ic_launcher.png"), sz, sz, render_icon(sz, "square"))
        write(os.path.join(mdir, "ic_launcher_round.png"), sz, sz, render_icon(sz, "circle"))
        # Foreground adaptive: 108dp canvas, logo drawn in central ~66dp safe zone.
        fsz = sz * 108 // 48
        fg = render_icon(fsz, "square", foreground_only=True, logo_scale=0.92)
        write(os.path.join(mdir, "ic_launcher_foreground.png"), fsz, fsz, fg)

    # Splash screens: dark background + centered logo.
    splash_files = [
        ("drawable/splash.png", 480, 320),
        ("drawable-land-mdpi/splash.png", 480, 320),
        ("drawable-land-hdpi/splash.png", 800, 480),
        ("drawable-land-xhdpi/splash.png", 1280, 720),
        ("drawable-land-xxhdpi/splash.png", 1600, 960),
        ("drawable-land-xxxhdpi/splash.png", 1920, 1280),
        ("drawable-port-mdpi/splash.png", 320, 480),
        ("drawable-port-hdpi/splash.png", 480, 800),
        ("drawable-port-xhdpi/splash.png", 720, 1280),
        ("drawable-port-xxhdpi/splash.png", 960, 1600),
        ("drawable-port-xxxhdpi/splash.png", 1280, 1920),
    ]
    for rel, w, h in splash_files:
        write(os.path.join(ROOT, rel), w, h, render_splash(w, h))
    print("assets generated")


if __name__ == "__main__":
    main()
