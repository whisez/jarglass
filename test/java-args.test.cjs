'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const GB = 1024 ** 3;
const setup = (t, { total = 32, free = 16, files = {} } = {}) => {
  t.mock.method(os, 'totalmem', () => total * GB);
  t.mock.method(os, 'freemem', () => free * GB);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'jarglass-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const paths = { jar: path.join(dir, 'engine.jar'), bundledJava: path.join(dir, 'java.exe'), cdsArchive: path.join(dir, 'app.jsa') };
  for (const k of Object.keys(files)) fs.writeFileSync(paths[k], '');
  return { paths, java: require('../electron/java-args')(paths) };
};

test('uzun işin belleği: otomatik sınırlar ve kullanıcının seçimi', (t) => {
  assert.equal(setup(t).java.heapArg('decompile'), '-Xmx8g');
  assert.equal(setup(t).java.heapArg('decompile', 0), '-Xmx8g');
  assert.equal(setup(t).java.heapArg('decompile', 12), '-Xmx12g');
  assert.equal(setup(t).java.heapArg('decompile', 3), '-Xmx3g');
});

test('az bellekli bilgisayarda sınırlar aşılmaz', (t) => {
  assert.equal(setup(t, { total: 8, free: 1 }).java.heapArg('decompile'), '-Xmx3g');
  assert.equal(setup(t, { total: 8, free: 1 }).java.heapArg('decompile', 16), '-Xmx6g'); // seçim toplamın %80'iyle sınırlı
  assert.equal(setup(t, { total: 1, free: 0.2 }).java.heapArg('decompile', 2), '-Xmx1g');
  assert.equal(setup(t, { total: 2, free: 0.2 }).java.heapArg('decompile'), '-Xmx2g');
});

test('kısa komutlar kullanıcının seçiminden etkilenmez', (t) => {
  assert.equal(setup(t).java.heapArg('analyze', 16), '-Xmx3g');
  assert.equal(setup(t, { free: 0.5 }).java.heapArg('inventory', 16), '-Xmx2g');
});

test('komut satırı: bellek, ebeveyn süreç ve ASCII olmayan adlar', (t) => {
  const { java, paths } = setup(t);
  const a = java.engineArgs(['analyze', 'C:\\Şule Ğ\\örnek mod.jar'], '-Xmx5g', 'java');
  assert.equal(a[0], '-Xmx5g');
  assert.ok(a.includes(`-Djarglass.parent=${process.pid}`));
  assert.ok(a.includes('-XX:+ExitOnOutOfMemoryError'));
  assert.ok(a.includes('-XX:TieredStopAtLevel=1'));
  assert.deepEqual(a.slice(a.indexOf('-jar'), -1), ['-jar', paths.jar, 'analyze']);
  assert.match(a.at(-1), /^b64:[A-Za-z0-9+/=]+$/);
  assert.equal(Buffer.from(a.at(-1).slice(4), 'base64').toString('utf8'), 'C:\\Şule Ğ\\örnek mod.jar');
  assert.equal(java.engineArgs(['analyze', 'C:\\duz ad.jar'], '-Xmx5g', 'java').at(-1), 'C:\\duz ad.jar');
  assert.match(java.engineArgs(['analyze', 'b64:tuzak'], '-Xmx5g', 'java').at(-1), /^b64:YjY0/); // gerçek ad önekle karışmaz
  assert.ok(!java.engineArgs(['decompile', 'e30='], '-Xmx5g', 'java').includes('-XX:TieredStopAtLevel=1'));
});

test('sınıf arşivi yalnız paketle gelen Java ile kullanılır', (t) => {
  const { java, paths } = setup(t, { files: { bundledJava: 1, cdsArchive: 1 } });
  assert.equal(java.findJava(), paths.bundledJava);
  assert.ok(java.engineArgs(['decompile'], '-Xmx2g', paths.bundledJava).includes(`-XX:SharedArchiveFile=${paths.cdsArchive}`));
  assert.ok(!java.engineArgs(['decompile'], '-Xmx2g', 'java').some((x) => x.startsWith('-XX:SharedArchiveFile')));
});
