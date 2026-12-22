'use strict';
/* Mod kartının ayrıntıları (bağımlılıklar, giriş noktaları, mixin, access widener/transformer) ve elle yeniden adlandırma. */

const MI_ROWS = 300;

function miSection(title, rows, note = '') {
  if (!rows.length) return '';
  const more = rows.length > MI_ROWS ? `<li class="muted">… ${fmtNum(rows.length - MI_ROWS)} satır daha</li>` : '';
  return `<details class="mi"><summary>${esc(title)} <span class="muted">${fmtNum(rows.length)}</span></summary>${note}<ul>${rows.slice(0, MI_ROWS).join('')}${more}</ul></details>`;
}

const miRow = (main, sub, file, line) => `<li${file ? ` class="mi-go" tabindex="0" role="button" data-file="${esc(file)}" data-line="${line || 0}"` : ''}><b>${main}</b>${sub ? `<span>${esc(sub)}</span>` : ''}</li>`;

/** d: motorun ModDetails çıktısı. files: sınıf → kaynak dosyası, base: resources klasörü (yalnız çıkarılmış çıktıda). */
function modDetailsHtml(d, files = {}, base = '') {
  if (!d) return '';
  const deps = (d.dependencies || []).map((x) => miRow(esc(x.id), [x.version, x.kind].filter(Boolean).join(' · ')));
  const points = (d.entrypoints || []).map((x) => miRow(esc(x.cls + (x.member ? '::' + x.member : '')), x.kind, files[x.cls]));
  const mixins = (d.mixins || []).map((x) => miRow(esc(x.cls), `→ ${(x.targets || []).join(', ') || 'hedef okunamadı'}${(x.changes || []).length ? ' · ' + x.changes.map((c) => `${c.kind} ${c.method || ''}${c.at ? ' @ ' + c.at : ''}`).slice(0, 6).join(', ') : ''}${x.side ? ' · ' + x.side : ''}`, files[x.cls]));
  const access = (d.access || []).map((f) => miSection(f.file, (f.entries || []).map((a) =>
    miRow(esc(`${a.owner}${a.name ? '.' + a.name : ''}`), `${a.access} · ${a.what}${a.desc ? ' ' + a.desc : ''}`, base && `${base}/${f.file}`, a.line))));
  return miSection('Bağımlılıklar', deps) + miSection('Giriş noktaları', points) + miSection('Mixinler', mixins) + access.join('');
}

// ---------------------------------------------------------------- çıkarılmış çıktının mod bilgisi

function openDialog(title, html) {
  $('#miTitle').textContent = title;
  $('#miBody').innerHTML = html;
  $('#miOverlay').classList.add('show');
}
function closeDialog() { $('#miOverlay').classList.remove('show'); }

async function openModInfo() {
  if (!B.root) return;
  const root = B.root;
  openDialog('Mod bilgisi', '<div class="row"><div class="spinner"></div>Okunuyor…</div>');
  const { result, error } = await jg.modInfo(root);
  if (B.root !== root) return;
  const units = result ? result.units : [];
  $('#miBody').innerHTML = error ? `<p>${esc(error)}</p>`
    : units.length ? units.map((u) => `${units.length > 1 ? `<h3>${esc(u.label)}</h3>` : ''}${modDetailsHtml(u.details, u.files, u.resources)}`).join('')
      : '<p>Bu JAR\'da mod bilgisi, mixin ya da erişim dosyası yok.</p>';
  const first = $('#miBody details');
  if (first) first.open = true;
}

// ---------------------------------------------------------------- yeniden adlandırma

async function renameAtCaret() {
  const r = await resolveCaret();
  if (!r) return;
  if (r.targets.length > 1) { toast('Hangi üye olduğu anlaşılmadı', 'info', 5000, 'Önce tanıma git (F12), sonra tanımın üstünde yeniden adlandır.'); goToDefinition(); return; }
  const t = r.targets[0];
  const old = t.kind === 'class' ? t.cls.slice(Math.max(t.cls.lastIndexOf('/'), t.cls.lastIndexOf('$')) + 1) : t.name;
  openDialog('Yeniden adlandır', `<form id="rnForm"><p>${esc(t.label)} <span class="muted">${esc(t.cls.replace(/\//g, '.'))}</span></p>
    <div class="field"><input id="rnName" value="${esc(old)}" maxlength="80" spellcheck="false" aria-label="Yeni ad"></div>
    <p class="muted" id="rnNote" role="status">Kaynaklarda, sınıflarda ve yapılandırma dosyalarında birlikte değişir. Geri alınabilir.</p>
    <div class="btn-row"><button class="btn accent" id="rnOk">Değiştir</button></div></form>`);
  $('#rnName').select();
  let sure = false;
  $('#rnName').addEventListener('input', () => { sure = false; $('#rnOk').textContent = 'Değiştir'; });
  $('#rnForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const to = $('#rnName').value.trim();
    if (!to || to === old || $('#rnOk').disabled) return;
    const root = B.root;
    $('#rnOk').disabled = true;
    $('#rnNote').textContent = 'Değiştiriliyor ve derleyiciyle denetleniyor…';
    const { result, error } = await jg.rename(root, { kind: t.kind, cls: t.cls, name: t.name || '', desc: t.desc || '', to, sure });
    if (B.root !== root || !$('#rnOk')) return;
    $('#rnOk').disabled = false;
    if (error || result.doubt) {
      $('#rnNote').textContent = error || result.doubt;
      sure = !error;
      $('#rnOk').textContent = sure ? 'Yine de değiştir' : 'Değiştir';
      return;
    }
    closeDialog();
    await reloadRenamed(result);
  });
}

async function undoRename() {
  const root = B.root;
  toast('Son ad değişikliği geri alınıyor…', 'info');
  const { result, error } = await jg.renameUndo(root);
  if (error) { toast(error, 'err', 6000); return; }
  if (B.root === root) await reloadRenamed(result);
}

/** Açık sekmeler ve ağaç yeni adlarla yeniden okunur. */
async function reloadRenamed(r) {
  const tabs = B.tabs.map((t) => ({ file: absOf(r.moved[t.rel] || t.rel), pinned: t.pinned, at: t.at, on: t === B.tab, line: t.view ? t.view.topLine() : 1 }));
  const root = B.root;
  B.files = await jg.walk(root);
  if (B.root !== root) return;
  const open = new Set();
  (function visit(n) { for (const k of n.kids) if (k.dir) { if (k.open) open.add(k.rel); visit(k); } })(B.tree);
  B.tree = buildTree(B.files);
  (function visit(n) { for (const k of n.kids) if (k.dir) { k.open = open.has(k.rel); visit(k); } })(B.tree);
  B.tab = null;
  B.back = [];
  B.fwd = [];
  B.tabs = tabs.map((t) => ({ file: t.file, rel: t.file.slice(root.length + 1).split(/[\\/]/).join('/'), pinned: t.pinned, at: t.at, scroll: (t.line - 1) * LINE_H }));
  closePanel();
  showTree();
  const i = tabs.findIndex((t) => t.on);
  if (i >= 0) await showTab(B.tabs[i]); else showEmptyFile();
  toast(`${r.from} → ${r.to}`, 'ok', 6000, `${fmtNum(r.places)} yer, ${fmtNum(r.files)} dosya`);
  if (r.unsure.length) openPanel(`“${r.from}” elle bakılacak yerler`, 'Derleyici bu yerlerin neyi gösterdiğini söyleyemedi; değiştirilmedi.', r.unsure.map((u) => ({ file: u.file, line: u.line, main: u.file.slice(u.file.lastIndexOf('/') + 1), sub: `${u.line}. satır` })));
}

function wireModInfo() {
  $('#btnModInfo').addEventListener('click', openModInfo);
  $('#miClose').addEventListener('click', closeDialog);
  $('#miOverlay').addEventListener('click', (e) => { if (e.target.id === 'miOverlay') closeDialog(); });
  $('#miOverlay').addEventListener('keydown', (e) => { if (e.key === 'Escape') { e.stopPropagation(); closeDialog(); } });
  const go = (e) => {
    const li = e.target.closest('.mi-go');
    if (!li || (e.type === 'keydown' && e.key !== 'Enter')) return;
    closeDialog();
    openFile(absOf(li.dataset.file), Number(li.dataset.line));
  };
  $('#miBody').addEventListener('click', go);
  $('#miBody').addEventListener('keydown', go);
}
