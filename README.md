# Luna Explorer

An Android file manager for local storage, document providers, SMB shares, FTP/SFTP servers and Backblaze B2 buckets, built with Kotlin and Jetpack Compose.

Supports Android 8.0 (API 26) and later. Luna is in active development.


## Why Luna?

I've enjoyed Android file managers since the ES File Explorer days back in the 2010s, before switching to Solid Explorer and eventually MiXplorer. As privacy and open source software are important to me, however, I wanted an open source option with similar power and breadth of features as some of these more established options. I also wanted to be able to invest more into the features that I use most often and otherwise shape it around my workflows. Luna grew out of that need, and I hope others find it useful too.

Thanks to the developers of MiXplorer, Solid Explorer, Cx Explorer, the Fossify team, and developers of a huge number of other excellent file explorers for Android for their work and inspiration.

## AI Disclosure

I'm primarily a Python and Rust developer. I'm very new to Kotlin. I'm learning, but in the interim, Codex and Claude Code have contributed significantly to making this project possible.

## Features

- **Storage:** internal storage, removable drives, folders granted through Android's file picker, SMB 2/3 shares, FTP/FTPS and SFTP servers, and Backblaze B2 buckets.
- **Navigation:** tabs, bookmarks, breadcrumbs, search by name, size, date and the text inside files, list and grid layouts, and folder-specific sorting.
- **File operations:** queued copy and move, batch rename, drag and drop, conflict resolution, a recycle bin, and operation reports.
- **File vaults:** create and open local gocryptfs vaults, browse them in tabs, and transfer files between a vault and any writable storage.
- **Settings:** search for a control by name, or choose which settings to export and import.
- **Stored procedures:** saved sequences of file operations, Home and Sidebar bookmarks for quick runs, multiple sources, filename patterns, conditional steps, schedules, run history, and optional result notifications.
- **Archives:** browse and extract archives; create ZIP, TAR, GZIP and XZ archives, including encrypted ZIP files.
- **Viewers and editors:** images, PDF, EPUB, DOCX/PPTX previews, text and code editing with find and syntax highlighting, and a searchable hex viewer. In another app’s **Open with** menu, choose a Luna viewer to read an attachment or **Save with Luna** to keep a copy. Apps that use Android’s sound picker can offer **Luna sound picker** for alarms, ringtones and notifications. Configure these choices in **Settings → Open with Luna**.
- **Media:** audio and video playback, configurable video exit behavior, picture in picture, background play, track selection, external subtitles, embedded text subtitle viewing, playback speed, and subtitle appearance controls.
- **Terminal:** interactive SSH and local Android shells, terminal sessions alongside the browser, opening a shell in the current folder, and inserting selected file paths.
- **Tools:** storage analysis, duplicate detection, installed-app inspection, APK extraction, package installation, checksums and file metadata.
- **Appearance:** light and dark themes, accent colors, colorful icons, adjustable sizing, and a tablet sidebar.

## Build

Requirements:

- JDK 21 or 25.
- Android SDK Platform 37.0 and Build Tools 36.0.0.
- Android NDK 30.0.16248370, CMake 3.22.1, and Go 1.26.0 or newer for the local terminal PTY and the gocryptfs backend.
- Android Studio compatible with Android Gradle Plugin 9.4.0, or the Android command-line tools.

The Gradle wrapper is included. Set the SDK location through Android Studio, `ANDROID_HOME`, or an untracked `local.properties` file:

```properties
sdk.dir=/path/to/Android/Sdk
```

Build a debug APK:

```sh
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. On Windows, use `gradlew.bat`. No API keys, server setup or application account is required to build or use local storage.

For an optimized APK signed with your machine's debug key:

```sh
./gradlew :app:assembleRelease -PsignReleaseWithDebugKey=true
```

The test APK is written to `app/build/outputs/apk/release/app-release.apk`. Release builds are unsigned by default; see [release signing](CONTRIBUTING.md#release-signing) for distribution builds.

For signed APKs attached to draft GitHub Releases, follow the [GitHub release setup](CONTRIBUTING.md#github-releases).

## Storage access and compatibility

Luna can request all-files access for shared storage or use individual folders granted through Android's file picker. It does not require root access. Android's restrictions on other apps' private data and protected folders still apply.

If another app opens a PDF in Luna, choose **⋮ → Save as…** in the viewer to keep it. You can also select **Save with Luna** directly from Android’s **Open with** menu. Choose a destination and edit the filename before saving. A PDF named `attachment.tmp` is suggested as `attachment.pdf`. After you confirm, Luna keeps a verified copy of the incoming attachment in private storage while the save is queued or waiting for a filename conflict to be resolved. Luna removes that copy when the operation finishes or is cancelled.

In **Luna sound picker**, choose **Browse files…** to pick your own audio from Android’s file picker. **Use sound** saves a copy in the device’s shared `Alarms`, `Ringtones`, or `Notifications` folder so the app that requested it can play the sound later.

Android 11 and later close `Android/data` and `Android/obb` to file managers. With [Shizuku](https://shizuku.rikka.app/) installed and running, Luna can optionally browse and edit them through a small helper that Shizuku runs as the adb shell user (Settings, Storage access). The helper is part of Luna, runs only while Luna does, and touches nothing outside those folders.

Network passwords, SSH private keys and passphrases, and B2 application keys are stored encrypted using Android Keystore. Optional biometric or device-credential authentication controls access to the credential vault. Network thumbnails use a download budget set per provider, with a default of 25 MB per thumbnail. B2 folder listings are saved on the device and read again only on refresh; they can be cleared under Settings, Network, Backblaze B2.

FTP supports anonymous or password login, with plain FTP or explicit/implicit TLS. SFTP supports passwords and imported SSH private keys, including encrypted keys; approve the server’s SHA-256 host-key fingerprint when adding a connection under Settings → Network. Both providers support uploads, downloads, folder creation, rename, move, delete and existing-file replacement. Replacements keep the previous file under a backup name until the verified copy is published. FTP/FTPS asks for confirmation before overwriting or merging: FTP checks for name conflicts before uploading or renaming, but cannot prevent concurrent server changes between that check and the command.

Open **Terminal** from Home or the folder menu for a local shell or an SSH session. SSH accounts share SFTP's saved credentials and trusted host keys; add or edit them under Settings → Network → SSH. Testing an account there checks SSH authentication without requiring an SFTP subsystem. A plain SSH session starts the server's normal shell and does not use the account's file-browser root.

**Open terminal here** starts in the current local or SFTP folder. **Files** returns to the browser with the session still open; open Terminal again to resume. Select files and choose Open terminal here to make **Insert paths** available, or use **Insert cd** to prepare a folder change. These insert shell-quoted text without pressing Enter. Folder launches require a POSIX `sh` on the server and then open the configured login shell; control characters in inserted paths use dollar-single-quote syntax, supported by Bash, Zsh and Android's shell. An SFTP server using a separate chroot namespace may expose paths its SSH shell cannot open.

The terminal supports full-screen programs, colors, scrollback, selection and clipboard paste, hardware keyboards, and an extra-key row with Ctrl, Esc, Tab, arrows and function keys. Active sessions use a foreground service while you switch apps; its notification returns to the terminal or disconnects it. Closing the terminal or removing Luna from Recents disconnects the session. Remote tmux or screen can keep server-side work alive across a disconnect.

**Keyboard** opens the keyboard explicitly. **Tap for keyboard** controls whether tapping terminal space opens it, and **No suggestions** disables keyboard suggestions and corrections by default. Both settings are also under Settings → Terminal and are included in settings export and import.

The local shell shows the full working directory above a separate `$ ` prompt, keeping command editing consistent from the first prompt onward.

The local shell runs `/system/bin/sh` as Luna's app user, with the tools Android supplies. It has Luna's storage permissions, not root or Shizuku privileges, and is not a Linux distribution. Commands entered in either shell execute directly; they do not use Luna's operation queue, verification or recycle bin. Returning to files refreshes the listing.

File-operation capabilities depend on the storage provider. Copies are verified before completion; interrupted operations and cleanup failures are reported. Atomicity and recovery guarantees depend on the provider and filesystem.

### gocryptfs vaults

Open the local folder containing `gocryptfs.conf` and choose **Folder actions → gocryptfs vault…** to unlock it. The same action offers to create a vault in an empty, writable local folder. Hidden files count when checking whether the folder is empty. The encrypted folder must be directly accessible to Luna. An unlocked vault appears in Locations. Its tab, path bar and built-in viewers show a lock or a **Vault** label.

From inside a vault, choose **Folder actions → Bookmark vault** to add its root to the sidebar or Home. Opening an unlocked vault through its bookmark or **gocryptfs vault…** takes you straight to its contents. Choose **Go to vault directory** from the bookmark’s three-dot menu to browse the encrypted files on local storage. The bookmark stores its label and the encrypted folder’s local path. **Vault configuration** opens a read-only copy of the `gocryptfs.conf` that Luna used to unlock the vault.

Select **Save password** when creating or unlocking a vault to protect its password with the same Android authentication used for SMB credentials. **Use saved password** asks for a fingerprint, strong face recognition or the device screen lock each time. Use **Forget saved password** for one vault, or **Settings → Vaults → Forget saved vault passwords** to clear them all. Discarding the shared credential vault under **Settings → Network** clears both network credentials and saved file vault passwords.

**Settings → Export and import → Export → Vaults** includes the background lock timeout, thumbnail limits and screenshot setting. **Saved vault passwords** is unchecked by default. Selecting it requires device authentication and writes the passwords in cleartext to the settings file. Importing those passwords requires authentication and encrypts them with the receiving device’s key. Each restored password works with the same encrypted folder path and vault configuration. After moving a vault or changing its configuration, enter the password and save it again.

Luna opens password-protected forward volumes using AES-GCM, AES-SIV or XChaCha20-Poly1305. New volumes use AES-GCM and encrypted filenames. On storage that cannot publish a new name atomically, imports write to an exclusively created destination and verify its contents before removing a source.

From a vault folder, choose **Folder actions → Import files and folders…**. Tap a folder name to browse it or its checkbox to import its whole tree. You can select items across folders and storage providers. The image button toggles thumbnails for this picker opening only. It starts with the browser’s setting and respects the source vault’s size limit. Choose **Copy** to keep the originals or **Move** to remove them after verification. For eligible local originals, **Overwrite then delete** starts selected on a move. Overwriting makes recovery harder. Thumbnails, backups, and other copies may remain.

To move files or folders directly between vaults, unlock both, select the items in the source vault, then choose **More → Move to vault…** and pick a destination folder. Luna writes the files into the destination vault and verifies them before removing the originals. Copy, Move, Paste and drag-and-drop also work across vault boundaries. Deleting a vault item bypasses Luna’s recycle bin. The transfer and deletion warnings each have a session-only dismissal.

Images, audio and video are read directly from the vault. **Settings → Vaults → Vault thumbnails** sets the default maximum source file size for in-memory previews. Under **Per-vault thumbnail limits**, choose a vault to use the global setting, turn previews off, or enter a custom limit in MB. The same controls are available inside the vault under **Folder actions → Vault thumbnails**. The override follows the vault when its folder moves. Changing its configuration makes it use the global setting again. The general **Thumbnails** switch is in **Settings → Files and folders**. Viewers that require a plaintext file on disk and direct **Open with** handoffs are unavailable for vault entries.

To share a decrypted file, select it and choose **Share**, or use **Share** in its viewer. Luna asks before opening the Android share menu. The menu can read the filename and file contents for a preview before you choose a recipient. Luna streams the file through a read-only URI that expires after two minutes without an open reader. Locking the vault revokes the stream. A recipient can keep any data it has already read. You can skip the share warning for the current session.

Vault exports to Backblaze B2 encrypt their upload cache with a key held in memory. To export vault files to a ZIP, create an archive. Editing an already-open ZIP requires a plaintext working copy. An export that has already published a file outside the vault stays there after the vault locks.

**Settings → Vaults → Block screenshots in vaults** is on by default. Android’s task switcher can preview an ordinary folder while a vault is open in another tab. Luna conceals protected vault views in the task switcher. Inside a vault, choose **Folder actions → Allow screenshots temporarily**. The folder and viewer headers show **Screenshots allowed** while the current window permits capture. Vault video frames stay hidden in captures even when the player controls are visible. Protection resumes when you leave the vault, lock it, send Luna to the background, or choose **Block screenshots again**. Vault password entry always blocks screenshots. Text selection in vaults uses an in-memory clipboard that clears when the vault locks. Android's active keyboard and enabled accessibility tools can still read text you edit. Luna asks the keyboard to disable personalized learning.

The backing directory reveals its layout and file sizes. An existing volume created with `PlaintextNames` also exposes filenames. Someone with write access to the backing directory can delete or roll back ciphertext. [gocryptfs threat model](https://nuetzlich.net/gocryptfs/threat_model/)

Choose **Lock vault** in Folder actions to close it immediately. The background lock timeout defaults to five minutes and can be changed in **Settings → Vaults**. Zero locks as soon as Luna goes into the background. Returning before expiry keeps the vault open. Expiry interrupts vault operations. Allow notifications to receive the lock notice while using another app. Android can delay delivery while the device sleeps. Unlock again to inspect any completed files or staging objects before starting another operation.

**Overwrite then delete** is also available when deleting eligible local files outside a vault. It overwrites the accessible file contents before removing the name. Flash wear leveling, filesystem snapshots and backups can retain older copies.

Stored procedures is available from Home, the sidebar and Settings. Save ordered copy, move, permanent delete, rename, create-folder, create-archive and extract-archive actions. Steps can be reordered or cloned and edited independently. Sources can be specific files or folders, or folder contents matched by `*` and `?`, optionally including subfolders. Each step resolves its locations when it runs, so later steps can use folders created by earlier ones. Destinations can create missing subfolders automatically. Archive passwords are not stored in procedures.

Enable **Ignore missing sources** on a step to continue with the sources that exist. Missing destinations and access or network failures still fail the step. If all sources are missing, the step succeeds with no completed items.

Names, child paths and source patterns accept `{date}` (`yyyy-MM-dd`), `{time}` (`HH-mm-ss`) and `{datetime}` (`yyyy-MM-dd_HH-mm-ss`). All steps use the same device-local date and time captured when the run starts. Double the braces for a literal token, such as `{{date}}`; other tokens stay as typed. For example, to move a folder's contents into a dated backup, select that folder with pattern `*` and kind **Files and folders**, use destination `/Backups/{datetime}`, and enable **Create missing folders**.

Each step can run unconditionally or when all or any of its conditions match earlier steps: succeeded, failed, skipped, completed items or no completed items. Conditions can reference any earlier step, and a conditional Stop action can end the run. Steps stop on failure by default; choose Continue to allow later steps to handle a failure. Completed changes remain, and a run with failures is still reported as failed even if later steps succeed. Item counts cover successful primary file actions, excluding automatic destination creation. A source pattern with no matches completes without changing anything; a step skipped by its conditions is reported separately.

Procedures run manually or on once, interval, daily or weekly schedules. Scheduling uses WorkManager without alarm permissions: due times are approximate, checked every 15 minutes, and Android can delay background work further. Runs never overlap for the same procedure. An unsuccessful or interrupted run pauses automatic execution until a manual run succeeds. History, cancellation and reports are available in the procedures page and operation queue. Success and failure notifications can be enabled separately. Procedures and their notification and schedule settings are included in settings exports; imported schedules start disabled. Scheduled runs use the same storage providers as the browser, including Shizuku when enabled and connected; network access still needs available credentials.

Media playback uses Android's codecs, so supported formats vary by device. Office documents are reading previews and may differ from their original layout. In a PDF, use **Find** to highlight and step through matches in its text layer. PDF Find uses Android 15 or later, or Android 12–14 with SDK Extension 13 or later. PDF text selection requires Android 15 or later. Legacy DOC/PPT files, protected Office documents and DRM-protected EPUBs require another app. The interface is currently available in English.

In the video player, **More → Cut video** saves a portion as a new MP4. The **Cut** tab has a range slider and precise time fields. Play or scrub to a scene, step backward or forward by a frame, and use **Set start / Set end** to mark it. **Preview** plays the selected range. The **Export** tab holds the name and subtitle options; **Save to…** chooses the destination shown beside it. Playback and marking controls remain visible beside the tabs in landscape. Frame stepping uses presentation timestamps; the first step in some containers may need to scan the file. The clip uses the selected audio track, including **Off**. Saving uses the operation queue's normal verification and conflict handling.

**No subtitles** copies the compressed video and audio without re-encoding and leaves subtitles out. MP4 edit lists hide frames before the chosen start; players that ignore edit lists may start at the preceding keyframe. Those earlier frames remain in the file, and the end is limited to encoded-frame boundaries. Codecs that cannot be copied into MP4 fail without silently reducing quality.

**Burn in subtitles** renders the selected embedded or external subtitle track with its timing and appearance, and re-encodes the video. This may reduce quality; audio remains unchanged. Device codec support applies, and unsupported subtitle layouts are reported. Subtitle preparation and rendering show separate progress; Cancel returns to the editor with the cut settings intact. Keep the clip screen open while rendering; closing it or recreating the Activity cancels rendering. Once queued, saving can finish after leaving the viewer.

Leaving a video with Home or app switching uses picture in picture by default. Settings → Video player also offers Background play and Off; the player provides both actions directly and gesture switches under More → Gestures. Back/Close stops playback. Audio background play defaults on and can be changed in the player or Settings → Audio player.

## Development

| Location | Responsibility |
| --- | --- |
| `core/` | Storage contracts, file operations, archive handling and portable algorithms |
| `app/` | Android storage adapters, persistence, background work and Compose UI |
| `core/src/testFixtures/` | Shared storage-provider contract and test providers |
| `.github/workflows/` | Automated tests, lint and build verification |

`AppGraph` wires the application's dependencies. Storage adapters share provider contracts in `core`; file mutations pass through a persistent queue and an engine that stages, verifies and publishes their results. `BrowserViewModel` owns browser state and delegates file access, navigation and operations to focused collaborators.

Run the automated checks:

```sh
./gradlew :check :app:assembleRelease -PsignReleaseWithDebugKey=true
```

This runs core tests, Android JVM tests, source checks, Android lint and an optimized build with checks for reflective entry points after shrinking. Device tests run separately with `./gradlew :app:connectedDebugAndroidTest`.

See [CONTRIBUTING.md](CONTRIBUTING.md) for development conventions, testing and release signing. Report reproducible bugs and feature requests through [GitHub Issues](https://github.com/Andell4301/lunaexplorer/issues).

## License

Copyright (C) 2026 Luna Explorer contributors.

Luna Explorer is free software licensed under the **GNU General Public License, version 3 only** (`GPL-3.0-only`). You may redistribute and modify it under those terms. It is provided without warranty; see [LICENSE](LICENSE) for the full terms.

Third-party components retain their own licenses and notices, listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
