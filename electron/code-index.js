'use strict';
// Kod gezgininin beyni: çıktı klasöründeki sembol dizinini (.jarglass.d/symbols.jsonl) ve kaynakları okur.
// Arama, tanıma gitme ve kullanım satırlarını bulma burada. Electron'a bağımlı değil; code-worker.js içinde çalışır.
const fs = require('node:fs');
const path = require('node:path');

const HIDDEN = new Set(['.jarglass', '.jarglass.d']);
const TEXT_EXT = new Set(['.java', '.kt', '.json', '.toml', '.md', '.txt', '.properties', '.cfg', '.mf', '.xml', '.yml', '.yaml', '.gradle', '.accesswidener', '.fsh', '.vsh', '.glsl', '.lang', '.mcmeta']);
const MAX_FILES = 150000;
const MAX_TEXT = 6 * 1024 * 1024;
const LIMIT = 1000;

const escapeRe = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const simple = (internal) => internal.slice(Math.max(internal.lastIndexOf('/'), internal.lastIndexOf('$')) + 1);
const norm = (t) => t.replace(/\r\n?/g, '\n');
const lineOf = (text, offset) => { let n = 1; for (let i = text.indexOf('\n'); i >= 0 && i < offset; i = text.indexOf('\n', i + 1)) n++; return n; };

// ---------------------------------------------------------------- dosyalar

function walk(root, filter) {
  const out = [];
  const visit = (dir, rel) => {
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (out.length >= MAX_FILES) return;
      if (!rel && HIDDEN.has(e.name)) continue;
      const r = rel ? rel + '/' + e.name : e.name;
      if (e.isDirectory()) visit(path.join(dir, e.name), r);
      else if (e.isFile() && (!filter || filter(e.name))) out.push(r);
    }
  };
  visit(root, '');
  return out;
}

function readText(root, rel) {
  const file = path.resolve(root, rel);
  if (!file.startsWith(path.resolve(root) + path.sep)) throw new Error('Erişim yok');
  if (fs.statSync(file).size > MAX_TEXT) return '';
  return norm(fs.readFileSync(file, 'utf8'));
}

// ---------------------------------------------------------------- arama

function matcher({ query, regex, matchCase }, global) {
  try {
    return new RegExp(regex ? query : escapeRe(query), (global ? 'g' : '') + (matchCase ? '' : 'i'));
  } catch (e) {
    throw new Error('Düzenli ifade geçersiz: ' + e.message.replace(/^Invalid regular expression: /, ''));
  }
}

const STRING_LITERAL = /"(?:\\.|[^"\\])*"/g;

/** Metin araması; literals: yalnız çift tırnak içleri. */
function searchText(root, opts) {
  const re = matcher(opts, true);
  const literals = opts.kind === 'string';
  const files = walk(root, (n) => (literals ? /\.(java|kt)$/i.test(n) : TEXT_EXT.has(path.extname(n).toLowerCase()))).sort();
  const results = [];
  let scanned = 0;
  for (const rel of files) {
    if (results.length >= LIMIT) break;
    let text;
    try { text = readText(root, rel); } catch { continue; }
    scanned++;
    re.lastIndex = 0;
    if (!re.test(text)) continue;
    const lines = text.split('\n');
    for (let n = 0; n < lines.length && results.length < LIMIT; n++) {
      const line = lines[n];
      const spans = literals ? [...line.matchAll(STRING_LITERAL)].map((m) => [m.index + 1, m[0].slice(1, -1)]) : [[0, line]];
      for (const [from, part] of spans) {
        re.lastIndex = 0;
        const m = re.exec(part);
        if (!m || !m[0].length) continue;
        const at = from + m.index;
        const cut = Math.max(0, at - 40);
        const lead = line.slice(cut, at).trimStart();
        results.push({ kind: opts.kind, file: rel, line: n + 1, text: lead + line.slice(at, at + 180), at: lead.length, len: Math.min(m[0].length, 180) });
        break;
      }
    }
  }
  return { results, truncated: results.length >= LIMIT, files: scanned };
}

// ---------------------------------------------------------------- sembol dizini

/** Java tip betimleyicisini okunur yazar: "(IL a/B;)V" -> "(int, B)". */
function readableArgs(desc) {
  return '(' + argTypes(desc).map(typeName).join(', ') + ')';
}
const PRIM = { I: 'int', J: 'long', Z: 'boolean', B: 'byte', C: 'char', S: 'short', F: 'float', D: 'double', V: 'void' };
function typeName(d) {
  const dims = d.lastIndexOf('[') + 1;
  const base = d.slice(dims);
  return (PRIM[base] || simple(base.slice(1, -1))) + '[]'.repeat(dims);
}
const argTypes = (desc) => desc.slice(1, desc.indexOf(')')).match(/\[*(?:L[^;]+;|[A-Z])/g) || [];
const classOf = (desc) => (desc && desc.endsWith(';') && desc[0] === 'L' ? desc.slice(1, -1) : null);

class Index {
  constructor(root) {
    this.root = root;
    this.classes = new Map();  // iç ad -> kayıt
    this.bySimple = new Map(); // kısa ad -> [iç ad]
    this.byFile = new Map();
    this.parsed = new Map();
    const file = path.join(root, '.jarglass.d', 'symbols.jsonl');
    this.available = fs.existsSync(file);
    if (!this.available) return;
    for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
      if (!line) continue;
      const c = JSON.parse(line);
      if (!this.classes.has(c.n)) this.classes.set(c.n, c); // aynı ad iki arşivde: ilki (ana JAR) kazanır
      push(this.bySimple, simple(c.n), c.n);
      push(this.byFile, c.p, c);
    }
  }

  supers(name) {
    const out = [];
    const seen = new Set();
    const q = [name];
    while (q.length) {
      const n = q.shift();
      const c = this.classes.get(n);
      if (!c || seen.has(n)) continue;
      seen.add(n);
      out.push(c);
      if (c.s) q.push(c.s);
      if (c.i) q.push(...c.i);
    }
    return out;
  }

  /** Üyeyi sınıfta ve üst tiplerinde arar; argc < 0: parametre sayısı bilinmiyor. */
  member(owner, kind, name, argc = -1) {
    for (const c of this.supers(owner)) {
      const all = (kind === 'method' ? c.m : c.f).filter((m) => m[0] === name);
      const fit = kind === 'method' && argc >= 0 ? all.filter((m) => argTypes(m[1]).length === argc) : all;
      if (fit.length) return fit.map((m) => ({ cls: c.n, kind, name, desc: m[1] }));
      if (all.length) return all.map((m) => ({ cls: c.n, kind, name, desc: m[1] }));
    }
    return [];
  }

  search(opts) {
    if (!this.available) return { results: [], truncated: false, noIndex: true };
    const re = matcher(opts);
    const q = opts.query.toLowerCase();
    const found = [];
    for (const c of this.classes.values()) {
      if (opts.kind === 'class') {
        const nm = opts.regex || opts.query.includes('.') ? c.n.replace(/[/$]/g, '.') : simple(c.n);
        if (re.test(nm)) found.push({ kind: 'class', cls: c.n, name: simple(c.n), desc: '', file: c.p });
      } else for (const m of opts.kind === 'method' ? c.m : c.f) {
        if (m[0] !== '<init>' && re.test(m[0])) found.push({ kind: opts.kind, cls: c.n, name: m[0], desc: m[1], file: c.p });
      }
    }
    const rank = (r) => { const n = r.name.toLowerCase(); return n === q ? 0 : n.startsWith(q) ? 1 : 2; };
    found.sort((a, b) => rank(a) - rank(b) || a.name.length - b.name.length || a.name.localeCompare(b.name) || a.cls.localeCompare(b.cls));
    const results = found.slice(0, LIMIT).map((r) => ({ ...r, label: label(r) }));
    return { results, truncated: found.length > LIMIT, total: found.length };
  }

  /** Bir kaynak dosyasında tanımlı sınıflar (arşiv numarasıyla). */
  file(rel) {
    return (this.byFile.get(rel) || []).map((c) => ({ unit: c.u, name: c.n }));
  }

  source(rel) {
    let s = this.parsed.get(rel);
    if (!s) {
      s = new Source(readText(this.root, rel));
      this.parsed.set(rel, s);
      if (this.parsed.size > 60) this.parsed.delete(this.parsed.keys().next().value);
    }
    return s;
  }

  /** Tanımın dosyası ve satırı. */
  locate({ cls, kind, name, desc }) {
    const c = this.classes.get(cls);
    if (!c) return null;
    const src = this.source(c.p);
    const at = src.find(cls, kind, name, desc);
    return { file: c.p, line: at < 0 ? 1 : lineOf(src.text, at), exact: at >= 0 };
  }

  /** İmlecin altındaki ad neyi gösteriyor? exact=false: alıcının tipi bilinmiyor, aynı adlı adaylar listelenir. */
  resolve(rel, offset) {
    if (!this.available) return { noIndex: true };
    const src = this.source(rel);
    const w = src.wordAt(offset);
    if (!w) return null;
    const r = new Resolver(this, src, rel).at(w);
    if (!r) return { word: w.word, targets: [] };
    return { word: w.word, exact: r.exact, targets: r.targets.slice(0, 200).map((t) => ({ ...t, label: label(t), ...this.locate(t) })) };
  }

  /** Motorun bulduğu "şu metodun içinde" bilgisini kaynak satırlarına çevirir. */
  usageLines(usages, kind, name, cls) {
    const word = kind === 'class' || name === '<init>' ? simple(cls) : name;
    const re = new RegExp('(?<![\\w$])' + escapeRe(word) + '(?![\\w$])', 'g');
    const out = new Map();
    for (const u of usages) {
      const c = this.classes.get(u.cls) || this.classes.get(outer(u.cls, this.classes));
      if (!c) continue;
      const src = this.source(c.p);
      let hits = [];
      const body = src.bodyOf(u.cls, u.method, u.desc);
      const scan = (from, to) => {
        re.lastIndex = from;
        for (let m; (m = re.exec(src.code)) && m.index < to;) hits.push(m.index);
      };
      if (body) scan(...body);
      if (!hits.length) scan(0, src.code.length); // lambda gövdesi, alan başlatıcısı ya da import
      const decl = kind === 'method' || kind === 'field' ? src.declarations(word) : null;
      if (decl) hits = hits.filter((h) => !decl.has(h));
      const lines = src.lines();
      for (const h of hits) {
        const line = lineOf(src.text, h);
        const key = c.p + ':' + line;
        if (!out.has(key)) out.set(key, { file: c.p, line, text: lines[line - 1].trim().slice(0, 220), in: simple(u.cls) + (u.method && u.method !== '<clinit>' ? '.' + (u.method === '<init>' ? 'kurucu' : u.method) : '') });
      }
      if (!hits.length && !out.has(c.p + ':' + u.method)) {
        const l = this.locate({ cls: c.n, kind: u.method ? 'method' : 'class', name: u.method, desc: u.desc });
        out.set(c.p + ':' + u.method, { file: c.p, line: l ? l.line : 1, text: '(kaynakta ad geçmiyor, bytecode içinde var)', in: simple(u.cls) + '.' + u.method });
      }
    }
    return [...out.values()].sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line);
  }

  /** İmlecin içinde bulunduğu üye (bytecode bölmesini eşlemek için). */
  memberAt(rel, offset) {
    const src = this.source(rel);
    const cls = src.enclosing(offset);
    if (!cls) return null;
    const name = this.internal(rel, cls);
    const c = this.classes.get(name);
    if (c) for (const m of c.m) {
      const b = src.bodyOf(name, m[0], m[1]);
      if (b && offset >= b[0] && offset < b[1]) return { cls: name, name: m[0], desc: m[1] };
    }
    return { cls: name, name: '', desc: '' };
  }

  internal(rel, decl) {
    const want = decl.path.join('$');
    const c = (this.byFile.get(rel) || []).find((x) => x.n.slice(x.n.lastIndexOf('/') + 1) === want);
    return c ? c.n : (this.byFile.get(rel) || [])[0]?.n || want;
  }
}

const push = (map, k, v) => { const l = map.get(k); if (l) l.push(v); else map.set(k, [v]); };
const outer = (n, classes) => { for (let i = n.lastIndexOf('$'); i > 0; i = n.lastIndexOf('$', i - 1)) if (classes.has(n.slice(0, i))) return n.slice(0, i); return n; };
function label(t) {
  const c = t.cls.slice(t.cls.lastIndexOf('/') + 1).replace(/\$/g, '.');
  if (t.kind === 'class') return c;
  if (t.kind === 'field') return `${c}.${t.name} : ${typeName(t.desc)}`;
  return `${c}${t.name === '<init>' ? '' : '.' + t.name}${readableArgs(t.desc)}`;
}

// ---------------------------------------------------------------- tek kaynak dosyası

/** Yorum ve metin içeriklerini aynı uzunlukta boşlukla örter; böylece aramalar yalnız kodu görür. */
function maskCode(text) {
  return text.replace(/\/\*[\s\S]*?(?:\*\/|$)|\/\/[^\n]*|"""[\s\S]*?(?:"""|$)|"(?:\\.|[^"\\\n])*"?|'(?:\\.|[^'\\\n])*'?/g,
    (m) => (m[0] === '/' ? m.replace(/[^\n]/g, ' ') : m[0] + m.slice(1, -1).replace(/[^\n]/g, ' ') + (m.length > 1 ? m[m.length - 1] : '')));
}

class Source {
  constructor(text) {
    this.text = text;
    this.code = maskCode(text);
    this.pkg = (/^\s*package\s+([\w.$]+)\s*;/m.exec(this.code) || [])[1]?.replace(/\./g, '/') || '';
    this.match = new Map(); // açan ayraç -> kapatan
    this.depth = null;
    const stack = [];
    for (let i = 0; i < this.code.length; i++) {
      const ch = this.code[i];
      if (ch === '{' || ch === '(') stack.push(i);
      else if (ch === '}' || ch === ')') {
        const want = ch === '}' ? '{' : '(';
        while (stack.length && this.code[stack[stack.length - 1]] !== want) stack.pop();
        if (stack.length) this.match.set(stack.pop(), i);
      }
    }
    this.classes = [];
    const re = /(?<![\w$.])(?:class|interface|enum|record)\s+([\w$]+)/g;
    for (let m; (m = re.exec(this.code));) {
      const nameAt = m.index + m[0].length - m[1].length;
      let i = re.lastIndex;
      while (i < this.code.length && this.code[i] !== '{' && this.code[i] !== ';' && this.code[i] !== '}') i = this.code[i] === '(' ? (this.match.get(i) ?? i) + 1 : i + 1;
      if (this.code[i] !== '{') continue;
      this.classes.push({ name: m[1], nameAt, open: i, close: this.match.get(i) ?? this.code.length });
    }
    for (const c of this.classes) {
      const up = this.classes.filter((o) => o !== c && o.open < c.nameAt && o.close > c.close).sort((a, b) => b.open - a.open)[0];
      c.parent = up || null;
    }
    for (const c of this.classes) { c.path = []; for (let p = c; p; p = p.parent) c.path.unshift(p.name); }
  }

  lines() { return (this._lines ||= this.text.split('\n')); }

  wordAt(offset) {
    const isW = (c) => c !== undefined && /[\w$]/.test(c);
    let a = offset;
    if (!isW(this.code[a]) && isW(this.code[a - 1])) a--;
    if (!isW(this.code[a])) return null;
    let b = a;
    while (isW(this.code[a - 1])) a--;
    while (isW(this.code[b])) b++;
    const word = this.code.slice(a, b);
    return /^\d/.test(word) ? null : { word, start: a, end: b };
  }

  enclosing(offset) {
    return this.classes.filter((c) => offset >= c.nameAt && offset <= c.close).sort((a, b) => b.open - a.open)[0] || null;
  }

  decl(internal) {
    const p = internal.slice(internal.lastIndexOf('/') + 1);
    for (let n = p; n; n = n.includes('$') ? n.slice(0, n.lastIndexOf('$')) : '') {
      const c = this.classes.find((x) => x.path.join('$') === n);
      if (c) return c;
    }
    return null;
  }

  /** Sınıf gövdesinin doğrudan içindeki konumlar (metot gövdeleri ve iç sınıflar atlanır). */
  * top(c) {
    for (let i = c.open + 1; i < c.close; i++) {
      const ch = this.code[i];
      if (ch === '{' || ch === '(') { yield i; i = this.match.get(i) ?? c.close; } else yield i;
    }
  }

  /** c içinde adı name olan üyelerin konumları. */
  members(c, name, method) {
    const out = [];
    const isW = (x) => x !== undefined && /[\w$]/.test(x);
    let skipInit = false;
    for (const i of this.top(c)) {
      const ch = this.code[i];
      if (ch === ';' || ch === '{') skipInit = false;
      else if (ch === '=') skipInit = true;       // alan başlatıcısı üye bildirimi değildir
      else if (ch === ',' && !method) skipInit = false;
      if (skipInit || ch !== name[0] || isW(this.code[i - 1]) || !this.code.startsWith(name, i) || isW(this.code[i + name.length])) continue;
      const before = this.code.slice(0, i).trimEnd();
      const prev = before[before.length - 1];
      if (prev === '@' || prev === '.') continue;
      const next = this.code.slice(i + name.length).match(/^\s*(\S)/);
      const nx = next ? next[1] : '';
      if (method ? nx === '(' : /[=;,[({}]/.test(nx) && !(nx === '(' && !/[,{;}]/.test(prev))) out.push(i);
    }
    return out;
  }

  params(at, name) {
    const open = this.code.indexOf('(', at + name.length);
    const close = this.match.get(open);
    if (close === undefined) return [];
    const list = [];
    let depth = 0;
    let cur = '';
    for (const ch of this.code.slice(open + 1, close)) {
      if (ch === '<' || ch === '(' || ch === '[') depth++;
      else if (ch === '>' || ch === ')' || ch === ']') depth--;
      if (ch === ',' && !depth) { list.push(cur); cur = ''; } else cur += ch;
    }
    if (cur.trim()) list.push(cur);
    return list.map((p) => p.replace(/@[\w$.]+(?:\s*\([^)]*\))?/g, ' ').replace(/\bfinal\b/g, ' ').replace(/<.*>/g, '').trim());
  }

  find(cls, kind, name, desc) {
    const c = this.decl(cls);
    if (!c) return -1;
    if (kind === 'class' || !name) return c.nameAt;
    const nm = name === '<init>' ? c.name : name;
    const at = this.members(c, nm, kind === 'method');
    if (kind !== 'method') return at.length ? at[0] : new RegExp('\\(.*(?<![\\w$])' + escapeRe(name) + '(?![\\w$])', 's').test(this.code.slice(c.nameAt, c.open)) ? c.nameAt : -1;
    if (!at.length) return name === '<init>' ? c.nameAt : -1;
    if (!desc) return at[0];
    const types = argTypes(desc).map(typeName);
    const score = (i) => {
      const p = this.params(i, nm);
      if (p.length !== types.length) return -1;
      return p.reduce((s, x, k) => s + (x.replace(/\.\.\./, '[]').split(/\s+/)[0].split('.').pop() === types[k] ? 1 : 0), 0);
    };
    let best = at[0];
    let top = -2;
    for (const i of at) { const s = score(i); if (s > top) { top = s; best = i; } }
    return best;
  }

  /** Üyenin adından gövdesinin sonuna kadar olan aralık. */
  bodyOf(cls, method, desc) {
    const c = this.decl(cls);
    if (!c) return null;
    if (!method) return [c.nameAt, c.open];
    const at = this.find(cls, 'method', method, desc);
    if (at < 0 || at === c.nameAt) return method === '<init>' || method === '<clinit>' || at < 0 ? [c.open, c.close] : null;
    const close = this.match.get(this.code.indexOf('(', at));
    if (close === undefined) return null;
    let i = close + 1;
    while (i < c.close && this.code[i] !== '{' && this.code[i] !== ';') i++;
    return [at, this.code[i] === '{' ? (this.match.get(i) ?? c.close) + 1 : i + 1];
  }

  declarations(word) {
    const s = new Set();
    for (const c of this.classes) { for (const i of this.members(c, word, true)) s.add(i); for (const i of this.members(c, word, false)) s.add(i); }
    return s;
  }
}

// ---------------------------------------------------------------- ad çözme

/** Tip belli ama JAR'da değil (JDK, kütüphane): aday aramak yanıltıcı olur. */
const EXTERNAL = '\0';

class Resolver {
  constructor(index, src, rel) {
    this.ix = index;
    this.src = src;
    this.rel = rel;
  }

  chain(offset) {
    const out = [];
    for (let c = this.src.enclosing(offset); c; c = c.parent) out.push(this.ix.internal(this.rel, c));
    return out;
  }

  type(name, offset) {
    const ix = this.ix;
    const parts = name.split('.');
    const first = parts[0];
    let found = null;
    for (const c of this.chain(offset)) {
      if (simple(c) === first) { found = c; break; }
      for (const s of ix.supers(c)) if (ix.classes.has(s.n + '$' + first)) { found = s.n + '$' + first; break; }
      if (found) break;
    }
    if (!found) {
      const imp = new RegExp('^\\s*import\\s+(?:static\\s+)?([\\w.$]+\\.' + escapeRe(first) + ')\\s*;', 'm').exec(this.src.code);
      if (imp) {
        const segs = imp[1].split('.');
        for (let k = segs.length - 1; k > 0 && !found; k--) {
          const n = segs.slice(0, k).join('/') + '/' + segs.slice(k).join('$');
          if (ix.classes.has(n)) found = n;
        }
        if (!found) return null; // JAR dışından (JDK, kütüphane)
      }
    }
    if (!found) {
      const same = (this.src.pkg ? this.src.pkg + '/' : '') + first;
      if (ix.classes.has(same)) found = same;
    }
    if (!found && /^[a-z]/.test(first) && parts.length > 1) { // tam adla yazılmış
      for (let k = parts.length - 1; k > 0 && !found; k--) { const n = parts.slice(0, k).join('/') + '/' + parts.slice(k).join('$'); if (ix.classes.has(n)) return n; }
    }
    if (!found) {
      const star = [...this.src.code.matchAll(/^\s*import\s+([\w.$]+)\.\*\s*;/gm)].map((m) => m[1].replace(/\./g, '/') + '/' + first).find((n) => ix.classes.has(n));
      if (star) found = star;
    }
    for (const p of parts.slice(1)) { if (!found) return null; found = ix.classes.has(found + '$' + p) ? found + '$' + p : null; }
    return found;
  }

  /** offset'ten önce bildirilen yerel değişken/parametrenin tipi; yoksa null. */
  local(name, offset) {
    const c = this.src.enclosing(offset);
    const from = c ? c.open : 0;
    const re = new RegExp('(?<![\\w$.])([A-Za-z_$][\\w$.]*)(?:\\s*<[^;{}()=]*>)?((?:\\s*\\[\\])*)\\s+' + escapeRe(name) + '(?![\\w$])(?!\\s*\\()', 'g');
    const part = this.src.code.slice(from, offset);
    let last = null;
    for (let m; (m = re.exec(part));) if (!/^(private|protected|public|static|abstract|native|synchronized|default|transient|volatile|strictfp|return|new|throw|else|case|instanceof|package|import|extends|implements|assert|yield)$/.test(m[1])) last = m;
    if (!last) return undefined;
    if (last[2]) return EXTERNAL; // dizi
    if (last[1] === 'var' || last[1] === 'final') {
      const n = new RegExp('^\\s*=\\s*new\\s+([\\w$.]+)').exec(part.slice(last.index + last[0].length));
      return n ? this.type(n[1], offset) || EXTERNAL : null;
    }
    if (PRIM_NAMES.has(last[1])) return EXTERNAL;
    return this.type(last[1], offset) || (/^[A-Z][A-Z0-9]?$/.test(last[1]) ? null : EXTERNAL); // T, K…: tip parametresi
  }

  typeOf(desc) {
    const c = classOf(desc);
    return c && this.ix.classes.has(c) ? c : c === 'java/lang/Object' ? null : EXTERNAL;
  }

  argc(open) {
    const close = this.src.match.get(open);
    if (close === undefined) return -1;
    const s = this.src.code.slice(open + 1, close);
    if (!s.trim()) return 0;
    let n = 1;
    for (let i = open + 1; i < close; i++) {
      const ch = this.src.code[i];
      if (ch === '(' || ch === '{') i = this.src.match.get(i) ?? close;
      else if (ch === ',') n++;
      else if (ch === '<') { const g = /^<[\w\s.,?&[\]$<>]*>(?=[\s({:])/.exec(this.src.code.slice(i, close)); if (g) i += g[0].length - 1; }
    }
    return n;
  }

  /** dot konumundaki noktadan önceki ifadenin tipi. */
  receiver(dot) {
    const code = this.src.code;
    let i = dot - 1;
    while (/\s/.test(code[i])) i--;
    let open = -1;
    if (code[i] === ')') {
      open = [...this.src.match].find(([, v]) => v === i)?.[0] ?? -1;
      if (open < 0) return null;
      i = open - 1;
      while (/\s/.test(code[i])) i--;
      if (!/[\w$>]/.test(code[i])) { // (Tip)ifade ya da ((Tip)ifade)
        const cast = /^\(\s*\(\s*([\w$.]+)(?:<[^()]*>)?\s*\)/.exec(code.slice(open));
        return cast ? this.type(cast[1], dot) || EXTERNAL : null;
      }
      if (code[i] === '>') { const g = code.lastIndexOf('<', i); if (g < 0) return null; i = g - 1; }
    }
    if (code[i] === '"') return EXTERNAL;
    const w = this.src.wordAt(i);
    if (!w) return null;
    if (w.word === 'class') return EXTERNAL;
    if (w.word === 'this' && open < 0) return this.chain(dot)[0] || null;
    if (w.word === 'super') { const c = this.ix.classes.get(this.chain(dot)[0]); return !c || !c.s || !this.ix.classes.has(c.s) ? EXTERNAL : c.s; }
    if (open >= 0) {
      const nw = /new\s+((?:[\w$]+\s*\.\s*)*)$/.exec(code.slice(Math.max(0, w.start - 200), w.start));
      if (nw) return this.type((nw[1] + w.word).replace(/\s/g, ''), dot) || EXTERNAL;
      const inner = this.dotBefore(w.start);
      if (inner >= 0 && this.receiver(inner) === EXTERNAL) return EXTERNAL;
      const hit = this.memberTargets(w, 'method', this.argc(open));
      if (!hit || !hit.exact) return null;
      const d = hit.targets[0].desc;
      return this.typeOf(d.slice(d.indexOf(')') + 1));
    }
    const before = this.dotBefore(w.start);
    if (before < 0) {
      const l = this.local(w.word, w.start);
      if (l !== undefined) return l;
      if (/^[A-Z]/.test(w.word)) { const t = this.type(w.word, dot); if (t) return t; }
    } else {
      const full = /((?:[\w$]+\s*\.\s*)+)$/.exec(code.slice(Math.max(0, w.start - 300), w.start));
      if (full) { const t = this.type((full[1] + w.word).replace(/\s/g, ''), dot); if (t) return t; }
    }
    const f = this.memberTargets(w, 'field', -1);
    if (f && f.exact) return this.typeOf(f.targets[0].desc);
    return before < 0 && /^[A-Z]\w*[a-z]/.test(w.word) ? EXTERNAL : null; // JDK sınıfının statik üyesi
  }

  dotBefore(start) {
    let i = start - 1;
    while (/\s/.test(this.src.code[i] || '')) i--;
    if (this.src.code[i] === '.') return i;
    return this.src.code[i] === ':' && this.src.code[i - 1] === ':' ? i - 1 : -1;
  }

  memberTargets(w, kind, argc) {
    const dot = this.dotBefore(w.start);
    let owners;
    if (dot < 0) owners = this.chain(w.start);
    else {
      const t = this.receiver(dot);
      if (t === EXTERNAL) return null;
      owners = t ? [t] : [];
    }
    for (const o of owners) {
      const hit = this.ix.member(o, kind, w.word, argc);
      if (hit.length) return { exact: true, targets: hit };
    }
    if (dot < 0) { // import static
      const imp = new RegExp('^\\s*import\\s+static\\s+([\\w.$]+)\\.(?:' + escapeRe(w.word) + '|\\*)\\s*;', 'gm');
      for (const m of this.src.code.matchAll(imp)) {
        const n = this.type(m[1], 0) || (this.ix.classes.has(m[1].replace(/\./g, '/')) ? m[1].replace(/\./g, '/') : null);
        const hit = n ? this.ix.member(n, kind, w.word, argc) : [];
        if (hit.length) return { exact: true, targets: hit };
      }
    }
    if (owners.length && dot >= 0) return null; // tip belli ama üye JAR dışındaki bir üst tipten geliyor
    const all = [];
    for (const c of this.ix.classes.values()) for (const m of kind === 'method' ? c.m : c.f) {
      if (m[0] === w.word && (kind !== 'method' || argc < 0 || argTypes(m[1]).length === argc)) all.push({ cls: c.n, kind, name: w.word, desc: m[1] });
    }
    return dot >= 0 && all.length ? { exact: false, targets: all } : null;
  }

  at(w) {
    const { src, ix } = this;
    // bildirimin kendisi
    for (const c of src.classes) {
      const n = ix.internal(this.rel, c);
      if (c.nameAt === w.start) return { exact: true, targets: [{ cls: n, kind: 'class', name: simple(n), desc: '' }] };
    }
    const own = src.enclosing(w.start);
    const next = /^\s*(\S)/.exec(src.code.slice(w.end));
    const call = next && next[1] === '(';
    if (own) {
      const cls = ix.internal(this.rel, own);
      const rec = ix.classes.get(cls);
      if (rec && call && src.members(own, w.word, true).includes(w.start)) {
        const nm = w.word === own.name ? '<init>' : w.word;
        const m = rec.m.filter((x) => x[0] === nm).find((x) => src.find(cls, 'method', nm, x[1]) === w.start);
        if (m) return { exact: true, targets: [{ cls, kind: 'method', name: nm, desc: m[1] }] };
      }
      if (rec && src.members(own, w.word, false).includes(w.start)) {
        const f = rec.f.find((x) => x[0] === w.word);
        if (f) return { exact: true, targets: [{ cls, kind: 'field', name: w.word, desc: f[1] }] };
      }
    }
    const open = call ? src.code.indexOf('(', w.end) : -1;
    if (call) {
      const isNew = /(?:^|[^\w$])new\s+(?:[\w$]+\s*\.\s*)*$/.test(src.code.slice(Math.max(0, w.start - 200), w.start));
      if (isNew) {
        const t = this.typeAt(w);
        if (!t) return null;
        const ctor = ix.classes.get(t).m.filter((m) => m[0] === '<init>' && argTypes(m[1]).length === this.argc(open));
        return { exact: true, targets: ctor.length ? ctor.map((m) => ({ cls: t, kind: 'method', name: '<init>', desc: m[1] })) : [{ cls: t, kind: 'class', name: simple(t), desc: '' }] };
      }
      return this.memberTargets(w, 'method', this.argc(open));
    }
    const dot = this.dotBefore(w.start);
    if (dot >= 0 && src.code[dot + 1] === ':') return this.memberTargets(w, 'method', -1);
    if (dot < 0) {
      const l = this.local(w.word, w.end + 1);
      const isField = own && ix.member(ix.internal(this.rel, own), 'field', w.word).length;
      if (l !== undefined && !isField) return null; // yerel değişken
    }
    const t = this.typeAt(w);
    if (t) return { exact: true, targets: [{ cls: t, kind: 'class', name: simple(t), desc: '' }] };
    return this.memberTargets(w, 'field', -1);
  }

  typeAt(w) {
    const before = /((?:[\w$]+\s*\.\s*)*)$/.exec(this.src.code.slice(Math.max(0, w.start - 300), w.start));
    return this.type(((before ? before[1] : '') + w.word).replace(/\s/g, ''), w.start);
  }
}
const PRIM_NAMES = new Set(['int', 'long', 'boolean', 'byte', 'char', 'short', 'float', 'double']);

module.exports = { Index, Source, walk, searchText, maskCode, readableArgs, HIDDEN };
