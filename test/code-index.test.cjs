'use strict';
// node --test test/
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { Index, searchText, maskCode, walk } = require('../electron/code-index.js');

const A = `package p;

import q.Other;

public class A extends Base {
    private Other other = new Other(1);
    int count;
    // helper(1) yorumda
    A(int x) {
        this.count = x;
    }

    void run(int a) {
        helper(a);
        other.go("helper(x)").done();
        Other local = other;
        local.go("a");
        local.value = 3;
        base();
        unknown().go("b");
        Runnable r = this::stop;
    }

    void helper(int a) {}

    void helper(String s, int b) {}

    void stop() { new A(2).helper("a", 1); new In().x(); }

    static class In {
        void x() { Other.make(); }
    }
}
`;
const OTHER = `package q;

public class Other {
    public int value;
    public Other(int n) {}
    public Other go(String s) { return this; }
    public void done() {}
    public static Other make() { return new Other(5); }
}
`;
const BASE = 'package p;\n\nclass Base {\n    void base() {}\n}\n';
const SYMS = [
  { n: 'p/A', a: 1, s: 'p/Base', u: 0, p: 'src/p/A.java', m: [['<init>', '(I)V', 0], ['run', '(I)V', 0], ['helper', '(I)V', 0], ['helper', '(Ljava/lang/String;I)V', 0], ['stop', '()V', 0]], f: [['other', 'Lq/Other;', 2], ['count', 'I', 0]] },
  { n: 'p/A$In', a: 8, u: 0, p: 'src/p/A.java', m: [['<init>', '()V', 0], ['x', '()V', 0]], f: [] },
  { n: 'q/Other', a: 1, u: 0, p: 'src/q/Other.java', m: [['<init>', '(I)V', 1], ['go', '(Ljava/lang/String;)Lq/Other;', 1], ['done', '()V', 1], ['make', '()Lq/Other;', 9]], f: [['value', 'I', 1]] },
  { n: 'p/Base', a: 0, u: 0, p: 'src/p/Base.java', m: [['base', '()V', 0]], f: [] },
];

const root = fs.mkdtempSync(path.join(os.tmpdir(), 'jg-index-'));
const put = (rel, text) => { const f = path.join(root, rel); fs.mkdirSync(path.dirname(f), { recursive: true }); fs.writeFileSync(f, text); };
put('src/p/A.java', A.replace(/\n/g, '\r\n'));
put('src/q/Other.java', OTHER);
put('src/p/Base.java', BASE);
put('.jarglass', '{}');
put('.jarglass.d/symbols.jsonl', SYMS.map((s) => JSON.stringify(s)).join('\n') + '\n');
test.after(() => fs.rmSync(root, { recursive: true, force: true }));
const ix = new Index(root);
const go = (needle, shift = 0) => ix.resolve('src/p/A.java', A.indexOf(needle) + shift);
const where = (r) => `${path.basename(r.targets[0].file)}:${r.targets[0].line}`;
const lineIn = (src, needle) => src.slice(0, src.indexOf(needle)).split('\n').length;

test('gizli klasör gezgine sızmaz', () => assert.deepEqual(walk(root).sort(), ['src/p/A.java', 'src/p/Base.java', 'src/q/Other.java']));

test('maskeleme uzunluğu ve satırları korur', () => {
  const m = maskCode(A);
  assert.equal(m.length, A.length);
  assert.equal(m.split('\n').length, A.split('\n').length);
  assert.ok(!m.includes('yorumda') && !m.includes('helper(x)'));
});

test('aşırı yükleme parametreye göre seçilir', () => {
  assert.equal(where(go('helper(a)')), 'A.java:' + lineIn(A, 'void helper(int'));
  assert.equal(where(go('helper("a", 1)')), 'A.java:' + lineIn(A, 'void helper(String'));
});

test('alan, zincir ve yerel değişken üzerinden metot', () => {
  const g = 'Other.java:' + lineIn(OTHER, 'public Other go');
  assert.equal(where(go('go("helper')), g);
  assert.equal(where(go('done()')), 'Other.java:' + lineIn(OTHER, 'public void done'));
  assert.equal(where(go('go("a")')), g);
  assert.equal(where(go('value = 3')), 'Other.java:' + lineIn(OTHER, 'public int value'));
});

test('üst sınıf, kurucu, sınıf, iç sınıf, statik ve metot referansı', () => {
  assert.equal(where(go('base();')), 'Base.java:4');
  assert.equal(where(go('Other(1)')), 'Other.java:' + lineIn(OTHER, 'public Other(int'));
  assert.equal(where(go('Other other')), 'Other.java:3');
  assert.equal(where(go('x();')), 'A.java:' + lineIn(A, 'void x()'));
  assert.equal(where(go('make()')), 'Other.java:' + lineIn(OTHER, 'public static Other make'));
  assert.equal(where(go('stop;')), 'A.java:' + lineIn(A, 'void stop'));
});

test('alıcının tipi bilinmiyorsa kesin denmez, adaylar listelenir', () => {
  const r = go('go("b")');
  assert.equal(r.exact, false);
  assert.equal(r.targets.length, 1);
});

test('yerel değişken ve JDK adı uydurma hedef üretmez', () => {
  assert.deepEqual(go('Runnable').targets, []);
  assert.deepEqual(go('a);').targets, []);
});

test('kullanım satırları bildirimi saymaz', () => {
  const u = ix.usageLines([{ cls: 'p/A', method: 'run', desc: '(I)V' }], 'method', 'go', 'q/Other');
  assert.deepEqual(u.map((x) => x.line), [lineIn(A, 'other.go('), lineIn(A, 'local.go('), lineIn(A, 'unknown().go')]);
  assert.equal(u[0].in, 'A.run');
});

test('imleçteki üye', () => {
  assert.deepEqual(ix.memberAt('src/p/A.java', A.indexOf('local.value')), { cls: 'p/A', name: 'run', desc: '(I)V' });
  assert.equal(ix.memberAt('src/p/A.java', A.indexOf('Other.make')).cls, 'p/A$In');
});

test('arama türleri', () => {
  const s = (kind, query, o = {}) => (['text', 'string'].includes(kind) ? searchText(root, { kind, query, ...o }) : ix.search({ kind, query, ...o })).results;
  assert.equal(s('class', 'oth')[0].cls, 'q/Other');
  assert.equal(s('method', '^go$', { regex: true }).length, 1);
  assert.equal(s('field', 'VALUE').length, 1);
  assert.equal(s('field', 'VALUE', { matchCase: true }).length, 0);
  assert.deepEqual(s('string', 'helper').map((r) => r.line), [lineIn(A, 'other.go(')]);
  const t = s('text', 'yorumda')[0];
  assert.equal(t.text.slice(t.at, t.at + t.len), 'yorumda');
  assert.throws(() => s('text', '(', { regex: true }), /Düzenli ifade geçersiz/);
});
