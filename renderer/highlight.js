'use strict';
/* Small, fast tokenizer-based highlighter for Java / Kotlin / JSON / config files.
   Returns an array of HTML strings, one per source line. */
(function () {
  const KW = new Set(('abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally float for goto if implements import instanceof int interface long native new package private protected public return short static strictfp super switch synchronized this throw throws transient try void volatile while var record sealed permits yield true false null ' +
    'fun val when object companion data inline override open internal lateinit is in out suspend typealias').split(' '));

  const esc = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

  const RULES_CODE = [
    ['c', /\/\*[\s\S]*?(?:\*\/|$)/y],
    ['c', /\/\/[^\n]*/y],
    ['st', /"""[\s\S]*?(?:"""|$)/y],
    ['st', /"(?:\\.|[^"\\\n])*"?/y],
    ['st', /'(?:\\.|[^'\\\n])*'?/y],
    ['a', /@(?!interface\b)[A-Za-z_$][\w$.]*/y],
    ['n', /(?:0[xX][\da-fA-F_]+[lL]?|0[bB][01_]+[lL]?|\d[\d_]*(?:\.\d[\d_]*)?(?:[eE][+-]?\d+)?[fFdDlL]?)(?![\w$])/y],
    ['id', /[A-Za-z_$][\w$]*/y],
    ['', /\s+/y],
    ['', /[^\w$@"'\/\s]+/y],
    ['', /[\s\S]/y],
  ];
  const RULES_JSON = [
    ['key', /"(?:\\.|[^"\\\n])*"(?=\s*:)/y],
    ['st', /"(?:\\.|[^"\\\n])*"?/y],
    ['n', /-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/y],
    ['k', /\b(?:true|false|null)\b/y],
    ['c', /\/\/[^\n]*/y],
    ['', /\s+/y],
    ['', /[^"\d\-tfn\/\s]+/y],
    ['', /[\s\S]/y],
  ];
  const RULES_CONF = [
    ['c', /^[ \t]*[#;!][^\n]*/my],
    ['c', /\/\/[^\n]*/y],
    ['key', /^[ \t]*[\w.\-\[\]"]+(?=\s*[=:])/my],
    ['st', /"(?:\\.|[^"\\\n])*"?/y],
    ['st', /'(?:\\.|[^'\\\n])*'?/y],
    ['n', /\b\d+(?:\.\d+)?\b/y],
    ['k', /\b(?:true|false|null)\b/y],
    ['', /\s+/y],
    ['', /[\s\S]/y],
  ];

  function tokenize(text, rules, code) {
    const out = [];
    let i = 0;
    const len = text.length;
    while (i < len) {
      let matched = false;
      for (const [cls, re] of rules) {
        re.lastIndex = i;
        const m = re.exec(text);
        if (!m || m[0].length === 0) continue;
        let c = cls;
        const s = m[0];
        if (c === 'id') {
          if (KW.has(s)) c = 'k';
          else {
            let j = i + s.length;
            while (j < len && (text[j] === ' ' || text[j] === '\t')) j++;
            if (text[j] === '(') c = 'f';
            else if (/^[A-Z]/.test(s)) c = 't';
            else c = '';
          }
        } else if (c === 'c' && code) {
          if (s.includes('JarGlass:')) c = 'jg';
          else if (s.includes("Couldn't be decompiled") || s.includes('failed to decompile') || s.includes('could not be decompiled')) c = 'fail';
        }
        out.push([c, s]);
        i += s.length;
        matched = true;
        break;
      }
      if (!matched) { out.push(['', text[i]]); i++; }
    }
    return out;
  }

  function toLines(tokens) {
    const lines = [];
    let cur = '';
    for (const [cls, text] of tokens) {
      const parts = text.split('\n');
      for (let p = 0; p < parts.length; p++) {
        if (p > 0) { lines.push(cur); cur = ''; }
        const piece = parts[p];
        if (!piece) continue;
        cur += cls ? `<span class="${cls}">${esc(piece)}</span>` : esc(piece);
      }
    }
    lines.push(cur);
    return lines;
  }

  function langOf(name) {
    const n = name.toLowerCase();
    if (/\.(java|kt|kts|groovy|gradle|scala)$/.test(n)) return 'code';
    if (/\.(json|mcmeta|json5)$/.test(n)) return 'json';
    if (/\.(toml|cfg|properties|ini|yml|yaml|accesswidener|aw|mf|conf|txt|md|lang)$/.test(n)) return 'conf';
    return 'plain';
  }

  function render(text, name) {
    text = text.replace(/\r\n?/g, '\n');
    const lang = langOf(name);
    if (lang === 'plain' || text.length > 4_000_000) return text.split('\n').map(esc);
    const rules = lang === 'code' ? RULES_CODE : lang === 'json' ? RULES_JSON : RULES_CONF;
    return toLines(tokenize(text, rules, lang === 'code'));
  }

  window.Highlight = { render, langOf };
})();
