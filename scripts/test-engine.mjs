// Compiles engine/src + engine/test together and runs the JUnit 5 regression suite with the console
// standalone launcher (no Maven/Gradle — consistent with this project's hand-rolled javac/node build).
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const engine = path.join(root, 'engine');
const lib = path.join(engine, 'lib');
const testLib = path.join(engine, 'test-lib');
const testSrc = path.join(engine, 'test');
const build = path.join(engine, 'build');
const testClasses = path.join(build, 'test-classes');
const javaHome = process.env.JAVA_HOME;
const bin = (t) => (javaHome ? path.join(javaHome, 'bin', t) : t);

if (!fs.existsSync(testSrc)) {
  console.log('engine/test yok, atlanıyor.');
  process.exit(0);
}
const junitJar = fs.readdirSync(testLib).find((f) => f.startsWith('junit-platform-console-standalone'));
if (!junitJar) {
  console.error('engine/test-lib içinde junit-platform-console-standalone-*.jar yok. İndirip tekrar deneyin.');
  process.exit(1);
}

fs.rmSync(testClasses, { recursive: true, force: true });
fs.mkdirSync(testClasses, { recursive: true });

const libs = [
  ...fs.readdirSync(lib).filter((f) => f.endsWith('.jar')).map((f) => path.join(lib, f)),
  path.join(testLib, junitJar),
];

const sources = [];
for (const dir of [path.join(engine, 'src'), testSrc]) {
  (function walk(d) {
    for (const f of fs.readdirSync(d, { withFileTypes: true })) {
      const p = path.join(d, f.name);
      if (f.isDirectory()) walk(p);
      else if (f.name.endsWith('.java')) sources.push(p);
    }
  })(dir);
}

console.log(`javac (test): ${sources.length} kaynak dosya`);
execFileSync(bin('javac'), ['--release', '17', '-encoding', 'UTF-8', '-nowarn', '-cp', libs.join(path.delimiter),
  '-d', testClasses, ...sources], { stdio: 'inherit' });

console.log('--- JUnit 5 ---');
// Windows'ta virüs tarayıcısı yeni yazılan dosyayı bir an kilitliyor ve JUnit, geçen testi klasörünü silemediği için
// başarısız sayıyordu. Geçici klasörler bu yüzden koşu bitince, burada ve tekrar denenerek silinir.
const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'jarglass-test-'));
let status = 0;
try {
  execFileSync(bin('java'), ['-Djava.io.tmpdir=' + temp, '-Djunit.jupiter.tempdir.cleanup.mode.default=NEVER', '-jar', path.join(testLib, junitJar),
    'execute',
    '--class-path', [testClasses, ...libs].join(path.delimiter),
    '--select-package', 'com.jarglass.engine',
    '--details', 'tree',
    '--fail-if-no-tests'],
    { stdio: 'inherit' });
  console.log('OK — tüm testler geçti.');
} catch (e) {
  console.error('Testler BAŞARISIZ (bkz. yukarıdaki JUnit çıktısı).');
  status = e.status || 1;
}
try {
  fs.rmSync(temp, { recursive: true, force: true, maxRetries: 20, retryDelay: 100 });
} catch (e) {
  console.error('Geçici klasör silinemedi: ' + e.message);
  status ||= 1;
}
process.exit(status);
