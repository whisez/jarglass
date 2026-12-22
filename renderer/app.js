'use strict';
/* global jg, Highlight */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const icon = (id, cls = '') => `<svg class="${cls}"><use href="#i-${id}"/></svg>`;
const sep = (p) => (p.includes('\\') ? '\\' : '/');
const dirname = (p) => p.slice(0, Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/')));
const basename = (p) => p.slice(Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/')) + 1);
const stripExt = (n) => n.replace(/\.(jar|zip|litemod)$/i, '');
const fmtNum = (n) => (n == null ? '—' : Number(n).toLocaleString('tr-TR'));
const fmtSize = (b) => (b > 1048576 ? (b / 1048576).toFixed(1) + ' MB' : b > 1024 ? Math.round(b / 1024) + ' KB' : b + ' B');
const fmtDur = (ms) => { const s = ms / 1000; return s < 60 ? s.toFixed(1) + ' sn' : Math.floor(s / 60) + ' dk ' + Math.round(s % 60) + ' sn'; };

// ======================================================================== arka plan sahnesi köprüsü
// scene.js (ES modülü) bu durumu okur; sahne kapalıyken ya da yüklenemezken çağrılar etkisizdir.
const sceneState = window.jgScene = { quality: 'high', view: 'home', home: 'homeEmpty', mode: 'idle', progress: 0, coding: false };
let sceneModeTimer = 0;
function setScene(patch, backToIdleMs = 0) {
  Object.assign(sceneState, patch);
  if (patch.mode) clearTimeout(sceneModeTimer);
  if (backToIdleMs) sceneModeTimer = setTimeout(() => setScene({ mode: 'idle' }), backToIdleMs);
  window.dispatchEvent(new Event('jg:scene'));
}

// ======================================================================== durum kartları ve hata açıklamaları

/** Boş / yükleniyor / hata ekranlarının ortak gövdesi. actions: [{id, label, icon, primary}] */
function stateHtml({ kind = '', ic = 'info', title, text = '', fix = '', actions = [] }) {
  return `${kind === 'loading' ? '<div class="spinner"></div>' : icon(kind === 'error' ? 'alert' : ic)}<h2>${esc(title)}</h2>
    ${text ? `<p>${esc(text)}</p>` : ''}${fix ? `<p class="fix">${esc(fix)}</p>` : ''}
    ${actions.length ? `<div class="btn-row">${actions.map((a) => `<button class="btn ${a.primary ? 'primary' : ''}" id="${a.id}">${a.icon ? icon(a.icon) : ''}${esc(a.label)}</button>`).join('')}</div>` : ''}`;
}
const stateCard = (o, cls = '') => `<div class="state glass ${o.kind || ''} ${cls}">${stateHtml(o)}</div>`;

/** Motor hatasını "ne oldu / ne yapmalı" ikilisine çevirir. Tanınmayan hata olduğu gibi gösterilir. */
const ERROR_HELP = [
  [/bellek yetmedi|outofmemory|heap space/i, 'Java belleği yetmedi', 'Ayarlar\'dan Java belleğini artır, diğer programları kapat ya da "İç içe JAR\'lar" seçeneğini kapat.'],
  [/boş bellek yok/i, 'Bilgisayarda boş bellek kalmadı', 'Diğer programları kapatıp yeniden dene ya da Ayarlar\'dan Java belleğini azalt.'],
  [/java çöktü/i, 'Java çöktü', 'Yeniden başlatıldı ama yine çöktü. Tekrarlarsa Ayarlar\'dan Java belleğini değiştirip dene.'],
  [/motor takıldı/i, 'İş ilerlemiyordu, durduruldu', 'Seçeneklerden koruma çözmeyi ya da "İç içe JAR\'lar"ı kapatıp yeniden dene.'],
  [/şifreli ya da bilinmeyen bir biçimde/i, 'Dosya şifreli görünüyor', 'Bu bir JAR değil. JarGlass anahtarı olmadan açamaz; elinde şifresiz JAR varsa onu ekle.'],
  [/bir jar değil: aslında/i, 'Bu dosya JAR değil', 'Uzantısı .jar olsa da içeriği başka türden. Arşivse önce aç, içindeki JAR\'ı ekle.'],
  [/geçerli bir jar|yapısı (?:okunamadı|bozuk)|boş$/i, 'Dosya okunamadı', 'Dosya bozuk, yarım inmiş ya da JAR/ZIP değil. Yeniden indirip dene.'],
  [/dosya bulunamadı|nosuchfile/i, 'Dosya artık yerinde değil', 'Taşınmış ya da silinmiş olabilir. Dosyayı yeniden seç.'],
  [/java bulunamadı|java başlatılamadı|java 17\+/i, 'Java çalıştırılamadı', 'JarGlass\'ı yeniden kur ya da Java 17 veya üstünü yükle.'],
  [/access is denied|accessdenied|erişim engellendi|eperm|eacces/i, 'Klasöre yazma izni yok', 'Seçeneklerden başka bir çıktı klasörü seç.'],
  [/no space left|yeterli alan yok|enospc/i, 'Diskte yer kalmadı', 'Yer aç ya da çıktı için başka bir disk seç.'],
  [/eşleme|unknownhost|connect|timed out|internet/i, 'Eşleme alınamadı', 'İnternet bağlantını ve yazdığın Minecraft sürümünü kontrol edip yeniden dene.'],
  [/beklenmedik şekilde kapandı/i, 'Motor beklenmedik şekilde kapandı', 'Yeniden dene. Tekrarlarsa günlükteki son satırlar sebebi gösterir.'],
];
function explainError(msg) {
  const raw = String(msg || 'Bilinmeyen hata');
  const hit = ERROR_HELP.find(([re]) => re.test(raw));
  return hit ? { title: hit[1], fix: hit[2], detail: raw } : { title: 'İşlem tamamlanamadı', fix: 'Yeniden dene. Sürerse aşağıdaki ayrıntıyı not al.', detail: raw };
}
const errorState = (msg, actions = []) => { const e = explainError(msg); return { kind: 'error', title: e.title, text: e.fix, fix: 'Ayrıntı: ' + e.detail, actions }; };
function toastError(msg, ms = 8000) {
  const e = explainError(msg);
  toast(e.title, 'err', ms, e.fix);
}

function setBusy(btn, on) {
  btn.disabled = on;
  btn.classList.toggle('loading', on);
  btn.setAttribute('aria-busy', String(on));
}

const state = {
  settings: null,
  queue: [],          // {id, path, name, status, analysis, error, result, mcVersion}
  running: null,      // {item, jobId, stage, stageStarted, startedAt, done:{}, frac}
  cancelRequested: false,
  versions: null,
  lastResults: [],
  inventory: null,    // JarInventory.Report of the last JAR opened via "JAR Analizi"
  bytecode: null,     // BytecodeInspector.Report of the class currently open in the bytecode modal
  benchmark: null,    // BenchmarkLab.Report of the last "Benchmark" run
};

const LOADERS = {
  fabric: 'Fabric', quilt: 'Quilt', forge: 'Forge', neoforge: 'NeoForge', legacyforge: 'Forge (Eski)',
  bukkit: 'Bukkit/Spigot', paper: 'Paper', bungee: 'BungeeCord', velocity: 'Velocity', minecraft: 'Minecraft', java: 'Java',
};

// ======================================================================== boot

(async function boot() {
  state.settings = await jg.getSettings();
  applyMotion(state.settings);
  bindNav();
  bindDrop();
  bindHome();
  bindBrowser();
  bindSearch();
  bindInventory();
  bindBenchmark();
  bindMapping();
  jg.onEvent(onEngineEvent);
  renderSettings();
  renderHistory();
  showHomeState();
  document.addEventListener('keydown', onKey);
  const info = state.info || (state.info = await jg.info());
  if (!info.engineExists) toast('Motor bulunamadı: ' + info.engine, 'err');
  else if (!info.javaVersion) toast('Java bulunamadı — Java 17+ kurulu olmalı', 'err');
})();

const SHORTCUTS = [
  ['Ctrl+O', 'JAR aç'], ['Ctrl+P', 'Dosya adıyla bul'], ['Ctrl+Shift+F', 'Tüm kaynaklarda ara'], ['Ctrl+F', 'Açık ekranda ara'],
  ['F12 / Ctrl+tık', 'Tanıma git'], ['Shift+F12', 'Kullanımlarını bul'], ['F2', 'Yeniden adlandır'], ['Alt+← / Alt+→', 'Geri / ileri'],
  ['Ctrl+B', 'Kaynak ve bytecode yan yana'], ['Ctrl+Tab', 'Sonraki sekme'], ['Ctrl+W', 'Sekmeyi kapat'], ['Esc', 'Kapat / iptal et'],
];
const currentView = () => $('.nav-btn.active').dataset.view;
let escArmed = 0;

function onKey(e) {
  if ((e.key === 'Enter' || e.key === ' ') && e.target.matches('#invPackages .node, .unit-row')) {
    e.preventDefault();
    const { pkg, special } = e.target.dataset;
    e.target.click();
    // paket listesi seçimde yeniden çizilir: odak aynı satıra döner
    if (!e.target.isConnected) $$('#invPackages .node').find((n) => n.dataset.pkg === pkg && n.dataset.special === special)?.focus();
    return;
  }
  if (explorerKey(e)) { e.preventDefault(); return; }
  const k = e.key.toLowerCase();
  if (e.ctrlKey && !e.altKey) {
    if (k === 'o') { e.preventDefault(); pickJars(); }
    else if (k === 'p') { e.preventDefault(); focusFileSearch(false); }
    else if (k === 'f' && e.shiftKey) { e.preventDefault(); focusFileSearch(true); }
    else if (k === 'f') {
      e.preventDefault();
      if (currentView() === 'inventory' && state.inventory) { $('#invSearch').focus(); $('#invSearch').select(); }
      else if (currentView() === 'browser') openFind();
    } else if (k === 'w') { e.preventDefault(); if (currentView() === 'browser') closeFile(); }
    return;
  }
  if (e.key !== 'Escape') return;
  // en üstteki katmandan başlayarak yalnız birini kapat
  if ($('#bcOverlay').classList.contains('show')) { closeBytecode(); return; }
  if ($('#miOverlay').classList.contains('show')) { closeDialog(); return; }
  if ($('#diffOverlay').classList.contains('show')) { closeDiffClass(); return; }
  if (!$('#themePop').hidden) { $('#themePop').hidden = true; $('#btnTheme').focus(); return; }
  if (currentView() === 'browser' && !$('#findBar').hidden) { closeFind(); return; }
  if (currentView() === 'browser' && !$('#panel').hidden) { closePanel(); return; }
  if (document.activeElement === $('#treeSearch') && $('#treeSearch').value) { $('#treeSearch').value = ''; runSearch(); return; }
  if (document.activeElement === $('#invSearch') && $('#invSearch').value) { $('#invSearch').value = ''; renderInventoryTable(); return; }
  if (state.running && !state.cancelRequested) {
    // uzun bir iş tek tuşla kaybolmasın
    if (Date.now() - escArmed < 2500) { escArmed = 0; cancelRun(); } else { escArmed = Date.now(); toast('İptal etmek için Esc\'e bir kez daha bas', 'info', 2400); }
  }
}

// ======================================================================== nav

function bindNav() {
  $$('.nav-btn').forEach((b) => b.addEventListener('click', () => go(b.dataset.view)));
  $('#beHome').addEventListener('click', () => { go('home'); pickJars(); });
  $('#beHistory').addEventListener('click', () => go('history'));
}
function go(view) {
  $$('.nav-btn').forEach((b) => {
    const on = b.dataset.view === view;
    b.classList.toggle('active', on);
    if (on) { b.setAttribute('aria-current', 'page'); $('#titleView').textContent = $('span', b).textContent; } else b.removeAttribute('aria-current');
  });
  $$('.view').forEach((v) => v.classList.toggle('active', v.id === 'view-' + view));
  if (view === 'history') renderHistory();
  if (view === 'settings') renderSettings();
  if (view === 'browser') $('#browserEmpty').classList.toggle('hidden', !!B.root), $('#browser').classList.toggle('hidden', !B.root);
  if (view === 'inventory') $('#invEmpty').classList.toggle('hidden', !!state.inventory), $('#invRoot').classList.toggle('hidden', !state.inventory);
  if (view === 'benchmark') $('#benchEmpty').classList.toggle('hidden', !!state.benchmark), $('#benchRoot').classList.toggle('hidden', !state.benchmark);
  setScene({ view, coding: view === 'browser' && !!B.root });
}

// ======================================================================== toasts

function toast(msg, kind = 'ok', ms = 4200, detail = '') {
  const t = document.createElement('div');
  t.className = 'toast ' + kind;
  t.innerHTML = icon(kind === 'err' ? 'alert' : kind === 'info' ? 'info' : 'check') + `<div>${esc(msg)}${detail ? `<small>${esc(detail)}</small>` : ''}</div>`;
  $('#toasts').appendChild(t);
  setTimeout(() => { t.classList.add('out'); setTimeout(() => t.remove(), 260); }, ms);
}

// ======================================================================== drag & drop

function bindDrop() {
  let depth = 0;
  const overlay = $('#dragOverlay');
  const hasFiles = (e) => [...(e.dataTransfer?.types || [])].includes('Files');
  window.addEventListener('dragenter', (e) => { if (!hasFiles(e)) return; e.preventDefault(); depth++; if (!state.running) { overlay.classList.add('show'); setScene({ mode: 'drag' }); } });
  window.addEventListener('dragover', (e) => { if (hasFiles(e)) { e.preventDefault(); e.dataTransfer.dropEffect = state.running ? 'none' : 'copy'; } });
  window.addEventListener('dragleave', (e) => { if (!hasFiles(e)) return; depth = Math.max(0, depth - 1); if (!depth) { overlay.classList.remove('show'); if (sceneState.mode === 'drag') setScene({ mode: 'idle' }); } });
  window.addEventListener('drop', async (e) => {
    e.preventDefault();
    depth = 0;
    overlay.classList.remove('show');
    if (sceneState.mode === 'drag') setScene({ mode: 'idle' });
    if (state.running) { toast('Önce mevcut işlem bitsin', 'err'); return; }
    const paths = [...e.dataTransfer.files].map((f) => { try { return jg.pathForFile(f); } catch { return null; } }).filter(Boolean);
    addPaths(paths);
  });
}

async function pickJars() {
  if (state.running) return;
  const paths = await jg.pickJars();
  if (paths.length) addPaths(paths);
}

async function addPaths(paths) {
  const files = await jg.expandPaths(paths);
  if (!files.length) { toast('Burada JAR bulunamadı', 'err', 5000, 'Bir .jar, .zip ya da .litemod dosyası veya içinde bunlar olan bir klasör bırak.'); return; }
  go('home');
  // a finished batch is replaced by the new one
  if (state.queue.length && state.queue.every((q) => q.status === 'done' || q.status === 'error' || q.status === 'cancelled')) state.queue = [];
  for (const f of files) {
    if (state.queue.some((q) => q.path === f)) continue;
    state.queue.push({ id: 'q' + Math.random().toString(36).slice(2), path: f, name: basename(f), status: 'analyzing', mcVersion: '' });
  }
  showHomeState();
  // analyse (2 at a time)
  const pending = state.queue.filter((q) => q.status === 'analyzing');
  let idx = 0;
  const worker = async () => {
    while (idx < pending.length) {
      const item = pending[idx++];
      const { result, error } = await jg.analyze(item.path);
      if (result) { item.analysis = result; item.status = 'ready'; }
      else { item.status = 'error'; item.error = error; setScene({ mode: 'error' }, 3500); }
      showHomeState();
    }
  };
  await Promise.all([worker(), worker()]);
}

// ======================================================================== home states

function bindHome() {
  $('#dropZone').addEventListener('click', pickJars);
  $('#dropZone').addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') pickJars(); });
  $('#btnClear').addEventListener('click', () => { state.queue = []; showHomeState(); });
  $('#btnQueueClear').addEventListener('click', () => { state.queue = []; showHomeState(); });
  $('#btnAddMore').addEventListener('click', pickJars);
  $('#btnQueueAdd').addEventListener('click', pickJars);
  $('#btnOpenProtect').addEventListener('click', () => { if (state.queue[0]) openProtectView(state.queue[0]); });
  $('#btnScan').addEventListener('click', () => { if (state.queue[0]) runQuickScan(state.queue[0]); });
  $('#btnStart').addEventListener('click', () => startRun());
  $('#btnQueueStart').addEventListener('click', () => startRun());
  $('#btnCancel').addEventListener('click', cancelRun);
}

async function renderRecents() {
  const list = (await jg.getHistory()).filter((h) => h.exists).slice(0, 4);
  const host = $('#recents');
  host.hidden = !list.length;
  host.innerHTML = `<h2>Son projeler</h2><div class="recent-row">${list.map((h, i) => `<button class="recent glass" data-i="${i}" title="${esc(h.output)}"><span class="q-icon">${h.icon ? `<img src="${h.icon}" alt="">` : icon('cube')}</span><span class="cell"><b>${esc(h.name)}</b><small>${fmtNum(h.decompiled)} dosya · ${new Date(h.date).toLocaleDateString('tr-TR')}</small></span></button>`).join('')}</div>`;
  $$('.recent', host).forEach((b) => b.addEventListener('click', () => openBrowser(list[b.dataset.i].output, list[b.dataset.i].name)));
}

function setHome(which) {
  for (const id of ['homeEmpty', 'homeSingle', 'homeQueue', 'homeRun', 'homeDone', 'homeReport', 'homeProtect']) $('#' + id).classList.toggle('hidden', id !== which);
  setScene({ home: which });
}

function showHomeState() {
  if (state.running) { setHome('homeRun'); return; }
  const q = state.queue;
  if (q.length > 1 && q.every((x) => ['done', 'error', 'cancelled'].includes(x.status)) && q.some((x) => x.status === 'done')) {
    renderDone();
    setHome('homeDone');
    return;
  }
  if (!q.length) { setHome('homeEmpty'); $('#titleStatus').textContent = ''; renderRecents(); return; }
  if (q.length === 1 && q[0].status !== 'done') { renderSingle(q[0]); setHome('homeSingle'); return; }
  if (q.length === 1 && q[0].status === 'done') { renderDone(); setHome('homeDone'); return; }
  renderQueue();
  setHome('homeQueue');
}

function modIcon(a, size = '') {
  return a && a.icon ? `<img src="${a.icon}" alt="">` : icon(a && a.loader === 'java' ? 'coffee' : 'cube', size);
}

function loaderBadge(a) {
  return `<span class="badge">${esc(a.loaderLabel || LOADERS[a.loader] || 'Java')}</span>`;
}

function nsBadge(a) {
  const map = { intermediary: ['warn', 'Intermediary'], srg: ['warn', 'SRG'], mcp: ['warn', 'Searge'], named: ['ok', 'Okunabilir isimler'] };
  const m = map[a.namespace];
  return m ? `<span class="badge ${m[0]}">${m[1]}</span>` : '';
}

function renderSingle(item) {
  const a = item.analysis;
  const card = $('#modCard');
  if (item.status === 'analyzing') {
    card.innerHTML = `<div class="mod-icon"><div class="spinner"></div></div><div class="mod-main"><div class="mod-title"><h2>${esc(item.name)}</h2></div><div class="mod-desc">Analiz ediliyor…</div></div>`;
    $('#statsPanel').innerHTML = '';
    $('#optionsPanel').innerHTML = '';
    $('#btnStart').disabled = true;
    $('#btnScan').disabled = true;
    $('#btnOpenProtect').disabled = true;
    return;
  }
  if (item.status === 'error') {
    const ex = explainError(item.error);
    card.innerHTML = `<div class="mod-icon">${icon('alert', 'c-err')}</div><div class="mod-main"><div class="mod-title"><h2>${esc(ex.title)}</h2><span class="badge err">Hata</span></div><div class="mod-desc">${esc(ex.fix)}</div><div class="mod-meta"><span>${icon('file')}${esc(item.name)}</span><span>${esc(ex.detail)}</span></div>${item.partial ? `<div class="btn-row start"><button class="btn sm" id="btnPartial">${icon('code')}Yazılabilen kaynakları aç</button></div>` : ''}</div>`;
    if (item.partial) $('#btnPartial').addEventListener('click', () => openBrowser(item.partial, item.name));
    $('#statsPanel').innerHTML = '';
    $('#optionsPanel').innerHTML = '';
    $('#btnStart').disabled = true;
    $('#btnScan').disabled = true;
    $('#btnOpenProtect').disabled = true;
    return;
  }
  $('#btnStart').disabled = false;
  $('#btnScan').disabled = false;
  $('#btnOpenProtect').disabled = false;
  const authors = a.authors && a.authors.length ? a.authors.slice(0, 4).join(', ') : null;
  card.innerHTML = `
    <div class="mod-icon">${modIcon(a)}</div>
    <div class="mod-main">
      <div class="mod-title"><h2>${esc(a.modName || item.name)}</h2>${loaderBadge(a)}${a.modVersion ? `<span class="badge soft">v${esc(a.modVersion)}</span>` : ''}${nsBadge(a)}</div>
      ${a.description ? `<div class="mod-desc">${esc(a.description)}</div>` : ''}
      <div class="mod-meta">
        <span>${icon('file')}${esc(item.name)} · ${fmtSize(a.size)}</span>
        ${a.mcVersionRaw || a.mcVersion ? `<span>${icon('cube')}Minecraft ${esc(a.mcVersionRaw || a.mcVersion)}</span>` : ''}
        ${authors ? `<span>${icon('user')}${esc(authors)}</span>` : ''}
      </div>
    </div>`;

  const nested = a.nested || [];
  $('#statsPanel').innerHTML = `
    <div class="panel-title">${icon('jar')}İçerik</div>
    <div class="stats">
      <div class="stat"><b>${fmtNum(a.topLevelClasses)}</b><span>sınıf (${fmtNum(a.classes)} toplam)</span></div>
      <div class="stat"><b>${fmtNum(a.resources)}</b><span>kaynak dosya</span></div>
      <div class="stat"><b>${fmtNum(nested.length)}</b><span>iç içe JAR</span></div>
      <div class="stat"><b>${fmtNum(a.mixinClasses)}</b><span>mixin</span></div>
      <div class="stat"><b>Java ${esc(a.javaVersion)}</b><span>bytecode</span></div>
      <div class="stat"><b>${a.kotlin ? fmtNum(a.kotlinClasses) : '—'}</b><span>Kotlin sınıfı</span></div>
    </div>
    <dl class="kv">
      ${a.modId ? `<dt>Mod ID</dt><dd>${esc(a.modId)}</dd>` : ''}
      <dt>İsim şeması</dt><dd>${esc(a.namespaceLabel)}</dd>
      ${a.mainClass ? `<dt>Main-Class</dt><dd>${esc(a.mainClass)}</dd>` : ''}
      ${a.topPackages && a.topPackages.length ? `<dt>Paketler</dt><dd>${esc(a.topPackages.join(', '))}</dd>` : ''}
      ${a.mixinConfigs && a.mixinConfigs.length ? `<dt>Mixin config</dt><dd>${esc(a.mixinConfigs.join(', '))}</dd>` : ''}
      ${a.multiRelease ? '<dt>Multi-release</dt><dd>Evet (sürüm sınıfları ayrıca çıkarılır)</dd>' : ''}
      ${a.obfuscated ? '<dt>Karartma</dt><dd class="c-warn">Muhtemelen obfuscate edilmiş</dd>' : ''}
      ${a.libraryClasses ? `<dt>Gömülü kütüphane</dt><dd title="${esc((a.libraries || []).join(', '))}">${fmtNum(a.libraryClasses)} sınıf — ${esc((a.libraries || []).slice(0, 4).map((x) => x.replace(/ \(\d+\)$/, '')).join(', '))}${(a.libraries || []).length > 4 ? '…' : ''}</dd>` : ''}
    </dl>
    ${modDetailsHtml(a.details)}
    ${nested.length ? `<div class="nested-list">${nested.slice(0, 40).map((n) => `<div class="nested-item">${icon('layers')}<span class="n">${esc(n.modName && n.modName !== stripExt(n.name) ? n.modName + ' — ' : '')}${esc(n.name)}</span><span class="muted">${fmtNum(n.classes)} sınıf</span></div>`).join('')}${nested.length > 40 ? `<div class="muted small">… ${nested.length - 40} tane daha</div>` : ''}</div>` : ''}`;
  renderOptions($('#optionsPanel'), item);
}

function renderQueue() {
  const q = state.queue;
  const ready = q.filter((x) => x.status === 'ready').length;
  const total = q.reduce((s, x) => s + (x.analysis ? x.analysis.topLevelClasses : 0), 0);
  $('#queueTitle').textContent = `${q.length} JAR`;
  $('#queueSub').textContent = `${ready} hazır · toplam ${fmtNum(total)} sınıf`;
  $('#btnQueueStart').disabled = !ready;
  $('#queueList').innerHTML = q.map((it) => {
    const a = it.analysis;
    const st = it.status === 'analyzing' ? '<div class="spinner"></div>'
      : it.status === 'error' ? `<span class="badge err">Hata</span>`
      : it.status === 'done' ? `<span class="badge ok">${icon('check')}Bitti</span>`
      : it.status === 'cancelled' ? `<span class="badge soft">İptal</span>` : (a ? loaderBadge(a) : '');
    const sub = it.status === 'error' ? esc(it.error) : a ? `${fmtNum(a.topLevelClasses)} sınıf · ${esc(a.namespaceLabel)}${a.mcVersion ? ' · MC ' + esc(a.mcVersion) : ''}` : 'analiz ediliyor…';
    return `<div class="q-item" data-id="${it.id}">
      <div class="q-icon">${modIcon(a)}</div>
      <div class="q-main"><div class="q-name">${esc(a ? a.modName || it.name : it.name)}</div><div class="q-sub">${sub}</div></div>
      ${st}
      <button class="icon-btn" data-remove="${it.id}" title="Sıradan çıkar">${icon('x')}</button>
    </div>`;
  }).join('');
  $$('#queueList [data-remove]').forEach((b) => b.addEventListener('click', () => {
    state.queue = state.queue.filter((x) => x.id !== b.dataset.remove);
    showHomeState();
  }));
  renderOptions($('#queueOptions'), null);
}

// ------------------------------------------------------------------ options

/** Paket jarlarında (ör. fabric-api) çevrilecek adlar yalnız iç jarlarda görünür. */
const nsOf = (a) => a.nestedNamespace || a.namespace;

function mappingChoices(a) {
  const all = [['auto', 'Otomatik'], ['mojang', 'Mojang'], ['yarn', 'Yarn'], ['mcp', 'MCP'], ['none', 'Kapalı']];
  if (!a) return all.map(([v, l]) => [v, l, true]);
  const allowed = {
    intermediary: ['auto', 'mojang', 'yarn', 'none'],
    srg: ['auto', 'mojang', 'none'],
    mcp: ['auto', 'mcp', 'mojang', 'none'],
  }[nsOf(a)];
  return all.map(([v, l]) => [v, l, !!allowed && allowed.includes(v)]);
}

function outputPreview(item) {
  const s = state.settings;
  if (!item) return s.outputMode === 'custom' && s.outputDir ? s.outputDir : 'Her JAR\'ın yanına  <ad>-src';
  const base = stripExt(item.name) + '-src';
  if (s.outputMode === 'custom' && s.outputDir) return s.outputDir + sep(s.outputDir) + base;
  return dirname(item.path) + sep(item.path) + base;
}

function renderOptions(host, item) {
  const s = state.settings;
  const a = item && item.analysis;
  const needsMap = !a || ['intermediary', 'srg', 'mcp'].includes(nsOf(a));
  const choices = mappingChoices(a);
  const cur = choices.find(([v, , ok]) => v === s.mapping && ok) ? s.mapping : 'auto';
  const mapNote = !a ? 'Her JAR için uygun eşleme otomatik seçilir'
    : nsOf(a) === 'intermediary' ? 'Fabric/Quilt modu: class_1234 gibi isimler gerçek isimlere çevrilir'
    : nsOf(a) === 'srg' ? 'Forge 1.17+ modu: m_1234_ / f_1234_ isimleri Mojang isimlerine çevrilir'
    : nsOf(a) === 'mcp' ? 'Eski Forge modu: func_1234_a isimleri MCP isimlerine çevrilir'
    : a.namespace === 'named' ? 'İsimler zaten okunabilir, eşleme gerekmiyor'
    : 'Minecraft referansı yok, eşleme gerekmiyor';

  host.innerHTML = `
    <div class="panel-title">${icon('settings')}Seçenekler</div>
    <div class="opt col">
      <div class="opt-text"><b>İsim eşlemesi</b><span>${esc(mapNote)}</span></div>
      <div class="seg" id="segMap">${choices.map(([v, l, ok]) => `<button data-v="${v}" class="${v === cur && (ok && needsMap) ? 'on' : ''}" ${ok && needsMap ? '' : 'disabled'}>${l}</button>`).join('')}</div>
      ${a && needsMap ? `<div class="field">${icon('cube')}<input id="mcVer" list="mcVersions" placeholder="Minecraft sürümü — otomatik: ${esc(a.mcVersion || 'algılanacak')}" value="${esc(item.mcVersion)}"><datalist id="mcVersions"></datalist></div>` : ''}
    </div>
    ${toggleRow('nested', 'İç içe JAR\'lar', 'Jar-in-Jar / JarJar içindeki kütüphaneleri de çıkar')}
    ${toggleRow('repair', 'Akıllı onarım', 'Vineflower\'ın çözemediği metotları Vineflower 1.10, CFR ve Procyon ile tek tek onar')}
    ${toggleRow('deobfuscate', 'Deobfuscation', 'String havuzları, bölünmüş static bloklar ve opak koşulları geri çevirir; karartılmış alanlara isim verir')}
    ${toggleRow('zip', 'ZIP de oluştur', 'Kaynak klasörünün yanına paylaşılabilir bir .zip koy')}
    ${a && a.kotlin || !a ? toggleRow('kotlin', 'Kotlin olarak yaz (.kt)', 'Deneysel — kapalıyken Kotlin sınıfları Java olarak yazılır') : ''}
    ${a && a.obfuscated || !a ? toggleRow('renameObfuscated', 'Karartılmış isimleri düzelt', 'a, b, aa gibi adlara koddaki ipuçlarından okunur ad verir; eski ve yeni adlar AD_TABLOSU.tsv dosyasına yazılır') : ''}
    ${a && a.libraryClasses || !a ? toggleRow('skipLibraries', 'Gömülü kütüphaneleri atla', a ? `${fmtNum(a.libraryClasses)} sınıf (ViaVersion, Sodium, Fabric API…) yazılmaz; sadece modun kendi kodu çıkar, çok daha hızlı` : 'ViaVersion, Sodium, Fabric API gibi açık kaynak kütüphaneleri yazma; sadece modun kendi kodu') : ''}
    <div class="opt col">
      <div class="opt-text"><b>Çıktı</b></div>
      <div class="row">
        <div class="field">${icon('folder')}<span class="out-path" title="${esc(outputPreview(item))}">${esc(outputPreview(item))}</span></div>
        <button class="btn" id="btnOut">${s.outputMode === 'custom' ? 'Değiştir' : 'Klasör seç'}</button>
        ${s.outputMode === 'custom' ? `<button class="icon-btn" id="btnOutReset" title="JAR'ın yanına kaydet">${icon('x')}</button>` : ''}
      </div>
    </div>`;

  $$('#segMap button', host).forEach((b) => b.addEventListener('click', () => {
    if (b.disabled) return;
    saveSettings({ mapping: b.dataset.v });
    $$('#segMap button', host).forEach((x) => x.classList.toggle('on', x === b));
  }));
  $$('[data-toggle]', host).forEach((inp) => inp.addEventListener('change', () => saveSettings({ [inp.dataset.toggle]: inp.checked })));
  const mc = $('#mcVer', host);
  if (mc) {
    mc.addEventListener('input', () => { item.mcVersion = mc.value.trim(); });
    mc.addEventListener('focus', fillVersions, { once: true });
  }
  $('#btnOut', host).addEventListener('click', async () => {
    const d = await jg.pickFolder('Çıktı klasörü');
    if (d) { saveSettings({ outputMode: 'custom', outputDir: d }); renderOptions(host, item); }
  });
  const reset = $('#btnOutReset', host);
  if (reset) reset.addEventListener('click', () => { saveSettings({ outputMode: 'next' }); renderOptions(host, item); });
}

function toggleRow(key, title, desc) {
  return `<div class="opt"><div class="opt-text"><b>${title}</b><span>${desc}</span></div>
    <label class="switch"><input type="checkbox" data-toggle="${key}" aria-label="${esc(title)}" ${state.settings[key] ? 'checked' : ''}><i></i></label></div>`;
}

async function fillVersions() {
  if (!state.versions) state.versions = await jg.versions();
  const dl = $('#mcVersions');
  if (dl) dl.innerHTML = (state.versions || []).map((v) => `<option value="${esc(v)}">`).join('');
}

async function saveSettings(patch) {
  state.settings = { ...state.settings, ...patch };
  await jg.setSettings(state.settings);
  applyMotion(state.settings);
  // Ayarlar yeniden çizilir: klavye odağı aynı denetime döner.
  const el = document.activeElement?.closest('#settings [data-toggle], #settings .seg button');
  const q = el && (el.dataset.toggle ? `#settings [data-toggle="${el.dataset.toggle}"]` : `#${el.parentElement.id} [data-v="${el.dataset.v}"]`);
  renderSettings();
  if (q) $(q)?.focus({ preventScroll: true });
}

// ======================================================================== running

const STAGES = [
  { id: 'read', label: 'JAR okunuyor', w: 3 },
  { id: 'mappings', label: 'İsim eşlemeleri', w: 6 },
  { id: 'remap', label: 'İsimler çözülüyor', w: 7 },
  { id: 'decompile', label: 'Decompile', w: 60 },
  { id: 'fallback', label: 'Akıllı onarım', w: 14 },
  { id: 'resources', label: 'Kaynak dosyalar', w: 5 },
  { id: 'finish', label: 'Rapor ve ZIP', w: 5 },
];

async function startRun() {
  const items = state.queue.filter((q) => q.status === 'ready');
  if (!items.length || state.running) return;
  state.cancelRequested = false;
  state.lastResults = [];
  for (let i = 0; i < items.length; i++) {
    if (state.cancelRequested) { items.slice(i).forEach((x) => { x.status = 'cancelled'; }); break; }
    await runItem(items[i], i, items.length);
  }
  state.running = null;
  clearInterval(runTicker);
  $('#titleStatus').textContent = '';
  setNavDot(false);
  if (state.cancelRequested) {
    // iptal hata değildir: JAR yeniden başlatılabilir durumda kalır
    for (const q of state.queue) if (q.status === 'cancelled' && q.analysis) { q.status = 'ready'; q.error = null; }
    toast('İptal edildi', 'info', 3500, 'Yarım kalan çıktı silindi.');
  }
  const hasDone = state.queue.some((q) => q.status === 'done');
  const hasError = items.some((q) => q.status === 'error');
  setScene({ mode: hasError ? 'error' : hasDone && !state.cancelRequested ? 'done' : 'idle' }, 3500);
  showHomeState();
  const done = state.queue.filter((q) => q.status === 'done');
  // Çalışırken başka sayfaya geçen kullanıcı oradan koparılmaz.
  const only = state.queue.length === 1 && done[0];
  if (state.settings.openBrowserOnDone && only && isPerfect(only.result) && currentView() === 'home') {
    toast('Kaynak kod hazır', 'ok', 5000, 'Özet ve rapor "Kaynak Çıkar" sayfasında.');
    openBrowser(only.result.output, only.analysis?.modName || only.name);
  }
  if (document.hidden && done.length) new Notification('JarGlass', { body: `${done.length} JAR çıkarıldı` });
}

function runConfig(item) {
  const s = state.settings;
  const cfg = {
    input: item.path,
    mapping: s.mapping,
    mcVersion: item.mcVersion || null,
    nested: s.nested,
    cfrFallback: s.repair,
    zip: s.zip,
    kotlin: s.kotlin,
    renameObfuscated: s.renameObfuscated,
    skipLibraries: s.skipLibraries,
    deobfuscate: s.deobfuscate !== false,
    deobfPasses: s.deobfPasses.filter((p) => p.on).map((p) => p.id),
  };
  if (s.outputMode === 'custom' && s.outputDir) cfg.output = s.outputDir + sep(s.outputDir) + stripExt(item.name) + '-src';
  return cfg;
}

function runItem(item, index, count) {
  return new Promise((resolve) => {
    const jobId = 'job-' + Date.now() + '-' + index;
    item.status = 'running';
    state.running = { item, jobId, stage: null, stageStarted: 0, startedAt: Date.now(), done: {}, frac: 0, index, count, resolve, log: [] };
    setNavDot(true);
    clearInterval(runTicker);
    runTicker = setInterval(tickRun, 1000);
    renderRunHeader();
    renderStages();
    $('#log').innerHTML = '';
    $('#runCurrent').textContent = '';
    $('#runCounts').innerHTML = '';
    $('#btnCancel').disabled = false;
    setScene({ mode: 'run', progress: 0 });
    setRing(0, 'başlıyor');
    $('#runQueueInfo').textContent = count > 1 ? `${index + 1} / ${count} JAR` : '';
    setHome('homeRun');
    go('home');
    jg.decompile(jobId, runConfig(item)).then((code) => {
      const r = state.running;
      if (!r || r.jobId !== jobId) return resolve();
      if (item.status === 'running') {
        item.status = state.cancelRequested ? 'cancelled' : 'error';
        if (state.cancelRequested) item.error = 'İptal edildi';
        else if (!item.error) item.error = 'Motor beklenmedik şekilde kapandı (kod ' + code + ')';
        if (!state.cancelRequested) toastError(item.error);
      }
      resolve();
    });
  });
}

function renderRunHeader() {
  const { item } = state.running;
  const a = item.analysis || {};
  $('#runMod').innerHTML = `<div class="mod-icon">${modIcon(a)}</div>
    <div class="cell"><h2>${esc(a.modName || item.name)}</h2><div class="run-stage-label" id="runStageLabel">Başlıyor…</div></div>`;
}

function renderStages() {
  const r = state.running;
  $('#stageList').innerHTML = `<div class="panel-title">${icon('wrench')}Aşamalar</div>` + STAGES.map((s) => {
    const st = r.done[s.id] || (r.stage === s.id ? 'active' : '');
    const ic = st === 'done' ? icon('check') : st === 'active' ? '<div class="spinner"></div>' : st === 'skip' ? icon('chevron') : '';
    const sub = st === 'skip' ? 'gerekmedi' : st === 'done' ? 'tamam' : st === 'active' ? (r.sub || '…') : '';
    return `<div class="stage ${st}" data-stage="${s.id}"><div class="st-ic">${ic}</div><div class="st-txt"><b>${s.label}</b><span>${esc(sub)}</span></div></div>`;
  }).join('');
}

function setRing(pct, label) {
  const clamped = Math.min(100, Math.max(0, pct));
  $('#ringFill').style.width = clamped.toFixed(1) + '%';
  $('#runBar').setAttribute('aria-valuenow', String(Math.floor(clamped)));
  $('#ringPct').textContent = '%' + Math.floor(clamped);
  setScene({ progress: clamped / 100 });
  if (label != null) $('#ringEta').textContent = label;
  if (state.running) $('#titleStatus').textContent = `${state.running.item.analysis?.modName || state.running.item.name} — %${Math.floor(clamped)}`;
}

function overallPct() {
  const r = state.running;
  let p = 0;
  for (const s of STAGES) {
    if (r.done[s.id] === 'done' || r.done[s.id] === 'skip') p += s.w;
    else if (r.stage === s.id) p += s.w * r.frac;
  }
  return p;
}

function addLog(level, msg) {
  const log = $('#log');
  const d = document.createElement('div');
  d.className = level;
  const t = new Date();
  d.innerHTML = `<span class="t">${String(t.getHours()).padStart(2, '0')}:${String(t.getMinutes()).padStart(2, '0')}:${String(t.getSeconds()).padStart(2, '0')}</span>${esc(msg)}`;
  const stick = log.scrollTop + log.clientHeight >= log.scrollHeight - 30;
  log.appendChild(d);
  while (log.childElementCount > 1500) log.firstChild.remove();
  if (stick) log.scrollTop = log.scrollHeight;
  if (state.running) state.running.log.push(level + ' ' + msg);
}

let ringRaf = 0;
let runTicker = 0;

/* Runs every second: keeps elapsed time / ETA moving even when the engine is quietly busy. */
function tickRun() {
  const r = state.running;
  if (!r) { clearInterval(runTicker); return; }
  setRing(overallPct(), ringLabel(r));
  if (r.stage && Date.now() - (r.lastProgressAt || r.stageStarted) > 2500) {
    const el = $(`.stage[data-stage="${r.stage}"] .st-txt span`);
    if (el) el.textContent = (r.sub ? r.sub + ' · ' : 'çalışıyor · ') + fmtDur(Date.now() - r.stageStarted).replace(/\.\d sn/, ' sn');
  }
}

function ringLabel(r) {
  const whole = (ms) => fmtDur(ms).replace(/[.,]\d sn/, ' sn');
  const spent = 'geçen ' + whole(Date.now() - r.startedAt);
  // yalnız ölçülebilen aşama için ve yeterli örnek varken tahmin verilir; son saniyelerde tahmin yanıltır
  const now = Date.now();
  // inceleme bitip yazma başlayınca hız değişir: tahmin yalnız yazılan dosyalardan yapılır
  if (r.stage !== 'decompile' || !r.files || !r.filesTotal) return spent;
  const s = (r.samples ||= []);
  if (!s.length || now - s[s.length - 1][0] > 400) s.push([now, r.files]);
  while (s.length > 2 && now - s[0][0] > 20000) s.shift();
  const [t0, n0] = s[0];
  if (now - t0 < 2500 || r.files - n0 < 5) return spent;
  const left = ((now - t0) / (r.files - n0)) * (r.filesTotal - r.files);
  return left < 3000 ? spent : `${spent} · kaynak yazımı ~${whole(left)}`;
}

function renderCounts(r) {
  if (!r.filesTotal) return;
  const left = Math.max(0, r.filesTotal - r.files);
  $('#runCounts').innerHTML = `<span class="chip"><b>${fmtNum(r.files)}</b> yazıldı</span><span class="chip"><b>${fmtNum(left)}</b> kaldı</span>`;
}

function onEngineEvent(jobId, ev) {
  const r = state.running;
  if (!r || r.jobId !== jobId) return;
  switch (ev.type) {
    case 'stage': {
      const idx = STAGES.findIndex((s) => s.id === ev.id);
      for (let i = 0; i < idx; i++) {
        const id = STAGES[i].id;
        if (!r.done[id]) r.done[id] = r.visited?.[id] ? 'done' : 'skip';
      }
      if (r.stage && r.stage !== ev.id && !r.done[r.stage]) r.done[r.stage] = 'done';
      r.visited = { ...(r.visited || {}), [ev.id]: true };
      r.stage = ev.id;
      r.stageStarted = Date.now();
      r.frac = 0;
      r.sub = '';
      $('#runStageLabel').textContent = ev.label;
      renderStages();
      break;
    }
    case 'progress': {
      if (ev.stage === 'download') {
        r.sub = `${ev.current} · ${fmtSize(ev.done)} / ${fmtSize(ev.total)}`;
        updateStageSub();
        break;
      }
      if (ev.stage !== r.stage) break;
      r.lastProgressAt = Date.now();
      r.frac = ev.total ? Math.min(1, ev.done / ev.total) : 0;
      if (ev.stage === 'decompile') {
        r.sub = ev.files > 0 ? `${fmtNum(ev.files)} / ${fmtNum(ev.filesTotal)} dosya` : `%${Math.floor(r.frac * 100)} · sınıflar inceleniyor`;
        r.files = ev.files;
        r.filesTotal = ev.filesTotal;
        renderCounts(r);
      }
      else if (ev.stage === 'read') r.sub = `${fmtNum(ev.done)} / ${fmtNum(ev.total)} girdi`;
      else if (ev.stage === 'remap') r.sub = `${fmtNum(ev.done)} / ${fmtNum(ev.total)}`;
      else if (ev.stage === 'fallback' && ev.current) r.sub = ev.current;
      else if (ev.total) r.sub = `${fmtNum(ev.done)} / ${fmtNum(ev.total)}`;
      if (ev.current) $('#runCurrent').textContent = ev.current;
      cancelAnimationFrame(ringRaf);
      ringRaf = requestAnimationFrame(() => {
        if (state.running !== r) return;
        setRing(overallPct(), ringLabel(r));
        updateStageSub();
      });
      break;
    }
    case 'log':
      addLog(ev.level, ev.msg);
      break;
    case 'analysis':
      break;
    case 'error':
      r.item.status = 'error';
      r.item.error = ev.msg;
      addLog('err', 'HATA: ' + ev.msg);
      toastError(ev.msg);
      break;
    case 'partial':
      r.item.partial = ev.output;
      addLog('warn', 'O ana kadar yazılan kaynaklar duruyor: ' + ev.output);
      break;
    case 'exit':
      if (ev.stderr && r.item.status === 'running' && !state.cancelRequested) addLog('err', ev.stderr.split('\n').slice(-6).join('\n'));
      break;
    case 'done': {
      for (const s of STAGES) if (!r.done[s.id]) r.done[s.id] = r.visited?.[s.id] ? 'done' : 'skip';
      r.stage = null;
      renderStages();
      setRing(100, fmtDur(ev.durationMs));
      r.item.status = 'done';
      r.item.result = ev;
      state.lastResults.push(r.item);
      const a = r.item.analysis || {};
      jg.addHistory({
        output: ev.output, zip: ev.zip, name: a.modName || r.item.name, file: r.item.name, version: a.modVersion,
        loader: a.loaderLabel, icon: a.icon && a.icon.length < 90000 ? a.icon : null, date: Date.now(),
        classes: ev.classes, decompiled: ev.decompiled, repaired: ev.methodsRepaired, failed: ev.failed,
        mapping: ev.mapping, mcVersion: ev.mcVersion, durationMs: ev.durationMs,
      });
      addLog('ok', `Bitti: ${fmtNum(ev.decompiled)} kaynak dosyası, ${fmtDur(ev.durationMs)}`);
      break;
    }
  }
}

function updateStageSub() {
  const r = state.running;
  if (!r || !r.stage) return;
  const el = $(`.stage[data-stage="${r.stage}"] .st-txt span`);
  if (el) el.textContent = r.sub || '…';
}

function setNavDot(on) {
  const b = $('.nav-btn[data-view="home"]');
  let d = $('.dot', b);
  if (on && !d) { d = document.createElement('i'); d.className = 'dot'; b.appendChild(d); }
  if (!on && d) d.remove();
}

async function cancelRun() {
  const r = state.running;
  if (!r) return;
  state.cancelRequested = true;
  $('#btnCancel').disabled = true;
  addLog('warn', 'İptal ediliyor…');
  $('#runStageLabel').textContent = 'İptal ediliyor, yarım dosyalar siliniyor…';
  await jg.cancel(r.jobId);
}

// ======================================================================== done

const isPerfect = (ev) => !ev.failed && !ev.missing && !ev.closedVaults?.length;

function renderDone() {
  const items = state.queue.filter((q) => q.status === 'done');
  const item = items[items.length - 1];
  if (!item) { setHome('homeEmpty'); return; }
  const ev = item.result;
  const a = item.analysis || {};
  const vaults = ev.closedVaults || [];
  const partial = ev.failed || ev.missing;
  const perfect = isPerfect(ev);
  const host = $('#homeDone');
  host.innerHTML = `
    <div class="done-hero glass">
      <div class="done-check ${perfect ? '' : 'warn'}">${icon(perfect ? 'check' : 'alert')}</div>
      <div class="cell">
        <h2>${vaults.length ? 'Asıl kod çıkarılamadı — şifreli kasada' : perfect ? 'Kaynak kod hazır' : 'Kaynak kod hazır — birkaç metot kısmi'}</h2>
        <div class="done-path" title="${esc(ev.output)}">${esc(ev.output)}</div>
      </div>
      <button class="btn primary big" id="dOpenBrowser">${icon('code')}Gezginde aç</button>
    </div>
    ${vaultNote(vaults)}
    <div class="done-stats">
      <div class="stat"><b>${fmtNum(ev.decompiled)}</b><span>kaynak dosyası</span></div>
      <div class="stat"><b>${fmtNum(ev.methodsRepaired || 0)}</b><span>onarılan metot</span></div>
      <div class="stat"><b>${fmtNum(ev.resources)}</b><span>kaynak/asset</span></div>
      <div class="stat"><b>${ev.units > 1 ? fmtNum(ev.units) : '1'}</b><span>arşiv</span></div>
      <div class="stat"><b>${fmtDur(ev.durationMs)}</b><span>süre</span></div>
    </div>
    <div class="done-grid">
      <div class="glass panel">
        <div class="panel-title">${icon('report')}Özet</div>
        <dl class="kv">
          <dt>Mod</dt><dd>${esc(a.modName || item.name)} ${a.modVersion ? 'v' + esc(a.modVersion) : ''}</dd>
          <dt>Tür</dt><dd>${esc(a.loaderLabel || '')}</dd>
          <dt>Eşleme</dt><dd title="${esc(ev.mapping)}">${esc(ev.mapping)}</dd>
          ${ev.embedded ? `<dt>Gömülü Minecraft</dt><dd>${esc(ev.embedded)}</dd>` : ''}
          ${ev.skippedLibraries ? `<dt>Atlanan kütüphane</dt><dd>${fmtNum(ev.skippedLibraries)} sınıf</dd>` : ''}
          ${ev.mcVersion ? `<dt>Minecraft</dt><dd>${esc(ev.mcVersion)}</dd>` : ''}
          <dt>Çözülemeyen isim</dt><dd>${ev.unmapped ? `<span class="c-warn">${fmtNum(ev.unmapped)}</span>` : '0'}</dd>
          <dt>Tam çözülemeyen sınıf</dt><dd>${ev.failed ? `<span class="c-warn">${fmtNum(ev.failed)} (bytecode yorumda)</span>` : '0'}</dd>
          <dt>Eksik sınıf</dt><dd>${ev.missing ? `<span class="c-err">${fmtNum(ev.missing)}</span>` : '0'}</dd>
          ${compileRow(ev.compile)}
          ${ev.zip ? `<dt>ZIP</dt><dd>${esc(basename(ev.zip))}</dd>` : ''}
        </dl>
        ${ev.deobfPipeline ? (() => {
          const dp = ev.deobfPipeline;
          const sec = ev.securityFindings || [];
          const highSec = sec.filter((x) => x.severity === 'high').length;
          return `<div class="panel-title gap">${icon('wrench')}Deobfuscation motoru</div>
          <dl class="kv">
            ${dp.zkmKeysTotal ? `<dt>ZKM Anahtarlar</dt><dd>${fmtNum(dp.zkmKeysSolved)} / ${fmtNum(dp.zkmKeysTotal)} (${dp.zkmKeysRemaining ? `<span class="c-warn">${dp.zkmKeysRemaining} kalan</span>` : '<span class="c-ok">%100</span>'})</dd>` : ''}
            ${dp.indyResolved ? `<dt>invokedynamic</dt><dd>${fmtNum(dp.indyResolved)} çözüldü (${dp.indyRemaining ? `<span class="c-warn">${dp.indyRemaining} kalan</span>` : '<span class="c-ok">%100</span>'})</dd>` : ''}
            ${dp.allatoriDecrypted ? `<dt>Allatori String</dt><dd>${fmtNum(dp.allatoriDecrypted)} / ${fmtNum(dp.allatoriDecrypted + dp.allatoriFailed)} (%${dp.allatoriSuccessRate})</dd>` : ''}
            ${dp.fakeTryCatchRemoved ? `<dt>CFG / Akış</dt><dd>${fmtNum(dp.fakeTryCatchRemoved)} sahte try/catch · ${fmtNum(dp.constantsFolded)} sabit katlandı</dd>` : ''}
            ${dp.unicodeClassesRenamed ? `<dt>Unicode İsimlendirme</dt><dd>${fmtNum(dp.unicodeClassesRenamed)} sınıf · ${fmtNum(dp.unicodeMethodsRenamed)} metot · ${fmtNum(dp.unicodeFieldsRenamed)} alan</dd>` : ''}
            ${dp.securityFindingsCount ? `<dt>Güvenlik Taraması</dt><dd>${fmtNum(dp.securityFindingsCount)} bulgu${highSec ? ` (<span class="c-warn">${highSec} yüksek</span>)` : ''} — rapora bakın</dd>` : ''}
          </dl>`;
        })() : ''}
        ${passSummary(ev)}
        ${ev.mappingProblem ? `<div class="note">${icon('alert')}<span>${esc(ev.mappingProblem)}</span></div>` : ''}
        ${!partial ? '' : `<div class="note">${icon('alert')}<span>Bazı metotlar decompiler'ların hiçbirinde tam çözülemedi (genelde optimize edilmiş/gölgelenmiş kütüphane kodu). Bu metotların bytecode'u yorum olarak dosyada duruyor; ayrıntılar raporda.</span></div>`}
      </div>
      <div class="glass panel">
        <div class="panel-title">${icon('external')}Aç</div>
        <div class="done-actions">
          <button class="btn" id="dFolder">${icon('folder')}Klasörü aç</button>
          ${ev.zip ? `<button class="btn" id="dZip">${icon('zip')}ZIP'i göster</button>` : ''}
          <button class="btn" id="dCode">${icon('external')}VS Code'da aç</button>
          ${ev.report ? `<button class="btn accent" id="dHtml">${icon('report')}Raporu aç</button>` : ''}
          <button class="btn" id="dReport">${icon('report')}Rapor metni</button>
          <button class="btn" id="dQuality">${icon('gauge')}Kalite raporu</button>
          ${partial || (ev.deobfPipeline && (ev.deobfPipeline.zkmKeysRemaining || ev.deobfPipeline.indyRemaining || ev.deobfPipeline.allatoriFailed))
            ? `<button class="btn" id="dAiHelp">${icon('help')}AI yardımı</button>` : ''}
          ${ev.deobfPasses?.length || ev.deobfPipeline || (ev.securityFindings && ev.securityFindings.length) ? `<button class="btn accent" id="dAudit">${icon('shield')}Karşılaştırma ve güvenlik</button>` : ''}
        </div>
        <div class="done-actions" style="margin-top:16px">
          <button class="btn ghost" id="dNew">${icon('plus')}Yeni JAR</button>
        </div>
        ${items.length > 1
          ? `<div class="panel-title gap">${icon('jar')}Çıkarılan JAR'lar</div><div class="nested-list">${items.map((x) => `<div role="button" tabindex="0" class="nested-item unit-row" data-root="${esc(x.result.output)}" data-title="${esc(x.analysis?.modName || x.name)}">${icon('check')}<span class="n">${esc(x.analysis?.modName || x.name)}</span><span class="muted">${fmtNum(x.result.decompiled)} dosya</span></div>`).join('')}</div>`
          : (ev.unitList || []).length
            ? `<div class="panel-title gap">${icon('layers')}Arşivler</div><div class="nested-list">${ev.unitList.map((u) => `<div role="button" tabindex="0" class="nested-item unit-row" data-src="${esc(u.src)}">${icon(u.label === 'Ana JAR' ? 'jar' : 'layers')}<span class="n">${esc(u.label)}</span>${u.repaired ? `<span class="badge soft">${fmtNum(u.repaired)} onarıldı</span>` : ''}${u.partial ? `<span class="badge warn">${fmtNum(u.partial)} kısmi</span>` : ''}<span class="muted">${fmtNum(u.files)} dosya</span></div>`).join('')}</div>`
            : ''}
      </div>
    </div>
    <div class="done-stage" data-scene-anchor></div>`;
  const title = a.modName || item.name;
  $('#dOpenBrowser').addEventListener('click', () => openBrowser(ev.output, title));
  $('#dFolder').addEventListener('click', () => jg.open(ev.output));
  if (ev.zip) $('#dZip').addEventListener('click', () => jg.show(ev.zip));
  $('#dCode').addEventListener('click', async () => { if (!(await jg.vscode(ev.output))) toast('VS Code bulunamadı', 'err'); });
  if (ev.report) $('#dHtml').addEventListener('click', async () => { if (!(await jg.report(ev.output))) toast('Rapor açılamadı', 'err', 5000, 'rapor.html taşınmış ya da silinmiş olabilir.'); });
  $('#dReport').addEventListener('click', async () => { await openBrowser(ev.output, title); openFile(ev.output + sep(ev.output) + 'DECOMPILE_REPORT.md'); });
  $('#dQuality').addEventListener('click', async () => { await openBrowser(ev.output, title); openFile(ev.output + sep(ev.output) + 'KALITE_RAPORU.md'); });
  if ($('#dAiHelp')) $('#dAiHelp').addEventListener('click', async () => { await openBrowser(ev.output, title); openFile(ev.output + sep(ev.output) + 'AI_YARDIM.md'); });
  if ($('#dAudit')) {
    $('#dAudit').addEventListener('click', () => {
      renderScanReport({
        file: a.file || item.name,
        modName: a.modName || item.name,
        loader: a.loaderLabel || 'Java',
        ...ev,
        pipeline: ev.deobfPipeline || {},
        securityFindings: ev.securityFindings || [],
      }, item, 'done');
    });
  }
  $('#dNew').addEventListener('click', () => { state.queue = []; showHomeState(); pickJars(); });
  $$('.unit-row', host).forEach((row) => row.addEventListener('click', async () => {
    if (row.dataset.root) { openBrowser(row.dataset.root, row.dataset.title); return; }
    await openBrowser(ev.output, title);
    revealInTree(row.dataset.src.slice(ev.output.length + 1).split(/[\\/]/).join('/'), true);
  }));
}

/** Şifreli kasa açılmadıysa çıktı yalnız kasayı açan sınıflardır; bunu başarı gibi göstermeyiz. */
function vaultNote(vaults) {
  if (!vaults?.length) return '';
  return `<div class="note vault" role="alert">${icon('alert')}<span><b>Asıl sınıflar şifreli bir kasada kaldı.</b> Anahtar ancak jar çalışırken oluşuyor, JarGlass ise jar'ı hiç çalıştırmaz. Çıktıda yalnız kasayı açan sınıflar var.<br><code>${vaults.map(esc).join('<br>')}</code></span></div>`;
}

/** Yazılan kaynak yeniden derlenip asıl bytecode ile karşılaştırıldıysa sonucu; ölçülmediyse satır yok. */
function compileRow(c) {
  if (!c?.files) return '';
  const bad = c.files - c.clean - c.unknown;
  const parts = [
    `${fmtNum(c.clean)} / ${fmtNum(c.files)} dosya hatasız${c.clean > c.before ? ` (onarımdan önce ${fmtNum(c.before)})` : ''}`,
    bad > 0 ? `<span class="c-warn">${fmtNum(bad)} dosyada hata</span>` : '',
    c.unknown ? `${fmtNum(c.unknown)} dosya ölçülemedi (kütüphanesi yok)` : '',
    c.compared ? `${fmtNum(c.compared)} metot asıl kodla karşılaştırıldı, ${c.different ? `<span class="c-warn">${fmtNum(c.different)} farklı</span>` : 'fark yok'}` : '',
  ];
  return `<dt>Derleyici denetimi</dt><dd id="dCompile" class="wrap">${parts.filter(Boolean).join(' · ')}</dd>`;
}

function passSummary(ev) {
  const passes = ev.deobfPasses || [];
  if (!passes.length) return '';
  const off = Object.keys(DEOBF_PASSES).length - passes.length;
  const busy = passes.filter((p) => p.changed || p.undone || p.error);
  const cell = (p) => [
    p.error ? '<span class="c-err">çalışmadı, geri alındı</span>' : '',
    p.changed ? `${fmtNum(p.changed)} sınıf değişti` : '',
    p.undone ? `<span class="c-warn">${fmtNum(p.undone)} sınıf geri alındı</span>` : '',
  ].filter(Boolean).join(' · ');
  return `<div class="panel-title gap">${icon('wrench')}Deobfuscation adımları</div>
    ${busy.length
      ? `<dl class="kv">${busy.map((p) => `<dt>${esc(p.label)}</dt><dd title="${esc(p.error || '')}">${cell(p)}</dd>`).join('')}
        ${ev.hiddenCallsLeft ? `<dt>Çözülemeyen gizli çağrı</dt><dd><span class="c-warn">${fmtNum(ev.hiddenCallsLeft)}</span></dd>` : ''}</dl>
        ${busy.length < passes.length ? `<p class="muted small">Diğer ${passes.length - busy.length} adımın değiştireceği bir şey yoktu.</p>` : ''}`
      : `<p class="muted small">${passes.length} adım çalıştı, çözülecek bir koruma izi bulunmadı.</p>`}
    ${off > 0 ? `<p class="muted small">${off} adım ayarlardan kapatılmış.</p>` : ''}`;
}

// ======================================================================== quick deobf + security scan report

async function runQuickScan(item) {
  const host = $('#homeReport');
  host.innerHTML = `
    <div class="rep-head glass">
      <div class="spinner"></div>
      <div class="cell">
        <h2>Deobfuscation ve güvenlik taraması sürüyor…</h2>
        <div class="rep-sub">${esc(item.name)} — Deobfuscation adımları + URL / Webhook / ProcessBuilder / defineClass taranıyor</div>
      </div>
    </div>`;
  setHome('homeReport');
  const { result, error } = await jg.scan(item.path);
  if (error || !result) {
    toastError(error || 'Tarama tamamlanamadı');
    setScene({ mode: 'error' }, 3500);
    setHome('homeSingle');
    return;
  }
  renderScanReport(result, item, 'single');
}

function renderScanReport(data, item, backView) {
  const dp = data.pipeline || {};
  const bef = dp.before || {};
  const aft = dp.after || {};
  const findings = data.securityFindings || [];
  const highC = findings.filter((f) => f.severity === 'high').length;
  const medC = findings.filter((f) => f.severity === 'medium').length;
  const infoC = findings.filter((f) => f.severity === 'info').length;

  const uniBefore = (bef.unicodeClasses || 0) + (bef.unicodeMembers || 0);
  const uniAfter = (aft.unicodeClasses || 0) + (aft.unicodeMembers || 0);

  // Ortada çözülecek bir şey yoksa yüzde de yok: "%100" değil "gerek yok"; adım kapalıysa bakılmadı bile.
  const ran = new Set((data.deobfPasses || []).map((p) => p.id));
  const card = (pass, title, unit, solved, left, note, none = 'Bu jar\'da bulunmadı') => ({
    title, note, none: ran.has(pass) ? ['Gerek yok', none] : ['Bakılmadı', 'Bu adım kapalı'], before: `${fmtNum(solved + left)} ${unit}`, after: fmtNum(left), bar: solved + left > 0 ? Math.floor((solved * 100) / (solved + left)) : null,
  });
  const cards = [
    card('calls', 'Gizlenmiş çağrılar', 'çağrı', (data.hiddenCalls || 0) + (dp.indyResolved || 0), (data.hiddenCallsLeft || 0) + (dp.indyRemaining || 0), 'invokedynamic arkasına saklanan metot ve alanlar'),
    card('zkm', 'ZKM anahtarları', 'anahtar', dp.zkmKeysSolved || 0, (dp.zkmKeysTotal || 0) - (dp.zkmKeysSolved || 0), `${fmtNum(dp.shadowFailed || 0)} çözücü okunamadı`),
    card('zkm', 'Allatori metinleri', 'metin', dp.allatoriDecrypted || 0, dp.allatoriFailed || 0, `${fmtNum(dp.allatoriMethodsRemoved || 0)} çözücü metot silindi`),
    card('vm', 'Sanal makine (Radon VM)', 'metot', data.vmMethods || 0, data.vmFailed || 0, 'Başka sanal makineler tanınmaz ve çözülmez', 'Radon VM izi yok. Başka sanal makineler tanınmaz ve çözülmez'),
    card('flatten', 'Düzleştirilmiş akış', 'metot', data.flattened || 0, data.flattenedLeft || 0, 'Durumu kesin bilinmeyen döngü olduğu gibi kalır'),
    card('zkm', 'Unicode adlar', 'ad', Math.max(0, uniBefore - uniAfter), uniAfter, `${fmtNum(dp.unicodeClassesRenamed || 0)} sınıf · ${fmtNum(dp.unicodeMethodsRenamed || 0)} metot · ${fmtNum(dp.unicodeFieldsRenamed || 0)} alan`),
  ];
  // Kaç tane olduğu baştan bilinmeyen işler: yüzde uydurmak yerine yalnız yapılanı sayar.
  const counts = [
    ['Açılan şifreli metin', data.decryptedStrings], ['Geri konan sayı', data.restoredNumbers],
    ['Silinen sahte try/catch', dp.fakeTryCatchRemoved], ['Katlanan sabit', dp.constantsFolded], ['Silinen ölü komut', dp.deadInsnsRemoved],
  ].filter(([, n]) => n);

  const host = $('#homeReport');
  host.innerHTML = `
    <div class="rep-head glass">
      <div class="done-check">${icon('shield')}</div>
      <div class="cell">
        <h2>${esc(data.modName || data.file || item?.name || 'JAR')} — deobfuscation ve güvenlik raporu</h2>
        <div class="rep-sub">${esc(data.loader || 'Java')} · ${fmtDur(data.durationMs || 0)} · ${fmtNum(findings.length)} güvenlik bulgusu (${highC} yüksek, ${medC} orta, ${infoC} bilgi)</div>
      </div>
      <button class="btn ghost" id="repBack">← Geri</button>
      ${backView === 'single' ? `<button class="btn primary" id="repDecompile">${icon('play')}Kaynak kodu çıkar</button>` : ''}
    </div>
    ${vaultNote(data.closedVaults)}
    <div class="rep-compare">
      ${cards.map((c) => `
        <div class="cmp-card glass">
          <div class="cmp-top"><span>${esc(c.title)}</span>${c.bar === null ? '' : `<span>%${c.bar}</span>`}</div>
          ${c.bar === null
            ? `<div class="cmp-none">${c.none[0]}</div><div class="cmp-note">${c.none[1]}</div>`
            : `<div class="cmp-nums"><span class="cmp-before">${esc(c.before)}</span><span class="cmp-arrow">→</span><span class="cmp-after">${esc(c.after)}</span><span class="cmp-note">kaldı</span></div>
          <div class="bar"><i style="width:${c.bar}%"></i></div>
          <div class="cmp-note">${esc(c.note)}</div>`}
        </div>`).join('')}
    </div>
    ${data.deobfPasses?.length ? `<div class="glass panel rep-passes">${passSummary(data)}
      ${counts.length ? `<dl class="kv">${counts.map(([k, n]) => `<dt>${k}</dt><dd>${fmtNum(n)}</dd>`).join('')}</dl>` : ''}</div>` : ''}
    <div class="sec-panel glass">
      <div class="sec-bar">
        <div class="panel-title">${icon('shield')}Güvenlik ve davranış taraması (${fmtNum(findings.length)})</div>
        <div class="grow"></div>
        <button class="sec-filter on" data-sev="all">Tümü (${findings.length})</button>
        <button class="sec-filter" data-sev="high">Yüksek (${highC})</button>
        <button class="sec-filter" data-sev="medium">Orta (${medC})</button>
        <button class="sec-filter" data-sev="info">Bilgi (${infoC})</button>
      </div>
      <div class="sec-list" id="secList"></div>
    </div>`;

  const renderSec = (sev) => {
    const list = sev === 'all' ? findings : findings.filter((f) => f.severity === sev);
    const el = $('#secList');
    if (!list.length) {
      el.innerHTML = '<div class="tree-msg">Bu kategoride şüpheli bulgu yok.</div>';
      return;
    }
    el.innerHTML = list.map((f) => `
      <div class="sec-row" title="Kopyalamak için tıkla" data-copy="${esc(f.location + ' — ' + f.detail)}">
        <span class="sec-sev ${esc(f.severity)}">${esc({ high: 'Yüksek', medium: 'Orta', info: 'Bilgi' }[f.severity] || f.severity)}</span>
        <span class="sec-cat">${esc(f.category)}</span>
        <span class="sec-loc" title="${esc(f.location)}">${esc(f.location)}</span>
        <span class="sec-det" title="${esc(f.detail)}">${esc(f.detail)}</span>
      </div>`).join('');
    el.querySelectorAll('.sec-row').forEach((row) => row.addEventListener('click', () => {
      navigator.clipboard?.writeText(row.dataset.copy || '');
      toast('Panoya kopyalandı', 'ok', 1800);
    }));
  };

  renderSec('all');
  host.querySelectorAll('.sec-filter').forEach((btn) => btn.addEventListener('click', () => {
    host.querySelectorAll('.sec-filter').forEach((b) => b.classList.remove('on'));
    btn.classList.add('on');
    renderSec(btn.dataset.sev);
  }));
  $('#repBack').addEventListener('click', () => setHome(backView === 'done' ? 'homeDone' : 'homeSingle'));
  if ($('#repDecompile')) $('#repDecompile').addEventListener('click', () => startRun());
  setHome('homeReport');
}

// ======================================================================== 15-layer JAR protector view

function openProtectView(item) {
  const a = item.analysis || {};
  const host = $('#homeProtect');
  host.innerHTML = `
    <div class="rep-head glass">
      <div class="done-check">${icon('shield')}</div>
      <div class="cell">
        <h2>JAR Koruma Zırhı — ${esc(a.modName || item.name)}</h2>
        <div class="rep-sub">${esc(item.name)} · ${fmtNum(a.classes || 0)} sınıf · Çalışabilir (100% JVM uyumlu) çok katmanlı koruma</div>
      </div>
      <button class="btn ghost" id="protBack">← Geri (Aç / Koru)</button>
    </div>
    <div class="single-grid">
      <div class="glass panel options">
        <div class="panel-title">${icon('bolt')}Koruma Katmanları</div>
        <div class="opt">
          <div class="opt-text"><b>Koruma Katman Sayısı</b><span>Her katmanda farklı anahtar ve dönüşüm uygulanır (1–20)</span></div>
          <div class="anim-range">
            <input type="range" id="protLayers" min="1" max="20" value="18">
            <output id="protLayersOut" style="min-width:68px">18 katman</output>
          </div>
        </div>
        <div class="opt"><div class="opt-text"><b>Debug & Metadata Temizliği</b><span>sourceFile, satır numaraları ve yerel değişken tablolarını siler</span></div><label class="switch"><input type="checkbox" id="protDebug" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Güvenli İsim Karıştırma (Renamer)</b><span>Sınıf, metot ve alanları bozmadan okunamaz adlara çevirir</span></div><label class="switch"><input type="checkbox" id="protRename" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>StackTrace String Şifreleme (&lt;clinit&gt; Havuz)</b><span>Çağıran sınıf/metot hash'i + static String[] havuzu</span></div><label class="switch"><input type="checkbox" id="protStrings" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Anti-Folding Sayı Karıştırma</b><span>int, long, float, double sabitlerini dinamik int[] dizisiyle gizler</span></div><label class="switch"><input type="checkbox" id="protNumbers" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>invokedynamic Çağrı Gizleme</b><span>Metot çağrılarını şifreli BootstrapMethod üzerinden yönlendirir</span></div><label class="switch"><input type="checkbox" id="protIndy" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Gelişmiş Akış & tableswitch Flattening</b><span>Çoklu opak koşullar, sahte try-catch ve kontrol akışı düzleştirme</span></div><label class="switch"><input type="checkbox" id="protFlow" checked><i></i></label></div>
      </div>
      <div class="glass panel options">
        <div class="panel-title">${icon('shield')}Anti-Decompiler, Anti-Tamper & Uyarı</div>
        <div class="opt"><div class="opt-text"><b>Özel Bytecode VM (Sanallaştırma)</b><span>Hesaplama/döngü metotlarını şifreli özel sanal makine komutlarına derler</span></div><label class="switch"><input type="checkbox" id="protVm" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>AES-256-GCM Şifreli Bellek Kasası (Vault)</b><span>Tüm sınıfları şifreli kasaya gömer; Recaf/decompiler uygulama sınıflarını göremez</span></div><label class="switch"><input type="checkbox" id="protVault" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Anti-Decompiler Bayrakları</b><span>ACC_SYNTHETIC ve ACC_BRIDGE bayraklarıyla decompiler'ları zorlar</span></div><label class="switch"><input type="checkbox" id="protAntiDecomp" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Kaynak Koruması (Resource)</b><span>.properties, .json, .xml ve .yaml uygulama kaynaklarını korur; framework meta-verisini bozmaz</span></div><label class="switch"><input type="checkbox" id="protResources" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>SHA-256 Bütünlük Doğrulaması</b><span>Çalışma anında sınıf ve kaynakların SHA-256 özetini doğrular</span></div><label class="switch"><input type="checkbox" id="protIntegrity" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Anti-Tamper / Anti-Debug (&lt;clinit&gt;)</b><span>-javaagent, -agentlib, -Xrunjdwp/jdwp ajanlarını ve adım-adım debug/tracing'i (zamanlama probu) çalışma anında yakalar; rastgele seçilen tepki: güvenlik hatası, sessiz sonsuz kilitlenme, gecikmeli çıkış veya yığın taşması — dokunan elini yakar</span></div><label class="switch"><input type="checkbox" id="protAntiTamper" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Yem / Tuzak Metotlar (Honeypot)</b><span>Gerçek koda birebir benzeyen, matematiksel olarak asla tetiklenmeyen sahte lisans/imza kontrolleri serpiştirir — tersine mühendisi yanlış izlerle yorar</span></div><label class="switch"><input type="checkbox" id="protHoney" checked><i></i></label></div>
        <div class="opt"><div class="opt-text"><b>Uyarı Sınıfı ("Hayırdır aslanım...")</b><span>Recaf/decompiler ile açanların karşısına özel uyarı sınıfı çıkarır</span></div><label class="switch"><input type="checkbox" id="protWm" checked><i></i></label></div>
        <div style="margin-top:10px">
          <div class="muted small" style="margin-bottom:6px">Recaf / Decompiler'da görünecek mesaj</div>
          <input class="input wide" id="protWmText" value="Hayırdır aslanım bizi mi yicen?">
        </div>
      </div>
    </div>
    <div class="action-bar">
      <button class="btn solid" id="protBack2">← Vazgeç</button>
      <div id="protStatus" class="grow" style="min-width:220px"></div>
      <button class="btn primary big" id="protRun">${icon('bolt')}18 Katmanlı Korumayı Başlat</button>
    </div>`;

  const syncLayers = () => {
    const v = $('#protLayers').value;
    $('#protLayersOut').textContent = v + ' katman';
    $('#protRun').innerHTML = `${icon('bolt')}${v} Katmanlı Korumayı Başlat`;
  };
  $('#protLayers').addEventListener('input', syncLayers);
  $('#protBack').addEventListener('click', () => setHome('homeSingle'));
  $('#protBack2').addEventListener('click', () => setHome('homeSingle'));
  $('#protRun').addEventListener('click', async () => {
    const btn = $('#protRun');
    btn.disabled = true;
    const jobId = 'prot-' + Date.now();
    let stageLabel = `${$('#protLayers').value} katmanlı koruma uygulanıyor…`;
    let frac = 0, sub = '';
    const renderProgress = () => {
      $('#protStatus').innerHTML = `
        <div style="display:flex;align-items:center;gap:8px;font-size:12.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
          <div class="spinner" style="width:14px;height:14px;flex:none"></div>
          <span style="overflow:hidden;text-overflow:ellipsis">${esc(stageLabel)}${sub ? ' — ' + esc(sub) : ''}</span>
        </div>
        <div class="bar" style="margin-top:5px"><i style="width:${Math.round(frac * 100)}%"></i></div>`;
    };
    renderProgress();
    const offEvent = jg.onEvent((jid, ev) => {
      if (jid !== jobId) return;
      if (ev.type === 'stage') { stageLabel = ev.label; frac = 0; sub = ''; renderProgress(); }
      else if (ev.type === 'progress') {
        frac = ev.total ? Math.min(1, ev.done / ev.total) : frac;
        sub = ev.current ? `${fmtNum(ev.done)} / ${fmtNum(ev.total)} — ${ev.current}` : `${fmtNum(ev.done)} / ${fmtNum(ev.total)}`;
        renderProgress();
      }
    });
    const cfg = {
      input: item.path,
      layers: Number($('#protLayers').value) || 15,
      stripDebug: $('#protDebug').checked,
      renameMembers: $('#protRename').checked,
      encryptStrings: $('#protStrings').checked,
      stackTraceKeyedStrings: $('#protStrings').checked,
      obfuscateNumbers: $('#protNumbers').checked,
      obfuscateInvokes: $('#protIndy').checked,
      obfuscateFlow: $('#protFlow').checked,
      flattenControlFlow: $('#protFlow').checked,
      virtualizeMethods: $('#protVm').checked,
      packVault: $('#protVault').checked,
      antiDecompiler: $('#protAntiDecomp').checked,
      protectResources: $('#protResources').checked,
      verifyIntegrity: $('#protIntegrity').checked,
      stripManifestMetadata: true,
      antiTamper: $('#protAntiTamper').checked,
      addHoneypots: $('#protHoney').checked,
      addWatermark: $('#protWm').checked,
      embedReportFile: false,
      watermarkText: $('#protWmText').value || 'Hayırdır aslanım bizi mi yicen?',
    };
    const { result, error } = await jg.protect(jobId, cfg);
    offEvent();
    btn.disabled = false;
    if (error || !result) {
      $('#protStatus').innerHTML = `<div style="display:flex;align-items:center;gap:8px;color:var(--err);font-size:12.5px">${icon('alert')}<span>${esc(error || 'Koruma başarısız')}</span></div>`;
      toastError(error || 'Koruma başarısız');
      setScene({ mode: 'error' }, 3500);
      return;
    }
    setScene({ mode: 'done' }, 3500);
    toast('JAR ' + result.layersApplied + ' katmanla korundu!', 'ok', 5000);
    $('#protStatus').innerHTML = `
      <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
        <span style="font-size:12.5px;color:var(--text-2)">Tamamlandı (${fmtDur(result.durationMs)}) — ${fmtNum(result.classesProtected)} sınıf · ${result.layersApplied} katman · ${fmtNum(result.stringsEncrypted)} string · ${fmtNum(result.numbersObfuscated)} sayı</span>
        <button class="btn sm" id="protReveal">${icon('folder')}Klasörde Göster</button>
      </div>`;
    $('#protReveal').addEventListener('click', () => jg.show(result.output));
  });
  setHome('homeProtect');
}

// ======================================================================== history

async function renderHistory() {
  const list = await jg.getHistory();
  const host = $('#history');
  if (!list.length) {
    host.innerHTML = stateCard({ ic: 'history', title: 'Geçmiş boş', text: 'Çıkardığın projeler burada listelenir; tek tıkla yeniden açabilirsin.', actions: [{ id: 'histPick', label: 'JAR çıkar', icon: 'jar', primary: true }] });
    $('#histPick').addEventListener('click', () => { go('home'); pickJars(); });
    return;
  }
  host.innerHTML = list.map((h, i) => `
    <div class="glass h-card" data-i="${i}">
      <div class="h-top">
        <div class="q-icon">${h.icon ? `<img src="${h.icon}" alt="">` : icon('cube')}</div>
        <div class="cell"><div class="h-name">${esc(h.name)}</div>
        <div class="h-sub">${esc([h.loader, h.version ? 'v' + h.version : null, h.mcVersion ? 'MC ' + h.mcVersion : null].filter(Boolean).join(' · '))}</div></div>
      </div>
      <div class="h-stats">
        <span>${icon('filecode')}${fmtNum(h.decompiled)} dosya</span>
        ${h.repaired ? `<span>${icon('wrench')}${fmtNum(h.repaired)} onarım</span>` : ''}
        <span>${icon('clock')}${new Date(h.date).toLocaleString('tr-TR', { dateStyle: 'short', timeStyle: 'short' })}</span>
      </div>
      <div class="h-actions">
        ${h.exists ? `<button class="btn" data-act="browse">${icon('code')}Gezgin</button><button class="btn ghost" data-act="folder">${icon('folder')}Klasör</button>` : '<span class="muted small">Klasör silinmiş</span>'}
        <div class="grow"></div>
        <button class="icon-btn" data-act="remove" title="Listeden kaldır" aria-label="Listeden kaldır">${icon('trash')}</button>
      </div>
    </div>`).join('');
  $$('.h-card', host).forEach((card) => {
    const h = list[Number(card.dataset.i)];
    $$('[data-act]', card).forEach((b) => b.addEventListener('click', async () => {
      if (b.dataset.act === 'browse') openBrowser(h.output, h.name);
      if (b.dataset.act === 'folder') jg.open(h.output);
      if (b.dataset.act === 'remove') { await jg.removeHistory(h.output); renderHistory(); }
    }));
  });
}

// ======================================================================== settings

// ---- motion: every animation duration in motion.css is multiplied by --anim
const ANIM_PRESETS = [[0, 'Kapalı'], [0.5, 'Hızlı'], [1, 'Normal'], [1.6, 'Yavaş']];

function applyMotion(s) {
  const v = Math.max(0, Math.min(3, Number(s.animSpeed ?? 1)));
  const root = document.documentElement;
  root.style.setProperty('--anim', String(v));
  root.dataset.anim = v === 0 ? 'off' : 'on';
  setScene({ quality: s.scene3d });
}

function animLabel(v) {
  if (!v) return 'kapalı';
  return `x${v.toFixed(1)} · ${Math.round(200 * v)} ms`;
}

function renderMotionPanel(host) {
  const s = state.settings;
  const v = Number(s.animSpeed ?? 1);
  host.innerHTML = `
    <div class="panel-title">${icon('palette')}Görünüm</div>
    <div class="opt col">
      <div class="opt-text"><b>Tema</b><span>Sistem seçilirse Windows'un koyu/açık ayarını izler</span></div>
      <div class="seg" id="segTheme">${[['dark', 'Koyu'], ['light', 'Açık'], ['system', 'Sistem']].map(([tv, l]) => `<button data-v="${tv}" class="${tv === s.theme ? 'on' : ''}">${l}</button>`).join('')}</div>
    </div>
    <div class="opt col">
      <div class="opt-text"><b>3D arka plan</b><span id="sceneNote">${esc(sceneNote())}</span></div>
      <div class="seg" id="segScene">${[['off', 'Kapalı'], ['low', 'Düşük'], ['high', 'Yüksek']].map(([tv, l]) => `<button data-v="${tv}" class="${tv === s.scene3d ? 'on' : ''}">${l}</button>`).join('')}</div>
    </div>
    <div class="opt col">
      <div class="opt-text"><b>Animasyon süresi</b><span>Sayfa geçişleri, düğmeler ve bildirimler. Kapalı seçilirse 3D sahne de sabit durur.</span></div>
      <div class="seg" id="segAnim">${ANIM_PRESETS.map(([pv, l]) => `<button data-v="${pv}" class="${pv === v ? 'on' : ''}">${l}</button>`).join('')}</div>
      <div class="anim-range">
        <input type="range" id="animRange" min="0" max="3" step="0.1" value="${v}" aria-label="Animasyon süresi çarpanı">
        <output id="animOut">${animLabel(v)}</output>
      </div>
    </div>`;
  $$('#segTheme button', host).forEach((b) => b.addEventListener('click', () => saveSettings({ theme: b.dataset.v })));
  $$('#segScene button', host).forEach((b) => b.addEventListener('click', () => saveSettings({ scene3d: b.dataset.v })));
  const set = async (nv, save = true) => {
    nv = Math.round(nv * 10) / 10;
    state.settings.animSpeed = nv;
    applyMotion(state.settings);
    $('#animRange', host).value = nv;
    $('#animOut', host).textContent = animLabel(nv);
    $$('#segAnim button', host).forEach((b) => b.classList.toggle('on', Number(b.dataset.v) === nv));
    if (save) await saveSettings({ animSpeed: nv });
  };
  $$('#segAnim button', host).forEach((b) => b.addEventListener('click', () => set(Number(b.dataset.v))));
  $('#animRange', host).addEventListener('input', (e) => set(Number(e.target.value), false));
  $('#animRange', host).addEventListener('change', (e) => set(Number(e.target.value)));
}

function sceneNote() {
  if (state.settings.scene3d === 'off') return 'Kapalı: sabit, sade bir arka plan gösterilir';
  if (sceneState.failed) return 'Bu bilgisayarda WebGL kullanılamıyor, sabit arka plan gösteriliyor';
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) return 'Windows\'ta animasyonlar kapalı olduğu için sahne hareketsiz';
  return 'Ekran kartı zorlanırsa kalite kendiliğinden düşer';
}

async function renderSettings() {
  const s = state.settings;
  const host = $('#settings');
  host.innerHTML = `
    <div class="glass panel" id="setMotion"></div>
    <div class="glass panel" id="setDefaults"></div>
    <div class="glass panel" id="setPasses"></div>
    <div class="glass panel">
      <div class="panel-title">${icon('folder')}Çıktı konumu</div>
      <div class="opt col">
        <div class="seg" id="segOut">
          <button data-v="next" class="${s.outputMode !== 'custom' ? 'on' : ''}">JAR'ın yanına</button>
          <button data-v="custom" class="${s.outputMode === 'custom' ? 'on' : ''}">Özel klasör</button>
        </div>
        <div class="row">
          <div class="field">${icon('folder')}<span class="out-path"><bdi dir="ltr">${esc(s.outputMode === 'custom' && s.outputDir ? s.outputDir : '<jar klasörü>\\<ad>-src')}</bdi></span></div>
          <button class="btn" id="setPickOut">Seç</button>
        </div>
      </div>
      ${toggleRow('openBrowserOnDone', 'Bitince gezgini aç', 'Tek JAR sorunsuz bitince kaynak kod doğrudan Kod Gezgini\'nde açılır')}
    </div>
    <div class="glass panel">
      <div class="panel-title">${icon('keyboard')}Klavye kısayolları</div>
      <div class="keys">${SHORTCUTS.map(([k, d]) => `<kbd>${k}</kbd><span>${d}</span>`).join('')}</div>
    </div>
    <div class="glass panel" id="setSystem"><div class="panel-title">${icon('coffee')}Sistem</div><div class="muted">Yükleniyor…</div></div>
    <div class="glass panel">
      <div class="panel-title">${icon('info')}Hakkında</div>
      <dl class="about-list">
        <dt>Ana decompiler</dt><dd>Vineflower 1.12.0</dd>
        <dt>Onarım</dt><dd>Vineflower 1.10.1 · CFR 0.152 · Procyon 0.6.0 · JD-Core 1.1.3</dd>
        <dt>Bytecode</dt><dd>ASM 9.11.1</dd>
        <dt>Eşlemeler</dt><dd>Mojang (resmi), Yarn, Intermediary, MCPConfig, MCP</dd>
      </dl>
      <p class="muted small">Eşlemeler ilk kullanımda indirilip önbelleğe alınır; sonrasında çevrimdışı da çalışır.</p>
    </div>`;
  renderMotionPanel($('#setMotion'));
  renderOptionsDefaults($('#setDefaults'));
  renderPasses($('#setPasses'));
  $$('#segOut button').forEach((b) => b.addEventListener('click', async () => {
    if (b.dataset.v === 'custom' && !state.settings.outputDir) {
      const d = await jg.pickFolder('Çıktı klasörü');
      if (!d) return;
      await saveSettings({ outputMode: 'custom', outputDir: d });
    } else await saveSettings({ outputMode: b.dataset.v });
    renderSettings();
  }));
  $('#setPickOut').addEventListener('click', async () => {
    const d = await jg.pickFolder('Çıktı klasörü');
    if (d) { await saveSettings({ outputMode: 'custom', outputDir: d }); renderSettings(); }
  });
  $$('#settings [data-toggle]').forEach((inp) => inp.addEventListener('change', () => saveSettings({ [inp.dataset.toggle]: inp.checked })));

  if (!state.info) state.info = await jg.info();
  const info = state.info;
  const size = await jg.cacheSize();
  $('#setSystem').innerHTML = `
    <div class="panel-title">${icon('coffee')}Sistem</div>
    <dl class="about-list">
      <dt>Java</dt><dd>${esc(info.javaVersion || 'bulunamadı')} ${info.bundled ? '<span class="badge soft">dahili</span>' : ''}</dd>
      <dt>Bellek</dt><dd>${esc(info.heap)}</dd>
      <dt>Önbellek</dt><dd>${fmtSize(size)}</dd>
      <dt>Sürüm</dt><dd>JarGlass ${esc(info.appVersion)}</dd>
    </dl>
    <div class="action-bar" style="margin-top:14px">
      <button class="btn" id="setClearCache">${icon('trash')}Eşleme önbelleğini temizle</button>
    </div>`;
  $('#setClearCache').addEventListener('click', async () => { await jg.clearCache(); toast('Önbellek temizlendi'); renderSettings(); });
}

/** Motorun deobfuscation adımları, varsayılan sırayla: ad ve ne yaptığı. */
const DEOBF_PASSES = {
  vm: ['Sanal makine (Radon VM)', 'Yalnız Radon\'un sanal makinesini geri çevirir. Başkaları, JarGlass\'ın kendi VM katmanı dahil, çözülmez'],
  calls: ['Gizlenmiş çağrılar', 'invokedynamic arkasına saklanan metot ve alan erişimlerini düz çağrıya çevirir'],
  reflect: ['Yansıma (reflection) çağrıları', 'Adı sabit yazılmış getMethod(…).invoke(…) çağrısını düz çağrıya çevirir; emin değilse dokunmaz'],
  zkm: ['ZKM · Allatori · sabitler · Unicode adlar', 'ZKM anahtarları, Allatori metinleri ve okunamayan adlar'],
  flow: ['Sahte dallar ve try/catch', 'Hiç çalışmayan dalları ve yalnız kafa karıştıran hata yakalayıcıları siler'],
  strings: ['Şifreli metin ve sayılar', 'Çözücüler jar çalıştırılmadan, ayrı bir yorumlayıcıda hesaplanır'],
  fold: ['Sabit hesap, sahte koşul ve ölü kod', 'Sonucu baştan belli olan hesap ve koşulları sadeleştirir'],
  flatten: ['Düzleştirilmiş akış', 'Durum değişkeniyle dönen switch döngüsünü if ve döngülere geri açar'],
  bridges: ['Köprü metot adları', 'Farklı ad verilmiş köprü ve asıl metodu yeniden aynı adda birleştirir'],
  leftovers: ['Koruma kalıntıları', 'Artık çağrılmayan çözücü metotları ve boş tabloları siler'],
};

function renderPasses(host) {
  const list = state.settings.deobfPasses;
  const ids = Object.keys(DEOBF_PASSES);
  const off = state.settings.deobfuscate === false;
  const isDefault = list.every((p, i) => p.on && p.id === ids[i]);
  host.innerHTML = `
    <div class="panel-title">${icon('wrench')}Deobfuscation adımları</div>
    <p class="muted small" id="passNote">${off ? 'Deobfuscation kapalı olduğu için hiçbiri çalışmaz.' : 'Yukarıdan aşağıya çalışır. Bir adım bir sınıfı bozarsa o sınıf kendiliğinden önceki haline döner.'}</p>
    <ol class="pass-list" aria-label="Deobfuscation adımları, çalışma sırasıyla" aria-describedby="passNote">${list.map((p, i) => {
      const [name, what] = DEOBF_PASSES[p.id];
      return `<li class="opt" data-pass="${p.id}">
        <span class="pass-no" aria-hidden="true">${i + 1}</span>
        <div class="opt-text"><b>${name}</b><span id="pass-${p.id}">${what}</span></div>
        <button class="icon-btn up" data-move="-1" aria-label="${name}: yukarı taşı" title="Yukarı taşı" ${off || i === 0 ? 'disabled' : ''}>${icon('chevron')}</button>
        <button class="icon-btn down" data-move="1" aria-label="${name}: aşağı taşı" title="Aşağı taşı" ${off || i === list.length - 1 ? 'disabled' : ''}>${icon('chevron')}</button>
        <label class="switch"><input type="checkbox" aria-label="${name}" aria-describedby="pass-${p.id}" ${p.on ? 'checked' : ''} ${off ? 'disabled' : ''}><i></i></label>
      </li>`;
    }).join('')}</ol>
    <div class="action-bar">
      <button class="btn" id="passReset" ${isDefault ? 'disabled' : ''}>Varsayılana dön</button>
      <span class="muted small" id="passSaid" role="status"></span>
    </div>`;
  // Kaydetmek ayarları yeniden çizer: odak aynı düğmeye döner, sonuç ekran okuyucuya söylenir.
  const save = async (next, said, focus) => {
    await saveSettings({ deobfPasses: next });
    const el = focus.map((q) => $(q)).find((x) => x && !x.disabled);
    if (el) el.focus();
    $('#passSaid').textContent = said;
  };
  $$('[data-move]', host).forEach((b) => b.addEventListener('click', () => {
    const { pass } = b.closest('li').dataset;
    const next = [...list];
    const i = next.findIndex((p) => p.id === pass), to = i + Number(b.dataset.move);
    next.splice(to, 0, next.splice(i, 1)[0]);
    const at = (dir) => `[data-pass="${pass}"] .${dir}`;
    save(next, `${DEOBF_PASSES[pass][0]}: ${to + 1}. sırada`, b.classList.contains('up') ? [at('up'), at('down')] : [at('down'), at('up')]);
  }));
  $$('input', host).forEach((inp) => inp.addEventListener('change', () => {
    const { pass } = inp.closest('li').dataset;
    save(list.map((p) => (p.id === pass ? { id: p.id, on: inp.checked } : p)), `${DEOBF_PASSES[pass][0]}: ${inp.checked ? 'açık' : 'kapalı'}`, [`[data-pass="${pass}"] input`]);
  }));
  $('#passReset', host).addEventListener('click', () => save(ids.map((id) => ({ id, on: true })), 'Varsayılan sıraya dönüldü', ['[data-pass] input']));
}

function renderOptionsDefaults(host) {
  const s = state.settings;
  const choices = mappingChoices(null);
  host.innerHTML = `
    <div class="panel-title">${icon('settings')}Varsayılan seçenekler</div>
    <div class="opt col">
      <div class="opt-text"><b>İsim eşlemesi</b><span>Otomatik: Fabric → Mojang (yoksa Yarn), Forge 1.17+ → Mojang, eski Forge → MCP</span></div>
      <div class="seg" id="setSegMap">${choices.map(([v, l]) => `<button data-v="${v}" class="${v === s.mapping ? 'on' : ''}">${l}</button>`).join('')}</div>
    </div>
    ${toggleRow('nested', 'İç içe JAR\'lar', 'Jar-in-Jar / JarJar içindeki kütüphaneleri de çıkar')}
    ${toggleRow('repair', 'Akıllı onarım', 'Çözülemeyen metotları diğer decompiler\'larla onar')}
    ${toggleRow('deobfuscate', 'Deobfuscation', 'Obfuscator izlerini geri çevir, karartılmış alanlara isim ver')}
    ${toggleRow('zip', 'ZIP de oluştur', 'Kaynak klasörünün yanına .zip koy')}
    ${toggleRow('kotlin', 'Kotlin olarak yaz (.kt)', 'Deneysel Kotlin çıktısı')}
    ${toggleRow('renameObfuscated', 'Karartılmış isimleri düzelt', 'a, b, aa gibi adlara okunur ad verir, tablosunu yazar')}
    ${toggleRow('skipLibraries', 'Gömülü kütüphaneleri atla', 'Bilinen açık kaynak kütüphaneleri yazma, sadece modun kendi kodu')}
    <div class="opt col">
      <div class="opt-text"><b>Java belleği</b><span>Büyük JAR'larda "bellek yetmedi" görürsen artır. Otomatik: boş belleğe göre seçilir; yetmezse iş bir kez daha geniş bellekle denenir</span></div>
      <div class="seg" id="setSegHeap">${[0, 2, 4, 6, 8, 12].map((v) => `<button data-v="${v}" class="${v === (s.heapGb || 0) ? 'on' : ''}">${v ? v + ' GB' : 'Otomatik'}</button>`).join('')}</div>
    </div>`;
  $$('#setSegMap button', host).forEach((b) => b.addEventListener('click', () => {
    saveSettings({ mapping: b.dataset.v });
  }));
  $$('#setSegHeap button', host).forEach((b) => b.addEventListener('click', () => {
    state.info = null; // gösterilen bellek değeri yenilensin
    saveSettings({ heapGb: Number(b.dataset.v) });
  }));
}

