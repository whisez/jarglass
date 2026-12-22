'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { createRunner, nextAttempt, failureOf, crashReason } = require('../electron/engine-runner');

const encode = (cfg) => Buffer.from(JSON.stringify(cfg)).toString('base64');
const decode = (args) => JSON.parse(Buffer.from(args[1], 'base64').toString('utf8'));
const say = (ev) => `console.log(${JSON.stringify(JSON.stringify(ev))});`;
const OOM = 'console.log("Terminating due to java.lang.OutOfMemoryError: Java heap space");process.exitCode=3;';

/** Motor yerine sırayla verilen küçük node betiklerini gerçekten başlatır. */
async function run(scripts, { args = ['decompile', encode({ input: 'a.jar' })], gb = 2, ...opts } = {}) {
  const calls = [];
  const events = [];
  const order = [];
  const runner = createRunner({
    java: { findJava: () => 'java', heapArg: (cmd, wanted) => `-Xmx${wanted || gb}g`, engineArgs: (a, heap) => [heap, ...a] },
    spawn: (bin, a) => { calls.push({ heap: a[0], args: a.slice(1) }); return spawn(process.execPath, ['-e', scripts[Math.min(calls.length, scripts.length) - 1]]); },
    onStart: () => order.push('start'),
    onEnd: () => order.push('end'),
    beforeRetry: () => order.push('temizle'),
    ...opts,
  });
  const code = await runner(args, (e) => events.push(e), 'is1');
  return { code, calls, events, order, errors: events.filter((e) => e.type === 'error'), warns: events.filter((e) => e.type === 'log' && e.level === 'warn') };
}

test('sorunsuz iş bir kez çalışır, busy olayı arayüze gitmez', async () => {
  const r = await run([say({ type: 'busy', classes: ['a/B'] }) + say({ type: 'done', output: 'Şğı' })]);
  assert.equal(r.code, 0);
  assert.equal(r.calls.length, 1);
  assert.deepEqual(r.events, [{ type: 'done', output: 'Şğı' }]);
  assert.deepEqual(r.order, ['start', 'end']);
});

test('bellek bitince bir kez, takılan sınıf atlanarak denenir', async () => {
  const r = await run([say({ type: 'busy', classes: ['a/Dev'] }) + OOM, say({ type: 'done' })]);
  assert.equal(r.code, 0);
  assert.equal(r.calls.length, 2);
  assert.deepEqual(r.order, ['start', 'end', 'temizle', 'start', 'end']);
  const second = decode(r.calls[1].args);
  assert.deepEqual(second.avoid, ['a/Dev']);
  assert.equal(second.threads, 2);
  assert.equal(second.input, 'a.jar');
  assert.match(r.warns[0].msg, /Bellek yetmedi \(2 GB\)/);
  assert.equal(r.errors.length, 0);
});

test('ikinci kez de bellek biterse durur ve nedenini söyler', async () => {
  const r = await run([OOM]);
  assert.equal(r.calls.length, 2);
  assert.equal(r.code, 3);
  assert.equal(r.errors.length, 1);
  assert.match(r.errors[0].msg, /Bellek yetmedi .*Java belleğini artır/);
});

test('JVM çökmesi bir kez denenir, sonra gerçek nedeni yazılır', async () => {
  const r = await run(['console.log("#  EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x1");process.exitCode=1;']);
  assert.equal(r.calls.length, 2);
  assert.equal(r.calls[1].heap, '-Xmx2g');
  assert.equal(r.errors[0].msg, 'Java çöktü: EXCEPTION_ACCESS_VIOLATION');
});

test('dışarıdan öldürülen motor bir kez yeniden başlar', async () => {
  const r = await run(['process.kill(process.pid,"SIGKILL");setTimeout(()=>{},9e3)', say({ type: 'done' })]);
  assert.equal(r.calls.length, 2);
  assert.equal(r.code, 0);
  assert.match(r.warns[0].msg, /Java çöktü .*baştan deneniyor/);
});

test('bellek ayrılamazsa daha azıyla denenir', async () => {
  const r = await run(['console.log("Error occurred during initialization of VM\\nCould not reserve enough space for 8388608KB object heap");process.exitCode=1;', say({ type: 'done' })], { gb: 8 });
  assert.deepEqual(r.calls.map((c) => c.heap), ['-Xmx8g', '-Xmx2g']);
});

test('motorun kendi bildirdiği hata ve iptal yeniden denenmez', async () => {
  const own = await run([say({ type: 'error', msg: 'Dosya bulunamadı' }) + 'process.exitCode=1;']);
  assert.equal(own.calls.length, 1);
  assert.deepEqual(own.errors.map((e) => e.msg), ['Dosya bulunamadı']);
  const cancelled = await run([OOM], { isCancelled: () => true });
  assert.equal(cancelled.calls.length, 1);
  assert.deepEqual(cancelled.events, []);
  assert.deepEqual(cancelled.order, ['start', 'end']);
});

test('Java yoksa anlaşılır hata, yeniden deneme yok', async () => {
  let n = 0;
  const r = await run([], { spawn: () => { n++; return spawn('olmayan-java-komutu'); } });
  assert.equal(n, 1);
  assert.match(r.errors[0].msg, /Java bulunamadı/);
});

test('satır parçalansa da olay bozulmaz', async () => {
  const r = await run(['process.stdout.write(\'{"type":"lo\');setTimeout(()=>process.stdout.write(\'g","msg":"a"}\\n{"type":"done"}\'),50)']);
  assert.deepEqual(r.events, [{ type: 'log', msg: 'a' }, { type: 'done' }]);
});

test('kullanıcının bellek seçimi komuta geçer', async () => {
  const r = await run([say({ type: 'done' })], { wantedGb: () => 6 });
  assert.equal(r.calls[0].heap, '-Xmx6g');
});

test('nextAttempt: bellek ikiye katlanır ama bilgisayarın verebileceğini geçmez', () => {
  const args = ['decompile', encode({ threads: 1, avoid: ['x/Y'] })];
  assert.equal(nextAttempt({ kind: 'heap', args, gb: 4, totalGb: 32, freeGb: 20 }).gb, 8);
  assert.equal(nextAttempt({ kind: 'heap', args, gb: 4, totalGb: 32, freeGb: 3 }).gb, 5);
  const n = nextAttempt({ kind: 'heap', args, gb: 8, totalGb: 8, freeGb: 1, busy: ['x/Y', 'x/Z'] });
  assert.equal(n.gb, 8);
  assert.deepEqual(decode(n.args), { threads: 1, avoid: ['x/Y', 'x/Z'] });
  assert.equal(nextAttempt({ kind: 'heap', args: ['analyze', 'a'], gb: 8, totalGb: 8, freeGb: 1 }), null);
  assert.equal(nextAttempt({ kind: 'reserve', args, gb: 1 }), null);
  assert.equal(nextAttempt({ kind: 'reserve', args, gb: 2 }).gb, 1);
  assert.equal(nextAttempt({ kind: 'ok', args, gb: 1 }), null);
  assert.equal(nextAttempt({ kind: 'reported', args, gb: 1 }), null);
});

test('çöküş nedeni okunur yazılır', () => {
  assert.equal(failureOf({ code: 3, text: '', reported: false }), 'heap');
  assert.equal(failureOf({ code: 3, text: '', reported: true }), 'reported');
  assert.equal(crashReason(-1073741571, null, ''), 'yığın taşması');
  assert.match(crashReason(1, null, ''), /dışarıdan kapatıldı/);
  assert.equal(crashReason(7, null, 'x'), 'çıkış kodu 7');
});
