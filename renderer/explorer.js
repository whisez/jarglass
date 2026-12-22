'use strict';
// Kod Gezgini: dosya ağacı, sekmeler, kod görünümü, geri/ileri, tanıma git, kullanımlar, yan bölme, dışa aktarma.

const B = {
  root: null, title: '', files: null,
  tabs: [], tab: null,           // sekme: {file, rel, pinned, res, lines, maxLen, scroll, at}
  back: [], fwd: [],
  tree: null, rows: [], list: null,
  caret: null,                   // {line, col, word} — son tıklanan yer
  side: null,                    // {mode, seq, view, marks, member}
  get current() { return this.tab ? this.tab.file : null; },
  get text() { return this.tab?.res?.text || ''; },
  get view() { return this.tab?.view || null; },
};
const TAB_LIMIT = 24;
const absOf = (rel) => B.root + sep(B.root) + rel.split('/').join(sep(B.root));
const isSource = (f) => /\.(java|kt)$/i.test(f || '');

function bindBrowser() {
  let t = 0;
  $('#treeSearch').addEventListener('input', () => { clearTimeout(t); t = setTimeout(runSearch, S.kind === 'file' ? 90 : 240); });
  $('#treeSearch').addEventListener('keydown', (e) => {
    if (e.key === 'ArrowDown') { e.preventDefault(); $('#tree').focus(); B.list?.setActive(0); }
    if (e.key === 'Enter' && B.list?.hits?.length) B.list.openHit(0);
  });
  $('#btnCopy').addEventListener('click', async () => { if (B.text) { await navigator.clipboard.writeText(B.text); toast('Kopyalandı'); } });
  $('#btnReveal').addEventListener('click', () => { if (B.current) jg.show(B.current); else if (B.root) jg.open(B.root); });
  $('#btnVscode').addEventListener('click', async () => { if (B.root && !(await jg.vscode(B.root))) toast('VS Code bulunamadı', 'err'); });
  $('#btnExport').addEventListener('click', () => { if (B.tab) exportRel(B.tab.rel); });
  $('#btnBack').addEventListener('click', () => travel(-1));
  $('#btnFwd').addEventListener('click', () => travel(1));
  $('#btnSide').addEventListener('click', () => toggleSide());
  $('#sideMode').addEventListener('change', () => loadSide());
  $('#sideClose').addEventListener('click', () => toggleSide(false));
  $('#panelClose').addEventListener('click', closePanel);
  $('#tabs').addEventListener('click', (e) => {
    const el = e.target.closest('.tab');
    if (!el) return;
    const tab = B.tabs[el.dataset.i];
    if (e.target.closest('.tab-x')) closeTab(tab); else if (tab !== B.tab) { remember(); showTab(tab); }
  });
  $('#tabs').addEventListener('auxclick', (e) => { const el = e.target.closest('.tab'); if (el && e.button === 1) { e.preventDefault(); closeTab(B.tabs[el.dataset.i]); } });
  $('#tabs').addEventListener('dblclick', (e) => { const el = e.target.closest('.tab'); if (el) { B.tabs[el.dataset.i].pinned = true; renderTabs(); } });
  $('#tabs').addEventListener('wheel', (e) => { if (e.deltaY) $('#tabs').scrollLeft += e.deltaY; }, { passive: true });
  wireModInfo();
  const code = $('#code');
  code.addEventListener('click', onCodeClick);
  code.addEventListener('contextmenu', (e) => { if (setCaret(e)) { e.preventDefault(); openMenu(e.clientX, e.clientY, codeMenu()); } });
  const ctrl = (e) => code.classList.toggle('linking', e.ctrlKey);
  window.addEventListener('keydown', ctrl);
  window.addEventListener('keyup', ctrl);
  window.addEventListener('blur', () => code.classList.remove('linking'));
  $('#tree').addEventListener('contextmenu', (e) => {
    const row = e.target.closest('.vl-row');
    const n = row && B.list?.nodes && B.rows[row.dataset.i];
    if (!n) return;
    e.preventDefault();
    openMenu(e.clientX, e.clientY, [
      { label: n.dir ? 'Bu paketi dışa aktar…' : 'Dosyayı dışa aktar…', icon: 'upload', run: () => exportRel(n.rel) },
      { label: 'Klasörde göster', icon: 'folder', run: () => jg.show(absOf(n.rel)) },
      { label: 'Yolu kopyala', icon: 'copy', run: () => { navigator.clipboard.writeText(absOf(n.rel)); toast('Yol kopyalandı'); } },
    ]);
  });
  // farenin geri/ileri düğmeleri
  window.addEventListener('mouseup', (e) => { if (currentView() === 'browser' && (e.button === 3 || e.button === 4)) { e.preventDefault(); travel(e.button === 3 ? -1 : 1); } });
}

/** app.js onKey'in sorduğu kısayollar; true: işlendi. */
function explorerKey(e) {
  if (currentView() !== 'browser' || !B.root) return false;
  if (e.altKey && !e.ctrlKey && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) { travel(e.key === 'ArrowLeft' ? -1 : 1); return true; }
  if (e.key === 'F2') { if (!$('#miOverlay').classList.contains('show')) renameAtCaret(); return true; }
  if (e.key === 'F12') { if (e.shiftKey) findUsages(); else goToDefinition(); return true; }
  if (e.ctrlKey && e.key === 'Tab' && B.tabs.length > 1) {
    const i = B.tabs.indexOf(B.tab);
    remember();
    showTab(B.tabs[(i + (e.shiftKey ? -1 : 1) + B.tabs.length) % B.tabs.length]);
    return true;
  }
  if (e.ctrlKey && e.key.toLowerCase() === 'b') { toggleSide(); return true; }
  return false;
}

// ======================================================================== proje aç

async function openBrowser(root, title) {
  if (!(await jg.allow(root))) { toast('Bu klasör açılamıyor', 'err', 5000, 'Silinmiş ya da JarGlass çıktısı değil.'); return; }
  const same = B.root === root;
  Object.assign(B, { root, title: title || basename(root), files: null, tabs: [], tab: null, back: [], fwd: [], caret: null });
  setSearchKind('file');
  $('#treeSearch').value = '';
  toggleSide(false);
  closePanel();
  showEmptyFile();
  $('#treeTitle').textContent = B.title;
  $('#treeTitle').title = root;
  if (!same) { B.tree = null; B.rows = []; }
  go('browser');
  $('#tree').replaceChildren(msgEl('Dosyalar okunuyor…', true));
  B.files = await jg.walk(root);
  if (B.root !== root) return;
  B.tree = buildTree(B.files);
  // src/main/java altını ilk dallanmaya kadar aç
  for (let n = find(B.tree, 'src'); n; n = n.kids.length === 1 && n.kids[0].dir ? n.kids[0] : find(n, 'main') || find(n, 'java')) n.open = true;
  showTree();
}
const find = (n, name) => n.kids.find((k) => k.dir && k.name === name);

function msgEl(text, busy) {
  const d = document.createElement('div');
  d.className = 'tree-msg' + (busy ? ' row' : '');
  if (busy) d.innerHTML = '<div class="spinner"></div>';
  d.append(text);
  return d;
}

// ======================================================================== ağaç

/** Düz yol listesinden ağaç; java kökünün altındaki tek çocuklu paketler birleştirilir (com.example.mod). */
function buildTree(files) {
  const root = { name: '', rel: '', dir: true, kids: [], map: new Map(), open: true };
  for (const f of files) {
    let at = root;
    const parts = f.split('/');
    for (let i = 0; i < parts.length - 1; i++) {
      let next = at.map.get(parts[i]);
      if (!next) { next = { name: parts[i], rel: parts.slice(0, i + 1).join('/'), dir: true, kids: [], map: new Map(), open: false }; at.map.set(parts[i], next); at.kids.push(next); }
      at = next;
    }
    at.kids.push({ name: parts[parts.length - 1], rel: f, dir: false });
  }
  const finish = (n, java) => {
    if (java) while (n.kids.length === 1 && n.kids[0].dir) { const k = n.kids[0]; n.name += '.' + k.name; n.rel = k.rel; n.kids = k.kids; n.pkg = true; }
    n.map = null;
    n.count = 0;
    for (const k of n.kids) { if (k.dir) finish(k, java || /^java\d*$/.test(n.name)); n.count += k.dir ? k.count : 1; }
    n.kids.sort((a, b) => (a.dir === b.dir ? a.name.localeCompare(b.name, 'en') : a.dir ? -1 : 1));
  };
  finish(root, false);
  return root;
}

function flatten() {
  const out = [];
  const visit = (n, depth) => { for (const k of n.kids) { k.depth = depth; k.parent = n; out.push(k); if (k.dir && k.open) visit(k, depth + 1); } };
  if (B.tree) visit(B.tree, 0);
  B.rows = out;
}

function fileIcon(name) {
  if (/\.(java|kt)$/i.test(name)) return icon('filecode', 'ic java');
  if (/\.(png|jpe?g|gif|webp|ico|bmp)$/i.test(name)) return icon('image', 'ic');
  if (/\.(jar|zip)$/i.test(name)) return icon('zip', 'ic');
  if (/\.md$/i.test(name)) return icon('report', 'ic');
  return icon('file', 'ic');
}

function showTree() {
  if (!B.tree) return;
  flatten();
  if (!B.rows.length) { $('#tree').replaceChildren(msgEl('Klasör boş ya da erişilemiyor')); return; }
  const toggle = (n, open) => { n.open = open; flatten(); B.list.refresh(); };
  B.list = virtualList($('#tree'), {
    rowH: 26, role: 'tree', itemRole: 'treeitem', count: () => B.rows.length,
    attrs: (i) => { const n = B.rows[i]; return `aria-level="${n.depth + 1}"${n.dir ? ` aria-expanded="${n.open}"` : ''}`; },
    row: (i) => {
      const n = B.rows[i];
      return `<div class="node${n.open ? ' open' : ''}${B.tab && n.rel === B.tab.rel ? ' sel' : ''}" style="padding-left:${6 + n.depth * 14}px" title="${esc(n.name)}">${n.dir
        ? `${icon('chevron', 'tw')}${icon('folder', 'ic')}<span class="nm${n.pkg ? ' pk' : ''}">${esc(n.name)}</span><span class="ct">${fmtNum(n.count)}</span>`
        : `<span class="tw"></span>${fileIcon(n.name)}<span class="nm">${esc(n.name)}</span>`}</div>`;
    },
    open: (i, e) => { const n = B.rows[i]; if (n.dir) toggle(n, !n.open); else openFile(absOf(n.rel), 0, { pin: e.detail > 1 }); },
    key: (e, i) => {
      const n = B.rows[i];
      if (e.key === 'ArrowRight' && n.dir) { if (!n.open) toggle(n, true); else B.list.setActive(i + 1); return true; }
      if (e.key === 'ArrowLeft') { if (n.dir && n.open) toggle(n, false); else if (n.parent.rel) B.list.setActive(B.rows.indexOf(n.parent)); return true; }
      return false;
    },
  });
  B.list.nodes = true;
  revealInTree();
}

/** Açık dosyayı (ya da verilen klasörü) ağaçta açıp gösterir. */
function revealInTree(rel = B.tab?.rel, center = false) {
  if (!B.list?.nodes || !B.tree) return;
  if (rel) {
    let n = B.tree;
    while (n) {
      const k = n.kids.find((x) => x.rel === rel || (x.dir && rel.startsWith(x.rel + '/')));
      if (!k) break;
      if (k.dir) k.open = true;
      if (k.rel === rel) break;
      n = k.dir ? k : null;
    }
    flatten();
  }
  B.list.refresh();
  const i = rel ? B.rows.findIndex((r) => r.rel === rel) : -1;
  if (i >= 0) B.list.show(i, center);
}

// ======================================================================== sekmeler ve geçmiş

function renderTabs() {
  $('#tabs').hidden = !B.tabs.length;
  $('#tabs').innerHTML = B.tabs.map((t, i) => `<div class="tab${t === B.tab ? ' on' : ''}${t.pinned ? '' : ' peek'}" data-i="${i}" role="tab" aria-selected="${t === B.tab}" title="${esc(t.rel)}${t.pinned ? '' : '\n(önizleme: çift tıklayınca kalıcı olur)'}">${fileIcon(t.rel)}<span>${esc(t.rel.slice(t.rel.lastIndexOf('/') + 1))}</span><button class="tab-x" aria-label="Sekmeyi kapat">${icon('x')}</button></div>`).join('');
  $('#tabs .tab.on')?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
}

/** Şu anki yeri geçmişe yazar; yeni bir yere gidilirken çağrılır. */
function remember() {
  if (!B.tab) return;
  B.back.push(here());
  if (B.back.length > 100) B.back.shift();
  B.fwd = [];
}
const here = () => ({ file: B.tab.file, line: B.tab.view ? B.tab.view.topLine() : 1, at: B.tab.at });

async function travel(d) {
  const from = d < 0 ? B.back : B.fwd;
  const to = d < 0 ? B.fwd : B.back;
  const p = from.pop();
  if (!p) return;
  if (B.tab) to.push(here());
  await openFile(p.file, 0, { silent: true });
  if (B.tab?.view) { B.tab.at = p.at; B.view.scrollToTop(p.line); }
  syncFileButtons();
}

function closeTab(tab) {
  const i = B.tabs.indexOf(tab);
  if (i < 0) return;
  B.tabs.splice(i, 1);
  if (tab !== B.tab) { renderTabs(); return; }
  const next = B.tabs[Math.min(i, B.tabs.length - 1)];
  if (next) showTab(next); else showEmptyFile();
}
function closeFile() { if (B.tab) closeTab(B.tab); }

function showEmptyFile() {
  B.tab = null;
  B.caret = null;
  closeFind();
  $('#crumbs').innerHTML = '<span class="muted">Bir dosya seç</span>';
  $('#codeMeta').textContent = '';
  $('#code').onscroll = null;
  $('#code').innerHTML = `<div class="code-placeholder"><div class="code-stage" data-scene-anchor></div>${icon('filecode')}<span>Soldan bir dosya seç</span><small>Tek tık önizler, çift tık sekmede tutar. Ctrl+tık bir adın tanımına götürür.</small></div>`;
  renderTabs();
  syncFileButtons();
  if (B.list?.nodes) B.list.refresh();
}

function syncFileButtons() {
  for (const id of ['btnFind', 'btnCopy']) $('#' + id).disabled = !B.text;
  $('#btnExport').disabled = !B.tab;
  $('#btnSide').disabled = !isSource(B.current);
  $('#btnBack').disabled = !B.back.length;
  $('#btnFwd').disabled = !B.fwd.length;
}

async function openFile(file, line = 0, { pin = false, silent = false } = {}) {
  let tab = B.tabs.find((t) => t.file === file);
  if (!silent && B.tab && (B.tab.file !== file || line)) remember();
  if (!tab) {
    tab = { file, rel: file.slice(B.root.length + 1).split(/[\\/]/).join('/'), pinned: pin, scroll: 0, at: 0 };
    const peek = B.tabs.findIndex((t) => !t.pinned);
    if (peek >= 0) B.tabs[peek] = tab; else B.tabs.push(tab);
    if (B.tabs.length > TAB_LIMIT) B.tabs.splice(B.tabs.findIndex((t) => t !== tab), 1);
  }
  if (pin) tab.pinned = true;
  if (line) tab.at = line;
  await showTab(tab, line);
}

async function showTab(tab, line = 0) {
  if (B.tab?.view) B.tab.scroll = $('#code').scrollTop;
  B.tab = tab;
  B.caret = null;
  renderTabs();
  renderCrumbs(tab.rel);
  revealInTree();
  const code = $('#code');
  if (!tab.res) {
    code.onscroll = null;
    code.innerHTML = '<div class="code-placeholder"><div class="spinner"></div></div>';
    const res = await jg.read(tab.file);
    tab.res = res;
    if (typeof res.text === 'string') {
      res.text = res.text.replace(/\r\n?/g, '\n');
      tab.big = res.text.length > 1_500_000;
      tab.lines = tab.big ? res.text.split('\n').map(esc) : Syntax.render(res.text, tab.file);
      tab.maxLen = 0;
      for (const l of res.text.split('\n')) if (l.length > tab.maxLen) tab.maxLen = l.length;
    }
    if (B.tab !== tab) return;
  }
  const res = tab.res;
  tab.view = null;
  if (res.image) {
    code.onscroll = null;
    code.innerHTML = `<div class="img-view"><img src="${res.image}" alt=""></div>`;
    $('#codeMeta').textContent = fmtSize(res.size);
  } else if (res.error || res.binary) {
    code.onscroll = null;
    code.innerHTML = `<div class="code-placeholder">${icon(res.binary ? 'file' : 'alert')}<span>${esc(res.binary ? 'İkili dosya — önizleme yok' : res.error)}</span></div>`;
    $('#codeMeta').textContent = res.size ? fmtSize(res.size) : '';
  } else {
    $('#codeMeta').textContent = `${fmtNum(tab.lines.length)} satır · ${fmtSize(res.size)}${tab.big ? ' · renklendirme kapalı' : ''}`;
    tab.view = codeView(code, tab.lines, Math.min(tab.maxLen, 2000), { at: () => tab.at, painted: (win, first) => { paintFind(win, first); paintWord(win, first); } });
    if (line) tab.view.goTo(line); else code.scrollTop = tab.scroll;
    tab.view.redraw();
    if (!$('#findBar').hidden) runFind();
  }
  syncFileButtons();
  if (B.side && !isSource(tab.file)) toggleSide(false); else if (B.side) loadSide();
}

function renderCrumbs(rel) {
  const parts = rel.split('/');
  const src = parts.findIndex((p, i) => /^java\d*$/.test(p) && parts[i - 1] === 'main');
  const crumbs = src >= 0 ? [parts.slice(src + 1, -1).join('.'), parts[parts.length - 1]].filter(Boolean) : parts;
  $('#crumbs').title = rel;
  $('#crumbs').innerHTML = crumbs.map((c, i) => (i === crumbs.length - 1 ? `<b>${esc(c)}</b>` : `<span>${esc(c)}</span>${icon('chevron')}`)).join('');
}

// ======================================================================== kod görünümü

/* Yalnız görünen satırlar DOM'dadır; 100 bin satırlık dosya anında açılır. */
const LINE_H = 21;
function codeView(host, lines, maxLen, { at = () => 0, painted = null, cls = null } = {}) {
  const gutter = String(lines.length).length + 1;
  host.innerHTML = `<div class="vsizer" style="height:${lines.length * LINE_H + 40}px;width:calc(${maxLen}ch + ${gutter}ch + 90px)"><div class="vwin"></div></div>`;
  const win = $('.vwin', host);
  let last = -1;
  const draw = () => {
    const first = Math.max(0, Math.floor(host.scrollTop / LINE_H) - 40);
    if (first === last && win.childElementCount) return;
    last = first;
    const end = Math.min(lines.length, first + Math.ceil(host.clientHeight / LINE_H) + 80);
    const mark = at();
    let html = '';
    for (let j = first; j < end; j++) html += `<div class="l${j + 1 === mark ? ' at' : ''}${cls ? ' ' + cls(j) : ''}" data-l="${j + 1}"><i style="width:${gutter}ch">${j + 1}</i><s>${lines[j] || ' '}</s></div>`;
    win.style.transform = `translateY(${first * LINE_H + 10}px)`;
    win.innerHTML = html;
    if (painted) painted(win, first);
  };
  let raf = 0;
  host.onscroll = () => { cancelAnimationFrame(raf); raf = requestAnimationFrame(draw); };
  host.scrollTop = 0;
  host.scrollLeft = 0;
  draw();
  return {
    redraw() { last = -1; draw(); },
    goTo(n) { host.scrollTop = Math.max(0, (n - 1) * LINE_H - host.clientHeight / 3); this.redraw(); },
    topLine: () => Math.round(host.scrollTop / LINE_H) + 1,
    scrollToTop(n) { host.scrollTop = (n - 1) * LINE_H; this.redraw(); },
  };
}

// ======================================================================== imleç, tanıma git, kullanımlar

/** Tıklanan yerdeki adı B.caret'e yazar. */
function setCaret(e) {
  const row = e.target.closest?.('.l');
  if (!row || !B.view) return null;
  const p = document.caretPositionFromPoint(e.clientX, e.clientY);
  const s = row.lastElementChild;
  if (!p || !s.contains(p.offsetNode)) return null;
  const r = document.createRange();
  r.setStart(s, 0);
  r.setEnd(p.offsetNode, p.offset);
  const line = Number(row.dataset.l);
  const col = r.toString().length;
  const text = B.text.split('\n')[line - 1] || '';
  let a = Math.min(col, text.length);
  let b = a;
  while (a > 0 && /[\w$]/.test(text[a - 1])) a--;
  while (b < text.length && /[\w$]/.test(text[b])) b++;
  B.caret = { line, col, word: text.slice(a, b) };
  return B.caret;
}
function caretOffset() {
  if (!B.caret) return -1;
  let o = 0;
  for (let n = 1; n < B.caret.line; n++) o = B.text.indexOf('\n', o) + 1;
  return o + B.caret.col;
}

function onCodeClick(e) {
  if (e.button !== 0) return;
  if (!setCaret(e)) return;
  if (e.ctrlKey) { goToDefinition(); return; }
  if (String(window.getSelection())) return; // metin seçiliyor
  B.tab.at = B.caret.line;
  for (const l of $$('#code .l')) l.classList.toggle('at', Number(l.dataset.l) === B.tab.at);
  const win = $('#code .vwin');
  paintWord(win, Number(win.firstElementChild.dataset.l) - 1);
  if (B.side) syncSide();
}

/** Tıklanan adın ekrandaki öbür geçişlerini hafifçe boyar. */
function paintWord(win, first) {
  const w = B.caret?.word;
  if (!w || w.length < 2 || !isSource(B.current)) { CSS.highlights.delete('jg-word'); return; }
  const re = new RegExp('(?<![\\w$])' + escapeRe(w) + '(?![\\w$])', 'g');
  const lines = (B.tab.raw ||= B.text.split('\n'));
  const hl = new Highlight();
  for (let i = 0; i < win.children.length; i++) for (const m of (lines[first + i] || '').matchAll(re)) { const r = textRange(win.children[i].lastElementChild, m.index, w.length); if (r) hl.add(r); }
  CSS.highlights.set('jg-word', hl);
}

const NO_INDEX = 'Bu çıktı eski bir sürümle üretilmiş. JAR\'ı yeniden çıkarınca tanıma git, kullanımlar ve bytecode açılır.';

async function resolveCaret() {
  if (!B.caret?.word || !isSource(B.current)) { toast('Önce kodda bir ada tıkla', 'info'); return null; }
  const r = await jg.resolve(B.root, B.tab.rel, caretOffset());
  if (r?.noIndex) { toast(NO_INDEX, 'info', 6000); return null; }
  if (r?.error) { toast(r.error, 'err'); return null; }
  if (!r || !r.targets?.length) { toast(`“${B.caret.word}” bu JAR'da tanımlı değil`, 'info', 4200, 'Yerel değişken, JDK ya da dış kütüphane olabilir.'); return null; }
  return r;
}

async function goToDefinition() {
  const r = await resolveCaret();
  if (!r) return;
  const t = r.targets[0];
  if (r.targets.length === 1 && r.exact) {
    if (absOf(t.file) === B.current && t.line === B.caret?.line) { findUsages(); return; } // zaten tanımdayız
    openFile(absOf(t.file), t.line);
    return;
  }
  openPanel(`“${r.word}” için ${fmtNum(r.targets.length)} aday`, r.exact ? 'Birden fazla uyan tanım var.' : 'Nesnenin tipi kaynaktan anlaşılmadı; aynı adlı üyeler listelendi.',
    r.targets.map((x) => ({ file: x.file, line: x.line, main: x.label, sub: x.cls.replace(/\//g, '.') })));
}

async function findUsages() {
  const r = await resolveCaret();
  if (!r) return;
  if (r.targets.length > 1 && !r.exact) { toast('Nesnenin tipi anlaşılmadı', 'info', 5000, 'Önce tanıma git (F12), sonra tanımın üstünde kullanımları ara.'); goToDefinition(); return; }
  const t = r.targets[0];
  openPanel(`Kullanımlar: ${t.label}`, 'Aranıyor…', null);
  const seq = B.panelSeq;
  const { result, error } = await jg.usages(B.root, t);
  if (seq !== B.panelSeq) return;
  if (error) { openPanel(`Kullanımlar: ${t.label}`, error, []); return; }
  openPanel(`Kullanımlar: ${t.label}`, result.lines.length ? `${fmtNum(result.lines.length)} satır${result.truncated ? ' (ilk 2.000 metot)' : ''}` : 'Bu JAR içinde kullanılmıyor.',
    result.lines.map((u) => ({ file: u.file, line: u.line, main: u.text, sub: `${u.in} · ${u.file.slice(u.file.lastIndexOf('/') + 1)}:${u.line}`, code: true })));
}

/** items null: yükleniyor. */
function openPanel(title, note, items) {
  B.panelSeq = (B.panelSeq || 0) + 1;
  $('#panel').hidden = false;
  $('#panelTitle').textContent = title;
  $('#panelNote').textContent = note;
  const host = $('#panelList');
  if (!items) { host.replaceChildren(msgEl('Bytecode taranıyor…', true)); return; }
  virtualList(host, {
    rowH: 44, count: () => items.length,
    row: (i) => `<div class="res-item" title="${esc(items[i].file)}"><b class="${items[i].code ? 'code-line' : ''}">${esc(items[i].main)}</b><span>${esc(items[i].sub)}</span></div>`,
    open: (i) => openFile(absOf(items[i].file), items[i].line),
  });
  B.view?.redraw();
}
function closePanel() {
  B.panelSeq = (B.panelSeq || 0) + 1;
  $('#panel').hidden = true;
}

function codeMenu() {
  const word = B.caret?.word;
  const src = isSource(B.current) && word;
  const picked = String(window.getSelection());
  return [
    src && { label: `“${word}” tanımına git`, icon: 'code', key: 'F12', run: goToDefinition },
    src && { label: 'Kullanımlarını bul', icon: 'search', key: 'Shift+F12', run: findUsages },
    src && { label: 'Yeniden adlandır…', icon: 'wrench', key: 'F2', run: renameAtCaret },
    src && { label: 'Son ad değişikliğini geri al', icon: 'code', run: undoRename },
    word && { label: 'Tüm kaynaklarda ara', icon: 'text', run: () => { setSearchKind('text'); $('#treeSearch').value = word; runSearch(); } },
    (picked || word) && { label: picked ? 'Seçimi kopyala' : 'Adı kopyala', icon: 'copy', run: () => navigator.clipboard.writeText(picked || word) },
    { label: 'Dosyayı dışa aktar…', icon: 'upload', run: () => exportRel(B.tab.rel) },
  ].filter(Boolean);
}

/** Ortak sağ tık menüsü. */
function openMenu(x, y, items) {
  const m = $('#menu');
  const back = document.activeElement;
  m.innerHTML = items.map((it, i) => `<button role="menuitem" data-i="${i}">${icon(it.icon)}<span>${esc(it.label)}</span>${it.key ? `<kbd>${it.key}</kbd>` : ''}</button>`).join('');
  m.hidden = false;
  m.style.left = Math.min(x, innerWidth - m.offsetWidth - 8) + 'px';
  m.style.top = Math.min(y, innerHeight - m.offsetHeight - 8) + 'px';
  const close = (refocus) => { m.hidden = true; window.removeEventListener('pointerdown', outside, true); if (refocus) back?.focus?.(); };
  const outside = (e) => { if (!m.contains(e.target)) close(false); };
  window.addEventListener('pointerdown', outside, true);
  m.onclick = (e) => { const b = e.target.closest('button'); if (b) { close(true); items[b.dataset.i].run(); } };
  m.onkeydown = (e) => {
    const all = $$('button', m);
    const i = all.indexOf(document.activeElement);
    if (e.key === 'Escape' || e.key === 'Tab') { e.preventDefault(); e.stopPropagation(); close(true); }
    else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') { e.preventDefault(); all[(i + (e.key === 'ArrowDown' ? 1 : -1) + all.length) % all.length].focus(); }
  };
  $('button', m)?.focus();
}

async function exportRel(rel) {
  const r = await jg.exportPath(B.root, rel);
  if (r.canceled) return;
  if (r.error) { toast(r.error, 'err'); return; }
  toast(r.files > 1 ? `${fmtNum(r.files)} dosya aktarıldı` : 'Dosya aktarıldı', 'ok', 5000, r.path);
}

// ======================================================================== yan bölme: bytecode ya da başka bir motorun çıktısı

function toggleSide(on = !B.side) {
  if (on && !isSource(B.current)) return;
  B.side = on ? { seq: 0 } : null;
  $('#codeSplit').classList.toggle('split', on);
  $('#sidePane').hidden = !on;
  $('#btnSide').setAttribute('aria-pressed', String(on));
  B.view?.redraw();
  if (on) loadSide();
}

async function loadSide() {
  const side = B.side;
  const tab = B.tab;
  if (!side || !tab) return;
  const seq = ++side.seq;
  const mode = $('#sideMode').value;
  const host = $('#sideCode');
  side.view = null;
  host.onscroll = null;
  host.innerHTML = `<div class="code-placeholder"><div class="spinner"></div><span>${mode === 'bytecode' ? 'Bytecode okunuyor…' : 'Sınıf bu motorla çözülüyor…'}</span></div>`;
  $('#sideMeta').textContent = '';
  const fail = (msg) => { if (B.side === side && seq === side.seq) host.innerHTML = `<div class="code-placeholder">${icon('alert')}<span>${esc(msg)}</span></div>`; };
  const classes = await jg.classesIn(B.root, tab.rel);
  if (B.side !== side || seq !== side.seq) return;
  if (!Array.isArray(classes) || !classes.length) { fail(NO_INDEX); return; }
  const top = classes.reduce((a, c) => (c.name.length < a.name.length ? c : a));
  let text;
  side.marks = [];
  if (mode === 'bytecode') {
    const LIMIT = 40; // komut satırı uzunluğu sınırlı
    const names = [top, ...classes.filter((c) => c !== top && c.unit === top.unit).sort((a, b) => a.name.localeCompare(b.name))].slice(0, LIMIT).map((c) => c.name);
    const { result, error } = await jg.sourceBytecode(B.root, top.unit, names);
    if (B.side !== side || seq !== side.seq) return;
    if (error) { fail(error); return; }
    text = bytecodeText(result.classes, side.marks);
    $('#sideMeta').textContent = classes.length > LIMIT ? `ilk ${LIMIT} / ${fmtNum(classes.length)} sınıf` : `${fmtNum(classes.length)} sınıf`;
  } else {
    const { result, error } = await jg.sourceEngine(B.root, top.unit, top.name, mode);
    if (B.side !== side || seq !== side.seq) return;
    if (error) { fail(error); return; }
    text = result.source.replace(/\r\n?/g, '\n');
    $('#sideMeta').textContent = fmtDur(result.ms);
  }
  const raw = text.split('\n');
  side.raw = raw;
  side.at = 0;
  side.view = codeView(host, Syntax.render(text, mode === 'bytecode' ? 'x.bytecode' : 'x.java'), Math.min(2000, raw.reduce((m, l) => Math.max(m, l.length), 0)), { at: () => side.at });
  syncSide();
}

function bytecodeText(reports, marks) {
  const out = [];
  const dots = (s) => s.replace(/\//g, '.');
  for (const d of reports) {
    if (out.length) out.push('', '');
    marks.push({ cls: d.name, name: '', desc: '', line: out.length + 1 });
    out.push(`// ===== ${dots(d.name)}`, `${d.access} ${dots(d.name)}${d.superName ? ` extends ${dots(d.superName)}` : ''}${d.interfaces.length ? ` implements ${d.interfaces.map(dots).join(', ')}` : ''}`);
    for (const f of d.fields) out.push(`  ${f.access} ${f.name} : ${f.desc}${f.value != null ? ' = ' + f.value : ''}`.replace(/\n/g, '\\n'));
    for (const m of d.methods) {
      out.push('');
      marks.push({ cls: d.name, name: m.name, desc: m.desc, line: out.length + 1 });
      out.push(`  // ${m.access} ${m.name}${m.desc}`, ...m.listing.replace(/\s+$/, '').split('\n'));
    }
  }
  return out.join('\n');
}

/** Soldaki metot neyse sağda da onu gösterir. */
async function syncSide() {
  const side = B.side;
  if (!side?.view || !B.caret) return;
  const m = await jg.memberAt(B.root, B.tab.rel, caretOffset());
  if (B.side !== side || !side.view || !m || m.error) return;
  let line = 0;
  if (side.marks.length) line = (side.marks.find((k) => k.cls === m.cls && k.name === m.name && k.desc === m.desc) || side.marks.find((k) => k.cls === m.cls))?.line || 0;
  else {
    const nm = !m.name || m.name === '<init>' ? m.cls.slice(Math.max(m.cls.lastIndexOf('/'), m.cls.lastIndexOf('$')) + 1) : m.name;
    const args = m.desc ? (m.desc.slice(1, m.desc.indexOf(')')).match(/\[*(?:L[^;]+;|[A-Z])/g) || []).length : -1;
    const re = new RegExp(`^\\s*(?:@\\w+\\s+)*[\\w$.<>\\[\\], ?&]*\\b${escapeRe(nm)}\\s*\\((.*)`);
    const fits = side.raw.map((l, i) => [re.exec(l), i + 1]).filter(([x, n]) => x && !/^\s*(return|throw|new|else)\b/.test(side.raw[n - 1]) && /[{]\s*(\/\/.*)?$|throws/.test(side.raw[n - 1]));
    line = (fits.find(([x]) => { const p = x[1].slice(0, x[1].lastIndexOf(')')).replace(/<[^()]*>/g, ''); return (p.trim() ? p.split(',').length : 0) === args; }) || fits[0])?.[1] || 0;
  }
  if (line) { side.at = line; side.view.goTo(line); }
}
