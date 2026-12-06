// Builds a self-protected engine.jar (15-layer JarProtector + watermark) for distribution.
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const engineJar = path.join(root, 'engine', 'build', 'engine.jar');
const protectedJar = path.join(root, 'engine', 'build', 'engine-protected.jar');
const javaHome = process.env.JAVA_HOME;
const javaBin = javaHome ? path.join(javaHome, 'bin', 'java') : 'java';

if (!fs.existsSync(engineJar)) {
  execFileSync(process.execPath, [path.join(root, 'scripts', 'build-engine.mjs')], { stdio: 'inherit' });
}

const cfg = {
  input: engineJar,
  output: protectedJar,
  layers: 15,
  encryptStrings: true,
  obfuscateNumbers: true,
  obfuscateFlow: true,
  addWatermark: true,
  watermarkText: 'Hayırdır aslanım bizi mi yicen?',
  // Only obfuscate JarGlass's own code. Bundled third-party libraries (Gson, ASM, CFR, Procyon,
  // JD-Core, Vineflower) are left untouched: mangling their bytecode broke reflection-heavy
  // internals (Gson's TypeAdapterFactory threw AbstractMethodError at runtime) and there's no
  // IP-protection reason to obfuscate already-public open-source libraries.
  protectPrefixes: ['com/jarglass/engine/'],
};
const b64 = Buffer.from(JSON.stringify(cfg), 'utf8').toString('base64');

console.log('JarGlass kendini 15 katmanla koruyor...');
execFileSync(javaBin, ['-Xmx4G', '-jar', engineJar, 'protect', b64], { stdio: 'inherit' });
fs.renameSync(protectedJar, engineJar);
console.log('OK → Korunmuş engine.jar hazır:', (fs.statSync(engineJar).size / 1048576).toFixed(1) + ' MB');
