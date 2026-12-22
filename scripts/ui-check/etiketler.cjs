// etiketler + kontrast + hızlı geçiş
const T=process.env.THEME||'dark';
const JAR=process.env.JARGLASS_TEST_JAR; // iptal edilecek kadar uzun süren, güvendiğin bir JAR
const V=['home','browser','inventory','benchmark','mapping','history','settings'];
const NAV=`(()=>{const side=document.querySelector('.side').getBoundingClientRect();const bad=[];for(const b of document.querySelectorAll('.nav-btn')){const s=b.querySelector('span'),i=b.querySelector('svg').getBoundingClientRect(),r=s.getBoundingClientRect(),c=getComputedStyle(s);
 const hit=document.elementFromPoint(r.left+r.width/2,r.top+r.height/2);
 if(c.display==='none'||c.visibility!=='visible'||+c.opacity<1||r.width<20||s.scrollWidth>s.clientWidth+1&&c.display!=='inline'||r.right>side.right||r.bottom>innerHeight||r.left<i.right||Math.abs((r.top+r.bottom)/2-(i.top+i.bottom)/2)>4||!b.contains(hit))bad.push(s.textContent)}
 if(document.documentElement.scrollWidth>innerWidth)bad.push('yatay tasma');const m=document.querySelector('#main');if(m.scrollWidth>m.clientWidth+1)bad.push('main tasma');return bad})()`;
module.exports={settings:{theme:T},run:async({js,size,shot,sleep,wc})=>{
  wc.debugger.attach('1.3');await wc.debugger.sendCommand('Emulation.setFocusEmulationEnabled',{enabled:true});await sleep(1000);
  let n=0,bad=0;
  const sweep=async tag=>{for(const [w,h] of [[1024,640],[1366,768],[1920,1080]])for(const s of [1,1.25,1.5]){await size(w,h,s);for(const v of V){await js(`go('${v}')`);await sleep(25);const b=await js(NAV);n+=7;if(b.length){bad+=b.length;console.log('KOTU',tag,w,h,s,v,b.join())}}
    if(tag==='bosta'&&w===1024){await js("go('home')");await sleep(400);await shot(T+'-home-1024@'+s*100);}}};
  await sweep('bosta');
  await js(`go('home');addPaths([${JSON.stringify(JAR)}])`);for(let i=0;i<60;i++){if(await js(`state.queue.length&&state.queue.every(q=>q.status!=='analyzing')`))break;await sleep(200);}
  await js('startRun();0');await sleep(1500);await sweep('calisirken');console.log('hala calisiyor:',await js('!!state.running'));
  await size(1024,640,1.5);await js("go('home')");await sleep(600);await shot(T+'-run-1024@150');
  console.log('etiket kontrolu',n,'kotu',bad);
  // ekran/etiket eslesmesi
  console.log(JSON.stringify(await js(`${JSON.stringify(V)}.map(v=>{go(v);return document.querySelector('.nav-btn.active span').textContent+'->'+document.querySelector('.view.active').id})`)));
  // kontrast: yazi gizlenip arkasindaki gercek pikseller okunur
  await size(1366,768);await js("go('home')");await sleep(500);
  const {nativeImage}=require('electron');
  const info=await js(`[...document.querySelectorAll('.nav-btn span')].map(s=>{const r=s.getBoundingClientRect();return{t:s.textContent,c:getComputedStyle(s).color,x:r.left|0,y:r.top|0,w:r.width|0,h:r.height|0}})`);
  await js(`document.querySelectorAll('.nav-btn span').forEach(s=>s.style.color='transparent')`);await sleep(400);
  const r=await wc.debugger.sendCommand('Page.captureScreenshot',{format:'png'});const im=nativeImage.createFromBuffer(Buffer.from(r.data,'base64'));const bmp=im.toBitmap(),W=im.getSize().width;
  const L=c=>{const f=c.map(v=>{v/=255;return v<=.03928?v/12.92:((v+.055)/1.055)**2.4});return .2126*f[0]+.7152*f[1]+.0722*f[2]};
  let min=99;for(const i of info){const fg=L(i.c.match(/[\d.]+/g).slice(0,3).map(Number));for(let y=i.y;y<i.y+i.h;y++)for(let x=i.x;x<i.x+i.w;x++){const o=(y*W+x)*4,bg=L([bmp[o+2],bmp[o+1],bmp[o]]);min=Math.min(min,(Math.max(fg,bg)+.05)/(Math.min(fg,bg)+.05))}}
  console.log('en dusuk menu kontrasti',min.toFixed(2));
  await js('cancelRun();0');await sleep(1500);console.log('iptal sonrasi running:',await js('!!state.running'));
}};
