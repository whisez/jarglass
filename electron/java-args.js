// Which Java runs the engine and with which JVM flags. The app and the benchmark (bench/run.mjs) both use this
// file, so a measurement is always made with the flags the app really uses.
'use strict';
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

/** @param enginePaths {{jar: string, bundledJava: string, cdsArchive: string}} */
module.exports = (enginePaths) => {
  function findJava() {
    if (fs.existsSync(enginePaths.bundledJava)) return enginePaths.bundledJava;
    const exe = process.platform === 'win32' ? 'java.exe' : 'java';
    if (process.env.JAVA_HOME) {
      const p = path.join(process.env.JAVA_HOME, 'bin', exe);
      if (fs.existsSync(p)) return p;
    }
    return 'java';
  }

  /** @param wantedGb the user's own choice for long jobs, 0 = decide here */
  function heapArg(cmd, wantedGb = 0) {
    const totalGb = os.totalmem() / 1024 ** 3;
    const freeGb = os.freemem() / 1024 ** 3;
    if (cmd === 'analyze' || cmd === 'versions' || cmd === 'inventory' || cmd === 'bytecode') {
      const gb = Math.max(1, Math.min(3, Math.floor(Math.max(freeGb * 0.75, 2))));
      return `-Xmx${gb}g`;
    }
    if (wantedGb > 0) return `-Xmx${Math.max(1, Math.min(wantedGb, Math.floor(totalGb * 0.8) || 1))}g`;
    // Never ask Windows for more commit space than available free RAM + 2 GB headroom
    const byTotal = Math.floor(totalGb * 0.5);
    const byFree = Math.max(2, Math.floor(freeGb + 2));
    const gb = Math.max(2, Math.min(8, byTotal, byFree));
    return `-Xmx${gb}g`;
  }

  // Commands that run a quick, one-shot inspection and exit in well under a second of CPU work:
  // for these the JVM never runs long enough to benefit from C2's extra optimization passes, so
  // capping tiered compilation at C1 removes pure warm-up overhead without changing any output
  // (same bytecode semantics, just compiled less aggressively) and shortens process startup.
  const SHORT_LIVED_COMMANDS = new Set(['analyze', 'inventory', 'bytecode', 'versions', 'mapping', 'scan', 'source-bytecode', 'source-engine', 'usages', 'diff', 'diff-class']);

  /** Java, komut satırını sistemin kod sayfasıyla okur: oradan geçmeyecek dosya ve sınıf adları kodlanarak verilir (Main.argument). */
  const encoded = (a) => (/^[\x20-\x7e]*$/.test(a) && !a.startsWith('b64:') ? a : 'b64:' + Buffer.from(a, 'utf8').toString('base64'));

  function engineArgs(extra, heapOverride, javaBin) {
    const heap = heapOverride || heapArg(extra[0]);
    const flags = [
      heap,
      '-Xms128m',
      // Explicit (matches the JVM default already, but pins it so a future JDK/config change can't
      // silently disable CDS for us): reuses the JDK's prelinked class-data archive to skip class
      // parsing/verification work on every cold start.
      '-Xshare:auto',
      '-XX:+UseG1GC',
      '-XX:MaxHeapFreeRatio=30',
      '-XX:MinHeapFreeRatio=15',
      '-XX:SoftRefLRUPolicyMSPerMB=0',
      '-XX:+ExitOnOutOfMemoryError',
      '-Dfile.encoding=UTF-8',
      '-Dstdout.encoding=UTF-8',
      '-Xss4m', // deeply nested code overflows the default stack of the decompilers' worker threads
      `-Djarglass.parent=${process.pid}`, // the engine ends itself when this process is gone
    ];
    // AppCDS: only when we are actually about to launch the exact bundled JRE the archive was built
    // against (never with a system JAVA_HOME fallback) and the file is really there. Measured effect on
    // that bundled JRE: ~220ms → ~170ms cold start (-XX:ArchiveClassesAtExit / -XX:SharedArchiveFile,
    // see scripts/build-jre.mjs). A missing or mismatched archive is not fatal either way — the JVM logs
    // one warning line to stderr and falls back to ordinary classloading — but we only ever pass the flag
    // when both conditions hold, so that path should not normally be hit.
    if (javaBin === enginePaths.bundledJava && fs.existsSync(enginePaths.cdsArchive)) {
      flags.push(`-XX:SharedArchiveFile=${enginePaths.cdsArchive}`);
    }
    if (SHORT_LIVED_COMMANDS.has(extra[0])) {
      // Stop at the C1 (client) compiler tier: these commands finish before C2's background
      // compilation would ever pay for itself, so skipping it only removes wasted compiler threads
      // and CPU contention during the JVM's brief lifetime — the interpreted/C1 bytecode behaves
      // identically, it is just not further optimized.
      flags.push('-XX:TieredStopAtLevel=1');
    }
    flags.push('-jar', enginePaths.jar, ...extra.map(encoded));
    return flags;
  }

  return { findJava, heapArg, engineArgs };
};
