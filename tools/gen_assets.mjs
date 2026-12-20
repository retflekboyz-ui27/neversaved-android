#!/usr/bin/env node
// Generator ikon launcher Android + splash screen Neversaved dari foto logo asli
// (tools/icon-source.jpg). Murni JavaScript memakai jpeg-js + pngjs.
//
// Pemakaian:
//   node tools/gen_assets.mjs                -> android/app/src/main/res
//   node tools/gen_assets.mjs ../neversaved/public -> ikon web (judul opsional)
//
// Sumber gambar memiliki latar hitam dengan kotak kaca rounded-square di tengah.
// Skrip memotong kotak kaca (bbox terdeteksi 157..1098 x 161..1085) lalu memberi
// topeng rounded-rect transparan dengan anti-alias.

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import jpeg from "jpeg-js";
import { PNG } from "pngjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const RES_ROOT = path.join(HERE, "..", "android", "app", "src", "main", "res");

const BX0 = 157;
const BX1 = 1098;
const BY0 = 161;
const BY1 = 1085;
const RADIUS = 213;

const src = jpeg.decode(fs.readFileSync(path.join(HERE, "icon-source.jpg")), {
  useTArray: true,
  formatAsRGBA: true,
});
const SW = src.width;
const SH = src.height;

function clamp(v, lo, hi) {
  return v < lo ? lo : v > hi ? hi : v;
}

function sampleRgb(px, py, out) {
  // px, py dalam koordinat piksel sumber (pusat piksel di +0.5)
  const x = clamp(px - 0.5, 0, SW - 1);
  const y = clamp(py - 0.5, 0, SH - 1);
  const x0 = Math.floor(x);
  const y0 = Math.floor(y);
  const x1 = Math.min(SW - 1, x0 + 1);
  const y1 = Math.min(SH - 1, y0 + 1);
  const fx = x - x0;
  const fy = y - y0;
  const i00 = (y0 * SW + x0) * 4;
  const i10 = (y0 * SW + x1) * 4;
  const i01 = (y1 * SW + x0) * 4;
  const i11 = (y1 * SW + x1) * 4;
  for (let k = 0; k < 3; k++) {
    const a = src.data[i00 + k] * (1 - fx) + src.data[i10 + k] * fx;
    const b = src.data[i01 + k] * (1 - fx) + src.data[i11 + k] * fx;
    out[k] = a * (1 - fy) + b * fy;
  }
}

// Rounded rectangle SDF (negatif = di dalam) dalam koordinat sumber.
function roundedRectSdf(px, py) {
  const cx = (BX0 + BX1) / 2;
  const cy = (BY0 + BY1) / 2;
  const hw = (BX1 - BX0) / 2;
  const hh = (BY1 - BY0) / 2;
  const qx = Math.abs(px - cx) - (hw - RADIUS);
  const qy = Math.abs(py - cy) - (hh - RADIUS);
  const ax = Math.max(qx, 0);
  const ay = Math.max(qy, 0);
  return Math.min(Math.max(qx, qy), 0) + Math.hypot(ax, ay) - RADIUS;
}

// Render ikon kotak kaca penuh (RGBA, transparan di luar rounded-rect).
function renderGlassIcon(size) {
  const out = Buffer.alloc(size * size * 4);
  const SS = 3;
  const n = SS * SS;
  const tmp = new Float64Array(3);
  const w = BX1 - BX0;
  const h = BY1 - BY0;
  for (let dy = 0; dy < size; dy++) {
    for (let dx = 0; dx < size; dx++) {
      let r = 0;
      let g = 0;
      let b = 0;
      let a = 0;
      for (let sy = 0; sy < SS; sy++) {
        for (let sx = 0; sx < SS; sx++) {
          const u = (dx + (sx + 0.5) / SS) / size;
          const v = (dy + (sy + 0.5) / SS) / size;
          const sxSrc = BX0 + u * w;
          const sySrc = BY0 + v * h;
          // Anti-alias tepi topeng ~1.2 px sumber
          const sdf = roundedRectSdf(sxSrc, sySrc);
          const m = clamp(0.5 - sdf / 1.2, 0, 1);
          if (m <= 0) continue;
          sampleRgb(sxSrc, sySrc, tmp);
          r += tmp[0] * m;
          g += tmp[1] * m;
          b += tmp[2] * m;
          a += m;
        }
      }
      if (a > 0) {
        const i = (dy * size + dx) * 4;
        out[i] = Math.round(clamp(r / a, 0, 255));
        out[i + 1] = Math.round(clamp(g / a, 0, 255));
        out[i + 2] = Math.round(clamp(b / a, 0, 255));
        out[i + 3] = Math.round((a / n) * 255);
      }
    }
  }
  return out;
}

function blankCanvas(w, h, r, g, b, a) {
  const buf = Buffer.alloc(w * h * 4);
  for (let i = 0; i < w * h; i++) {
    buf[i * 4] = r;
    buf[i * 4 + 1] = g;
    buf[i * 4 + 2] = b;
    buf[i * 4 + 3] = a;
  }
  return buf;
}

// Tempelkan ikon RGBA (srcSize) ke kanvas (dstW x dstH) di tengah dengan offset + clip opsional.
function composite(target, dstW, dstH, srcBuf, srcSize, ox, oy, clipCircle) {
  for (let y = 0; y < srcSize; y++) {
    const ty = y + oy;
    if (ty < 0 || ty >= dstH) continue;
    for (let x = 0; x < srcSize; x++) {
      const tx = x + ox;
      if (tx < 0 || tx >= dstW) continue;
      const si = (y * srcSize + x) * 4;
      const sa = srcBuf[si + 3] / 255;
      if (sa <= 0) continue;
      let clip = 1;
      if (clipCircle) {
        const dist = Math.hypot(tx + 0.5 - dstW / 2, ty + 0.5 - dstH / 2);
        clip = clamp(dstW / 2 - dist + 0.5, 0, 1);
        if (clip <= 0) continue;
      }
      const a = sa * clip;
      const di = (ty * dstW + tx) * 4;
      target[di] = Math.round(srcBuf[si] * a + target[di] * (1 - a));
      target[di + 1] = Math.round(srcBuf[si + 1] * a + target[di + 1] * (1 - a));
      target[di + 2] = Math.round(srcBuf[si + 2] * a + target[di + 2] * (1 - a));
      target[di + 3] = Math.round(255 * a + target[di + 3] * (1 - a));
    }
  }
}

// Foreground adaptive icon: kanvas 108dp transparan, logo di area terlihat tengah 72dp.
function renderAdaptiveForeground(canvasSize) {
  const out = Buffer.alloc(canvasSize * canvasSize * 4);
  const inner = Math.round((canvasSize * 72) / 108);
  const icon = renderGlassIcon(inner);
  const off = Math.round((canvasSize - inner) / 2);
  composite(out, canvasSize, canvasSize, icon, inner, off, off, false);
  return out;
}

// Legacy round icon: lingkaran hitam + logo kaca di dalamnya (clip lingkaran).
function renderRoundIcon(size) {
  const out = blankCanvas(size, size, 0, 0, 0, 0);
  // lingkaran hitam opaque
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      const dist = Math.hypot(x + 0.5 - size / 2, y + 0.5 - size / 2);
      const a = clamp(size / 2 - dist + 0.5, 0, 1);
      if (a <= 0) continue;
      const i = (y * size + x) * 4;
      out[i] = 0;
      out[i + 1] = 0;
      out[i + 2] = 0;
      out[i + 3] = Math.round(a * 255);
    }
  }
  const inner = Math.round(size * 0.78);
  const icon = renderGlassIcon(inner);
  const off = Math.round((size - inner) / 2);
  composite(out, size, size, icon, inner, off, off, true);
  return out;
}

function renderOpaqueIcon(size, ratio = 0.86) {
  const out = blankCanvas(size, size, 0, 0, 0, 255);
  const inner = Math.round(size * ratio);
  const icon = renderGlassIcon(inner);
  const off = Math.round((size - inner) / 2);
  composite(out, size, size, icon, inner, off, off, false);
  return out;
}

function renderSplash(w, h) {
  const out = blankCanvas(w, h, 0, 0, 0, 255);
  const inner = Math.round(Math.min(w, h) * 0.32);
  const icon = renderGlassIcon(inner);
  const ox = Math.round((w - inner) / 2);
  const oy = Math.round((h - inner) / 2);
  composite(out, w, h, icon, inner, ox, oy, false);
  return out;
}

function writePng(file, w, h, rgba) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const png = new PNG({ width: w, height: h });
  rgba.copy(png.data);
  fs.writeFileSync(file, PNG.sync.write(png));
}

function main() {
  const densities = { mdpi: 48, hdpi: 72, xhdpi: 96, xxhdpi: 144, xxxhdpi: 192 };

  for (const [d, sz] of Object.entries(densities)) {
    const dir = path.join(RES_ROOT, `mipmap-${d}`);
    writePng(path.join(dir, "ic_launcher.png"), sz, sz, renderGlassIcon(sz));
    writePng(path.join(dir, "ic_launcher_round.png"), sz, sz, renderRoundIcon(sz));
    const fsz = Math.round((sz * 108) / 48);
    writePng(path.join(dir, "ic_launcher_foreground.png"), fsz, fsz, renderAdaptiveForeground(fsz));
  }

  const splashFiles = [
    ["drawable/splash.png", 480, 320],
    ["drawable-land-mdpi/splash.png", 480, 320],
    ["drawable-land-hdpi/splash.png", 800, 480],
    ["drawable-land-xhdpi/splash.png", 1280, 720],
    ["drawable-land-xxhdpi/splash.png", 1600, 960],
    ["drawable-land-xxxhdpi/splash.png", 1920, 1280],
    ["drawable-port-mdpi/splash.png", 320, 480],
    ["drawable-port-hdpi/splash.png", 480, 800],
    ["drawable-port-xhdpi/splash.png", 720, 1280],
    ["drawable-port-xxhdpi/splash.png", 960, 1600],
    ["drawable-port-xxxhdpi/splash.png", 1280, 1920],
  ];
  for (const [rel, w, h] of splashFiles) {
    writePng(path.join(RES_ROOT, rel), w, h, renderSplash(w, h));
  }

  // Opsional: ikon web (192, 512, apple 180) untuk repo web.
  const webDir = process.argv[2];
  if (webDir) {
    writePng(path.join(webDir, "icon-192.png"), 192, 192, renderGlassIcon(192));
    writePng(path.join(webDir, "icon-512.png"), 512, 512, renderGlassIcon(512));
    writePng(path.join(webDir, "apple-icon.png"), 180, 180, renderOpaqueIcon(180, 0.88));
    writePng(path.join(webDir, "icon.png"), 512, 512, renderOpaqueIcon(512, 0.9));
  }

  console.log("assets generated" + (webDir ? ` (+ web icons in ${webDir})` : ""));
}

main();
