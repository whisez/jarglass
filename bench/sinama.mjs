// Denetleyicinin kendi sınavı (npm run test:bench): motor hiç çalışmaz. Örnek programların özgün kaynakları "çıktı" diye
// verilince her ölçü tam çıkmalı; bilerek bozulmuş kopyalarda ise yalnız o bozukluk, doğru sayıyla bulunmalı.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const bench = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(bench, '..');
const dir = path.join(bench, 'work', 'sinama');
const J = (f) => path.join(bench, 'jars', f);
const libs = ['asm-9.11.1', 'asm-tree-9.11.1', 'asm-commons-9.11.1', 'gson-2.13.2'].map((n) => path.join(root, 'engine', 'lib', n + '.jar'));
const tool = (n) => (process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', n) : n);
const run = (cmd, args) => {
  const r = spawnSync(cmd, args, { encoding: 'utf8', windowsHide: true });
  if (r.status !== 0) { console.error(r.error?.message || r.stderr); process.exit(1); }
};

fs.rmSync(dir, { recursive: true, force: true });
const jobs = [], expectations = [];

/** @param change (dosya adı → metin) haritasını yerinde bozar */
function scenario(id, sources, job, expected, change = () => {}) {
  const files = new Map();
  for (const s of sources) {
    const from = path.join(bench, 'fixtures', s);
    for (const f of fs.readdirSync(from, { recursive: true })) if (String(f).endsWith('.java')) files.set(String(f).replace(/\\/g, '/'), fs.readFileSync(path.join(from, String(f)), 'utf8').replace(/\r\n/g, '\n'));
  }
  change(files);
  const output = path.join(dir, id);
  fs.mkdirSync(output, { recursive: true });
  for (const [f, text] of files) {
    const to = path.join(output, 'src/main/java', f);
    fs.mkdirSync(path.dirname(to), { recursive: true });
    fs.writeFileSync(to, text);
  }
  jobs.push({ id, output, reference: [], libraries: [], ...job });
  expectations.push(expected);
}

const swap = (file, from, to) => (files) => {
  const text = files.get(file);
  if (text.split(from).length !== 2) throw new Error(`${file}: "${from}" tam bir kez geçmeli`);
  files.set(file, text.replace(from, () => to));
};
const N = 'sample/plain/Numbers.java';
const plain = { input: J('duz.jar'), reference: [J('duz.jar')], run: true };
const clean = { classes: 21, classesOk: 21, methodsBad: 0, measurable: 21, recompiled: 21, errors: 0, projectErrors: 0, runLines: 116, runSame: 116, runReplaced: 0 };

scenario('temiz', ['plain'], { ...plain, texts: J('duz.jar') }, { ...clean, textsFound: (n) => n > 200, lostTexts: (l) => l.length <= 4 }); // en çok 4: javac'ın birleştirdiği sabitler ("a" + 1)
scenario('modern', ['modern'], { input: J('modern.jar'), reference: [J('modern.jar')], run: true }, { classes: 19, classesOk: 19, methodsBad: 0, recompiled: 19, projectErrors: 0, runLines: 91, runSame: 91 });
scenario('fabric', ['fabric', 'fabric-lib'], { input: J('fabric.jar'), reference: [J('ref/fabric.jar'), J('ref/rubylib.jar')], libraries: [J('ref/fabric-api.jar')] }, { classes: 22, classesOk: 22, methodsBad: 0, recompiled: 22, unmeasurable: 0, projectErrors: 0 });
scenario('forge', ['forge', 'forge-lib'], { input: J('forge.jar'), reference: [J('ref/forge.jar'), J('ref/forgelib.jar')], libraries: [J('ref/forge-api.jar')] }, { classes: 13, classesOk: 13, methodsBad: 0, recompiled: 13, unmeasurable: 0, projectErrors: 0 });

scenario('adi-degisen-metot', ['plain'], plain, { ...clean, classesOk: 20, classesIncomplete: 1, methodsMissing: 1, methodsBad: 1 }, (f) => f.set(N, f.get(N).replaceAll('compare(', 'karsilastir(')));
scenario('cozulemeyen-metot', ['plain'], plain, { classesOk: 20, classesGaveUp: 1, methodsGaveUp: 1, methodsBad: 1, recompiled: 21, runSame: (n) => n < 116 }, swap(N, 'int h = 0x811C9DC5;', "// $VF: Couldn't be decompiled\n        if (data != null) throw new IllegalStateException();\n        int h = 0;"));
scenario('isaret-metin-icinde', ['plain'], plain, clean, swap(N, 'private Numbers() {}', 'private Numbers() {}\n    static final String NOT = "$VF: Couldn\'t be decompiled /* Error */ ** GOTO", TIRNAK = "\\"// Byte code:";\n    static final char C = \'"\';'));
scenario('silinen-dosya', ['plain'], plain, { ...clean, classesOk: 20, classesMissing: 1, methodsMissing: 6, methodsBad: 6, measurable: 20, recompiled: 20, projectErrors: (n) => n > 0, runReplaced: 1 }, (f) => f.delete('sample/plain/Lz.java'));
scenario('tip-hatasi', ['plain'], plain, { ...clean, methodsWithErrors: 1, methodsBad: 1, recompiled: 20, errors: 1, projectErrors: 1, runReplaced: 1 }, swap(N, 'int h = 0x811C9DC5;', 'int h = "x";'));
scenario('sozdizimi-hatasi', ['plain'], plain, { ...clean, classesOk: 20, classesSyntax: 1, methodsBad: (n) => n > 5, recompiled: 20, errors: (n) => n > 0, projectErrors: (n) => n > 0, runReplaced: 1 }, (f) => f.set(N, f.get(N).trimEnd().slice(0, -1)));
scenario('degisen-davranis', ['plain'], plain, { ...clean, runSame: (n) => n < 116 && n > 100 }, swap(N, 'h *= 16777619;', 'h *= 16777618;'));
scenario('kanarya', ['plain'], { input: J('bozuk.jar'), reference: [J('duz.jar')], canaries: J('bozuk.txt') }, { classesOk: 21, canaries: 16, canariesFound: 1 }, (f) => f.set('broken/X.java', 'package broken; class X { String s = "kanarya: crc"; }'));
// "constructor-impl" Java'da yazılamaz; adı değişen sınıf, derlenmeyen komşularıyla karışık çalıştırılmamalı
scenario('yazilamayan-ad', [], { input: J('kotlin.jar'), reference: [J('kotlin.jar')], libraries: ['kotlin-stdlib-2.4.21.jar', 'annotations-24.0.1.jar'].map((f) => path.join(bench, 'lib', f)), run: true },
  { recompiled: 1, runLines: 68, runSame: 68 }, (f) => f.set('sample/kotlin/Meters.java', 'package sample.kotlin;\npublic final class Meters {\n    private final double v;\n    private Meters(double v) { this.v = v; }\n}\n'));
scenario('kapali-kasa', [], { input: J('kasa.jar'), program: J('duz.jar'), loader: true, texts: J('duz.jar'), run: true }, { classes: 21, classesOk: 0, classesMissing: 21, runSame: 0, runLines: 113, textsFound: 0 });

// motorun kendi sakladığı sınıflarla ölçme: adları kısaltılmış ve korumalı jar'lar böyle ölçülür
for (const [id, jar] of [['saklanan-siniflar', 'duz.jar'], ['korumali-siniflar', 'korumali.jar']]) {
  scenario(id, id === 'saklanan-siniflar' ? ['plain'] : [], { input: J(jar), program: J('duz.jar'), run: true },
    id === 'saklanan-siniflar' ? { ...clean, runStored: 116 } : { runLines: 113, runSame: 113, runStored: 113, classesOk: 0 });
  const store = path.join(dir, id, '.jarglass.d');
  fs.mkdirSync(store);
  fs.copyFileSync(J(jar), path.join(store, '0.jar'));
  fs.writeFileSync(path.join(dir, id, '.jarglass'), JSON.stringify({ units: [{ jar: '.jarglass.d/0.jar' }] }));
}

const classes = path.join(dir, 'tools');
fs.mkdirSync(classes, { recursive: true });
const tools = path.join(bench, 'tools');
run(tool('javac'), ['-nowarn', '-encoding', 'UTF-8', '-cp', libs.join(path.delimiter), '-d', classes, ...fs.readdirSync(tools).filter((f) => f.endsWith('.java')).map((f) => path.join(tools, f))]);
fs.writeFileSync(path.join(dir, 'isler.json'), JSON.stringify(jobs));
run(tool('java'), ['-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', [classes, ...libs].join(path.delimiter), 'Check', path.join(dir, 'isler.json'), path.join(dir, 'sonuc.json')]);

let bad = 0, checks = 0;
JSON.parse(fs.readFileSync(path.join(dir, 'sonuc.json'), 'utf8')).forEach((r, i) => {
  const wrong = Object.entries(expectations[i]).filter(([k, v]) => {
    checks++;
    return typeof v === 'function' ? !v(r[k]) : JSON.stringify(r[k]) !== JSON.stringify(v);
  });
  console.log(`${wrong.length ? 'HATA' : 'tamam'}  ${r.id}`);
  for (const [k, v] of wrong) console.log(`       ${k}: beklenen ${v}, bulunan ${JSON.stringify(r[k])}`);
  if (wrong.length) { bad++; for (const l of [...r.badClasses, ...r.badMethods, ...r.errorSamples, ...r.runDifferences].slice(0, 6)) console.log('         ' + l); }
});
console.log(`${jobs.length} senaryo, ${checks} kontrol, ${bad} hatalı senaryo`);
if (!bad) fs.rmSync(dir, { recursive: true, force: true });
process.exitCode = bad ? 1 : 0;
