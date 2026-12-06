// Renders build/icon.png (512) + build/icon.ico (16..256) from an inline SVG using Electron offscreen rendering.
// Usage: npx electron scripts/make-icon.js
const { app, BrowserWindow, nativeImage } = require('electron');
const fs = require('node:fs');
const path = require('node:path');

const SVG = `<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="0 0 512 512">
<defs>
  <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
    <stop offset="0" stop-color="#55585f"/><stop offset=".5" stop-color="#2f3136"/><stop offset="1" stop-color="#1a1b1e"/>
  </linearGradient>
  <linearGradient id="gloss" x1="0" y1="0" x2="0" y2="1">
    <stop offset="0" stop-color="#ffffff" stop-opacity=".28"/><stop offset=".45" stop-color="#ffffff" stop-opacity=".04"/><stop offset="1" stop-color="#ffffff" stop-opacity="0"/>
  </linearGradient>
  <linearGradient id="silver" x1="0" y1="0" x2="1" y2="1">
    <stop offset="0" stop-color="#ffffff"/><stop offset=".55" stop-color="#d4d6db"/><stop offset="1" stop-color="#9a9da5"/>
  </linearGradient>
  <linearGradient id="glass" x1="0" y1="0" x2="0" y2="1">
    <stop offset="0" stop-color="#ffffff" stop-opacity=".30"/><stop offset="1" stop-color="#ffffff" stop-opacity=".08"/>
  </linearGradient>
  <filter id="sh" x="-20%" y="-20%" width="140%" height="140%"><feDropShadow dx="0" dy="10" stdDeviation="14" flood-color="#000" flood-opacity=".45"/></filter>
</defs>
<rect x="24" y="24" width="464" height="464" rx="110" fill="url(#bg)"/>
<rect x="24" y="24" width="464" height="464" rx="110" fill="url(#gloss)"/>
<rect x="25.5" y="25.5" width="461" height="461" rx="108.5" fill="none" stroke="#ffffff" stroke-opacity=".22" stroke-width="3"/>
<g filter="url(#sh)">
  <path d="M186 118h140v44l38 38v178a44 44 0 0 1-44 44H192a44 44 0 0 1-44-44V200l38-38z" fill="url(#glass)" stroke="url(#silver)" stroke-width="16" stroke-linejoin="round"/>
  <rect x="170" y="88" width="172" height="46" rx="14" fill="url(#silver)"/>
  <path d="M226 250l-40 46 40 46M286 250l40 46-40 46" fill="none" stroke="url(#silver)" stroke-width="22" stroke-linecap="round" stroke-linejoin="round"/>
</g>
</svg>`;

app.disableHardwareAcceleration();
app.whenReady().then(async () => {
  try {
  const win = new BrowserWindow({ width: 512, height: 512, show: false, transparent: true, frame: false, webPreferences: { offscreen: true } });
  let last = null;
  win.webContents.on('paint', (_e, _dirty, image) => { last = image; });
  win.webContents.setFrameRate(30);
  const html = `<html><body style="margin:0;background:transparent;overflow:hidden">${SVG}</body></html>`;
  await win.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(html));
  win.webContents.invalidate();
  await new Promise((r) => setTimeout(r, 800));
  if (!last) throw new Error('no paint');
  const img = last;
  const out = path.join(__dirname, '..', 'build');
  fs.mkdirSync(out, { recursive: true });
  const base = img.resize({ width: 512, height: 512, quality: 'best' });
  fs.writeFileSync(path.join(out, 'icon.png'), base.toPNG());
  const sizes = [256, 128, 64, 48, 32, 24, 16];
  const pngs = sizes.map((s) => base.resize({ width: s, height: s, quality: 'best' }).toPNG());
  // ICO container with PNG payloads
  const header = Buffer.alloc(6);
  header.writeUInt16LE(0, 0); header.writeUInt16LE(1, 2); header.writeUInt16LE(sizes.length, 4);
  const dir = Buffer.alloc(16 * sizes.length);
  let offset = 6 + dir.length;
  sizes.forEach((s, i) => {
    const o = i * 16;
    dir.writeUInt8(s >= 256 ? 0 : s, o); dir.writeUInt8(s >= 256 ? 0 : s, o + 1);
    dir.writeUInt8(0, o + 2); dir.writeUInt8(0, o + 3);
    dir.writeUInt16LE(1, o + 4); dir.writeUInt16LE(32, o + 6);
    dir.writeUInt32LE(pngs[i].length, o + 8); dir.writeUInt32LE(offset, o + 12);
    offset += pngs[i].length;
  });
  fs.writeFileSync(path.join(out, 'icon.ico'), Buffer.concat([header, dir, ...pngs]));
  console.log('icon written', nativeImage.createFromBuffer(base.toPNG()).getSize());
  } catch (e) { console.error(e); }
  app.quit();
});
