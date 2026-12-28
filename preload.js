/**
 * What the page can ask the main process for, as window.vault. The page is
 * sandboxed and has no other access to files, Node or the key. See vault.js.
 */

const { contextBridge, ipcRenderer } = require('electron');

const REQUESTS = [
  'start', 'create', 'unlock', 'unlockBackup', 'lock', 'changePassword',
  'settings', 'changeSetting', 'backups', 'restoreBackup',
  'readImage', 'addImage', 'pickImage', 'deleteImages',
  'exportNotes', 'openImport', 'unlockImport', 'importImages',
  'confirm', 'showError'
];

const api = {
  /** Returns what went wrong, if anything. Waits for the result, so it also works while the page closes. */
  save: notes => ipcRenderer.sendSync('save', notes),
  /** Whether images may be loaded from the web. */
  allowWebImages: allow => ipcRenderer.sendSync('allowWebImages', allow),
  pasteImage: () => ipcRenderer.send('pasteImage'),
  onMenu: callback => ipcRenderer.on('menu', (_e, item) => callback(item))
};

for (const name of REQUESTS) {
  api[name] = async (...args) => {
    const { value, error } = await ipcRenderer.invoke(name, ...args);
    if (error) throw new Error(error);
    return value;
  };
}

contextBridge.exposeInMainWorld('vault', api);
