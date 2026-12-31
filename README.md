# CryptoNotes

A Markdown note app for Windows, Linux and Android that keeps everything encrypted on your device. There is no account and no server. Notes and images are encrypted with a master password, and you can move them between devices as a single encrypted file.

![CryptoNotes on Windows with a note open in split view](docs/desktop.png)

The Windows and Linux app is built with Electron. The Android app is written in Kotlin and uses the same vault format.

## Features

- Notes and images are encrypted with AES-256-GCM before they are written to disk
- Markdown editor with edit, preview and (on a computer) split view
- Images can be pasted from the clipboard or inserted from a file on a computer, and viewed on all devices
- Folders, tags, search and a trash for deleted notes
- Locks itself after a time of inactivity, which you can change
- Fingerprint unlock on Android
- Can keep running in the tray on Windows and Linux
- Automatic backups on Windows and Linux
- Export of all notes and images to one encrypted file, which either app can import
- Import from Joplin
- The master password can be changed at any time, which re-encrypts everything

## Before you use it

- A forgotten password cannot be recovered. Without it, the notes are gone.
- Use a long password, for example four or more random words. Anyone who gets a copy of your vault or an export can try to guess it. New passwords need at least 12 characters.
- The encryption uses standard algorithms, but nobody has audited this code independently.
- Uninstalling the Android app deletes the vault on the phone. Export it first.

## Windows

You need [Node.js](https://nodejs.org) 22.12 or newer.

```
npm install
npm start
```

To build a portable exe in `releases/`:

```
npm run dist
```

The exe is not signed, so Windows SmartScreen may show a warning the first time you run it.

## Linux

The app is made for Ubuntu 24.04 or newer on a 64-bit Intel or AMD processor. To build the package, you need Node.js 22.12 or newer. Ubuntu 26.04 and newer include it. The one in Ubuntu 24.04 is too old, so get it from [nodejs.org](https://nodejs.org) there and leave out `nodejs npm` below.

```
sudo apt install nodejs npm binutils
npm install
npm run dist:linux
```

Then install it. A package built on one version of Ubuntu also works on the others.

```
sudo apt install ./releases/CryptoNotes-*.deb
```

## Using it on a computer

### Tray icon

Closing the window keeps CryptoNotes running in the tray. On Windows, the tray is at the right end of the taskbar. If you don't see the icon, click the arrow there. Click the icon to open the window again, or right-click it to lock the notes or quit.

On Ubuntu, the icon is at the right end of the top bar, and clicking it shows a menu to open the window, lock the notes or quit. If your desktop has no tray, start CryptoNotes again to get the window back.

The notes stay unlocked in the tray until the lock time is over. If you want closing the window to quit the app, turn off "Keep running in the tray when closed" in the settings.

### Keyboard shortcuts

| Keys | Action |
| --- | --- |
| Ctrl+N | New note |
| Ctrl+S | Save now (changes are also saved automatically) |
| Ctrl+B, Ctrl+I, Ctrl+K | Bold, italic, link |
| Ctrl+V | Paste text or an image |
| Ctrl+Shift+Delete | Move the open note to the trash |
| Ctrl+L | Lock now |

## Android

Requires Android 7.0 or newer. To build it, open the `android` folder in Android Studio 2026.2.2 or newer, let it sync, then run the app or choose Build > Generate Signed App Bundle / APK for a release build. Release builds need your own signing key.

## Folders

To put a note in a folder, open it and pick one from the folder menu, or choose "New folder..." there. A name like `Travel / Italy` makes a subfolder. New notes go into the folder you are looking at, and search looks in all of them.

Deleting a folder keeps its notes and moves them to "No folder". A folder disappears when its last note leaves it.

## Trash and backups

Deleted notes go to the trash, which is at the end of the folder list. There you can restore a note or delete it for good. Notes that have been in the trash for 30 days are deleted for good, or after the time you choose in the settings.

The Windows and Linux app also keeps the last 10 backups of your notes and makes a new one on each day that you change something. To go back to one, open Settings and choose it under Backups. If the notes file is ever damaged, the lock screen offers the newest backup. The backups are on the same disk, so they don't replace an export kept somewhere else.

A backup still contains notes that you deleted since then, until newer backups replace it.

## Moving notes between devices

1. Click Export and save the `.cryptonotes` file.
2. Copy the file to the other device.
3. Import it there. On a new Android install, use "Import a vault" on the first screen. On a computer, create a vault first, then click Import.
4. Enter the master password that was in use when the file was exported.

Importing adds new notes and updates notes that were edited or moved to another folder more recently in the file. Notes that were put in the trash on the other device go to the trash here too, unless they were edited after that. Nothing is deleted for good, and a note you deleted for good comes back if you import an export that still contains it.

## Importing from Joplin

In Joplin on a computer, choose File > Export all > JEX. Then click Import in CryptoNotes and pick the `.jex` file. On Android, create a vault first.

Notes keep their text, links, images, tags and dates, and notebooks become folders. To-dos become ordinary notes, and attached files other than images are left out. Notes in Joplin's trash are skipped.

You can import a newer export later. Notes you changed in Joplin since then are updated, unless you edited them more recently in CryptoNotes. Notes you moved to another notebook in Joplin move here too, unless you have already moved them in CryptoNotes. Tags you added in Joplin only come along if the note's text was edited as well.

A `.jex` file is not encrypted, so delete it when you are done.

CryptoNotes is a separate project and is not affiliated with Joplin.

## Where notes are stored

On Windows and Linux, the vault is in `.cryptonotes` in your user folder:

```
notes.enc.json    all notes
img/<name>.enc    one file per image
backups/          older copies of notes.enc.json
settings.json     settings, not encrypted
```

To back it up, copy the whole folder or use Export. On Android, the vault is in the app's private storage. Android's own backup may include it, still encrypted.

## Security

| | |
| --- | --- |
| Encryption | AES-256-GCM with a new random 12-byte IV every time |
| Key | scrypt from the master password, N=65536, r=8, p=2, 16-byte random salt |
| Password check | A known text encrypted with the key. The password is never stored. |
| Changing the password | New salt and key, and all notes, images and backups are re-encrypted |

The scrypt settings are one of the options recommended in the [OWASP Password Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html).

Note text is compressed before it is encrypted. An export is a zip file with the same layout as the vault folder. Note titles, text and tags are encrypted. The number of images, their sizes and the time each one was added (part of the file name) are visible.

Encryption protects the files on disk, not a device that is already compromised. Notes are readable in memory while the app is unlocked. Both apps lock themselves after 5 minutes of inactivity, or after the time you choose in the settings. By default the Windows and Linux app also locks when the computer is locked or goes to sleep. On Linux, a locked screen is noticed on desktops that report it to systemd, such as GNOME and KDE. On Android the key can stay in memory longer while the app is in the background, but you have to unlock it again when you return. A setting makes it lock as soon as you leave the app.

Fingerprint unlock is off until you turn it on, and needs Android 9. It saves the vault key on the phone, encrypted with a key in the Android Keystore that only works after a fingerprint was recognized. Anyone whose fingerprint is set up on the phone can then open the vault. It turns itself off when a fingerprint is added.

The Android app keeps your notes out of screenshots and the recent apps screen. You can turn this off in the settings. It also asks the keyboard not to learn from what you type in your notes.

Loading an image from a website tells that site your IP address and that the note was opened. Notes that contain such images show a button instead, and nothing is loaded until you press it.

On Windows and Linux, the page that shows the notes runs in Electron's sandbox. It has no access to files, Node.js or the key, and asks the main process for the few things it needs. HTML in a note is cleaned before it is shown, so it cannot run scripts or change the app.

The apps do not collect any data. The spell checker on Windows and Linux only uses what is already on the computer and does not download dictionaries. The Windows and Linux app keeps a log next to the vault, which is not encrypted. It holds start times, the version and error messages, not the text of notes.

To report a security problem, see [SECURITY.md](SECURITY.md).

## Known limitations

- There is no automatic sync. Moving notes is a manual export and import.
- From Joplin, only JEX exports can be imported, not RAW or Markdown.
- The Android preview does not show tables, SVG images or notes that Joplin saved as HTML.
- Only images can be attached to notes.

## Planned

This does not exist yet:

- Self-hosted sync between your devices, which also works on a local network without a public IP address

## Project layout

```
main.js       Electron main process: window, tray, menus, locking
vault.js      unlocked vault: answers the requests of the user interface
preload.js    the list of those requests
renderer.js   user interface
store.js      vault file format, encryption and backups
settings.js   settings on this computer
joplin.js     import and export
icon.ico      Windows icon, drawn from icon.svg
icon.png      the same for Linux
android/      Android app
```

## License

[MIT](LICENSE)
