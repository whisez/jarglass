'use strict';
// Sanal liste: yalnız görünen satırlar DOM'dadır; 100 bin satırda bile kaydırma akıcı kalır.
// Klavye: ok tuşları, PageUp/PageDown, Home/End, Enter. Ekran okuyucu için konum bilgisi satırlara yazılır.

/**
 * o: { rowH, count(), row(i) -> html, role?, itemRole?, open(i, event), key?(event, i) -> true: işlendi, attrs?(i) -> ek nitelik }
 */
function virtualList(host, o) {
  const sizer = document.createElement('div');
  sizer.className = 'vl-sizer';
  const win = document.createElement('div');
  win.className = 'vl-win';
  sizer.append(win);
  host.replaceChildren(sizer);
  host.tabIndex = 0;
  host.setAttribute('role', o.role || 'listbox');
  let first = -1;
  let active = -1;
  let raf = 0;
  const id = 'vl' + Math.random().toString(36).slice(2, 8);

  const draw = (force) => {
    const n = o.count();
    const from = Math.max(0, Math.floor(host.scrollTop / o.rowH) - 12);
    if (!force && from === first) return;
    first = from;
    const to = Math.min(n, from + Math.ceil((host.clientHeight || 600) / o.rowH) + 24);
    let html = '';
    for (let i = from; i < to; i++) html += `<div class="vl-row${i === active ? ' active' : ''}" id="${id}-${i}" data-i="${i}" role="${o.itemRole || 'option'}" aria-setsize="${n}" aria-posinset="${i + 1}" ${o.attrs ? o.attrs(i) : ''} style="height:${o.rowH}px">${o.row(i)}</div>`;
    win.style.transform = `translateY(${from * o.rowH}px)`;
    win.innerHTML = html;
    if (active >= 0) host.setAttribute('aria-activedescendant', `${id}-${active}`); else host.removeAttribute('aria-activedescendant');
  };
  const api = {
    refresh() { sizer.style.height = o.count() * o.rowH + 'px'; if (active >= o.count()) active = o.count() - 1; draw(true); },
    show(i, center) {
      const y = i * o.rowH;
      if (y < host.scrollTop || y > host.scrollTop + host.clientHeight - o.rowH) host.scrollTop = Math.max(0, center ? y - host.clientHeight / 2 : y < host.scrollTop ? y : y - host.clientHeight + o.rowH);
      draw(true);
    },
    setActive(i) { active = i; if (i >= 0) api.show(i); else draw(true); },
    get active() { return active; },
  };
  host.onscroll = () => { cancelAnimationFrame(raf); raf = requestAnimationFrame(() => draw(false)); };
  host.onclick = (e) => {
    const row = e.target.closest('.vl-row');
    if (!row) return;
    active = Number(row.dataset.i);
    draw(true);
    o.open(active, e);
  };
  host.onkeydown = (e) => {
    if (e.ctrlKey || e.altKey || e.target !== host) return;
    const n = o.count();
    if (!n) return;
    const page = Math.max(1, Math.floor(host.clientHeight / o.rowH) - 1);
    const to = { ArrowDown: active + 1, ArrowUp: active - 1, PageDown: active + page, PageUp: active - page, Home: 0, End: n - 1 }[e.key];
    if (to !== undefined) { e.preventDefault(); api.setActive(Math.min(n - 1, Math.max(0, to))); return; }
    if (active < 0) return;
    if (o.key && o.key(e, active)) { e.preventDefault(); return; }
    if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); o.open(active, e); }
  };
  host._ro?.disconnect();
  host._ro = new ResizeObserver(() => draw(true));
  host._ro.observe(host);
  api.refresh();
  return api;
}
