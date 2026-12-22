// Bütün ekranların turu: ayarlar, çıkarma, sonuç, gezgin, analiz, geçmiş, kasa ve bozuk jar. Taşma, boş yazı ve konsol denetimi.
//   THEME=light|dark JARGLASS_TEST_JAR=mod.jar JARGLASS_VAULT_JAR=kasa.jar JARGLASS_BAD_JAR=bozuk.jar
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { app, dialog } = require('electron');

const { JARGLASS_TEST_JAR: JAR, JARGLASS_VAULT_JAR: VAULT, JARGLASS_BAD_JAR: BAD, THEME = 'dark' } = process.env;
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-check-'));

module.exports = {
  settings: { theme: THEME, outputMode: 'custom', outputDir: work, zip: false },
  async run({ js, size, shot, sleep, messages, wc }) {
    let bad = 0;
    const ok = (n, v, note = '') => { if (!v) bad++; console.log(v ? 'OK  ' : 'HATA', n, note); };
    const until = async (code, ms = 20000) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(80)) if (await js(code)) return true; return false; };
    const saved = () => JSON.parse(fs.readFileSync(path.join(app.getPath('userData'), 'settings.json'), 'utf8'));
    // Görünen her öğe pencerenin içinde mi, menü yazıları kesilmeden görünüyor mu?
    const look = async (name, at) => {
      for (const [w, h] of [[900, 600], [1320, 860]]) {
        await size(w, h);
        await sleep(250);
        if (at) await js(`document.querySelector('${at}').scrollIntoView({ block: 'start' });0`);
        await sleep(150);
        const over = await js(`(() => { const out = [];
          for (const e of document.querySelectorAll('.view.active *, .side *, .titlebar *')) {
            const r = e.getBoundingClientRect(); if (!r.width || !r.height || e.closest('svg, #code, .bg, #tree')) continue;
            let p = e.parentElement, cut = innerWidth;
            for (; p; p = p.parentElement) if (/auto|scroll|hidden/.test(getComputedStyle(p).overflowX)) { cut = p.getBoundingClientRect().right; break; }
            if (r.right > cut + 1 && !(p && /ellipsis/.test(getComputedStyle(p).textOverflow))) out.push((e.id || e.className || e.tagName) + ' ' + Math.round(r.right) + '>' + Math.round(cut));
          }
          for (const s of document.querySelectorAll('.nav-btn span')) if (!s.offsetWidth || s.scrollWidth > s.clientWidth + 1 && s.clientWidth) out.push('menü: ' + s.textContent);
          return out.slice(0, 6); })()`);
        ok(`${name} ${w}x${h} taşma yok`, !over.length, over.join(' | '));
        const lost = await js(`(() => {
          const moved = [...document.querySelectorAll('html, body, #app, #main, .view.active')].filter((e) => e.scrollTop).map((e) => 'kaydı: ' + (e.id || e.tagName));
          const cut = [...document.querySelectorAll('.view.active .done-grid > .panel')].filter((e) => e.scrollHeight > e.clientHeight + 2 && getComputedStyle(e).overflowY === 'visible').map(() => 'panel taştı');
          return [...moved, ...cut]; })()`);
        ok(`${name} ${w}x${h} dikey yerleşim`, !lost.length, lost.join(' | '));
        await shot(`${name}-${THEME}-${w}`);
      }
    };
    const extract = async (jar) => {
      await js(`state.queue=[];go('home');showHomeState();addPaths([${JSON.stringify(jar)}]);0`);
      await until(`state.queue.length && state.queue[0].status !== 'analyzing'`);
      if (await js(`state.queue[0].status`) !== 'ready') return;
      await js(`document.querySelector('#btnStart').click();0`);
      await until(`!state.running && ['done','error'].includes(state.queue[0].status)`, 60000);
      await sleep(400);
    };

    if (!wc.debugger.isAttached()) wc.debugger.attach('1.3');
    await wc.debugger.sendCommand('Emulation.setFocusEmulationEnabled', { enabled: true });
    await size(1320, 860);
    await until(`state.info`);
    await sleep(900);
    await look('ana');

    await js(`go('settings');0`);
    await sleep(400);
    await look('ayarlar');
    await js(`document.querySelector('#setSegHeap [data-v="4"]').focus();document.querySelector('#setSegHeap [data-v="4"]').click();0`);
    await sleep(300);
    ok('Java belleği kaydedildi', saved().heapGb === 4);
    ok('bellek düğmesinde odak kaldı', await js(`document.activeElement.dataset.v === '4'`));
    await js(`const kt=document.querySelector('#settings [data-toggle="kotlin"]');kt.focus();kt.click();0`);
    await sleep(300);
    ok('anahtar kaydedildi, odak kaldı', saved().kotlin === true && await js(`document.activeElement.dataset.toggle === 'kotlin'`));
    await js(`document.querySelector('[data-pass="calls"] .up').click();0`);
    await sleep(300);
    await js(`document.querySelector('[data-pass="vm"] input').click();0`);
    await sleep(300);
    const p = saved().deobfPasses;
    ok('adım sırası ve kapatma kaydedildi', p[0].id === 'calls' && p[1].id === 'vm' && !p[1].on);
    const top = `document.querySelector('#setPasses').getBoundingClientRect().top`;
    await js(`document.querySelector('#setPasses').scrollIntoView();0`);
    const was = await js(top);
    await js(`document.querySelector('[data-pass="fold"] input').click();0`);
    await sleep(400);
    ok('kaydedince sayfa kaymadı', Math.abs(await js(top) - was) < 2, `${was} -> ${await js(top)}`);
    await js(`document.querySelector('[data-pass="fold"] input').click();0`);
    await sleep(300);
    await look('adimlar', '#setPasses');
    await js(`saveSettings({ kotlin: false, heapGb: 0 });0`);
    await sleep(200);

    await extract(JAR);
    ok('bitince gezgin açıldı', await until(`currentView() === 'browser' && B.rows.length > 1`), await js(`currentView() + ' ' + state.queue[0].status + ' ' + (state.queue[0].error || '')`));
    await js(`openFile(B.root + sep(B.root) + (B.files.find((f) => f.endsWith('.java')) || '').split('/').join(sep(B.root)));0`);
    await sleep(700);
    await look('gezgin');
    await js(`go('home');0`);
    ok('sonuçta denetim satırı', await js(`!!document.querySelector('#dCompile')`), await js(`document.querySelector('#dCompile')?.textContent + ' ' + JSON.stringify(state.queue[0].result.compile)`));
    ok('sonuçta kapalı adım yazısı', await js(`document.querySelector('#homeDone').textContent.includes('1 adım ayarlardan kapatılmış')`));
    ok('rapor düğmesi var', await js(`!!document.querySelector('#dHtml')`));
    await look('sonuc');
    await look('sonuc-ozet', '#dCompile');
    await js(`document.querySelector('#dAudit')?.click();0`);
    await sleep(400);
    ok('kapalı adım "Bakılmadı"', await js(`document.querySelector('#homeReport').textContent.includes('Bakılmadı')`));
    await look('karsilastirma');

    await js(`document.querySelector('#passReset').click();0`);
    await sleep(300);
    ok('varsayılana dönüldü', saved().deobfPasses.every((x) => x.on) && saved().deobfPasses[0].id === 'vm');

    dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [JAR] });
    await js(`go('inventory');pickInventoryJar();0`);
    ok('JAR analizi doldu', await until(`!!state.inventory`));
    await sleep(400);
    await look('analiz');
    await js(`document.querySelector('#invPackages [data-special="manifest"]').focus();0`);
    wc.sendInputEvent({ type: 'keyDown', keyCode: 'Enter' });
    wc.sendInputEvent({ type: 'keyUp', keyCode: 'Enter' });
    await sleep(300);
    ok('analiz listesi klavyeyle', await js(`state.invFilter.special === 'manifest' && document.activeElement.dataset.special === 'manifest'`));

    if (VAULT) {
      await extract(VAULT);
      ok('kasa: gezgine atlamadı, uyarı var', await js(`currentView() === 'home' && !!document.querySelector('#homeDone .note.vault')`));
      await look('kasa');
    }
    if (BAD) {
      await extract(BAD);
      ok('bozuk jar açıklandı', await js(`state.queue[0].status === 'error'`), await js(`document.querySelector('#modCard').innerText`));
      await look('bozuk');
    }
    await js(`go('history');renderHistory();0`);
    await sleep(400);
    ok('geçmiş dolu', await js(`document.querySelectorAll('.h-card').length > 0`));
    await look('gecmis');
    ok('konsol temiz', !messages.length, messages.join(' | '));
    console.log(bad ? `${bad} HATA` : 'HEPSI TAMAM');
    if (bad) throw new Error(`${bad} denetim geçmedi`);
  },
};
