'use strict';
// Arama: Ctrl+F açık dosyada, Ctrl+Shift+F projenin bütün metin dosyalarında.
// app.js'ten önce yüklenir; buradaki işlevler app.js'in $, B, openFile gibi ortak adlarını çağrı anında kullanır.

const S = { kind: 'file', regex: false, matchCase: false, seq: 0, hits: [], at: -1, re: null, query: '' };
const FIND_LIMIT = 20000;

const escapeRe = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

function bindSearch() {
  let t = 0;
  $('#findInput').addEventListener('input', () => { clearTimeout(t); t = setTimeout(() => runFind(true), 90); });
  $('#findInput').addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); stepFind(e.shiftKey ? -1 : 1); } });
  $('#findPrev').addEventListener('click', () => stepFind(-1));
  $('#findNext').addEventListener('click', () => stepFind(1));
  $('#findClose').addEventListener('click', closeFind);
  $('#btnFind').addEventListener('click', openFind);
  $('#searchKind').addEventListener('change', () => { setSearchKind($('#searchKind').value); $('#treeSearch').focus(); runSearch(); });
  for (const [id, key] of [['btnRegex', 'regex'], ['btnCase', 'matchCase']]) {
    $('#' + id).addEventListener('click', () => { S[key] = !S[key]; $('#' + id).setAttribute('aria-pressed', String(S[key])); $('#treeSearch').focus(); runSearch(); });
  }
}

// ------------------------------------------------------------------ açık dosyada arama

function openFind() {
  if (!B.view) return;
  const picked = String(window.getSelection()).trim();
  $('#findBar').hidden = false;
  if (picked && picked.length < 200 && !picked.includes('\n')) $('#findInput').value = picked;
  $('#findInput').focus();
  $('#findInput').select();
  runFind(true);
}

function closeFind() {
  const hadFocus = $('#findBar').contains(document.activeElement);
  $('#findBar').hidden = true;
  S.hits = [];
  S.at = -1;
  S.re = null;
  CSS.highlights.delete('jg-find');
  CSS.highlights.delete('jg-find-now');
  if (hadFocus) $('#btnFind').focus();
}

/** jump: ilk eşleşmeye kaydır (yazarken); dosya değişince yalnız sayıyı tazeler. */
function runFind(jump = false) {
  const q = $('#findInput').value;
  S.hits = [];
  S.at = -1;
  S.re = q ? new RegExp(escapeRe(q), 'gi') : null;
  if (S.re && B.view) {
    const lines = B.text.replace(/\r\n?/g, '\n').split('\n');
    for (let n = 0; n < lines.length && S.hits.length < FIND_LIMIT; n++) {
      S.re.lastIndex = 0;
      for (let m; (m = S.re.exec(lines[n])) && S.hits.length < FIND_LIMIT;) S.hits.push({ line: n, col: m.index, len: m[0].length });
    }
  }
  if (S.hits.length) {
    const top = Math.floor($('#code').scrollTop / LINE_H);
    S.at = Math.max(0, S.hits.findIndex((h) => h.line >= top));
  }
  showFind(jump);
}

function stepFind(d) {
  if (!S.hits.length) return;
  S.at = (S.at + d + S.hits.length) % S.hits.length;
  showFind(true);
}

function showFind(jump) {
  const n = S.hits.length;
  $('#findCount').textContent = !$('#findInput').value ? '' : n ? `${fmtNum(S.at + 1)} / ${fmtNum(n)}${n >= FIND_LIMIT ? '+' : ''}` : 'Sonuç yok';
  $('#findPrev').disabled = $('#findNext').disabled = !n;
  if (!B.view) return;
  const code = $('#code');
  const hit = S.hits[S.at];
  if (jump && hit) {
    const y = hit.line * LINE_H;
    if (y < code.scrollTop + LINE_H || y > code.scrollTop + code.clientHeight - 3 * LINE_H) code.scrollTop = Math.max(0, y - code.clientHeight / 3);
  }
  B.view.redraw();
  const now = [...(CSS.highlights.get('jg-find-now') || [])][0];
  if (jump && now) {
    // uzun satırda eşleşme ekranın sağında kalmasın
    const r = now.getBoundingClientRect();
    const c = code.getBoundingClientRect();
    if (r.right > c.right - 20 || r.left < c.left + 80) code.scrollLeft += r.left - c.left - c.width / 3;
  }
}

/** Ekrandaki satırlarda eşleşmeleri boyar; satırlar sanal olduğu için her çizimde yeniden çağrılır. */
function paintFind(win, first) {
  if (!S.re || !S.hits.length) { CSS.highlights.delete('jg-find'); CSS.highlights.delete('jg-find-now'); return; }
  const all = new Highlight();
  const now = new Highlight();
  const rows = win.children;
  let lo = 0;
  let hi = S.hits.length;
  while (lo < hi) { const mid = (lo + hi) >> 1; if (S.hits[mid].line < first) lo = mid + 1; else hi = mid; }
  for (let i = lo; i < S.hits.length && S.hits[i].line < first + rows.length; i++) {
    const h = S.hits[i];
    const range = textRange(rows[h.line - first].lastElementChild, h.col, h.len);
    if (range) (i === S.at ? now : all).add(range);
  }
  CSS.highlights.set('jg-find', all);
  CSS.highlights.set('jg-find-now', now);
}

function textRange(el, col, len) {
  const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
  const range = document.createRange();
  let pos = 0;
  let open = false;
  for (let node; (node = walker.nextNode());) {
    const end = pos + node.length;
    if (!open && col < end) { range.setStart(node, col - pos); open = true; }
    if (open && col + len <= end) { range.setEnd(node, col + len - pos); return range; }
    pos = end;
  }
  return null;
}

// ------------------------------------------------------------------ projede arama: dosya, metin, sınıf, metot, alan, metin sabiti

const SEARCH_HINT = { file: 'Dosya adı', text: 'Kaynakların içinde ara', class: 'Sınıf adı', method: 'Metot adı', field: 'Alan adı', string: 'Tırnak içindeki metin' };

function setSearchKind(kind) {
  S.kind = kind;
  S.seq++;
  $('#searchKind').value = kind;
  $('#treeSearch').placeholder = SEARCH_HINT[kind];
  $('#treeSearch').setAttribute('aria-label', SEARCH_HINT[kind]);
  for (const id of ['btnRegex', 'btnCase']) $('#' + id).disabled = kind === 'file';
}

function focusFileSearch(content) {
  if (!B.root) { go('browser'); return; }
  const picked = content ? String(window.getSelection()).trim() : '';
  if (currentView() !== 'browser') go('browser');
  const kind = content ? (S.kind === 'file' ? 'text' : S.kind) : 'file';
  const changed = S.kind !== kind;
  if (changed) setSearchKind(kind);
  const input = $('#treeSearch');
  if (picked && picked.length < 200 && !picked.includes('\n')) input.value = picked;
  input.focus();
  input.select();
  if (changed || picked) runSearch();
}

async function runSearch() {
  if (!B.root) return;
  const q = $('#treeSearch').value.trim();
  const seq = ++S.seq;
  $('#searchNote').textContent = '';
  if (!q) { showTree(); return; }
  if (S.kind === 'file') { showHits(fileHits(q)); return; }
  if (q.length < 2) { $('#searchNote').textContent = 'En az 2 harf yaz.'; return; }
  $('#searchNote').textContent = 'Aranıyor…';
  const res = await jg.search(B.root, { query: q, kind: S.kind, regex: S.regex, matchCase: S.matchCase });
  if (seq !== S.seq || res.stale) return;
  if (res.error) { $('#searchNote').textContent = res.error; showHits([]); return; }
  if (res.noIndex) { $('#searchNote').textContent = NO_INDEX; showHits([]); return; }
  $('#searchNote').textContent = res.results.length
    ? (res.truncated ? `İlk ${fmtNum(res.results.length)} sonuç; aramayı daralt` : `${fmtNum(res.results.length)} sonuç`)
    : `“${q}” bulunamadı`;
  const mark = (s, at, len) => esc(s.slice(0, at)) + '<mark>' + esc(s.slice(at, at + len)) + '</mark>' + esc(s.slice(at + len));
  showHits(res.results.map((r) => (r.kind === 'text' || r.kind === 'string'
    ? { html: `<b class="code-line">${mark(r.text, r.at, r.len)}</b><span>${esc(r.file.slice(r.file.lastIndexOf('/') + 1))}:${r.line}</span>`, title: r.file, open: () => openFile(absOf(r.file), r.line) }
    : { html: `<b>${esc(r.label)}</b><span>${esc(r.cls.replace(/\//g, '.'))}</span>`, title: r.file, open: async () => { const l = await jg.locate(B.root, r); if (l && !l.error) openFile(absOf(l.file), l.line); } })));
}

function fileHits(q) {
  const lq = q.toLowerCase();
  const scored = [];
  for (const f of B.files || []) {
    const name = f.slice(f.lastIndexOf('/') + 1).toLowerCase();
    const score = name.startsWith(lq) ? 3 : name.includes(lq) ? 2 : f.toLowerCase().includes(lq) ? 1 : 0;
    if (score) scored.push([score, f]);
  }
  scored.sort((a, b) => b[0] - a[0] || a[1].length - b[1].length);
  $('#searchNote').textContent = scored.length ? `${fmtNum(scored.length)} dosya` : 'Sonuç yok';
  const hl = (s) => { const i = s.toLowerCase().indexOf(lq); return i < 0 ? esc(s) : esc(s.slice(0, i)) + '<mark>' + esc(s.slice(i, i + q.length)) + '</mark>' + esc(s.slice(i + q.length)); };
  return scored.map(([, f]) => ({ get html() { return `<b>${hl(f.slice(f.lastIndexOf('/') + 1))}</b><span>${esc(f)}</span>`; }, title: f, open: () => openFile(absOf(f)) }));
}

function showHits(hits) {
  B.list = virtualList($('#tree'), {
    rowH: 44, count: () => hits.length,
    row: (i) => `<div class="res-item" title="${esc(hits[i].title)}">${hits[i].html}</div>`,
    open: (i) => hits[i].open(),
  });
  B.list.hits = hits;
  B.list.openHit = (i) => { B.list.setActive(i); hits[i].open(); };
}
