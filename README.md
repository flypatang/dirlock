# DirLock

An Android app that locks a folder with a password. Pick a folder, choose a password, and every
file in it is encrypted in place; unlock with the same password to get the files back.

No account, no network access, no ads. Android 8.0 (API 26) or newer.

## What "locked" means

Android does not let one app block other apps from reading a shared folder, so DirLock encrypts
the contents instead:

- Each file is replaced by an encrypted file with a random name (`<32 hex characters>.dlk`).
  File contents and file names are hidden.
- **Not hidden:** the names of sub-folders, the number of files, and their approximate sizes.
- A small `dirlock.key` file is written to the folder. It holds the folder's encryption key,
  itself encrypted with your password. **If you delete it, or forget the password, the files
  cannot be recovered.** There is no back door and no reset.
- Files copied into a locked folder later stay unencrypted until you choose
  **Lock remaining files**.
- A sub-folder that has its own `dirlock.key` is treated as a separately locked folder and is
  left alone.

## Using it

1. **Add folder** and pick a folder in the system picker. Android does not allow picking the
   storage root, `Download`, or `Android/data`; use a sub-folder.
2. **Lock**, enter a password twice (8 characters minimum).
3. **Unlock** with the password to restore the files.

Large folders take a while: every file is encrypted, read back and verified before the original
is removed. The work runs in a foreground service, so you can leave the app. If it is
interrupted (cancelled, phone restarted, storage removed), run the same action again and it
continues; no step removes a file before its replacement has been written and verified.

**Remove** only takes a folder off the app's list. It never changes files.

Keep a backup of anything you cannot afford to lose. This is a new app.

## How it works

| | |
|---|---|
| Password to key | PBKDF2-HMAC-SHA256, 600 000 iterations, 16-byte random salt |
| Folder key | random 256-bit key, wrapped with AES-256-GCM under the password key |
| Per-file key | HMAC-SHA256(folder key, label and 16-byte random file salt) |
| File contents | AES-256-GCM in 64 KiB chunks, counter nonces, final-chunk flag authenticated |
| File name | encrypted separately in the file header |

Truncating, reordering, extending or editing an encrypted file is detected at unlock; that file
is reported and left as it is, and the folder stays locked so nothing is lost.

Storage is reached through the Storage Access Framework, which needs no storage permission.
The storage must support renaming files (internal storage and SD cards do); DirLock checks
this before changing anything.

## Building

```
./gradlew :core:test            # format, crypto and crash-recovery tests (JVM)
./gradlew :app:assembleDebug    # debug APK in app/build/outputs/apk/debug/
./gradlew :app:connectedDebugAndroidTest   # needs a device or emulator
```

Needs JDK 21 and the Android SDK (platform 37, build-tools 36). `:core` is plain Kotlin/JVM
with no Android dependency; `:app` is the Compose UI and the Storage Access Framework adapter.

## Limits

- No password change yet.
- Signed release APKs are attached to the [GitHub Releases](https://github.com/flypatang/dirlock/releases)
  page. [RELEASING.md](RELEASING.md) explains how they are signed and how to check a download.
- Tested on emulators (Android 8 and 16) with internal storage. Cloud storage providers in the
  folder picker are untested and may be refused.
- A file edited by another app while it is being encrypted may lose that edit.

## Licence

MIT, see [LICENSE](LICENSE).
