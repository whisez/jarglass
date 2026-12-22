'use strict';
// code-index.js'i ayrı iş parçacığında çalıştırır: 10 binlerce dosyada bile pencere donmaz, ağır ifade durdurulabilir.
const { parentPort } = require('node:worker_threads');
const { Index, walk, searchText } = require('./code-index.js');

let index = null;
const at = (root) => (index && index.root === root ? index : (index = new Index(root)));

const OPS = {
  walk: ({ root }) => walk(root),
  search: ({ root, opts }) => (opts.kind === 'text' || opts.kind === 'string' ? searchText(root, opts) : at(root).search(opts)),
  file: ({ root, rel }) => at(root).file(rel),
  locate: ({ root, target }) => at(root).locate(target),
  resolve: ({ root, rel, offset }) => at(root).resolve(rel, offset),
  memberAt: ({ root, rel, offset }) => at(root).memberAt(rel, offset),
  usageLines: ({ root, usages, kind, name, cls }) => at(root).usageLines(usages, kind, name, cls),
  forget: () => { index = null; return true; },
};

parentPort.on('message', ({ id, op, args }) => {
  try { parentPort.postMessage({ id, value: OPS[op](args) }); } catch (e) { parentPort.postMessage({ id, error: e.message }); }
});
