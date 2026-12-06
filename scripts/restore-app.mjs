// Restores the plain-source electron/renderer JS that obfuscate-app.mjs backed up, so the working tree
// goes back to normal after packaging (dev mode, future edits, diffs all see the real source again).
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const backupDir = path.join(root, ".obf-backup");
const manifestPath = path.join(backupDir, "manifest.json");

if (!fs.existsSync(manifestPath)) {
  console.log("no .obf-backup/ manifest found, nothing to restore");
  process.exit(0);
}

const targets = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
for (const rel of targets) {
  const backupPath = path.join(backupDir, rel.replace(/[\\/]/g, "__"));
  const abs = path.join(root, rel);
  fs.copyFileSync(backupPath, abs);
  console.log(`restored: ${rel}`);
}

fs.rmSync(backupDir, { recursive: true, force: true });
console.log("OK -> original app source restored");
