'use strict';
/* global jg */
/* Now-playing player, synced lyrics on the edges, and colours that follow the music (album art + beat + tone). */
(function () {
  const $ = (s) => document.querySelector(s);
  const KEY = 'jg.theme';
  const SWATCHES = ['#38bdf8', '#818cf8', '#a78bfa', '#c084fc', '#2dd4bf', '#34d399', '#facc15', '#fb923c', '#f43f5e', '#f472b6', '#60a5fa', '#e2e8f0'];
  const defaults = { color: '#38bdf8', music: true, beat: true, lyrics: true, player: true };
  let theme = { ...defaults };
  try {
    const saved = JSON.parse(localStorage.getItem(KEY) || '{}');
    if (saved.color === '#9aa0aa') saved.color = '#38bdf8';
    theme = { ...defaults, ...saved };
  } catch { /* private storage */ }
  const save = () => { try { localStorage.setItem(KEY, JSON.stringify(theme)); } catch { /* ignore */ } };

  // ------------------------------------------------------------------ colour engine
  const root = document.documentElement.style;
  const cur = { h: 199, s: 88, l: 62 };      // what is on screen (eased)
  const target = { h: 199, s: 88, l: 62 };
  let artColor = null;                        // {h,s,l} from the album art
  let tone = 0.5;                             // 0 = bassy/dark .. 1 = bright/airy
  let beat = 0;

  function hexToHsl(hex) {
    const n = parseInt(hex.slice(1), 16);
    let r = (n >> 16 & 255) / 255, g = (n >> 8 & 255) / 255, b = (n & 255) / 255;
    const mx = Math.max(r, g, b), mn = Math.min(r, g, b);
    let h = 0, s = 0;
    const l = (mx + mn) / 2;
    if (mx !== mn) {
      const d = mx - mn;
      s = l > 0.5 ? d / (2 - mx - mn) : d / (mx + mn);
      h = mx === r ? (g - b) / d + (g < b ? 6 : 0) : mx === g ? (b - r) / d + 2 : (r - g) / d + 4;
      h *= 60;
    }
    return { h, s: s * 100, l: l * 100 };
  }

  function updateTarget() {
    const base = theme.music && artColor && track && track.status === 'Playing' ? artColor : hexToHsl(theme.color);
    target.h = base.h + (theme.music && analyser ? (tone - 0.5) * 50 : 0);
    target.s = Math.min(85, base.s);
    target.l = Math.max(58, Math.min(78, base.l + (theme.music && analyser ? (tone - 0.5) * 10 : 0)));
  }

  function hueStep(a, b, k) {
    let d = ((b - a + 540) % 360) - 180;
    return (a + d * k + 360) % 360;
  }

  function artToColor(dataUrl) {
    const img = new Image();
    img.onload = () => {
      const c = document.createElement('canvas');
      c.width = c.height = 24;
      const x = c.getContext('2d', { willReadFrequently: true });
      x.drawImage(img, 0, 0, 24, 24);
      const px = x.getImageData(0, 0, 24, 24).data;
      let r = 0, g = 0, b = 0, w = 0;
      for (let i = 0; i < px.length; i += 4) {
        const hsl = hexToHsl('#' + ((1 << 24) | (px[i] << 16) | (px[i + 1] << 8) | px[i + 2]).toString(16).slice(1));
        const weight = hsl.s > 25 && hsl.l > 18 && hsl.l < 88 ? hsl.s : 2;
        r += px[i] * weight; g += px[i + 1] * weight; b += px[i + 2] * weight; w += weight;
      }
      const hex = '#' + ((1 << 24) | (Math.round(r / w) << 16) | (Math.round(g / w) << 8) | Math.round(b / w)).toString(16).slice(1);
      artColor = hexToHsl(hex);
      artColor.s = Math.max(artColor.s, 35);
    };
    img.src = dataUrl;
  }

  // ------------------------------------------------------------------ system audio (beat + tone)
  let analyser = null, freq = null;
  const energyHist = [];
  let lastBeatAt = 0;

  async function startAudio() {
    if (analyser || !theme.music && !theme.beat) return;
    try {
      const stream = await navigator.mediaDevices.getDisplayMedia({ video: true, audio: true });
      stream.getVideoTracks().forEach((t) => t.stop());
      if (!stream.getAudioTracks().length) return;
      const ctx = new AudioContext();
      const src = ctx.createMediaStreamSource(stream);
      analyser = ctx.createAnalyser();
      analyser.fftSize = 1024;
      analyser.smoothingTimeConstant = 0.6;
      src.connect(analyser);
      freq = new Uint8Array(analyser.frequencyBinCount);
    } catch {
      analyser = null; // no permission / not supported: colours still follow the album art
    }
  }

  function analyse(now) {
    if (!analyser) return;
    analyser.getByteFrequencyData(freq);
    let bass = 0, sum = 0, weighted = 0;
    for (let i = 1; i < 7; i++) bass += freq[i];
    for (let i = 1; i < freq.length; i++) { sum += freq[i]; weighted += freq[i] * i; }
    bass /= 6;
    energyHist.push(bass);
    if (energyHist.length > 45) energyHist.shift();
    const avg = energyHist.reduce((a, b) => a + b, 0) / energyHist.length;
    if (bass > avg * 1.28 && bass > 90 && now - lastBeatAt > 140) { beat = 1; lastBeatAt = now; }
    const centroid = sum > 0 ? weighted / sum / freq.length : 0.5; // 0..1
    tone += (Math.min(1, centroid * 4) - tone) * 0.03;
    drawViz();
  }

  function drawViz() {
    const c = $('#plViz');
    if (!c || !freq || $('#player').hidden) return;
    const x = c.getContext('2d');
    const w = c.width, h = c.height, bars = 22;
    x.clearRect(0, 0, w, h);
    x.fillStyle = `hsl(${cur.h} ${cur.s + 10}% ${cur.l + 8}%)`;
    for (let i = 0; i < bars; i++) {
      const v = freq[Math.floor(Math.pow(i / bars, 1.7) * freq.length * 0.7) + 1] / 255;
      const bh = Math.max(2, v * h);
      x.fillRect(i * (w / bars) + 1, h - bh, w / bars - 2, bh);
    }
  }

  // ------------------------------------------------------------------ now playing
  let track = null, trackAt = 0, trackKey = '';
  let lyrics = null, lyricIdx = -2;

  function fmt(s) {
    s = Math.max(0, Math.floor(s || 0));
    return Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0');
  }

  function position() {
    if (!track) return 0;
    let p = track.position || 0;
    if (track.status === 'Playing') p += (performance.now() - trackAt) / 1000;
    return track.duration > 0 ? Math.min(p, track.duration) : p;
  }

  function parseLrc(text) {
    const out = [];
    for (const line of text.split(/\r?\n/)) {
      const m = line.match(/^\[(\d+):(\d+(?:\.\d+)?)\]\s*(.*)$/);
      if (m) out.push({ t: +m[1] * 60 + +m[2], text: m[3] || '♪' });
    }
    return out.sort((a, b) => a.t - b.t);
  }

  async function loadLyrics(t) {
    lyrics = null;
    lyricIdx = -2;
    renderLyrics(true);
    if (!theme.lyrics || !t.title) return;
    const key = trackKey;
    const res = await jg.lyrics({ title: t.title, artist: t.artist, duration: t.duration });
    if (key !== trackKey) return;
    if (res && res.synced) lyrics = { synced: true, lines: parseLrc(res.synced) };
    else if (res && res.plain) lyrics = { synced: false, lines: res.plain.split(/\r?\n/).filter(Boolean).map((text) => ({ t: 0, text })) };
    else lyrics = { none: true, lines: [] };
    renderLyrics(true);
  }

  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

  function renderLyrics(force) {
    const on = theme.lyrics && track && track.type === 'track' && lyrics && !lyrics.none;
    document.body.classList.toggle('lyrics-on', !!on);
    const L = $('#lyricsLeft'), R = $('#lyricsRight');
    if (!on) {
      L.innerHTML = R.innerHTML = '';
      return;
    }
    let idx = 0;
    if (lyrics.synced) {
      const p = position() + 0.25;
      idx = -1;
      for (let i = 0; i < lyrics.lines.length; i++) if (lyrics.lines[i].t <= p) idx = i; else break;
    } else {
      idx = track.duration > 0 ? Math.floor(position() / track.duration * lyrics.lines.length) : 0;
    }
    if (idx === lyricIdx && !force) return;
    lyricIdx = idx;
    const line = (i, cls) => (i >= 0 && i < lyrics.lines.length ? `<div class="ly ${cls}">${esc(lyrics.lines[i].text)}</div>` : '');
    // left: what was just sung + the current line; right: what comes next
    L.innerHTML = line(idx - 3, 'past') + line(idx - 2, 'past') + line(idx - 1, 'past') + (idx >= 0 ? line(idx, 'now') : '<div class="ly now">♪</div>')
      + (lyrics.synced ? '' : '<div class="ly-note">senkron söz bulunamadı</div>');
    R.innerHTML = line(idx + 1, 'next') + line(idx + 2, 'next') + line(idx + 3, '') + line(idx + 4, '') + line(idx + 5, '');
  }

  function renderPlayer(changedTrack = false) {
    const hasTrack = track && track.type === 'track';
    const show = theme.player;
    $('#player').hidden = !show;
    $('#btnShowPlayer').hidden = !!theme.player;
    document.body.classList.toggle('player-on', !!show);
    if (!show) return;
    if (!hasTrack) {
      $('#plTitle').textContent = 'Şu an çalan şarkı yok';
      $('#plTitle').title = '';
      $('#plArtist').textContent = 'Spotify · YouTube · Tarayıcı otomatik algılanır';
      $('#plPlayIcon').innerHTML = '<use href="#i-play"/>';
      $('#plProgress').style.width = '0%';
      $('#plPos').textContent = '0:00';
      $('#plDur').textContent = '0:00';
      $('#player').classList.add('idle');
      return;
    }
    const titleEl = $('#plTitle');
    titleEl.textContent = track.title || 'Bilinmeyen parça';
    titleEl.title = track.title || '';
    if (changedTrack) {
      titleEl.classList.remove('edit-pop');
      void titleEl.offsetWidth;
      titleEl.classList.add('edit-pop');
    }
    const statusTxt = track.status === 'Playing' ? 'Çalıyor' : 'Duraklatıldı';
    $('#plArtist').textContent = [track.artist && track.artist.replace(/\s*-\s*Topic$/, ''), track.app, statusTxt].filter(Boolean).join(' · ');
    $('#plPlayIcon').innerHTML = `<use href="#i-${track.status === 'Playing' ? 'pause' : 'play'}"/>`;
    $('#player').classList.toggle('idle', track.status !== 'Playing');
  }

  function onMedia(ev) {
    if (ev.type === 'none') {
      track = null;
      trackKey = '';
      $('#plArt').innerHTML = '<svg><use href="#i-music"/></svg>';
      renderPlayer(false);
      renderLyrics(true);
      updateTarget();
      return;
    }
    if (ev.type !== 'track') return;
    const key = (ev.title || '') + '|' + (ev.artist || '');
    const changed = key !== trackKey;
    track = ev;
    trackAt = performance.now();
    if (changed) {
      trackKey = key;
      $('#plArt').innerHTML = ev.thumb ? `<img src="${ev.thumb}" alt="">` : '<svg><use href="#i-music"/></svg>';
      if (ev.thumb) artToColor(ev.thumb); else artColor = null;
      loadLyrics(ev);
    }
    renderPlayer(changed);
    updateTarget();
  }
  jg.onMedia(onMedia);

  $('#plPlay').addEventListener('click', () => jg.mediaCmd('toggle'));
  $('#plNext').addEventListener('click', () => jg.mediaCmd('next'));
  $('#plPrev').addEventListener('click', () => jg.mediaCmd('prev'));
  $('#plClose').addEventListener('click', () => { theme.player = false; save(); syncPop(); renderPlayer(); });
  $('#btnShowPlayer').addEventListener('click', () => { theme.player = true; save(); syncPop(); renderPlayer(); });

  // ------------------------------------------------------------------ theme popover
  const pop = $('#themePop');
  $('#swatches').innerHTML = SWATCHES.map((c) => `<button class="swatch" data-c="${c}" style="background:${c}" title="${c}"></button>`).join('');
  function syncPop() {
    document.querySelectorAll('.swatch').forEach((s) => s.classList.toggle('on', s.dataset.c === theme.color));
    $('#customColor').value = theme.color;
    $('#thMusic').checked = theme.music;
    $('#thBeat').checked = theme.beat;
    $('#thLyrics').checked = theme.lyrics;
    $('#thPlayer').checked = theme.player;
    document.body.classList.toggle('no-beat', !theme.beat);
  }
  document.querySelectorAll('.swatch').forEach((s) => s.addEventListener('click', () => { theme.color = s.dataset.c; save(); syncPop(); updateTarget(); }));
  $('#customColor').addEventListener('input', (e) => { theme.color = e.target.value; save(); syncPop(); updateTarget(); });
  for (const [id, k] of [['#thMusic', 'music'], ['#thBeat', 'beat'], ['#thLyrics', 'lyrics'], ['#thPlayer', 'player']]) {
    $(id).addEventListener('change', (e) => {
      theme[k] = e.target.checked;
      save();
      syncPop();
      updateTarget();
      renderPlayer();
      if (k === 'lyrics' && theme.lyrics && track) loadLyrics(track); else renderLyrics(true);
      if ((k === 'music' || k === 'beat') && e.target.checked) startAudio();
    });
  }
  $('#btnTheme').addEventListener('click', (e) => { e.stopPropagation(); pop.hidden = !pop.hidden; });
  document.addEventListener('click', (e) => { if (!pop.hidden && !pop.contains(e.target)) pop.hidden = true; });
  syncPop();

  // ------------------------------------------------------------------ frame loop
  function frame(now) {
    analyse(now);
    beat *= 0.86;
    cur.h = hueStep(cur.h, target.h, 0.04);
    cur.s += (target.s - cur.s) * 0.04;
    cur.l += (target.l - cur.l) * 0.04;
    root.setProperty('--ah', cur.h.toFixed(1));
    root.setProperty('--as', cur.s.toFixed(1) + '%');
    root.setProperty('--al', cur.l.toFixed(1) + '%');
    root.setProperty('--beat', theme.beat ? beat.toFixed(3) : '0');
    if (track && track.type === 'track') {
      const p = position();
      $('#plProgress').style.width = (track.duration > 0 ? (p / track.duration) * 100 : 0) + '%';
      $('#plPos').textContent = fmt(p);
      $('#plDur').textContent = fmt(track.duration);
      if (lyrics && !lyrics.none) renderLyrics(false);
    }
    requestAnimationFrame(frame);
  }
  updateTarget();
  renderPlayer(false);
  requestAnimationFrame(frame);
  jg.mediaLast().then((ev) => { if (ev) onMedia(ev); });
  startAudio();
  // some systems only allow capture after a user gesture
  window.addEventListener('pointerdown', () => { if (!analyser) startAudio(); }, { once: true });
})();
