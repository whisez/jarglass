// Motoru çalıştırır, satır satır olaylarını iletir ve Java yarıda kalırsa ne olduğunu söyleyip bir kez yeniden dener.
'use strict';
const nodeSpawn = require('node:child_process').spawn;
const os = require('node:os');

const GB = 1024 ** 3;
const heapGb = (arg) => Number(/^-Xmx(\d+)g$/.exec(arg)?.[1]) || 0;

/** Java neden kapandı: ok | reported (motor kendi hatasını bildirdi) | heap | reserve | crash */
function failureOf({ code, text, reported }) {
  if (code === 0) return 'ok';
  if (reported) return 'reported';
  if (code === 3 || /Terminating due to java\.lang\.OutOfMemoryError/.test(text)) return 'heap';
  if (/could not reserve enough space|insufficient memory for the Java Runtime|paging file is too small|failed to allocate|Cannot create worker GC thread/i.test(text)) return 'reserve';
  return 'crash';
}

const CODES = { 0xC0000005: 'bellek erişim hatası', 0xC00000FD: 'yığın taşması', 0xC0000409: 'yığın bozulması', 0xC0000142: 'Windows bir DLL\'i yükleyemedi', 0xC000013A: 'dışarıdan kapatıldı' };
function crashReason(code, signal, text) {
  const jvm = /\b(EXCEPTION_[A-Z_]+|SIG(?:SEGV|BUS|ILL|FPE|ABRT))\b/.exec(text)?.[1] || /# {2}(Internal Error[^\r\n]*)/.exec(text)?.[1];
  if (jvm) return jvm;
  if (signal) return `${signal} ile kapatıldı`;
  if (CODES[code >>> 0]) return CODES[code >>> 0];
  const line = /^Error: .+$/m.exec(text)?.[0];
  if (line) return line.trim();
  return code === 1 && !text.trim() ? 'dışarıdan kapatıldı (Görev Yöneticisi ya da virüsten koruma olabilir)' : `çıkış kodu ${code}`;
}

/** Son hata iletisi. */
function explain(kind, { code, signal, text, gb }) {
  if (kind === 'heap') return `Bellek yetmedi (${gb} GB). Ayarlar'dan Java belleğini artır, diğer programları kapat ya da "İç içe JAR'lar"ı kapat.`;
  if (kind === 'reserve') return `Bilgisayarda Java için ${gb} GB boş bellek yok. Diğer programları kapat ya da Ayarlar'dan Java belleğini azalt.`;
  return `Java çöktü: ${crashReason(code, signal, text)}`;
}

/**
 * Yarıda kalan iş nasıl yeniden denenir; denenmeyecekse null.
 * busy: Java kapandığı sırada Vineflower'ın uzun süredir uğraştığı sınıflar, yeni denemede başka decompiler'a bırakılır.
 */
function nextAttempt({ kind, args, gb, busy = [], reason = '', totalGb = os.totalmem() / GB, freeGb = os.freemem() / GB }) {
  if (kind === 'ok' || kind === 'reported') return null;
  const lean = () => {
    if (args[0] !== 'decompile') return args;
    const cfg = JSON.parse(Buffer.from(args[1], 'base64').toString('utf8'));
    const next = { ...cfg, avoid: [...new Set([...(cfg.avoid || []), ...busy])] };
    if (kind !== 'crash') next.threads = Math.min(cfg.threads || 2, 2);
    return ['decompile', Buffer.from(JSON.stringify(next), 'utf8').toString('base64')];
  };
  const left = busy.length ? `; uğraştığı ${busy.length} sınıf başka decompiler'a bırakılıyor` : '';
  if (kind === 'crash') return { args: lean(), gb, msg: `Java çöktü (${reason}), iş bir kez baştan deneniyor${left}` };
  if (kind === 'reserve') {
    const less = gb > 2 ? 2 : gb - 1;
    return less > 0 ? { args: lean(), gb: less, msg: `Bilgisayarda ${gb} GB boş bellek yok, iş ${less} GB ile baştan deneniyor` } : null;
  }
  const room = Math.floor(Math.min(totalGb * 0.7, freeGb + 2));
  const more = Math.max(gb, Math.min(room, gb * 2));
  if (more === gb && args[0] !== 'decompile') return null; // aynı koşulda aynı sonuç
  return { args: lean(), gb: more, msg: `Bellek yetmedi (${gb} GB); iş ${more} GB bellek ve daha az eşzamanlı işle baştan deneniyor${left}` };
}

/**
 * @param java java-args.js'in döndürdüğü işlevler
 * @param wantedGb kullanıcının ayarı (GB), 0 = otomatik
 * @param isCancelled iş iptal edildiyse yeniden denenmez
 * @param beforeRetry yarım kalan çıktıyı siler
 */
function createRunner({ java, wantedGb = () => 0, isCancelled = () => false, beforeRetry = () => {}, onStart = () => {}, onEnd = () => {}, spawn = nodeSpawn }) {
  /** Motoru çalıştırır, her JSON satırını onEvent'e verir. Çıkış koduyla biter. */
  return function runEngine(args, onEvent, jobId, retry = null) {
    const heap = retry ? `-Xmx${retry.gb}g` : java.heapArg(args[0], wantedGb());
    const gb = heapGb(heap);
    return new Promise((resolve) => {
      let child;
      try {
        const bin = java.findJava();
        child = spawn(bin, java.engineArgs(args, heap, bin), { windowsHide: true, cwd: os.tmpdir() });
      } catch (e) {
        onEvent({ type: 'error', msg: 'Java başlatılamadı: ' + e.message });
        resolve(1);
        return;
      }
      if (jobId) onStart(jobId, child);
      let buf = '';
      let text = ''; // JSON olmayan her şey: JVM kendi son sözlerini stdout'a da yazar
      let reported = false;
      let busy = [];
      const keep = (s) => { text = (text + s).slice(-6000); };
      const line = (l) => {
        if (!l) return;
        let ev;
        try { ev = JSON.parse(l); } catch { keep(l + '\n'); return; }
        if (ev.type === 'busy') { busy = Array.isArray(ev.classes) ? ev.classes : []; return; }
        if (ev.type === 'error') reported = true;
        onEvent(ev);
      };
      child.stdout.setEncoding('utf8');
      child.stdout.on('data', (chunk) => {
        buf += chunk;
        if (!chunk.includes('\n')) return; // tek satırlık dev JSON her parçada baştan taranmasın
        const lines = buf.split('\n');
        buf = lines.pop();
        for (const l of lines) line(l.trim());
      });
      child.stderr.setEncoding('utf8');
      child.stderr.on('data', keep);
      child.on('error', (e) => {
        reported = true;
        onEvent({ type: 'error', msg: e.code === 'ENOENT' ? 'Java bulunamadı. Lütfen Java 17+ kurun.' : e.message });
      });
      child.on('close', (code, signal) => {
        line(buf.trim());
        if (jobId) onEnd(jobId);
        if (isCancelled(jobId)) { resolve(code ?? 1); return; }
        const kind = failureOf({ code, text, reported });
        const info = { code, signal, text, gb };
        const next = retry ? null : nextAttempt({ kind, args, gb, busy, reason: kind === 'crash' ? crashReason(code, signal, text) : '' });
        if (next) {
          beforeRetry(jobId);
          onEvent({ type: 'log', level: 'warn', msg: next.msg });
          resolve(runEngine(next.args, onEvent, jobId, next));
          return;
        }
        if (kind !== 'ok') {
          if (kind !== 'reported') onEvent({ type: 'error', msg: explain(kind, info) });
          onEvent({ type: 'exit', code, stderr: text });
        }
        resolve(code ?? 1);
      });
    });
  };
}

module.exports = { createRunner, nextAttempt, failureOf, crashReason, explain };
