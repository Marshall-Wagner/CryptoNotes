/**
 * Import and export.
 *
 * An export is a single .cryptonotes file: a zip with the same layout as the
 * vault folder (notes.enc.json and img/<name>.enc), so everything in it is
 * encrypted. The Android app reads and writes the same file.
 */

const path = require('path');
const crypto = require('crypto');
const AdmZip = require('adm-zip');

function newId() {
  return crypto.randomBytes(8).toString('hex');
}

const VAULT_ENTRY = 'notes.enc.json';

/** Pack vault JSON text and a Map of image name -> encrypted bytes into one file. */
function packVault(vaultJson, images) {
  const zip = new AdmZip();
  zip.addFile(VAULT_ENTRY, Buffer.from(vaultJson, 'utf8'));
  for (const [name, bytes] of images) zip.addFile('img/' + name + '.enc', bytes);
  return zip.toBuffer();
}

/** Reverse of packVault: { raw, images }, or null if the zip is not one of our exports. */
function unpackVault(file) {
  const zip = new AdmZip(file);
  const vault = zip.getEntry(VAULT_ENTRY);
  if (!vault) return null;
  const images = new Map();
  for (const e of zip.getEntries()) {
    const m = /^img\/([\w.\-]+)\.enc$/.exec(e.entryName);
    if (m) images.set(m[1], e.getData());
  }
  let raw;
  try { raw = JSON.parse(vault.getData().toString('utf8')); }
  catch (e) { throw new Error('The export file is damaged'); }
  return { raw, images };
}

/** Fill in anything missing from imported notes. */
function cleanNotes(list) {
  return list.map(n => ({
    id: n.id || newId(),
    title: String(n.title || 'Untitled'),
    body: String(n.body || ''),
    tags: Array.isArray(n.tags) ? n.tags : [],
    ...(n.folder ? { folder: n.folder } : {}),
    ...(n.folderAt ? { folderAt: n.folderAt } : {}), // when it was moved there in the app
    ...(n.joplinAt ? { joplinAt: n.joplinAt } : {}), // when its place in Joplin last changed
    ...(n.trashed ? { trashed: true } : {}),
    ...(n.trashAt ? { trashAt: n.trashAt } : {}), // when it was last put in or taken out of the trash
    createdAt: n.createdAt || Date.now(),
    updatedAt: n.updatedAt || Date.now()
  }));
}

/** Older, unencrypted JSON export. */
function importNative(jsonText) {
  const obj = JSON.parse(jsonText);
  if (!obj.data || !Array.isArray(obj.data.notes)) throw new Error('Not a CryptoNotes export');
  return cleanNotes(obj.data.notes);
}

/** Whether the bytes are a tar archive, which is what a Joplin export (.jex) is. */
function isJex(buf) {
  return buf.toString('latin1', 257, 262) === 'ustar';
}

/** The files in a tar archive, as [path, bytes]. */
function* readTar(buf) {
  for (let pos = 0; pos + 512 <= buf.length && buf[pos]; ) {
    const field = (at, len) => buf.toString('utf8', pos + at, pos + at + len).split('\0')[0].trim();
    const start = pos + 512;
    const size = parseInt(field(124, 12), 8);
    if (!(start + size <= buf.length)) throw new Error('The file is damaged or incomplete');
    if (['', '0'].includes(field(156, 1))) yield [field(0, 100), buf.subarray(start, start + size)];
    pos = start + Math.ceil(size / 512) * 512;
  }
}

/** Joplin items are "title, blank line, body, blank line, key: value lines". */
function parseJoplinItem(text) {
  const end = text.lastIndexOf('\n\n'); // -1 for items without a title
  const item = {};
  for (const line of text.slice(end < 0 ? 0 : end + 2).split('\n')) {
    const colon = line.indexOf(':');
    if (colon > 0) item[line.slice(0, colon)] = line.slice(colon + 1).trim();
  }
  const [title, , ...body] = text.slice(0, Math.max(end, 0)).split('\n');
  return { ...item, title: title.trim(), body: body.join('\n') };
}

/**
 * Read a Joplin export (.jex). Notes keep their Joplin id, so importing a newer
 * export updates them. Notebooks become folders. Returns { notes, images,
 * attachments }: images maps the names used in the notes to their bytes,
 * attachments counts the other files, which are left out.
 */
function parseJex(buf) {
  const items = { 1: [], 2: [], 4: [], 5: [], 6: [] }; // by Joplin's type number
  const files = new Map();
  for (const [name, bytes] of readTar(buf)) {
    const file = /(?:^|\/)resources\/([0-9a-f]{32})(?:\.[^/]*)?$/.exec(name);
    if (file) files.set(file[1], bytes);
    else if (/(?:^|\/)[0-9a-f]{32}\.md$/.test(name)) {
      const item = parseJoplinItem(bytes.toString('utf8'));
      items[item.type_]?.push(item);
    }
  }
  const [notes, folders, resources, tags, noteTags] = Object.values(items);

  const imageNames = new Map(); // resource id -> name in the vault
  const images = new Map();
  for (const r of resources) {
    const mime = /^image\//.test(r.mime) ? r.mime : mimeForExt('.' + (r.file_extension || '').toLowerCase());
    if (!mime) continue;
    const name = r.id + '.' + extForMime(mime);
    imageNames.set(r.id, name);
    if (files.has(r.id)) images.set(name, files.get(r.id));
  }

  const folderById = new Map(folders.map(f => [f.id, f]));
  const tagById = new Map(tags.map(t => [t.id, t.title]));
  const tagsOf = new Map();
  for (const { note_id, tag_id } of noteTags) {
    if (tagById.has(tag_id)) tagsOf.set(note_id, [...(tagsOf.get(note_id) || []), tagById.get(tag_id)]);
  }

  const time = (...values) => values.map(v => Date.parse(v)).find(t => t > 0);
  const result = [];
  for (const n of notes) {
    if (n.encryption_applied === '1' || (n.deleted_time || '0') !== '0') continue; // locked, or in the trash
    let body = n.body;
    if (n.markup_language !== '2') { // resized images are HTML tags in Markdown notes
      body = body.replace(/<img\b[^>]*?\bsrc=["']?:\/([0-9a-f]{32})\b[^>]*>/gi,
        (tag, id) => imageNames.has(id) ? '![](:/' + id + ')' : tag);
    }
    body = body.replace(/:\/([0-9a-f]{32})\b/g, (ref, id) => imageNames.has(id) ? 'img/' + imageNames.get(id) : ref);

    const parents = []; // outermost first
    for (let f = folderById.get(n.parent_id); f && parents.length < 100; f = folderById.get(f.parent_id)) parents.unshift(f);
    // An export of only some notes or notebooks can leave out the notebooks above them.
    const complete = parents[0]?.parent_id === '';
    result.push({
      id: n.id,
      title: n.title,
      body,
      tags: [...new Set((tagsOf.get(n.id) || []).map(t => t.replace(/\s*,\s*/g, ' ').trim()).filter(Boolean))], // commas separate tags
      folder: parents.map(f => f.title).join(' / '),
      // moving a note changes updated_time, but not user_updated_time
      joplinAt: complete ? Math.max(...[n, ...parents].map(item => time(item.updated_time) || 0)) : 0,
      createdAt: time(n.user_created_time, n.created_time),
      updatedAt: time(n.user_updated_time, n.updated_time)
    });
  }
  return { notes: cleanNotes(result), images, attachments: resources.length - imageNames.size };
}

function extForMime(mime) {
  switch ((mime || '').toLowerCase()) {
    case 'image/png': return 'png';
    case 'image/jpeg': return 'jpg';
    case 'image/gif': return 'gif';
    case 'image/webp': return 'webp';
    case 'image/svg+xml': return 'svg';
    case 'image/bmp': return 'bmp';
    default: return 'img';
  }
}

function mimeForExt(ext) {
  switch (ext) {
    case '.png': return 'image/png';
    case '.jpg': case '.jpeg': return 'image/jpeg';
    case '.gif': return 'image/gif';
    case '.webp': return 'image/webp';
    case '.svg': return 'image/svg+xml';
    case '.bmp': return 'image/bmp';
    default: return null;
  }
}

module.exports = { newId, packVault, unpackVault, cleanNotes, importNative, isJex, parseJex, extForMime, mimeForExt };
