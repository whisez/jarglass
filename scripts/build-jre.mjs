// Creates build/jre: a trimmed Java runtime (jlink) bundled with the app so users need no Java install.
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, 'build', 'jre');
const javaHome = process.env.JAVA_HOME;
const jlink = javaHome ? path.join(javaHome, 'bin', 'jlink') : 'jlink';

// jdeps reports java.base, java.compiler, java.sql for the engine. The rest give the decompiler
// knowledge of common JDK APIs used by mods (include-runtime) and keep HTTPS/zip handling complete.
const modules = [
  'java.base', 'java.compiler', 'jdk.compiler', 'java.sql', 'java.desktop', 'java.logging', 'java.management',
  'java.naming', 'java.net.http', 'java.scripting', 'java.xml', 'java.instrument', 'java.prefs',
  'jdk.unsupported', 'jdk.zipfs', 'jdk.crypto.cryptoki', 'jdk.charsets',
];

fs.rmSync(out, { recursive: true, force: true });
fs.mkdirSync(path.dirname(out), { recursive: true });
console.log('jlink →', out);
execFileSync(jlink, [
  '--add-modules', modules.join(','),
  '--strip-debug', '--no-man-pages', '--no-header-files',
  '--compress', 'zip-6',
  '--output', out,
], { stdio: 'inherit' });

let size = 0;
(function walk(d) { for (const f of fs.readdirSync(d, { withFileTypes: true })) { const p = path.join(d, f.name); if (f.isDirectory()) walk(p); else size += fs.statSync(p).size; } })(out);
console.log('JRE hazır:', (size / 1048576).toFixed(1), 'MB');

// AppCDS: jlink'in ürettiği özel runtime imajında varsayılan temel CDS arşivi (classes.jsa) yok — bu
// yüzden dinamik arşiv (ArchiveClassesAtExit) "base CDS archive is not loaded" diyerek sessizce atlanır.
// Önce -Xshare:dump ile temel arşivi üretiyoruz, sonra engine.jar'ın en sık kullanılan komutuyla (analyze)
// gerçek bir çalıştırma yaparak üstüne bir dinamik arşiv (engine.jsa) katıyoruz. Bu sadece JVM soğuk
// başlangıcını hızlandırır (ölçüldü: ~%20-30), davranışı DEĞİŞTİRMEZ: electron/main.js arşivi yalnızca
// aynı jlink runtime'ı ile birlikte ve dosya gerçekten varsa kullanıyor; eksik/uyumsuz bir arşiv JVM
// tarafından sessizce yok sayılır (sadece stderr'e düşen bir uyarı, main.js'in stdout JSON-ayrıştırıcısı
// zaten tanımadığı satırları atlıyor — hiçbir durumda çalışmayı bozmaz).
const javaBin = path.join(out, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
const engineJar = path.join(root, 'engine', 'build', 'engine.jar');
const warmupJar = path.join(root, 'engine', 'lib', 'gson-2.13.2.jar');
if (!fs.existsSync(engineJar) || !fs.existsSync(warmupJar)) {
  console.log('AppCDS atlandı: engine.jar henüz yok (önce "npm run engine" çalıştırılmalı).');
} else {
  try {
    execFileSync(javaBin, ['-Xshare:dump'], { stdio: 'inherit' });
    const archive = path.join(out, 'engine.jsa');
    fs.rmSync(archive, { force: true });
    execFileSync(javaBin, [
      '-Xmx1g', '-Xms128m',
      `-XX:ArchiveClassesAtExit=${archive}`,
      '-jar', engineJar, 'analyze', warmupJar,
    ], { stdio: 'inherit' });
    if (fs.existsSync(archive)) {
      console.log('AppCDS arşivi hazır:', archive, `(${(fs.statSync(archive).size / 1048576).toFixed(1)} MB)`);
    } else {
      console.log('AppCDS arşivi üretilemedi (dosya oluşmadı) — uygulama CDS olmadan normal çalışır.');
    }
  } catch (e) {
    console.log('AppCDS arşivi üretilemedi, atlanıyor (uygulama bundan etkilenmez):', e.message);
  }
}
