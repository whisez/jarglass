// 3D arka plan: bloklardan bir vadinin üstünde duran, cam katmanlı bir küp ("jar"). Açıldıkça içindeki küçük küpler
// (sınıflar) dışarı çıkar, vadideki bloklar da ilerleme kadar yanar.
// app.js -> window.jgScene durumunu okur. Pencere arkadayken, kod okunurken ya da kapalıyken hiçbir kare çizilmez.
import * as THREE from './vendor/three.module.min.js';

const host = document.getElementById('sceneHost');
const root = document.documentElement;
const S = window.jgScene;
const reduced = matchMedia('(prefers-reduced-motion: reduce)');
const light = matchMedia('(prefers-color-scheme: light)');

const LAYERS = 6;
const CLASSES = 18;
const LAYER_H = 0.27;
const GAP = 0.07;
const FRAME = 1000 / 60;
const COLS = 40;           // vadi: genişlik x derinlik
const ROWS = 30;
const CELL = 0.86;
// kalite basamakları: ekran kartı yetişemezse sırayla aşağı inilir
const LEVELS = [
  { px: 0.7, glass: false }, { px: 1, glass: false }, { px: 1, glass: true }, { px: 1.5, glass: true },
];

let R = null;            // kurulu sahne; null = kapalı
let raf = 0;
const stats = window.jgSceneStats = { frames: 0, fps: 0, level: -1, running: false, drawMs: 0 };

const clamp01 = (v) => Math.min(1, Math.max(0, v));
const smooth = (v) => { const t = clamp01(v); return t * t * (3 - 2 * t); };
const still = () => reduced.matches || root.dataset.anim === 'off';

// ---------------------------------------------------------------- kurulum

function roundedBox(w, h, d, r, s) {
  const seg = 2 * s + 1;
  const g = new THREE.BoxGeometry(1, 1, 1, seg, seg, seg);
  const p = g.attributes.position;
  const nrm = g.attributes.normal;
  const v = new THREE.Vector3();
  const half = 0.5 / seg;
  for (let i = 0; i < p.count; i++) {
    v.fromBufferAttribute(p, i);
    const sx = Math.sign(v.x), sy = Math.sign(v.y), sz = Math.sign(v.z);
    v.set(v.x - sx * half, v.y - sy * half, v.z - sz * half).normalize();
    nrm.setXYZ(i, v.x, v.y, v.z);
    p.setXYZ(i, sx * (w / 2 - r) + v.x * r, sy * (h / 2 - r) + v.y * r, sz * (d / 2 - r) + v.z * r);
  }
  return g;
}

function accent(l, s = 1) {
  const n = (k, d) => parseFloat(root.style.getPropertyValue(k)) || d;
  return new THREE.Color().setHSL(n('--ah', 199) / 360, clamp01(n('--as', 88) / 100 * s), l);
}

/** Camın yansıtacağı yumuşak stüdyo ışıkları. Dosya yüklemek yerine küçük bir sahneden üretilir. */
function makeEnv(renderer) {
  const env = new THREE.Scene();
  const geo = new THREE.PlaneGeometry(1, 1);
  const mats = [];
  env.background = new THREE.Color(light.matches ? 0xb9c4d4 : 0x0d131e);
  const panel = (x, y, z, w, h, power, color = 0xffffff) => {
    const m = new THREE.MeshBasicMaterial({ color: new THREE.Color(color).multiplyScalar(power), side: THREE.DoubleSide });
    const mesh = new THREE.Mesh(geo, m);
    mesh.position.set(x, y, z);
    mesh.scale.set(w, h, 1);
    mesh.lookAt(0, 0, 0);
    mats.push(m);
    env.add(mesh);
  };
  panel(0, 7, 2, 7, 4, 5);
  panel(-7, 2, 3, 2.2, 7, 3.4);
  panel(7, 1, -2, 2, 6, 2.4, accent(0.6));
  panel(2, -6, 3, 6, 2, 0.9, accent(0.5));
  const pm = new THREE.PMREMGenerator(renderer);
  const rt = pm.fromScene(env, 0.03);
  pm.dispose();
  geo.dispose();
  mats.forEach((m) => m.dispose());
  return rt;
}

/** Ucuz cam: arkayı kırmaz ama kenara doğru yoğunlaşır. */
function plainGlass(opacity) {
  const m = new THREE.MeshStandardMaterial({ transparent: true, opacity, roughness: 0.12, metalness: 0.05, depthWrite: false });
  rim(m, 'diffuseColor.a = mix(diffuseColor.a, 0.9, pow(1.0 - abs(dot(normal, normalize(vViewPosition))), 3.0));');
  return m;
}

/** Son renk hesabından hemen önce kenar ışığı satırı ekler. */
function rim(material, line) {
  material.onBeforeCompile = (sh) => { sh.fragmentShader = sh.fragmentShader.replace('#include <opaque_fragment>', line + '\n#include <opaque_fragment>'); };
  material.customProgramCacheKey = () => line;
}

/** Uzaktaki nesne düz bir renge değil, arkasındaki gerçek zemine karışır; ufuk çizgisi böylece kaybolur. */
function sink(sh, u) {
  sh.uniforms.uBack = u.uBack;
  sh.uniforms.uSize = u.uSize;
  sh.fragmentShader = sh.fragmentShader
    .replace('#include <common>', '#include <common>\nuniform sampler2D uBack;\nuniform vec2 uSize;')
    .replace('#include <fog_fragment>', `
      float far = smoothstep(fogNear, fogFar, vFogDepth);
      gl_FragColor.rgb = mix(gl_FragColor.rgb, linearToOutputTexel(vec4(texture2D(uBack, gl_FragCoord.xy / uSize).rgb, 1.0)).rgb, far);`);
}

/** Vadi: ortası alçak, yanlara ve uzağa doğru yükselen bloklar. Dalga ve ışık ekran kartında hesaplanır. */
function makeValley(u) {
  const geo = roundedBox(CELL * 0.93, 7, CELL * 0.93, 0.075, 2);
  geo.translate(0, -3.5, 0);
  const seed = new Float32Array(COLS * ROWS);
  const mat = new THREE.MeshStandardMaterial({ roughness: 0.3, metalness: 0.3, dithering: true });
  mat.onBeforeCompile = (sh) => {
    Object.assign(sh.uniforms, u);
    sink(sh, u);
    sh.vertexShader = sh.vertexShader
      .replace('#include <common>', `#include <common>
        attribute float seed;
        uniform float uTime, uBeat;
        uniform vec2 uHand;
        varying float vDeep, vSeed, vNear;`)
      .replace('#include <begin_vertex>', `#include <begin_vertex>
        vec2 cell = instanceMatrix[3].xz;
        float wave = sin(cell.x * 0.42 + uTime * 0.55) * 0.17 + sin(cell.y * 0.36 - uTime * 0.42 + cell.x * 0.18) * 0.2;
        vNear = exp(-dot(cell - uHand, cell - uHand) * 0.16);
        vDeep = -transformed.y;
        vSeed = seed;
        transformed.y += wave + vNear * 0.42 + uBeat * 0.14 * sin(seed * 40.0);`);
    sh.fragmentShader = sh.fragmentShader
      .replace('#include <common>', `#include <common>
        uniform float uTime, uLit, uDay;
        uniform vec3 uGlow;
        varying float vDeep, vSeed, vNear;`)
      .replace('#include <color_fragment>', `#include <color_fragment>
        float lit = smoothstep(uLit, uLit - 0.03, vSeed) * (0.72 + 0.28 * sin(uTime * 0.9 + vSeed * 90.0));
        diffuseColor.rgb *= 1.0 - 0.85 * lit;            // yanan blok kendi rengini verir, beyaza kaçmaz
        // blokların arasına inen ışık azalır
        diffuseColor.rgb *= mix(mix(0.12, 0.5, uDay), 1.0, exp(-max(vDeep - 0.05, 0.0) * 1.5));`)
      .replace('#include <emissivemap_fragment>', `#include <emissivemap_fragment>
        float top = exp(-max(vDeep, 0.0) * 1.7);
        totalEmissiveRadiance += uGlow * (lit * (top + 0.05) + vNear * top * 0.1);`);
  };
  const mesh = new THREE.InstancedMesh(geo, mat, COLS * ROWS);
  const m = new THREE.Matrix4();
  const rnd = (i) => { const x = Math.sin(i * 127.1 + 11.7) * 43758.5453; return x - Math.floor(x); };
  for (let i = 0; i < COLS * ROWS; i++) {
    const x = ((i % COLS) - (COLS - 1) / 2) * CELL;
    const z = 2.4 - Math.floor(i / COLS) * CELL;
    const side = Math.max(0, Math.abs(x) - 2.6);
    seed[i] = rnd(i);
    m.makeTranslation(x, 0.17 * side ** 1.42 + (rnd(i + 5000) - 0.5) * (0.35 + side * 0.13), z);
    mesh.setMatrixAt(i, m);
  }
  geo.setAttribute('seed', new THREE.InstancedBufferAttribute(seed, 1));
  mesh.frustumCulled = false;
  mesh.position.y = -3.35;
  mesh.rotation.x = 0.1;                             // uzağa doğru yükselir: blokların üstü görünür
  return { mesh, geo, mat };
}

function build() {
  const canvas = document.createElement('canvas');
  // yazılımla çizilen WebGL işlemciyi yorar; o durumda sabit arka plan daha iyi
  const gl = canvas.getContext('webgl2', { antialias: true, alpha: false, powerPreference: 'low-power', failIfMajorPerformanceCaveat: true });
  if (!gl) { S.failed = true; return null; }
  const renderer = new THREE.WebGLRenderer({ canvas, context: gl, antialias: true });
  renderer.toneMapping = THREE.ACESFilmicToneMapping;
  host.appendChild(canvas);

  const scene = new THREE.Scene();
  const camera = new THREE.PerspectiveCamera(30, 1, 0.1, 60);
  camera.position.z = 12;
  const jar = new THREE.Group();
  scene.add(jar);

  const slabGeo = roundedBox(2, LAYER_H, 2, 0.07, 4);
  const cubeGeo = roundedBox(1, 1, 1, 0.14, 3);
  const refract = new THREE.MeshPhysicalMaterial({ transmission: 1, roughness: 0.1, thickness: 0.4, ior: 1.5, attenuationDistance: 2.6, side: THREE.DoubleSide, envMapIntensity: 1.7,
    clearcoat: 1, clearcoatRoughness: 0.05, iridescence: 0.35, iridescenceIOR: 1.3 });
  rim(refract, 'outgoingLight += emissive * pow(1.0 - abs(dot(normal, normalize(vViewPosition))), 2.2);');
  // kenar çizgileri opak çizilir, bu yüzden öndeki camların içinden kırılarak görünür
  const edgeGeo = new THREE.EdgesGeometry(new THREE.BoxGeometry(1.95, LAYER_H * 0.8, 1.95));
  const edge = new THREE.LineBasicMaterial();
  const plain = plainGlass(0.24);
  const far = new THREE.MeshStandardMaterial({ roughness: 0.16, metalness: 0.35, dithering: true });
  const inner = new THREE.MeshStandardMaterial({ roughness: 0.22, metalness: 0.1 });

  const slabs = Array.from({ length: LAYERS }, () => { const m = new THREE.Mesh(slabGeo, plain); m.add(new THREE.LineSegments(edgeGeo, edge)); jar.add(m); return m; });
  const cubes = new THREE.InstancedMesh(cubeGeo, inner, CLASSES);
  cubes.frustumCulled = false;
  jar.add(cubes);
  // altın açı ile eşit dağılmış, her çalıştırmada aynı yörüngeler
  const orbits = Array.from({ length: CLASSES }, (_, i) => ({
    a: i * 2.39996, layer: i % (LAYERS - 1), r: 1.5 + ((i * 7) % 11) / 11 * 1.15, size: 0.12 + ((i * 5) % 7) / 7 * 0.12, sp: 0.05 + ((i * 3) % 5) / 5 * 0.05,
  }));

  const u = { uBack: { value: null }, uSize: { value: new THREE.Vector2(1, 1) }, uTime: { value: 0 }, uBeat: { value: 0 }, uHand: { value: new THREE.Vector2(0, -4) },
    uLit: { value: 0 }, uDay: { value: 0 }, uGlow: { value: new THREE.Color() } };
  const valley = makeValley(u);
  scene.add(valley.mesh);
  far.onBeforeCompile = (sh) => sink(sh, u);

  // vadinin üstünde, farklı uzaklıklarda süzülen bloklar: derinlik
  const back = [[-4.3, 2.1, -3, 0.62], [5.1, 1.5, -4.5, 0.8], [-7.4, 3.3, -9, 1.25], [7.6, 3.9, -10, 1.5], [2.6, 4.5, -13, 1.1], [-3.2, 4.4, -15, 1.3], [10.5, 1.9, -14, 1.7]].map(([x, y, z, s], i) => {
    const m = new THREE.Mesh(cubeGeo, far);
    m.position.set(x, y, z);
    m.userData.y = y;
    m.scale.setScalar(s);
    m.rotation.set(0.5 + i, 0.7 * i, 0.2);
    scene.add(m);
    return m;
  });

  const key = new THREE.DirectionalLight(0xffffff, 1.6);
  key.position.set(-3, 6, 5);
  const glow = new THREE.PointLight(0xffffff, 10, 9);
  scene.add(key, glow, new THREE.HemisphereLight(0xffffff, 0x223044, 0.5));

  canvas.addEventListener('webglcontextlost', (e) => {
    if (R?.canvas !== canvas) return;               // teardown() bağlamı bilerek bırakır
    e.preventDefault();
    S.failed = true;
    teardown();
  });

  return {
    canvas, renderer, scene, camera, jar, slabs, cubes, orbits, back, key, glow, u, valley,
    mats: { refract, plain, far, inner, edge, valley: valley.mat }, geos: [slabGeo, cubeGeo, edgeGeo, valley.geo], env: null, bg: null,
    level: -1, top: 0, slow: 0, sampleT: 0, sampleN: 0, due: 0, last: 0,
    // yumuşatılmış değerler
    v: { open: 0, dim: 0, err: 0, x: 0, y: 0, s: 1, px: 0, py: 0, spin: 0.5, t: 0, lit: 0, placed: false }, layerOpen: new Array(LAYERS).fill(0),
    accentKey: '',
  };
}

function teardown() {
  stop();
  if (!R) return;
  const r = R;
  R = null;
  r.canvas.remove();
  r.geos.forEach((g) => g.dispose());
  Object.values(r.mats).forEach((m) => m.dispose());
  r.cubes.dispose();
  r.valley.mesh.dispose();
  r.env?.dispose();
  r.bg?.dispose();
  r.renderer.dispose();
  r.renderer.forceContextLoss();
  root.dataset.scene = 'off';
  stats.level = -1;
}

// ---------------------------------------------------------------- renk / boyut / kalite

function paint() {
  const day = R.day = light.matches;
  const bg = new THREE.Color(getComputedStyle(root).getPropertyValue('--bg').trim());
  R.env?.dispose();
  R.env = makeEnv(R.renderer);
  R.scene.environment = R.env.texture;
  R.scene.fog = new THREE.Fog(bg, 11, 33);
  R.renderer.toneMappingExposure = day ? 1.05 : 1;

  // gökyüzü: CSS arka planıyla aynı renk + ufukta, vadinin bittiği yerde yayılan ışık
  const c = document.createElement('canvas');
  c.width = c.height = 512;
  const g = c.getContext('2d');
  g.fillStyle = '#' + bg.getHexString();
  g.fillRect(0, 0, 512, 512);
  const pool = (x, y, rx, ry, l, alpha) => {
    const rgb = accent(l).getStyle().replace('rgb(', '').replace(')', '');
    const rg = g.createRadialGradient(0, 0, 0, 0, 0, 1);
    rg.addColorStop(0, `rgba(${rgb},${alpha})`);
    rg.addColorStop(0.45, `rgba(${rgb},${alpha * 0.36})`);
    rg.addColorStop(1, `rgba(${rgb},0)`);
    g.setTransform(rx, 0, 0, ry, x, y);
    g.fillStyle = rg;
    g.fillRect(-1, -1, 2, 2);
    g.setTransform(1, 0, 0, 1, 0, 0);
  };
  pool(300, 232, 400, 210, day ? 0.64 : 0.4, day ? 0.55 : 0.42);
  pool(300, 238, 230, 90, day ? 0.8 : 0.58, day ? 0.5 : 0.34);
  // 8 bitlik geçişte bant oluşmasın
  const im = g.getImageData(0, 0, 512, 512);
  for (let i = 0; i < im.data.length; i += 4) { const n = Math.random() * 3 - 1.5; im.data[i] += n; im.data[i + 1] += n; im.data[i + 2] += n; }
  g.putImageData(im, 0, 0);
  R.bg?.dispose();
  R.bg = new THREE.CanvasTexture(c);
  R.bg.colorSpace = THREE.SRGBColorSpace;
  R.scene.background = R.bg;
  R.u.uBack.value = R.bg;
  R.u.uDay.value = day ? 1 : 0;
  R.mats.valley.color.copy(day ? accent(0.8, 0.8) : accent(0.1, 0.75));
  R.mats.valley.envMapIntensity = day ? 0.8 : 0.34;

  R.mats.refract.color.copy(day ? accent(0.88, 0.8) : new THREE.Color(0xffffff));
  R.mats.refract.side = day ? THREE.FrontSide : THREE.DoubleSide;
  R.mats.refract.needsUpdate = true;
  R.mats.refract.iridescence = day ? 0.05 : 0.35;
  R.mats.plain.color.copy(accent(day ? 0.55 : 0.72, 0.6));
  R.mats.far.color.copy(day ? accent(0.76, 0.85) : accent(0.2, 0.8));
  R.mats.far.envMapIntensity = day ? 0.9 : 0.6;
  R.key.intensity = day ? 2.2 : 1.6;
  R.accentKey = accentKey();
}
const accentKey = () => ['--ah', '--as', '--al'].map((k) => Math.round(parseFloat(root.style.getPropertyValue(k)) / 4)).join();

function setLevel(n) {
  R.level = stats.level = n;
  R.sampleN = R.slow = 0;
  const glass = LEVELS[n].glass;
  R.slabs.forEach((m) => { m.material = glass ? R.mats.refract : R.mats.plain; });
  root.dataset.scene = glass ? 'high' : 'low';
  resize();
}

function resize() {
  if (!R) return;
  R.renderer.setPixelRatio(Math.min(devicePixelRatio, LEVELS[R.level].px));
  R.renderer.setSize(innerWidth, innerHeight, false);
  R.camera.aspect = innerWidth / innerHeight;
  R.camera.updateProjectionMatrix();
  R.renderer.getDrawingBufferSize(R.u.uSize.value);
}

// ---------------------------------------------------------------- kare

/** Küpün duracağı yer: ekranda panelsiz bir sahne alanı varsa orası, yoksa sağ alt köşe. */
let spot = null;
let spotAt = 0;
function placement() {
  const now = performance.now();
  if (now - spotAt < 200 && spot) return spot;      // yerleşim ölçümünü her karede yaptırma
  spotAt = now;
  return (spot = measure());
}
function measure() {
  const h = 2 * Math.tan((R.camera.fov * Math.PI) / 360) * R.camera.position.z;
  const w = h * R.camera.aspect;
  const world = (px, py) => [(px / innerWidth - 0.5) * w, (0.5 - py / innerHeight) * h];
  for (const el of document.querySelectorAll('[data-scene-anchor]')) {
    const b = el.getBoundingClientRect();
    if (b.height < 90 || b.width < 160) continue;
    const [x, y] = world(b.left + b.width / 2, b.top + b.height / 2);
    return { x, y, s: Math.min(1.15, (b.height / innerHeight) * h / 3.3), dim: 1 };
  }
  return { x: w * 0.27, y: -h * 0.08, s: 1, dim: 0.5 };
}

const tmp = { m: new THREE.Matrix4(), q: new THREE.Quaternion(), e: new THREE.Euler(), p: new THREE.Vector3(), s: new THREE.Vector3(), c: new THREE.Color() };

function draw(dt) {
  const { v } = R;
  const instant = still();
  const ease = (from, to, k) => (instant || !v.placed ? to : from + (to - from) * (1 - Math.exp(-dt * k)));
  const at = instant ? measure() : placement();
  const run = S.mode === 'run';
  const motion = instant ? 0 : dt * (parseFloat(root.style.getPropertyValue('--anim')) > 0 ? 1 : 0);

  v.t += motion;
  v.spin += motion * (run ? 0.16 : 0.07);
  v.x = ease(v.x, at.x, 3);
  v.y = ease(v.y, at.y, 3);
  v.s = ease(v.s, at.s, 3);
  v.dim = ease(v.dim, at.dim, 6);
  v.err = ease(v.err, S.mode === 'error' ? 1 : 0, 3);
  v.px = ease(v.px, instant ? 0 : pointer.x, 2.5);
  v.py = ease(v.py, instant ? 0 : pointer.y, 2.5);
  const beat = window.jgBeat || 0;

  // katmanlar yukarıdan başlayarak ilerleme kadar ayrılır; bitince hepsi sakince kapanır
  let sum = 0;
  for (let i = 0; i < LAYERS; i++) {
    const target = run ? 0.12 + 0.88 * smooth(S.progress * LAYERS - (LAYERS - 1 - i)) : S.mode === 'drag' ? 0.3 : 0.05;
    R.layerOpen[i] = ease(R.layerOpen[i], target, S.mode === 'done' ? 2.2 : 3.5);
    sum += R.layerOpen[i];
  }
  v.open = sum / LAYERS;
  const step = R.layerOpen.map((o) => LAYER_H + GAP + o * 0.36);
  const total = step.reduce((a, b) => a + b, 0);
  let y = -total / 2;
  const ys = [];
  R.slabs.forEach((m, i) => {
    y += step[i] / 2;
    m.position.y = ys[i] = y;
    m.rotation.y = (i - (LAYERS - 1) / 2) * R.layerOpen[i] * 0.13;
    y += step[i] / 2;
  });

  const out = smooth((v.open - 0.06) / 0.8);
  R.orbits.forEach((o, i) => {
    const a = o.a + v.t * o.sp;
    const rad = 0.62 * (0.4 + (i % 3) * 0.28) * (1 - out) + o.r * out;
    const cy = (ys[o.layer] + ys[o.layer + 1]) / 2;
    tmp.p.set(Math.cos(a) * rad, cy * (1 + out * 0.25), Math.sin(a) * rad);
    tmp.e.set(v.t * o.sp * 2 + i, a, 0);
    tmp.s.setScalar(o.size * (0.75 + out * 0.45));
    R.cubes.setMatrixAt(i, tmp.m.compose(tmp.p, tmp.q.setFromEuler(tmp.e), tmp.s));
  });
  R.cubes.instanceMatrix.needsUpdate = true;

  R.jar.position.set(v.x, v.y, 0);
  R.jar.scale.setScalar(v.s * (1 - v.open * 0.22));
  R.jar.rotation.set(0.46 + v.py * 0.05, v.spin + v.px * 0.09, 0);
  R.camera.position.x = v.px * 0.18;
  R.camera.position.y = -v.py * 0.12;
  R.back.forEach((m, i) => { m.rotation.y = 0.7 * i + v.t * 0.05; m.rotation.x = 0.5 + i + v.t * 0.03; m.position.y = m.userData.y + Math.sin(v.t * 0.35 + i * 1.9) * 0.16; });

  tmp.c.set(light.matches ? 0xd9485f : 0xff7d8f);
  const base = accent(light.matches ? 0.48 : 0.6).lerp(tmp.c, v.err);
  R.mats.inner.color.copy(base);
  R.mats.inner.emissive.copy(base).multiplyScalar((light.matches ? 0.12 : 0.3) + beat * 0.25);
  R.mats.refract.attenuationColor.copy(accent(light.matches ? 0.7 : 0.74, 0.7)).lerp(tmp.c, v.err * 0.7);
  R.mats.edge.color.copy(base).multiplyScalar(light.matches ? 0.9 : 0.75);
  R.mats.refract.emissive.copy(base).multiplyScalar(light.matches ? 0.05 : 0.16);
  R.u.uTime.value = v.t;
  R.u.uBeat.value = beat;
  R.u.uGlow.value.copy(accent(light.matches ? 0.5 : 0.46, 1.1)).lerp(tmp.c, v.err).multiplyScalar(light.matches ? 0.75 : 1.1);
  // boştayken birkaç blok yanar; iş sürerken yananların payı ilerlemeyi gösterir
  v.lit = ease(v.lit, run ? 0.03 + S.progress * 0.5 : S.mode === 'done' ? 0.3 : S.mode === 'error' ? 0.16 : 0.055, 1.6);
  R.u.uLit.value = v.lit;
  R.u.uHand.value.set(v.px * 6.5, -4.5 + v.py * 4);
  R.glow.color.copy(base);
  R.glow.position.set(v.x, v.y + 0.3, 1.6);

  v.placed = true;
  R.canvas.style.opacity = v.dim.toFixed(3);
  const t0 = performance.now();
  R.renderer.render(R.scene, R.camera);
  stats.drawMs = stats.drawMs * 0.95 + (performance.now() - t0) * 0.05;
  stats.frames++;
}

function loop(now) {
  // draw() her karede .matches okuduğu için Chromium 'change' olayını atlayabiliyor; burada da denetlenir
  if (still()) { sync(true); return; }
  raf = requestAnimationFrame(loop);
  if (R.day !== light.matches) paint();
  if (now < R.due - 1) return;                       // 144 Hz ekranda da en fazla 60 kare
  R.due = Math.max(R.due + FRAME, now);
  const dt = R.last ? (now - R.last) / 1000 : FRAME / 1000;
  R.last = now;
  if (accentKey() !== R.accentKey && now - (R.painted || 0) > 1500) { R.painted = now; paint(); }
  draw(Math.min(dt, 0.1));

  // 1 saniyelik ortalama; art arda iki kötü ölçümde bir basamak in
  if (dt > 0.5) { R.sampleN = 0; return; }
  if (!R.sampleN++) { R.sampleT = now; return; }
  if (now - R.sampleT >= 1000) {
    stats.fps = Math.round((R.sampleN - 1) * 1000 / (now - R.sampleT));
    R.sampleN = 0;
    R.slow = stats.fps < 48 ? R.slow + 1 : 0;
    if (R.slow >= 2 && R.level > 0) setLevel(R.level - 1);
  }
}

function start() {
  if (raf) return;
  R.last = R.sampleN = R.slow = 0;
  R.due = 0;
  stats.running = true;
  raf = requestAnimationFrame(loop);
}
function stop() {
  cancelAnimationFrame(raf);
  raf = 0;
  stats.running = false;
}

// ---------------------------------------------------------------- durum

function sync(redraw = false) {
  if (S.quality === 'off' || S.failed) {
    if (R) teardown();
    root.dataset.scene = 'off';
    return;
  }
  const top = S.quality === 'low' ? 1 : LEVELS.length - 1;
  if (!R) {
    R = build();
    if (!R) { root.dataset.scene = 'off'; return; }
    R.top = -1;
    paint();
  }
  if (R.top !== top) { R.top = top; setLevel(top); }
  // kod okunurken sahne tamamen kapanır
  if (S.coding) { stop(); R.canvas.style.opacity = '0'; return; }
  if (document.hidden) { stop(); return; }
  if (document.hasFocus() && !still()) { start(); return; }
  // tek kare: hareketsiz modda durum değişince, arka plandayken yalnız tuval boşsa
  stop();
  if (redraw || document.hasFocus() || !R.v.placed) draw(0);
}

const pointer = { x: 0, y: 0 };
addEventListener('pointermove', (e) => { pointer.x = (e.clientX / innerWidth) * 2 - 1; pointer.y = (e.clientY / innerHeight) * 2 - 1; }, { passive: true });
addEventListener('jg:scene', () => {
  // çalışırken saniyede onlarca ilerleme olayı gelir; döngü zaten okuyor
  if (raf && S.mode === 'run' && !S.coding && S.quality !== 'off' && R.quality === S.quality) return;
  if (R) R.quality = S.quality;
  sync();
});
addEventListener('blur', stop);
addEventListener('focus', () => sync());
document.addEventListener('visibilitychange', () => sync());
addEventListener('resize', () => { if (R) { resize(); if (!raf) sync(true); } });
light.addEventListener('change', () => { if (R) { paint(); if (!raf) sync(true); } });
reduced.addEventListener('change', () => sync(true));
sync();
