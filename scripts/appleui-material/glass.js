/*
 * DiPlay B (iOS 27 refinement) — environment + glass renderer.
 *
 * Refinement over the baseline: the environment is a neutral titanium /
 * graphite field with silver folds instead of amber/indigo/teal light; the
 * glass rim uses a gentler, more even refraction profile with much less
 * dispersion and saturation, and text-bearing surfaces dim more so labels
 * stay clear.
 *
 * The environment (content layer) is drawn once into a canvas. Every glass
 * surface (functional layer) gets its own canvas whose pixels are computed
 * from that same environment: rim refraction (displacement along the edge
 * normal with a small per-channel spread), blur, saturation, luminosity
 * adjustment, tint and a thin specular rim. This is a CSS/canvas
 * approximation of a translucent material, not Apple's native renderer.
 */
(function () {
  'use strict';

  // ---------- environment -------------------------------------------------

  function glow(ctx, x, y, r, rgb, a) {
    const g = ctx.createRadialGradient(x, y, 0, x, y, r);
    g.addColorStop(0, `rgba(${rgb},${a})`);
    g.addColorStop(0.55, `rgba(${rgb},${a * 0.42})`);
    g.addColorStop(1, `rgba(${rgb},0)`);
    ctx.fillStyle = g;
    ctx.fillRect(0, 0, ctx.canvas.width, ctx.canvas.height);
  }

  // Folds of a satin sheet: each is a cubic curve across the screen with a
  // lit crest, a soft sheen above it and a shaded crease below it.
  const FOLDS = [
    { p: [[-0.03, 0.36], [0.20, 0.10], [0.44, -0.02], [1.03, 0.10]], sheen: 0.24, broad: 0.07, shade: 0.44, line: 0.74, hue: 'warm' },
    { p: [[-0.03, 0.70], [0.24, 0.40], [0.56, 0.74], [1.03, 0.30]], sheen: 0.34, broad: 0.15, shade: 0.54, line: 1.00, hue: 'warm' },
    { p: [[-0.03, 1.00], [0.30, 0.70], [0.62, 1.06], [1.03, 0.56]], sheen: 0.30, broad: 0.13, shade: 0.52, line: 0.92, hue: 'cool' },
    { p: [[0.26, 1.06], [0.52, 0.84], [0.80, 1.00], [1.03, 0.82]], sheen: 0.22, broad: 0.07, shade: 0.42, line: 0.68, hue: 'cool' }
  ];

  function curvePath(ctx, P, dy) {
    ctx.moveTo(P[0][0], P[0][1] + dy);
    ctx.bezierCurveTo(P[1][0], P[1][1] + dy, P[2][0], P[2][1] + dy, P[3][0], P[3][1] + dy);
  }

  function lineGradient(ctx, W, hue, a) {
    const g = ctx.createLinearGradient(0, 0, W, 0);
    // silver crests: near-white with only a trace of warm / cool
    if (hue === 'warm') {
      g.addColorStop(0.00, `rgba(236,226,214,${a * 0.10})`);
      g.addColorStop(0.20, `rgba(240,232,222,${a * 0.80})`);
      g.addColorStop(0.50, `rgba(250,248,244,${a})`);
      g.addColorStop(0.82, `rgba(226,230,238,${a * 0.75})`);
      g.addColorStop(1.00, `rgba(214,220,232,${a * 0.22})`);
    } else {
      g.addColorStop(0.00, `rgba(214,222,232,${a * 0.10})`);
      g.addColorStop(0.30, `rgba(226,232,240,${a * 0.70})`);
      g.addColorStop(0.60, `rgba(244,246,250,${a})`);
      g.addColorStop(1.00, `rgba(224,224,234,${a * 0.30})`);
    }
    return g;
  }

  function drawFold(ctx, W, H, f) {
    const P = f.p.map(([u, v]) => [u * W, v * H]);
    const OFF = 20000;

    // shaded crease below the crest (shadow-only stroke, blurred)
    ctx.save();
    ctx.beginPath();
    curvePath(ctx, P, 0);
    ctx.lineTo(W + 200, H + 400); ctx.lineTo(-200, H + 400); ctx.closePath();
    ctx.clip();
    ctx.beginPath();
    curvePath(ctx, P, -OFF);
    ctx.lineWidth = 40;
    ctx.strokeStyle = '#000';
    ctx.shadowColor = `rgba(3,5,14,${f.shade})`;
    ctx.shadowBlur = 46;
    ctx.shadowOffsetY = OFF + 30;
    ctx.stroke();
    ctx.restore();

    // sheen above the crest
    ctx.save();
    ctx.beginPath();
    curvePath(ctx, P, 0);
    ctx.lineTo(W + 200, -400); ctx.lineTo(-200, -400); ctx.closePath();
    ctx.clip();
    ctx.beginPath();
    curvePath(ctx, P, -OFF);
    ctx.lineWidth = 34;
    ctx.strokeStyle = '#000';
    ctx.shadowColor = f.hue === 'warm' ? `rgba(226,214,200,${f.sheen})` : `rgba(200,212,230,${f.sheen})`;
    ctx.shadowBlur = 64;
    ctx.shadowOffsetY = OFF - 18;
    ctx.stroke();
    if (f.broad) {
      ctx.lineWidth = 120;
      ctx.shadowColor = f.hue === 'warm' ? `rgba(214,200,184,${f.broad})` : `rgba(184,198,222,${f.broad})`;
      ctx.shadowBlur = 90;
      ctx.shadowOffsetY = OFF - 70;
      ctx.stroke();
    }
    ctx.restore();

    // the crest: glow + crisp core
    ctx.save();
    ctx.beginPath();
    curvePath(ctx, P, 0);
    ctx.lineCap = 'round';
    ctx.strokeStyle = lineGradient(ctx, W, f.hue, f.line * 0.75);
    ctx.lineWidth = 3;
    ctx.shadowColor = f.hue === 'warm' ? 'rgba(236,226,212,0.55)' : 'rgba(214,224,238,0.5)';
    ctx.shadowBlur = 16;
    ctx.stroke();
    ctx.shadowBlur = 0;
    ctx.lineWidth = 1.4;
    ctx.strokeStyle = lineGradient(ctx, W, f.hue, f.line);
    ctx.stroke();
    ctx.restore();
  }

  function drawEnvironment(ctx, W, H) {
    const base = ctx.createLinearGradient(0, 0, W * 0.25, H);
    // titanium / graphite field: low chroma, so the material reads as metal
    // and glass rather than as coloured light
    base.addColorStop(0, '#222429');
    base.addColorStop(0.6, '#17181c');
    base.addColorStop(1, '#0e0f12');
    ctx.fillStyle = base;
    ctx.fillRect(0, 0, W, H);

    glow(ctx, W * 0.08, H * 1.08, W * 0.56, '168,152,134', 0.46);  // warm titanium, low left
    glow(ctx, W * 0.88, H * -0.20, W * 0.60, '120,134,160', 0.44); // cool steel, top right
    glow(ctx, W * 0.62, H * 1.02, W * 0.40, '132,142,154', 0.22);  // neutral, low middle

    FOLDS.forEach(f => drawFold(ctx, W, H, f));

    // keep the brand corner calm and dark
    const v = ctx.createRadialGradient(W * 0.04, 0, 0, W * 0.04, 0, W * 0.2);
    v.addColorStop(0, 'rgba(12,13,16,0.55)');
    v.addColorStop(1, 'rgba(12,13,16,0)');
    ctx.fillStyle = v;
    ctx.fillRect(0, 0, W, H);
  }

  // ---------- blur --------------------------------------------------------

  function boxPass(src, dst, w, h, r, horizontal) {
    const norm = 1 / (2 * r + 1);
    if (horizontal) {
      for (let y = 0; y < h; y++) {
        const row = y * w * 3;
        for (let c = 0; c < 3; c++) {
          let acc = 0;
          for (let k = -r; k <= r; k++) acc += src[row + Math.min(w - 1, Math.max(0, k)) * 3 + c];
          for (let x = 0; x < w; x++) {
            dst[row + x * 3 + c] = acc * norm;
            const add = Math.min(w - 1, x + r + 1), rem = Math.max(0, x - r);
            acc += src[row + add * 3 + c] - src[row + rem * 3 + c];
          }
        }
      }
    } else {
      for (let x = 0; x < w; x++) {
        for (let c = 0; c < 3; c++) {
          let acc = 0;
          for (let k = -r; k <= r; k++) acc += src[Math.min(h - 1, Math.max(0, k)) * w * 3 + x * 3 + c];
          for (let y = 0; y < h; y++) {
            dst[y * w * 3 + x * 3 + c] = acc * norm;
            const add = Math.min(h - 1, y + r + 1), rem = Math.max(0, y - r);
            acc += src[add * w * 3 + x * 3 + c] - src[rem * w * 3 + x * 3 + c];
          }
        }
      }
    }
  }

  function blurRGB(buf, w, h, r, passes) {
    let a = buf, b = new Float32Array(buf.length);
    for (let i = 0; i < passes; i++) {
      boxPass(a, b, w, h, r, true);
      boxPass(b, a, w, h, r, false);
    }
    return a;
  }

  function downsample(buf, w, h, f) {
    const w2 = Math.ceil(w / f), h2 = Math.ceil(h / f);
    const out = new Float32Array(w2 * h2 * 3);
    for (let y = 0; y < h2; y++) for (let x = 0; x < w2; x++) {
      let r = 0, g = 0, b = 0, n = 0;
      for (let j = 0; j < f; j++) for (let i = 0; i < f; i++) {
        const sx = Math.min(w - 1, x * f + i), sy = Math.min(h - 1, y * f + j);
        const o = (sy * w + sx) * 3;
        r += buf[o]; g += buf[o + 1]; b += buf[o + 2]; n++;
      }
      const o = (y * w2 + x) * 3;
      out[o] = r / n; out[o + 1] = g / n; out[o + 2] = b / n;
    }
    return { data: out, w: w2, h: h2, scale: f };
  }

  // ---------- environment object -----------------------------------------

  function buildEnvironment(canvas, W, H) {
    canvas.width = W; canvas.height = H;
    const ctx = canvas.getContext('2d');
    drawEnvironment(ctx, W, H);
    const px = ctx.getImageData(0, 0, W, H).data;
    const rgb = new Float32Array(W * H * 3);
    for (let i = 0, j = 0; i < px.length; i += 4, j += 3) {
      rgb[j] = px[i]; rgb[j + 1] = px[i + 1]; rgb[j + 2] = px[i + 2];
    }
    const sharp = { data: rgb, w: W, h: H, scale: 1 };
    const light = { data: blurRGB(new Float32Array(rgb), W, H, 2, 2), w: W, h: H, scale: 1 };
    const medium = downsample(rgb, W, H, 2);
    medium.data = blurRGB(medium.data, medium.w, medium.h, 3, 3);   // sigma ≈ 7 px
    const heavy = downsample(rgb, W, H, 2);
    heavy.data = blurRGB(heavy.data, heavy.w, heavy.h, 6, 3);       // sigma ≈ 13 px
    return { W, H, sharp, light, medium, heavy };
  }

  // bilinear sample into out[0..2]
  function sample(src, x, y, out) {
    const s = src.scale;
    let fx = x / s - 0.5, fy = y / s - 0.5;
    if (fx < 0) fx = 0; if (fy < 0) fy = 0;
    if (fx > src.w - 1.001) fx = src.w - 1.001;
    if (fy > src.h - 1.001) fy = src.h - 1.001;
    const x0 = fx | 0, y0 = fy | 0, tx = fx - x0, ty = fy - y0;
    const d = src.data, w = src.w;
    const o00 = (y0 * w + x0) * 3, o10 = o00 + 3, o01 = o00 + w * 3, o11 = o01 + 3;
    for (let c = 0; c < 3; c++) {
      const a = d[o00 + c] + (d[o10 + c] - d[o00 + c]) * tx;
      const b = d[o01 + c] + (d[o11 + c] - d[o01 + c]) * tx;
      out[c] = a + (b - a) * ty;
    }
  }

  // ---------- glass variants ---------------------------------------------
  //  bevel    rim width that refracts (px)
  //  refract  max displacement at the rim (px)
  //  spread   per-channel difference of that displacement (dispersion)
  //  zoom     interior magnification (lens)
  //  interior/rim  which blurred source is seen through the middle / at the rim
  //  sat, gain     saturation and luminosity of what is seen through
  //  tint, tintA   dimming / colour layer (tintA interior, tintRim at the rim)
  //  haze          milky lift toward white
  //  spec          strength of the thin specular rim
  // Refined: thinner, even rim (profile below), dispersion cut to a trace,
  // saturation near neutral. Text-bearing content surfaces (panel / sidebar /
  // sheet) are the thick tier; controls stay clearer.
  const VARIANTS = {
    panel:   { bevel: 26, refract: 14, spread: 0.012, zoom: 0.00, interior: 'heavy',  rim: 'light', sat: 1.10, gain: 0.86, tint: [20, 21, 25], tintA: 0.52, tintRim: 0.18, haze: 0.022, spec: 0.80 },
    sidebar: { bevel: 26, refract: 14, spread: 0.012, zoom: 0.00, interior: 'heavy',  rim: 'light', sat: 1.10, gain: 0.86, tint: [20, 21, 25], tintA: 0.50, tintRim: 0.18, haze: 0.022, spec: 0.80 },
    sheet:   { bevel: 26, refract: 14, spread: 0.012, zoom: 0.00, interior: 'heavy',  rim: 'light', sat: 1.05, gain: 0.74, tint: [24, 25, 29], tintA: 0.64, tintRim: 0.26, haze: 0.024, spec: 0.85 },
    control: { bevel: 20, refract: 12, spread: 0.018, zoom: 0.030, interior: 'medium', rim: 'sharp', sat: 1.15, gain: 0.92, tint: [26, 27, 31], tintA: 0.34, tintRim: 0.10, haze: 0.055, spec: 1.0 },
    tile:    { bevel: 26, refract: 16, spread: 0.018, zoom: 0.035, interior: 'medium', rim: 'sharp', sat: 1.12, gain: 0.88, tint: [24, 25, 29], tintA: 0.40, tintRim: 0.12, haze: 0.045, spec: 1.0 },
    // selected tile: the same neutral glass, lifted (more luminous, milkier) — no coloured tint
    tileOn:  { bevel: 26, refract: 16, spread: 0.018, zoom: 0.035, interior: 'medium', rim: 'sharp', sat: 1.06, gain: 0.94, tint: [58, 60, 66], tintA: 0.40, tintRim: 0.14, haze: 0.080, spec: 1.15 }
  };

  const LX = -0.34, LY = -0.94; // light from the top, slightly leading side

  function renderGlass(cv, env, rect, radius, variantName) {
    const V = VARIANTS[variantName] || VARIANTS.panel;
    const w = Math.max(1, Math.round(rect.w)), h = Math.max(1, Math.round(rect.h));
    if (cv.width !== w) cv.width = w;
    if (cv.height !== h) cv.height = h;
    const ctx = cv.getContext('2d');
    const img = ctx.createImageData(w, h);
    const out = img.data;
    const r = Math.min(radius, w / 2, h / 2);
    const cx = w / 2, cy = h / 2, hx = w / 2 - r, hy = h / 2 - r;
    const gcx = rect.x + cx, gcy = rect.y + cy;
    const bevel = Math.min(V.bevel, r * 0.95 + 4, h / 2);
    const srcI = env[V.interior], srcR = env[V.rim];
    const tmp = [0, 0, 0], tA = [0, 0, 0], tB = [0, 0, 0];
    const tr = V.tint[0], tg = V.tint[1], tb = V.tint[2];

    for (let j = 0; j < h; j++) {
      const py = j + 0.5, dy = py - cy, ady = Math.abs(dy) - hy, sy = dy < 0 ? -1 : 1;
      for (let i = 0; i < w; i++) {
        const px = i + 0.5, dx = px - cx, adx = Math.abs(dx) - hx, sx = dx < 0 ? -1 : 1;
        let dist, nx, ny;
        if (adx > 0 && ady > 0) {
          const l = Math.sqrt(adx * adx + ady * ady) || 1e-6;
          dist = r - l; nx = (adx / l) * sx; ny = (ady / l) * sy;
        } else if (adx > ady) {
          dist = r - adx; nx = sx; ny = 0;
        } else {
          dist = r - ady; nx = 0; ny = sy;
        }
        const o = (j * w + i) * 4;
        const alpha = dist + 0.5;
        if (alpha <= 0) { out[o + 3] = 0; continue; }

        let s = dist / bevel; if (s > 1) s = 1; if (s < 0) s = 0;
        const k = 1 - s;                    // 1 at the edge, 0 inside the flat
        const ease = s * s * (3 - 2 * s);   // smoothstep for blending

        let gx = rect.x + px, gy = rect.y + py;
        if (V.zoom) { gx = gcx + (gx - gcx) * (1 - V.zoom); gy = gcy + (gy - gcy) * (1 - V.zoom); }

        let R, G, B;
        // even rim: a smooth ramp across the whole bevel instead of a spike at
        // the very edge, so bent lines read as a clean lens band
        const disp = V.refract * k * (0.55 + 0.45 * k);
        if (disp > 0.04) {
          // the rim bends light inward: sample toward the centre, per channel
          const dr = disp * (1 - V.spread), dg = disp, db = disp * (1 + V.spread);
          sample(srcR, gx - nx * dr, gy - ny * dr, tA); R = tA[0];
          sample(srcR, gx - nx * dg, gy - ny * dg, tA); G = tA[1];
          sample(srcR, gx - nx * db, gy - ny * db, tA); B = tA[2];
          if (ease > 0.001 && srcI !== srcR) {
            sample(srcI, gx - nx * dg, gy - ny * dg, tB);
            R += (tB[0] - R) * ease; G += (tB[1] - G) * ease; B += (tB[2] - B) * ease;
          }
        } else {
          sample(srcI, gx, gy, tmp); R = tmp[0]; G = tmp[1]; B = tmp[2];
        }

        // saturation + luminosity
        const L = 0.2126 * R + 0.7152 * G + 0.0722 * B;
        R = (L + (R - L) * V.sat) * V.gain;
        G = (L + (G - L) * V.sat) * V.gain;
        B = (L + (B - L) * V.sat) * V.gain;

        // tint / dimming layer (lighter at the rim so the edge stays clear)
        const ta = V.tintRim + (V.tintA - V.tintRim) * ease;
        R = R * (1 - ta) + tr * ta; G = G * (1 - ta) + tg * ta; B = B * (1 - ta) + tb * ta;

        // milky lift
        R += (255 - R) * V.haze; G += (255 - G) * V.haze; B += (255 - B) * V.haze;

        // light: thin specular rim + faint caustic inside the bevel
        const facing = nx * LX + ny * LY;           // >0 faces the light
        const f1 = facing > 0 ? facing : 0, f2 = facing < 0 ? -facing : 0;
        let line = 1.7 - dist; if (line < 0) line = 0; if (line > 1) line = 1;
        const spec = V.spec * (line * (0.16 + 0.70 * f1 * f1 + 0.34 * f2 * f2) + k * k * k * (0.10 * f1 + 0.07 * f2));
        R += (255 - R) * spec; G += (255 - G) * spec; B += (255 - B) * spec;

        out[o] = R; out[o + 1] = G; out[o + 2] = B;
        out[o + 3] = alpha >= 1 ? 255 : alpha * 255;
      }
    }
    ctx.putImageData(img, 0, 0);
  }

  window.GlassKit = { buildEnvironment, renderGlass, VARIANTS };
})();
