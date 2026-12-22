'use strict';
// Deobfuscation adımları, motordaki varsayılan sırayla (engine: DeobfPasses). Ayarlara bu adlarla yazılır.
const PASS_IDS = ['vm', 'calls', 'reflect', 'zkm', 'flow', 'strings', 'fold', 'flatten', 'bridges', 'leftovers'];

/** Kayıtlı sırayı korur; tanınmayan ve yinelenen adımı atar, sonradan eklenen adımı varsayılan yerine açık olarak koyar. */
function cleanPasses(raw) {
  const out = [];
  for (const p of Array.isArray(raw) ? raw : []) {
    if (PASS_IDS.includes(p?.id) && !out.some((x) => x.id === p.id)) out.push({ id: p.id, on: p.on !== false });
  }
  PASS_IDS.forEach((id, i) => {
    if (out.some((x) => x.id === id)) return;
    const before = i ? out.findIndex((x) => x.id === PASS_IDS[i - 1]) : -1;
    out.splice(before + 1, 0, { id, on: true });
  });
  return out;
}

module.exports = { PASS_IDS, cleanPasses };
