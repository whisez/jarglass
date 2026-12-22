'use strict';
// Geliştirici aracı: uygulamayı izole bir profil ile açar, bir senaryo dosyasını çalıştırır, kapatır.
//   npx electron scripts/ui-check/run.cjs <senaryo.cjs> <çıktı-klasörü>
// Gerçek ayarlara/geçmişe dokunmaz; o an çalan şarkıyı ekran görüntüsüne sokmaz.
const { app, ipcMain } = require('electron');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const args = process.argv.slice(process.argv.findIndex((a) => a.endsWith('run.cjs')) + 1).filter((a) => !a.startsWith('--'));
const scenario = require(path.resolve(args[0]));
const outDir = path.resolve(args[1] || '.');
fs.mkdirSync(outDir, { recursive: true });
const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'jarglass-ui-'));
app.setPath('userData', profile);
if (scenario.settings) fs.writeFileSync(path.join(profile, 'settings.json'), JSON.stringify(scenario.settings));

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let started = false;
// Senaryo takılırsa pencere açık kalmaz.
setTimeout(() => { console.log('ZAMAN ASIMI'); app.exit(2); }, Number(process.env.UI_TIMEOUT || 240) * 1000);
app.on('browser-window-created', (_e, win) => {
  if (started) return;
  started = true;
  const wc = win.webContents;
  const realSend = wc.send.bind(wc);
  wc.send = (ch, ...a) => (ch === 'media:state' ? undefined : realSend(ch, ...a));
  const messages = [];
  wc.on('console-message', (e) => { if (e.level === 'error' || e.level === 'warning') messages.push(`${e.level}: ${e.message}`); });
  wc.on('render-process-gone', (_ev, d) => { console.log('RENDERER GITTI', JSON.stringify(d)); });
  wc.once('did-finish-load', async () => {
    let code = 0;
    const dbg = wc.debugger;
    const ctx = {
      win, wc, outDir, sleep, messages, send: realSend,
      js: (code2) => wc.executeJavaScript(code2, true),
      // fiziksel piksel + Windows ölçeği -> CSS boyutu; gerçek DPI davranışının aynısı
      async size(pw, ph, scale = 1, extra = {}) {
        if (!dbg.isAttached()) dbg.attach('1.3');
        await dbg.sendCommand('Emulation.setDeviceMetricsOverride', { width: Math.round(pw / scale), height: Math.round(ph / scale), deviceScaleFactor: scale, mobile: false, ...extra });
        await sleep(250);
      },
      async shot(name) {
        if (!dbg.isAttached()) dbg.attach('1.3');
        const r = await dbg.sendCommand('Page.captureScreenshot', { format: 'png', fromSurface: true });
        fs.writeFileSync(path.join(outDir, name + '.png'), Buffer.from(r.data, 'base64'));
      },
    };
    try { await scenario.run(ctx); } catch (e) { console.log('SENARYO HATASI', e); code = 1; }
    console.log('KONSOL:', JSON.stringify(messages));
    // Pencere kapanınca uygulama 0 ile çıkardı; senaryonun sonucu kaybolmasın.
    app.once('will-quit', () => app.exit(code));
    setTimeout(() => app.exit(code), 900);
    win.close();
  });
});
require('../../electron/main.js');
ipcMain.removeHandler('media:last');
ipcMain.handle('media:last', () => null);
