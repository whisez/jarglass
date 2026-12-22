'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const { PASS_IDS, cleanPasses } = require('../electron/deobf-passes.js');

const read = (...p) => fs.readFileSync(path.join(__dirname, '..', ...p), 'utf8');
const ids = (list) => list.map((x) => x.id);

test('adımlar motorda, ayarlarda ve arayüzde aynı', () => {
  const engine = [...read('engine', 'src', 'com', 'jarglass', 'engine', 'DeobfPasses.java').matchAll(/^\s+add\("(\w+)",/gm)].map((m) => m[1]);
  assert.deepStrictEqual(PASS_IDS, engine);
  const ui = read('renderer', 'app.js').match(/const DEOBF_PASSES = \{([\s\S]*?)\n\};/)[1];
  assert.deepStrictEqual([...ui.matchAll(/^ {2}(\w+): \[/gm)].map((m) => m[1]), engine);
});

test('kayıtlı sıra ve kapalı adımlar korunur', () => {
  const saved = [...PASS_IDS].reverse().map((id) => ({ id, on: id !== 'fold' }));
  assert.deepStrictEqual(cleanPasses(saved), saved);
});

test('bozuk ayar varsayılana döner', () => {
  const all = PASS_IDS.map((id) => ({ id, on: true }));
  for (const bad of [undefined, null, 'x', {}, [null, 3, { id: 'yok' }, { id: 'toString' }]]) assert.deepStrictEqual(cleanPasses(bad), all);
});

test('yinelenen atılır, yeni eklenen adım kendi yerine açık girer', () => {
  const old = PASS_IDS.filter((id) => id !== 'flatten' && id !== 'vm').map((id) => ({ id, on: false }));
  const now = cleanPasses([...old, { id: 'zkm', on: true }]);
  assert.deepStrictEqual(ids(now), PASS_IDS);
  assert.deepStrictEqual(now.filter((p) => p.on).map((p) => p.id), ['vm', 'flatten']);
});
