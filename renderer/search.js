'use strict';
// Arama: Ctrl+F açık dosyada, Ctrl+Shift+F projenin bütün metin dosyalarında.
// app.js'ten önce yüklenir; buradaki işlevler app.js'in $, B, openFile gibi ortak adlarını çağrı anında kullanır.

const S = { content: false, seq: 0, hits: [], at: -1, re: null, query: '' };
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
  $('#btnContent').addEventListener('click', () => { setSearchMode(!S.content); $('#treeSearch').focus(); runSearch(); });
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

// ------------------------------------------------------------------ bütün dosyalarda arama

function setSearchMode(content) {
  S.content = content;
  S.seq++;
  $('#btnContent').setAttribute('aria-pressed', String(content));
  const input = $('#treeSearch');
  input.placeholder = content ? 'Kaynakların içinde ara' : 'Dosya ara (Ctrl+P)';
  input.setAttribute('aria-label', content ? 'Kaynakların içinde ara' : 'Dosya ara');
}

function focusFileSearch(content) {
  if (!B.root) { go('browser'); return; }
  const picked = content ? String(window.getSelection()).trim() : '';
  if (currentView() !== 'browser') go('browser');
  const changed = S.content !== content;
  if (changed) setSearchMode(content);
  const input = $('#treeSearch');
  if (picked && picked.length < 200 && !picked.includes('\n')) input.value = picked;
  input.focus();
  input.select();
  if (changed || picked) runSearch();
}

async function runContentSearch(q) {
  const tree = $('#tree');
  const seq = ++S.seq;
  if (q.length < 2) { tree.innerHTML = '<div class="tree-msg">En az 2 harf yaz.</div>'; return; }
  tree.innerHTML = '<div class="tree-msg row"><div class="spinner"></div>Aranıyor…</div>';
  const res = await jg.search(B.root, q);
  if (seq !== S.seq || res.stale) return;
  if (!res.results.length) { tree.innerHTML = `<div class="tree-msg">“${esc(q)}” ${fmtNum(res.files)} dosyada bulunamadı.</div>`; return; }
  const re = new RegExp(escapeRe(q), 'gi');
  const mark = (s) => {
    let html = '';
    let from = 0;
    for (const m of s.matchAll(re)) { html += esc(s.slice(from, m.index)) + '<mark>' + esc(m[0]) + '</mark>'; from = m.index + m[0].length; }
    return html + esc(s.slice(from));
  };
  tree.innerHTML = `<div class="tree-msg">${res.truncated ? `İlk ${fmtNum(res.results.length)} eşleşme gösteriliyor, aramayı daralt` : `${fmtNum(res.results.length)} eşleşme`}</div>`
    + res.results.map((r, i) => `<div class="res-item" data-i="${i}" title="${esc(r.file)}"><b class="code-line">${mark(r.text)}</b><span>${esc(r.file.slice(r.file.lastIndexOf('/') + 1))}:${r.line}</span></div>`).join('');
  tree.onclick = (e) => {
    const el = e.target.closest('.res-item[data-i]');
    if (!el) return;
    const r = res.results[el.dataset.i];
    openFile(B.root + sep(B.root) + r.file.split('/').join(sep(B.root)), r.line);
  };
}
