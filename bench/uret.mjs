// bench/jars içindeki örnek jar'ları bench/fixtures kaynaklarından üretir. Normalde gerekmez: jar'lar depoda durur ki
// ölçümler yıllar sonra da aynı girdiyle yapılsın. Aynı kaynak aynı baytları verir; yalnız korumalı iki jar her seferinde değişir.
//
//   node bench/uret.mjs                    Kotlin ve korumalı jar'lar dışında hepsi
//   node bench/uret.mjs --kotlin <klasör>  bir Gradle dağıtımının lib klasörü; içindeki Kotlin derleyicisi kullanılır
//   node bench/uret.mjs --koru             korumalı jar'ları da baştan üret (taban geçersiz olur)
//
// JDK 21+ (JAVA_HOME) ve uygulamanın eşleme önbelleği gerekir (uygulamada bir 1.20.1 ve bir 1.21.1 modu açmak yeter).
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const bench = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(bench, '..');
const out = path.join(bench, 'work', 'tools');
const libs = ['asm-9.11.1', 'asm-tree-9.11.1', 'asm-commons-9.11.1', 'gson-2.13.2'].map((n) => path.join(root, 'engine', 'lib', n + '.jar'));
const tool = (n) => (process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', n) : n);
const cache = path.join(process.env.APPDATA || path.join(os.homedir(), '.config'), 'jarglass', 'cache');

function run(cmd, args) {
  const r = spawnSync(cmd, args, { stdio: 'inherit', windowsHide: true });
  if (r.status !== 0) process.exit(r.status ?? 1);
}

fs.rmSync(out, { recursive: true, force: true });
fs.mkdirSync(out, { recursive: true });
const tools = path.join(bench, 'tools');
run(tool('javac'), ['-nowarn', '-encoding', 'UTF-8', '-cp', libs.join(path.delimiter), '-d', out, ...fs.readdirSync(tools).filter((f) => f.endsWith('.java')).map((f) => path.join(tools, f))]);
run(tool('java'), ['-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', [out, ...libs].join(path.delimiter), 'Fixtures', bench, cache, path.join(root, 'engine', 'build', 'engine.jar'), ...process.argv.slice(2)]);
