// JAR Analizi / Mapping Manager / Benchmark Lab ekranlari (Phase 3, 4, 6) — app.js'ten 2026-12-08'de
// ayristirildi (tek dosya 2000+ satira ulasmisti). Global scope'u app.js ile paylasir (bkz. index.html
// script sirasi ve scripts/obfuscate-app.mjs RENDERER_BUNDLE_ORDER); davranis/islev AYNEN korunmustur,
// sadece dosya konumu degisti.

// ======================================================================== JAR Analizi (envanter)

function bindInventory() {
  resetInventoryEmpty();
  $('#invSearch').addEventListener('input', renderInventoryTable);
  $('#invTableWrap').addEventListener('click', (e) => {
    const row = e.target.closest('.inv-row');
    if (row) openBytecode(row.dataset.cls);
  });
  $('#bcClose').addEventListener('click', closeBytecode);
  $('#bcOverlay').addEventListener('click', (e) => { if (e.target.id === 'bcOverlay') closeBytecode(); });
}

let bcReturnFocus = null;
async function openBytecode(className) {
  bcReturnFocus = document.activeElement;
  const overlay = $('#bcOverlay');
  overlay.classList.add('show');
  $('#bcClose').focus();
  $('#bcTitle').textContent = className.replace(/\//g, '.');
  $('#bcBody').innerHTML = stateCard({ kind: 'loading', title: 'Bytecode okunuyor…' });
  const { result, error } = await jg.bytecode(state.inventory.file, className);
  if (error || !result) {
    $('#bcBody').innerHTML = stateCard(errorState(error || 'Bytecode okunamadı'));
    return;
  }
  state.bytecode = result;
  renderBytecodeModal(null);
}

function closeBytecode() {
  $('#bcOverlay').classList.remove('show');
  if (bcReturnFocus && bcReturnFocus.isConnected) bcReturnFocus.focus();
}

function renderBytecodeModal(selected) {
  const d = state.bytecode;
  $('#bcTitle').textContent = `${d.name.replace(/\//g, '.')}  —  ${d.access}${d.superName && d.superName !== 'java/lang/Object' ? ' extends ' + d.superName.replace(/\//g, '.') : ''}`;
  const fieldRows = d.fields.map((f) =>
    `<div class="bc-member" data-kind="field" data-i="${d.fields.indexOf(f)}"><span class="nm">${esc(f.name)}</span><span class="ds">: ${esc(f.desc)}</span></div>`).join('');
  const methodRows = d.methods.map((m, i) =>
    `<div class="bc-member ${selected && selected.kind === 'method' && selected.i === i ? 'sel' : ''}" data-kind="method" data-i="${i}"><span class="nm">${esc(m.name)}</span><span class="ds">${esc(m.desc)}</span></div>`).join('');
  $('#bcBody').innerHTML = `
    <div class="bc-members">
      <h5>Alanlar (${d.fields.length})</h5>${fieldRows || '<div class="muted">yok</div>'}
      <h5>Metotlar (${d.methods.length})</h5>${methodRows || '<div class="muted">yok</div>'}
      ${d.bootstrapMethods.length ? `<h5>invokedynamic bootstrap (${d.bootstrapMethods.length})</h5>${
        d.bootstrapMethods.map((b) => `<div class="bc-member" style="cursor:default"><span class="nm">${esc(b.name)}</span><span class="ds">${esc(b.owner.replace(/\//g, '.'))}</span></div>`).join('')
      }` : ''}
    </div>
    <pre class="bc-listing">${esc(selected ? bytecodeMemberListing(selected) : d.fullListing)}</pre>`;
  $$('.bc-member[data-kind]', $('#bcBody')).forEach((el) => el.addEventListener('click', () => {
    renderBytecodeModal({ kind: el.dataset.kind, i: Number(el.dataset.i) });
  }));
}

// ======================================================================== Mapping Manager

function bindMapping() {
  $('#mapRun').addEventListener('click', runMapping);
  $('#mapVersion').addEventListener('keydown', (e) => { if (e.key === 'Enter') runMapping(); });
}

async function runMapping() {
  const version = $('#mapVersion').value.trim();
  if (!version) { toast('Bir Minecraft sürümü gir (örn. 1.20.1)', 'err'); return; }
  const sourceNs = $('#mapSource').value;
  const targets = [];
  if ($('#mapTgtMojang').checked) targets.push('mojang');
  if ($('#mapTgtYarn').checked) targets.push('yarn');
  if ($('#mapTgtMcp').checked) targets.push('mcp');
  if (!targets.length) { toast('En az bir hedef eşleme seç', 'err'); return; }
  if (targets.length > 2) { toast('En fazla 2 hedef karşılaştırılabilir', 'err'); return; }
  const btn = $('#mapRun');
  setBusy(btn, true);
  $('#mapResults').innerHTML = stateCard({ kind: 'loading', title: 'Eşlemeler indiriliyor…', text: 'İlk seferde biraz sürebilir; sonrasında önbellekten açılır.' });
  try {
    const { result, error } = await jg.mapping(version, sourceNs, targets);
    if (error || !result) { $('#mapResults').innerHTML = stateCard(errorState(error || 'Eşleme alınamadı')); return; }
    renderMappingResults(result);
  } finally {
    setBusy(btn, false);
  }
}

function renderMappingResults(d) {
  const cards = d.results.map((r) => `
    <div class="map-card glass">
      <h5>${esc(mapTargetLabel(r.target))}</h5>
      ${r.ok
        ? `<span class="badge ok">${esc(r.label)}</span><span class="muted" style="font-size:12px">${fmtNum(r.classCount)} sınıf · ${fmtNum(r.methodCount)} metot · ${fmtNum(r.fieldCount)} alan</span>`
        : `<span class="badge err">başarısız</span><span class="muted" style="font-size:12px">${esc(r.error)}</span>`}
    </div>`).join('');

  let previewHtml = '';
  const ok = d.results.filter((r) => r.ok);
  if (ok.length === 1) {
    previewHtml = `<div class="inv-section glass"><h4>Önizleme — ${esc(mapTargetLabel(ok[0].target))} (ilk ${fmtNum(ok[0].sampleClasses.length)})</h4>
      <table class="inv-table"><thead><tr><th>Obfuscated</th><th>${esc(mapTargetLabel(ok[0].target))}</th></tr></thead><tbody>${
        ok[0].sampleClasses.map((s) => `<tr><td class="mono nm">${esc(s.from)}</td><td class="mono nm">${esc(s.to)}</td></tr>`).join('')
      }</tbody></table></div>`;
  }

  let compareHtml = '';
  if (d.comparison) {
    if (!d.comparison.comparable) {
      compareHtml = `<div class="inv-section muted">Karşılaştırma yapılamadı — her iki hedef de başarıyla indirilmeliydi.</div>`;
    } else {
      compareHtml = `<div class="inv-section glass">
        <h4>Karşılaştırma: ${esc(mapTargetLabel(d.results[0].target))} ↔ ${esc(mapTargetLabel(d.results[1].target))}</h4>
        <p class="muted" style="margin:0 0 10px">${fmtNum(d.comparison.sameCount)} sınıf her iki kaynakta da aynı okunabilir isme sahip,
          ${fmtNum(d.comparison.differentCount)} sınıf farklı isimlendirilmiş (paket kuralları veya terminoloji farkı — "yanlış" değil, sadece farklı).</p>
        ${d.comparison.differences.length ? `<table class="inv-table"><thead><tr><th>Obfuscated</th><th>${esc(mapTargetLabel(d.results[0].target))}</th><th>${esc(mapTargetLabel(d.results[1].target))}</th></tr></thead><tbody>${
          d.comparison.differences.map((x) => `<tr><td class="mono nm">${esc(x.runtime)}</td><td class="mono nm">${esc(x.a)}</td><td class="mono nm">${esc(x.b)}</td></tr>`).join('')
        }</tbody></table>` : ''}
      </div>`;
    }
  }

  $('#mapResults').innerHTML = `<div class="map-cards">${cards}</div>${compareHtml}${previewHtml}`;
}

function mapTargetLabel(target) {
  return { mojang: 'Mojang (resmi)', yarn: 'Yarn', mcp: 'MCP' }[target] || target;
}

// ======================================================================== Benchmark Lab

function bindBenchmark() {
  benchEmpty({ ic: 'gauge', title: 'Decompiler motorlarını karşılaştır', text: 'Vineflower, CFR, Procyon ve JD-Core; lambda, generics, record, enum ve switch, try-with-resources, iç/anonim sınıf ve bridge metot içeren sabit bir test setinde çalıştırılır.', actions: [{ id: 'benchRun', label: 'Testi başlat', icon: 'play', primary: true }] });
}
function benchEmpty(o) {
  $('#benchEmpty').className = 'state glass ' + (o.kind || '') + (state.benchmark ? ' hidden' : '');
  $('#benchEmpty').innerHTML = stateHtml(o);
  if ($('#benchRun')) $('#benchRun').addEventListener('click', runBenchmark);
}

async function runBenchmark() {
  const again = document.getElementById('benchRunAgain');
  if (again) setBusy(again, true);
  else benchEmpty({ kind: 'loading', title: 'Motorlar test ediliyor…', text: 'Dört motor aynı sınıfları sırayla çözüyor.' });
  const { result, error } = await jg.benchmark();
  if (error || !result) {
    if (again) { setBusy(again, false); toastError(error || 'Benchmark çalıştırılamadı'); } else benchEmpty(errorState(error || 'Benchmark çalıştırılamadı', [{ id: 'benchRun', label: 'Yeniden dene', icon: 'play', primary: true }]));
    return;
  }
  state.benchmark = result;
  if (currentView() === 'benchmark') go('benchmark');
  renderBenchmark();
}

const BENCH_STATUS_BADGE = {
  ok: '<span class="badge ok">tam</span>',
  partial: '<span class="badge warn">kısmi</span>',
  failed: '<span class="badge err">hatalı</span>',
  missing: '<span class="badge err">yok</span>',
};

function renderBenchmark() {
  const d = state.benchmark;
  const engines = d.engineRuns.map((e) => e.engine);
  $('#benchRoot').innerHTML = `
    <div class="inv-summary glass">
      <b>${fmtNum(d.fixtures.length)} test sınıfı</b>
      <span class="chip">${fmtNum(d.totalMs)} ms toplam</span>
      <span class="grow"></span>
      <button class="btn ghost" id="benchRunAgain">${icon('play')}Tekrar çalıştır</button>
    </div>
    <div class="bench-engines">
      ${d.engineRuns.map((e) => `
        <div class="bench-engine-card glass">
          <div class="bec-name">${esc(e.engine)}</div>
          <div class="bec-time">${fmtNum(e.elapsedMs)} ms</div>
          <div class="bec-counts">
            <span class="badge ok">${e.ok} tam</span>
            ${e.partial ? `<span class="badge warn">${e.partial} kısmi</span>` : ''}
            ${e.failed ? `<span class="badge err">${e.failed} hatalı</span>` : ''}
            ${e.missing ? `<span class="badge err">${e.missing} yok</span>` : ''}
          </div>
        </div>`).join('')}
    </div>
    <div class="inv-table-wrap glass">
      <table class="inv-table">
        <thead><tr><th>Java yapısı</th>${engines.map((e) => `<th>${esc(e)}</th>`).join('')}</tr></thead>
        <tbody>${d.fixtures.map((f) => `<tr>
          <td class="nm">${esc(f.label)}</td>
          ${f.engines.map((r) => `<td title="${esc(r.problems.join('; '))}">${BENCH_STATUS_BADGE[r.status] || esc(r.status)}</td>`).join('')}
        </tr>`).join('')}</tbody>
      </table>
    </div>
    <div class="inv-section muted">${esc(d.note)}</div>`;
  $('#benchRunAgain').addEventListener('click', runBenchmark);
}

function bytecodeMemberListing(sel) {
  const d = state.bytecode;
  if (sel.kind === 'method') {
    const m = d.methods[sel.i];
    const extra = [];
    if (m.locals.length) extra.push('Yerel değişkenler: ' + m.locals.map((l) => `${l.name}:${l.desc}`).join(', '));
    if (m.tryCatches.length) extra.push(`${m.tryCatches.length} try/catch bloğu (${m.tryCatches.filter((t) => !t.type).length} finally)`);
    if (!m.hasDebugInfo) extra.push('(hata ayıklama bilgisi yok — sınıf debug bilgisiyle derlenmemiş/kaldırılmış)');
    return (extra.length ? extra.join('\n') + '\n\n' : '') + m.listing;
  }
  const f = d.fields[sel.i];
  return `${f.access} ${f.desc} ${f.name}${f.value != null ? ' = ' + f.value : ''}${f.signature ? '\nimza: ' + f.signature : ''}`;
}

async function pickInventoryJar() {
  const paths = await jg.pickJars();
  if (!paths.length) return;
  const file = paths[0];
  const again = $('#invPickAnother');
  if (again) setBusy(again, true);
  inventoryEmpty({ kind: 'loading', title: `${basename(file)} taranıyor…`, text: 'Sınıflar, kaynaklar ve manifest okunuyor. JAR çıkarılmaz.' });
  const { result, error } = await jg.inventory(file);
  if (error || !result) {
    if (again) { setBusy(again, false); toastError(error || 'JAR envanteri çıkarılamadı'); }
    inventoryEmpty(errorState(error || 'JAR envanteri çıkarılamadı', [{ id: 'invPick', label: 'Başka JAR seç', icon: 'folder', primary: true }]));
    setScene({ mode: 'error' }, 3500);
    return;
  }
  state.inventory = { file, ...result };
  state.invFilter = { pkg: null, special: null };
  go('inventory');
  renderInventorySummary();
  renderInventoryPackages();
  renderInventoryTable();
}

function inventoryEmpty(o) {
  $('#invEmpty').className = 'state glass ' + (o.kind || '') + (state.inventory ? ' hidden' : '');
  $('#invEmpty').innerHTML = stateHtml(o);
  if ($('#invPick')) $('#invPick').addEventListener('click', pickInventoryJar);
}
function resetInventoryEmpty() {
  inventoryEmpty({ ic: 'layers', title: 'Bir JAR seç', text: 'Paketleri, sınıfları, manifest\'i ve çakışmaları JAR\'ı çıkarmadan görürsün.', actions: [{ id: 'invPick', label: 'JAR seç', icon: 'folder', primary: true }] });
}

function renderInventorySummary() {
  const d = state.inventory;
  const chips = [
    `<span class="chip"><b>${fmtNum(d.totalClasses)}</b> sınıf</span>`,
    `<span class="chip"><b>${fmtNum(d.totalResources)}</b> kaynak</span>`,
    `<span class="chip"><b>${fmtSize(d.totalSize)}</b></span>`,
  ];
  if (d.brokenClasses) chips.push(`<span class="badge warn">${fmtNum(d.brokenClasses)} okunamayan sınıf</span>`);
  if (d.duplicateClasses.length) chips.push(`<span class="badge warn">${fmtNum(d.duplicateClasses.length)} çakışan sınıf</span>`);
  if (d.unresolvedSupertypes.length) chips.push(`<span class="badge warn">${fmtNum(d.unresolvedSupertypes.length)} çözülemeyen üst tip</span>`);
  if (!d.duplicateClasses.length && !d.unresolvedSupertypes.length && !d.brokenClasses) chips.push(`<span class="badge ok">${icon('check')}çakışma bulunamadı</span>`);
  $('#invSummary').innerHTML = `<b>${esc(basename(d.file))}</b>` + chips.join('')
    + `<span class="grow"></span><button class="btn ghost" id="invPickAnother">${icon('folder')}Başka JAR</button>`;
  $('#invPickAnother').addEventListener('click', pickInventoryJar);
}

function invPackageCounts() {
  const pkgs = new Map();
  for (const c of state.inventory.classes) {
    const k = c.pkg || '(default paket)';
    pkgs.set(k, (pkgs.get(k) || 0) + 1);
  }
  return [...pkgs.entries()].sort((a, b) => a[0].localeCompare(b[0]));
}

function renderInventoryPackages() {
  const d = state.inventory;
  const f = state.invFilter || {};
  const specials = [];
  specials.push(`<div class="node" data-special="manifest">${icon('report', 'ic')}<span class="nm">Manifest</span></div>`);
  specials.push(`<div class="node" data-special="resources">${icon('zip', 'ic')}<span class="nm">Kaynaklar</span><span class="pk">${fmtNum(d.totalResources)}</span></div>`);
  if (d.duplicateClasses.length) specials.push(`<div class="node" data-special="duplicates">${icon('alert', 'ic')}<span class="nm">Çakışan sınıflar</span><span class="pk">${fmtNum(d.duplicateClasses.length)}</span></div>`);
  if (d.unresolvedSupertypes.length) specials.push(`<div class="node" data-special="unresolved">${icon('alert', 'ic')}<span class="nm">Çözülemeyen üst tipler</span><span class="pk">${fmtNum(d.unresolvedSupertypes.length)}</span></div>`);
  const all = `<div class="node ${!f.pkg && !f.special ? 'sel' : ''}" data-pkg="">${icon('layers', 'ic')}<span class="nm">Tüm sınıflar</span><span class="pk">${fmtNum(d.totalClasses)}</span></div>`;
  const pkgRows = invPackageCounts().map(([p, n]) =>
    `<div class="node ${f.pkg === p ? 'sel' : ''}" data-pkg="${esc(p)}">${icon('folder', 'ic')}<span class="nm">${esc(p)}</span><span class="pk">${fmtNum(n)}</span></div>`).join('');
  $('#invPackages').innerHTML = specials.join('') + `<div style="height:8px"></div>` + all + pkgRows;
  $$('[data-pkg]', $('#invPackages')).forEach((el) => el.addEventListener('click', () => {
    state.invFilter = { pkg: el.dataset.pkg || null, special: null };
    renderInventoryPackages();
    renderInventoryTable();
  }));
  $$('[data-special]', $('#invPackages')).forEach((el) => el.addEventListener('click', () => {
    state.invFilter = { pkg: null, special: el.dataset.special };
    renderInventoryPackages();
    renderInventoryTable();
  }));
}

function renderInventoryTable() {
  const d = state.inventory;
  const f = state.invFilter || { pkg: null, special: null };
  const q = ($('#invSearch').value || '').trim().toLowerCase();

  if (f.special === 'manifest') {
    $('#invCrumbs').innerHTML = `<span>Manifest</span>`;
    const entries = Object.entries(d.manifest || {});
    $('#invCount').textContent = fmtNum(entries.length) + ' girdi';
    $('#invTableWrap').innerHTML = entries.length
      ? `<dl class="kv inv-section">${entries.map(([k, v]) => `<dt>${esc(k)}</dt><dd>${esc(v)}</dd>`).join('')}</dl>`
      : `<div class="inv-section muted">Bu JAR'da META-INF/MANIFEST.MF yok veya boş.</div>`;
    return;
  }
  if (f.special === 'resources') {
    $('#invCrumbs').innerHTML = `<span>Kaynaklar</span>`;
    let res = d.resources.slice().sort((a, b) => b.size - a.size);
    if (q) res = res.filter((r) => r.path.toLowerCase().includes(q));
    $('#invCount').textContent = fmtNum(res.length) + ' dosya';
    $('#invTableWrap').innerHTML = `<table class="inv-table"><thead><tr><th>Yol</th><th class="num">Boyut</th></tr></thead><tbody>${
      res.map((r) => `<tr><td class="nm mono">${esc(r.path)}</td><td class="num">${fmtSize(r.size)}</td></tr>`).join('')
    }</tbody></table>`;
    return;
  }
  if (f.special === 'duplicates') {
    $('#invCrumbs').innerHTML = `<span>Çakışan sınıflar</span>`;
    $('#invCount').textContent = fmtNum(d.duplicateClasses.length);
    $('#invTableWrap').innerHTML = `<div class="inv-section"><p class="muted" style="margin:0 0 10px">Aynı sınıf adı birden fazla arşivde bulundu — bu bir "shaded/gömülü bağımlılık çakışması" riskidir; hangisinin çalışma zamanında kazanacağı class-loader sırasına bağlıdır, JarGlass bunu belirlemez.</p><ul>${
      d.duplicateClasses.map((x) => `<li class="mono">${esc(x)}</li>`).join('')
    }</ul></div>`;
    return;
  }
  if (f.special === 'unresolved') {
    $('#invCrumbs').innerHTML = `<span>Çözülemeyen üst tipler</span>`;
    $('#invCount').textContent = fmtNum(d.unresolvedSupertypes.length);
    $('#invTableWrap').innerHTML = `<div class="inv-section"><p class="muted" style="margin:0 0 10px">Bu sınıfların üst sınıfı/arayüzü ne bu JAR'da ne de bilinen bir JDK/kütüphane paketinde bulundu — eksik bir bağımlılık olabilir. Bu kontrol yalnızca doğrudan üst sınıf/arayüz referanslarına bakar; metot gövdeleri içindeki referansları taramaz (bu nedenle kapsamı sınırlıdır).</p><ul>${
      d.unresolvedSupertypes.map((x) => `<li class="mono">${esc(x)}</li>`).join('')
    }</ul></div>`;
    return;
  }

  let classes = d.classes;
  if (f.pkg) classes = classes.filter((c) => (f.pkg === '(default paket)' ? !c.pkg : c.pkg === f.pkg));
  if (q) classes = classes.filter((c) => c.name.toLowerCase().includes(q));
  classes = classes.slice().sort((a, b) => a.name.localeCompare(b.name));
  $('#invCrumbs').innerHTML = f.pkg ? `<span>${esc(f.pkg)}</span>` : `<span class="muted">Tüm sınıflar</span>`;
  $('#invCount').textContent = fmtNum(classes.length) + ' sınıf';
  const MAX = 2000;
  const shown = classes.slice(0, MAX);
  $('#invTableWrap').innerHTML = `<table class="inv-table"><thead><tr>
      <th>Sınıf</th><th>Erişim</th><th>Üst sınıf</th><th class="num">Metot</th><th class="num">Alan</th><th class="num">Boyut</th>
    </tr></thead><tbody>${shown.map((c) => `<tr class="inv-row" data-cls="${esc(c.name)}" title="Bytecode için tıkla">
      <td class="nm mono" title="${esc(c.name.replace(/\//g, '.'))}">${esc(c.simpleName)}${c.fromArchive ? ` <span class="muted">(${esc(basename(c.fromArchive))})</span>` : ''}</td>
      <td class="muted">${esc(c.access)}</td>
      <td class="muted mono">${c.superName ? esc(c.superName.replace(/\//g, '.')) : ''}</td>
      <td class="num">${c.methods}</td><td class="num">${c.fields}</td><td class="num">${fmtSize(c.size)}</td>
    </tr>`).join('')}</tbody></table>${classes.length > MAX ? `<div class="inv-section muted">+ ${fmtNum(classes.length - MAX)} sınıf daha — arama veya paket seçimiyle daraltın</div>` : ''}`;
}
