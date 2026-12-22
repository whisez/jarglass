// docs/screenshots görüntülerini yeniler. Örnekler bench/jars'tandır; geçici klasör yolu görüntüde C:\Ornek diye görünür.
//   npx electron scripts/ui-check/run.cjs scripts/ui-check/belge.cjs docs/screenshots
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const jars = path.join(__dirname, '../../bench/jars');
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-check-'));

module.exports = {
  settings: { theme: 'dark', outputMode: 'custom', outputDir: work, zip: false, openBrowserOnDone: false },
  async run({ js, size, shot, sleep }) {
    const until = async (code, ms = 60000) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(60)) if (await js(code)) return; throw new Error('beklenen olmadı: ' + code); };
    const clean = async (name) => {
      await js(`(() => { const w = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT); while (w.nextNode()) w.currentNode.data = w.currentNode.data.replaceAll(${JSON.stringify(work)}, 'C:\\\\Ornek'); })()`);
      if (await js(`document.body.innerText.includes(${JSON.stringify(os.userInfo().username)})`)) throw new Error('görüntüde kullanıcı adı var: ' + name);
      await shot(name);
    };
    const add = async (name) => {
      fs.copyFileSync(path.join(jars, name), path.join(work, name));
      await js(`state.queue=[];go('home');addPaths([${JSON.stringify(path.join(work, name))}]);0`);
      await until(`state.queue.length && state.queue[0].status === 'ready'`);
    };
    await size(1320, 860);
    await clean('ui-0-boot-mid');
    await until(`state.info`);
    await sleep(1500);
    await clean('ui-1-home');
    await js(`saveSettings({ outputMode: 'next' }).then(() => go('settings'));0`);
    await sleep(60);
    await clean('ui-2-settings-mid');
    await sleep(1200);
    await clean('ui-3-settings');
    await js(`saveSettings({ outputMode: 'custom', mapping: 'none' });0`);
    for (const name of ['duz.jar', 'kotlin.jar', 'fabric.jar']) {
      await add(name);
      await js(`startRun();0`);
      await until(`!state.running && ['done', 'error'].includes(state.queue[0].status)`);
      console.log(name, await js(`state.queue[0].status + ' ' + (state.queue[0].error || '')`));
    }
    await js(`go('history');renderHistory();0`);
    await sleep(1200);
    await clean('ui-4-history');
    await add('duz.jar');
    await js(`document.querySelector('#btnOpenProtect').click();0`);
    await sleep(1200);
    await clean('protect-view');
    await js(`document.querySelector('#protRun').click();0`);
    await until(`!!document.querySelector('#protStatus .bar i')`);
    await sleep(700);
    await clean('protect-progress');
    await until(`!document.querySelector('#protRun').disabled`);
    await sleep(900);
    await clean('protect-done');
  },
};
