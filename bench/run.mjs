// JarGlass ölçümü: örnek jar'ları motora verir, çıkan kaynakları motordan bağımsız bir denetleyiciyle puanlar.
//
//   npm run bench                        hızlı set, bir koşu; bench/baseline.json ile karşılaştırır (~1 dk)
//   npm run bench:tam                    büyük jar'lar ve bench/yerel.json'daki yerel jar'lar da
//   node bench/run.mjs --yalniz duz,kotlin
//   node bench/run.mjs --tekrar 3        süre ve RAM: ortanca; koşular arası çıktı farkı da aranır
//   node bench/run.mjs --motor X.jar     başka bir motor sürümünü ölç
//   node bench/run.mjs --adlandir        "Karartılmış isimleri düzelt" seçeneği açık
//   node bench/run.mjs --kaydet          sonucu yeni taban olarak bench/baseline.json'a yaz
//   node bench/run.mjs --yeniden         motoru çalıştırma, bench/work içindeki son çıktıları yeniden puanla
//
// Ölçülerin tanımı: bench/README.md
import { spawn, spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';

const bench = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(bench, '..');
const work = path.join(bench, 'work');
const outputs = path.join(work, 'cikti');
const baselineFile = path.join(bench, 'baseline.json');
const javaArgs = createRequire(import.meta.url)(path.join(root, 'electron', 'java-args.js'));

// ---------------------------------------------------------------- seçenekler

const opt = { tam: false, yalniz: null, tekrar: 1, motor: path.join(root, 'engine', 'build', 'engine.jar'), kaydet: false, yeniden: false, heap: '4g', adlandir: false };
for (let i = 2; i < process.argv.length; i++) {
  const k = process.argv[i].replace(/^--/, '');
  if (!process.argv[i].startsWith('--') || !(k in opt)) fail(`Bilinmeyen seçenek: ${process.argv[i]}\nGeçerli: ${Object.keys(opt).map((o) => '--' + o).join(' ')}`);
  if (typeof opt[k] === 'boolean') opt[k] = true;
  else if (++i >= process.argv.length) fail(`--${k} için değer gerekli`);
  else opt[k] = k === 'tekrar' ? Math.max(1, parseInt(process.argv[i], 10) || 1) : k === 'yalniz' ? process.argv[i].split(',') : process.argv[i];
}
if (opt.kaydet && opt.adlandir) fail('Taban varsayılan ayarlarla alınır; --adlandir ile --kaydet birlikte kullanılmaz.');
if (opt.kaydet && opt.yalniz) fail('--kaydet ile --yalniz birlikte kullanılmaz: taban bütün seti içermeli.');

function fail(msg) { console.error(msg); process.exit(2); }

// ---------------------------------------------------------------- set

const J = (f) => path.join(bench, 'jars', f);
const L = (f) => path.join(root, 'engine', 'lib', f);
const lib = (f) => path.join(bench, 'lib', f);
const big = path.join(work, 'buyuk.jar');

// reference: kaynakların anlatması gereken sınıflar; boşsa motorun çıktının yanına koyduğu (deobf + isimlendirme sonrası) sınıflar
// enCok: --tekrar daha büyük olsa da en çok bu kadar koşu
// program: en az bu kadar sınıf çıkmalı; run: kendi test programımız, çözümden önce ve sonra çalıştırılıp satırları karşılaştırılır
const SET = [
  { id: 'duz', label: 'Düz Java 8', reference: [J('duz.jar')], run: true },
  { id: 'modern', label: 'Java 21: lambda, record, sealed, switch', reference: [J('modern.jar')], run: true },
  { id: 'kotlin', label: 'Kotlin 2.4', reference: [J('kotlin.jar')], libraries: [lib('kotlin-stdlib-2.4.21.jar'), lib('annotations-24.0.1.jar')], run: true },
  { id: 'fabric', label: 'Fabric modu (1.21.1)', reference: [J('ref/fabric.jar'), J('ref/rubylib.jar')], libraries: [J('ref/fabric-api.jar')] },
  { id: 'icice', label: 'Fabric modu, bütün kod iç içe jar\'da', reference: [J('ref/fabric.jar'), J('ref/rubylib.jar')], libraries: [J('ref/fabric-api.jar')] },
  { id: 'forge', label: 'Forge modu (1.20.1)', reference: [J('ref/forge.jar'), J('ref/forgelib.jar')], libraries: [J('ref/forge-api.jar')] },
  { id: 'adsiz', label: 'Adları kısaltılmış (ProGuard tarzı)', program: J('adsiz.jar'), run: true },
  { id: 'korumali', label: 'JarGlass korumalı: metin, sayı, akış, çağrı gizleme, VM', program: J('duz.jar'), texts: J('duz.jar'), run: true },
  { id: 'kasa', label: 'JarGlass korumalı: bütün katmanlar, şifreli kasa', program: J('duz.jar'), loader: true, texts: J('duz.jar'), run: true },
  { id: 'bozuk', label: 'Bozuk ve tuzaklı girdiler', reference: [J('duz.jar')], canaries: J('bozuk.txt') },
  { id: 'kesik', label: 'Yarım inmiş jar', reference: [J('ref/kesik.jar')], libraries: [J('duz.jar')] },
  { id: 'gson', label: 'gson 2.13.2 (gerçek kitaplık)', file: L('gson-2.13.2.jar'), reference: [L('gson-2.13.2.jar')], libraries: [J('ref/errorprone.jar')] },
  { id: 'jdcore', label: 'jd-core 1.1.3', file: L('jd-core-1.1.3.jar'), reference: [L('jd-core-1.1.3.jar')], tam: true },
  { id: 'javaparser', label: 'javaparser 3.26.2', file: L('javaparser-core-3.26.2.jar'), reference: [L('javaparser-core-3.26.2.jar')], tam: true },
  { id: 'buyuk', label: 'Çok büyük jar (motorun kitaplıkları birleşik)', file: big, reference: [big], libraries: [J('ref/errorprone.jar')], tam: true, limit: 1800, enCok: 2 },
];
for (const j of SET) j.file ??= J(j.id + '.jar');
/** Kitaplık olarak klasör de verilebilir: içindeki bütün jar'lar. */
function jarsIn(p) {
  if (!fs.existsSync(p) || !fs.statSync(p).isDirectory()) return [p];
  return fs.readdirSync(p, { recursive: true }).map(String).filter((f) => f.endsWith('.jar') && !/-(sources|javadoc)\.jar$/.test(f)).sort().map((f) => path.join(p, f));
}
const localFile = path.join(bench, 'yerel.json');
if (fs.existsSync(localFile)) {
  for (const j of JSON.parse(fs.readFileSync(localFile, 'utf8'))) {
    if (!/^[\w-]{1,20}$/.test(j.id || '') || SET.some((x) => x.id === j.id) || !fs.existsSync(j.file || '')) fail(`bench/yerel.json: geçersiz kayıt ya da dosya yok: ${JSON.stringify(j)}`);
    SET.push({ ...j, libraries: (j.libraries || []).flatMap(jarsIn), label: j.label || j.id, program: j.file, tam: true, limit: j.limit || 1800, local: true });
  }
}
for (const id of opt.yalniz || []) if (!SET.some((j) => j.id === id)) fail(`Sette yok: ${id}\nVar olanlar: ${SET.map((j) => j.id).join(', ')}`);
const jobs = SET.filter((j) => (opt.yalniz ? opt.yalniz.includes(j.id) : opt.tam || !j.tam));

// ---------------------------------------------------------------- hazırlık

const exe = (n) => (process.platform === 'win32' ? n + '.exe' : n);
const enginePaths = { jar: path.resolve(opt.motor), bundledJava: path.join(root, 'build', 'jre', 'bin', exe('java')), cdsArchive: '' }; // arşiv yalnız kendi motoruyla geçerli, başka motorda karşılaştırmayı bozar
const { findJava, engineArgs } = javaArgs(enginePaths);
const engineJava = findJava();
const jdk = process.env.JAVA_HOME && fs.existsSync(path.join(process.env.JAVA_HOME, 'bin', exe('javac'))) ? path.join(process.env.JAVA_HOME, 'bin') : null;
const tool = (n) => (jdk ? path.join(jdk, exe(n)) : n);
const toolClasses = path.join(work, 'tools');
const toolPath = [toolClasses, ...['asm-9.11.1', 'asm-tree-9.11.1', 'asm-commons-9.11.1', 'gson-2.13.2'].map((n) => L(n + '.jar'))].join(path.delimiter);
const UTF8 = ['-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8'];

function run(cmd, args) {
  const r = spawnSync(cmd, args, { encoding: 'utf8', maxBuffer: 1 << 28, windowsHide: true });
  if (r.error || r.status !== 0) fail(`${path.basename(cmd)} başarısız: ${r.error?.message || r.stderr.slice(-3000)}`);
  return r.stdout + r.stderr;
}

function prepare() {
  if (!fs.existsSync(enginePaths.jar)) fail(`Motor yok: ${enginePaths.jar}\nÖnce: npm run engine`);
  for (const j of jobs) for (const f of [j.file, ...(j.reference || []), ...(j.libraries || []), j.program, j.texts, j.canaries]) if (f && f !== big && !fs.existsSync(f)) fail(`Dosya yok: ${f}\nÖrnek jar'ları üretmek için: node bench/uret.mjs`);
  fs.mkdirSync(work, { recursive: true });
  const sources = fs.readdirSync(path.join(bench, 'tools')).filter((f) => f.endsWith('.java')).map((f) => path.join(bench, 'tools', f));
  const stamp = path.join(toolClasses, 'Check.class');
  if (!fs.existsSync(stamp) || sources.some((s) => fs.statSync(s).mtimeMs > fs.statSync(stamp).mtimeMs)) {
    fs.rmSync(toolClasses, { recursive: true, force: true });
    fs.mkdirSync(toolClasses, { recursive: true });
    run(tool('javac'), ['-nowarn', '-encoding', 'UTF-8', '-cp', toolPath, '-d', toolClasses, ...sources]);
  }
  if (jobs.some((j) => j.file === big) && !fs.existsSync(big)) {
    run(tool('java'), ['-cp', toolPath, 'Merge', big, ...fs.readdirSync(path.join(root, 'engine', 'lib')).filter((f) => f.endsWith('.jar')).sort().map(L)]);
  }
}

/** Eşleme dosyaları koşu sırasında inmesin diye uygulamanın önbelleğinden alınır; yoksa ilk koşuda motor indirir. */
const cache = path.join(work, 'cache');
function prepareCache() {
  const app = path.join(process.env.APPDATA || path.join(os.homedir(), '.config'), 'jarglass', 'cache');
  const wanted = ['fabric/intermediary-1.21.1-v2.jar', 'forge/mcp_config-1.20.1.zip', 'mojang/version_manifest_v2.json',
    ...['1.20.1', '1.21.1'].flatMap((v) => ['client.txt', 'server.txt', 'version.json'].map((f) => `mojang/${v}/${f}`))];
  for (const f of wanted) {
    const to = path.join(cache, f);
    if (!fs.existsSync(to) && fs.existsSync(path.join(app, f))) { fs.mkdirSync(path.dirname(to), { recursive: true }); fs.copyFileSync(path.join(app, f), to); }
  }
  // tek süreli dosya bu; yeni sayılırsa ağa hiç çıkılmaz
  const manifest = path.join(cache, 'mojang/version_manifest_v2.json');
  if (fs.existsSync(manifest)) fs.utimesSync(manifest, new Date(), new Date());
  return wanted.filter((f) => !fs.existsSync(path.join(cache, f)));
}

// ---------------------------------------------------------------- motoru koştur

/** Süreç ağacının RAM'ini ve işlemci süresini izleyen yardımcı (yalnız Windows). */
async function watcher() {
  if (process.platform !== 'win32') return { watch: async () => null, close() {} };
  const h = spawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', path.join(bench, 'tools', 'olc.ps1')], { stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true });
  const lines = readline.createInterface({ input: h.stdout })[Symbol.asyncIterator]();
  if ((await lines.next()).done) fail('RAM izleyicisi (bench/tools/olc.ps1) başlatılamadı.');
  return {
    watch(pid, limitMs) {
      h.stdin.write(JSON.stringify({ pid, limitMs }) + '\n');
      return lines.next().then((l) => (l.done ? null : JSON.parse(l.value)));
    },
    close: () => h.stdin.end(),
  };
}

const dirOf = (j, pass) => path.join(outputs, String(pass), j.id);

async function decompile(j, pass, probe) {
  const output = dirOf(j, pass);
  // uygulamanın varsayılan ayarları
  const cfg = { input: j.file, output, mapping: 'auto', mcVersion: null, nested: true, cfrFallback: true, zip: true, kotlin: false, renameObfuscated: opt.adlandir, skipLibraries: false, deobfuscate: true, cacheDir: cache };
  const args = engineArgs(['decompile', Buffer.from(JSON.stringify(cfg)).toString('base64')], `-Xmx${opt.heap}`, engineJava);
  fs.mkdirSync(path.dirname(output), { recursive: true });
  const log = fs.createWriteStream(output + '.log');
  const started = performance.now();
  const child = spawn(engineJava, args, { windowsHide: true, cwd: os.tmpdir() });
  const usage = probe.watch(child.pid, (j.limit || 300) * 1000);
  const r = { stages: {}, warnings: [], errors: [] };
  let stage = null, since = started, done = null;
  const step = (id) => {
    const now = performance.now();
    if (stage) r.stages[stage] = Math.round((r.stages[stage] || 0) + now - since);
    stage = id;
    since = now;
  };
  readline.createInterface({ input: child.stdout }).on('line', (l) => {
    log.write(l + '\n');
    let e;
    try { e = JSON.parse(l); } catch { return; }
    if (e.type === 'stage') step(e.id);
    else if (e.type === 'log' && e.level === 'warn') r.warnings.push(e.msg);
    else if (e.type === 'error') r.errors.push(e.msg);
    else if (e.type === 'done') done = e;
  });
  child.stderr.on('data', (d) => log.write(d));
  r.exit = await new Promise((ok) => { child.on('error', (e) => { r.errors.push(e.message); ok(-1); }); child.on('close', ok); });
  r.ms = Math.round(performance.now() - started);
  step(null);
  log.end();
  Object.assign(r, await usage);
  if (done) r.claims = { siniflar: done.classes, yazilan: done.decompiled, onarilan: done.methodsRepaired, yarim: done.failed?.length || 0, eksik: done.missing?.length || 0, esleme: done.mapping };
  r.ok = r.exit === 0 && !!done;
  return r;
}

const median = (l) => { const s = l.filter((x) => typeof x === 'number').sort((a, b) => a - b); return s.length ? s[Math.floor((s.length - 1) / 2)] : null; };
const sha = (f) => crypto.createHash('sha256').update(fs.readFileSync(f)).digest('hex');

function sourcesOf(dir) {
  const m = new Map();
  (function walk(d) {
    if (!fs.existsSync(d)) return;
    for (const f of fs.readdirSync(d, { withFileTypes: true })) {
      const p = path.join(d, f.name);
      if (f.isDirectory()) { if (f.name !== '.jarglass.d') walk(p); } else if (/\.(java|kt)$/.test(f.name)) m.set(path.relative(dir, p).replace(/\\/g, '/'), sha(p));
    }
  })(dir);
  return m;
}

/** Aynı motor, aynı jar: iki koşunun kaynakları aynı mı? */
function differences(j) {
  const first = sourcesOf(dirOf(j, 1)), names = new Set();
  for (let p = 2; p <= runs.get(j.id).length; p++) {
    const other = sourcesOf(dirOf(j, p));
    for (const n of new Set([...first.keys(), ...other.keys()])) if (first.get(n) !== other.get(n)) names.add(n);
  }
  return [...names].sort();
}

/** bozuk.jar'daki "../../outside.txt" gibi girdiler çıktı klasörünün dışına yazılmamalı. */
const traps = [path.join(outputs, 'outside.txt'), path.join(work, 'outside.txt'), path.join(outputs, '1', 'outside.txt'), path.join(outputs, 'broken'), path.join(outputs, '1', 'broken'),
  ...(process.platform === 'win32' ? ['C:\\outside.txt', 'C:\\absolute.txt'] : ['/absolute.txt'])];

// ---------------------------------------------------------------- denetle ve göster

function check() {
  const file = path.join(work, 'isler.json'), out = path.join(work, 'denetim.json');
  fs.writeFileSync(file, JSON.stringify(jobs.map((j) => ({ id: j.id, output: dirOf(j, 1), input: j.file, reference: j.reference || [], libraries: j.libraries || [], run: !!j.run, texts: j.texts, canaries: j.canaries, program: j.program, loader: !!j.loader }))));
  run(tool('java'), ['-Xmx4g', ...UTF8, '-cp', toolPath, 'Check', file, out]);
  return new Map(JSON.parse(fs.readFileSync(out, 'utf8')).map((r) => [r.id, r]));
}

const tty = process.stdout.isTTY;
const paint = (c, s) => (tty ? `\x1b[${c}m${s}\x1b[0m` : s);
const num = (n, d = 1) => n.toFixed(d).replace('.', ',');
const pct = (a, b) => (b ? '%' + num((100 * a) / b) : '–');
const seconds = (ms) => (ms == null ? '–' : num(ms / 1000) + ' sn');
const width = (s) => [...s.replace(/\x1b\[\d+m/g, '')].length;

/** Tek satırlık sonuç; taban dosyasına da bu yazılır. */
function summary(j, runs, c) {
  return {
    sinif: c.classes, cozulen: c.classesOk, metot: c.methods, hatali: c.methodsBad, cozulemeyen: c.methodsGaveUp, kayip: c.methodsMissing,
    olculen: c.measurable, derlenen: c.recompiled, olculemez: c.unmeasurable, derlemeHatasi: c.errors, projeDosya: c.projectFiles, projeTemiz: c.projectOk, projeHata: c.projectErrors,
    ...(c.runLines != null ? { davranis: c.runSame, davranisToplam: c.runLines } : {}),
    ...(c.runStored != null ? { deobfDavranis: c.runStored } : {}),
    ...(c.texts != null ? { metin: c.textsFound, metinToplam: c.texts } : {}),
    ...(c.canaries != null ? { kanarya: c.canariesFound, kanaryaToplam: c.canaries } : {}),
    araIsim: c.leftoverNames, satir: c.lines,
    ms: median(runs.map((r) => r.ms)), cpuMs: median(runs.map((r) => r.cpuMs)), ram: median(runs.map((r) => r.ram)), ayrilan: median(runs.map((r) => r.commit)),
    uyari: runs[0].warnings.length, tamam: runs.every((r) => r.ok), jar: j.sha,
  };
}

const COLUMNS = [
  ['çözülen sınıf', (s) => `${s.cozulen}/${s.sinif} ${pct(s.cozulen, s.sinif)}`, (s) => s.cozulen / s.sinif],
  ['hatalı metot', (s) => `${s.hatali}/${s.metot} ${pct(s.hatali, s.metot)}`, (s) => -s.hatali / s.metot],
  ['yeniden derlenen', (s) => `${s.derlenen}/${s.olculen} ${pct(s.derlenen, s.olculen)}`, (s) => (s.olculen ? s.derlenen / s.olculen : 0)],
  ['aynı davranış', (s) => (s.davranisToplam == null ? '–' : `${s.davranis}/${s.davranisToplam}`), (s) => (s.davranisToplam ? s.davranis / s.davranisToplam : 0)],
  ['süre', (s) => seconds(s.ms), (s) => -s.ms, 0.15, 400],
  ['RAM', (s) => (s.ram == null ? '–' : Math.round(s.ram) + ' MB'), (s) => -s.ram, 0.1, 60],
];

/** 1 daha iyi, -1 daha kötü, 0 aynı ya da ölçüm gürültüsü içinde */
function direction([, , value, share = 0, floor = 1e-9], before, now) {
  const a = value(before), b = value(now), d = b - a;
  return Math.abs(d) <= Math.max(floor, Math.abs(a) * share) ? 0 : Math.sign(d);
}

function table(rows, before) {
  const lines = [['', ...COLUMNS.map((c) => c[0])]];
  for (const [id, s] of rows) {
    const b = before?.[id];
    lines.push([id, ...COLUMNS.map((c) => {
      if (!s.tamam && c === COLUMNS[0]) return paint(31, 'MOTOR BİTİREMEDİ ') + c[1](s);
      const way = b ? direction(c, b, s) : 0;
      return way ? c[1](b) + ' → ' + paint(way > 0 ? 32 : 31, c[1](s)) : c[1](s);
    })]);
  }
  const w = lines[0].map((_, i) => Math.max(...lines.map((l) => width(l[i]))));
  return lines.map((l) => l.map((c, i) => c + ' '.repeat(w[i] - width(c))).join('  ').trimEnd()).join('\n');
}

function total(rows) {
  const t = {};
  for (const s of rows) for (const k of ['sinif', 'cozulen', 'metot', 'hatali', 'olculen', 'derlenen', 'davranis', 'davranisToplam', 'ms']) t[k] = (t[k] || 0) + (s[k] || 0);
  t.ram = Math.max(...rows.map((s) => s.ram || 0)) || null;
  t.tamam = rows.every((s) => s.tamam);
  return t;
}

function report(rows, checks, runs) {
  const o = ['# Ölçüm ayrıntısı', '', '```', table(rows), '```'];
  for (const [id, s] of rows) {
    const c = checks.get(id), j = SET.find((x) => x.id === id), r = runs.get(id);
    o.push('', `## ${id}: ${j.label}`, '');
    o.push(`- Dosya ${c.files}, satır ${c.lines}. Sınıf: ${c.classesMissing} kaynaksız, ${c.classesSyntax} sözdizimi hatalı, ${c.classesGaveUp} çözülemeyen metotlu, ${c.classesIncomplete} eksik metotlu.`);
    o.push(`- Metot: ${c.methodsGaveUp} çözülemedi, ${c.methodsMissing} kaynakta yok, ${c.methodsWithErrors} derleme hatalı.`);
    o.push(`- Bütün kaynaklar birlikte: ${c.projectOk}/${c.projectFiles} dosya temiz, ${c.projectErrors} hata.` + (c.unmeasurable ? ` Kitaplığı olmadığı için derlenmesi ölçülemeyen: ${c.unmeasurable} (örn. ${c.missingTypes.slice(0, 4).join(', ')}).` : ''));
    if (c.runLines != null) o.push(`- Davranış: ${c.runSame}/${c.runLines} satır aynı; ${c.runReplaced} sınıf derlenmediği (ya da metot adı Java'da yazılamadığı) için asıl haliyle çalıştı.` + (c.runStored != null ? ` Yalnız deobf sonrası sınıflarla: ${c.runStored}/${c.runLines}.` : ''));
    if (c.texts != null) o.push(`- Metin sabitleri: ${c.textsFound}/${c.texts} geri geldi.`);
    if (c.canaries != null) o.push(`- Bozuk girdilerdeki sağlam sınıflar: ${c.canariesFound}/${c.canaries} kurtarıldı.`);
    if (c.leftoverNames) o.push(`- Eşlenmemiş ara isim (class_123, m_123_ …): ${c.leftoverNames}.`);
    if (r) {
      o.push(`- Süre ${r.map((x) => seconds(x.ms)).join(', ')}; işlemci ${seconds(s.cpuMs)}; en yüksek RAM ${s.ram == null ? '–' : Math.round(s.ram) + ' MB'}; süreç ${r[0].processes ?? '–'}.`);
      o.push(`- Aşamalar: ${Object.entries(r[0].stages).map(([k, v]) => `${k} ${seconds(v)}`).join(', ')}.`);
      if (r[0].claims) o.push(`- Motorun kendi sayımı: ${JSON.stringify(r[0].claims)}.`);
      for (const w of [...r[0].errors.map((x) => 'HATA ' + x), ...r[0].warnings].slice(0, 12)) o.push(`- Motor: ${w.replace(/\s+/g, ' ').slice(0, 300)}`);
    }
    const list = (title, l, max = 40) => { if (l?.length) o.push('', `**${title}** (${l.length})`, '', ...l.slice(0, max).map((x) => '- `' + x.replace(/`/g, "'").slice(0, 400) + '`'), ...(l.length > max ? [`- … ${l.length - max} tane daha`] : [])); };
    list('Koşudan koşuya değişen kaynaklar', s.degisen);
    list('Sorunlu sınıflar', c.badClasses);
    list('Sorunlu metotlar', c.badMethods);
    list('Derlenmeyen sınıflar (hata sayısı)', c.notCompiled);
    list('Derleme hataları, türe göre', Object.entries(c.errorCodes).sort((a, b) => b[1] - a[1]).map(([k, v]) => `${v} × ${k}`));
    list('Derleme hataları', c.errorSamples);
    list('Farklı davranış', c.runDifferences);
    list('Kurtarılamayan sağlam sınıflar', c.lostCanaries);
    list('Geri gelmeyen metinler', c.lostTexts, 20);
  }
  return o.join('\n') + '\n';
}

// ---------------------------------------------------------------- akış

const resultFile = path.join(work, 'son.json');
prepare();
let runs = new Map(), env;
if (opt.yeniden) {
  if (!fs.existsSync(resultFile)) fail('Yeniden puanlanacak koşu yok.');
  const last = JSON.parse(fs.readFileSync(resultFile, 'utf8'));
  runs = new Map(Object.entries(last.kosular));
  env = last.ortam;
  opt.tekrar = Math.max(...[...runs.values()].map((r) => r.length));
  for (const j of [...jobs]) if (!runs.has(j.id)) jobs.splice(jobs.indexOf(j), 1);
} else {
  const absent = prepareCache();
  if (absent.length && jobs.some((j) => ['fabric', 'forge'].includes(j.id))) console.log(`Not: ${absent.length} eşleme dosyası önbellekte yok, motor ilk koşuda indirecek; o koşunun süresi geçerli değil.`);
  for (const t of traps) if (fs.existsSync(t) && !t.startsWith(outputs)) fail(`Tuzak denetimi için bu dosya olmamalı: ${t}`);
  fs.rmSync(outputs, { recursive: true, force: true });
  const git = (...a) => { const r = spawnSync('git', a, { cwd: root, encoding: 'utf8', windowsHide: true }); return r.status === 0 ? r.stdout.trim() : ''; };
  env = {
    tarih: new Date().toISOString().slice(0, 10), surum: git('rev-parse', '--short', 'HEAD') + (git('status', '--porcelain', '--', 'engine/src', 'engine/lib', 'engine/legacy') ? '+değişiklik' : ''), motor: sha(enginePaths.jar).slice(0, 16),
    java: (run(engineJava, ['-version']).match(/version "([^"]+)"/) || [])[1], javac: run(tool('javac'), ['-version']).trim().replace('javac ', ''), heap: opt.heap, cekirdek: os.cpus().length, ramGb: Math.round(os.totalmem() / 1024 ** 3), tekrar: opt.tekrar,
  };
  console.log(`Motor ${path.relative(root, enginePaths.jar)} (${env.motor}), Java ${env.java}, yığın ${env.heap}, ${env.cekirdek} iş parçacığı. ${jobs.length} jar, ${opt.tekrar > 1 ? opt.tekrar + ' koşu' : 'bir koşu'}, teker teker.`);
  const probe = await watcher();
  // koşular iç içe: bilgisayarın yavaşladığı bir an tek bir jar'a denk gelmesin
  for (let pass = 1; pass <= opt.tekrar; pass++) {
    for (const j of jobs) {
      if (pass > (j.enCok || opt.tekrar)) continue;
      if (tty) process.stdout.write(`\r\x1b[K${pass}/${opt.tekrar} ${j.id} …`);
      const r = await decompile(j, pass, probe);
      runs.set(j.id, [...(runs.get(j.id) || []), r]);
      if (!r.ok) console.log(`${tty ? '\r\x1b[K' : ''}${j.id}: motor bitiremedi (çıkış ${r.exit}${r.timeout ? ', süre sınırı' : ''}) ${r.errors.join(' ')}`);
    }
  }
  probe.close();
  if (tty) process.stdout.write('\r\x1b[K');
}

for (const j of jobs) j.sha = sha(j.file).slice(0, 16);
const checks = check();
const rows = jobs.map((j) => {
  const s = summary(j, runs.get(j.id), checks.get(j.id));
  if (runs.get(j.id).length > 1) s.degisen = differences(j);
  return [j.id, s];
});
const escaped = traps.filter((t) => fs.existsSync(t));

const saved = fs.existsSync(baselineFile) ? JSON.parse(fs.readFileSync(baselineFile, 'utf8')) : null;
const before = saved?.sonuclar;
const shown = [...rows];
if (rows.length > 1) shown.push(['TOPLAM', total(rows.map((r) => r[1]))]);
const common = before && rows.every(([id]) => before[id]) ? { ...before, TOPLAM: total(rows.map(([id]) => before[id])) } : before;
console.log('\n' + table(shown, common));

const notes = [];
for (const [id, s] of rows) {
  const c = [];
  if (s.metinToplam) c.push(`metin sabiti ${s.metin}/${s.metinToplam}`);
  if (s.deobfDavranis != null) c.push(`deobf sonrası sınıflarla aynı davranış ${s.deobfDavranis}/${s.davranisToplam}`);
  if (s.kanaryaToplam) c.push(`bozuk girdilerden kurtarılan ${s.kanarya}/${s.kanaryaToplam}`);
  if (s.araIsim) c.push(`çevrilmemiş ara isim (class_123, m_123_ …) ${s.araIsim}`);
  if (s.olculemez) c.push(`derlenmesi ölçülemeyen ${s.olculemez}`);
  if (s.degisen?.length) c.push(`koşudan koşuya değişen kaynak ${s.degisen.length}`);
  if (c.length) notes.push(`${id}: ${c.join(', ')}`);
  if (before?.[id] && before[id].jar !== s.jar) notes.push(paint(33, `${id}: jar tabandakinden farklı, karşılaştırma geçersiz`));
}
if (escaped.length) notes.push(paint(31, `ÇIKTI KLASÖRÜNÜN DIŞINA YAZILDI: ${escaped.join(', ')}`));
if (saved) for (const k of ['java', 'javac', 'heap', 'cekirdek', 'ramGb']) if (saved.ortam[k] !== env[k]) notes.push(paint(33, `ortam tabandan farklı: ${k} ${saved.ortam[k]} → ${env[k]}; süre ve RAM karşılaştırılamaz`));
console.log((notes.length ? '\n' + notes.join('\n') + '\n' : '') + (saved ? `\nTaban: ${saved.ortam.tarih}, ${saved.ortam.surum}. Ok işareti olmayan değer değişmedi ya da fark ölçüm gürültüsü içinde.` : '\nTaban yok; kaydetmek için: node bench/run.mjs --tam --tekrar 3 --kaydet'));

fs.writeFileSync(resultFile, JSON.stringify({ ortam: env, sonuclar: Object.fromEntries(rows), kosular: Object.fromEntries(runs) }, null, 1));
fs.writeFileSync(path.join(work, 'rapor.md'), report(rows, checks, runs));
console.log('Ayrıntı: bench/work/rapor.md');

if (opt.kaydet) {
  const keep = Object.fromEntries(rows.map(([id, s]) => {
    const { degisen, ...rest } = s;
    const c = checks.get(id);
    return [id, { ...rest, ...(degisen ? { degisen: degisen.length } : {}), ...(SET.find((j) => j.id === id).local ? {} : { derlenmeyen: c.notCompiled.map((x) => x.replace(/ \(\d+\)$/, '')), sorunlu: c.badClasses.map((x) => x.split(':')[0]) }) }];
  }));
  fs.writeFileSync(baselineFile, JSON.stringify({ ortam: env, sonuclar: keep }, null, 1) + '\n');
  console.log('Taban yazıldı: bench/baseline.json');
}
const worse = before ? rows.filter(([id, s]) => before[id] && before[id].jar === s.jar && COLUMNS.slice(0, 4).some((c) => direction(c, before[id], s) < 0)).map(([id]) => id) : [];
if (worse.length && !opt.kaydet) console.log(paint(31, `Kalitesi düşen: ${worse.join(', ')}`));
process.exitCode = escaped.length || (!opt.kaydet && (worse.length || rows.some(([, s]) => !s.tamam))) ? 1 : 0;
