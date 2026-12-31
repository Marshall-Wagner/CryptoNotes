const { app, BrowserWindow, shell, ipcMain, dialog, session, Menu, Tray, nativeImage, nativeTheme, powerMonitor } = require('electron');
const { spawn } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const readline = require('readline');
const { fileURLToPath } = require('url');
const vault = require('./vault.js');
const settings = require('./settings.js');

// The portable exe detaches from the terminal, so messages also go to a file.
const LOG_PATH = path.join(os.homedir(), '.cryptonotes', 'cryptonotes.log');

function log(line) {
  console.log(line);
  try {
    fs.mkdirSync(path.dirname(LOG_PATH), { recursive: true, mode: 0o700 });
    fs.appendFileSync(LOG_PATH, `[${new Date().toISOString()}] ${line}\n`);
  } catch (e) { /* logging must never break the app */ }
}

process.on('uncaughtException', e => log('UNCAUGHT ' + (e.stack || e)));

// Images from the web would otherwise be kept on disk, unencrypted.
app.commandLine.appendSwitch('disable-http-cache');

nativeTheme.themeSource = 'dark'; // title bar and menus, whatever the system is set to

const LINUX = process.platform === 'linux';
const ICON = path.join(__dirname, LINUX ? 'icon.png' : 'icon.ico');

let win;
let tray = null;
let closing = false;
let quitting = false; // not just closing the window
let lastInput = Date.now(); // mouse or keyboard, in the window
let webImages = false;

function createWindow() {
  log('app started, version ' + app.getVersion());
  win = new BrowserWindow({
    width: 1280,
    height: 840,
    title: 'CryptoNotes',
    icon: ICON,
    backgroundColor: '#1e1f22',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      nodeIntegration: false,
      contextIsolation: true,
      sandbox: true
    }
  });
  const contents = win.webContents;

  // Only errors in our own code. Other messages can hold addresses from a note, and the log is not encrypted.
  contents.on('console-message', ({ message, lineNumber, sourceId }) => {
    if (message.startsWith('Uncaught')) log(`[page] ${sourceId}:${lineNumber} ${message}`);
  });
  contents.on('render-process-gone', (_e, details) => log('RENDERER GONE ' + JSON.stringify(details)));

  // The window only ever shows our own page. Links go to the default browser or
  // mail app instead.
  contents.on('will-navigate', (e, url) => {
    e.preventDefault();
    openExternally(url);
  });
  contents.setWindowOpenHandler(({ url }) => {
    openExternally(url);
    return { action: 'deny' };
  });

  contents.on('context-menu', (_e, params) => showContextMenu(params));
  contents.on('input-event', () => { lastInput = Date.now(); });

  // The page refuses to close or reload when it can't save the last change.
  contents.on('will-prevent-unload', e => {
    if (!closing) return;
    closing = quitting = false;
    const choice = dialog.showMessageBoxSync(win, {
      type: 'warning',
      buttons: ['Keep open', 'Close anyway'],
      cancelId: 0,
      message: 'Your last change could not be saved.'
    });
    if (choice === 1) e.preventDefault();
  });

  win.on('close', e => {
    if (tray && !quitting) {
      e.preventDefault();
      win.hide();
    } else {
      closing = true;
    }
  });
  win.on('focus', lockIfIdle);
  win.on('closed', () => { win = null; });
  win.loadFile(path.join(__dirname, 'index.html'));
}

function showWindow() {
  if (!win) return;
  lockIfIdle();
  if (win.isMinimized()) win.restore();
  win.show();
}

/** Show or remove the tray icon. While it is there, closing the window only hides it. */
function updateTray() {
  const wanted = settings.get().tray;
  if (wanted === !!tray) return;
  if (!wanted) {
    tray.destroy();
    tray = null;
    return;
  }
  tray = new Tray(LINUX ? nativeImage.createFromPath(ICON).resize({ width: 64 }) : ICON);
  tray.setToolTip('CryptoNotes');
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: 'Open CryptoNotes', click: showWindow },
    { label: 'Lock', click: () => vault.lock(win) },
    { type: 'separator' },
    { label: 'Quit', click: () => app.quit() }
  ]));
  tray.on('click', showWindow);
}

function lockIfIdle() {
  const { lockAfter } = settings.get();
  if (!win || !lockAfter || Date.now() - lastInput < lockAfter * 60 * 1000) return;
  lastInput = Date.now();
  vault.lock(win, lockAfter);
}

function lockWithComputer() {
  if (win && settings.get().lockWithWindows) vault.lock(win);
}

/** Electron doesn't notice a locked screen on Linux. GNOME and KDE report it to systemd, which announces it. */
function watchLinuxLock() {
  const monitor = spawn('gdbus', ['monitor', '--system', '--dest', 'org.freedesktop.login1'], { stdio: ['ignore', 'pipe', 'ignore'] });
  monitor.on('error', e => log('Cannot notice when the screen is locked: ' + e.message));
  readline.createInterface({ input: monitor.stdout }).on('line', line => {
    if (line.includes("'LockedHint': <true>")) lockWithComputer();
  });
  app.on('will-quit', () => monitor.kill());
}

/** The page loads its own files, and images from the web only after the user asked for them. */
function mayLoad({ url, resourceType }) {
  const { protocol } = new URL(url);
  if (protocol === 'http:' || protocol === 'https:') return webImages && resourceType === 'image';
  if (protocol !== 'file:') return ['blob:', 'data:', 'devtools:'].includes(protocol);
  try {
    const inside = path.relative(__dirname, fileURLToPath(url));
    return !inside.startsWith('..') && !path.isAbsolute(inside);
  } catch (e) {
    return false;
  }
}

function openExternally(url) {
  if (/^(https?|mailto):/i.test(url)) shell.openExternal(url);
}

ipcMain.on('allowWebImages', (e, allow) => {
  webImages = allow;
  e.returnValue = null;
});

// "Paste image" triggers a normal paste, see renderer.js.
ipcMain.on('pasteImage', e => e.sender.paste());

function showContextMenu({ isEditable, editFlags, selectionText, formControlType }) {
  const send = item => () => win.webContents.send('menu', item);
  const items = [];
  if (isEditable) {
    items.push({ role: 'paste', enabled: editFlags.canPaste });
    if (formControlType === 'text-area') { // the note body
      items.push(
        { label: 'Paste image', click: send('paste-image') },
        { label: 'Insert image from file...', click: send('insert-image') }
      );
    }
    items.push({ role: 'cut', enabled: editFlags.canCut });
  }
  if (isEditable || selectionText) {
    items.push(
      { role: 'copy', enabled: editFlags.canCopy },
      { role: 'selectAll', label: 'Select all', enabled: editFlags.canSelectAll },
      { type: 'separator' }
    );
  }
  items.push({ role: 'reload' }, { role: 'toggleDevTools', label: 'Developer tools' });
  Menu.buildFromTemplate(items).popup({ window: win });
}

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.whenReady().then(() => {
    // The spell checker would get dictionaries from Google. It may only use what is already on the computer.
    session.defaultSession.setSpellCheckerDictionaryDownloadURL('file:///none/');
    session.defaultSession.webRequest.onBeforeRequest((request, done) => done({ cancel: !mayLoad(request) }));
    session.defaultSession.setPermissionRequestHandler((_contents, _permission, done) => done(false));
    session.defaultSession.setPermissionCheckHandler(() => false);
    createWindow();
    setInterval(lockIfIdle, 5000);
    powerMonitor.on('lock-screen', lockWithComputer);
    powerMonitor.on('suspend', lockWithComputer);
    if (LINUX) watchLinuxLock();
    updateTray();
    settings.onChange(updateTray);
  });
  app.on('second-instance', showWindow);
}

app.on('before-quit', () => { quitting = true; });

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit();
});

app.on('activate', () => {
  if (BrowserWindow.getAllWindows().length === 0) createWindow();
});
