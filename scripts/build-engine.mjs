// Builds engine/build/engine.jar (fat jar: our code + Vineflower + CFR + ASM + Gson).
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const engine = path.join(root, 'engine');
const lib = path.join(engine, 'lib');
const build = path.join(engine, 'build');
const classes = path.join(build, 'classes');
const fat = path.join(build, 'fat');
const javaHome = process.env.JAVA_HOME;
const bin = (t) => (javaHome ? path.join(javaHome, 'bin', t) : t);

fs.rmSync(build, { recursive: true, force: true });
fs.mkdirSync(classes, { recursive: true });
fs.mkdirSync(fat, { recursive: true });

const libs = fs.readdirSync(lib).filter((f) => f.endsWith('.jar')).map((f) => path.join(lib, f));
const sources = [];
(function walk(d) {
  for (const f of fs.readdirSync(d, { withFileTypes: true })) {
    const p = path.join(d, f.name);
    if (f.isDirectory()) walk(p);
    else if (f.name.endsWith('.java')) sources.push(p);
  }
})(path.join(engine, 'src'));

console.log(`javac: ${sources.length} kaynak dosya`);
execFileSync(bin('javac'), ['--release', '17', '-encoding', 'UTF-8', '-nowarn', '-cp', libs.join(path.delimiter), '-d', classes, ...sources], { stdio: 'inherit' });

const services = new Map();
for (const l of libs) {
  const tmp = path.join(build, 'x-' + path.basename(l, '.jar'));
  fs.mkdirSync(tmp, { recursive: true });
  execFileSync(bin('jar'), ['xf', l], { cwd: tmp });
  const walk = (d, rel = '') => {
    for (const f of fs.readdirSync(d, { withFileTypes: true })) {
      const r = rel ? rel + '/' + f.name : f.name;
      const p = path.join(d, f.name);
      if (f.isDirectory()) { walk(p, r); continue; }
      const up = r.toUpperCase();
      if (up === 'META-INF/MANIFEST.MF' || /^META-INF\/[^/]+\.(SF|RSA|DSA|EC)$/.test(up)) continue;
      if (r === 'module-info.class' || r.startsWith('META-INF/versions/')) continue;
      if (r.startsWith('META-INF/services/')) {
        services.set(r, (services.get(r) || '') + fs.readFileSync(p, 'utf8').trim() + '\n');
        continue;
      }
      const dest = path.join(fat, r);
      if (fs.existsSync(dest)) continue;
      fs.mkdirSync(path.dirname(dest), { recursive: true });
      fs.copyFileSync(p, dest);
    }
  };
  walk(tmp);
  fs.rmSync(tmp, { recursive: true, force: true });
}
for (const [r, content] of services) {
  const dest = path.join(fat, r);
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.writeFileSync(dest, content);
}
fs.cpSync(classes, fat, { recursive: true });

// A hung decompiler must be stoppable: every loop of theirs gets a check of the interrupt flag (see Interruptible.java).
const weave = (dir, ...packages) => execFileSync(bin('java'), ['-Dstdout.encoding=UTF-8', '-cp', [classes, ...libs].join(path.delimiter), 'com.jarglass.engine.Interruptible', dir, ...packages], { stdio: 'inherit' });
weave(fat, 'org/jetbrains/java/decompiler', 'org/benf/cfr', 'com/strobel', 'com/jarglass/engine', '-xcom/jarglass/engine/protect');

const out = path.join(build, 'engine.jar');
execFileSync(bin('jar'), ['--create', '--file', out, '--main-class', 'com.jarglass.engine.Main', '-C', fat, '.'], { stdio: 'inherit' });
fs.rmSync(fat, { recursive: true, force: true });
// Older Vineflower is run in its own JVM as a "donor" for methods the current release fails on.
const legacy = fs.readdirSync(path.join(engine, 'legacy')).find((f) => f.startsWith('vineflower-') && f.endsWith('.jar'));
if (legacy) {
  const tmp = path.join(build, 'x-legacy');
  const to = path.join(build, 'vineflower-legacy.jar');
  fs.mkdirSync(tmp, { recursive: true });
  execFileSync(bin('jar'), ['xf', path.join(engine, 'legacy', legacy)], { cwd: tmp });
  fs.cpSync(path.join(classes, 'com', 'jarglass', 'cancel'), path.join(tmp, 'com', 'jarglass', 'cancel'), { recursive: true });
  weave(tmp, 'org/jetbrains/java/decompiler');
  execFileSync(bin('jar'), ['--create', '--file', to, '--manifest', path.join(tmp, 'META-INF', 'MANIFEST.MF'), '-C', tmp, '.'], { stdio: 'inherit' });
  fs.rmSync(tmp, { recursive: true, force: true });
}
console.log('OK →', out, (fs.statSync(out).size / 1048576).toFixed(1) + ' MB', legacy ? '+ ' + legacy : '');
