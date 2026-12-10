# ncsync: two-way Nextcloud folder sync for Android

*Plan drafted 2026-11-27. Personal / F-Droid app. Works with any Nextcloud server the user names at setup. The spikes and manual tests run on May First's Nextcloud (share.mayfirst.org, Nextcloud 33.0.9), where Ko-op has an account. It's run by May First, not self-hosted, so we have no admin access.*

## Goal

Keep a set of folder pairs (phone folder ↔ Nextcloud folder) in two-way sync. Sync only when something changes, on either side, rather than on a timer. Handle a mix of small text files (such as an Obsidian vault) and large media.

Why build it: FolderSync works but is slow, because it rescans everything. The official Nextcloud app's two-way sync is reported to be unreliable (unverified; one report is that it misses local changes). Neither listens for server push.

## Servers

- **No server is assumed.** The user enters their server's address when setting up, and Login Flow v2 runs against that server. Nothing in the app hardcodes May First. Several accounts or servers can be added later, each folder pair belonging to one.
- **Detect, don't assume.** At sign-in, and again now and then, the app reads the server's capabilities and probes what it needs. It uses the fast path when one is there and falls back when it isn't:
  - no `notify_push`: rely on ETag checks (periodic, and on every local trigger)
  - `Depth:infinity` refused: run a parallel `Depth:1` walk
  - no `SEARCH`: re-list the parent folders
  - no bulk upload or chunked upload v2: plain `PUT`
- Manual tests run against share.mayfirst.org, in their own top-level folder `ncsync-test/`, away from `Notes` and other real data.

## What we know about the test server (May First's Nextcloud, share.mayfirst.org)

- **Client Push (`notify_push`) is running and works with an app password** (confirmed in spike 0a). Capabilities: types `files, activities, notifications`, websocket `wss://share.mayfirst.org/push/ws`, plus a `pre_auth` endpoint.
- Nextcloud 33, so we have chunked upload v2, the bulk upload endpoint, file IDs and folder ETag propagation.
- We can't install anything server-side. Everything has to work with what the server already runs, which is true of most hosted Nextcloud.

## Design

### Change detection: remote

1. **Push:** a WebSocket to `/push/ws`. Send the username, then the app password, then `listen notify_file_id`. Messages are `notify_file` (something changed for this user) or `notify_file_id [ids]` (these file IDs changed).
2. **ETag walk:** when a push message arrives, or when the socket isn't running, do `PROPFIND Depth:1` on each synced root and go down only into folders whose ETag changed. When nothing changed, that's one tiny request per root.
3. **File-ID lookup:** IDs from push that aren't in the state DB are resolved with one batched WebDAV `SEARCH` on `oc:fileid` (spike 0c). `Depth:infinity` works on May First and is the fast full listing. The sync-token REPORT does *not* work for files (415), so it's out.

### Change detection: local

- **Main idea, needs testing (spike 0b):** register a WorkManager / JobScheduler *content URI trigger* on `MediaStore.Files` (external). On Android 11+, file writes on shared storage go through the FUSE layer, which tells MediaProvider. If that holds for any file (not just media), Android wakes the app on local changes **without a foreground service**. That would be the battery-friendly path to instant local sync.
- **While live mode is on:** per-folder `FileObserver`s for low latency, debounced by about 2 seconds.
- **Always:** a cheap safety-net scan (mtime + size against the state database) on each sync run, plus a periodic WorkManager job (every 15 minutes or more).
- Permission: "All files access" (`MANAGE_EXTERNAL_STORAGE`). That's fine for F-Droid or sideloading.

### Run modes

- **Live:** a foreground service holds the push socket and the observers. It's on when the app is open, when charging, or by a toggle.
- **Idle:** no service. The content trigger handles local changes, and a periodic job does the remote ETag check. Push isn't heard while idle, so remote changes arrive within about 15 minutes. That's the trade-off.
- **Extras:** a quick-settings "sync now" tile and a persistent status notification in live mode.

### Sync engine (pure Kotlin, testable on the JVM)

- A three-way state record per file: path, file ID, ETag, mtime, size and an optional hash, as of the last sync. Each side is compared with that record, never with the other side directly.
- Each file pair is classified as one of: unchanged / local-only change / remote-only change / both changed / new / deleted / moved (matched by file ID on the remote side, by size+mtime+name on the local side).
- **Conflicts:**
  - Text files: three-way merge against a stored base copy.
  - Other files: keep both, as `name (conflict YYYY-MM-DD device).ext`.
  - Uploads use `If-Match: <etag>`, and a 412 response becomes a conflict.
- **Safety:**
  - Remote deletes go to Nextcloud's trash.
  - Local deletes move to an app trash folder for N days.
  - A mass-delete limit pauses the sync and asks before going ahead.
  - The first sync of a new folder pair is a dry run with a preview.

### Transfers

- Small files: the bulk upload endpoint (many files per request) and parallel requests (about 4–8).
- Large files: chunked upload v2 (`/remote.php/dav/uploads/…`), resumable after interruption. Downloads resume with HTTP Range into a temp file, then an atomic rename.
- Stream everything; never hold a whole file in memory.
- Don't hash large files by default. mtime + size + ETag is enough, with an optional hash setting per folder pair.
- Constraints per folder pair: Wi-Fi only, charging only, max file size, and ignore rules (see [Ignore rules](#ignore-rules)).

### Ignore rules

*Ko-op's decision, 2026-11-28.*

- **Nothing is hardcoded.** The app ships with no built-in ignore list. Every ignore rule is one the user chose. Files named in the spikes (`.obsidian/workspace*.json`, plugin `data.json`, `config/logs/`, `*.foldersync.old`, `.trash/`) are only examples of what a user might pick, never defaults.
- **Stored locally by default.** A new rule lives in the app's own database and affects only this device.
- **Optionally shared with other syncers**, chosen per rule:
  - `.ncsync_ignore` in the Nextcloud folder pair's root: a plain pattern file other ncsync installs read too.
  - The Nextcloud desktop client's ignore file, so the desktop client skips it as well. (Checked 2026-11-28 with desktop client 3.16.7: it reads a `.sync-exclude.lst` in any synced folder. Its patterns apply to that folder and the folders under it, in the same format as the global file. The file syncs to the server, so other clients get it too.)
- **A picker sorted by how often files change.** The app counts changes per path (from push messages, the content trigger and scans) in the state DB. The picker lists files and folders by edit frequency, most frequent first, with how often each changed recently. Tap one, choose the pattern (this file, this folder, this extension), and choose where to save the rule: this device, `.ncsync_ignore`, or the desktop client's ignore file.
- **Suggestions, never applied on their own** (*Ko-op's choice, 2026-11-28*). The picker also offers rules from what's in the pair (`IgnoreSuggestions.find`). For now there's one kind: a `.trash` folder, which Obsidian makes when its "Deleted files" setting is "Move to Obsidian trash". It's offered as that one folder, on this device. Until the user picks it, `.trash/` syncs like any other folder. Once picked, a note Obsidian moves there is gone from the vault, so it syncs as a delete and goes to Nextcloud's trash. Not yet handled: a `.trash/` that was already synced before the rule was picked.

### Stack

Kotlin, Jetpack Compose (UI), OkHttp (WebDAV + WebSocket), Room (state database), WorkManager, kotlinx.coroutines. Login uses Nextcloud Login Flow v2, so the app gets its own app password; we never type the main password. The app password is kept encrypted with an AES key made in the Android Keystore (not EncryptedSharedPreferences, which is deprecated), and left out of backups, so a restored phone signs in again (Ko-op's choice, session 8). Unit tests run on the JVM; server tests are run by hand with `ncsync-dev` against a test folder (see `docs/manual-tests.md`). No Docker server.

## Milestones

*One line each. The session-by-session write-ups, with the tests run and the reasons behind each decision, are in [HISTORY.md](HISTORY.md).*

0. **Spikes.** Done 2026-11-28. Push works with an app password; the MediaStore content trigger catches Obsidian's saves but not in-place edits; May First has no sync-token, so the design uses ETag walks and file-ID `SEARCH`. See [HISTORY.md, Spike results](HISTORY.md#spike-results).
1. **Sync engine core.** Done. State DB, classification, the action plan, dry runs.
2. **Transfers.** Done. Resumable downloads, `PUT` with `If-Match`, chunked upload v2, bulk upload for new small files, the executor, parallel transfers (4 at a time), local and server trash.
3. **Android shell.** Done. Login Flow v2, encrypted app password, a folder pair, all-files access, Sync now, the sync log.
4. **Triggers.** Done. Idle mode (content trigger plus a 15-minute job) and live mode (push in a foreground service, while the app is open, while charging, after a reboot). Targeted re-listing dropped (Ko-op's 3a).
5. **Conflicts and safety.** Done. Three-way text merge, conflict copies, `ncsync trash/`, the per-pair delete limits and the empty-folder pause, the "Sync stopped" notification.
6. **Polish.** In progress. Folder pickers, progress under Sync now, v0.1 and v0.2 released. Still to come: typing a path, a quick-settings tile, per-pair constraints, battery and data stats, the F-Droid build. Publishing: IzzyOnDroid first (request drafted, on hold), F-Droid main later, ideally reproducible. Licence GPL-3.0-or-later.

## Where things stand

*Updated 2026-12-10, in session 34. Each session updates this section; its full write-up goes in HISTORY.md.*

- **Releases.** v0.2 is out (2026-11-30). v0.3 is prepared (versionCode 3, the changelog) but not released: Ko-op and Claude run `scripts/release.sh --publish` together. The release key is in KeePassXC (`ncsync release key`).
- **Since v0.2, committed, not released:** whole-server pairs; the sync-log freeze fix; a run stops when the network goes and retries; a lock per pair; syncs run as a `dataSync` foreground worker; (a) HTTP 416 on resume restarts the download; (b) one waiting run per pair; (d) a cut-off download resumes once in the same run; (f) the date is set again after a download or merge replaces a file, with the "date fixed by hash" repair as the fallback; (c) a server name the phone can't store is skipped with a reason; "Copy run details" and one `Log.i` line per run.
- **Stable:** both devices ran overnight with 0 uploads, 0 kept both and 0 pauses (session 29), before the (c) and (f) fixes.
- **Session 34:** a `dev` build type (`town.kind.ncsync.dev`, "ncsync dev"): the release build, debuggable, signed with a shared dev key whose path and passwords come from `~/.gradle/gradle.properties` (`ncsync.dev.keystore`, `ncsync.dev.storePassword`) or `NCSYNC_DEV_*`; never in the repo. Release builds now leave out `Log.d` lines, paths and error messages in logcat (`Logs.kt`, 4a); debug and dev keep them.
- **Not yet seen on a device:** (a), (d), and session 33's (c), (f) and diagnostics. Development is on T16 now (`~/wrk/ncsync`); its adb key isn't paired with either device.

## Open questions

- Does the trigger catch in-place edits on older Android versions, or is that new? This only matters if the app is meant for other phones.

- Do May First's terms say anything about long-lived push connections or request rates? (Probably fine, since the desktop client uses push too.)
- Which folder pairs come first? A vault, a camera folder, documents?
- Should we use Nextcloud's GPL `android-library` or a small WebDAV client of our own? Leaning towards our own, since we need only a few endpoints and want control over streaming.
