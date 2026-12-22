// Obfuscates the Electron app's own JS (main process + renderer) in place before packaging, so the
// shipped app.asar contains no readable source. Originals are backed up to .obf-backup/ and restored
// by restore-app.mjs (run automatically at the end of `npm run dist:protected`).
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import JavaScriptObfuscator from "javascript-obfuscator";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const backupDir = path.join(root, ".obf-backup");

// index.html loads these as separate classic <script> tags sharing ONE global scope (no
// bundler, no modules). Obfuscating each independently gives each one its own internally-generated
// top-level helper (string-array pool/decoder, ...), and javascript-obfuscator places that helper
// at the OUTERMOST scope of its output regardless of how the input source was wrapped — wrapping
// each file in its own IIFE before obfuscation does NOT contain it. Two files' helpers can then
// collide at the shared global scope: whichever script runs last silently overwrites the earlier
// same-named helper, breaking everything downstream (this is exactly what made the whole UI
// unresponsive). The reliable fix is to concatenate all of them into one script and obfuscate that as
// a single unit, so there is only one of everything and nothing to collide with.
const RENDERER_BUNDLE_ORDER = ["renderer/highlight.js", "renderer/vlist.js", "renderer/jar-screens.js", "renderer/search.js", "renderer/explorer.js", "renderer/app.js", "renderer/media.js"];
const RENDERER_BUNDLE_INTO = "renderer/app.js"; // index.html keeps loading all of these <script> tags;
// the other ones become empty stubs so their tags are harmless no-ops.

const otherTargets = ["electron/main.js", "electron/preload.js", "electron/java-args.js", "electron/deobf-passes.js", "electron/engine-runner.js", "electron/code-index.js", "electron/code-worker.js"];

const options = {
  compact: true,
  controlFlowFlattening: false,
  deadCodeInjection: false,
  stringArray: true,
  stringArrayEncoding: ["rc4"],
  stringArrayThreshold: 1,
  splitStrings: false,
  identifierNamesGenerator: "mangled-shuffled",
  renameGlobals: false, // keep require()/module exports and DOM-referenced names intact
  selfDefending: false,
  disableConsoleOutput: false,
  numbersToExpressions: true,
  simplify: true,
  transformObjectKeys: true,
  unicodeEscapeSequence: false,
};

fs.rmSync(backupDir, { recursive: true, force: true });
fs.mkdirSync(backupDir, { recursive: true });

const allTargets = [...otherTargets, ...RENDERER_BUNDLE_ORDER];
for (const rel of allTargets) {
  const abs = path.join(root, rel);
  const src = fs.readFileSync(abs, "utf8");
  const backupPath = path.join(backupDir, rel.replace(/[\\/]/g, "__"));
  fs.writeFileSync(backupPath, src, "utf8");
}

for (const rel of otherTargets) {
  const abs = path.join(root, rel);
  const src = fs.readFileSync(path.join(backupDir, rel.replace(/[\\/]/g, "__")), "utf8");
  const result = JavaScriptObfuscator.obfuscate(src, options).getObfuscatedCode();
  fs.writeFileSync(abs, result, "utf8");
  console.log(`obfuscated: ${rel} (${src.length} -> ${result.length} bytes)`);
}

const bundleSrc = RENDERER_BUNDLE_ORDER
  .map((rel) => `// ---- ${rel} ----\n` + fs.readFileSync(path.join(backupDir, rel.replace(/[\\/]/g, "__")), "utf8"))
  .join("\n\n");
const bundleResult = JavaScriptObfuscator.obfuscate(bundleSrc, options).getObfuscatedCode();
fs.writeFileSync(path.join(root, RENDERER_BUNDLE_INTO), bundleResult, "utf8");
console.log(`obfuscated bundle -> ${RENDERER_BUNDLE_INTO} (${bundleSrc.length} -> ${bundleResult.length} bytes)`);

for (const rel of RENDERER_BUNDLE_ORDER) {
  if (rel === RENDERER_BUNDLE_INTO) continue;
  fs.writeFileSync(path.join(root, rel), "// bundled into app.js for this build\n", "utf8");
  console.log(`stubbed: ${rel}`);
}

fs.writeFileSync(path.join(backupDir, "manifest.json"), JSON.stringify(allTargets, null, 2));
console.log("OK -> app JS obfuscated, originals backed up to .obf-backup/");
