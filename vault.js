/**
 * The unlocked vault. Answers the requests of the page (see preload.js), so
 * that the key and all file access stay in the main process.
 */

const { app, BrowserWindow, dialog, ipcMain } = require('electron');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const store = require('./store.js');
const joplin = require('./joplin.js');
const settings = require('./settings.js');

let key = null; // only ever kept in memory
let pendingImport = null; // { raw, loadImage } of the file being imported
let lockedAfter = 0; // minutes without use, if that is why it was locked
let lastFolder; // where the file dialogs start

function requireKey() {
  if (!key) throw new Error('The vault is locked');
  return key;
}

const requests = {
  /** The page was loaded, so the vault is locked from here on. */
  start() {
    const idle = lockedAfter;
    key = pendingImport = null;
    lockedAfter = 0;
    // with only backups left, the lock screen offers to open one
    return { exists: fs.existsSync(store.storePath()) || store.listBackups().length > 0, idle };
  },

  async create(win, password) {
    if (fs.existsSync(store.storePath())) throw new Error('There is already a vault');
    await store.createStore(password, { notes: [] });
    ({ key } = await store.unlock(password));
  },

  /** Returns the notes. */
  async unlock(win, password) {
    let opened;
    try {
      opened = await store.unlock(password);
    } catch (e) {
      if (e.message === 'Wrong password') throw e;
      console.error('Could not open the vault: ' + e.message);
      throw new Error('The notes file cannot be read. It is damaged or missing.');
    }
    let newKey = null;
    if (opened.outdated) {
      try {
        newKey = await store.changePassword(password, password, opened.data);
      } catch (e) {
        console.error('Could not update the encryption: ' + e.message); // tried again on the next unlock
      }
    }
    key = newKey || opened.key;
    // Early versions kept unencrypted images in here.
    store.encryptPlainImages(key, path.join(app.getPath('userData'), 'img'));
    return opened.data.notes || [];
  },

  /** Continue with the newest backup, for when the vault file is damaged. Returns its notes and time. */
  async unlockBackup(win, password) {
    const opened = await store.unlockBackup(password);
    key = opened.key;
    return { notes: opened.data.notes, time: opened.time };
  },

  lock: win => lock(win),

  async changePassword(win, oldPassword, newPassword, notes) {
    requireKey();
    key = await store.changePassword(oldPassword, newPassword, { notes });
  },

  // Settings and backups

  settings: () => settings.get(),

  changeSetting(win, name, value) {
    requireKey();
    settings.set(name, value);
  },

  backups: () => store.listBackups(),

  /** Returns the notes in a backup. The current ones are backed up first. */
  restoreBackup(win, name) {
    const { notes } = store.readBackup(requireKey(), name);
    store.backup(key);
    store.pruneBackups(key, notes);
    return notes;
  },

  // Images

  readImage(win, name) {
    const bytes = store.readImage(requireKey(), name);
    return bytes && { bytes, type: joplin.mimeForExt(path.extname(name).toLowerCase()) || 'image/png' };
  },

  /** Store an image and return its name. */
  addImage(win, bytes, mime) {
    const name = Date.now().toString(36) + '-' + crypto.randomBytes(3).toString('hex') + '.' + joplin.extForMime(mime);
    store.saveImage(requireKey(), name, Buffer.from(bytes));
    return name;
  },

  /** Let the user choose an image file and store it. Null if cancelled. */
  async pickImage(win) {
    const file = await openDialog(win, 'Insert image', [
      { name: 'Images', extensions: ['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'svg'] }
    ]);
    if (!file) return null;
    const mime = joplin.mimeForExt(path.extname(file).toLowerCase());
    if (!mime) throw new Error('Not a supported image file');
    return requests.addImage(win, fs.readFileSync(file), mime);
  },

  deleteImages(win, names) {
    store.deleteImages(requireKey(), names);
  },

  // Export and import

  /** Write the notes and the named images to a file. Returns the counts, or null if cancelled. */
  async exportNotes(win, notes, names) {
    requireKey();
    const name = 'cryptonotes-' + new Date().toISOString().slice(0, 10) + '.cryptonotes';
    const r = await dialog.showSaveDialog(win, {
      title: 'Export all notes to one encrypted file',
      defaultPath: lastFolder ? path.join(lastFolder, name) : name,
      filters: [{ name: 'CryptoNotes encrypted export', extensions: ['cryptonotes'] }],
      properties: ['showOverwriteConfirmation'] // Linux doesn't ask otherwise
    });
    if (r.canceled || !r.filePath) return null;
    requireKey(); // it can be locked while the dialog is open
    const images = new Map();
    let missing = 0;
    for (const image of names) {
      const buf = store.readImage(key, image);
      if (buf) images.set(image, store.encryptBytes(key, buf)); else missing++;
    }
    fs.writeFileSync(r.filePath, joplin.packVault(store.sealWithKey(key, { notes }), images));
    lastFolder = path.dirname(r.filePath);
    return { images: images.size, missing };
  },

  /**
   * Let the user choose a file to import. Returns { notes, attachments }, where
   * attachments counts the files in a Joplin export that are not images, or
   * { locked: true } if it needs its own password. Null if cancelled.
   */
  async openImport(win) {
    const file = await openDialog(win, 'Import', [
      { name: 'CryptoNotes or Joplin export', extensions: ['cryptonotes', 'jex', 'json'] },
      { name: 'All files', extensions: ['*'] }
    ]);
    if (!file) return null;
    const bytes = fs.readFileSync(file);

    if (/\.json$/i.test(file)) {
      const dir = path.dirname(file);
      pendingImport = {
        loadImage: name => {
          const src = [path.join(dir, 'img', name), path.join(dir, name)].find(f => fs.existsSync(f));
          return src ? fs.readFileSync(src) : null;
        }
      };
      return { notes: joplin.importNative(bytes.toString('utf8')), attachments: 0 };
    }
    if (joplin.isJex(bytes)) {
      const { notes, images, attachments } = joplin.parseJex(bytes);
      pendingImport = { loadImage: name => images.get(name) };
      return { notes, attachments };
    }
    const vault = joplin.unpackVault(bytes);
    if (!vault) throw new Error('This file is not a CryptoNotes or Joplin (.jex) export.');
    pendingImport = { raw: vault.raw, images: vault.images };
    const data = store.openRaw(vault.raw, key);
    return data ? openedImport(data, key) : { locked: true };
  },

  /** Open the chosen export with its password. */
  async unlockImport(win, password) {
    if (!pendingImport || !pendingImport.raw) throw new Error('Nothing to unlock');
    const opened = await store.unlockRaw(pendingImport.raw, password);
    return openedImport(opened.data, opened.key);
  },

  /** Copy the named images from the import into the vault. */
  importImages(win, names) {
    requireKey();
    const result = { saved: 0, missing: 0 };
    for (const name of names) {
      try {
        const buf = pendingImport.loadImage(name);
        if (!buf) throw new Error('Missing image');
        store.saveImage(key, name, buf);
        result.saved++;
      } catch (e) { result.missing++; }
    }
    pendingImport = null;
    return result;
  },

  // Messages

  async confirm(win, message, detail, button) {
    const r = await dialog.showMessageBox(win, { type: 'question', buttons: [button, 'Cancel'], cancelId: 1, message, detail });
    return r.response === 0;
  },

  async showError(win, message, detail) {
    await dialog.showMessageBox(win, { type: 'error', message, detail });
  }
};

async function openDialog(win, title, filters) {
  requireKey();
  const r = await dialog.showOpenDialog(win, { title, filters, defaultPath: lastFolder, properties: ['openFile'] });
  if (r.canceled || !r.filePaths.length) return null;
  requireKey(); // it can be locked while the dialog is open
  lastFolder = path.dirname(r.filePaths[0]);
  return r.filePaths[0];
}

function openedImport(data, importKey) {
  const { images } = pendingImport;
  pendingImport.loadImage = name => images.has(name) ? store.decryptBytes(importKey, images.get(name)) : null;
  return { notes: joplin.cleanNotes(data.notes), attachments: 0 };
}

for (const [name, answer] of Object.entries(requests)) {
  ipcMain.handle(name, async (e, ...args) => {
    try {
      return { value: await answer(BrowserWindow.fromWebContents(e.sender), ...args) };
    } catch (err) {
      return { error: err.message };
    }
  });
}

function save(notes) {
  requireKey();
  let backedUp = false;
  try {
    if (store.backupIsDue()) {
      store.backup(key);
      backedUp = true;
    }
  } catch (e) {
    console.error('Backup failed: ' + e.message); // must not stop the save
  }
  store.saveWithKey(key, { notes });
  if (backedUp) store.pruneBackups(key, notes);
}

ipcMain.on('save', (e, notes) => {
  try {
    save(notes);
    e.returnValue = null;
  } catch (err) {
    e.returnValue = err.message;
    // the page says so, which nobody would see while the window is in the tray
    const win = BrowserWindow.fromWebContents(e.sender);
    if (!win.isVisible()) win.show();
  }
});

/**
 * Lock by loading the page again. It saves first, and stays open if it can't.
 * idle: the minutes without use, if that is the reason.
 */
function lock(win, idle = 0) {
  if (!key) return;
  lockedAfter = idle;
  win.webContents.reload();
}

module.exports = { lock };
