// The user interface. Files, the key and native dialogs are only reached through
// window.vault, see preload.js.

// Loaded by script tags in index.html.
const { marked, DOMPurify } = window;

const MIN_PASSWORD = 12;

// State
let notes = [];
let activeId = null;
let searchQuery = '';
let activeTag = null;
let activeFolder = null; // null: all notes, '': notes without a folder, or TRASH
let unsaved = false;
let saveTimer = null;

const $ = id => document.getElementById(id);

// Persistence
function save() {
  unsaved = true;
  clearTimeout(saveTimer);
  saveTimer = setTimeout(flushSave, 400);
}

/** Write pending changes right now. Returns false if that failed. */
function flushSave() {
  clearTimeout(saveTimer);
  if (!unsaved) return true;
  const problem = vault.save(notes);
  if (problem) {
    toast('Save failed: ' + problem);
    saveTimer = setTimeout(flushSave, 5000);
    return false;
  }
  unsaved = false;
  return true;
}

// Don't lose the last edit when the window is closed, reloaded or locked.
window.addEventListener('beforeunload', e => { if (!flushSave()) e.preventDefault(); });

// Password fields
const passwordFields = [...document.querySelectorAll('input[type="password"]')];
const showPasswordBoxes = [...document.querySelectorAll('.show-password input')];

function showPasswords(shown) {
  for (const input of passwordFields) input.type = shown ? 'text' : 'password';
  for (const box of showPasswordBoxes) box.checked = shown;
}

/** Empty all password fields and hide what gets typed next. */
function clearPasswords() {
  for (const input of passwordFields) input.value = '';
  showPasswords(false);
}

// Lock screen
async function initLockScreen() {
  const tryUnlock = async () => {
    const pw = $('master-password').value;
    if (!pw) return;
    $('lock-error').textContent = '';
    try {
      notes = await vault.unlock(pw);
      enterApp();
    } catch (e) {
      const wrong = e.message === 'Wrong password';
      $('lock-error').textContent = wrong ? 'Incorrect password' : e.message;
      const [last] = await vault.backups();
      if (wrong || !last) return;
      $('backup-btn').textContent = 'Open the backup from ' + formatTime(last.time);
      $('backup-btn').style.display = '';
    }
  };

  const tryBackup = async () => {
    try {
      const opened = await vault.unlockBackup($('master-password').value);
      notes = opened.notes;
      enterApp();
      toast('Opened the backup from ' + formatTime(opened.time));
    } catch (e) {
      $('lock-error').textContent = e.message === 'Wrong password' ? 'Incorrect password' : e.message;
    }
  };

  const tryCreate = async () => {
    const pw = $('master-password').value;
    const problem = checkNewPassword(pw, $('master-password2').value);
    $('lock-error').textContent = problem;
    if (problem) return;
    try {
      await vault.create(pw);
      enterApp();
    } catch (e) {
      $('lock-error').textContent = e.message;
    }
  };

  let submit = tryUnlock;
  $('unlock-btn').addEventListener('click', tryUnlock);
  $('create-btn').addEventListener('click', tryCreate);
  $('backup-btn').addEventListener('click', tryBackup);
  $('master-password').addEventListener('keydown', e => { if (e.key === 'Enter') submit(); });
  $('master-password2').addEventListener('keydown', e => { if (e.key === 'Enter') submit(); });
  $('master-password').focus();

  const { exists, idle } = await vault.start();
  if (idle) $('lock-subtitle').textContent = 'Locked after ' + (idle === 60 ? '1 hour' : count(idle, 'minute')) + ' of inactivity';
  if (exists) return;
  submit = tryCreate;
  $('lock-subtitle').textContent = 'Create a master password to start your encrypted vault. ' +
    'Use at least ' + MIN_PASSWORD + ' characters, for example four random words.';
  $('master-password2').style.display = '';
  $('unlock-btn').style.display = 'none';
  $('create-btn').style.display = '';
}

/** Returns what is wrong with a new password, if anything. */
function checkNewPassword(pw, repeated) {
  if (pw.length < MIN_PASSWORD) return 'Use at least ' + MIN_PASSWORD + ' characters';
  return pw === repeated ? '' : 'Passwords do not match';
}

function enterApp() {
  clearPasswords();
  $('lock-screen').style.display = 'none';
  $('app').style.display = 'flex';
  renderSidebar();
  // after unlocking again, go back to the note that was open
  const open = sessionStorage.getItem('note');
  if (notes.some(n => n.id === open && !n.trashed)) selectNote(open);
  deleteOldTrash();
}

function renderSidebar() {
  renderFolders();
  renderTags();
  renderList();
}

// Folders
// A folder is only a name saved with each note, so it exists while it has notes
// in it. "Travel / Italy" is a subfolder of "Travel".
const folderOf = n => n.folder || '';

const TRASH = '/trash'; // cannot be the name of a folder

/** Whether the note is shown in this folder, see activeFolder. */
function isIn(folder, n) {
  if (folder === TRASH || n.trashed) return folder === TRASH && !!n.trashed;
  return folder === null || folderOf(n) === folder;
}

function folderNames() {
  return [...new Set(notes.filter(n => !n.trashed).map(folderOf).filter(Boolean))]
    .sort((a, b) => a.localeCompare(b, undefined, { sensitivity: 'base', numeric: true }));
}

/**
 * Move a note. This has its own time instead of counting as an edit, so moving
 * a note here doesn't discard newer text from another device on import.
 */
function setFolder(n, name) {
  if (name) n.folder = name; else delete n.folder;
  n.folderAt = Date.now();
}

function renderFolders() {
  const names = folderNames();
  const size = folder => notes.filter(n => isIn(folder, n)).length;
  if (activeFolder !== null && !size(activeFolder)) activeFolder = null;

  const rows = [[null, 'All notes', size(null)], ...names.map(name => [name, name, size(name)])];
  if (names.length && size('')) rows.push(['', 'No folder', size('')]);
  if (size(TRASH)) rows.push([TRASH, 'Trash', size(TRASH)]);
  const ul = $('folder-list');
  ul.innerHTML = '';
  ul.style.display = rows.length > 1 ? '' : 'none';
  for (const [folder, label, total] of rows) {
    const li = document.createElement('li');
    li.classList.toggle('active', folder === activeFolder);
    li.title = label;
    li.innerHTML = '<span class="folder-name"></span><span class="folder-count">' + total + '</span>';
    li.querySelector('.folder-name').textContent = label;
    li.addEventListener('click', () => showFolder(folder));
    ul.appendChild(li);
  }
  $('folder-actions').style.display = activeFolder && activeFolder !== TRASH ? '' : 'none';
  $('trash-actions').style.display = activeFolder === TRASH ? '' : 'none';
  renderFolderMenu();
}

function showFolder(folder) {
  activeFolder = folder;
  activeTag = null;
  renderSidebar();
}

const NEW_FOLDER = '/'; // cannot be the name of a folder

/** The menu in the editor that moves the open note. */
function renderFolderMenu() {
  const menu = $('note-folder');
  menu.innerHTML = '';
  menu.add(new Option('No folder', ''));
  for (const name of folderNames()) menu.add(new Option(name, name));
  menu.add(new Option('New folder...', NEW_FOLDER));
  const n = activeNote();
  menu.value = n ? folderOf(n) : '';
}

async function moveActiveNote() {
  const n = activeNote();
  let name = $('note-folder').value;
  if (name === NEW_FOLDER) {
    name = await askFolderName('New folder', '');
    if (name) name = findFolder(name) || name;
  }
  if (n && name !== null && name !== folderOf(n)) {
    setFolder(n, name);
    save();
  }
  renderSidebar();
}

/** An existing folder with this name, whether or not it is in capitals. */
function findFolder(name) {
  return folderNames().find(f => f.toLowerCase() === name.toLowerCase());
}

async function renameFolder() {
  const old = activeFolder;
  const name = await askFolderName('Rename folder', old, name =>
    [old, undefined].includes(findFolder(name)) ? '' : 'There is already a folder with this name');
  if (!name || name === old) return;
  for (const n of notes) {
    const f = folderOf(n);
    if (f === old || f.startsWith(old + ' / ')) setFolder(n, name + f.slice(old.length));
  }
  activeFolder = name;
  renderSidebar();
  save();
}

async function deleteFolder() {
  const folder = activeFolder;
  const inside = notes.filter(n => isIn(folder, n));
  const sure = await vault.confirm('Delete the folder "' + folder + '"?',
    'The notes in it (' + inside.length + ') are kept and move to "No folder".', 'Delete folder');
  if (!sure) return;
  for (const n of inside) setFolder(n, '');
  activeFolder = '';
  renderSidebar();
  save();
}

/** Ask for a folder name. check(name) returns what is wrong with it, if anything. Null if cancelled. */
function askFolderName(title, initial, check = () => '') {
  return new Promise(resolve => {
    $('folder-title').textContent = title;
    $('folder-input').value = initial;
    $('folder-error').textContent = '';
    $('folder-dialog').style.display = 'flex';
    $('folder-input').focus();
    $('folder-input').select();
    const close = result => { $('folder-dialog').style.display = 'none'; resolve(result); };
    $('folder-cancel').onclick = () => close(null);
    $('folder-ok').onclick = () => {
      const name = $('folder-input').value.split('/').map(s => s.trim()).filter(Boolean).join(' / ');
      const problem = name ? check(name) : 'Enter a name';
      if (problem) $('folder-error').textContent = problem; else close(name);
    };
    $('folder-input').onkeydown = e => {
      if (e.key === 'Enter') $('folder-ok').click();
      if (e.key === 'Escape') close(null);
    };
  });
}

// Trash
// A deleted note stays in the vault, marked as trashed. Like a move to a folder
// this has its own time, so it is carried over to other devices on import.
function setTrashed(n, trashed) {
  if (trashed) n.trashed = true; else delete n.trashed;
  n.trashAt = Date.now();
}

function deleteActiveNote() {
  const n = activeNote();
  if (n.trashed) return deleteForGood([n], 'Delete "' + (n.title || 'Untitled') + '" for good?');
  setTrashed(n, true);
  selectNote(null);
  renderSidebar();
  save();
  toast('Moved to the trash');
}

function restoreActiveNote() {
  const n = activeNote();
  setTrashed(n, false);
  renderSidebar();
  selectNote(n.id);
  save();
}

const emptyTrash = () => deleteForGood(notes.filter(n => n.trashed), 'Delete everything in the trash for good?');

async function deleteForGood(list, question) {
  if (await vault.confirm(question, '', 'Delete')) removeNotes(list);
}

async function deleteOldTrash() {
  const { trashDays } = await vault.settings();
  const limit = Date.now() - trashDays * 24 * 60 * 60 * 1000;
  if (trashDays) removeNotes(notes.filter(n => n.trashed && n.trashAt < limit));
}

function removeNotes(list) {
  if (!list.length) return;
  notes = notes.filter(n => !list.includes(n));
  if (!activeNote()) selectNote(null);
  renderSidebar();
  save();
  // Once the vault is saved without the notes, drop images no other note mentions.
  if (!flushSave()) return;
  const inUse = imageNames(notes);
  const unused = [...imageNames(list)].filter(name => !inUse.has(name));
  vault.deleteImages(unused);
  unused.forEach(name => imageUrls.delete(name));
}

// Note list
function filteredNotes() {
  const folder = searchQuery && activeFolder !== TRASH ? null : activeFolder; // search looks everywhere else
  let list = notes.filter(n => isIn(folder, n)).sort((a, b) => b.updatedAt - a.updatedAt);
  if (activeTag) list = list.filter(n => (n.tags || []).includes(activeTag));
  if (searchQuery) {
    const q = searchQuery.toLowerCase();
    list = list.filter(n =>
      n.title.toLowerCase().includes(q) ||
      stripMd(n.body).toLowerCase().includes(q));
  }
  return list;
}

function stripMd(s) {
  return s.replace(/!\[[^\]]*\]\([^)]*\)/g, ' ').replace(/[#*_>`\-\[\]()!]/g, '');
}

function renderList() {
  const ul = $('note-list');
  ul.innerHTML = '';
  for (const n of filteredNotes()) {
    const li = document.createElement('li');
    if (n.id === activeId) li.classList.add('active');
    const snippet = stripMd(n.body).trim().slice(0, 90);
    li.innerHTML =
      '<div class="note-item-title"></div>' +
      '<div class="note-item-snippet"></div>' +
      '<div class="note-item-date"><span>' + new Date(n.updatedAt).toLocaleString() + '</span>' +
      '<span class="note-item-folder"></span></div>';
    li.querySelector('.note-item-title').textContent = n.title || 'Untitled';
    li.querySelector('.note-item-snippet').textContent = snippet;
    if (activeFolder === null || activeFolder === TRASH || searchQuery) li.querySelector('.note-item-folder').textContent = folderOf(n);
    li.addEventListener('click', () => selectNote(n.id));
    ul.appendChild(li);
  }
}

function renderTags() {
  const bar = $('tag-bar');
  bar.innerHTML = '';
  const shown = notes.filter(n => isIn(activeFolder, n));
  const tags = [...new Set(shown.flatMap(n => n.tags || []))].sort();
  for (const t of tags) {
    const chip = document.createElement('span');
    chip.className = 'tag-chip' + (t === activeTag ? ' active' : '');
    chip.textContent = '#' + t;
    chip.addEventListener('click', () => {
      activeTag = activeTag === t ? null : t;
      renderTags();
      renderList();
    });
    bar.appendChild(chip);
  }
}

// Editor
function selectNote(id) {
  activeId = id;
  const n = notes.find(x => x.id === id);
  $('editor-empty').style.display = n ? 'none' : '';
  $('editor').style.display = n ? 'flex' : 'none';
  if (!n) return;
  sessionStorage.setItem('note', id);
  vault.allowWebImages(webImages.has(id));
  $('note-title').value = n.title;
  $('note-body').value = n.body;
  $('note-tags').value = (n.tags || []).join(', ');
  $('note-folder').value = folderOf(n);
  $('editor').classList.toggle('in-trash', !!n.trashed);
  $('note-title').readOnly = !!n.trashed;
  if (n.trashed) $('trash-date').textContent = 'In the trash since ' + formatTime(n.trashAt);
  renderDates();
  renderPreview();
  renderList();
}

function renderDates() {
  const n = activeNote();
  const [created, edited] = [n.createdAt, n.updatedAt].map(formatTime);
  $('note-created').textContent = 'Created ' + created;
  $('note-edited').textContent = edited === created ? '' : 'Edited ' + edited;
}

function formatTime(time) {
  return new Date(time).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
}

function newNote() {
  if (activeFolder === TRASH) activeFolder = null;
  const n = {
    id: Array.from(crypto.getRandomValues(new Uint8Array(8)), b => b.toString(16).padStart(2, '0')).join(''),
    title: 'Untitled',
    body: '',
    tags: [],
    createdAt: Date.now(),
    updatedAt: Date.now()
  };
  if (activeFolder) setFolder(n, activeFolder);
  notes.push(n);
  renderFolders();
  selectNote(n.id);
  save();
  $('note-title').focus();
  $('note-title').select();
}

function activeNote() { return notes.find(x => x.id === activeId); }

function onEdit() {
  const n = activeNote();
  if (!n || n.trashed) return;
  n.title = $('note-title').value;
  n.body = $('note-body').value;
  n.tags = $('note-tags').value.split(',').map(t => t.trim()).filter(Boolean);
  n.updatedAt = Date.now();
  renderDates();
  renderPreview();
  renderList();
  save();
}

function setMode(mode) {
  document.querySelectorAll('.mode-btn').forEach(b => b.classList.toggle('active', b.dataset.mode === mode));
  $('editor-body').className = 'mode-' + mode;
  localStorage.setItem('mode', mode); // for the next start
  if (mode !== 'edit') renderPreview();
}

// Notes whose images may be loaded from the web. That tells the site that the
// note was opened, so it takes a click, see mayLoad() in main.js.
const webImages = new Set();

// Runs on every element of a note before it is on the page.
const SANITIZE = {
  SANITIZE_NAMED_PROPS: true, // renames ids, or one in a note could stand in for a part of the app, like a password field
  FORBID_TAGS: ['style'] // would change the whole app
};

DOMPurify.addHook('afterSanitizeAttributes', el => {
  const link = el.tagName === 'A' && el.getAttribute('href');
  if (link && /^#./.test(link)) el.setAttribute('href', '#user-content-' + link.slice(1)); // as the ids are renamed
  if (el.tagName === 'SOURCE') el.removeAttribute('srcset'); // <picture> uses its <img>
  if (el.tagName !== 'IMG') return;
  const src = (el.getAttribute('src') || '').trim();
  const name = /^(?:\.\/)?img\/([\w.\-]+)$/.exec(src);
  if (name) {
    el.removeAttribute('src');
    el.dataset.image = name[1];
  } else if (/^https?:/i.test(src) && !webImages.has(activeId)) {
    el.removeAttribute('src');
    el.removeAttribute('srcset');
    el.className = 'web-image';
    el.title = src;
    el.alt = 'Image from ' + (URL.canParse(src) ? new URL(src).host : 'the web');
  }
});

function renderPreview() {
  const preview = $('preview');
  preview.innerHTML = DOMPurify.sanitize(marked.parse($('note-body').value, { breaks: true }), SANITIZE);
  preview.querySelectorAll('img[data-image]').forEach(showImage);

  const blocked = preview.querySelectorAll('img.web-image');
  for (const img of blocked) {
    const label = document.createElement('span');
    label.className = 'web-image';
    label.textContent = img.alt;
    label.title = img.title;
    img.replaceWith(label);
  }
  if (blocked.length) {
    const button = document.createElement('button');
    button.id = 'load-images';
    button.textContent = 'Load ' + count(blocked.length, 'image') + ' from the web';
    button.addEventListener('click', () => {
      webImages.add(activeId);
      vault.allowWebImages(true);
      renderPreview();
    });
    preview.prepend(button);
  }
}

// Decrypted images as in-memory blob: URLs, so typing doesn't decrypt them again.
const imageUrls = new Map(); // name -> promise

async function showImage(img) {
  const name = img.dataset.image;
  if (!imageUrls.has(name)) {
    imageUrls.set(name, vault.readImage(name).then(
      image => image && URL.createObjectURL(new Blob([image.bytes], { type: image.type })),
      () => null));
  }
  const url = await imageUrls.get(name);
  if (url) {
    img.src = url;
  } else {
    img.alt = 'missing image';
    imageUrls.delete(name);
  }
}

// Import / export
const count = (n, what) => n + ' ' + what + (n === 1 ? '' : 's');

/** Names of the vault images (img/<name>) mentioned in the given notes. Same rule as mentionedImageNames() in store.js. */
function imageNames(list) {
  const names = new Set();
  for (const n of list) {
    // not preceded by a path, so https://example.com/img/x.png doesn't count
    for (const m of n.body.matchAll(/(?<![\w\/.+\-])(?:\.\/)?img\/([\w\-][\w.\-]*\.\w+)/g)) names.add(m[1]);
  }
  return names;
}

async function doExport() {
  try {
    const result = await vault.exportNotes(notes, [...imageNames(notes)]);
    if (!result) return;
    const { images, missing } = result;
    toast('Exported ' + count(notes.filter(n => !n.trashed).length, 'note') +
      (images ? ' and ' + count(images, 'image') : '') +
      (missing ? ' (' + count(missing, 'image') + ' missing)' : ''));
  } catch (e) {
    vault.showError('Export failed', e.message);
  }
}

/** Ask for the password of the chosen export until it fits. Null if cancelled. */
function askImportPassword() {
  return new Promise(resolve => {
    clearPasswords();
    $('import-error').textContent = '';
    $('import-dialog').style.display = 'flex';
    $('import-pw').focus();
    const close = result => { $('import-dialog').style.display = 'none'; clearPasswords(); resolve(result); };
    $('import-cancel').onclick = () => close(null);
    $('import-ok').onclick = async () => {
      try {
        close(await vault.unlockImport($('import-pw').value));
      } catch (e) {
        $('import-error').textContent = e.message === 'Wrong password' ? 'Incorrect password' : e.message;
      }
    };
    $('import-pw').onkeydown = e => {
      if (e.key === 'Enter') $('import-ok').click();
      if (e.key === 'Escape') close(null);
    };
  });
}

/**
 * Merge imported notes. A note we already have (same id) gets the imported text
 * if that was edited more recently, and the imported folder if it was moved more
 * recently. A move in the app counts over one in Joplin. The trash works the same way,
 * but a note that was edited after it was deleted comes back. taken: notes whose text was used.
 */
function mergeNotes(imported) {
  const byId = new Map(notes.map(n => [n.id, n]));
  const result = { added: 0, updated: 0, unchanged: 0, taken: [] };
  for (const n of imported) {
    const mine = byId.get(n.id);
    if (mine) {
      const { folder = '', folderAt = 0, joplinAt = 0, trashed, trashAt = 0, ...text } = n;
      const wasTrashed = !!mine.trashed;
      const newer = n.updatedAt > mine.updatedAt;
      const later = (folderAt - (mine.folderAt || 0) || joplinAt - (mine.joplinAt || 0)) > 0;
      const moved = later && folder !== folderOf(mine);
      if (newer) {
        Object.assign(mine, text);
        result.taken.push(n);
      }
      if (later) Object.assign(mine, { folder, folderAt, joplinAt });
      if (trashAt > (mine.trashAt || 0)) Object.assign(mine, { trashed, trashAt });
      if (mine.trashed && mine.updatedAt > mine.trashAt) mine.trashed = false;
      if (newer || moved || !!mine.trashed !== wasTrashed) result.updated++; else result.unchanged++;
    } else {
      notes.push(n);
      byId.set(n.id, n);
      if (!n.trashed) result.added++;
      result.taken.push(n);
    }
  }
  return result;
}

async function doImport() {
  try {
    let opened = await vault.openImport();
    if (opened && opened.locked) opened = await askImportPassword();
    if (!opened) return;
    const { notes: imported, attachments } = opened;
    if (!imported.length) { toast('No notes found in file'); return; }

    const { added, updated, unchanged, taken } = mergeNotes(imported);
    const names = [...imageNames(taken)];
    const { saved, missing } = await vault.importImages(names);
    names.forEach(name => imageUrls.delete(name));
    save();
    renderSidebar();
    if (activeId) selectNote(activeId); // the open note may have been updated
    toast('Imported ' + count(added, 'note') +
      (saved ? ' and ' + count(saved, 'image') : '') +
      (updated ? ', updated ' + updated : '') +
      (unchanged ? ', skipped ' + unchanged + ' unchanged' : '') +
      (attachments ? ', left out ' + count(attachments, 'attachment') : '') +
      (missing ? ' (' + count(missing, 'image') + ' missing)' : ''));
  } catch (e) {
    vault.showError('Import failed', e.message);
  }
}

// Settings
async function openSettings() {
  const values = await vault.settings();
  for (const input of document.querySelectorAll('[data-setting]')) {
    const value = values[input.dataset.setting];
    if (input.type === 'checkbox') input.checked = value; else input.value = value;
  }
  const backups = await vault.backups();
  $('backup-list').replaceChildren(...backups.map(b => new Option(formatTime(b.time), b.name)));
  if (!backups.length) $('backup-list').add(new Option('None yet', ''));
  $('backup-list').disabled = $('restore-backup-btn').disabled = !backups.length;
  $('settings-dialog').style.display = 'flex';
  $('settings-close').focus();
}

function closeSettings() { $('settings-dialog').style.display = 'none'; }

async function changeSetting(input) {
  try {
    await vault.changeSetting(input.dataset.setting, input.type === 'checkbox' ? input.checked : Number(input.value));
  } catch (e) {
    toast('Could not save the setting: ' + e.message);
  }
}

async function restoreBackup() {
  const { value, selectedOptions: [{ text }] } = $('backup-list');
  const sure = await vault.confirm('Replace all notes with the backup from ' + text + '?',
    'The notes you have now are backed up first, so you can go back to them.', 'Restore');
  if (!sure || !flushSave()) return;
  try {
    notes = await vault.restoreBackup(value);
  } catch (e) {
    vault.showError('The backup could not be restored', e.message);
    return;
  }
  save();
  selectNote(null);
  renderSidebar();
  closeSettings();
  toast('Restored ' + count(notes.filter(n => !n.trashed).length, 'note'));
}

// Change password
function openPwDialog() {
  closeSettings();
  clearPasswords();
  $('pw-error').textContent = '';
  $('pw-dialog').style.display = 'flex';
}

function closePwDialog() {
  $('pw-dialog').style.display = 'none';
  clearPasswords();
}

async function doChangePassword() {
  const newPw = $('new-pw').value;
  const problem = checkNewPassword(newPw, $('new-pw2').value);
  $('pw-error').textContent = problem;
  if (problem) return;
  try {
    await vault.changePassword($('old-pw').value, newPw, notes);
    imageUrls.clear(); // the cached blobs still hold bytes from the old key
    save(); // in case something changed in the meantime
    closePwDialog();
    toast('Password changed');
  } catch (e) {
    $('pw-error').textContent = e.message === 'Wrong password' ? 'Current password is wrong' : e.message;
  }
}

// Images

function insertAtCursor(snippet) {
  const ta = $('note-body');
  const s = ta.selectionStart, e = ta.selectionEnd;
  const needsNl = s > 0 && ta.value[s - 1] !== '\n';
  ta.value = ta.value.slice(0, s) + (needsNl ? '\n' : '') + snippet + ta.value.slice(e);
  const pos = s + (needsNl ? 1 : 0) + snippet.length;
  ta.setSelectionRange(pos, pos);
  ta.focus();
  onEdit();
}

/** Insert an image at the cursor. store() puts it in the vault and returns its name, or null if cancelled. */
async function embedImage(store) {
  if (!activeId) { toast('Open or create a note first'); return; }
  try {
    const name = await store();
    if (!name) return;
    insertAtCursor('![](img/' + name + ')\n');
    toast('Image inserted');
  } catch (e) {
    toast('Could not insert image: ' + e.message);
  }
}

const insertImageDialog = () => embedImage(vault.pickImage);

// True while the "Paste image" menu item waits for its paste event.
let imageOnlyPaste = false;

// Handles every image paste: screenshots, browser "Copy image", and image
// files copied in the file manager. Other content falls through to the normal paste.
$('note-body').addEventListener('paste', async e => {
  const imageOnly = imageOnlyPaste;
  imageOnlyPaste = false;
  // Take the File objects now: clipboard items go blank after the first await.
  const images = Array.from(e.clipboardData.items)
    .filter(i => i.kind === 'file' && i.type.startsWith('image/'))
    .map(i => i.getAsFile())
    .filter(Boolean);
  if (!images.length) {
    const nothingToPaste = !Array.from(e.clipboardData.types).some(t => t.startsWith('text/'));
    if (imageOnly || nothingToPaste) {
      e.preventDefault();
      toast('No image found in clipboard');
    }
    return;
  }
  e.preventDefault();
  for (const file of images) {
    await embedImage(async () => vault.addImage(new Uint8Array(await file.arrayBuffer()), file.type));
  }
});

// "Paste image" in the context menu goes through the paste handler above.
vault.onMenu(item => {
  if (item === 'insert-image') insertImageDialog();
  if (item !== 'paste-image') return;
  $('note-body').focus();
  imageOnlyPaste = true;
  setTimeout(() => { imageOnlyPaste = false; }, 1000);
  vault.pasteImage();
});

// Formatting ribbon

function wrapSelection(before, after, placeholder) {
  const ta = $('note-body');
  const s = ta.selectionStart, e = ta.selectionEnd;
  const sel = ta.value.slice(s, e) || placeholder || '';
  ta.value = ta.value.slice(0, s) + before + sel + (after || '') + ta.value.slice(e);
  ta.setSelectionRange(s + before.length, s + before.length + sel.length);
  ta.focus();
  onEdit();
}

function prefixLines(prefix, numbered) {
  const ta = $('note-body');
  const s = ta.selectionStart, e = ta.selectionEnd;
  const start = ta.value.lastIndexOf('\n', s - 1) + 1;
  let end = ta.value.indexOf('\n', e);
  if (end === -1) end = ta.value.length;
  const block = ta.value.slice(start, end);
  const out = block.split('\n').map((line, i) => {
    const stripped = line.replace(/^(#{1,6}\s|>\s|[-*+]\s|\d+\.\s)/, '');
    return numbered ? (i + 1) + '. ' + stripped : prefix + stripped;
  }).join('\n');
  ta.value = ta.value.slice(0, start) + out + ta.value.slice(end);
  ta.setSelectionRange(start, start + out.length);
  ta.focus();
  onEdit();
}

const RIBBON = {
  bold: () => wrapSelection('**', '**', 'bold'),
  italic: () => wrapSelection('*', '*', 'italic'),
  strikethrough: () => wrapSelection('~~', '~~', 'strikethrough'),
  code: () => wrapSelection('`', '`', 'code'),
  codeblock: () => wrapSelection('```\n', '\n```', 'code'),
  h1: () => prefixLines('# '),
  h2: () => prefixLines('## '),
  h3: () => prefixLines('### '),
  ul: () => prefixLines('- '),
  ol: () => prefixLines('', true),
  task: () => prefixLines('- [ ] '),
  quote: () => prefixLines('> '),
  link: () => wrapSelection('[', '](https://)', 'text'),
  hr: () => insertAtCursor('\n---\n'),
  image: () => insertImageDialog(),
  table: () => insertAtCursor('| Column | Column |\n| --- | --- |\n| cell | cell |\n')
};

document.querySelectorAll('#ribbon button[data-fmt]').forEach(b => {
  b.addEventListener('click', () => {
    const fn = RIBBON[b.dataset.fmt];
    if (fn && activeId) fn();
  });
});

document.addEventListener('keydown', e => {
  if (!(e.ctrlKey || e.metaKey)) return;
  const k = e.key.toLowerCase();
  if (document.activeElement !== $('note-body')) return;
  if (k === 'b') { e.preventDefault(); RIBBON.bold(); }
  else if (k === 'i') { e.preventDefault(); RIBBON.italic(); }
  else if (k === 'k') { e.preventDefault(); RIBBON.link(); }
});

// Toast
let toastTimer = null;
function toast(msg) {
  const t = $('toast');
  t.textContent = msg;
  t.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove('show'), 2600);
}

// Event handlers
$('new-note-btn').addEventListener('click', newNote);
$('search').addEventListener('input', e => { searchQuery = e.target.value; renderList(); });
$('note-title').addEventListener('input', onEdit);
$('note-body').addEventListener('input', onEdit);
$('note-tags').addEventListener('input', onEdit);
$('note-tags').addEventListener('change', renderTags);
$('note-folder').addEventListener('change', moveActiveNote);
$('rename-folder-btn').addEventListener('click', renameFolder);
$('delete-folder-btn').addEventListener('click', deleteFolder);
document.querySelectorAll('.mode-btn').forEach(b => b.addEventListener('click', () => setMode(b.dataset.mode)));
$('export-btn').addEventListener('click', doExport);
$('import-joplin-btn').addEventListener('click', doImport);
$('settings-btn').addEventListener('click', openSettings);
$('lock-btn').addEventListener('click', () => vault.lock());
$('delete-note-btn').addEventListener('click', deleteActiveNote);
$('restore-note-btn').addEventListener('click', restoreActiveNote);
$('delete-forever-btn').addEventListener('click', deleteActiveNote);
$('empty-trash-btn').addEventListener('click', emptyTrash);
document.querySelectorAll('[data-setting]').forEach(input =>
  input.addEventListener('change', () => changeSetting(input)));
$('restore-backup-btn').addEventListener('click', restoreBackup);
$('settings-close').addEventListener('click', closeSettings);
$('settings-dialog').addEventListener('keydown', e => { if (e.key === 'Escape') closeSettings(); });
$('change-pw-btn').addEventListener('click', openPwDialog);
$('pw-cancel').addEventListener('click', closePwDialog);
$('pw-ok').addEventListener('click', doChangePassword);

for (const box of showPasswordBoxes) {
  let field = null;
  box.parentElement.addEventListener('mousedown', () => { field = document.activeElement; });
  box.addEventListener('change', () => {
    showPasswords(box.checked);
    if (field) field.focus(); // so typing can go on
    field = null;
  });
}

// Caps Lock can only be read from a key press or a click.
for (const type of ['keydown', 'keyup', 'mousedown']) {
  document.addEventListener(type, e => {
    document.body.classList.toggle('caps-lock', e.getModifierState('CapsLock'));
  });
}

document.addEventListener('keydown', e => {
  if ($('app').style.display === 'none') return; // still on the lock screen
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'n') { e.preventDefault(); newNote(); }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
    e.preventDefault();
    save();
    if (flushSave()) toast('Saved');
  }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'l') { e.preventDefault(); vault.lock(); }
  if (e.ctrlKey && e.shiftKey && e.key === 'Delete' && activeId) deleteActiveNote();
});

setMode(localStorage.getItem('mode') || 'split');
initLockScreen();
