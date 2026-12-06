// Dev-only visual walkthrough: JARGLASS_DEMO=<jar path> JARGLASS_DEMO_OUT=<dir> npx electron .
// Optional: JARGLASS_DEMO_SKIPLIBS=1 (skip bundled libraries for this run only), JARGLASS_DEMO_OPEN=<relative file to open>
const fs = require('node:fs');
const path = require('node:path');

module.exports = function demo(win, app) {
  const jar = process.env.JARGLASS_DEMO;
  const outDir = process.env.JARGLASS_DEMO_OUT;
  const wc = win.webContents;
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const js = (code) => wc.executeJavaScript(code, true);
  const shot = async (name) => {
    const img = await wc.capturePage();
    fs.writeFileSync(path.join(outDir, name + '.png'), img.toPNG());
    console.log('[demo] shot', name);
  };
  const errors = [];
  wc.on('console-message', (_e, level, message) => { if (level >= 2) errors.push(message); });
  if (process.env.JARGLASS_DEMO_UI) {
    // UI-only walkthrough: animation frames + settings panel, then quit
    wc.once('did-finish-load', async () => {
      try {
        await sleep(120);
        await shot('ui-0-boot-mid');
        await sleep(1400);
        await shot('ui-1-home');
        await js(`go('settings'); 0`);
        await sleep(90);
        await shot('ui-2-settings-mid');
        await sleep(1200);
        await shot('ui-3-settings');
        await js(`document.querySelector('#segAnim button[data-v="1.6"]').click(); 0`);
        await sleep(400);
        const v = await js(`getComputedStyle(document.documentElement).getPropertyValue('--anim') + ' ' + state.settings.animSpeed`);
        console.log('[demo] anim after slow preset:', v);
        await js(`document.querySelector('#segAnim button[data-v="0"]').click(); 0`);
        await sleep(300);
        console.log('[demo] anim off:', await js(`document.documentElement.dataset.anim`));
        await js(`document.querySelector('#segAnim button[data-v="1"]').click(); 0`);
        await sleep(300);
        await js(`go('history'); 0`);
        await sleep(1200);
        await shot('ui-4-history');
        console.log('[demo] console errors:', JSON.stringify(errors));
      } catch (e) {
        console.log('[demo] failed', e);
      }
      app.quit();
    });
    return;
  }
  if (process.env.JARGLASS_DEMO_POWERUP) {
    // Dev-only: capture the 10-bolt power-up transition (charge → white flash → reveal) that
    // plays when a decompile/protect job finishes. JARGLASS_DEMO_POWERUP=1 JARGLASS_DEMO=<jar> JARGLASS_DEMO_OUT=<dir>
    wc.once('did-finish-load', async () => {
      try {
        await sleep(800);
        await js(`addPaths(${JSON.stringify([jar])})`);
        for (let i = 0; i < 240; i++) { if (await js(`state.queue.every(q => q.status !== 'analyzing')`)) break; await sleep(250); }
        await sleep(300);
        await js('startRun(); 0');
        let fired = false;
        for (let i = 0; i < 1200 && !fired; i++) {
          if (await js(`!!document.getElementById('powerupOverlay')?.classList.contains('show')`)) fired = true;
          else await sleep(40);
        }
        console.log('[demo] overlay fired:', fired);
        if (process.env.JARGLASS_DEMO_SPARKPROBE) {
          await sleep(12400);
          const probe = await js(`(() => {
            const c = document.querySelector('.pu-canvas');
            if (!c) return 'no canvas';
            const ctx = c.getContext('2d');
            const d = ctx.getImageData(0, 0, c.width, c.height).data;
            let nonzero = 0, maxA = 0;
            for (let i = 3; i < d.length; i += 4) { if (d[i] > 0) nonzero++; if (d[i] > maxA) maxA = d[i]; }
            return JSON.stringify({ w: c.width, h: c.height, nonzeroAlphaPixels: nonzero, maxAlpha: maxA });
          })()`);
          console.log('[demo] spark canvas probe:', probe);
          await shot('spark-t12800');
          await sleep(150);
          await shot('spark-t12950');
          await sleep(200);
          await shot('spark-t13150');
          await sleep(300);
          await shot('spark-t13450');
          await sleep(500);
          await shot('spark-t13950');
        }
        for (let i = 0; i < 120; i++) { await shot("powerup-" + String(i).padStart(3, "0")); await sleep(150); }
        console.log('[demo] console errors:', JSON.stringify(errors));
      } catch (e) {
        console.log('[demo] failed', e);
      }
      app.quit();
    });
    return;
  }
  wc.once('did-finish-load', async () => {
    try {
      await sleep(800);
      await js(`addPaths(${JSON.stringify([jar])})`);
      for (let i = 0; i < 240; i++) { if (await js(`state.queue.every(q => q.status !== 'analyzing')`)) break; await sleep(250); }
      if (process.env.JARGLASS_DEMO_SKIPLIBS) await js(`state.settings.skipLibraries = true; renderSingle(state.queue[0]); 0`);
      await sleep(400);
      await shot('2-analysis');
      await js('startRun(); 0');
      const t0 = Date.now();
      // the UI must stay responsive: every probe below is a round trip into the renderer
      const marks = [4000, 25000, 60000];
      let mi = 0;
      for (let i = 0; i < 1800; i++) {
        const t = Date.now();
        const running = await js('!!state.running');
        const lag = Date.now() - t;
        if (lag > 500) console.log('[demo] renderer slow to answer:', lag, 'ms');
        if (mi < marks.length && Date.now() - t0 > marks[mi]) { await shot('3-running-' + marks[mi] / 1000 + 's'); mi++; }
        if (!running) break;
        await sleep(500);
      }
      console.log('[demo] finished after', Math.round((Date.now() - t0) / 1000), 's');
      await sleep(600);
      await shot('4-done');
      await js(`document.querySelector('#dOpenBrowser').click()`);
      await sleep(1500);
      const rel = process.env.JARGLASS_DEMO_OPEN;
      const file = await js(`(async () => {
        const all = await jg.walk(B.root);
        const want = ${JSON.stringify(rel || '')};
        const f = (want && all.find(x => x.endsWith(want))) || all.find(x => /mixin.*\\.java$/i.test(x)) || all.find(x => x.endsWith('.java'));
        const t = performance.now();
        await openFile(B.root + '\\\\' + f.split('/').join('\\\\'));
        return f + ' (' + Math.round(performance.now() - t) + ' ms)';
      })()`);
      console.log('[demo] opened', file);
      await sleep(900);
      await shot('5-browser');
      await js(`document.querySelector('#code').scrollTop = 40000; 0`);
      await sleep(500);
      await shot('5b-browser-scrolled');
      await js(`go('history')`);
      await sleep(700);
      await shot('6-history');
    } catch (e) {
      console.error('[demo] failed', e);
    }
    app.quit();
  });
};
