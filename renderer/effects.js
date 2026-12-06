/* ============================================================================================
   JarGlass — arka plan efekti: şimşek fırtınası.
   Tamamen kendi başına çalışır (media.js'e dokunmaz). Sese tepki için media.js'in yazdığı
   --beat CSS değişkenini okur; ses yoksa kendi ritmiyle animasyon sürer.
   Ayarlar: "Renk ve efektler" panelindeki #thStorm anahtarı + localStorage.
   --anim = 0 (Kapalı) ya da data-bgmotion="off" iken efektler durur.
   ============================================================================================ */
(() => {
  'use strict';
  const root = document.documentElement;
  const canvas = document.getElementById('fxCanvas');
  if (!canvas) return;
  const ctx = canvas.getContext('2d', { alpha: true });

  // ---- ayarlar (kalıcı) --------------------------------------------------------------------
  const KEY = 'jg.fx.v1';
  const defaults = { storm: true };
  let cfg = defaults;
  try { cfg = Object.assign({}, defaults, JSON.parse(localStorage.getItem(KEY) || '{}')); } catch { /* ignore */ }
  const save = () => { try { localStorage.setItem(KEY, JSON.stringify(cfg)); } catch { /* ignore */ } };

  // ---- boyut / DPR -------------------------------------------------------------------------
  let W = 0, H = 0, DPR = 1;
  function resize() {
    DPR = Math.min(2, window.devicePixelRatio || 1);
    W = window.innerWidth;
    H = window.innerHeight;
    canvas.width = Math.round(W * DPR);
    canvas.height = Math.round(H * DPR);
    ctx.setTransform(DPR, 0, 0, DPR, 0, 0);
  }

  // ---- CSS'ten okunan değerler (tema rengi, hız, beat) -------------------------------------
  let accentH = 210, animMul = 1, slowRead = 0;
  function readSlow() {
    const cs = getComputedStyle(root);
    accentH = parseFloat(cs.getPropertyValue('--ah')) || 210;
    const a = parseFloat(cs.getPropertyValue('--anim'));
    animMul = isNaN(a) ? 1 : a;
  }
  const beatNow = () => parseFloat(getComputedStyle(root).getPropertyValue('--beat')) || 0;

  function effectsAllowed() {
    if (root.dataset.anim === 'off' || animMul === 0) return false;
    if (root.dataset.bgmotion === 'off') return false;
    return true;
  }

  // ---- ŞİMŞEK FIRTINASI --------------------------------------------------------------------
  // Merkez çevresinde yavaşça DÖNEN bir açı; çakmalar bu açıdan fırlar, böylece şimşekler
  // arka planda döner gibi süpürür. Beat (bas vuruşu) geldikçe çakma olur; ses yoksa periyodik.
  let bolts = [];       // aktif çakmalar (sönerek kaybolur)
  let sweepAngle = 0;   // dönen süpürme açısı
  let nextAuto = 6;     // bir sonraki otomatik çakmaya kalan süre (sn)
  let flash = 0;        // tam ekran parlama 0..1

  function makeBolt(intensity) {
    const cx = W * (0.3 + Math.random() * 0.4);
    const cy = -20;
    // süpürme açısından hedef nokta (ekranın içine doğru)
    sweepAngle += 0.6 + Math.random() * 0.8;
    const ang = sweepAngle + (Math.random() - 0.5) * 0.5;
    const len = H * (0.7 + Math.random() * 0.5);
    const ex = cx + Math.cos(ang - Math.PI / 2) * len * 0.35 + (Math.random() - 0.5) * W * 0.3;
    const ey = cy + Math.sin(ang - Math.PI / 2) * 0 + len; // aşağı doğru
    const main = jaggedPath(cx, cy, ex, ey, 14, 42);
    const branches = [];
    const nb = 2 + ((Math.random() * 3) | 0);
    for (let i = 0; i < nb; i++) {
      const idx = 3 + ((Math.random() * (main.length - 5)) | 0);
      const p = main[idx];
      const bx = p.x + (Math.random() - 0.5) * W * 0.22;
      const by = p.y + Math.random() * H * 0.2;
      branches.push(jaggedPath(p.x, p.y, bx, by, 6, 22));
    }
    bolts.push({ main, branches, life: 1, intensity: Math.min(1.4, 0.7 + intensity) });
    flash = Math.min(1, flash + 0.35 + intensity * 0.5);
  }
  function jaggedPath(x1, y1, x2, y2, steps, jitter) {
    const pts = [];
    for (let i = 0; i <= steps; i++) {
      const t = i / steps;
      const nx = x1 + (x2 - x1) * t;
      const ny = y1 + (y2 - y1) * t;
      const off = (i === 0 || i === steps) ? 0 : (Math.random() - 0.5) * jitter * (1 - Math.abs(t - 0.5));
      pts.push({ x: nx + off, y: ny + (Math.random() - 0.5) * jitter * 0.4 });
    }
    return pts;
  }
  function stroke(pts, width, color, alpha) {
    if (pts.length < 2) return;
    ctx.beginPath();
    ctx.moveTo(pts[0].x, pts[0].y);
    for (let i = 1; i < pts.length; i++) ctx.lineTo(pts[i].x, pts[i].y);
    ctx.lineWidth = width;
    ctx.strokeStyle = color;
    ctx.globalAlpha = alpha;
    ctx.stroke();
  }
  function drawStorm(dt, beat) {
    sweepAngle += dt * 0.5; // sürekli yavaş dönüş ("şimşekler dönsün")
    // otomatik tetik + beat tetiği
    nextAuto -= dt;
    if (nextAuto <= 0) { makeBolt(0.2 + Math.random() * 0.3); nextAuto = 8 + Math.random() * 9; }
    if (beat > 0.78 && bolts.length < 2 && Math.random() < 0.3) makeBolt(beat);

    flash = Math.max(0, flash - dt * 2.4);
    if (flash > 0.001) {
      ctx.globalCompositeOperation = 'lighter';
      const fg = ctx.createRadialGradient(W / 2, -H * 0.1, 0, W / 2, -H * 0.1, H * 1.2);
      fg.addColorStop(0, `hsla(${accentH} 95% 78% / ${flash * 0.22})`);
      fg.addColorStop(1, 'hsla(0 0% 100% / 0)');
      ctx.fillStyle = fg;
      ctx.globalAlpha = 1;
      ctx.fillRect(0, 0, W, H);
    }

    ctx.globalCompositeOperation = 'lighter';
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    for (const b of bolts) {
      b.life -= dt * 3.0;
      const a = Math.max(0, b.life) * b.intensity;
      if (a <= 0) continue;
      const glow = `hsla(${accentH} 90% 72% / ${a * 0.5})`;
      const core = `hsla(${accentH} 40% 98% / ${a})`;
      // dış parıltı
      ctx.shadowColor = `hsl(${accentH} 95% 70%)`;
      ctx.shadowBlur = 24 * a;
      stroke(b.main, 5.5, glow, a * 0.6);
      for (const br of b.branches) stroke(br, 3, glow, a * 0.4);
      // parlak çekirdek
      ctx.shadowBlur = 8 * a;
      stroke(b.main, 1.8, core, a);
      for (const br of b.branches) stroke(br, 1.1, core, a * 0.8);
    }
    ctx.shadowBlur = 0;
    ctx.globalAlpha = 1;
    ctx.globalCompositeOperation = 'source-over';
    bolts = bolts.filter((b) => b.life > 0);
  }

  // ---- döngü -------------------------------------------------------------------------------
  let last = performance.now();
  function frame(now) {
    requestAnimationFrame(frame);
    let dt = (now - last) / 1000;
    last = now;
    if (dt > 0.05) dt = 0.05; // sekme arka plandayken sıçramayı sınırla
    if (++slowRead % 20 === 0) readSlow();

    ctx.clearRect(0, 0, W, H);
    if (document.hidden || !effectsAllowed()) return;

    const beat = beatNow();
    if (cfg.storm) drawStorm(dt, beat);
  }

  // ---- ayar anahtarı (tema paneline eklenen #thStorm) --------------------------------------
  function bindToggle(id, key) {
    const el = document.getElementById(id);
    if (!el) return;
    el.checked = cfg[key];
    el.addEventListener('change', (e) => { cfg[key] = e.target.checked; save(); });
  }
  function init() {
    bindToggle('thStorm', 'storm');
    readSlow();
    resize();
    requestAnimationFrame(frame);
  }

  window.addEventListener('resize', resize);
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
