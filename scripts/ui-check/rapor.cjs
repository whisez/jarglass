// Sonuç ekranındaki "Raporu aç" ve rapor.html: düğme yalnız sabit dosyayı açar, sayfa iki temada da okunur.
//   JARGLASS_TEST_JAR=mod.jar THEME=light|dark
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { shell, BrowserWindow } = require('electron');

const { JARGLASS_TEST_JAR: JAR, THEME = 'dark' } = process.env;
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-check-'));

module.exports = {
  settings: { theme: THEME, outputMode: 'custom', outputDir: work, zip: false, openBrowserOnDone: false },
  async run({ js, size, shot, sleep, outDir }) {
    await size(1366, 900);
    await sleep(1000);
    let bad = 0;
    const ok = (n, v, note = '') => { if (!v) bad++; console.log(v ? 'OK  ' : 'HATA', n, note); };
    const until = async (code, ms = 20000) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(100)) if (await js(code)) return true; return false; };
    const opened = [];
    shell.openPath = async (p) => { opened.push(p); return ''; };

    await js(`addPaths([${JSON.stringify(JAR)}]);0`);
    await until(`state.queue.length && state.queue.every((q) => q.status !== 'analyzing')`);
    await js(`startRun();0`);
    ok('çıkarma bitti', await until(`!state.running && state.queue[0].status === 'done'`, 170000));
    await until(`document.querySelector('#dHtml')`);
    await sleep(500);
    await js(`document.querySelector('#dHtml').scrollIntoView({ block: 'center' });0`);
    await sleep(300);
    await shot(`sonuc-${THEME}`);
    const root = fs.readdirSync(work, { withFileTypes: true }).filter((e) => e.isDirectory()).map((e) => path.join(work, e.name))[0];
    const file = path.join(root, 'rapor.html');
    await js(`document.querySelector('#dHtml').click();0`);
    await sleep(400);
    ok('düğme raporu açıyor', opened.length === 1 && path.resolve(opened[0]) === file);

    const refused = async (n, arg) => { const before = opened.length; const r = await js(`jg.report(${arg}).catch(() => 'hata')`); ok('açılmıyor: ' + n, r !== true && opened.length === before, String(r)); };
    const outside = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-check-'));
    fs.writeFileSync(path.join(outside, 'rapor.html'), 'x');
    fs.writeFileSync(path.join(outside, '.jarglass'), '{}');
    await refused('izin verilmemiş klasör', JSON.stringify(outside));
    await refused('dosyanın kendisi', JSON.stringify(file));
    await refused('çıktının alt klasörü', JSON.stringify(path.join(root, 'src')));
    await refused('üst klasör', JSON.stringify(root + '\\..'));
    await refused('boş', 'null');
    await refused('nesne', '{ a: 1 }');
    const kept = fs.readFileSync(file);
    fs.rmSync(file);
    await refused('rapor yok', JSON.stringify(root));
    fs.mkdirSync(file);
    await refused('aynı adda klasör', JSON.stringify(root));
    fs.rmdirSync(file);
    fs.writeFileSync(file, kept);

    // Raporun kendisi: ayrı pencerede, ağ kapalı
    for (const [name, w] of [['genis', 1280], ['dar', 420]]) {
      const page = new BrowserWindow({ width: w, height: 1000, webPreferences: { sandbox: true, contextIsolation: true, partition: 'rapor-' + name } });
      const asked = [], errors = [];
      page.webContents.session.webRequest.onBeforeRequest((d, cb) => { if (!/^(file|devtools|data):/.test(d.url)) asked.push(d.url); cb({}); });
      page.webContents.on('console-message', (e) => { if (e.level === 'error' || e.level === 'warning') errors.push(e.message); });
      await page.loadFile(file); // boş pencere hata ayıklayıcı komutlarına yanıt vermiyor
      page.webContents.debugger.attach('1.3');
      const cdp = (m, p) => page.webContents.debugger.sendCommand(m, p);
      await cdp('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value: THEME }] });
      await cdp('Emulation.setDeviceMetricsOverride', { width: w, height: 1000, deviceScaleFactor: 1, mobile: false });
      await sleep(300);
      const v = await page.webContents.executeJavaScript(`({ wide: document.documentElement.scrollWidth - innerWidth, bg: getComputedStyle(document.body).backgroundColor, h: document.documentElement.scrollHeight })`);
      ok(`rapor ${name}: ağ isteği ve hata yok`, !asked.length && !errors.length, JSON.stringify([asked, errors]));
      ok(`rapor ${name}: sayfa yana taşmıyor`, v.wide <= 0, JSON.stringify(v));
      await cdp('Emulation.setDeviceMetricsOverride', { width: w, height: Math.min(v.h, 3600), deviceScaleFactor: 1, mobile: false });
      await sleep(400);
      const r = await cdp('Page.captureScreenshot', { format: 'png' });
      fs.writeFileSync(path.join(outDir, `rapor-${THEME}-${name}.png`), Buffer.from(r.data, 'base64'));
      page.destroy();
    }
    console.log(bad ? `${bad} HATA` : 'HEPSİ OK');
    if (bad) throw new Error(bad + ' denetim başarısız');
  },
};
