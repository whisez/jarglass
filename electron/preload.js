'use strict';
const { contextBridge, ipcRenderer, webUtils } = require('electron');

const listeners = new Set();
const mediaListeners = new Set();
ipcRenderer.on('media:state', (_e, ev) => { for (const l of mediaListeners) l(ev); });
ipcRenderer.on('engine:event', (_e, jobId, ev) => {
  for (const l of listeners) l(jobId, ev);
});

contextBridge.exposeInMainWorld('jg', {
  pathForFile: (file) => webUtils.getPathForFile(file),
  expandPaths: (paths) => ipcRenderer.invoke('paths:expand', paths),
  pickJars: () => ipcRenderer.invoke('dialog:jars'),
  pickFolder: (title) => ipcRenderer.invoke('dialog:folder', title),

  analyze: (file) => ipcRenderer.invoke('engine:analyze', file),
  inventory: (file) => ipcRenderer.invoke('engine:inventory', file),
  bytecode: (file, className) => ipcRenderer.invoke('engine:bytecode', file, className),
  benchmark: () => ipcRenderer.invoke('engine:benchmark'),
  mapping: (version, sourceNs, targets) => ipcRenderer.invoke('engine:mapping', version, sourceNs, targets),
  scan: (file) => ipcRenderer.invoke('engine:scan', file),
  protect: (jobId, cfg) => ipcRenderer.invoke('engine:protect', jobId, cfg),
  versions: () => ipcRenderer.invoke('engine:versions'),
  decompile: (jobId, cfg) => ipcRenderer.invoke('engine:decompile', jobId, cfg),
  cancel: (jobId) => ipcRenderer.invoke('engine:cancel', jobId),
  info: () => ipcRenderer.invoke('engine:info'),
  onEvent: (fn) => { listeners.add(fn); return () => listeners.delete(fn); },

  getSettings: () => ipcRenderer.invoke('settings:get'),
  setSettings: (s) => ipcRenderer.invoke('settings:set', s),
  getHistory: () => ipcRenderer.invoke('history:get'),
  addHistory: (item) => ipcRenderer.invoke('history:add', item),
  removeHistory: (output) => ipcRenderer.invoke('history:remove', output),
  clearCache: () => ipcRenderer.invoke('cache:clear'),
  cacheSize: () => ipcRenderer.invoke('cache:size'),

  allow: (dir) => ipcRenderer.invoke('fs:allow', dir),
  walk: (dir) => ipcRenderer.invoke('fs:walk', dir),
  search: (root, opts) => ipcRenderer.invoke('code:search', root, opts),
  classesIn: (root, rel) => ipcRenderer.invoke('code:file', root, rel),
  resolve: (root, rel, offset) => ipcRenderer.invoke('code:resolve', root, rel, offset),
  memberAt: (root, rel, offset) => ipcRenderer.invoke('code:memberAt', root, rel, offset),
  locate: (root, target) => ipcRenderer.invoke('code:locate', root, target),
  rename: (root, op) => ipcRenderer.invoke('source:rename', root, op),
  renameUndo: (root) => ipcRenderer.invoke('source:renameUndo', root),
  modInfo: (root) => ipcRenderer.invoke('source:modInfo', root),
  usages: (root, target) => ipcRenderer.invoke('source:usages', root, target),
  sourceBytecode: (root, unit, classes) => ipcRenderer.invoke('source:bytecode', root, unit, classes),
  sourceEngine: (root, unit, cls, engine) => ipcRenderer.invoke('source:engine', root, unit, cls, engine),
  exportPath: (root, rel) => ipcRenderer.invoke('code:export', root, rel),
  diff: (a, b) => ipcRenderer.invoke('engine:diff', a, b),
  diffClass: (a, b, cls) => ipcRenderer.invoke('engine:diffClass', a, b, cls),
  read: (file) => ipcRenderer.invoke('fs:read', file),

  open: (p) => ipcRenderer.invoke('shell:open', p),
  report: (dir) => ipcRenderer.invoke('shell:report', dir),
  show: (p) => ipcRenderer.invoke('shell:show', p),
  vscode: (dir) => ipcRenderer.invoke('shell:vscode', dir),
  external: (url) => ipcRenderer.invoke('shell:external', url),

  onMedia: (fn) => { mediaListeners.add(fn); return () => mediaListeners.delete(fn); },
  mediaCmd: (cmd) => ipcRenderer.invoke('media:cmd', cmd),
  mediaLast: () => ipcRenderer.invoke('media:last'),
  lyrics: (q) => ipcRenderer.invoke('lyrics:get', q),
});
