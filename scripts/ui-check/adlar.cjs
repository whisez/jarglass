// Mod bilgisi ve elle yeniden adlandırma uçtan uca. JARGLASS_TEST_JAR: mixin ve giriş noktası olan bir mod.
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const work = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-ad-'));
module.exports = {
  settings: { theme: process.env.THEME || 'dark', outputMode: 'custom', outputDir: work, zip: false, mapping: 'none' },
  async run({ js, size, shot, sleep }) {
    await size(1366, 768);
    await sleep(1000);
    let bad = 0;
    const ok = (n, v, note = '') => { if (!v) bad++; console.log(v ? 'OK  ' : 'HATA', n, note); };
    const until = async (code, ms = 20000) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(80)) if (await js(code)) return true; return false; };
    await js(`addPaths([${JSON.stringify(process.env.JARGLASS_TEST_JAR)}]);0`);
    await until(`state.queue.length && state.queue.every((q) => q.status !== 'analyzing')`);
    ok('kartta ayrıntılar', await js(`document.querySelectorAll('#statsPanel details').length > 1`), await js(`[...document.querySelectorAll('#statsPanel summary')].map((x) => x.textContent).join(' | ')`));
    await js(`document.querySelectorAll('#statsPanel details').forEach((d) => { d.open = true; });document.querySelector('#statsPanel details').scrollIntoView();0`);
    await sleep(300);
    await shot('mod-karti');
    await js(`startRun();0`);
    ok('çıkarıldı', await until(`!state.running && state.queue[0].status === 'done'`, 90000));
    await js(`document.querySelector('#dOpenBrowser').click();0`);
    await until(`B.files && B.rows.length > 0`);
    await js(`document.querySelector('#btnModInfo').click();0`);
    ok('mod bilgisi', await until(`document.querySelectorAll('#miBody details').length > 0`));
    await js(`document.querySelectorAll('#miBody details').forEach((d) => { d.open = true; });0`);
    await sleep(300);
    await shot('mod-bilgisi');
    ok('mixin kaynağına gidiliyor', await js(`(() => { const li = [...document.querySelectorAll('#miBody .mi-go')].find((x) => x.dataset.file.endsWith('.java')); if (!li) return false; li.click(); return true; })()`) && await until(`B.text.length > 0`), await js(`B.tab?.rel`));
    await js(`(() => { const name = B.tab.rel.split('/').pop().replace('.java', ''); const line = B.text.split('\\n').findIndex((l) => new RegExp('(class|interface) ' + name).test(l)); B.caret = { line: line + 1, col: B.text.split('\\n')[line].indexOf(name) + 1, word: name }; renameAtCaret(); })();0`);
    ok('pencere açıldı', await until(`document.querySelector('#rnName')`));
    await sleep(300);
    await shot('ad-penceresi');
    const before = await js(`B.tab.rel`);
    const submit = () => js(`document.querySelector('#rnForm')?.requestSubmit();0`);
    await js(`document.querySelector('#rnName').value = 'Yeni Ad';0`);
    await submit();
    ok('geçersiz ad reddedildi', await until(`/geçerli/.test(document.querySelector('#rnNote').textContent)`), await js(`document.querySelector('#rnNote').textContent`));
    await js(`document.querySelector('#rnName').value = 'YeniAd';document.querySelector('#rnName').dispatchEvent(new Event('input'));0`);
    await submit();
    await until(`B.tab?.rel.endsWith('/YeniAd.java') || /Yine/.test(document.querySelector('#rnOk')?.textContent)`);
    if (await js(`/Yine/.test(document.querySelector('#rnOk')?.textContent || '')`)) await submit();
    ok('dosya yeni adıyla açık', await until(`B.tab?.rel.endsWith('/YeniAd.java') && B.text.includes('YeniAd')`), await js(`B.tab?.rel + ' ' + document.querySelector('#miBody').innerText`));
    await sleep(300);
    await shot('ad-degisti');
    await js(`undoRename();0`);
    ok('geri alındı', await until(`B.tab?.rel === ${JSON.stringify(before)} && B.text.length > 0`), await js(`B.tab?.rel`));
    console.log('SONUÇ', bad ? bad + ' hata' : 'temiz');
  },
};
