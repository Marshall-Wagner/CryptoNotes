/** The settings on this computer. They are not secret, so they are saved unencrypted next to the vault. */

const fs = require('fs');
const path = require('path');
const { dataDir, replaceFile } = require('./store.js');

// The values each one can have, starting with the default.
const CHOICES = {
  lockAfter: [5, 1, 2, 10, 15, 30, 60, 0], // minutes without use, 0: never
  lockWithWindows: [true, false], // also lock when the computer is locked or goes to sleep
  tray: [true, false], // keep running in the tray when the window is closed
  trashDays: [30, 7, 90, 0] // until a note in the trash is deleted, 0: never
};

const settingsPath = () => path.join(dataDir(), 'settings.json');

let settings = null;
let notify = () => {};

function get() {
  if (settings) return settings;
  let saved = null;
  try { saved = JSON.parse(fs.readFileSync(settingsPath(), 'utf8')); } catch (e) { /* none yet */ }
  settings = {};
  for (const [name, choices] of Object.entries(CHOICES)) {
    settings[name] = choices.includes(saved?.[name]) ? saved[name] : choices[0];
  }
  return settings;
}

function set(name, value) {
  if (!Object.hasOwn(CHOICES, name) || !CHOICES[name].includes(value)) throw new Error('Not a valid setting');
  const changed = { ...get(), [name]: value };
  replaceFile(settingsPath(), JSON.stringify(changed, null, 2));
  settings = changed;
  notify();
}

/** Calls this after every change. */
function onChange(callback) { notify = callback; }

module.exports = { get, set, onChange };
