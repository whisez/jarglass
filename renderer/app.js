'use strict';
/* global jg, Highlight */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const icon = (id, cls = '') => `<svg class="${cls}"><use href="#i-${id}"/></svg>`;
const sep = (p) => (p.includes('\\') ? '\\' : '/');
const dirname = (p) => p.slice(0, Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/')));
const basename = (p) => p.slice(Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/')) + 1);
const stripExt = (n) => n.replace(/\.(jar|zip|litemod)$/i, '');
const fmtNum = (n) => (n == null ? '—' : Number(n).toLocaleString('tr-TR'));
const fmtSize = (b) => (b > 1048576 ? (b / 1048576).toFixed(1) + ' MB' : b > 1024 ? Math.round(b / 1024) + ' KB' : b + ' B');
const fmtDur = (ms) => { const s = ms / 1000; return s < 60 ? s.toFixed(1) + ' sn' : Math.floor(s / 60) + ' dk ' + Math.round(s % 60) + ' sn'; };

// ======================================================================== power-up transition
// Real jagged electric-blue lightning bolts (midpoint-displaced zigzag SVG paths — not an icon,
// re-jagged every ~100ms while active so they visibly crackle/writhe) strike in from every edge of
// the screen ONE AT A TIME and STAY there; a bright pulse then visibly travels along each bolt into
// a glowing core in the center — a literal "power transfer" — ratcheting the core's charge up a
// notch per landing. Once every bolt has struck and transferred its power, the core detonates — a
// white blast, then a whole mass of ember-red sparks pop outward at once (no halo rings) — and
// `onPeak` fires right at the blast's whitest instant, so the finished content swaps in invisibly
// behind it. Paced to run at least ~15s at normal speed. Used when a decompile or protect job
// finishes.

// Jagged random-walk zigzag from (x1,y1) to (x2,y2): sharp, chaotic angular segments along the
// whole length (only tapering right at the two tips) — a real lightning bolt's shape, not a smooth
// wave. Re-calling this for the same endpoints yields a different crackle each time (used to make
// a struck bolt visibly writhe/re-strike instead of sitting as one static frozen shape).
function lightningPoints(x1, y1, x2, y2, segments, jag) {
  const dx = x2 - x1, dy = y2 - y1;
  const len = Math.hypot(dx, dy) || 1;
  const nx = -dy / len, ny = dx / len;
  const pts = [[x1, y1]];
  let drift = 0; // small persistent sideways bias so segments don't just cancel out into a straight average
  for (let i = 1; i < segments; i++) {
    const t = i / segments;
    const bx = x1 + dx * t, by = y1 + dy * t;
    const taper = Math.min(1, Math.min(t, 1 - t) * 4); // only tapers in the first/last ~25%
    drift += (Math.random() * 2 - 1) * jag * .5;
    drift = Math.max(-jag * 1.4, Math.min(jag * 1.4, drift));
    const off = (drift + (Math.random() * 2 - 1) * jag * .7) * Math.max(.1, taper);
    pts.push([bx + nx * off, by + ny * off]);
  }
  pts.push([x2, y2]);
  return pts;
}
const puPolyLen = (pts) => pts.reduce((s, p, i) => (i ? s + Math.hypot(p[0] - pts[i - 1][0], p[1] - pts[i - 1][1]) : 0), 0);
const puPolyStr = (pts) => pts.map((p) => p[0].toFixed(1) + ',' + p[1].toFixed(1)).join(' ');
const puPathD = (pts) => 'M' + pts.map((p) => p[0].toFixed(1) + ',' + p[1].toFixed(1)).join(' L');
// electric blue, with a little per-bolt variety so it still reads as crackling electricity
const puBlueHue = () => Math.round(198 + Math.random() * 30);

function buildPowerUpOverlay() {
  const ov = document.createElement('div');
  ov.id = 'powerupOverlay';
  ov.className = 'powerup-overlay';
  const W = window.innerWidth, H = window.innerHeight;
  const cx = W / 2, cy = H / 2;

  // Strike points spread across all four edges, then shuffled so arrivals mix edges rather than
  // marching around the screen one side at a time.
  const edgeN = 3;
  const strikes = [];
  for (let i = 0; i < edgeN; i++) strikes.push([W * (i + 1) / (edgeN + 1), -20]);
  for (let i = 0; i < edgeN; i++) strikes.push([W * (i + 1) / (edgeN + 1), H + 20]);
  for (let i = 0; i < edgeN - 1; i++) strikes.push([-20, H * (i + 1) / edgeN]);
  for (let i = 0; i < edgeN - 1; i++) strikes.push([W + 20, H * (i + 1) / edgeN]);
  for (let i = strikes.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [strikes[i], strikes[j]] = [strikes[j], strikes[i]];
  }

  // Each strike's endpoints are kept so the bolt can be regenerated (re-jagged) in place every
  // ~100ms while it's active — a real bolt crackles/writhes, it doesn't sit frozen. Target points
  // are tightly clustered (±8px) so every bolt visibly lands on the exact same spot as the core.
  const endpoints = strikes.map((s) => {
    const tx = cx + (Math.random() * 16 - 8), ty = cy + (Math.random() * 16 - 8);
    return { x1: s[0], y1: s[1], x2: tx, y2: ty, hue: puBlueHue() };
  });

  let svg = '';
  endpoints.forEach((e, i) => { svg += puBoltSvg(e, i); });

  ov.innerHTML = `<svg class="pu-svg">${svg}</svg><div class="pu-core"></div>`
    + `<canvas class="pu-canvas"></canvas><div class="powerup-flash"></div>`;
  ov.dataset.strikeCount = strikes.length;
  ov._puEndpoints = endpoints;
  ov._puCenter = { cx, cy, W, H };
  document.body.appendChild(ov);

  const canvas = $('.pu-canvas', ov);
  const dpr = Math.min(2, window.devicePixelRatio || 1);
  canvas.width = Math.round(W * dpr);
  canvas.height = Math.round(H * dpr);
  canvas.style.width = W + 'px';
  canvas.style.height = H + 'px';

  return ov;
}

// A dense, screen-filling burst of plain round spark dots rendered on <canvas> — true DOM particles
// can't scale to the "hundreds of thousands" this is asked to hit, a canvas with typed-array
// particle state and batched (hue × alpha bucket) fill() calls can. Each dot flies outward from the
// core with its own random angle/speed/size/lifetime, drifts with a little gravity, and fades out
// slowly and independently, scattering across the *entire* screen rather than staying near center.
function spawnSparkCanvasBurst(canvas, cx, cy, diag, mult) {
  const ctx = canvas.getContext('2d');
  const dpr = Math.min(2, window.devicePixelRatio || 1);
  const n = 100000;
  const x = new Float32Array(n), y = new Float32Array(n);
  const vx = new Float32Array(n), vy = new Float32Array(n);
  const size = new Float32Array(n), hue = new Uint8Array(n), dur = new Float32Array(n), life = new Float32Array(n);
  const hold = new Float32Array(n); // ms — each spark sits still in a dense bright cluster before launching
  for (let i = 0; i < n; i++) {
    const ang = Math.random() * Math.PI * 2;
    // biased toward slower speeds (sqrt of a random) so most sparks stay in a dense cloud near the
    // core, while a long tail still reaches every corner of the screen
    const speed = (0.03 + Math.sqrt(Math.random()) * 0.8) * diag;
    x[i] = cx; y[i] = cy;
    vx[i] = Math.cos(ang) * speed;
    vy[i] = Math.sin(ang) * speed;
    size[i] = (4 + Math.random() * 6) * dpr;
    hue[i] = Math.floor(Math.random() * 30); // red → orange
    dur[i] = (1100 + Math.random() * 1400) * mult; // ms — independent, staggered fade-outs
    hold[i] = Math.random() * 160 * mult;
  }
  const gravity = diag * 0.22; // px/s^2
  const HB = 10, AB = 6;
  const buckets = Array.from({ length: HB * AB }, () => []);
  let last = null, elapsed = 0;

  function frame(t) {
    if (last == null) last = t;
    const dt = Math.min(.04, (t - last) / 1000);
    last = t;
    elapsed += dt * 1000;
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    ctx.globalCompositeOperation = 'lighter'; // additive — overlapping sparks glow brighter instead of flattening
    for (const b of buckets) b.length = 0;
    let alive = false;
    for (let i = 0; i < n; i++) {
      if (life[i] >= 1) continue;
      life[i] += (dt * 1000) / dur[i];
      if (life[i] >= 1) continue;
      alive = true;
      if (elapsed >= hold[i]) {
        vx[i] *= (1 - .6 * dt);
        vy[i] *= (1 - .6 * dt);
        vy[i] += gravity * dt;
        x[i] += vx[i] * dt;
        y[i] += vy[i] * dt;
      }
      const a = life[i] < .5 ? 1 : 1 - (life[i] - .5) / .5;
      const ab = Math.min(AB - 1, Math.max(0, Math.round(a * (AB - 1))));
      const hb = Math.floor(hue[i] / (30 / HB));
      buckets[hb * AB + ab].push(i);
    }
    for (let hb = 0; hb < HB; hb++) {
      for (let ab = 0; ab < AB; ab++) {
        const list = buckets[hb * AB + ab];
        if (!list.length) continue;
        ctx.fillStyle = `hsla(${Math.round(hb * (30 / HB) + 4)}, 95%, 58%, ${(ab / (AB - 1)).toFixed(2)})`;
        ctx.beginPath();
        for (const i of list) {
          // a brief brighter/bigger "pop" in the first instant, so the burst reads immediately
          const popScale = life[i] < .12 ? 1 + (1 - life[i] / .12) * 1.6 : 1;
          const s = size[i] * popScale;
          ctx.rect(x[i] * dpr - (s - size[i]) / 2, y[i] * dpr - (s - size[i]) / 2, s, s);
        }
        ctx.fill();
      }
    }
    if (alive) requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
}

// Builds (or rebuilds, in place) one bolt's markup: a main jagged path (glow + bright core strokes),
// two independent short forks branching off it, and — only on first build — the traveling "power
// transfer" pulse that rides the main path into the core.
function puBoltSvg(e, i, withPulse = true) {
  const pts = lightningPoints(e.x1, e.y1, e.x2, e.y2, 11, 30);
  const len = Math.ceil(puPolyLen(pts));
  const str = puPolyStr(pts);
  let svg = `<polyline class="pu-lbolt glow" data-i="${i}" points="${str}" style="--len:${len};--lit-h:${e.hue};stroke-width:6;stroke-dasharray:${len};stroke-dashoffset:${len}"></polyline>`
    + `<polyline class="pu-lbolt core" data-i="${i}" points="${str}" style="--len:${len};stroke-width:1.8;stroke-dasharray:${len};stroke-dashoffset:${len}"></polyline>`;
  for (let f = 0; f < 2; f++) {
    const forkFrom = pts[Math.floor(pts.length * (.3 + f * .3 + Math.random() * .15))];
    const forkPts = lightningPoints(forkFrom[0], forkFrom[1], forkFrom[0] + (Math.random() * 140 - 70), forkFrom[1] + (Math.random() * 140 - 70), 5, 20);
    const forkLen = Math.ceil(puPolyLen(forkPts));
    svg += `<polyline class="pu-lbolt glow fork" data-i="${i}" points="${puPolyStr(forkPts)}" style="--len:${forkLen};--lit-h:${e.hue};stroke-width:3;stroke-dasharray:${forkLen};stroke-dashoffset:${forkLen};opacity:0"></polyline>`;
  }
  if (withPulse) {
    // the traveling "power transfer" pulse that rides the main bolt from its edge into the core
    svg += `<circle class="pu-pulse" data-i="${i}" r="0" style="--lit-h:${e.hue};offset-path:path('${puPathD(pts)}')"></circle>`;
  }
  return svg;
}

// Re-jaggeds a struck bolt's main path + forks in place (same endpoints, new random shape) for the
// crackling/writhing look of a real, still-active bolt.
function puRestrikeBolt(ov, i) {
  const e = ov._puEndpoints[i];
  const temp = document.createElement('div');
  temp.innerHTML = `<svg>${puBoltSvg(e, i, false)}</svg>`;
  const fresh = [...temp.querySelectorAll('polyline')];
  const live = $$(`.pu-lbolt[data-i="${i}"]`, ov);
  live.forEach((el, k) => {
    const f = fresh[k];
    if (!f) return;
    el.setAttribute('points', f.getAttribute('points'));
    const len = f.style.getPropertyValue('--len');
    el.style.setProperty('--len', len);
    el.style.strokeDasharray = len;
    // keep whatever dashoffset state the element is currently animating/holding at (0 once drawn,
    // or mid-draw-in) — only the shape (points/len) crackles, not the reveal progress.
  });
}

function playPowerUp(onPeak) {
  return new Promise((resolve) => {
    const root = document.documentElement;
    if (root.dataset.anim === 'off') { onPeak && onPeak(); resolve(); return; }
    const mult = Math.max(.15, Number(getComputedStyle(root).getPropertyValue('--anim')) || 1);

    const old = document.getElementById('powerupOverlay');
    if (old) old.remove();
    const ov = buildPowerUpOverlay();
    const strikeCount = Number(ov.dataset.strikeCount);
    const core = $('.pu-core', ov);
    const canvas = $('.pu-canvas', ov);
    const flash = $('.powerup-flash', ov);
    core.style.setProperty('--charge', '0');
    core.style.setProperty('--core-h', '210');

    // Paced so the full sequence runs at least ~15s at normal (--anim: 1) speed: one bolt strikes
    // every ~1.15s, its pulse reaches the core ~0.9s later, then a 1s hold before the ~3s detonation.
    const step = 1150 * mult;
    const strikeToPulseDelay = 280 * mult; // matches puBoltDraw's duration, so the pulse leaves right as the bolt finishes drawing in
    const pulseTravel = 650 * mult;        // matches puPulseGo's duration

    const struck = new Set();
    const crackleEvery = 100 * mult;
    const crackleTimer = setInterval(() => {
      struck.forEach((i) => puRestrikeBolt(ov, i));
    }, crackleEvery);

    requestAnimationFrame(() => {
      ov.classList.add('show');
      for (let i = 0; i < strikeCount; i++) {
        setTimeout(() => {
          $$(`.pu-lbolt[data-i="${i}"]`, ov).forEach((b) => { b.style.opacity = ''; b.classList.add('strike'); });
          struck.add(i);
          setTimeout(() => {
            const pulse = $(`.pu-pulse[data-i="${i}"]`, ov);
            if (pulse) pulse.classList.add('go');
            setTimeout(() => {
              core.style.setProperty('--charge', String((i + 1) / strikeCount));
              core.style.setProperty('--core-h', String(puBlueHue()));
              core.classList.remove('tick'); void core.offsetWidth; core.classList.add('tick');
            }, pulseTravel);
          }, strikeToPulseDelay);
        }, i * step);
      }

      const lastPulseLandsAt = (strikeCount - 1) * step + strikeToPulseDelay + pulseTravel;
      const holdBeat = 1000 * mult;
      const explodeAt = lastPulseLandsAt + holdBeat;

      setTimeout(() => {
        clearInterval(crackleTimer);
        core.classList.add('burst');
        flash.classList.add('fire');
        $$('.pu-lbolt', ov).forEach((b) => {
          b.classList.remove('strike');
          b.style.transition = `opacity calc(300ms * var(--anim, 1)) ease`;
          requestAnimationFrame(() => { b.style.opacity = '0'; });
        });
        setTimeout(() => onPeak && onPeak(), 160 * mult);

        // A screen-filling burst of 100,000 individual spark dots, each on its own random
        // angle/speed/lifetime, scattering outward and fading out slowly and independently.
        // Delayed slightly so it lands just after the white flash fades, instead of being washed
        // out by/blended into the flash itself.
        const { cx, cy, W, H } = ov._puCenter;
        const sparkStartDelay = 220 * mult;
        setTimeout(() => spawnSparkCanvasBurst(canvas, cx, cy, Math.hypot(W, H), mult), sparkStartDelay);
        const sparksDoneAt = sparkStartDelay + 2300 * mult;

        setTimeout(() => {
          ov.classList.remove('show');
          setTimeout(resolve, 300 * mult);
        }, sparksDoneAt + 300 * mult);
      }, explodeAt);
    });
  });
}

const state = {
  settings: null,
  queue: [],          // {id, path, name, status, analysis, error, result, mcVersion}
  running: null,      // {item, jobId, stage, stageStarted, startedAt, done:{}, frac}
  cancelRequested: false,
  versions: null,
  lastResults: [],
  inventory: null,    // JarInventory.Report of the last JAR opened via "JAR Analizi"
  bytecode: null,     // BytecodeInspector.Report of the class currently open in the bytecode modal
  benchmark: null,    // BenchmarkLab.Report of the last "Benchmark" run
};

const LOADERS = {
  fabric: 'Fabric', quilt: 'Quilt', forge: 'Forge', neoforge: 'NeoForge', legacyforge: 'Forge (Eski)',
  bukkit: 'Bukkit/Spigot', paper: 'Paper', bungee: 'BungeeCord', velocity: 'Velocity', minecraft: 'Minecraft', java: 'Java',
};

// ======================================================================== boot

(async function boot() {
  if (new URLSearchParams(location.search).get('win11') === '1') document.body.classList.add('acrylic');
  state.settings = await jg.getSettings();
  applyMotion(state.settings);
  applyCompactNav(state.settings);
  bindNav();
  bindDrop();
  bindHome();
  bindBrowser();
  bindInventory();
  bindBenchmark();
  bindMapping();
  jg.onEvent(onEngineEvent);
  renderSettings();
  renderHistory();
  showHomeState();
  document.addEventListener('keydown', onKey);
  const info = state.info || (state.info = await jg.info());
  if (!info.engineExists) toast('Motor bulunamadı: ' + info.engine, 'err');
  else if (!info.javaVersion) toast('Java bulunamadı — Java 17+ kurulu olmalı', 'err');
})();

function onKey(e) {
  if (e.ctrlKey && e.key.toLowerCase() === 'o') { e.preventDefault(); pickJars(); }
  if (e.ctrlKey && e.key.toLowerCase() === 'p') { e.preventDefault(); go('browser'); $('#treeSearch').focus(); $('#treeSearch').select(); }
  if (e.key === 'Escape' && document.activeElement === $('#treeSearch')) { $('#treeSearch').value = ''; runSearch(); }
}

// ======================================================================== nav

function bindNav() {
  $$('.nav-btn').forEach((b) => b.addEventListener('click', () => go(b.dataset.view)));
}
function go(view) {
  $$('.nav-btn').forEach((b) => b.classList.toggle('active', b.dataset.view === view));
  $$('.view').forEach((v) => v.classList.toggle('active', v.id === 'view-' + view));
  if (view === 'history') renderHistory();
  if (view === 'settings') renderSettings(true);
  if (view === 'browser') $('#browserEmpty').classList.toggle('hidden', !!B.root), $('#browser').classList.toggle('hidden', !B.root);
  if (view === 'inventory') $('#invEmpty').classList.toggle('hidden', !!state.inventory), $('#invRoot').classList.toggle('hidden', !state.inventory);
  if (view === 'benchmark') $('#benchEmpty').classList.toggle('hidden', !!state.benchmark), $('#benchRoot').classList.toggle('hidden', !state.benchmark);
}

// ======================================================================== toasts

function toast(msg, kind = 'ok', ms = 4200) {
  const t = document.createElement('div');
  t.className = 'toast ' + kind;
  t.innerHTML = icon(kind === 'err' ? 'alert' : 'check') + `<span>${esc(msg)}</span>`;
  $('#toasts').appendChild(t);
  setTimeout(() => { t.style.transition = 'opacity .3s'; t.style.opacity = '0'; setTimeout(() => t.remove(), 320); }, ms);
}

// ======================================================================== drag & drop

function bindDrop() {
  let depth = 0;
  const overlay = $('#dragOverlay');
  const hasFiles = (e) => [...(e.dataTransfer?.types || [])].includes('Files');
  window.addEventListener('dragenter', (e) => { if (!hasFiles(e)) return; e.preventDefault(); depth++; if (!state.running) overlay.classList.add('show'); });
  window.addEventListener('dragover', (e) => { if (hasFiles(e)) { e.preventDefault(); e.dataTransfer.dropEffect = state.running ? 'none' : 'copy'; } });
  window.addEventListener('dragleave', (e) => { if (!hasFiles(e)) return; depth = Math.max(0, depth - 1); if (!depth) overlay.classList.remove('show'); });
  window.addEventListener('drop', async (e) => {
    e.preventDefault();
    depth = 0;
    overlay.classList.remove('show');
    if (state.running) { toast('Önce mevcut işlem bitsin', 'err'); return; }
    const paths = [...e.dataTransfer.files].map((f) => { try { return jg.pathForFile(f); } catch { return null; } }).filter(Boolean);
    addPaths(paths);
  });
}

async function pickJars() {
  if (state.running) return;
  const paths = await jg.pickJars();
  if (paths.length) addPaths(paths);
}

async function addPaths(paths) {
  const files = await jg.expandPaths(paths);
  if (!files.length) { toast('JAR dosyası bulunamadı', 'err'); return; }
  go('home');
  // a finished batch is replaced by the new one
  if (state.queue.length && state.queue.every((q) => q.status === 'done' || q.status === 'error' || q.status === 'cancelled')) state.queue = [];
  for (const f of files) {
    if (state.queue.some((q) => q.path === f)) continue;
    state.queue.push({ id: 'q' + Math.random().toString(36).slice(2), path: f, name: basename(f), status: 'analyzing', mcVersion: '' });
  }
  showHomeState();
  // analyse (2 at a time)
  const pending = state.queue.filter((q) => q.status === 'analyzing');
  let idx = 0;
  const worker = async () => {
    while (idx < pending.length) {
      const item = pending[idx++];
      const { result, error } = await jg.analyze(item.path);
      if (result) { item.analysis = result; item.status = 'ready'; }
      else { item.status = 'error'; item.error = error; }
      showHomeState();
    }
  };
  await Promise.all([worker(), worker()]);
}

// ======================================================================== home states

function bindHome() {
  $('#dropZone').addEventListener('click', pickJars);
  $('#dropZone').addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') pickJars(); });
  $('#btnClear').addEventListener('click', () => { state.queue = []; showHomeState(); });
  $('#btnQueueClear').addEventListener('click', () => { state.queue = []; showHomeState(); });
  $('#btnAddMore').addEventListener('click', pickJars);
  $('#btnQueueAdd').addEventListener('click', pickJars);
  $('#btnOpenProtect').addEventListener('click', () => { if (state.queue[0]) openProtectView(state.queue[0]); });
  $('#btnScan').addEventListener('click', () => { if (state.queue[0]) runQuickScan(state.queue[0]); });
  $('#btnStart').addEventListener('click', () => startRun());
  $('#btnQueueStart').addEventListener('click', () => startRun());
  $('#btnCancel').addEventListener('click', cancelRun);
}

function setHome(which) {
  for (const id of ['homeEmpty', 'homeSingle', 'homeQueue', 'homeRun', 'homeDone', 'homeReport', 'homeProtect']) $('#' + id).classList.toggle('hidden', id !== which);
}

function showHomeState() {
  if (state.running) { setHome('homeRun'); return; }
  const q = state.queue;
  if (q.length > 1 && q.every((x) => ['done', 'error', 'cancelled'].includes(x.status)) && q.some((x) => x.status === 'done')) {
    renderDone();
    setHome('homeDone');
    return;
  }
  if (!q.length) { setHome('homeEmpty'); $('#titleStatus').textContent = ''; return; }
  if (q.length === 1 && q[0].status !== 'done') { renderSingle(q[0]); setHome('homeSingle'); return; }
  if (q.length === 1 && q[0].status === 'done') { renderDone(); setHome('homeDone'); return; }
  renderQueue();
  setHome('homeQueue');
}

function modIcon(a, size = '') {
  return a && a.icon ? `<img src="${a.icon}" alt="">` : icon(a && a.loader === 'java' ? 'coffee' : 'cube', size);
}

function loaderBadge(a) {
  return `<span class="badge">${esc(a.loaderLabel || LOADERS[a.loader] || 'Java')}</span>`;
}

function nsBadge(a) {
  const map = { intermediary: ['warn', 'Intermediary'], srg: ['warn', 'SRG'], mcp: ['warn', 'Searge'], named: ['ok', 'Okunabilir isimler'] };
  const m = map[a.namespace];
  return m ? `<span class="badge ${m[0]}">${m[1]}</span>` : '';
}

function renderSingle(item) {
  const a = item.analysis;
  const card = $('#modCard');
  if (item.status === 'analyzing') {
    card.innerHTML = `<div class="mod-icon"><div class="spinner"></div></div><div class="mod-main"><div class="mod-title"><h2>${esc(item.name)}</h2></div><div class="mod-desc">Analiz ediliyor…</div></div>`;
    $('#statsPanel').innerHTML = '';
    $('#optionsPanel').innerHTML = '';
    $('#btnStart').disabled = true;
    $('#btnScan').disabled = true;
    $('#btnOpenProtect').disabled = true;
    return;
  }
  if (item.status === 'error') {
    card.innerHTML = `<div class="mod-icon">${icon('alert')}</div><div class="mod-main"><div class="mod-title"><h2>${esc(item.name)}</h2><span class="badge err">Hata</span></div><div class="mod-desc">${esc(item.error || 'Bilinmeyen hata')}</div></div>`;
    $('#statsPanel').innerHTML = '';
    $('#optionsPanel').innerHTML = '';
    $('#btnStart').disabled = true;
    $('#btnScan').disabled = true;
    $('#btnOpenProtect').disabled = true;
    return;
  }
  $('#btnStart').disabled = false;
  $('#btnScan').disabled = false;
  $('#btnOpenProtect').disabled = false;
  const authors = a.authors && a.authors.length ? a.authors.slice(0, 4).join(', ') : null;
  card.innerHTML = `
    <div class="mod-icon">${modIcon(a)}</div>
    <div class="mod-main">
      <div class="mod-title"><h2>${esc(a.modName || item.name)}</h2>${loaderBadge(a)}${a.modVersion ? `<span class="badge soft">v${esc(a.modVersion)}</span>` : ''}${nsBadge(a)}</div>
      ${a.description ? `<div class="mod-desc">${esc(a.description)}</div>` : ''}
      <div class="mod-meta">
        <span>${icon('file')}${esc(item.name)} · ${fmtSize(a.size)}</span>
        ${a.mcVersionRaw || a.mcVersion ? `<span>${icon('cube')}Minecraft ${esc(a.mcVersionRaw || a.mcVersion)}</span>` : ''}
        ${authors ? `<span>${icon('sparkle')}${esc(authors)}</span>` : ''}
      </div>
    </div>`;

  const nested = a.nested || [];
  $('#statsPanel').innerHTML = `
    <div class="panel-title">${icon('jar')}İçerik</div>
    <div class="stats">
      <div class="stat"><b>${fmtNum(a.topLevelClasses)}</b><span>sınıf (${fmtNum(a.classes)} toplam)</span></div>
      <div class="stat"><b>${fmtNum(a.resources)}</b><span>kaynak dosya</span></div>
      <div class="stat"><b>${fmtNum(nested.length)}</b><span>iç içe JAR</span></div>
      <div class="stat"><b>${fmtNum(a.mixinClasses)}</b><span>mixin</span></div>
      <div class="stat"><b>Java ${esc(a.javaVersion)}</b><span>bytecode</span></div>
      <div class="stat"><b>${a.kotlin ? fmtNum(a.kotlinClasses) : '—'}</b><span>Kotlin sınıfı</span></div>
    </div>
    <dl class="kv">
      ${a.modId ? `<dt>Mod ID</dt><dd>${esc(a.modId)}</dd>` : ''}
      <dt>İsim şeması</dt><dd>${esc(a.namespaceLabel)}</dd>
      ${a.mainClass ? `<dt>Main-Class</dt><dd>${esc(a.mainClass)}</dd>` : ''}
      ${a.topPackages && a.topPackages.length ? `<dt>Paketler</dt><dd>${esc(a.topPackages.join(', '))}</dd>` : ''}
      ${a.mixinConfigs && a.mixinConfigs.length ? `<dt>Mixin config</dt><dd>${esc(a.mixinConfigs.join(', '))}</dd>` : ''}
      ${a.multiRelease ? '<dt>Multi-release</dt><dd>Evet (sürüm sınıfları ayrıca çıkarılır)</dd>' : ''}
      ${a.obfuscated ? '<dt>Karartma</dt><dd style="color:var(--warn)">Muhtemelen obfuscate edilmiş</dd>' : ''}
      ${a.libraryClasses ? `<dt>Gömülü kütüphane</dt><dd title="${esc((a.libraries || []).join(', '))}">${fmtNum(a.libraryClasses)} sınıf — ${esc((a.libraries || []).slice(0, 4).map((x) => x.replace(/ \(\d+\)$/, '')).join(', '))}${(a.libraries || []).length > 4 ? '…' : ''}</dd>` : ''}
    </dl>
    ${nested.length ? `<div class="nested-list">${nested.slice(0, 40).map((n) => `<div class="nested-item">${icon('layers')}<span class="n">${esc(n.modName && n.modName !== stripExt(n.name) ? n.modName + ' — ' : '')}${esc(n.name)}</span><span class="muted">${fmtNum(n.classes)} sınıf</span></div>`).join('')}${nested.length > 40 ? `<div class="muted small">… ${nested.length - 40} tane daha</div>` : ''}</div>` : ''}`;
  renderOptions($('#optionsPanel'), item);
}

function renderQueue() {
  const q = state.queue;
  const ready = q.filter((x) => x.status === 'ready').length;
  const total = q.reduce((s, x) => s + (x.analysis ? x.analysis.topLevelClasses : 0), 0);
  $('#queueTitle').textContent = `${q.length} JAR`;
  $('#queueSub').textContent = `${ready} hazır · toplam ${fmtNum(total)} sınıf`;
  $('#btnQueueStart').disabled = !ready;
  $('#queueList').innerHTML = q.map((it) => {
    const a = it.analysis;
    const st = it.status === 'analyzing' ? '<div class="spinner"></div>'
      : it.status === 'error' ? `<span class="badge err">Hata</span>`
      : it.status === 'done' ? `<span class="badge ok">${icon('check')}Bitti</span>`
      : it.status === 'cancelled' ? `<span class="badge soft">İptal</span>` : (a ? loaderBadge(a) : '');
    const sub = it.status === 'error' ? esc(it.error) : a ? `${fmtNum(a.topLevelClasses)} sınıf · ${esc(a.namespaceLabel)}${a.mcVersion ? ' · MC ' + esc(a.mcVersion) : ''}` : 'analiz ediliyor…';
    return `<div class="q-item" data-id="${it.id}">
      <div class="q-icon">${modIcon(a)}</div>
      <div class="q-main"><div class="q-name">${esc(a ? a.modName || it.name : it.name)}</div><div class="q-sub">${sub}</div></div>
      ${st}
      <button class="icon-btn" data-remove="${it.id}" title="Sıradan çıkar">${icon('x')}</button>
    </div>`;
  }).join('');
  $$('#queueList [data-remove]').forEach((b) => b.addEventListener('click', () => {
    state.queue = state.queue.filter((x) => x.id !== b.dataset.remove);
    showHomeState();
  }));
  renderOptions($('#queueOptions'), null);
}

// ------------------------------------------------------------------ options

function mappingChoices(a) {
  const all = [['auto', 'Otomatik'], ['mojang', 'Mojang'], ['yarn', 'Yarn'], ['mcp', 'MCP'], ['none', 'Kapalı']];
  if (!a) return all.map(([v, l]) => [v, l, true]);
  const allowed = {
    intermediary: ['auto', 'mojang', 'yarn', 'none'],
    srg: ['auto', 'mojang', 'none'],
    mcp: ['auto', 'mcp', 'mojang', 'none'],
  }[a.namespace];
  return all.map(([v, l]) => [v, l, !!allowed && allowed.includes(v)]);
}

function outputPreview(item) {
  const s = state.settings;
  if (!item) return s.outputMode === 'custom' && s.outputDir ? s.outputDir : 'Her JAR\'ın yanına  <ad>-src';
  const base = stripExt(item.name) + '-src';
  if (s.outputMode === 'custom' && s.outputDir) return s.outputDir + sep(s.outputDir) + base;
  return dirname(item.path) + sep(item.path) + base;
}

function renderOptions(host, item) {
  const s = state.settings;
  const a = item && item.analysis;
  const needsMap = !a || ['intermediary', 'srg', 'mcp'].includes(a.namespace);
  const choices = mappingChoices(a);
  const cur = choices.find(([v, , ok]) => v === s.mapping && ok) ? s.mapping : 'auto';
  const mapNote = !a ? 'Her JAR için uygun eşleme otomatik seçilir'
    : a.namespace === 'intermediary' ? 'Fabric/Quilt modu: class_1234 gibi isimler gerçek isimlere çevrilir'
    : a.namespace === 'srg' ? 'Forge 1.17+ modu: m_1234_ / f_1234_ isimleri Mojang isimlerine çevrilir'
    : a.namespace === 'mcp' ? 'Eski Forge modu: func_1234_a isimleri MCP isimlerine çevrilir'
    : a.namespace === 'named' ? 'İsimler zaten okunabilir, eşleme gerekmiyor'
    : 'Minecraft referansı yok, eşleme gerekmiyor';

  host.innerHTML = `
    <div class="panel-title">${icon('settings')}Seçenekler</div>
    <div class="opt col">
      <div class="opt-text"><b>İsim eşlemesi</b><span>${esc(mapNote)}</span></div>
      <div class="seg" id="segMap">${choices.map(([v, l, ok]) => `<button data-v="${v}" class="${v === cur && (ok && needsMap) ? 'on' : ''}" ${ok && needsMap ? '' : 'disabled'}>${l}</button>`).join('')}</div>
      ${a && needsMap ? `<div class="field">${icon('cube')}<input id="mcVer" list="mcVersions" placeholder="Minecraft sürümü — otomatik: ${esc(a.mcVersion || 'algılanacak')}" value="${esc(item.mcVersion)}"><datalist id="mcVersions"></datalist></div>` : ''}
    </div>
    ${toggleRow('nested', 'İç içe JAR\'lar', 'Jar-in-Jar / JarJar içindeki kütüphaneleri de çıkar')}
    ${toggleRow('repair', 'Akıllı onarım', 'Vineflower\'ın çözemediği metotları Vineflower 1.10, CFR ve Procyon ile tek tek onar')}
    ${toggleRow('deobfuscate', 'Deobfuscation', 'String havuzları, bölünmüş static bloklar ve opak koşulları geri çevirir; karartılmış alanlara isim verir')}
    ${toggleRow('zip', 'ZIP de oluştur', 'Kaynak klasörünün yanına paylaşılabilir bir .zip koy')}
    ${a && a.kotlin || !a ? toggleRow('kotlin', 'Kotlin olarak yaz (.kt)', 'Deneysel — kapalıyken Kotlin sınıfları Java olarak yazılır') : ''}
    ${a && a.obfuscated || !a ? toggleRow('renameObfuscated', 'Karartılmış isimleri düzelt', 'a, b, if gibi geçersiz/kısa isimleri derlenebilir isimlere çevirir') : ''}
    ${a && a.libraryClasses || !a ? toggleRow('skipLibraries', 'Gömülü kütüphaneleri atla', a ? `${fmtNum(a.libraryClasses)} sınıf (ViaVersion, Sodium, Fabric API…) yazılmaz; sadece modun kendi kodu çıkar, çok daha hızlı` : 'ViaVersion, Sodium, Fabric API gibi açık kaynak kütüphaneleri yazma; sadece modun kendi kodu') : ''}
    <div class="opt col">
      <div class="opt-text"><b>Çıktı</b></div>
      <div style="display:flex;gap:8px;align-items:center">
        <div class="field" style="flex:1;min-width:0">${icon('folder')}<span class="out-path" title="${esc(outputPreview(item))}">${esc(outputPreview(item))}</span></div>
        <button class="btn" id="btnOut">${s.outputMode === 'custom' ? 'Değiştir' : 'Klasör seç'}</button>
        ${s.outputMode === 'custom' ? `<button class="icon-btn" id="btnOutReset" title="JAR'ın yanına kaydet">${icon('x')}</button>` : ''}
      </div>
    </div>`;

  $$('#segMap button', host).forEach((b) => b.addEventListener('click', () => {
    if (b.disabled) return;
    saveSettings({ mapping: b.dataset.v });
    $$('#segMap button', host).forEach((x) => x.classList.toggle('on', x === b));
  }));
  $$('[data-toggle]', host).forEach((inp) => inp.addEventListener('change', () => saveSettings({ [inp.dataset.toggle]: inp.checked })));
  const mc = $('#mcVer', host);
  if (mc) {
    mc.addEventListener('input', () => { item.mcVersion = mc.value.trim(); });
    mc.addEventListener('focus', fillVersions, { once: true });
  }
  $('#btnOut', host).addEventListener('click', async () => {
    const d = await jg.pickFolder('Çıktı klasörü');
    if (d) { saveSettings({ outputMode: 'custom', outputDir: d }); renderOptions(host, item); }
  });
  const reset = $('#btnOutReset', host);
  if (reset) reset.addEventListener('click', () => { saveSettings({ outputMode: 'next' }); renderOptions(host, item); });
}

function toggleRow(key, title, desc) {
  return `<div class="opt"><div class="opt-text"><b>${title}</b><span>${desc}</span></div>
    <label class="switch"><input type="checkbox" data-toggle="${key}" ${state.settings[key] ? 'checked' : ''}><i></i></label></div>`;
}

async function fillVersions() {
  if (!state.versions) state.versions = await jg.versions();
  const dl = $('#mcVersions');
  if (dl) dl.innerHTML = (state.versions || []).map((v) => `<option value="${esc(v)}">`).join('');
}

async function saveSettings(patch) {
  state.settings = { ...state.settings, ...patch };
  await jg.setSettings(state.settings);
  applyMotion(state.settings);
  applyCompactNav(state.settings);
  renderSettings();
}

function applyCompactNav(s) {
  document.body.classList.toggle('nav-compact', !!s.compactNav);
}

// ======================================================================== running

const STAGES = [
  { id: 'read', label: 'JAR okunuyor', w: 3 },
  { id: 'mappings', label: 'İsim eşlemeleri', w: 6 },
  { id: 'remap', label: 'İsimler çözülüyor', w: 7 },
  { id: 'decompile', label: 'Decompile', w: 60 },
  { id: 'fallback', label: 'Akıllı onarım', w: 14 },
  { id: 'resources', label: 'Kaynak dosyalar', w: 5 },
  { id: 'finish', label: 'Rapor ve ZIP', w: 5 },
];

async function startRun() {
  const items = state.queue.filter((q) => q.status === 'ready');
  if (!items.length || state.running) return;
  state.cancelRequested = false;
  state.lastResults = [];
  for (let i = 0; i < items.length; i++) {
    if (state.cancelRequested) { items.slice(i).forEach((x) => { x.status = 'cancelled'; }); break; }
    await runItem(items[i], i, items.length);
  }
  state.running = null;
  clearInterval(runTicker);
  $('#titleStatus').textContent = '';
  setNavDot(false);
  const hasDone = state.queue.some((q) => q.status === 'done');
  if (hasDone && !state.cancelRequested) await playPowerUp(() => showHomeState());
  else showHomeState();
  const done = state.queue.filter((q) => q.status === 'done');
  if (done.length === 1 && state.queue.length === 1 && state.settings.openBrowserOnDone && !state.cancelRequested) {
    // stay on the result card; the browser is one click away
  }
  if (document.hidden && done.length) new Notification('JarGlass', { body: `${done.length} JAR çıkarıldı` });
}

function runConfig(item) {
  const s = state.settings;
  const cfg = {
    input: item.path,
    mapping: s.mapping,
    mcVersion: item.mcVersion || null,
    nested: s.nested,
    cfrFallback: s.repair,
    zip: s.zip,
    kotlin: s.kotlin,
    renameObfuscated: s.renameObfuscated,
    skipLibraries: s.skipLibraries,
    deobfuscate: s.deobfuscate !== false,
  };
  if (s.outputMode === 'custom' && s.outputDir) cfg.output = s.outputDir + sep(s.outputDir) + stripExt(item.name) + '-src';
  return cfg;
}

function runItem(item, index, count) {
  return new Promise((resolve) => {
    const jobId = 'job-' + Date.now() + '-' + index;
    item.status = 'running';
    state.running = { item, jobId, stage: null, stageStarted: 0, startedAt: Date.now(), done: {}, frac: 0, index, count, resolve, log: [] };
    setNavDot(true);
    clearInterval(runTicker);
    runTicker = setInterval(tickRun, 1000);
    renderRunHeader();
    renderStages();
    $('#log').innerHTML = '';
    $('#runCurrent').textContent = '';
    setRing(0, 'başlıyor');
    $('#runQueueInfo').textContent = count > 1 ? `${index + 1} / ${count} JAR` : '';
    setHome('homeRun');
    go('home');
    jg.decompile(jobId, runConfig(item)).then((code) => {
      const r = state.running;
      if (!r || r.jobId !== jobId) return resolve();
      if (item.status === 'running') {
        item.status = state.cancelRequested ? 'cancelled' : 'error';
        if (!item.error) item.error = state.cancelRequested ? 'İptal edildi' : 'Motor beklenmedik şekilde kapandı (kod ' + code + ')';
        if (!state.cancelRequested) toast(item.error, 'err', 7000);
      }
      resolve();
    });
  });
}

function renderRunHeader() {
  const { item } = state.running;
  const a = item.analysis || {};
  $('#runMod').innerHTML = `<div class="mod-icon" style="width:64px;height:64px">${modIcon(a)}</div>
    <div style="min-width:0"><h2>${esc(a.modName || item.name)}</h2><div class="run-stage-label" id="runStageLabel">Başlıyor…</div></div>`;
}

function renderStages() {
  const r = state.running;
  $('#stageList').innerHTML = `<div class="panel-title">${icon('wrench')}Aşamalar</div>` + STAGES.map((s) => {
    const st = r.done[s.id] || (r.stage === s.id ? 'active' : '');
    const ic = st === 'done' ? icon('check') : st === 'active' ? '<div class="spinner"></div>' : st === 'skip' ? icon('chevron') : '';
    const sub = st === 'skip' ? 'gerekmedi' : st === 'done' ? 'tamam' : st === 'active' ? (r.sub || '…') : '';
    return `<div class="stage ${st}" data-stage="${s.id}"><div class="st-ic">${ic}</div><div class="st-txt"><b>${s.label}</b><span>${esc(sub)}</span></div></div>`;
  }).join('');
}

function setRing(pct, label) {
  const clamped = Math.min(100, Math.max(0, pct));
  const fill = $('#boltFillRect');
  if (fill) {
    const h = (clamped / 100) * 120;
    fill.setAttribute('y', String((120 - h).toFixed(1)));
    fill.setAttribute('height', String(h.toFixed(1)));
  }
  $('#ringPct').textContent = Math.floor(clamped) + '%';
  if (label != null) $('#ringEta').textContent = label;
  if (state.running) $('#titleStatus').textContent = `${state.running.item.analysis?.modName || state.running.item.name} — %${Math.floor(clamped)}`;
}

function overallPct() {
  const r = state.running;
  let p = 0;
  for (const s of STAGES) {
    if (r.done[s.id] === 'done' || r.done[s.id] === 'skip') p += s.w;
    else if (r.stage === s.id) p += s.w * r.frac;
  }
  return p;
}

function addLog(level, msg) {
  const log = $('#log');
  const d = document.createElement('div');
  d.className = level;
  const t = new Date();
  d.innerHTML = `<span class="t">${String(t.getHours()).padStart(2, '0')}:${String(t.getMinutes()).padStart(2, '0')}:${String(t.getSeconds()).padStart(2, '0')}</span>${esc(msg)}`;
  const stick = log.scrollTop + log.clientHeight >= log.scrollHeight - 30;
  log.appendChild(d);
  while (log.childElementCount > 1500) log.firstChild.remove();
  if (stick) log.scrollTop = log.scrollHeight;
  if (state.running) state.running.log.push(level + ' ' + msg);
}

let ringRaf = 0;
let runTicker = 0;

/* Runs every second: keeps elapsed time / ETA moving even when the engine is quietly busy. */
function tickRun() {
  const r = state.running;
  if (!r) { clearInterval(runTicker); return; }
  setRing(overallPct(), ringLabel(r));
  if (r.stage && Date.now() - (r.lastProgressAt || r.stageStarted) > 2500) {
    const el = $(`.stage[data-stage="${r.stage}"] .st-txt span`);
    if (el) el.textContent = (r.sub ? r.sub + ' · ' : 'çalışıyor · ') + fmtDur(Date.now() - r.stageStarted).replace(/\.\d sn/, ' sn');
  }
}

function ringLabel(r) {
  if (r.stage === 'decompile' && r.frac > 0.03) {
    const el = Date.now() - r.stageStarted;
    return 'kalan ~' + fmtDur((el / r.frac) * (1 - r.frac)).replace(/\.\d sn/, ' sn');
  }
  return fmtDur(Date.now() - r.startedAt).replace(/\.\d sn/, ' sn');
}
function onEngineEvent(jobId, ev) {
  const r = state.running;
  if (!r || r.jobId !== jobId) return;
  switch (ev.type) {
    case 'stage': {
      const idx = STAGES.findIndex((s) => s.id === ev.id);
      for (let i = 0; i < idx; i++) {
        const id = STAGES[i].id;
        if (!r.done[id]) r.done[id] = r.visited?.[id] ? 'done' : 'skip';
      }
      if (r.stage && r.stage !== ev.id && !r.done[r.stage]) r.done[r.stage] = 'done';
      r.visited = { ...(r.visited || {}), [ev.id]: true };
      r.stage = ev.id;
      r.stageStarted = Date.now();
      r.frac = 0;
      r.sub = '';
      const stLbl = $('#runStageLabel');
      stLbl.textContent = ev.label;
      stLbl.classList.remove('edit-pop');
      void stLbl.offsetWidth;
      stLbl.classList.add('edit-pop');
      renderStages();
      break;
    }
    case 'progress': {
      if (ev.stage === 'download') {
        r.sub = `${ev.current} · ${fmtSize(ev.done)} / ${fmtSize(ev.total)}`;
        updateStageSub();
        break;
      }
      if (ev.stage !== r.stage) break;
      r.lastProgressAt = Date.now();
      r.frac = ev.total ? Math.min(1, ev.done / ev.total) : 0;
      if (ev.stage === 'decompile') r.sub = `%${Math.floor(r.frac * 100)}`;
      else if (ev.stage === 'read') r.sub = `${fmtNum(ev.done)} / ${fmtNum(ev.total)} girdi`;
      else if (ev.stage === 'remap') r.sub = `${fmtNum(ev.done)} / ${fmtNum(ev.total)}`;
      else if (ev.stage === 'fallback' && ev.current) r.sub = ev.current;
      else if (ev.total) r.sub = `${fmtNum(ev.done)} / ${fmtNum(ev.total)}`;
      if (ev.current) $('#runCurrent').textContent = ev.current;
      cancelAnimationFrame(ringRaf);
      ringRaf = requestAnimationFrame(() => {
        setRing(overallPct(), ringLabel(r));
        updateStageSub();
      });
      break;
    }
    case 'log':
      addLog(ev.level, ev.msg);
      break;
    case 'analysis':
      break;
    case 'error':
      r.item.status = 'error';
      r.item.error = ev.msg;
      addLog('err', 'HATA: ' + ev.msg);
      toast(ev.msg, 'err', 8000);
      break;
    case 'exit':
      if (ev.stderr && r.item.status === 'running' && !state.cancelRequested) addLog('err', ev.stderr.split('\n').slice(-6).join('\n'));
      break;
    case 'done': {
      for (const s of STAGES) if (!r.done[s.id]) r.done[s.id] = r.visited?.[s.id] ? 'done' : 'skip';
      r.stage = null;
      renderStages();
      setRing(100, fmtDur(ev.durationMs));
      r.item.status = 'done';
      r.item.result = ev;
      state.lastResults.push(r.item);
      const a = r.item.analysis || {};
      jg.addHistory({
        output: ev.output, zip: ev.zip, name: a.modName || r.item.name, file: r.item.name, version: a.modVersion,
        loader: a.loaderLabel, icon: a.icon && a.icon.length < 90000 ? a.icon : null, date: Date.now(),
        classes: ev.classes, decompiled: ev.decompiled, repaired: ev.methodsRepaired, failed: ev.failed,
        mapping: ev.mapping, mcVersion: ev.mcVersion, durationMs: ev.durationMs,
      });
      addLog('ok', `Bitti: ${fmtNum(ev.decompiled)} kaynak dosyası, ${fmtDur(ev.durationMs)}`);
      break;
    }
  }
}

function updateStageSub() {
  const r = state.running;
  if (!r || !r.stage) return;
  const el = $(`.stage[data-stage="${r.stage}"] .st-txt span`);
  if (el) el.textContent = r.sub || '…';
}

function setNavDot(on) {
  const b = $('.nav-btn[data-view="home"]');
  let d = $('.dot', b);
  if (on && !d) { d = document.createElement('i'); d.className = 'dot'; b.appendChild(d); }
  if (!on && d) d.remove();
}

async function cancelRun() {
  const r = state.running;
  if (!r) return;
  state.cancelRequested = true;
  addLog('warn', 'İptal ediliyor…');
  await jg.cancel(r.jobId);
}

// ======================================================================== done

function renderDone() {
  const items = state.queue.filter((q) => q.status === 'done');
  const item = items[items.length - 1];
  if (!item) { setHome('homeEmpty'); return; }
  const ev = item.result;
  const a = item.analysis || {};
  const perfect = !ev.failed && !ev.missing;
  const host = $('#homeDone');
  host.innerHTML = `
    <div class="done-hero glass">
      <div class="done-check ${perfect ? '' : 'warn'}">${icon(perfect ? 'check' : 'alert')}</div>
      <div style="min-width:0;flex:1">
        <h2>${perfect ? 'Kaynak kod hazır' : 'Kaynak kod hazır — birkaç metot kısmi'}</h2>
        <div class="done-path" title="${esc(ev.output)}">${esc(ev.output)}</div>
      </div>
      <button class="btn primary big" id="dOpenBrowser">${icon('code')}Gezginde aç</button>
    </div>
    <div class="done-stats">
      <div class="stat"><b>${fmtNum(ev.decompiled)}</b><span>kaynak dosyası</span></div>
      <div class="stat"><b>${fmtNum(ev.methodsRepaired || 0)}</b><span>onarılan metot</span></div>
      <div class="stat"><b>${fmtNum(ev.resources)}</b><span>kaynak/asset</span></div>
      <div class="stat"><b>${ev.units > 1 ? fmtNum(ev.units) : '1'}</b><span>arşiv</span></div>
      <div class="stat"><b>${fmtDur(ev.durationMs)}</b><span>süre</span></div>
    </div>
    <div class="done-grid">
      <div class="glass panel">
        <div class="panel-title">${icon('report')}Özet</div>
        <dl class="kv">
          <dt>Mod</dt><dd>${esc(a.modName || item.name)} ${a.modVersion ? 'v' + esc(a.modVersion) : ''}</dd>
          <dt>Tür</dt><dd>${esc(a.loaderLabel || '')}</dd>
          <dt>Eşleme</dt><dd title="${esc(ev.mapping)}">${esc(ev.mapping)}</dd>
          ${ev.embedded ? `<dt>Gömülü Minecraft</dt><dd>${esc(ev.embedded)}</dd>` : ''}
          ${ev.skippedLibraries ? `<dt>Atlanan kütüphane</dt><dd>${fmtNum(ev.skippedLibraries)} sınıf</dd>` : ''}
          ${ev.mcVersion ? `<dt>Minecraft</dt><dd>${esc(ev.mcVersion)}</dd>` : ''}
          <dt>Çözülemeyen isim</dt><dd>${ev.unmapped ? `<span style="color:var(--warn)">${fmtNum(ev.unmapped)}</span>` : '0'}</dd>
          <dt>Tam çözülemeyen sınıf</dt><dd>${ev.failed ? `<span style="color:var(--warn)">${fmtNum(ev.failed)} (bytecode yorumda)</span>` : '0'}</dd>
          <dt>Eksik sınıf</dt><dd>${ev.missing ? `<span style="color:var(--err)">${fmtNum(ev.missing)}</span>` : '0'}</dd>
          ${ev.zip ? `<dt>ZIP</dt><dd>${esc(basename(ev.zip))}</dd>` : ''}
        </dl>
        ${ev.deobfPipeline ? (() => {
          const dp = ev.deobfPipeline;
          const sec = ev.securityFindings || [];
          const highSec = sec.filter((x) => x.severity === 'high').length;
          return `<div class="panel-title" style="margin-top:16px">${icon('sparkle')}Deobfuscation Motoru</div>
          <dl class="kv">
            ${dp.zkmKeysTotal ? `<dt>ZKM Anahtarlar</dt><dd>${fmtNum(dp.zkmKeysSolved)} / ${fmtNum(dp.zkmKeysTotal)} (${dp.zkmKeysRemaining ? `<span style="color:var(--warn)">${dp.zkmKeysRemaining} kalan</span>` : '<span style="color:var(--ok)">%100</span>'})</dd>` : ''}
            ${dp.indyResolved ? `<dt>invokedynamic</dt><dd>${fmtNum(dp.indyResolved)} çözüldü (${dp.indyRemaining ? `<span style="color:var(--warn)">${dp.indyRemaining} kalan</span>` : '<span style="color:var(--ok)">%100</span>'})</dd>` : ''}
            ${dp.allatoriDecrypted ? `<dt>Allatori String</dt><dd>${fmtNum(dp.allatoriDecrypted)} / ${fmtNum(dp.allatoriDecrypted + dp.allatoriFailed)} (%${dp.allatoriSuccessRate})</dd>` : ''}
            ${dp.fakeTryCatchRemoved ? `<dt>CFG / Akış</dt><dd>${fmtNum(dp.fakeTryCatchRemoved)} sahte try/catch · ${fmtNum(dp.constantsFolded)} sabit katlandı</dd>` : ''}
            ${dp.unicodeClassesRenamed ? `<dt>Unicode İsimlendirme</dt><dd>${fmtNum(dp.unicodeClassesRenamed)} sınıf · ${fmtNum(dp.unicodeMethodsRenamed)} metot · ${fmtNum(dp.unicodeFieldsRenamed)} alan</dd>` : ''}
            ${dp.securityFindingsCount ? `<dt>Güvenlik Taraması</dt><dd>${fmtNum(dp.securityFindingsCount)} bulgu${highSec ? ` (<span style="color:var(--warn)">${highSec} yüksek</span>)` : ''} — rapora bakın</dd>` : ''}
          </dl>`;
        })() : ''}
        ${perfect ? '' : `<div class="note" style="margin-top:14px">${icon('alert')}<span>Bazı metotlar dört decompiler'ın hiçbirinde tam çözülemedi (genelde optimize edilmiş/gölgelenmiş kütüphane kodu). Bu metotların bytecode'u yorum olarak dosyada duruyor; ayrıntılar DECOMPILE_REPORT.md içinde.</span></div>`}
      </div>
      <div class="glass panel">
        <div class="panel-title">${icon('external')}Aç</div>
        <div class="done-actions">
          <button class="btn" id="dFolder">${icon('folder')}Klasörü aç</button>
          ${ev.zip ? `<button class="btn" id="dZip">${icon('zip')}ZIP'i göster</button>` : ''}
          <button class="btn" id="dCode">${icon('external')}VS Code'da aç</button>
          <button class="btn" id="dReport">${icon('report')}Rapor</button>
          <button class="btn" id="dQuality">${icon('bolt')}Kalite Raporu</button>
          ${!perfect || (ev.deobfPipeline && (ev.deobfPipeline.zkmKeysRemaining || ev.deobfPipeline.indyRemaining || ev.deobfPipeline.allatoriFailed))
            ? `<button class="btn" id="dAiHelp">${icon('sparkle')}AI Yardımı</button>` : ''}
          ${ev.deobfPipeline || (ev.securityFindings && ev.securityFindings.length) ? `<button class="btn electric" id="dAudit">${icon('bolt')}Karşılaştırma & Güvenlik</button>` : ''}
        </div>
        <div class="done-actions" style="margin-top:16px">
          <button class="btn ghost" id="dNew">${icon('plus')}Yeni JAR</button>
        </div>
        ${items.length > 1
          ? `<div class="panel-title" style="margin-top:18px">${icon('jar')}Çıkarılan JAR'lar</div><div class="nested-list">${items.map((x) => `<div class="nested-item unit-row" data-root="${esc(x.result.output)}" data-title="${esc(x.analysis?.modName || x.name)}">${icon('check')}<span class="n">${esc(x.analysis?.modName || x.name)}</span><span class="muted">${fmtNum(x.result.decompiled)} dosya</span></div>`).join('')}</div>`
          : (ev.unitList || []).length
            ? `<div class="panel-title" style="margin-top:18px">${icon('layers')}Arşivler</div><div class="nested-list">${ev.unitList.map((u) => `<div class="nested-item unit-row" data-src="${esc(u.src)}">${icon(u.label === 'Ana JAR' ? 'jar' : 'layers')}<span class="n">${esc(u.label)}</span>${u.repaired ? `<span class="badge soft">${fmtNum(u.repaired)} onarıldı</span>` : ''}${u.partial ? `<span class="badge warn">${fmtNum(u.partial)} kısmi</span>` : ''}<span class="muted">${fmtNum(u.files)} dosya</span></div>`).join('')}</div>`
            : ''}
      </div>
    </div>`;
  const title = a.modName || item.name;
  $('#dOpenBrowser').addEventListener('click', () => openBrowser(ev.output, title));
  $('#dFolder').addEventListener('click', () => jg.open(ev.output));
  if (ev.zip) $('#dZip').addEventListener('click', () => jg.show(ev.zip));
  $('#dCode').addEventListener('click', async () => { if (!(await jg.vscode(ev.output))) toast('VS Code bulunamadı', 'err'); });
  $('#dReport').addEventListener('click', async () => { await openBrowser(ev.output, title); openFile(ev.output + sep(ev.output) + 'DECOMPILE_REPORT.md'); });
  $('#dQuality').addEventListener('click', async () => { await openBrowser(ev.output, title); openFile(ev.output + sep(ev.output) + 'KALITE_RAPORU.md'); });
  if ($('#dAiHelp')) $('#dAiHelp').addEventListener('click', async () => { await openBrowser(ev.output, title); openFile(ev.output + sep(ev.output) + 'AI_YARDIM.md'); });
  if ($('#dAudit')) {
    $('#dAudit').addEventListener('click', () => {
      renderScanReport({
        file: a.file || item.name,
        modName: a.modName || item.name,
        loader: a.loaderLabel || 'Java',
        durationMs: ev.durationMs,
        pipeline: ev.deobfPipeline || {},
        securityFindings: ev.securityFindings || [],
      }, item, 'done');
    });
  }
  $('#dNew').addEventListener('click', () => { state.queue = []; showHomeState(); pickJars(); });
  $$('.unit-row', host).forEach((row) => row.addEventListener('click', async () => {
    if (row.dataset.root) { openBrowser(row.dataset.root, row.dataset.title); return; }
    await openBrowser(ev.output, title);
    const rel = row.dataset.src.slice(ev.output.length + 1).split(/[\\/]/);
    const node = await expandPath(rel);
    if (node) node.scrollIntoView({ block: 'center' });
  }));
}

// ======================================================================== quick deobf + security scan report

async function runQuickScan(item) {
  const host = $('#homeReport');
  host.innerHTML = `
    <div class="rep-head glass">
      <div class="spinner"></div>
      <div style="min-width:0;flex:1">
        <h2 class="edit-pop">Deobfuscation + Güvenlik Taraması Çalışıyor…</h2>
        <div class="rep-sub">${esc(item.name)} — ZKM · Allatori · CFG · Unicode + URL / Webhook / ProcessBuilder / defineClass taranıyor</div>
      </div>
    </div>`;
  setHome('homeReport');
  const { result, error } = await jg.scan(item.path);
  if (error || !result) {
    toast(error || 'Tarama tamamlanamadı', 'err', 6000);
    setHome('homeSingle');
    return;
  }
  renderScanReport(result, item, 'single');
}

function renderScanReport(data, item, backView) {
  const dp = data.pipeline || {};
  const bef = dp.before || {};
  const aft = dp.after || {};
  const findings = data.securityFindings || [];
  const highC = findings.filter((f) => f.severity === 'high').length;
  const medC = findings.filter((f) => f.severity === 'medium').length;
  const infoC = findings.filter((f) => f.severity === 'info').length;

  const pct = (beforeVal, afterVal) => {
    if (!beforeVal || beforeVal <= 0) return afterVal === 0 ? 100 : 0;
    return Math.max(0, Math.min(100, Math.round(((beforeVal - afterVal) / beforeVal) * 100)));
  };

  const indyBefore = bef.nonJdkIndy || (dp.indyResolved || 0) + (dp.indyRemaining || 0);
  const indyAfter = aft.nonJdkIndy ?? (dp.indyRemaining || 0);
  const tryBefore = bef.tryCatchBlocks || (dp.fakeTryCatchRemoved || 0);
  const tryAfter = aft.tryCatchBlocks ?? Math.max(0, tryBefore - (dp.fakeTryCatchRemoved || 0));
  const uniBefore = (bef.unicodeClasses || 0) + (bef.unicodeMembers || 0);
  const uniAfter = (aft.unicodeClasses || 0) + (aft.unicodeMembers || 0);
  const insnBefore = bef.instructions || 0;
  const insnAfter = aft.instructions || 0;
  const allatoriTotal = (dp.allatoriDecrypted || 0) + (dp.allatoriFailed || 0);

  const cards = [
    {
      title: 'invokedynamic (ZKM)',
      before: fmtNum(indyBefore),
      after: fmtNum(indyAfter),
      bar: pct(indyBefore, indyAfter),
      note: `${fmtNum(dp.indyResolved || 0)} çözüldü · ${fmtNum(dp.indyRemaining || 0)} kalan`,
    },
    {
      title: 'ZKM Anahtar & Shadow',
      before: `${fmtNum(dp.zkmKeysTotal || 0)} anahtar`,
      after: dp.zkmKeysTotal ? `%${Math.round(((dp.zkmKeysSolved || 0) * 100) / dp.zkmKeysTotal)}` : 'Yok',
      bar: dp.zkmKeysTotal ? Math.round(((dp.zkmKeysSolved || 0) * 100) / dp.zkmKeysTotal) : 100,
      note: `Shadow: ${fmtNum(dp.shadowLoaded || 0)} başarılı · ${fmtNum(dp.shadowFailed || 0)} hata`,
    },
    {
      title: 'Allatori String XOR',
      before: `${fmtNum(allatoriTotal)} şifreli`,
      after: allatoriTotal ? `%${dp.allatoriSuccessRate ?? 100}` : 'Yok',
      bar: allatoriTotal ? Math.round(dp.allatoriSuccessRate ?? 100) : 100,
      note: `${fmtNum(dp.allatoriDecrypted || 0)} çözüldü · ${fmtNum(dp.allatoriMethodsRemoved || 0)} çözücü silindi`,
    },
    {
      title: 'Sahte try-catch & CFG',
      before: fmtNum(tryBefore),
      after: fmtNum(tryAfter),
      bar: pct(tryBefore, tryAfter),
      note: `${fmtNum(dp.fakeTryCatchRemoved || 0)} handler · ${fmtNum(dp.deadInsnsRemoved || 0)} ölü komut silindi`,
    },
    {
      title: 'Unicode İsimlendirme',
      before: fmtNum(uniBefore),
      after: fmtNum(uniAfter),
      bar: pct(uniBefore, uniAfter),
      note: `${fmtNum(dp.unicodeClassesRenamed || 0)} sınıf · ${fmtNum(dp.unicodeMethodsRenamed || 0)} metot · ${fmtNum(dp.unicodeFieldsRenamed || 0)} alan`,
    },
    {
      title: 'Bytecode & Sabit Katlama',
      before: insnBefore ? fmtNum(insnBefore) : '—',
      after: insnAfter ? fmtNum(insnAfter) : '—',
      bar: insnBefore ? Math.min(100, Math.max(8, pct(insnBefore, insnAfter) * 3)) : 100,
      note: `${fmtNum(dp.constantsFolded || 0)} sabit · ${fmtNum(dp.deadClinitsRemoved || 0)}+${fmtNum(dp.deadDesBlocksBypassed || 0)} <clinit> · ${fmtNum(dp.deadFieldsRemoved || 0)} alan`,
    },
  ];

  const host = $('#homeReport');
  host.innerHTML = `
    <div class="rep-head glass">
      <div class="done-check">${icon('bolt')}</div>
      <div style="min-width:0;flex:1">
        <h2 class="edit-pop">${esc(data.modName || data.file || item?.name || 'JAR')} — Deobfuscation & Güvenlik Raporu</h2>
        <div class="rep-sub">${esc(data.loader || 'Java')} · ${fmtDur(data.durationMs || 0)} · ${fmtNum(findings.length)} güvenlik bulgusu (${highC} yüksek, ${medC} orta, ${infoC} bilgi)</div>
      </div>
      <button class="btn ghost" id="repBack">← Geri</button>
      ${backView === 'single' ? `<button class="btn primary" id="repDecompile">${icon('play')}Kaynak kodu çıkar</button>` : ''}
    </div>
    <div class="rep-compare">
      ${cards.map((c) => `
        <div class="cmp-card glass">
          <div class="cmp-top"><span>${esc(c.title)}</span><span>%${c.bar}</span></div>
          <div class="cmp-nums"><span class="cmp-before">${esc(c.before)}</span><span class="cmp-arrow">→</span><span class="cmp-after">${esc(c.after)}</span></div>
          <div class="cmp-bar"><i style="width:${c.bar}%"></i></div>
          <div class="cmp-note">${esc(c.note)}</div>
        </div>`).join('')}
    </div>
    <div class="sec-panel glass">
      <div class="sec-bar">
        <div class="panel-title" style="margin:0">${icon('shield')}Güvenlik & Davranış Taraması (${fmtNum(findings.length)})</div>
        <div class="grow"></div>
        <button class="sec-filter on" data-sev="all">Tümü (${findings.length})</button>
        <button class="sec-filter" data-sev="high">Yüksek (${highC})</button>
        <button class="sec-filter" data-sev="medium">Orta (${medC})</button>
        <button class="sec-filter" data-sev="info">Bilgi (${infoC})</button>
      </div>
      <div class="sec-list" id="secList"></div>
    </div>`;

  const renderSec = (sev) => {
    const list = sev === 'all' ? findings : findings.filter((f) => f.severity === sev);
    const el = $('#secList');
    if (!list.length) {
      el.innerHTML = `<div class="muted" style="padding:18px;text-align:center">Bu kategoride şüpheli bulgu yok.</div>`;
      return;
    }
    el.innerHTML = list.map((f) => `
      <div class="sec-row" title="Kopyalamak için tıkla" data-copy="${esc(f.location + ' — ' + f.detail)}">
        <span class="sec-sev ${esc(f.severity)}">${esc(f.severity)}</span>
        <span class="sec-cat">${esc(f.category)}</span>
        <span class="sec-loc" title="${esc(f.location)}">${esc(f.location)}</span>
        <span class="sec-det" title="${esc(f.detail)}">${esc(f.detail)}</span>
      </div>`).join('');
    el.querySelectorAll('.sec-row').forEach((row) => row.addEventListener('click', () => {
      navigator.clipboard?.writeText(row.dataset.copy || '');
      toast('Panoya kopyalandı', 'ok', 1800);
    }));
  };

  renderSec('all');
  host.querySelectorAll('.sec-filter').forEach((btn) => btn.addEventListener('click', () => {
    host.querySelectorAll('.sec-filter').forEach((b) => b.classList.remove('on'));
    btn.classList.add('on');
    renderSec(btn.dataset.sev);
  }));
  $('#repBack').addEventListener('click', () => setHome(backView === 'done' ? 'homeDone' : 'homeSingle'));
  if ($('#repDecompile')) $('#repDecompile').addEventListener('click', () => startRun());
  setHome('homeReport');
}

// ======================================================================== 15-layer JAR protector view

function openProtectView(item) {
  const a = item.analysis || {};
  const host = $('#homeProtect');
  host.innerHTML = `
    <div class="rep-head glass">
      <div class="done-check">${icon('shield')}</div>
      <div style="min-width:0;flex:1">
        <h2 class="edit-pop">JAR Koruma Zırhı — ${esc(a.modName || item.name)}</h2>
        <div class="rep-sub">${esc(item.name)} · ${fmtNum(a.classes || 0)} sınıf · Çalışabilir (100% JVM uyumlu) çok katmanlı koruma</div>
      </div>
      <button class="btn ghost" id="protBack">← Geri (Aç / Koru)</button>
    </div>
    <div class="single-grid">
      <div class="glass panel options">
        <div class="panel-title">${icon('bolt')}Koruma Katmanları</div>
        <div class="opt">
          <div class="opt-text"><b>Koruma Katman Sayısı</b><span>Her katmanda farklı anahtar ve dönüşüm uygulanır (1–20)</span></div>
          <div class="anim-range" style="margin:0;min-width:170px">
            <input type="range" id="protLayers" min="1" max="20" value="18">
            <output id="protLayersOut" style="min-width:68px">18 katman</output>
          </div>
        </div>
        <div class="opt"><div class="opt-text"><b>Debug & Metadata Temizliği</b><span>sourceFile, satır numaraları ve yerel değişken tablolarını siler</span></div><label class="switch"><input type="checkbox" id="protDebug" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Güvenli İsim Karıştırma (Renamer)</b><span>Sınıf, metot ve alanları bozmadan okunamaz adlara çevirir</span></div><label class="switch"><input type="checkbox" id="protRename" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>StackTrace String Şifreleme (&lt;clinit&gt; Havuz)</b><span>Çağıran sınıf/metot hash'i + static String[] havuzu</span></div><label class="switch"><input type="checkbox" id="protStrings" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Anti-Folding Sayı Karıştırma</b><span>int, long, float, double sabitlerini dinamik int[] dizisiyle gizler</span></div><label class="switch"><input type="checkbox" id="protNumbers" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>invokedynamic Çağrı Gizleme</b><span>Metot çağrılarını şifreli BootstrapMethod üzerinden yönlendirir</span></div><label class="switch"><input type="checkbox" id="protIndy" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Gelişmiş Akış & tableswitch Flattening</b><span>Çoklu opak koşullar, sahte try-catch ve kontrol akışı düzleştirme</span></div><label class="switch"><input type="checkbox" id="protFlow" checked><i></i></label></div>
      </div>
      <div class="glass panel options">
        <div class="panel-title">${icon('shield')}Anti-Decompiler, Anti-Tamper & Uyarı</div>
        <div class="opt"><div class="opt-text"><b>Özel Bytecode VM (Sanallaştırma)</b><span>Hesaplama/döngü metotlarını şifreli özel sanal makine komutlarına derler</span></div><label class="switch"><input type="checkbox" id="protVm" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>AES-256-GCM Şifreli Bellek Kasası (Vault)</b><span>Tüm sınıfları şifreli kasaya gömer; Recaf/decompiler uygulama sınıflarını göremez</span></div><label class="switch"><input type="checkbox" id="protVault" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Anti-Decompiler Bayrakları</b><span>ACC_SYNTHETIC ve ACC_BRIDGE bayraklarıyla decompiler'ları zorlar</span></div><label class="switch"><input type="checkbox" id="protAntiDecomp" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Kaynak Koruması (Resource)</b><span>.properties, .json, .xml ve .yaml uygulama kaynaklarını korur; framework meta-verisini bozmaz</span></div><label class="switch"><input type="checkbox" id="protResources" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>SHA-256 Bütünlük Doğrulaması</b><span>Çalışma anında sınıf ve kaynakların SHA-256 özetini doğrular</span></div><label class="switch"><input type="checkbox" id="protIntegrity" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Anti-Tamper / Anti-Debug (&lt;clinit&gt;)</b><span>-javaagent, -agentlib, -Xrunjdwp/jdwp ajanlarını ve adım-adım debug/tracing'i (zamanlama probu) çalışma anında yakalar; rastgele seçilen tepki: güvenlik hatası, sessiz sonsuz kilitlenme, gecikmeli çıkış veya yığın taşması — dokunan elini yakar</span></div><label class="switch"><input type="checkbox" id="protAntiTamper" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Yem / Tuzak Metotlar (Honeypot)</b><span>Gerçek koda birebir benzeyen, matematiksel olarak asla tetiklenmeyen sahte lisans/imza kontrolleri serpiştirir — tersine mühendisi yanlış izlerle yorar</span></div><label class="switch"><input type="checkbox" id="protHoney" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Uyarı Sınıfı ("Hayırdır aslanım...")</b><span>Recaf/decompiler ile açanların karşısına özel uyarı sınıfı çıkarır</span></div><label class="switch"><input type="checkbox" id="protWm" checked><i></i></label></div>
        <div style="margin-top:10px">
          <div class="muted small" style="margin-bottom:6px">Recaf / Decompiler'da görünecek mesaj</div>
          <input class="prot-input" id="protWmText" value="Hayırdır aslanım bizi mi yicen?">
        </div>
      </div>
    </div>
    <div class="action-bar" style="flex-wrap:wrap">
      <button class="btn ghost" id="protBack2">← Vazgeç</button>
      <div id="protStatus" class="grow" style="min-width:220px"></div>
      <button class="btn shield big" id="protRun">${icon('bolt')}18 Katmanlı Korumayı Başlat</button>
    </div>`;

  const syncLayers = () => {
    const v = $('#protLayers').value;
    $('#protLayersOut').textContent = v + ' katman';
    $('#protRun').innerHTML = `${icon('bolt')}${v} Katmanlı Korumayı Başlat`;
  };
  $('#protLayers').addEventListener('input', syncLayers);
  $('#protBack').addEventListener('click', () => setHome('homeSingle'));
  $('#protBack2').addEventListener('click', () => setHome('homeSingle'));
  $('#protRun').addEventListener('click', async () => {
    const btn = $('#protRun');
    btn.disabled = true;
    const jobId = 'prot-' + Date.now();
    let stageLabel = `${$('#protLayers').value} katmanlı koruma uygulanıyor…`;
    let frac = 0, sub = '';
    const renderProgress = () => {
      $('#protStatus').innerHTML = `
        <div style="display:flex;align-items:center;gap:8px;font-size:12.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
          <div class="spinner" style="width:14px;height:14px;flex:none"></div>
          <span style="overflow:hidden;text-overflow:ellipsis">${esc(stageLabel)}${sub ? ' — ' + esc(sub) : ''}</span>
        </div>
        <div style="height:5px;border-radius:4px;background:rgba(255,255,255,.08);overflow:hidden;margin-top:5px">
          <div style="height:100%;width:${Math.round(frac * 100)}%;background:var(--accent-strong);transition:width .25s"></div>
        </div>`;
    };
    renderProgress();
    const offEvent = jg.onEvent((jid, ev) => {
      if (jid !== jobId) return;
      if (ev.type === 'stage') { stageLabel = ev.label; frac = 0; sub = ''; renderProgress(); }
      else if (ev.type === 'progress') {
        frac = ev.total ? Math.min(1, ev.done / ev.total) : frac;
        sub = ev.current ? `${fmtNum(ev.done)} / ${fmtNum(ev.total)} — ${ev.current}` : `${fmtNum(ev.done)} / ${fmtNum(ev.total)}`;
        renderProgress();
      }
    });
    const cfg = {
      input: item.path,
      layers: Number($('#protLayers').value) || 15,
      stripDebug: $('#protDebug').checked,
      renameMembers: $('#protRename').checked,
      encryptStrings: $('#protStrings').checked,
      stackTraceKeyedStrings: $('#protStrings').checked,
      obfuscateNumbers: $('#protNumbers').checked,
      obfuscateInvokes: $('#protIndy').checked,
      obfuscateFlow: $('#protFlow').checked,
      flattenControlFlow: $('#protFlow').checked,
      virtualizeMethods: $('#protVm').checked,
      packVault: $('#protVault').checked,
      antiDecompiler: $('#protAntiDecomp').checked,
      protectResources: $('#protResources').checked,
      verifyIntegrity: $('#protIntegrity').checked,
      stripManifestMetadata: true,
      antiTamper: $('#protAntiTamper').checked,
      addHoneypots: $('#protHoney').checked,
      addWatermark: $('#protWm').checked,
      embedReportFile: false,
      watermarkText: $('#protWmText').value || 'Hayırdır aslanım bizi mi yicen?',
    };
    const { result, error } = await jg.protect(jobId, cfg);
    offEvent();
    btn.disabled = false;
    if (error || !result) {
      $('#protStatus').innerHTML = `<div style="display:flex;align-items:center;gap:8px;color:var(--err);font-size:12.5px">${icon('alert')}<span>${esc(error || 'Koruma başarısız')}</span></div>`;
      toast(error || 'Koruma başarısız', 'err', 6000);
      return;
    }
    await playPowerUp(() => {
      toast('JAR ' + result.layersApplied + ' katmanla korundu!', 'ok', 5000);
      $('#protStatus').innerHTML = `
        <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
          <span style="font-size:12.5px;color:var(--text-2)">⚡ Tamamlandı (${fmtDur(result.durationMs)}) — ${fmtNum(result.classesProtected)} sınıf · ${result.layersApplied} katman · ${fmtNum(result.stringsEncrypted)} string · ${fmtNum(result.numbersObfuscated)} sayı</span>
          <button class="btn ghost" id="protReveal" style="padding:4px 10px;font-size:12px">${icon('folder')}Klasörde Göster</button>
        </div>`;
      $('#protReveal').addEventListener('click', () => jg.show(result.output));
    });
  });
  setHome('homeProtect');
}

// ======================================================================== browser

const B = { root: null, title: '', files: null, sel: null, current: null, text: '' };

function bindBrowser() {
  let t = 0;
  $('#treeSearch').addEventListener('input', () => { clearTimeout(t); t = setTimeout(runSearch, 110); });
  $('#treeSearch').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { const first = $('#tree .res-item'); if (first) first.click(); }
  });
  $('#btnCopy').addEventListener('click', async () => {
    if (!B.text) return;
    await navigator.clipboard.writeText(B.text);
    toast('Kopyalandı');
  });
  $('#btnReveal').addEventListener('click', () => { if (B.current) jg.show(B.current); else if (B.root) jg.open(B.root); });
  $('#btnVscode').addEventListener('click', async () => { if (B.root && !(await jg.vscode(B.root))) toast('VS Code bulunamadı', 'err'); });
}

async function openBrowser(root, title) {
  await jg.allow(root);
  B.root = root;
  B.title = title || basename(root);
  B.files = null;
  B.current = null;
  B.text = '';
  $('#treeTitle').textContent = B.title;
  $('#treeTitle').title = root;
  $('#treeSearch').value = '';
  $('#crumbs').innerHTML = '<span class="muted">Bir dosya seç</span>';
  $('#codeMeta').textContent = '';
  $('#code').innerHTML = `<div class="code-placeholder">${icon('filecode')}<span>Soldan bir dosya seç</span></div>`;
  go('browser');
  const tree = $('#tree');
  tree.innerHTML = '';
  await renderDir(tree, root, 0, true);
  // expand src/main/java down to the first interesting package
  const javaNode = await expandPath(['src', 'main', 'java']);
  if (javaNode) javaNode.scrollIntoView({ block: 'nearest' });
}

async function listCompact(dir) {
  const entries = await jg.list(dir);
  const javaish = /[\\/]java\d*$|[\\/]java\d*[\\/]/.test(dir);
  const out = [];
  for (const e of entries) {
    if (!e.dir) { out.push(e); continue; }
    let label = e.name;
    let p = e.path;
    if (javaish) {
      // collapse single-child package chains: com.example.mod
      for (let guard = 0; guard < 12; guard++) {
        const sub = await jg.list(p);
        if (sub.length === 1 && sub[0].dir) { label += '.' + sub[0].name; p = sub[0].path; } else break;
      }
    }
    out.push({ ...e, label, path: p });
  }
  return out;
}

function fileIcon(name) {
  if (/\.(java|kt)$/i.test(name)) return icon('filecode', 'ic java');
  if (/\.(png|jpe?g|gif|webp|ico|bmp)$/i.test(name)) return icon('image', 'ic');
  if (/\.(jar|zip)$/i.test(name)) return icon('zip', 'ic');
  if (/\.md$/i.test(name)) return icon('report', 'ic');
  return icon('file', 'ic');
}

async function renderDir(container, dir, depth, isRoot) {
  const entries = await listCompact(dir);
  let frag = document.createDocumentFragment();
  let n = 0;
  for (const e of entries) {
    if (++n % 400 === 0) {
      // thousands of files: hand the frame back to the browser between batches
      container.appendChild(frag);
      frag = document.createDocumentFragment();
      await new Promise((r) => requestAnimationFrame(r));
    }
    const row = document.createElement('div');
    row.className = 'node';
    row.style.paddingLeft = 6 + depth * 14 + 'px';
    row.dataset.path = e.path;
    if (e.dir) {
      const isPkg = (e.label || e.name).includes('.');
      row.innerHTML = `${icon('chevron', 'tw')}${icon('folder', 'ic')}<span class="nm ${isPkg ? 'pk' : ''}">${esc(e.label || e.name)}</span>`;
      const kids = document.createElement('div');
      kids.hidden = true;
      row.addEventListener('click', async () => {
        const open = !row.classList.contains('open');
        row.classList.toggle('open', open);
        if (open && !kids.dataset.loaded) { kids.dataset.loaded = '1'; await renderDir(kids, e.path, depth + 1); }
        kids.hidden = !open;
      });
      row._kids = kids;
      frag.appendChild(row);
      frag.appendChild(kids);
    } else {
      row.innerHTML = `<span style="width:14px"></span>${fileIcon(e.name)}<span class="nm">${esc(e.name)}</span>`;
      row.addEventListener('click', () => openFile(e.path));
      frag.appendChild(row);
    }
  }
  container.appendChild(frag);
  if (isRoot && !entries.length) container.innerHTML = '<div class="muted" style="padding:12px">Klasör boş ya da erişilemiyor</div>';
}

async function expandPath(segments) {
  let container = $('#tree');
  let node = null;
  let cur = B.root;
  for (const seg of segments) {
    cur = cur + sep(cur) + seg;
    node = $$(':scope > .node', container).find((n) => n.dataset.path === cur || n.dataset.path.startsWith(cur + sep(cur)));
    if (!node) return null;
    if (!node.classList.contains('open')) await new Promise((res) => { node.click(); setTimeout(res, 0); });
    await waitLoaded(node._kids);
    container = node._kids;
    cur = node.dataset.path;
  }
  return node;
}

function waitLoaded(kids) {
  return new Promise((res) => {
    const check = () => (kids && kids.dataset.loaded && kids.childElementCount ? res() : setTimeout(check, 30));
    setTimeout(check, 0);
    setTimeout(res, 2500);
  });
}

async function runSearch() {
  const q = $('#treeSearch').value.trim().toLowerCase();
  const tree = $('#tree');
  if (!B.root) return;
  if (!q) { tree.innerHTML = ''; await renderDir(tree, B.root, 0, true); await expandPath(['src', 'main', 'java']); return; }
  if (!B.files) B.files = await jg.walk(B.root);
  const scored = [];
  for (const f of B.files) {
    const name = f.slice(f.lastIndexOf('/') + 1).toLowerCase();
    let score = -1;
    if (name.startsWith(q)) score = 3;
    else if (name.includes(q)) score = 2;
    else if (f.toLowerCase().includes(q)) score = 1;
    if (score > 0) scored.push([score, f]);
    if (scored.length > 4000) break;
  }
  scored.sort((a, b) => b[0] - a[0] || a[1].length - b[1].length);
  const hl = (s) => { const i = s.toLowerCase().indexOf(q); return i < 0 ? esc(s) : esc(s.slice(0, i)) + '<mark>' + esc(s.slice(i, i + q.length)) + '</mark>' + esc(s.slice(i + q.length)); };
  tree.innerHTML = scored.slice(0, 300).map(([, f]) => {
    const name = f.slice(f.lastIndexOf('/') + 1);
    return `<div class="res-item" data-f="${esc(f)}"><b>${hl(name)}</b><span>${esc(f)}</span></div>`;
  }).join('') || '<div class="muted" style="padding:12px">Sonuç yok</div>';
  $$('.res-item', tree).forEach((el) => el.addEventListener('click', () => openFile(B.root + sep(B.root) + el.dataset.f.split('/').join(sep(B.root)))));
}

async function openFile(file) {
  $$('#tree .node.sel').forEach((n) => n.classList.remove('sel'));
  const node = $$('#tree .node').find((n) => n.dataset.path === file);
  if (node) node.classList.add('sel');
  B.current = file;
  const rel = file.startsWith(B.root) ? file.slice(B.root.length + 1) : basename(file);
  const parts = rel.split(/[\\/]/);
  // compact java packages in crumbs
  const srcIdx = parts.findIndex((p, i) => /^java\d*$/.test(p) && parts[i - 1] === 'main');
  let crumbs;
  if (srcIdx >= 0 && parts.length - srcIdx > 2) {
    crumbs = [...parts.slice(0, srcIdx + 1), parts.slice(srcIdx + 1, -1).join('.'), parts[parts.length - 1]];
  } else crumbs = parts;
  $('#crumbs').innerHTML = crumbs.map((c, i) => (i === crumbs.length - 1 ? `<b>${esc(c)}</b>` : `<span>${esc(c)}</span>${icon('chevron')}`)).join('');
  const code = $('#code');
  code.onscroll = null;
  code.innerHTML = '<div class="code-placeholder"><div class="spinner"></div></div>';
  const res = await jg.read(file);
  if (B.current !== file) return;
  B.text = res.text || '';
  if (res.image) {
    code.innerHTML = `<div class="img-view"><img src="${res.image}" alt=""></div>`;
    $('#codeMeta').textContent = fmtSize(res.size);
    return;
  }
  if (res.error || res.binary) {
    code.innerHTML = `<div class="code-placeholder">${icon(res.binary ? 'file' : 'alert')}<span>${esc(res.binary ? 'İkili dosya — önizleme yok' : res.error)}</span></div>`;
    $('#codeMeta').textContent = res.size ? fmtSize(res.size) : '';
    return;
  }
  const big = res.text.length > 1_500_000;
  const lines = big ? res.text.replace(/\r\n?/g, '\n').split('\n').map((l) => esc(l)) : Highlight.render(res.text, file);
  $('#codeMeta').textContent = `${fmtNum(lines.length)} satır · ${fmtSize(res.size)}${big ? ' · renklendirme kapalı' : ''}`;
  let maxLen = 0;
  for (const raw of res.text.split('\n')) if (raw.length > maxLen) maxLen = raw.length;
  renderCode(lines, Math.min(maxLen, 2000));
}

/* Only the visible lines are in the DOM, so files with 100k lines open instantly. */
const LINE_H = 21;
function renderCode(lines, maxLen) {
  const code = $('#code');
  const gutter = String(lines.length).length + 1;
  code.innerHTML = `<div class="vsizer" style="height:${lines.length * LINE_H + 40}px;width:calc(${maxLen}ch + ${gutter}ch + 90px)"><div class="vwin"></div></div>`;
  const win = $('.vwin', code);
  let last = -1;
  const draw = () => {
    const first = Math.max(0, Math.floor(code.scrollTop / LINE_H) - 40);
    if (first === last && win.childElementCount) return;
    last = first;
    const end = Math.min(lines.length, first + Math.ceil(code.clientHeight / LINE_H) + 80);
    let html = '';
    for (let j = first; j < end; j++) html += `<div class="l"><i style="width:${gutter}ch">${j + 1}</i><s>${lines[j] || ' '}</s></div>`;
    win.style.transform = `translateY(${first * LINE_H + 10}px)`;
    win.innerHTML = html;
  };
  let raf = 0;
  code.onscroll = () => { cancelAnimationFrame(raf); raf = requestAnimationFrame(draw); };
  code.scrollTop = 0;
  code.scrollLeft = 0;
  draw();
}

// ======================================================================== history

async function renderHistory() {
  const list = await jg.getHistory();
  const host = $('#history');
  if (!list.length) {
    host.innerHTML = `<div class="empty-state">${icon('history')}<p>Henüz bir şey çıkarmadın.</p></div>`;
    return;
  }
  host.innerHTML = list.map((h, i) => `
    <div class="glass h-card" data-i="${i}">
      <div class="h-top">
        <div class="q-icon">${h.icon ? `<img src="${h.icon}" alt="">` : icon('cube')}</div>
        <div style="min-width:0;flex:1"><div class="h-name">${esc(h.name)}</div>
        <div class="h-sub">${esc([h.loader, h.version ? 'v' + h.version : null, h.mcVersion ? 'MC ' + h.mcVersion : null].filter(Boolean).join(' · '))}</div></div>
      </div>
      <div class="h-stats">
        <span>${icon('filecode')}${fmtNum(h.decompiled)} dosya</span>
        ${h.repaired ? `<span>${icon('wrench')}${fmtNum(h.repaired)} onarım</span>` : ''}
        <span>${icon('clock')}${new Date(h.date).toLocaleString('tr-TR', { dateStyle: 'short', timeStyle: 'short' })}</span>
      </div>
      <div class="h-actions">
        ${h.exists ? `<button class="btn" data-act="browse">${icon('code')}Gezgin</button><button class="btn ghost" data-act="folder">${icon('folder')}Klasör</button>` : '<span class="muted small" style="align-self:center">Klasör silinmiş</span>'}
        <div class="grow"></div>
        <button class="icon-btn" data-act="remove" title="Listeden kaldır">${icon('trash')}</button>
      </div>
    </div>`).join('');
  $$('.h-card', host).forEach((card) => {
    const h = list[Number(card.dataset.i)];
    $$('[data-act]', card).forEach((b) => b.addEventListener('click', async () => {
      if (b.dataset.act === 'browse') openBrowser(h.output, h.name);
      if (b.dataset.act === 'folder') jg.open(h.output);
      if (b.dataset.act === 'remove') { await jg.removeHistory(h.output); renderHistory(); }
    }));
  });
}

// ======================================================================== settings

// ---- motion: every animation duration in motion.css is multiplied by --anim
const ANIM_PRESETS = [[0, 'Kapalı'], [0.5, 'Hızlı'], [1, 'Normal'], [1.6, 'Yavaş']];

function applyMotion(s) {
  const v = Math.max(0, Math.min(3, Number(s.animSpeed ?? 1)));
  const root = document.documentElement;
  root.style.setProperty('--anim', String(v));
  root.dataset.anim = v === 0 ? 'off' : 'on';
  root.dataset.bgmotion = s.bgMotion === false ? 'off' : 'on';
  if (s.animSpeed != null) root.dataset.animForced = '1';
}

function animLabel(v) {
  if (!v) return 'kapalı';
  return `x${v.toFixed(1)} · geçiş ${Math.round(520 * v)} ms`;
}

function renderMotionPanel(host) {
  const s = state.settings;
  const v = Number(s.animSpeed ?? 1);
  host.innerHTML = `
    <div class="panel-title">${icon('sparkle')}Arayüz ve animasyon</div>
    <div class="opt col">
      <div class="opt-text"><b>Animasyon süresi</b><span>Sayfa geçişleri, kartların sırayla gelişi, düğmeler ve bildirimler</span></div>
      <div class="seg" id="segAnim">${ANIM_PRESETS.map(([pv, l]) => `<button data-v="${pv}" class="${pv === v ? 'on' : ''}">${l}</button>`).join('')}</div>
      <div class="anim-range">
        <input type="range" id="animRange" min="0" max="3" step="0.1" value="${v}" aria-label="Animasyon süresi çarpanı">
        <output id="animOut">${animLabel(v)}</output>
      </div>
      <div class="anim-preview" id="animPreview">${[0, 1, 2, 3, 4, 5].map((i) => `<i style="--i:${i}"></i>`).join('')}<button class="btn ghost" id="animReplay" style="margin-left:auto">${icon('play')}Önizle</button></div>
    </div>
    ${toggleRow('bgMotion', 'Hareketli arka plan', 'Arkadaki renkli ışıklar yavaşça süzülür')}`;
  const set = async (nv, save = true) => {
    nv = Math.round(nv * 10) / 10;
    state.settings.animSpeed = nv;
    applyMotion(state.settings);
    $('#animRange', host).value = nv;
    $('#animOut', host).textContent = animLabel(nv);
    $$('#segAnim button', host).forEach((b) => b.classList.toggle('on', Number(b.dataset.v) === nv));
    if (save) await saveSettings({ animSpeed: nv });
  };
  const replay = () => {
    const p = $('#animPreview');
    if (p) p.querySelectorAll('i').forEach((i) => { i.style.animation = 'none'; void i.offsetWidth; i.style.animation = ''; });
  };
  $$('#segAnim button', host).forEach((b) => b.addEventListener('click', () => { set(Number(b.dataset.v)); replay(); }));
  $('#animRange', host).addEventListener('input', (e) => set(Number(e.target.value), false));
  $('#animRange', host).addEventListener('change', (e) => { set(Number(e.target.value)); replay(); });
  $('#animReplay', host).addEventListener('click', replay);
}

async function renderSettings(animate = false) {
  const s = state.settings;
  const host = $('#settings');
  host.classList.toggle('still', !animate);
  host.innerHTML = `
    <div class="glass panel" id="setMotion"></div>
    <div class="glass panel" id="setDefaults"></div>
    <div class="glass panel">
      <div class="panel-title">${icon('folder')}Çıktı konumu</div>
      <div class="opt col">
        <div class="seg" id="segOut">
          <button data-v="next" class="${s.outputMode !== 'custom' ? 'on' : ''}">JAR'ın yanına</button>
          <button data-v="custom" class="${s.outputMode === 'custom' ? 'on' : ''}">Özel klasör</button>
        </div>
        <div style="display:flex;gap:8px;align-items:center">
          <div class="field" style="flex:1;min-width:0">${icon('folder')}<span class="out-path">${esc(s.outputMode === 'custom' && s.outputDir ? s.outputDir : '<jar klasörü>\\<ad>-src')}</span></div>
          <button class="btn" id="setPickOut">Seç</button>
        </div>
      </div>
      ${toggleRow('openBrowserOnDone', 'Bitince sonucu göster', 'İşlem bitince özet kartı ve gezgin kısayolu açılır')}
      ${toggleRow('compactNav', 'Kompakt gezinme', 'Üst menüde sadece ikonlar görünür, metin etiketleri gizlenir')}
    </div>
    <div class="glass panel" id="setSystem"><div class="panel-title">${icon('coffee')}Sistem</div><div class="muted">Yükleniyor…</div></div>
    <div class="glass panel">
      <div class="panel-title">${icon('sparkle')}Hakkında</div>
      <dl class="about-list">
        <dt>Ana decompiler</dt><dd>Vineflower 1.12.0</dd>
        <dt>Onarım</dt><dd>Vineflower 1.10.1 · CFR 0.152 · Procyon 0.6.0</dd>
        <dt>Bytecode</dt><dd>ASM 9.11.1</dd>
        <dt>Eşlemeler</dt><dd>Mojang (resmi), Yarn, Intermediary, MCPConfig, MCP</dd>
      </dl>
      <p class="muted small" style="margin:14px 0 0">Eşlemeler ilk kullanımda indirilip önbelleğe alınır; sonrasında çevrimdışı da çalışır.</p>
    </div>`;
  renderMotionPanel($('#setMotion'));
  renderOptionsDefaults($('#setDefaults'));
  $$('#segOut button').forEach((b) => b.addEventListener('click', async () => {
    if (b.dataset.v === 'custom' && !state.settings.outputDir) {
      const d = await jg.pickFolder('Çıktı klasörü');
      if (!d) return;
      await saveSettings({ outputMode: 'custom', outputDir: d });
    } else await saveSettings({ outputMode: b.dataset.v });
    renderSettings();
  }));
  $('#setPickOut').addEventListener('click', async () => {
    const d = await jg.pickFolder('Çıktı klasörü');
    if (d) { await saveSettings({ outputMode: 'custom', outputDir: d }); renderSettings(); }
  });
  $$('#settings [data-toggle]').forEach((inp) => inp.addEventListener('change', () => saveSettings({ [inp.dataset.toggle]: inp.checked })));

  if (!state.info) state.info = await jg.info();
  const info = state.info;
  const size = await jg.cacheSize();
  $('#setSystem').innerHTML = `
    <div class="panel-title">${icon('coffee')}Sistem</div>
    <dl class="about-list">
      <dt>Java</dt><dd>${esc(info.javaVersion || 'bulunamadı')} ${info.bundled ? '<span class="badge soft">dahili</span>' : ''}</dd>
      <dt>Bellek</dt><dd>${esc(info.heap)}</dd>
      <dt>Önbellek</dt><dd>${fmtSize(size)}</dd>
      <dt>Sürüm</dt><dd>JarGlass ${esc(info.appVersion)}</dd>
    </dl>
    <div style="display:flex;gap:8px;margin-top:14px">
      <button class="btn" id="setClearCache">${icon('trash')}Eşleme önbelleğini temizle</button>
    </div>`;
  $('#setClearCache').addEventListener('click', async () => { await jg.clearCache(); toast('Önbellek temizlendi'); renderSettings(); });
}

function renderOptionsDefaults(host) {
  const s = state.settings;
  const choices = mappingChoices(null);
  host.innerHTML = `
    <div class="panel-title">${icon('settings')}Varsayılan seçenekler</div>
    <div class="opt col">
      <div class="opt-text"><b>İsim eşlemesi</b><span>Otomatik: Fabric → Mojang (yoksa Yarn), Forge 1.17+ → Mojang, eski Forge → MCP</span></div>
      <div class="seg" id="setSegMap">${choices.map(([v, l]) => `<button data-v="${v}" class="${v === s.mapping ? 'on' : ''}">${l}</button>`).join('')}</div>
    </div>
    ${toggleRow('nested', 'İç içe JAR\'lar', 'Jar-in-Jar / JarJar içindeki kütüphaneleri de çıkar')}
    ${toggleRow('repair', 'Akıllı onarım', 'Çözülemeyen metotları diğer decompiler\'larla onar')}
    ${toggleRow('deobfuscate', 'Deobfuscation', 'Obfuscator izlerini geri çevir, karartılmış alanlara isim ver')}
    ${toggleRow('zip', 'ZIP de oluştur', 'Kaynak klasörünün yanına .zip koy')}
    ${toggleRow('kotlin', 'Kotlin olarak yaz (.kt)', 'Deneysel Kotlin çıktısı')}
    ${toggleRow('renameObfuscated', 'Karartılmış isimleri düzelt', 'Geçersiz/kısa isimleri yeniden adlandır')}
    ${toggleRow('skipLibraries', 'Gömülü kütüphaneleri atla', 'Bilinen açık kaynak kütüphaneleri yazma, sadece modun kendi kodu')}`;
  $$('#setSegMap button', host).forEach((b) => b.addEventListener('click', () => {
    saveSettings({ mapping: b.dataset.v });
  }));
}

// ======================================================================== JAR Analizi (envanter)

function bindInventory() {
  $('#invPick').addEventListener('click', pickInventoryJar);
  $('#invSearch').addEventListener('input', renderInventoryTable);
  $('#invTableWrap').addEventListener('click', (e) => {
    const row = e.target.closest('.inv-row');
    if (row) openBytecode(row.dataset.cls);
  });
  $('#bcClose').addEventListener('click', closeBytecode);
  $('#bcOverlay').addEventListener('click', (e) => { if (e.target.id === 'bcOverlay') closeBytecode(); });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && $('#bcOverlay').classList.contains('show')) closeBytecode(); });
}

async function openBytecode(className) {
  const overlay = $('#bcOverlay');
  overlay.classList.add('show');
  $('#bcTitle').textContent = className.replace(/\//g, '.');
  $('#bcBody').innerHTML = `<div class="inv-section muted" style="grid-column:1/-1">Okunuyor…</div>`;
  const { result, error } = await jg.bytecode(state.inventory.file, className);
  if (error || !result) {
    $('#bcBody').innerHTML = `<div class="inv-section muted" style="grid-column:1/-1">${esc(error || 'Bytecode okunamadı')}</div>`;
    return;
  }
  state.bytecode = result;
  renderBytecodeModal(null);
}

function closeBytecode() {
  $('#bcOverlay').classList.remove('show');
}

function renderBytecodeModal(selected) {
  const d = state.bytecode;
  $('#bcTitle').textContent = `${d.name.replace(/\//g, '.')}  —  ${d.access}${d.superName && d.superName !== 'java/lang/Object' ? ' extends ' + d.superName.replace(/\//g, '.') : ''}`;
  const fieldRows = d.fields.map((f) =>
    `<div class="bc-member" data-kind="field" data-i="${d.fields.indexOf(f)}"><span class="nm">${esc(f.name)}</span><span class="ds">: ${esc(f.desc)}</span></div>`).join('');
  const methodRows = d.methods.map((m, i) =>
    `<div class="bc-member ${selected && selected.kind === 'method' && selected.i === i ? 'sel' : ''}" data-kind="method" data-i="${i}"><span class="nm">${esc(m.name)}</span><span class="ds">${esc(m.desc)}</span></div>`).join('');
  $('#bcBody').innerHTML = `
    <div class="bc-members">
      <h5>Alanlar (${d.fields.length})</h5>${fieldRows || '<div class="muted" style="padding:4px 8px">yok</div>'}
      <h5>Metotlar (${d.methods.length})</h5>${methodRows || '<div class="muted" style="padding:4px 8px">yok</div>'}
      ${d.bootstrapMethods.length ? `<h5>invokedynamic bootstrap (${d.bootstrapMethods.length})</h5>${
        d.bootstrapMethods.map((b) => `<div class="bc-member" style="cursor:default"><span class="nm">${esc(b.name)}</span><span class="ds">${esc(b.owner.replace(/\//g, '.'))}</span></div>`).join('')
      }` : ''}
    </div>
    <pre class="bc-listing">${esc(selected ? bytecodeMemberListing(selected) : d.fullListing)}</pre>`;
  $$('.bc-member[data-kind]', $('#bcBody')).forEach((el) => el.addEventListener('click', () => {
    renderBytecodeModal({ kind: el.dataset.kind, i: Number(el.dataset.i) });
  }));
}

// ======================================================================== Mapping Manager

function bindMapping() {
  $('#mapRun').addEventListener('click', runMapping);
  $('#mapVersion').addEventListener('keydown', (e) => { if (e.key === 'Enter') runMapping(); });
}

async function runMapping() {
  const version = $('#mapVersion').value.trim();
  if (!version) { toast('Bir Minecraft sürümü gir (örn. 1.20.1)', 'err'); return; }
  const sourceNs = $('#mapSource').value;
  const targets = [];
  if ($('#mapTgtMojang').checked) targets.push('mojang');
  if ($('#mapTgtYarn').checked) targets.push('yarn');
  if ($('#mapTgtMcp').checked) targets.push('mcp');
  if (!targets.length) { toast('En az bir hedef eşleme seç', 'err'); return; }
  if (targets.length > 2) { toast('En fazla 2 hedef karşılaştırılabilir', 'err'); return; }
  const btn = $('#mapRun');
  btn.disabled = true;
  const prev = btn.innerHTML;
  btn.innerHTML = `${icon('clock')}İndiriliyor…`;
  $('#mapResults').innerHTML = `<div class="inv-section muted">Eşleme(ler) indiriliyor ve ayrıştırılıyor — büyük sürümlerde biraz sürebilir…</div>`;
  try {
    const { result, error } = await jg.mapping(version, sourceNs, targets);
    if (error || !result) { $('#mapResults').innerHTML = `<div class="inv-section muted">${esc(error || 'Eşleme alınamadı')}</div>`; return; }
    renderMappingResults(result);
  } finally {
    btn.disabled = false;
    btn.innerHTML = prev;
  }
}

function renderMappingResults(d) {
  const cards = d.results.map((r) => `
    <div class="map-card glass">
      <h5>${esc(mapTargetLabel(r.target))}</h5>
      ${r.ok
        ? `<span class="badge ok">${esc(r.label)}</span><span class="muted" style="font-size:12px">${fmtNum(r.classCount)} sınıf · ${fmtNum(r.methodCount)} metot · ${fmtNum(r.fieldCount)} alan</span>`
        : `<span class="badge err">başarısız</span><span class="muted" style="font-size:12px">${esc(r.error)}</span>`}
    </div>`).join('');

  let previewHtml = '';
  const ok = d.results.filter((r) => r.ok);
  if (ok.length === 1) {
    previewHtml = `<div class="inv-section glass"><h4>Önizleme — ${esc(mapTargetLabel(ok[0].target))} (ilk ${fmtNum(ok[0].sampleClasses.length)})</h4>
      <table class="inv-table"><thead><tr><th>Obfuscated</th><th>${esc(mapTargetLabel(ok[0].target))}</th></tr></thead><tbody>${
        ok[0].sampleClasses.map((s) => `<tr><td class="mono nm">${esc(s.from)}</td><td class="mono nm">${esc(s.to)}</td></tr>`).join('')
      }</tbody></table></div>`;
  }

  let compareHtml = '';
  if (d.comparison) {
    if (!d.comparison.comparable) {
      compareHtml = `<div class="inv-section muted">Karşılaştırma yapılamadı — her iki hedef de başarıyla indirilmeliydi.</div>`;
    } else {
      compareHtml = `<div class="inv-section glass">
        <h4>Karşılaştırma: ${esc(mapTargetLabel(d.results[0].target))} ↔ ${esc(mapTargetLabel(d.results[1].target))}</h4>
        <p class="muted" style="margin:0 0 10px">${fmtNum(d.comparison.sameCount)} sınıf her iki kaynakta da aynı okunabilir isme sahip,
          ${fmtNum(d.comparison.differentCount)} sınıf farklı isimlendirilmiş (paket kuralları veya terminoloji farkı — "yanlış" değil, sadece farklı).</p>
        ${d.comparison.differences.length ? `<table class="inv-table"><thead><tr><th>Obfuscated</th><th>${esc(mapTargetLabel(d.results[0].target))}</th><th>${esc(mapTargetLabel(d.results[1].target))}</th></tr></thead><tbody>${
          d.comparison.differences.map((x) => `<tr><td class="mono nm">${esc(x.runtime)}</td><td class="mono nm">${esc(x.a)}</td><td class="mono nm">${esc(x.b)}</td></tr>`).join('')
        }</tbody></table>` : ''}
      </div>`;
    }
  }

  $('#mapResults').innerHTML = `<div class="map-cards">${cards}</div>${compareHtml}${previewHtml}`;
}

function mapTargetLabel(target) {
  return { mojang: 'Mojang (resmi)', yarn: 'Yarn', mcp: 'MCP' }[target] || target;
}

// ======================================================================== Benchmark Lab

function bindBenchmark() {
  $('#benchRun').addEventListener('click', runBenchmark);
}

async function runBenchmark() {
  const btn = document.getElementById('benchRunAgain') || $('#benchRun');
  btn.disabled = true;
  const prevHtml = btn.innerHTML;
  btn.innerHTML = `${icon('clock')}Çalışıyor…`;
  try {
    const { result, error } = await jg.benchmark();
    if (error || !result) { toast(error || 'Benchmark çalıştırılamadı', 'err'); return; }
    state.benchmark = result;
    go('benchmark');
    renderBenchmark();
  } finally {
    btn.disabled = false;
    btn.innerHTML = prevHtml;
  }
}

const BENCH_STATUS_BADGE = {
  ok: '<span class="badge ok">ok</span>',
  partial: '<span class="badge warn">kısmi</span>',
  failed: '<span class="badge err">hatalı</span>',
  missing: '<span class="badge err">yok</span>',
};

function renderBenchmark() {
  const d = state.benchmark;
  const engines = d.engineRuns.map((e) => e.engine);
  $('#benchRoot').innerHTML = `
    <div class="inv-summary glass">
      <b>${fmtNum(d.fixtures.length)} fixture</b>
      <span class="chip">${fmtNum(d.totalMs)} ms toplam</span>
      <span class="grow"></span>
      <button class="btn ghost" id="benchRunAgain">${icon('play')}Tekrar çalıştır</button>
    </div>
    <div class="bench-engines">
      ${d.engineRuns.map((e) => `
        <div class="bench-engine-card glass">
          <div class="bec-name">${esc(e.engine)}</div>
          <div class="bec-time">${fmtNum(e.elapsedMs)} ms</div>
          <div class="bec-counts">
            <span class="badge ok">${e.ok} ok</span>
            ${e.partial ? `<span class="badge warn">${e.partial} kısmi</span>` : ''}
            ${e.failed ? `<span class="badge err">${e.failed} hatalı</span>` : ''}
            ${e.missing ? `<span class="badge err">${e.missing} yok</span>` : ''}
          </div>
        </div>`).join('')}
    </div>
    <div class="inv-table-wrap" style="flex:1">
      <table class="inv-table">
        <thead><tr><th>Java yapısı</th>${engines.map((e) => `<th>${esc(e)}</th>`).join('')}</tr></thead>
        <tbody>${d.fixtures.map((f) => `<tr>
          <td class="nm">${esc(f.label)}</td>
          ${f.engines.map((r) => `<td title="${esc(r.problems.join('; '))}">${BENCH_STATUS_BADGE[r.status] || esc(r.status)}</td>`).join('')}
        </tr>`).join('')}</tbody>
      </table>
    </div>
    <div class="inv-section muted">${esc(d.note)}</div>`;
  $('#benchRunAgain').addEventListener('click', runBenchmark);
}

function bytecodeMemberListing(sel) {
  const d = state.bytecode;
  if (sel.kind === 'method') {
    const m = d.methods[sel.i];
    const extra = [];
    if (m.locals.length) extra.push('Yerel değişkenler: ' + m.locals.map((l) => `${l.name}:${l.desc}`).join(', '));
    if (m.tryCatches.length) extra.push(`${m.tryCatches.length} try/catch bloğu (${m.tryCatches.filter((t) => !t.type).length} finally)`);
    if (!m.hasDebugInfo) extra.push('(hata ayıklama bilgisi yok — sınıf debug bilgisiyle derlenmemiş/kaldırılmış)');
    return (extra.length ? extra.join('\n') + '\n\n' : '') + m.listing;
  }
  const f = d.fields[sel.i];
  return `${f.access} ${f.desc} ${f.name}${f.value != null ? ' = ' + f.value : ''}${f.signature ? '\nimza: ' + f.signature : ''}`;
}

async function pickInventoryJar() {
  const paths = await jg.pickJars();
  if (!paths.length) return;
  const file = paths[0];
  const empty = $('#invEmpty');
  empty.innerHTML = `<svg><use href="#i-layers"/></svg><h2>${esc(basename(file))} taranıyor…</h2><p class="muted">Sınıflar, kaynaklar ve manifest okunuyor — çıkarma yapılmıyor, sadece okuma.</p>`;
  const { result, error } = await jg.inventory(file);
  if (error || !result) {
    toast(error || 'JAR envanteri çıkarılamadı', 'err');
    resetInventoryEmpty();
    return;
  }
  state.inventory = { file, ...result };
  state.invFilter = { pkg: null, special: null };
  go('inventory');
  renderInventorySummary();
  renderInventoryPackages();
  renderInventoryTable();
}

function resetInventoryEmpty() {
  const empty = $('#invEmpty');
  empty.innerHTML = `<svg><use href="#i-layers"/></svg><h2>Bir JAR seç</h2>
    <p class="muted">Herhangi bir JAR'ın (çıkarmadan) paket/sınıf/metot envanterini, manifest'ini,
      kaynak dosyalarını ve olası çakışmaları gör.</p>
    <button class="btn primary" id="invPick"><svg><use href="#i-folder"/></svg> JAR Seç</button>`;
  $('#invPick').addEventListener('click', pickInventoryJar);
}

function renderInventorySummary() {
  const d = state.inventory;
  const chips = [
    `<span class="chip"><b>${fmtNum(d.totalClasses)}</b> sınıf</span>`,
    `<span class="chip"><b>${fmtNum(d.totalResources)}</b> kaynak</span>`,
    `<span class="chip"><b>${fmtSize(d.totalSize)}</b></span>`,
  ];
  if (d.brokenClasses) chips.push(`<span class="badge warn">${fmtNum(d.brokenClasses)} okunamayan sınıf</span>`);
  if (d.duplicateClasses.length) chips.push(`<span class="badge warn">${fmtNum(d.duplicateClasses.length)} çakışan sınıf</span>`);
  if (d.unresolvedSupertypes.length) chips.push(`<span class="badge warn">${fmtNum(d.unresolvedSupertypes.length)} çözülemeyen üst tip</span>`);
  if (!d.duplicateClasses.length && !d.unresolvedSupertypes.length && !d.brokenClasses) chips.push(`<span class="badge ok">${icon('check')}çakışma bulunamadı</span>`);
  $('#invSummary').innerHTML = `<b style="margin-right:6px">${esc(basename(d.file))}</b>` + chips.join('')
    + `<span class="grow"></span><button class="btn ghost" id="invPickAnother">${icon('folder')}Başka JAR</button>`;
  $('#invPickAnother').addEventListener('click', pickInventoryJar);
}

function invPackageCounts() {
  const pkgs = new Map();
  for (const c of state.inventory.classes) {
    const k = c.pkg || '(default paket)';
    pkgs.set(k, (pkgs.get(k) || 0) + 1);
  }
  return [...pkgs.entries()].sort((a, b) => a[0].localeCompare(b[0]));
}

function renderInventoryPackages() {
  const d = state.inventory;
  const f = state.invFilter || {};
  const specials = [];
  specials.push(`<div class="node" data-special="manifest">${icon('report', 'ic')}<span class="nm">Manifest</span></div>`);
  specials.push(`<div class="node" data-special="resources">${icon('zip', 'ic')}<span class="nm">Kaynaklar</span><span class="pk">${fmtNum(d.totalResources)}</span></div>`);
  if (d.duplicateClasses.length) specials.push(`<div class="node" data-special="duplicates">${icon('alert', 'ic')}<span class="nm">Çakışan sınıflar</span><span class="pk">${fmtNum(d.duplicateClasses.length)}</span></div>`);
  if (d.unresolvedSupertypes.length) specials.push(`<div class="node" data-special="unresolved">${icon('alert', 'ic')}<span class="nm">Çözülemeyen üst tipler</span><span class="pk">${fmtNum(d.unresolvedSupertypes.length)}</span></div>`);
  const all = `<div class="node ${!f.pkg && !f.special ? 'sel' : ''}" data-pkg="">${icon('layers', 'ic')}<span class="nm">Tüm sınıflar</span><span class="pk">${fmtNum(d.totalClasses)}</span></div>`;
  const pkgRows = invPackageCounts().map(([p, n]) =>
    `<div class="node ${f.pkg === p ? 'sel' : ''}" data-pkg="${esc(p)}">${icon('folder', 'ic')}<span class="nm">${esc(p)}</span><span class="pk">${fmtNum(n)}</span></div>`).join('');
  $('#invPackages').innerHTML = specials.join('') + `<div style="height:8px"></div>` + all + pkgRows;
  $$('[data-pkg]', $('#invPackages')).forEach((el) => el.addEventListener('click', () => {
    state.invFilter = { pkg: el.dataset.pkg || null, special: null };
    renderInventoryPackages();
    renderInventoryTable();
  }));
  $$('[data-special]', $('#invPackages')).forEach((el) => el.addEventListener('click', () => {
    state.invFilter = { pkg: null, special: el.dataset.special };
    renderInventoryPackages();
    renderInventoryTable();
  }));
}

function renderInventoryTable() {
  const d = state.inventory;
  const f = state.invFilter || { pkg: null, special: null };
  const q = ($('#invSearch').value || '').trim().toLowerCase();

  if (f.special === 'manifest') {
    $('#invCrumbs').innerHTML = `<span>Manifest</span>`;
    const entries = Object.entries(d.manifest || {});
    $('#invCount').textContent = fmtNum(entries.length) + ' girdi';
    $('#invTableWrap').innerHTML = entries.length
      ? `<dl class="kv inv-section">${entries.map(([k, v]) => `<dt>${esc(k)}</dt><dd>${esc(v)}</dd>`).join('')}</dl>`
      : `<div class="inv-section muted">Bu JAR'da META-INF/MANIFEST.MF yok veya boş.</div>`;
    return;
  }
  if (f.special === 'resources') {
    $('#invCrumbs').innerHTML = `<span>Kaynaklar</span>`;
    let res = d.resources.slice().sort((a, b) => b.size - a.size);
    if (q) res = res.filter((r) => r.path.toLowerCase().includes(q));
    $('#invCount').textContent = fmtNum(res.length) + ' dosya';
    $('#invTableWrap').innerHTML = `<table class="inv-table"><thead><tr><th>Yol</th><th class="num">Boyut</th></tr></thead><tbody>${
      res.map((r) => `<tr><td class="nm mono">${esc(r.path)}</td><td class="num">${fmtSize(r.size)}</td></tr>`).join('')
    }</tbody></table>`;
    return;
  }
  if (f.special === 'duplicates') {
    $('#invCrumbs').innerHTML = `<span>Çakışan sınıflar</span>`;
    $('#invCount').textContent = fmtNum(d.duplicateClasses.length);
    $('#invTableWrap').innerHTML = `<div class="inv-section"><p class="muted" style="margin:0 0 10px">Aynı sınıf adı birden fazla arşivde bulundu — bu bir "shaded/gömülü bağımlılık çakışması" riskidir; hangisinin çalışma zamanında kazanacağı class-loader sırasına bağlıdır, JarGlass bunu belirlemez.</p><ul>${
      d.duplicateClasses.map((x) => `<li class="mono">${esc(x)}</li>`).join('')
    }</ul></div>`;
    return;
  }
  if (f.special === 'unresolved') {
    $('#invCrumbs').innerHTML = `<span>Çözülemeyen üst tipler</span>`;
    $('#invCount').textContent = fmtNum(d.unresolvedSupertypes.length);
    $('#invTableWrap').innerHTML = `<div class="inv-section"><p class="muted" style="margin:0 0 10px">Bu sınıfların üst sınıfı/arayüzü ne bu JAR'da ne de bilinen bir JDK/kütüphane paketinde bulundu — eksik bir bağımlılık olabilir. Bu kontrol yalnızca doğrudan üst sınıf/arayüz referanslarına bakar; metot gövdeleri içindeki referansları taramaz (bu nedenle kapsamı sınırlıdır).</p><ul>${
      d.unresolvedSupertypes.map((x) => `<li class="mono">${esc(x)}</li>`).join('')
    }</ul></div>`;
    return;
  }

  let classes = d.classes;
  if (f.pkg) classes = classes.filter((c) => (f.pkg === '(default paket)' ? !c.pkg : c.pkg === f.pkg));
  if (q) classes = classes.filter((c) => c.name.toLowerCase().includes(q));
  classes = classes.slice().sort((a, b) => a.name.localeCompare(b.name));
  $('#invCrumbs').innerHTML = f.pkg ? `<span>${esc(f.pkg)}</span>` : `<span class="muted">Tüm sınıflar</span>`;
  $('#invCount').textContent = fmtNum(classes.length) + ' sınıf';
  const MAX = 2000;
  const shown = classes.slice(0, MAX);
  $('#invTableWrap').innerHTML = `<table class="inv-table"><thead><tr>
      <th>Sınıf</th><th>Erişim</th><th>Üst sınıf</th><th class="num">Metot</th><th class="num">Alan</th><th class="num">Boyut</th>
    </tr></thead><tbody>${shown.map((c) => `<tr class="inv-row" data-cls="${esc(c.name)}" title="Bytecode için tıkla">
      <td class="nm mono">${esc(c.simpleName)}${c.fromArchive ? ` <span class="muted">(${esc(basename(c.fromArchive))})</span>` : ''}</td>
      <td class="muted">${esc(c.access)}</td>
      <td class="muted mono">${c.superName ? esc(c.superName.replace(/\//g, '.')) : ''}</td>
      <td class="num">${c.methods}</td><td class="num">${c.fields}</td><td class="num">${fmtSize(c.size)}</td>
    </tr>`).join('')}</tbody></table>${classes.length > MAX ? `<div class="inv-section muted">+ ${fmtNum(classes.length - MAX)} sınıf daha — arama veya paket seçimiyle daraltın</div>` : ''}`;
}
