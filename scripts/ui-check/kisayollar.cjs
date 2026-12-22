// kisayollar, sahne durumlari, kalicilik, azaltilmis hareket
const fs=require('fs'),path=require('path');const {app}=require('electron');
const OUT=process.env.JARGLASS_TEST_SRC; // gson çıktı klasörü
module.exports={run:async({js,size,shot,sleep,wc})=>{
  const d=wc.debugger;d.attach('1.3');const foc=e=>d.sendCommand('Emulation.setFocusEmulationEnabled',{enabled:e});await foc(true);await size(1366,768);await sleep(1200);
  const key=async(k,mod=[])=>{wc.sendInputEvent({type:'keyDown',keyCode:k,modifiers:mod});wc.sendInputEvent({type:'keyUp',keyCode:k,modifiers:mod});await sleep(250)};
  const ok=(n,v)=>console.log(v?'OK  ':'HATA',n);
  const fr=async()=>{const a=await js('jgSceneStats.frames');await sleep(700);return await js('jgSceneStats.frames')-a};
  ok('bosta ciziyor',await fr()>20);
  await js(`window.dispatchEvent(new Event('blur'))`);ok('odak gidince durdu',await fr()===0);
  await js(`window.dispatchEvent(new Event('focus'))`);ok('odak gelince basladi',await fr()>20);
  await js(`saveSettings({scene3d:'off'})`);await sleep(300);ok('kapali: tuval yok',!await js(`document.querySelector('#sceneHost canvas')`)&&await fr()===0);
  await js(`go('settings')`);await sleep(200);
  await js(`document.querySelector('#segScene [data-v=low]').click()`);await sleep(600);ok('dusuk',await js('jgSceneStats.level')===1);
  ok('diske yazildi',JSON.parse(fs.readFileSync(path.join(app.getPath('userData'),'settings.json'))).scene3d==='low');
  await js(`document.querySelector('#segScene [data-v=high]').click()`);await sleep(500);ok('yuksek',await js('jgSceneStats.level')===3);
  await js(`document.querySelector('#segTheme [data-v=light]').click()`);await sleep(500);ok('acik tema',await js(`matchMedia('(prefers-color-scheme: light)').matches`));
  await js(`document.querySelector('#segTheme [data-v=dark]').click()`);await sleep(300);
  await js(`go('home')`);await size(1366,768);await d.sendCommand('Emulation.setEmulatedMedia',{features:[{name:'prefers-reduced-motion',value:'reduce'}]});await sleep(400);
  ok('azaltilmis hareket: kare yok',await fr()===0);await d.sendCommand('Emulation.setEmulatedMedia',{features:[]});await sleep(400);ok('normale dondu',await fr()>20);
  await js(`openBrowser(${JSON.stringify(OUT)},'gson')`);await sleep(1500);{const k=await fr();ok('kod ekraninda yari hizda '+k,k>5&&k<=40);}
  await key('P',['control']);ok('Ctrl+P',await js(`document.activeElement.id`)==='treeSearch');
  await key('F',['control','shift']);await js(`document.activeElement.value='registerTypeAdapter';document.activeElement.dispatchEvent(new Event('input'));0`);for(let i=0;i<40&&!await js(`document.querySelectorAll('#tree .res-item').length`);i++)await sleep(250);
  ok('Ctrl+Shift+F sonuc',await js(`document.querySelectorAll('#tree .res-item').length`)>0);await shot('tum-kaynakta-ara');
  await js(`document.querySelectorAll('#tree .res-item')[0].click()`);await sleep(600);ok('sonuctan satira gitti',await js(`!!document.querySelector('.l.at mark, .l.at')?.textContent.toLowerCase().includes('registertypeadapter')`));
  await key('F',['control']);ok('Ctrl+F',await js(`!document.querySelector('#findBar').hidden&&document.activeElement.id==='findInput'`));
  await js(`document.querySelector('#findInput').value='public';runFind(true)`);const c1=await js(`document.querySelector('#findCount').textContent`);await key('Return');const c2=await js(`document.querySelector('#findCount').textContent`);ok('Enter sonraki '+c1+' > '+c2,c1!==c2);
  await key('Escape');ok('Esc bulmayi kapatti',await js(`document.querySelector('#findBar').hidden`));
  await key('W',['control']);ok('Ctrl+W',await js(`B.current===null`)&&!wc.isDestroyed());
  await js(`window.__p=0;pickJars=()=>{window.__p++};0`);await key('O',['control']);ok('Ctrl+O',await js('__p')===1);
  await js(`go('home');addPaths(['C:\\\\yok\\\\bozuk.jar'])`);await sleep(1500);console.log('olmayan dosya:',await js(`document.querySelector('#toasts').innerText+' | '+document.querySelector('#modCard').innerText`));await shot('hata');
}};
