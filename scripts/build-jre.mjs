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
  'java.base', 'java.compiler', 'java.sql', 'java.desktop', 'java.logging', 'java.management',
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
