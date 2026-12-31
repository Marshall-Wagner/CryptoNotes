/**
 * The encrypted vault: notes.enc.json plus one file per image in img/, all in
 * ~/.cryptonotes and encrypted with AES-256-GCM. Older copies of the vault file
 * are kept in backups/.
 *
 * The key is derived from the master password with scrypt. The vault file also
 * holds a verifier, a known text encrypted with the key, to check the password.
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const os = require('os');
const zlib = require('zlib');

const SCRYPT = { N: 65536, r: 8, p: 2 }; // takes 64 MB of memory
const OLD_SCRYPT = { N: 32768, r: 8, p: 1 }; // what older versions use
const KEYLEN = 32; // AES-256
const VERIFIER = 'cryptonotes-verifier-v1';

function dataDir() {
  return path.join(os.homedir(), '.cryptonotes');
}

function storePath() {
  return path.join(dataDir(), 'notes.enc.json');
}

function deriveKey(password, salt, { N, r, p }) {
  const options = { N, r, p, maxmem: 128 * 1024 * 1024 };
  return new Promise((resolve, reject) => {
    crypto.scrypt(Buffer.from(password, 'utf8'), salt, KEYLEN, options, (err, key) => {
      if (err) reject(err); else resolve(key);
    });
  });
}

/** Encrypt a buffer; returns [ iv(12) | authTag(16) | ciphertext ]. */
function encryptBytes(key, buf) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  const data = Buffer.concat([cipher.update(buf), cipher.final()]);
  return Buffer.concat([iv, cipher.getAuthTag(), data]);
}

/** Reverse of encryptBytes. Throws if the key is wrong or the data was altered. */
function decryptBytes(key, raw) {
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, raw.subarray(0, 12), { authTagLength: 16 });
  decipher.setAuthTag(raw.subarray(12, 28));
  return Buffer.concat([decipher.update(raw.subarray(28)), decipher.final()]);
}

function encryptWithKey(key, plaintextObj) {
  return encryptBytes(key, Buffer.from(JSON.stringify(plaintextObj), 'utf8')).toString('base64');
}

function decryptWithKey(key, blobB64) {
  return decryptBytes(key, Buffer.from(blobB64, 'base64')).toString('utf8');
}

function makeVerifier(key) {
  return encryptWithKey(key, { __v: VERIFIER });
}

function checkVerifier(key, verifierBlob) {
  try {
    return JSON.parse(decryptWithKey(key, verifierBlob)).__v === VERIFIER;
  } catch (e) {
    return false;
  }
}

/** Create or overwrite the store. */
async function createStore(password, data) {
  fs.mkdirSync(dataDir(), { recursive: true, mode: 0o700 }); // on Linux, closed to other users
  const salt = crypto.randomBytes(16);
  const key = await deriveKey(password, salt, SCRYPT);
  replaceFile(storePath(), sealVault(key, salt, SCRYPT, data));
}

/**
 * Compress and encrypt data into vault JSON text (the format of both the vault file and
 * exports). scrypt has to be what the key was made with, or the password won't open it.
 */
function sealVault(key, salt, scrypt, data) {
  return JSON.stringify({
    version: 2, // 1: not compressed
    algo: 'aes-256-gcm',
    kdf: 'scrypt',
    scryptParams: scrypt,
    salt: Buffer.from(salt).toString('base64'),
    verifier: makeVerifier(key),
    blob: encryptBytes(key, zlib.gzipSync(JSON.stringify(data))).toString('base64')
  }, null, 2);
}

/** Write to a temp file and swap it in, so a crash can't leave half a file. Accepts text or a Buffer. */
function replaceFile(file, text) {
  const tmp = file + '.tmp';
  fs.writeFileSync(tmp, text, { encoding: 'utf8', flush: true });
  fs.renameSync(tmp, file);
}

/** Encrypt data with the key of the stored vault, for an export. */
function sealWithKey(key, data) {
  const raw = readRaw();
  if (!raw || !raw.salt) throw new Error('No vault to save into');
  return sealVault(key, Buffer.from(raw.salt, 'base64'), raw.scryptParams || OLD_SCRYPT, data);
}

/** Re-encrypt the store with the in-memory key (used for autosave). */
function saveWithKey(key, data) {
  replaceFile(storePath(), sealWithKey(key, data));
}

/** Read the raw file (for unlock screen). Returns null if no store exists. */
function readRaw() {
  return readJson(storePath());
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch (e) {
    return null;
  }
}

/** Decrypt parsed vault JSON with a key; returns null if the key doesn't fit. */
function openRaw(raw, key) {
  if (!checkVerifier(key, raw.verifier)) return null;
  const bytes = decryptBytes(key, Buffer.from(raw.blob, 'base64'));
  return JSON.parse((raw.version > 1 ? zlib.gunzipSync(bytes) : bytes).toString('utf8'));
}

/**
 * Decrypt parsed vault JSON (the vault or an export) with its password. Throws on bad password.
 * Returns { data, key, outdated }. outdated: it was made with older scrypt settings.
 */
async function unlockRaw(raw, password) {
  const scrypt = raw.scryptParams || OLD_SCRYPT;
  // so a tampered file can't make the lock screen slow
  if (scrypt.N > 2 * SCRYPT.N || scrypt.r > 2 * SCRYPT.r || scrypt.p > 2 * SCRYPT.p) {
    throw new Error('The vault file has unusual scrypt parameters');
  }
  const key = await deriveKey(password, Buffer.from(raw.salt, 'base64'), scrypt);
  const data = openRaw(raw, key);
  if (!data) throw new Error('Wrong password');
  const outdated = scrypt.N !== SCRYPT.N || scrypt.r !== SCRYPT.r || scrypt.p !== SCRYPT.p;
  return { data, key, outdated };
}

/** Unlock the stored vault, see unlockRaw(). */
async function unlock(password) {
  const raw = readRaw();
  if (!raw) throw new Error('No store found');
  const res = await unlockRaw(raw, password);
  finishImageRekey(res.key);
  return res;
}

// Images
// Each image is its own file, <dataDir>/img/<name>.enc, encrypted with the
// vault key. Note bodies refer to it as ![](img/<name>).

function imgDir() {
  return path.join(dataDir(), 'img');
}

function imgPath(name) {
  if (!/^[\w.\-]+$/.test(name)) throw new Error('Bad image name: ' + name);
  return path.join(imgDir(), name + '.enc');
}

function listImgDir(suffix) {
  try {
    return fs.readdirSync(imgDir()).filter(f => f.endsWith(suffix)).map(f => path.join(imgDir(), f));
  } catch (e) {
    return []; // no images yet
  }
}

function saveImage(key, name, buf) {
  fs.mkdirSync(imgDir(), { recursive: true });
  const file = imgPath(name);
  replaceFile(file, encryptBytes(key, buf));
}

/** Returns the decrypted image, or null if it is missing or unreadable. */
function readImage(key, name) {
  const file = imgPath(name);
  // the ".new" copy only exists if a password change was cut short
  for (const f of [file, file + '.new']) {
    try { return decryptBytes(key, fs.readFileSync(f)); } catch (e) { /* try the next one */ }
  }
  return null;
}

function deleteImage(name) {
  for (const f of [imgPath(name), imgPath(name) + '.new']) {
    try { fs.unlinkSync(f); } catch (e) { /* already gone */ }
  }
}

/** Encrypt images that older versions saved unencrypted, then delete the originals. */
function encryptPlainImages(key, plainDir) {
  let names = [];
  try { names = fs.readdirSync(plainDir); } catch (e) { return; }
  for (const name of names) {
    try {
      const src = path.join(plainDir, name);
      const buf = fs.readFileSync(src);
      saveImage(key, name, buf);
      const check = readImage(key, name);
      if (check && check.equals(buf)) fs.unlinkSync(src);
    } catch (e) {
      console.error('Could not encrypt old image ' + name + ': ' + e.message); // retried on next unlock
    }
  }
}

// Backups
// Copies of the vault file, named after the time they were made. They don't
// include the images, so an image is only deleted when no backup mentions it.

const BACKUPS_KEPT = 10;
const BACKUP_EVERY = 24 * 60 * 60 * 1000;

function backupPath(name) {
  if (!/^[\dTZ-]+$/.test(name)) throw new Error('Bad backup name: ' + name);
  return path.join(dataDir(), 'backups', name + '.enc.json');
}

/** All backups as { name, time }, newest first. */
function listBackups() {
  let files = [];
  try { files = fs.readdirSync(path.join(dataDir(), 'backups')); } catch (e) { /* none yet */ }
  return files
    .map(f => /^(\d{4}-\d\d-\d\dT)(\d\d)-(\d\d)-(\d\d)-(\d{3}Z)\.enc\.json$/.exec(f))
    .filter(Boolean)
    .map(m => ({ name: m[0].slice(0, -'.enc.json'.length), time: Date.parse(`${m[1]}${m[2]}:${m[3]}:${m[4]}.${m[5]}`) }))
    .sort((a, b) => b.time - a.time);
}

/** Copy the vault file, unless it holds no notes or can't be opened. */
function backup(key) {
  const raw = readRaw();
  const data = raw && openRaw(raw, key);
  if (!data || !data.notes.length) return;
  const file = backupPath(new Date().toISOString().replace(/[:.]/g, '-'));
  fs.mkdirSync(path.dirname(file), { recursive: true });
  replaceFile(file, JSON.stringify(raw, null, 2));
}

function backupIsDue() {
  // A backup counts only if it is recent and not dated in the future (a clock
  // that jumped ahead shouldn't suppress backups for a whole day).
  const now = Date.now();
  return !listBackups().some(b => b.time <= now && now - b.time < BACKUP_EVERY);
}

/** Returns the data in a backup. */
function readBackup(key, name) {
  const raw = readJson(backupPath(name));
  const data = raw && openRaw(raw, key);
  if (!data) throw new Error('This backup cannot be opened');
  return data;
}

/**
 * Names of the vault images (img/<name>) mentioned in JSON text, wherever the
 * text appears (note bodies, escaped note bodies in a backup). Not preceded by
 * a path, so https://example.com/img/x.png doesn't count.
 */
function mentionedImageNames(text) {
  const names = new Set();
  for (const m of text.matchAll(/(?:^|[^A-Za-z0-9_\/.+\-])(?:\.\/)?img\/([\w\-][\w.\-]*\.\w+)/g)) names.add(m[1]);
  return names;
}

/** Delete the oldest backups, and the images that were only still there for them. */
function pruneBackups(key, notes) {
  const old = listBackups().slice(BACKUPS_KEPT);
  const text = old.map(b => backupText(key, b)).join();
  for (const b of old) fs.unlinkSync(backupPath(b.name));
  const inUse = mentionedImageNames(JSON.stringify(notes));
  deleteImages(key, [...mentionedImageNames(text)].filter(name => !inUse.has(name)));
}

function backupText(key, { name }) {
  try { return JSON.stringify(readBackup(key, name)); } catch (e) { return ''; }
}

/** Delete images that no note mentions, except those a backup still needs. */
function deleteImages(key, names) {
  if (!names.length) return;
  const kept = mentionedImageNames(listBackups().map(b => backupText(key, b)).join());
  names.filter(name => !kept.has(name)).forEach(deleteImage);
}

/**
 * Replace a damaged vault file by the newest backup that the password opens. The
 * damaged file is kept. Returns { data, key, time }.
 */
async function unlockBackup(password) {
  for (const { name, time } of listBackups()) {
    const raw = readJson(backupPath(name));
    let opened;
    try { opened = await unlockRaw(raw, password); } catch (e) { continue; }
    if (fs.existsSync(storePath())) fs.renameSync(storePath(), storePath() + '.damaged');
    replaceFile(storePath(), JSON.stringify(raw, null, 2));
    finishImageRekey(opened.key);
    return { ...opened, time };
  }
  throw new Error('Wrong password');
}

// Change password

/**
 * Re-encrypt the store, all images and the backups with a new password; returns the new key.
 *
 * The re-encrypted images are first written next to the originals as ".new".
 * Replacing the vault file is the point of no return: before it, the old
 * password still opens everything; after it, finishImageRekey() swaps the
 * images in, now or on the next unlock.
 */
async function changePassword(oldPassword, newPassword, data) {
  const { key: oldKey } = await unlock(oldPassword);
  const salt = crypto.randomBytes(16);
  const newKey = await deriveKey(newPassword, salt, SCRYPT);

  // No awaits from here on, so nothing else can touch the vault in between.
  if (!checkVerifier(oldKey, readRaw().verifier)) throw new Error('The password was already changed');
  if (listImgDir('.enc.new').length) throw new Error('Some images are in use by another program, try again');
  const staged = [];
  try {
    for (const file of listImgDir('.enc')) {
      const raw = fs.readFileSync(file);
      let plain;
      try { plain = decryptBytes(oldKey, raw); } catch (e) { continue; } // damaged, was unreadable already
      staged.push(file + '.new');
      replaceFile(file + '.new', encryptBytes(newKey, plain));
    }
    replaceFile(storePath(), sealVault(newKey, salt, SCRYPT, data));
  } catch (e) {
    for (const f of staged) { try { fs.unlinkSync(f); } catch (e2) { /* removed on next unlock */ } }
    throw e;
  }
  finishImageRekey(newKey);
  for (const b of listBackups()) {
    try {
      replaceFile(backupPath(b.name), sealVault(newKey, salt, SCRYPT, readBackup(oldKey, b.name)));
    } catch (e) { /* damaged, or in use by another program */ }
  }
  return newKey;
}

/** Swap in ".new" images that match the vault key and drop leftovers that don't. Never throws. */
function finishImageRekey(key) {
  for (const file of listImgDir('.enc.new')) {
    try {
      const raw = fs.readFileSync(file);
      let current = true;
      try { decryptBytes(key, raw); } catch (e) { current = false; }
      if (current) fs.renameSync(file, file.slice(0, -'.new'.length));
      else fs.unlinkSync(file);
    } catch (e) { /* file is locked: readImage() still finds it, retried on next unlock */ }
  }
}

module.exports = {
  dataDir,
  storePath,
  replaceFile,
  mentionedImageNames,
  deriveKey,
  encryptBytes,
  decryptBytes,
  encryptWithKey,
  decryptWithKey,
  makeVerifier,
  checkVerifier,
  createStore,
  sealVault,
  sealWithKey,
  saveWithKey,
  readRaw,
  openRaw,
  unlockRaw,
  unlock,
  saveImage,
  readImage,
  deleteImage,
  deleteImages,
  encryptPlainImages,
  listBackups,
  backup,
  backupIsDue,
  readBackup,
  pruneBackups,
  unlockBackup,
  changePassword
};
