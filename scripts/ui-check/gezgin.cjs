// Kod gezgini uçtan uca: çıkar, ağaç, sekme, tanım, kullanım, geri/ileri, arama türleri, yan bölme, fark, iptal.
//   JARGLASS_TEST_JAR=gson.jar JARGLASS_TEST_JAR2=değişmiş-gson.jar JARGLASS_BIG_JAR=12-bin-sınıf.jar
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { JARGLASS_TEST_JAR: JAR, JARGLASS_TEST_JAR2: JAR2, JARGLASS_BIG_JAR: BIG, THEME } = process.env;
const PART = process.env.PART || 'gezgin';
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-check-'));

module.exports = {
  settings: { theme: THEME || 'dark', outputMode: 'custom', outputDir: work, zip: false, openBrowserOnDone: false },
  async run({ js, size, shot, sleep, wc }) {
    if (!wc.debugger.isAttached()) wc.debugger.attach('1.3');
    await wc.debugger.sendCommand('Emulation.setFocusEmulationEnabled', { enabled: true });
    await size(1366, 768);
    await sleep(1000);
    let bad = 0;
    const ok = (n, v, note = '') => { if (!v) bad++; console.log(v ? 'OK  ' : 'HATA', n, note); };
    const until = async (code, ms = 20000) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(60)) if (await js(code)) return true; return false; };
    const key = async (k, mod = []) => { wc.sendInputEvent({ type: 'keyDown', keyCode: k, modifiers: mod }); wc.sendInputEvent({ type: 'keyUp', keyCode: k, modifiers: mod }); await sleep(250); };
    const at = () => js(`B.tab ? B.tab.rel.split('/').pop() + ':' + B.tab.at : ''`);
    const search = async (kind, q) => { await js(`setSearchKind('${kind}');document.querySelector('#treeSearch').value=${JSON.stringify(q)};runSearch();0`); await until(`document.querySelector('#searchNote').textContent !== 'Aranıyor…'`); await sleep(60); return js(`document.querySelector('#searchNote').textContent + ' | ' + (document.querySelector('#tree .res-item')?.innerText || '').replace(/\\n/g, ' / ')`); };
    // gerçek fare tıklaması: satırdaki adın ortasına
    const clickWord = async (line, word, mod = [], button = 'left') => {
      const p = await js(`(()=>{B.view.goTo(${line});const l=document.querySelector('#code .l[data-l="${line}"]');const r=textRange(l.lastElementChild,l.lastElementChild.textContent.indexOf('${word}'),${word.length}).getBoundingClientRect();return {x:Math.round(r.x+r.width/2),y:Math.round(r.y+r.height/2)}})()`);
      const k = { x: p.x, y: p.y, button, clickCount: 1, modifiers: mod };
      wc.sendInputEvent({ type: 'mouseDown', ...k });
      wc.sendInputEvent({ type: 'mouseUp', ...k });
      await sleep(350);
    };
    const lineOf = (text) => js(`B.text.split('\\n').findIndex((l) => l.includes(${JSON.stringify(text)})) + 1`);
    const add = async (jar) => { await js(`state.queue=[];go('home');addPaths([${JSON.stringify(jar)}]);0`); await until(`state.queue.length && state.queue.every((q) => q.status !== 'analyzing')`); };

    if (PART === 'ek') {
      const { dialog } = require('electron');
      const { execFileSync } = require('node:child_process');
      const answer = (p) => { dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [p] }); dialog.showSaveDialog = async () => ({ canceled: false, filePath: p }); };
      const count = (d) => fs.readdirSync(d, { recursive: true, withFileTypes: true }).filter((e) => e.isFile()).length;

      await add(JAR);
      await js(`startRun();0`);
      await until(`!state.running && state.queue[0].status === 'done'`, 60000);
      await js(`document.querySelector('#dOpenBrowser').click();0`);
      await until(`B.rows.some((r) => r.pkg)`);
      const target = path.join(work, 'aktar');
      fs.mkdirSync(target);
      answer(target);
      const pkg = await js(`B.files.find((f) => f.endsWith('/stream/JsonReader.java')).replace(/\\/[^/]+$/, '')`);
      const want = await js(`B.files.filter((f) => f.startsWith(${JSON.stringify(pkg)} + '/')).length`);
      const r = await js(`jg.exportPath(B.root, ${JSON.stringify(pkg)})`);
      ok('paket dışa aktarıldı', r.files === want && count(target) === want, JSON.stringify({ ...r, path: undefined, diskte: count(target), beklenen: want }));
      const single = path.join(work, 'tek.java');
      answer(single);
      await js(`jg.exportPath(B.root, ${JSON.stringify(pkg)} + '/JsonReader.java')`);
      ok('tek dosya aynı içerikle aktarıldı', fs.existsSync(single) && fs.readFileSync(single, 'utf8') === await js(`jg.read(absOf(${JSON.stringify(pkg)} + '/JsonReader.java')).then((x) => x.text)`));
      await js(`state.queue=[];go('home');showHomeState();0`);
      ok('son projeler', await until(`document.querySelector('.recent')`));
      await js(`document.querySelector('.recent').click();0`);
      ok('son proje açıldı', await until(`currentView() === 'browser' && B.rows.length > 0`));

      answer(JAR);
      await js(`go('inventory');pickInventoryJar();0`);
      await until(`document.querySelector('#invDiff')`);
      answer(JAR2);
      await js(`document.querySelector('#invDiff').click();0`);
      ok('fark listesi', await until(`document.querySelector('.inv-cols.diff .badge')`), await js(`document.querySelector('#invCount').textContent`));
      await sleep(300);
      await shot('fark-liste');
      await js(`document.querySelector('.vl-row .inv-cols.diff').click();0`);
      ok('satır farkı', await until(`document.querySelector('#diffCode .l.add')`), await js(`document.querySelector('#diffMeta').textContent + ' · ' + document.querySelector('#diffCode .l.add')?.innerText`));
      await sleep(300);
      await shot('fark-satir');
      await js(`document.querySelector('#diffNext').click();0`);
      await sleep(200);
      ok('sonraki fark', await js(`[...document.querySelectorAll('#diffCode .l.at')].some((l) => l.matches('.del') && l.innerText.includes('serializeNulls'))`), await js(`document.querySelector('#diffMeta').textContent + ' ' + document.querySelector('#diffCode .l.at')?.innerText`));
      await key('Escape');
      ok('Esc farkı kapattı', !(await js(`document.querySelector('#diffOverlay').classList.contains('show')`)));

      // motor işin ortasında ölürse yazılanlar kaybolmamalı
      await add(BIG);
      await js(`startRun();0`);
      await until(`state.running && state.running.files > 200`, 40000);
      execFileSync('powershell', ['-NoProfile', '-Command', `Get-CimInstance Win32_Process -Filter "Name='java.exe' and ParentProcessId=${process.pid}" | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }`]);
      ok('çökme anlatıldı', await until(`!state.running && document.querySelector('#btnPartial')`, 15000), await js(`document.querySelector('#modCard').innerText.replace(/\\n/g, ' | ')`));
      await shot('cokme');
      await js(`document.querySelector('#btnPartial')?.click();0`);
      ok('yazılan kaynaklar açıldı', await until(`currentView() === 'browser' && B.files?.some((f) => f.endsWith('.java'))`), await js(`B.files?.length + ' dosya'`));
    } else if (PART === 'iptal') {
      await add(BIG);
      await js(`startRun();0`);
      ok('yazılan ve kalan dosya sayısı', await until(`/kaldı/.test(document.querySelector('#runCounts').textContent) && state.running.files > 200`, 40000), await js(`document.querySelector('#runCounts').innerText.replace(/\\n/g,' ') + ' | ' + document.querySelector('#ringEta').textContent`));
      await sleep(5000);
      console.log('    kalan süre:', await js(`document.querySelector('#runCounts').innerText.replace(/\\n/g,' ') + ' | ' + document.querySelector('#ringEta').textContent`));
      await shot('calisiyor');
      const temp = () => fs.readdirSync(os.tmpdir()).filter((f) => /^jarglass-\d/.test(f)).length;
      const before = temp();
      const t = Date.now();
      await js(`cancelRun();0`);
      ok('iptal bitti', await until(`!state.running`, 15000), Date.now() - t + ' ms');
      ok('yarım çıktı silindi', fs.readdirSync(work).length === 0, JSON.stringify(fs.readdirSync(work)));
      ok('geçici klasör silindi', temp() === before - 1);
      ok('yeniden başlatılabilir', await js(`state.queue[0].status === 'ready' && !document.querySelector('#btnStart').disabled`));
      await js(`jg.pickJars = 0; 0`);
      const inv = Date.now();
      await js(`(async()=>{const {result}=await jg.inventory(${JSON.stringify(BIG)});state.inventory={file:${JSON.stringify(BIG)},...result};state.invFilter={};go('inventory');renderInventorySummary();renderInventoryPackages();renderInventoryTable();})()`);
      ok('12 bin sınıf listede', await js(`document.querySelector('.inv-grid .vl-row').getAttribute('aria-setsize')`) === '12000', Date.now() - inv + ' ms');
      ok('DOM küçük kaldı', await js(`document.querySelectorAll('.inv-grid .vl-row').length`) < 90);
      await js(`document.querySelector('.inv-grid .vl').scrollTop = 1e9;0`);
      await sleep(200);
      ok('sona kaydı', (await js(`[...document.querySelectorAll('.inv-grid .vl-row')].pop().dataset.i`)) === '11999');
      await shot('envanter-buyuk');
    } else {
      await add(JAR);
      await js(`startRun();0`);
      ok('çıkarma bitti', await until(`!state.running && state.queue[0].status === 'done'`, 60000), await js(`JSON.stringify({sn: state.queue[0].result?.durationMs, kismi: state.queue[0].result?.failed})`));
      await sleep(400);
      await js(`document.querySelector('#dOpenBrowser').click();0`);
      ok('ağaç açıldı', await until(`B.rows.some((r) => r.pkg)`), await js(`B.rows.filter((r) => r.pkg).map((r) => r.name + ' ' + r.count).join()`));
      ok('gizli klasör görünmüyor', !(await js(`B.rows.some((r) => r.rel.includes('.jarglass'))`)));

      ok('dosya arama', (await search('file', 'Gson.java')).includes('Gson.java'));
      await js(`B.list.openHit(0);0`);
      await until(`B.view && B.tab.rel.endsWith('/Gson.java')`);
      const def = await lineOf('public JsonElement toJsonTree(Object src) {');
      await clickWord(def + 1, 'JsonNull', ['control']);
      ok('Ctrl+tık sınıfa götürdü', /^JsonNull\.java:/.test(await at()), await at());
      await key('Left', ['alt']);
      ok('geri', (await at()).startsWith('Gson.java'), await at());
      await key('Right', ['alt']);
      ok('ileri', (await at()).startsWith('JsonNull.java'), await at());
      await key('Left', ['alt']);
      const call = await lineOf('this.toJsonTree(src, src.getClass())') || await lineOf('toJsonTree(src, src.getClass())');
      await clickWord(call, 'toJsonTree');
      ok('tıklanan ad boyandı', await js(`CSS.highlights.get('jg-word')?.size > 0`));
      await key('F12');
      ok('F12 doğru aşırı yüklemeye gitti', await js(`B.text.split('\\n')[B.tab.at - 1]`).then((l) => l.includes('toJsonTree(Object src, Type')), await at());
      await clickWord(await js(`B.tab.at`), 'toJsonTree');
      await key('F12', ['shift']);
      ok('kullanımlar', await until(`/satır/.test(document.querySelector('#panelNote').textContent)`), await js(`document.querySelector('#panelTitle').textContent + ' ' + document.querySelector('#panelNote').textContent + ' ' + document.querySelector('#panelList .res-item')?.innerText`));
      await js(`toggleSide(true);0`);
      ok('bytecode bölmesi', await until(`B.side?.view && B.side.raw.length > 100`), await js(`document.querySelector('#sideMeta').textContent`));
      await sleep(400);
      await clickWord(await lineOf('public JsonElement toJsonTree(Object src) {'), 'toJsonTree');
      await sleep(300);
      ok('bytecode aynı metoda kaydı', (await js(`B.side.raw[B.side.at - 1]`)).includes('toJsonTree(Ljava/lang/Object;)'), await js(`B.side.raw[B.side.at - 1]`));
      await shot('yanyana');
      for (const m of ['cfr', 'procyon', 'jdcore', 'vineflower-legacy']) {
        await js(`document.querySelector('#sideMode').value='${m}';loadSide();0`);
        ok('motor ' + m, await until(`B.side.view && B.side.raw.length > 100`, 30000), await js(`document.querySelector('#sideMeta').textContent + ' · ' + (B.side.raw?.[B.side.at - 1] || document.querySelector('#sideCode').innerText).trim()`));
      }
      await key('Escape');
      ok('Esc paneli kapattı', await js(`document.querySelector('#panel').hidden`));
      await js(`toggleSide(false);0`);

      for (const [k, q, want] of [['class', 'jsonreader', 'JsonReader'], ['method', 'fromJson', 'fromJson('], ['field', 'NULL_KEY', ''], ['string', 'serializeNulls', 'Gson.java'], ['text', 'registerTypeAdapter', '.java:']]) { const r = await search(k, q); ok('arama ' + k, k === 'field' ? /bulunamadı|sonuç/.test(r) : r.includes(want), r); }
      await js(`S.regex=true;0`);
      ok('regex', /sonuç/.test(await search('method', '^get[A-Z]\\w+Or\\w*|^nextInt$')), await js(`document.querySelector('#searchNote').textContent`));
      ok('bozuk regex açıklandı', /geçersiz/.test(await search('text', '(abc')), await js(`document.querySelector('#searchNote').textContent`));
      const t0 = Date.now();
      await js(`setSearchKind('text');document.querySelector('#treeSearch').value='(\\\\w+\\\\s*)+$^x';runSearch();0`);
      await sleep(300);
      const alive = Date.now();
      await js('1');
      ok('ağır regex pencereyi dondurmadı', Date.now() - alive < 200, Date.now() - t0 + ' ms');
      await js(`S.regex=false;0`);
      ok('yeni arama eskisini kesti', /sonuç/.test(await search('method', 'fromJson')));
      await js(`B.list.openHit(0);0`);
      await sleep(500);
      ok('metot sonucundan satıra', (await js(`B.text.split('\\n')[B.tab.at - 1]`)).includes('fromJson('), await at());
      await shot('metot-arama');
      await clickWord(await js('B.tab.at'), 'fromJson', [], 'right');
      ok('sağ tık menüsü', !(await js(`document.querySelector('#menu').hidden`)), await js(`document.querySelector('#menu').innerText.replace(/\\n/g,' ')`));
      await shot('menu');
      await key('Escape');
      await js(`for (const n of ['JsonArray','JsonObject','JsonParser']) openFile(absOf(B.files.find((f) => f.endsWith('/' + n + '.java'))), 0, {pin: true});0`);
      await sleep(600);
      const n = await js('B.tabs.length');
      await key('W', ['control']);
      ok('Ctrl+W yalnız sekmeyi kapattı', (await js('B.tabs.length')) === n - 1 && !wc.isDestroyed(), n + ' → ' + (await js('B.tabs.length')));

      ok('dışarı erişim kapalı', JSON.stringify(await js(`(async()=>[await jg.read('C:/Windows/win.ini'), await jg.show('C:/Windows/notepad.exe'), await jg.open('C:/Windows/notepad.exe'), await jg.allow('C:/Windows'), await jg.addHistory({output:'C:/Windows'}), (await jg.exportPath(B.root,'../..')).error])()`)) === JSON.stringify([{ error: 'Erişim yok' }, false, 'not allowed', false, false, 'Geçersiz istek']));

      const inv = JSON.stringify(JAR);
      await js(`(async()=>{const {result}=await jg.inventory(${inv});state.inventory={file:${inv},...result};state.invFilter={};go('inventory');renderInventorySummary();const {result:d,error}=await jg.diff(${inv},${JSON.stringify(JAR2)});window.__d=error||d;})()`);
      const d = await js('window.__d');
      ok('sürüm farkı', d.added?.[0] === 'com/google/gson/YeniSinif' && d.removed?.[0] === 'com/google/gson/JsonNull' && d.changed?.length === 1 && d.changed[0].fieldsAdded.length === 1, JSON.stringify(d.changed));
    }
    await js(`go('home');state.queue=[];showHomeState();0`);
    await sleep(600);
    await shot('ana-' + PART);
    console.log(bad ? `SONUÇ: ${bad} HATA` : 'SONUÇ: hepsi geçti');
    fs.rmSync(work, { recursive: true, force: true });
  },
};
