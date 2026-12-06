// Full protected release build: engine protection, JS obfuscation of the Electron app itself, then the
// installer. The app JS is restored to plain source afterward (success or failure) so the working tree
// is never left obfuscated.
import { spawnSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function run(cmd, args, useShell) {
  const r = spawnSync(cmd, args, { cwd: root, stdio: "inherit", shell: !!useShell });
  if (r.status !== 0) throw new Error(`${cmd} ${args.join(" ")} -> exit ${r.status}`);
}

run(process.execPath, ["scripts/build-engine.mjs"]);
run(process.execPath, ["scripts/protect-dist.mjs"]);
run(process.execPath, ["scripts/build-jre.mjs"]);
run(process.execPath, ["scripts/obfuscate-app.mjs"]);
try {
  run("npx", ["electron-builder", "--win", "nsis"], process.platform === "win32");
} finally {
  run(process.execPath, ["scripts/restore-app.mjs"]);
}
