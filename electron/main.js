'use strict';
const { app, BrowserWindow, ipcMain, dialog, shell, nativeTheme, session, desktopCapturer, screen } = require('electron');
const { spawn, execFile, spawnSync } = require('node:child_process');
const { Worker } = require('node:worker_threads');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');

app.setAppUserModelId('app.jarglass.decompiler');

const isPackaged = app.isPackaged;
const root = isPackaged ? process.resourcesPath : path.join(__dirname, '..');
const jreRoot = path.join(root, isPackaged ? 'jre' : path.join('build', 'jre'));
const enginePaths = {
  jar: isPackaged ? path.join(root, 'engine', 'engine.jar') : path.join(root, 'engine', 'build', 'engine.jar'),
  bundledJava: path.join(jreRoot, 'bin', process.platform === 'win32' ? 'java.exe' : 'java'),
  // Dynamic AppCDS archive (see scripts/build-jre.mjs), shipped inside the bundled JRE folder. Only ever
  // used together with the exact bundledJava binary it was built against — never with a system JAVA_HOME,
  // which could be any vendor/version and isn't guaranteed compatible.
  cdsArchive: path.join(jreRoot, 'engine.jsa'),
};
const userData = app.getPath('userData');
const cacheDir = path.join(userData, 'cache');
const settingsFile = path.join(userData, 'settings.json');
const historyFile = path.join(userData, 'history.json');

let win;
const jobs = new Map(); // jobId -> child process
const places = new Map(); // jobId -> {path, tmp}: motorun bu iş için açtığı klasörler
const cancelled = new Set();
const allowedRoots = new Set(); // directories the renderer may browse (decompile outputs)
const revealable = new Set(); // bu uygulamanın ürettiği tekil dosyalar (zip, korunmuş jar)

// ---------------------------------------------------------------- java

function findJava() {
  if (fs.existsSync(enginePaths.bundledJava)) return enginePaths.bundledJava;
  const exe = process.platform === 'win32' ? 'java.exe' : 'java';
  if (process.env.JAVA_HOME) {
    const p = path.join(process.env.JAVA_HOME, 'bin', exe);
    if (fs.existsSync(p)) return p;
  }
  return 'java';
}

function heapArg(cmd) {
  const totalGb = os.totalmem() / 1024 ** 3;
  const freeGb = os.freemem() / 1024 ** 3;
  if (cmd === 'analyze' || cmd === 'versions' || cmd === 'inventory' || cmd === 'bytecode') {
    const gb = Math.max(1, Math.min(3, Math.floor(Math.max(freeGb * 0.75, 2))));
    return `-Xmx${gb}g`;
  }
  // Never ask Windows for more commit space than available free RAM + 2 GB headroom
  const byTotal = Math.floor(totalGb * 0.5);
  const byFree = Math.max(2, Math.floor(freeGb + 2));
  const gb = Math.max(2, Math.min(8, byTotal, byFree));
  return `-Xmx${gb}g`;
}

// Commands that run a quick, one-shot inspection and exit in well under a second of CPU work:
// for these the JVM never runs long enough to benefit from C2's extra optimization passes, so
// capping tiered compilation at C1 removes pure warm-up overhead without changing any output
// (same bytecode semantics, just compiled less aggressively) and shortens process startup.
const SHORT_LIVED_COMMANDS = new Set(['analyze', 'inventory', 'bytecode', 'versions', 'mapping', 'scan', 'source-bytecode', 'source-engine', 'usages', 'diff', 'diff-class']);

function engineArgs(extra, heapOverride, javaBin) {
  const heap = heapOverride || heapArg(extra[0]);
  const flags = [
    heap,
    '-Xms128m',
    // Explicit (matches the JVM default already, but pins it so a future JDK/config change can't
    // silently disable CDS for us): reuses the JDK's prelinked class-data archive to skip class
    // parsing/verification work on every cold start.
    '-Xshare:auto',
    '-XX:+UseG1GC',
    '-XX:MaxHeapFreeRatio=30',
    '-XX:MinHeapFreeRatio=15',
    '-XX:SoftRefLRUPolicyMSPerMB=0',
    '-XX:+ExitOnOutOfMemoryError',
    '-Dfile.encoding=UTF-8',
    '-Dstdout.encoding=UTF-8',
  ];
  // AppCDS: only when we are actually about to launch the exact bundled JRE the archive was built
  // against (never with a system JAVA_HOME fallback) and the file is really there. Measured effect on
  // that bundled JRE: ~220ms → ~170ms cold start (-XX:ArchiveClassesAtExit / -XX:SharedArchiveFile,
  // see scripts/build-jre.mjs). A missing or mismatched archive is not fatal either way — the JVM logs
  // one warning line to stderr and falls back to ordinary classloading — but we only ever pass the flag
  // when both conditions hold, so that path should not normally be hit.
  if (javaBin === enginePaths.bundledJava && fs.existsSync(enginePaths.cdsArchive)) {
    flags.push(`-XX:SharedArchiveFile=${enginePaths.cdsArchive}`);
  }
  if (SHORT_LIVED_COMMANDS.has(extra[0])) {
    // Stop at the C1 (client) compiler tier: these commands finish before C2's background
    // compilation would ever pay for itself, so skipping it only removes wasted compiler threads
    // and CPU contention during the JVM's brief lifetime — the interpreted/C1 bytecode behaves
    // identically, it is just not further optimized.
    flags.push('-XX:TieredStopAtLevel=1');
  }
  flags.push('-jar', enginePaths.jar, ...extra);
  return flags;
}

/** Runs the engine and streams every JSON line to onEvent. Resolves with the exit code. */
function runEngine(args, onEvent, jobId, heapOverride) {
  const usedHeap = heapOverride || heapArg(args[0]);
  return new Promise((resolve) => {
    let child;
    try {
      const javaBin = findJava();
      child = spawn(javaBin, engineArgs(args, usedHeap, javaBin), { windowsHide: true, cwd: os.tmpdir() });
    } catch (e) {
      onEvent({ type: 'error', msg: 'Java başlatılamadı: ' + e.message });
      resolve(1);
      return;
    }
    if (jobId) jobs.set(jobId, child);
    let buf = '';
    let errTail = '';
    let gotOutput = false;
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (chunk) => {
      if (!chunk.includes('\n')) { buf += chunk; return; } // tek satırlık dev JSON her parçada baştan taranmasın
      buf += chunk;
      let nl;
      while ((nl = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, nl).trim();
        buf = buf.slice(nl + 1);
        if (!line) continue;
        try { gotOutput = true; onEvent(JSON.parse(line)); } catch { /* not ours */ }
      }
    });
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', (c) => { errTail = (errTail + c).slice(-4000); });
    child.on('error', (e) => {
      onEvent({ type: 'error', msg: e.code === 'ENOENT' ? 'Java bulunamadı. Lütfen Java 17+ kurun.' : e.message });
    });
    child.on('close', (code) => {
      if (jobId) jobs.delete(jobId);
      const reserveFail = /could not reserve enough space|insufficient memory|outofmemoryerror/i.test(errTail);
      // If JVM couldn't reserve the requested heap (before doing work), auto-retry once with 2g
      if (!heapOverride && !gotOutput && (code === 3 || reserveFail) && usedHeap !== '-Xmx2g') {
        resolve(runEngine(args, onEvent, jobId, '-Xmx2g'));
        return;
      }
      if (code === 3) onEvent({ type: 'error', msg: `Bellek yetmedi (${usedHeap.slice(4)}). Daha az program açıkken tekrar dene ya da "İç içe JAR'lar"ı kapat.` });
      if (code !== 0 && code !== null) onEvent({ type: 'exit', code, stderr: errTail });
      resolve(code);
    });
  });
}

/** Yarım kalan işin izlerini siler. Yalnız motorun bu iş için açtığını bildirdiği ve "tamamlanmadı" işaretli klasöre dokunur. */
function cleanUp(jobId, removeOutput) {
  const p = places.get(jobId);
  places.delete(jobId);
  if (!p) return;
  const rm = (target) => { try { fs.rmSync(target, { recursive: true, force: true, maxRetries: 6, retryDelay: 120 }); } catch { /* kilitli dosya: işletim sistemi temizler */ } };
  if (typeof p.tmp === 'string' && path.basename(p.tmp).startsWith('jarglass-') && path.resolve(path.dirname(p.tmp)).toLowerCase() === path.resolve(os.tmpdir()).toLowerCase()) rm(p.tmp);
  if (removeOutput && typeof p.path === 'string' && readJson(path.join(p.path, '.jarglass'), {}).complete === false) {
    rm(p.path);
    rm(p.path + '.zip.part');
  }
}

function killTree(child) {
  if (!child || child.exitCode !== null) return;
  if (process.platform === 'win32') {
    execFile('taskkill', ['/pid', String(child.pid), '/T', '/F'], () => {});
  } else {
    child.kill('SIGKILL');
  }
}

// ---------------------------------------------------------------- persistence

function readJson(file, fallback) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
}
function writeJson(file, data) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(data, null, 2));
}

const defaultSettings = {
  mapping: 'auto',
  nested: true,
  repair: true,
  zip: true,
  kotlin: false,
  renameObfuscated: false,
  skipLibraries: false,
  deobfuscate: true,
  animSpeed: 1,     // UI animation duration multiplier (0 = off)
  scene3d: 'high',  // 3D arka plan: off | low | high
  theme: 'dark',    // dark | light | system
  outputMode: 'next', // next | custom
  outputDir: '',
  openBrowserOnDone: true,
};

// ---------------------------------------------------------------- window

const SETTING_CHOICES = { scene3d: ['off', 'low', 'high'], theme: ['dark', 'light', 'system'], outputMode: ['next', 'custom'] };

/** Yalnız bilinen anahtarları ve doğru tipteki değerleri kabul eder (eski sürümden kalan veya bozuk ayarlar elenir). */
function cleanSettings(raw) {
  const out = { ...defaultSettings };
  for (const k of Object.keys(defaultSettings)) {
    const v = raw?.[k];
    if (typeof v !== typeof defaultSettings[k]) continue;
    if (SETTING_CHOICES[k] && !SETTING_CHOICES[k].includes(v)) continue;
    out[k] = v;
  }
  return out;
}
const loadSettings = () => cleanSettings(readJson(settingsFile, {}));

const windowColors = () => (nativeTheme.shouldUseDarkColors ? { bg: '#0b0e14', symbol: '#d9dfea' } : { bg: '#e8ecf2', symbol: '#1d2636' });
function applyTheme(theme) {
  nativeTheme.themeSource = theme;
}
nativeTheme.on('updated', () => {
  if (!win || win.isDestroyed()) return;
  const c = windowColors();
  win.setBackgroundColor(c.bg);
  if (process.platform === 'win32') win.setTitleBarOverlay({ color: '#00000000', symbolColor: c.symbol, height: 44 });
});

function createWindow() {
  applyTheme(loadSettings().theme);
  const c = windowColors();
  // Küçük ekran + yüksek Windows ölçeğinde (ör. 1366x768 %150 = 911x512) pencere ekrana sığmalı.
  const area = screen.getPrimaryDisplay().workAreaSize;
  win = new BrowserWindow({
    width: Math.min(1320, area.width),
    height: Math.min(860, area.height),
    minWidth: Math.min(680, area.width),
    minHeight: Math.min(420, area.height),
    show: false,
    title: 'JarGlass',
    icon: path.join(__dirname, '..', 'build', 'icon.png'),
    backgroundColor: c.bg,
    titleBarStyle: 'hidden',
    titleBarOverlay: { color: '#00000000', symbolColor: c.symbol, height: 44 },
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: false,
    },
  });
  win.setMenu(null);
  win.loadFile(path.join(__dirname, '..', 'renderer', 'index.html'));
  win.once('ready-to-show', () => win.show());
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https:\/\//.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  win.webContents.on('will-navigate', (e) => e.preventDefault());

  if (process.env.JARGLASS_DEMO && !isPackaged) require('../scripts/demo.js')(win, app);
  if (process.env.JARGLASS_SHOT) {
    // dev helper: capture the window for visual checks
    win.webContents.once('did-finish-load', () => {
      setTimeout(async () => {
        const img = await win.webContents.capturePage();
        fs.writeFileSync(process.env.JARGLASS_SHOT, img.toPNG());
        if (process.env.JARGLASS_SHOT_EXIT) app.quit();
      }, Number(process.env.JARGLASS_SHOT_DELAY || 1500));
    });
  }
}

app.whenReady().then(() => {
  fs.mkdirSync(cacheDir, { recursive: true });
  // the renderer asks for system audio (loopback) to follow beat/tone of whatever plays; it is analysed, never recorded
  session.defaultSession.setDisplayMediaRequestHandler((_req, cb) => {
    desktopCapturer.getSources({ types: ['screen'] }).then((s) => cb(s.length ? { video: s[0], audio: 'loopback' } : {})).catch(() => cb({}));
  });
  createWindow();
  startMediaBridge();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});

app.on('window-all-closed', () => {
  stopMediaBridge();
  for (const [id, child] of jobs) {
    // çıkışta beklemeden öldürülür ki yarım klasör silinebilsin
    if (process.platform === 'win32') spawnSync('taskkill', ['/pid', String(child.pid), '/T', '/F'], { windowsHide: true });
    else child.kill('SIGKILL');
    cleanUp(id, true);
  }
  app.quit();
});

// ---------------------------------------------------------------- ipc

/** Her çağrı yalnız uygulamanın kendi penceresinden gelebilir. */
function handle(channel, fn) {
  ipcMain.handle(channel, (e, ...args) => {
    if (!win || win.isDestroyed() || e.senderFrame !== win.webContents.mainFrame) throw new Error('Yetkisiz çağrı');
    return fn(e, ...args);
  });
}
const isStr = (v, max = 4096) => typeof v === 'string' && v.length > 0 && v.length <= max && !v.includes('\0');
const isArchive = (f) => isStr(f, 32767) && path.isAbsolute(f) && /\.(jar|zip|litemod)$/i.test(f);
const isClassName = (n) => isStr(n, 1000) && !n.startsWith('-');
const isOutput = (dir) => isStr(dir, 32767) && path.isAbsolute(dir) && fs.existsSync(path.join(dir, '.jarglass'));

/** Tek sonuç üreten motor komutu. */
async function engineOnce(args, type, fallback) {
  let result = null;
  let error = null;
  await runEngine(args, (ev) => {
    if (ev.type === type) result = ev;
    else if (ev.type === 'error') error = ev.msg;
  });
  if (!result && !error) error = fallback;
  return { result, error };
}
const BAD_INPUT = { result: null, error: 'Geçersiz istek' };


handle('settings:get', () => loadSettings());
handle('settings:set', (_e, s) => {
  const next = cleanSettings(s);
  writeJson(settingsFile, next);
  if (nativeTheme.themeSource !== next.theme) applyTheme(next.theme);
  return true;
});

handle('history:get', () => {
  const h = readJson(historyFile, []);
  return h.map((item) => {
    const exists = isOutput(item.output);
    if (exists) allowedRoots.add(path.resolve(item.output));
    return { ...item, exists };
  });
});
handle('history:add', (_e, item) => {
  if (!item || !isStr(item.output, 32767) || !insideAllowed(item.output)) return false;
  const h = readJson(historyFile, []).filter((x) => x.output !== item.output);
  h.unshift(item);
  writeJson(historyFile, h.slice(0, 40));
  return true;
});
handle('history:remove', (_e, output) => {
  writeJson(historyFile, readJson(historyFile, []).filter((x) => x.output !== output));
  return true;
});

handle('dialog:jars', async () => {
  const r = await dialog.showOpenDialog(win, {
    title: 'JAR seç',
    properties: ['openFile', 'multiSelections'],
    filters: [{ name: 'Java arşivi', extensions: ['jar', 'zip', 'litemod'] }, { name: 'Tümü', extensions: ['*'] }],
  });
  return r.canceled ? [] : r.filePaths;
});
handle('dialog:folder', async (_e, title) => {
  const r = await dialog.showOpenDialog(win, { title: title || 'Klasör seç', properties: ['openDirectory', 'createDirectory'] });
  return r.canceled ? null : r.filePaths[0];
});

/** Expands dropped paths: folders become the jars they contain (one level + mods/). */
handle('paths:expand', (_e, paths) => {
  const out = [];
  if (!Array.isArray(paths)) return out;
  for (const p of paths) {
    if (!isStr(p, 32767) || !path.isAbsolute(p)) continue;
    try {
      const st = fs.statSync(p);
      if (st.isFile() && isArchive(p)) out.push(p);
      else if (st.isDirectory()) {
        for (const f of fs.readdirSync(p)) {
          const full = path.join(p, f);
          if (isArchive(full) && fs.statSync(full).isFile()) out.push(full);
        }
      }
    } catch { /* ignore */ }
  }
  return [...new Set(out)];
});

handle('engine:analyze', (_e, file) => (isArchive(file) ? engineOnce(['analyze', file], 'analysis', 'Analiz başarısız (Java 17+ gerekli olabilir)') : BAD_INPUT));

handle('engine:inventory', (_e, file) => (isArchive(file) ? engineOnce(['inventory', file], 'inventory', 'JAR envanteri çıkarılamadı (Java 17+ gerekli olabilir)') : BAD_INPUT));

handle('engine:bytecode', (_e, file, cls) => (isArchive(file) && isClassName(cls) ? engineOnce(['bytecode', file, cls], 'bytecode', 'Bytecode okunamadı (Java 17+ gerekli olabilir)') : BAD_INPUT));

handle('engine:mapping', (_e, version, sourceNs, targets) => {
  const ok = isStr(version, 40) && /^[\w.\- ]+$/.test(version) && ['intermediary', 'srg', 'mcp'].includes(sourceNs)
    && Array.isArray(targets) && targets.length > 0 && targets.length <= 2 && targets.every((t) => ['mojang', 'yarn', 'mcp'].includes(t));
  return ok ? engineOnce(['mapping', cacheDir, version, sourceNs, targets.join(',')], 'mapping', 'Eşleme indirilemedi (internet bağlantısı veya Java 17+ gerekli olabilir)') : BAD_INPUT;
});

handle('engine:benchmark', () => engineOnce(['benchmark'], 'benchmark', 'Benchmark çalıştırılamadı (Java 17+ gerekli olabilir)'));

handle('engine:scan', (_e, file) => (isArchive(file) ? engineOnce(['scan', file], 'scan', 'Tarama başarısız (Java 17+ gerekli olabilir)') : BAD_INPUT));

// ---- iki JAR sürümünün karşılaştırması
handle('engine:diff', (_e, a, b) => (isArchive(a) && isArchive(b) ? engineOnce(['diff', a, b], 'diff', 'Karşılaştırma yapılamadı') : BAD_INPUT));
handle('engine:diffClass', (_e, a, b, cls) => (isArchive(a) && isArchive(b) && isClassName(cls) ? engineOnce(['diff-class', a, b, cls], 'diff-class', 'Sınıf karşılaştırılamadı') : BAD_INPUT));

// ---- açık çıktının sınıfları (.jarglass.d)
const isUnit = (u) => Number.isInteger(u) && u >= 0 && u < 10000;
handle('source:bytecode', (_e, root, unit, list) => (insideAllowed(root) && isUnit(unit) && Array.isArray(list) && list.length > 0 && list.length <= 60 && list.every(isClassName)
  ? engineOnce(['source-bytecode', root, String(unit), ...list], 'bytecode', 'Bytecode okunamadı') : BAD_INPUT));
handle('source:engine', (_e, root, unit, cls, engine) => (insideAllowed(root) && isUnit(unit) && isClassName(cls) && ['vineflower-legacy', 'cfr', 'procyon', 'jdcore'].includes(engine)
  ? engineOnce(['source-engine', root, String(unit), cls, engine], 'source', 'Bu motor sınıfı çözemedi') : BAD_INPUT));
handle('source:usages', async (_e, root, t) => {
  if (!insideAllowed(root) || !t || !isClassName(t.cls) || !['class', 'method', 'field'].includes(t.kind)) return BAD_INPUT;
  const member = t.kind === 'class' ? [] : [String(t.name || ''), String(t.desc || '')];
  const r = await engineOnce(['usages', root, t.cls, t.kind, ...member], 'usages', 'Kullanımlar aranamadı');
  if (r.error) return r;
  try {
    const lines = await index.call('usageLines', { root, usages: r.result.usages, kind: t.kind, name: String(t.name || ''), cls: t.cls }, 30000);
    return { result: { lines, total: r.result.total, truncated: r.result.truncated }, error: null };
  } catch (e) { return { result: null, error: e.message }; }
});

let versionsCache = null;
handle('engine:versions', async () => {
  if (versionsCache) return versionsCache;
  let list = [];
  await runEngine(['versions', cacheDir], (ev) => { if (ev.type === 'versions') list = ev.list; });
  if (list.length) versionsCache = list;
  return list;
});

handle('engine:decompile', async (e, jobId, cfg) => {
  if (!isStr(jobId, 80) || !cfg || !isArchive(cfg.input) || (cfg.output != null && !(isStr(cfg.output, 32767) && path.isAbsolute(cfg.output)))) {
    e.sender.send('engine:event', jobId, { type: 'error', msg: 'Geçersiz istek' });
    return 1;
  }
  const config = { ...cfg, cacheDir };
  const payload = Buffer.from(JSON.stringify(config), 'utf8').toString('base64');
  const send = (ev) => { if (!e.sender.isDestroyed()) e.sender.send('engine:event', jobId, ev); };
  const code = await runEngine(['decompile', payload], (ev) => {
    if (ev.type === 'output') { places.set(jobId, ev); return; }
    if (ev.type === 'done' && ev.output) {
      allowedRoots.add(path.resolve(ev.output));
      if (ev.zip) revealable.add(path.resolve(ev.zip));
      index.call('forget', {}).catch(() => {}); // aynı klasör yeniden üretilmiş olabilir
    }
    send(ev);
  }, jobId);
  // İptalde yarım klasör silinir; hatada yazılabilen kaynaklar kullanıcıya bırakılır.
  const wasCancelled = cancelled.delete(jobId);
  const left = !wasCancelled && code !== 0 ? places.get(jobId)?.path : null;
  cleanUp(jobId, wasCancelled);
  if (left && fs.existsSync(path.join(left, 'src'))) { allowedRoots.add(path.resolve(left)); send({ type: 'partial', output: left }); }
  return code;
});

handle('engine:protect', async (e, jobId, cfg) => {
  if (!cfg || !isArchive(cfg.input)) return BAD_INPUT;
  const payload = Buffer.from(JSON.stringify(cfg), 'utf8').toString('base64');
  const send = (ev) => { if (jobId && !e.sender.isDestroyed()) e.sender.send('engine:event', jobId, ev); };
  let result = null;
  let error = null;
  await runEngine(['protect', payload], (ev) => {
    send(ev);
    if (ev.type === 'protect_done') result = ev;
    else if (ev.type === 'error') error = ev.msg;
  }, jobId);
  if (!result && !error) error = 'Koruma başarısız oldu';
  if (result && isStr(result.output, 32767)) revealable.add(path.resolve(result.output));
  return { result, error };
});

handle('engine:cancel', (_e, jobId) => {
  const child = jobs.get(jobId);
  if (!child) return false;
  cancelled.add(jobId);
  killTree(child);
  return true;
});

handle('engine:info', async () => {
  const java = findJava();
  return new Promise((resolve) => {
    execFile(java, ['-version'], { windowsHide: true }, (err, _out, stderr) => {
      resolve({
        java,
        bundled: java === enginePaths.bundledJava,
        javaVersion: err ? null : (stderr.split('\n')[0] || '').trim(),
        engine: enginePaths.jar,
        engineExists: fs.existsSync(enginePaths.jar),
        cacheDir,
        heap: heapArg().slice(4).replace(/g$/, ' GB'),
        appVersion: app.getVersion(),
      });
    });
  });
});

handle('cache:clear', () => {
  fs.rmSync(cacheDir, { recursive: true, force: true });
  fs.mkdirSync(cacheDir, { recursive: true });
  versionsCache = null;
  return true;
});
handle('cache:size', () => dirSize(cacheDir));

function dirSize(dir) {
  let total = 0;
  try {
    for (const f of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, f.name);
      total += f.isDirectory() ? dirSize(p) : fs.statSync(p).size;
    }
  } catch { /* ignore */ }
  return total;
}

// ---------------------------------------------------------------- file browser (restricted to outputs)

function insideAllowed(p) {
  if (!isStr(p, 32767) || !path.isAbsolute(p)) return false;
  const r = path.resolve(p);
  for (const a of allowedRoots) {
    if (r === a || r.startsWith(a + path.sep)) return true;
  }
  return false;
}

handle('fs:allow', (_e, dir) => {
  // only directories that carry our output marker can be opened from history
  if (isOutput(dir)) { allowedRoots.add(path.resolve(dir)); return true; }
  return false;
});

/**
 * code-worker.js ile konuşur. "latest" iş parçacığında yeni istek öncekini öldürür (eski arama sonucu beklenmez);
 * süresi aşılan istek de öldürülür: kötü yazılmış bir düzenli ifade uygulamayı kilitleyemez.
 */
function workerPool(latest) {
  let worker = null;
  let seq = 0;
  const waiting = new Map();
  const stop = (why) => {
    worker?.terminate();
    worker = null;
    for (const w of waiting.values()) { clearTimeout(w.timer); w.reject(why); }
    waiting.clear();
  };
  const start = () => {
    const me = new Worker(path.join(__dirname, 'code-worker.js'));
    me.on('message', ({ id, value, error }) => {
      const w = waiting.get(id);
      if (!w) return;
      waiting.delete(id);
      clearTimeout(w.timer);
      if (error) w.reject(new Error(error)); else w.resolve(value);
    });
    me.on('error', (e) => { if (worker === me) stop(e); });
    me.unref();
    return me;
  };
  return {
    call(op, args, timeout = 20000) {
      if (latest && waiting.size) stop(Object.assign(new Error('stale'), { stale: true }));
      worker ||= start();
      const id = ++seq;
      return new Promise((resolve, reject) => {
        waiting.set(id, { resolve, reject, timer: setTimeout(() => stop(new Error('İşlem çok uzun sürdü, durduruldu')), timeout) });
        worker.postMessage({ id, op, args });
      });
    },
  };
}
const index = workerPool(false);
const searcher = workerPool(true);
const ask = async (root, run, none) => {
  if (!insideAllowed(root)) return none;
  try { return await run(); } catch (e) { return e.stale ? { ...none, stale: true } : { ...none, error: e.message }; }
};

handle('fs:walk', async (_e, root) => { const r = await ask(root, () => index.call('walk', { root }, 60000), {}); return Array.isArray(r) ? r : []; });
handle('code:search', (_e, root, o) => {
  const none = { results: [], truncated: false, files: 0 };
  if (!o || !isStr(o.query, 300) || !['text', 'string', 'class', 'method', 'field'].includes(o.kind)) return none;
  const opts = { query: o.query, kind: o.kind, regex: !!o.regex, matchCase: !!o.matchCase };
  return ask(root, () => searcher.call('search', { root, opts }), none);
});
handle('code:file', (_e, root, rel) => (isStr(rel) ? ask(root, () => index.call('file', { root, rel }), {}) : []));
handle('code:resolve', (_e, root, rel, offset) => (isStr(rel) && Number.isInteger(offset) ? ask(root, () => index.call('resolve', { root, rel, offset }), {}) : null));
handle('code:memberAt', (_e, root, rel, offset) => (isStr(rel) && Number.isInteger(offset) ? ask(root, () => index.call('memberAt', { root, rel, offset }), {}) : null));
handle('code:locate', (_e, root, t) => (t && isClassName(t.cls) && ['class', 'method', 'field'].includes(t.kind)
  ? ask(root, () => index.call('locate', { root, target: { cls: t.cls, kind: t.kind, name: String(t.name || ''), desc: String(t.desc || '') } }), {}) : null));

/** Tek dosyayı ya da bir paketi seçilen yere kopyalar; var olan hiçbir şeyin üstüne yazmaz. */
handle('code:export', async (_e, root, rel) => {
  const from = isStr(rel) ? path.resolve(root, rel) : '';
  if (!insideAllowed(root) || !insideAllowed(from) || !fs.existsSync(from)) return { error: 'Geçersiz istek' };
  try {
    if (fs.statSync(from).isFile()) {
      const r = await dialog.showSaveDialog(win, { title: 'Dosyayı dışa aktar', defaultPath: path.join(app.getPath('documents'), path.basename(from)) });
      if (r.canceled || !r.filePath) return { canceled: true };
      await fs.promises.copyFile(from, r.filePath);
      revealable.add(path.resolve(r.filePath));
      return { path: r.filePath, files: 1 };
    }
    const r = await dialog.showOpenDialog(win, { title: 'Nereye aktarılsın?', properties: ['openDirectory', 'createDirectory'] });
    if (r.canceled) return { canceled: true };
    if (insideAllowed(r.filePaths[0])) return { error: 'Çıktı klasörünün dışında bir yer seç' };
    const base = path.join(r.filePaths[0], path.basename(from));
    let to = base;
    for (let n = 2; fs.existsSync(to); n++) to = `${base}-${n}`;
    await fs.promises.cp(from, to, { recursive: true, errorOnExist: true, filter: (p) => !path.basename(p).startsWith('.jarglass') });
    revealable.add(path.resolve(to));
    let files = 0;
    for (const e of await fs.promises.readdir(to, { recursive: true, withFileTypes: true })) if (e.isFile()) files++;
    return { path: to, files };
  } catch (e) { return { error: 'Aktarılamadı: ' + e.message }; }
});

handle('fs:read', async (_e, file) => {
  if (!insideAllowed(file)) return { error: 'Erişim yok' };
  try {
    const st = await fs.promises.stat(file);
    const ext = path.extname(file).toLowerCase();
    if (['.png', '.jpg', '.jpeg', '.gif', '.webp', '.bmp', '.ico'].includes(ext)) {
      if (st.size > 8 * 1024 * 1024) return { error: 'Görsel çok büyük' };
      const mime = ext === '.jpg' ? 'image/jpeg' : 'image/' + ext.slice(1).replace('ico', 'x-icon');
      return { image: `data:${mime};base64,${(await fs.promises.readFile(file)).toString('base64')}`, size: st.size };
    }
    if (st.size > 6 * 1024 * 1024) return { error: 'Dosya çok büyük (' + (st.size / 1048576).toFixed(1) + ' MB)', size: st.size };
    const buf = await fs.promises.readFile(file);
    const binary = buf.subarray(0, Math.min(buf.length, 8000)).includes(0);
    if (binary) return { binary: true, size: st.size };
    return { text: buf.toString('utf8'), size: st.size };
  } catch (e) {
    return { error: e.message };
  }
});

// Yalnız klasör açılır: çıktıdaki bir dosya (ör. JAR'dan kopyalanmış .bat) yanlışlıkla çalıştırılamaz.
handle('shell:open', (_e, p) => (insideAllowed(p) && fs.existsSync(p) && fs.statSync(p).isDirectory() ? shell.openPath(p) : 'not allowed'));
handle('shell:show', (_e, p) => {
  if (!isStr(p, 32767) || !(insideAllowed(p) || revealable.has(path.resolve(p)))) return false;
  shell.showItemInFolder(p);
  return true;
});
handle('shell:vscode', (_e, dir) => new Promise((resolve) => {
  if (!insideAllowed(dir)) return resolve(false);
  const child = spawn(process.platform === 'win32' ? 'code.cmd' : 'code', [dir], { shell: process.platform === 'win32', windowsHide: true, detached: true, stdio: 'ignore' });
  child.on('error', () => resolve(false));
  child.unref();
  setTimeout(() => resolve(true), 400);
}));
handle('shell:external', (_e, url) => { if (isStr(url) && /^https:\/\//.test(url)) shell.openExternal(url); return true; });

// ---------------------------------------------------------------- now playing (Windows media session)

let media = null;
let mediaRestart = 0;
let lastTrack = null;

function startMediaBridge() {
  if (process.platform !== 'win32') return;
  // scripts cannot be executed from inside app.asar
  const script = path.join(__dirname, 'media.ps1').replace('app.asar' + path.sep, 'app.asar.unpacked' + path.sep);
  try {
    media = spawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', script], { windowsHide: true });
  } catch {
    return;
  }
  let buf = '';
  media.stdout.setEncoding('utf8');
  media.stdout.on('data', (chunk) => {
    buf += chunk;
    let nl;
    while ((nl = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, nl).trim();
      buf = buf.slice(nl + 1);
      if (!line) continue;
      try {
        const ev = JSON.parse(line);
        if (ev.type === 'track' || ev.type === 'none') lastTrack = ev;
        if (win && !win.isDestroyed()) win.webContents.send('media:state', ev);
      } catch { /* ignore */ }
    }
  });
  media.on('error', () => {});
  media.on('close', () => {
    media = null;
    if (quitting || mediaRestart++ > 5) return;
    setTimeout(startMediaBridge, 3000);
  });
}

let quitting = false;
function stopMediaBridge() {
  quitting = true;
  if (!media) return;
  try { media.stdin.write('quit\n'); } catch { /* ignore */ }
  const m = media;
  setTimeout(() => killTree(m), 500);
}

handle('media:cmd', (_e, cmd) => {
  if (media && ['toggle', 'next', 'prev'].includes(cmd)) media.stdin.write(cmd + '\n');
  return !!media;
});
handle('media:last', () => lastTrack);

// ---------------------------------------------------------------- synced lyrics (lrclib.net, free, no account)

const lyricsCache = new Map();

function cleanTitle(t) {
  return (t || '')
    .replace(/\s*[([][^)\]]*(official|video|audio|lyric|lyrics|klip|visualizer|hd|4k|remaster|söz|sözleri|prod|slowed|reverb|sped\s*up|speed\s*up|nightcore|remix|bass|8d|hq|edit|cover|live|acoustic|tiktok|version|mix)[^)\]]*[)\]]/gi, '')
    .replace(/\s*[|｜].*$/, '')
    .replace(/\s*(ft\.?|feat\.?)\s.*$/i, '')
    .replace(/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/gu, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function stripAllBrackets(t) {
  return (t || '')
    .replace(/\s*[([][^)\]]*[)\]]/g, '')
    .replace(/\s*[|｜].*$/, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function cleanArtist(a) {
  return (a || '')
    .replace(/\s*-\s*Topic$/i, '')
    .replace(/VEVO$/i, '')
    .replace(/\s*Official$/i, '')
    .trim();
}

function pickBestLyric(list, duration) {
  if (!Array.isArray(list) || !list.length) return null;
  const withSynced = list.filter((x) => x && x.syncedLyrics);
  const pool = withSynced.length ? withSynced : list.filter((x) => x && x.plainLyrics);
  if (!pool.length) return null;
  if (duration > 0) {
    pool.sort((a, b) => Math.abs((a.duration || 0) - duration) - Math.abs((b.duration || 0) - duration));
  }
  return pool[0];
}

handle('lyrics:get', async (_e, q) => {
  const rawTitle = cleanTitle(q.title);
  let title = rawTitle;
  let artist = cleanArtist(q.artist);

  // YouTube / SoundCloud / browser titles often embed "Artist - Track" while artist is an uploader channel (e.g. "s4mtw")
  const dash = rawTitle.match(/^(.+?)\s+[-–—]\s+(.+)$/);
  let parsedArtist = '';
  let parsedTitle = '';
  if (dash) {
    parsedArtist = cleanArtist(dash[1]);
    parsedTitle = cleanTitle(dash[2]);
    const artistLooksGeneric = !artist
      || /youtube|tiktok|chrome|edge|opera|brave|firefox|music|tv|records|channel/i.test(artist)
      || !artist.toLowerCase().includes(parsedArtist.toLowerCase());
    if (artistLooksGeneric && parsedArtist.length >= 2 && parsedTitle.length >= 2) {
      artist = parsedArtist;
      title = parsedTitle;
    }
  }

  const bareTitle = stripAllBrackets(title);
  const key = (artist + '|' + title).toLowerCase();
  if (lyricsCache.has(key)) return lyricsCache.get(key);

  const headers = { 'User-Agent': 'JarGlass/1.0 (lyrics)' };
  let result = null;

  const trySearch = async (queryStr) => {
    const cleanQ = (queryStr || '').replace(/\s+/g, ' ').trim();
    if (cleanQ.length < 2) return null;
    try {
      const r = await fetch('https://lrclib.net/api/search?' + new URLSearchParams({ q: cleanQ }), { headers });
      if (!r.ok) return null;
      return pickBestLyric(await r.json(), q.duration);
    } catch {
      return null;
    }
  };

  try {
    // 1. Exact get with cleaned artist + title
    if (artist && title) {
      const qs = new URLSearchParams({ track_name: title, artist_name: artist });
      if (q.duration > 0) qs.set('duration', String(Math.round(q.duration)));
      const r = await fetch('https://lrclib.net/api/get?' + qs, { headers });
      if (r.ok) {
        const j = await r.json();
        if (j && (j.syncedLyrics || j.plainLyrics)) result = j;
      }
    }
    // 2. Search with artist + title
    if (!result && artist && title) result = await trySearch(artist + ' ' + title);
    // 3. Search with artist + bareTitle (all parentheses/brackets stripped)
    if (!result && artist && bareTitle && bareTitle !== title) result = await trySearch(artist + ' ' + bareTitle);
    // 4. If title had "A - B", try A + bare(B) and bare(B) alone
    if (!result && parsedArtist && parsedTitle) {
      const bareParsed = stripAllBrackets(parsedTitle);
      result = await trySearch(parsedArtist + ' ' + bareParsed);
      if (!result) result = await trySearch(bareParsed);
    }
    // 5. Fallback: bareTitle alone (ignores random uploader channel names)
    if (!result && bareTitle) result = await trySearch(bareTitle);
  } catch {
    result = null;
  }

  const out = result
    ? { synced: result.syncedLyrics || null, plain: result.plainLyrics || null, track: result.trackName, artist: result.artistName }
    : null;
  if (out) lyricsCache.set(key, out);
  return out;
});
