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

**0. Spikes (prove the risky parts first)**
- 0a. Sign in to `/push/ws` with an app password and log events while editing files on the web.
  - Confirm `notify_file_id` works.
  - See how long the socket stays up on mobile data and in Doze (Android's deep-sleep mode).
- 0b. Content URI trigger on `MediaStore.Files`: does it fire when Obsidian saves a `.md` file? How quickly? When the app has been killed?
- 0c. Time the root-ETag `PROPFIND` and a full listing of a real folder pair. Test the sync-token REPORT on NC 33.

**1. Sync engine core.** State DB, classification, the action plan and dry-run output. Unit tests on the JVM, plus hand-run tests against a real server.
- *Status 2026-11-28:* `engine/` and `devcli/` built, 52 unit tests pass. First-sync dry run against `ncsync-test/` gave the expected plan. That run found a bug, now fixed: an unchanged root ETag rebuilt the server side from the sync records, which leave out unsynced files. The engine now keeps a separate index of the last full server listing. Second server run (session 4): after edits, a move and a delete on both sides, the plan was right: download the server edit, "move on phone" for the server-side rename (by file ID), upload again a file deleted on the server but edited on the phone, upload the new local file. The ETag-guided walk took 2 requests with nothing changed and 5 after one edit two folders deep, against 3 for a full listing, so it only pays off in larger trees. **Done.**

**2. Transfers.** Chunked upload v2, bulk upload, resumable downloads, If-Match.
- *Status 2026-11-28:* `Transfers` does resumable downloads (a part file, `Range` with `If-Range`, then an atomic rename), plain `PUT` with `If-Match` or `If-None-Match: *` (a 412 becomes a conflict), and chunked upload v2 that resumes after interruption. Hand-run write test on May First (`ncsync-dev write-test`, in `ncsync-test/write-test/`) passed: `If-None-Match: *` and `If-Match` on `PUT` give 412 as they should, `X-OC-Mtime` keeps the phone's mtime, a replace keeps the file ID, an 11 MiB chunked upload took about 12 s, and an interrupted download resumed in one request. Two findings: Nextcloud tests preconditions on the final chunked `MOVE` against the source, not the destination, so any `If-Match` or `If-None-Match` there gives 412. The `MOVE` now carries none, and the client checks the destination's ETag just before it, which leaves a short race window. `GET` sends no `OC-FileId`, so the listing's file ID is kept. - *Status 2026-11-28, session 5:* **bulk upload** and the **executor** are written and unit-tested against a fake server (79 tests pass). Not yet tried on the real server.
  - Bulk upload (`Transfers.uploadNew`): Nextcloud's bulk endpoint (read from its source, `apps/dav/lib/BulkUpload/`) takes a `multipart/related` POST with `X-File-Path`, `X-File-MD5`, `X-OC-Mtime` and `Content-Length` per part, and answers JSON per path. It ignores `If-Match` and `If-None-Match` and overwrites. So it's used only for **new** files under 1 MiB, up to 100 files or 10 MiB per request. Before each batch, one `Depth: 1` listing per target folder checks the paths are still free (a short race window, as with the chunked `MOVE`). Anything the reply doesn't confirm goes again by plain `PUT`, whose own precondition decides.
  - Executor (`Executor.run(plan)`): carries out the plan in order and writes the record after each action. Each action checks its side against what the plan saw, taken from the plan's own classification: `If-Match` on uploads and server deletes, mtime and size on the phone before a download, move or delete. Anything changed in between is reported as a conflict and left alone. Server deletes go to Nextcloud's trash. A folder delete carries the folder's ETag, so it fails if anything inside changed. Local deletes move to an app trash folder outside the pair, under the run's time. More than 50 file deletes (counting inside folders) pauses the run until the caller allows it. Conflicts are only reported (milestone 5). Transfers ran one at a time at first; see the parallel-transfers lines below.
  - **Hand-run `ncsync-dev sync-test` on May First (2026-11-28, run-20261128-193922):** bulk upload works. Five new files went up in 1 POST with none falling back to `PUT`, and the reply's ETags and file IDs match the listing. `MKCOL` sends `OC-FileId`. A server edit came down, a server file delete (`DELETE` with `If-Match`) went through, and the phone copy went to the app trash. **But a folder `DELETE` with the folder's own fresh ETag gives 412**, like the chunked `MOVE`: Nextcloud tests `If-Match` on a folder against something other than the listed ETag. So every server folder delete is a conflict for now. The "stale ETag is refused" check passed too, but only because every folder delete is refused, so it proves nothing. The trash-bin check failed. Either the folder was never deleted, or `nc:trashbin-original-location` has a different form from the one the test looks for. Not looked into yet.
  - *Session 6:* a folder delete now lists the folder again just before (`Depth: infinity`, or the `Depth: 1` walk) and goes ahead only if every entry matches its sync record (paths, kinds, file IDs, file ETags). The `DELETE` then carries no `If-Match`, which leaves a short race window, as with the chunked `MOVE`. File deletes keep `If-Match`. The chunked `MOVE`'s check now compares the file ID as well as the ETag. 84 unit tests pass.
  - **Second `sync-test` on May First (2026-11-28, run-20261128-195323): all checks passed.** The folder delete took 1 `PROPFIND` and 1 `DELETE`. A file added to a folder after the plan made its delete a conflict, with only the `PROPFIND` sent. Both deletes are in the trash bin. `nc:trashbin-original-location` is the path from the user's files with no leading slash (`ncsync-test/sync-test/run-…/gone`), as the test assumed, so the earlier trash failure was only the folder that was never deleted.
  - `Executor.emptyTrash(keepDays = 30)` removes local trash run folders older than N days, judged by the run time in the folder's name, and leaves anything else in the trash alone. 30 days matches Nextcloud's default trash retention; the app's settings will choose it. Not yet called from anywhere.
  - **Parallel transfers:** the executor runs the plan's transfers (downloads, uploads that replace a file, and the batch of new uploads as one task) `parallelism` at a time, 4 by default. Moves and folders finish before them, and deletes start only after all of them. A 401 still stops the run. The state store must be safe to use from several threads. Unit-tested against the fake server (87 tests pass), but not yet on May First. Within the batch of new uploads, large files and the `PUT` fallbacks still go one at a time.
  - *Session 7:* **new files join the pool too.** A file too big for the bulk endpoint is a task of its own, and each bulk batch is one task. The plain `PUT`s a batch leaves (when the bulk reply doesn't confirm a file) run in a second round after the rest, so no more than `parallelism` requests go at once. Unit-tested against the fake server (90 tests pass), including 12 new files with bulk off and a batch whose bulk request fails, both running 2–4 `PUT`s at once.
  - **`sync-test --many 30` on May First (2026-11-28, run-20261128-202345): all checks passed, and parallelism helps.** Each sync moved 30 small files down, 30 small files up (1 bulk `POST`) and 3 files of 1.5 MiB up (one `PUT` each). One at a time took 21.5 s; 4 at a time took 10.0 s, with 4 requests really in flight at once. That's one run each on a home connection, so the 2× is rough. The one-at-a-time sync also finished what the earlier section left (it deleted `keep/y.md` on the server and downloaded `keep/late.md`), three extra actions that barely change its time. That run's trash bin holds three items, not the two the closing line says. (The run before it, -202137, stopped at the new section's setup, a bug in the test, now fixed.)
  - *A side effect of the folder-delete check, agreed by Ko-op 2026-11-28:* a server folder holding files the app doesn't sync (no records) becomes a conflict instead of being deleted. That keeps files ncsync never knew about from going to the trash unseen. Third `sync-test` on May First (run-20261128-200000), with 4 at a time: all checks passed. Its syncs have only one or two transfers each, though, so it shows nothing broke rather than that parallel transfers help.

**3. Android shell.** Server address entry and Login Flow v2, folder-pair setup, the all-files permission, manual "sync now" and a sync log screen.
- *Status 2026-11-28, session 7:* **Login Flow v2** is in the engine (`LoginFlow`: `start`, `poll`, `await`) and unit-tested against a mock server (95 tests pass). The poll token goes only to the server the user typed; a poll endpoint on another host is refused. The User-Agent names the app in the user's "Devices & sessions" list. Not yet tried on May First, and there's no Android module yet (it would follow the probe: minSdk 30, package `town.kind.ncsync`, in this Gradle build).
- *Status 2026-11-28, session 8:* **Login Flow v2 works on May First** (`ncsync-dev login`: approved in the browser, and the new app password signed in). Each executor run now empties local trash folders older than `trashKeepDays` (30, Ko-op confirmed; the app's settings will set it). `ncsync-dev cleanup` cleared the test runs from `ncsync-test/` and their trash items (8 folders, 18 trash items). Still no Android module.
- *Status 2026-11-28, session 9:* **`:app` module started** (Compose, package `town.kind.ncsync`, minSdk 30, in this Gradle build). One screen: server address, then Login Flow v2 (the browser opens the login page; the app polls, checks the new app password with `ServerProbe`, then keeps it). `CredentialStore` encrypts the app password with AES-GCM under a key made in the Android Keystore, in `noBackupFilesDir`; the manifest turns off backups and device transfer, so a new phone signs in again. Sign-out forgets the account on the phone only (the app password stays on the server until revoked). `LoginFlow.Approved.appPassword` is now public, for the store. **Signed in on the phone against May First.** While the browser is in front, Android blocks the app's network (the poll gets `UnknownHostException`), so a network error during polling is now a missed poll, retried until the token runs out. 
- *Session 9, later:* **folder pair, all-files access, "sync now" and a sync log, and the first sync on the phone.** One pair (phone folder ⇄ server folder; the server folder is made if only its last part is missing). `RoomStateStore` keeps the engine's records, remote index and change counts in Room. "Sync now" queues a WorkManager job (`SyncWorker`), which writes a log row for every run, failed or not; the mass-delete pause offers "Run it anyway". Local trash is in the app's private storage for now. The first run on the phone failed: Android's XML parser rejects `FEATURE_SECURE_PROCESSING`, so the engine now tries each hardening feature and skips it where unsupported, and refuses every external entity through an entity resolver (whether Android's parser limits entity expansion isn't checked). Then `/storage/emulated/0/ncsync-test` ⇄ `ncsync-test/phone` on May First: first run 3 done (1 folder, 2 uploads), second run nothing to do, 3 records kept. Oddity: the run summary says "0 already in sync" when 3 are.

**4. Triggers.** Idle mode (content trigger + periodic job), then live mode (foreground service, push, observers).

- *Status 2026-11-28, session 9:* **idle mode works on the phone.** `ChangeWorker` is a one-shot WorkManager content-URI trigger on `MediaStore.Files` (5 s quiet, 30 s at most) that queues a sync only when a changed path is inside the pair's folder, then re-arms itself. `PeriodicWorker` queues a sync every 15 minutes. Neither syncs on its own: `SyncWorker.syncNow` keeps one sync per pair (a waiting one absorbs new changes; a running one gets one queued behind it). Tried with the test pair: a change elsewhere on storage was filtered out, and five edits in a row each synced within about a second of the trigger, one of them a move. A sync that ran while Android still blocked the app's network failed with `UnknownHostException`; network errors now retry with WorkManager's backoff (up to 5 tries). The app's own downloads re-trigger one empty sync. Live mode is below.
- *Session 9, later:* **live mode works on the phone.** `PushClient` in the engine (OkHttp WebSocket: login name, app password, `listen notify_file_id`; reconnects with backoff from 2 s to 5 min, and a reconnect counts as a change; a refused sign-in stops it), with 4 unit tests (100 pass). Writing them found that a close started by the server was never finished, so the client never reconnected; fixed. `LiveService` is a `specialUse` foreground service (not `dataSync`, which Android 15+ cuts off after 6 hours a day), switched by a "Live mode" toggle; each push message queues the pair's one sync. Tried on May First: an edit on the web reached the phone by push. Not yet: live mode on while charging or with the app open (only the toggle so far), coming back after a reboot, targeted re-listing of the folders named in a message, and skipping our own uploads' echoes.
- *Session 10:* live mode now also runs **while the app is on screen** (`MainActivity` start/stop; a rotation doesn't count), and **comes back after a reboot or an app update** when the toggle is on (`BootReceiver`, `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`; the update case seen working on the phone). **The content trigger skips our own downloads' echoes:** a changed path whose file still matches its record (mtime and size; a folder that exists) doesn't queue a sync on its own; a vanished row (a delete, or a move's old half) still does. The run summary's "already in sync" now counts unchanged items too (101 tests). Charging: Android 12+ won't start a foreground service from the background on a charger broadcast (and `ACTION_POWER_CONNECTED` can't be in the manifest), so a **"Live while charging"** switch (Ko-op's choice 1a) arms `ChargingWorker`, a WorkManager job with the charging constraint, which starts the service. That's allowed only once ncsync is exempt from battery optimisation, which the switch asks for. The running service hears the unplug and re-arms the job. Built and installed, **not yet tried on the phone.** The push echo of our uploads stays as one cheap sync (Ko-op's choice 2a). Targeted re-listing: tradeoffs given, Ko-op to decide (Claude's pick: drop it; the ETag walk is close, and a partial listing risks reading unlisted files as deleted).
- *Sessions 11–12 (2026-11-29):* fixed a crash when turning live mode off (connection cleanup on the main thread), the switches not saving, the notification resetting its status, and live mode keeping a revoked app password. **Tried on the phone:** "Live while charging" starts live mode from the background about 16 minutes after plugging into a wall charger. That wait is Android's own: it tells jobs the phone is charging only after about 15 minutes on the charger (the app on screen hears at once). Ko-op accepted the wait, so there's no 15-minute fallback. A slow USB port (500 mA) never counts as charging. **The download echo is now skipped:** a download's `.ncsync-part` files fired the trigger and read as deletes; part files now count as echoes, and a vanished row counts only if a synced file is missing from disk. **After a reboot,** `BootReceiver` brings live mode back about 80 seconds after the first unlock (Android hands `BOOT_COMPLETED` to apps one at a time). Targeted re-listing of the folders a push message names: **dropped for now** (Ko-op's choice 3a); the ETag walk stays.

**5. Conflicts and safety.** Text merge, conflict copies, trash, the mass-delete limit.
- *Design agreed 2026-11-29, session 13 (Ko-op: 1a 2a 3a 4a 5a 6a).* The rule behind all of it: when in doubt, both versions stay on disk; never a silent overwrite.
  - **Base copies (1a).** After each sync, the engine keeps a copy of each synced text file (`.md`, `.txt` and other text types, up to 1 MiB) in the app's private storage, as the base for a three-way merge. Files without a base (too big, binary, or synced before this) go straight to a conflict copy.
  - **Merge (2a).** On an edit on both sides, if both sides now hold the same content, the path is recorded as synced. Otherwise a line-based three-way merge (java-diff-utils, Apache-2.0, for the diffs; the three-way step is ours) runs against the base. If the edits touch different lines, the merged file is written on both sides, with `If-Match` on the upload and an mtime/size check on the phone. If they overlap, it becomes a conflict copy. No conflict markers are ever written into a file. Edge cases to test: empty base, edits at the start and end, CRLF vs LF, a missing final newline.
  - **Conflict copies (3a, 4a).** The server's version keeps the name. The phone's version becomes `name (conflicted copy YYYY-MM-DD HHMMSS).ext` (Nextcloud desktop's convention) and is uploaded too, so it's on both sides.
  - **Other kinds (5a).** New on both sides with different content: a conflict copy as above, with no merge (no base). A file on one side and a folder on the other: the folder keeps the name, and the file becomes a conflicted copy beside it.
  - **What the user sees (6a).** A notification ("1 conflict: both versions kept") and the paths in the sync log. No in-app resolver in the MVP (a "keep phone / keep server / keep both" list could come in milestone 6).
  - **Safety (6a).** Local trash moves from private storage (erased on uninstall) to a visible `ncsync trash/` folder in the phone's storage, outside the pair. A run pauses if either side's folder is empty or missing while records exist (an unmounted card, a wiped folder). The mass-delete pause triggers at more than N files **or** more than a share of the pair's files. **Both limits can be set per pair** in the app's settings (defaults 50 files and one third; either can be turned off), as can the trash's keep-days (30).

- *Session 14 (2026-11-29): built (tried on the phone in session 15, below).* Engine: `TextMerge` (diff3 on lines that keep their own endings; edits that share a line, or an insertion meeting another edit, are a conflict unless identical; adjacent lines merge), `BaseStore` (a base is used only when its record's fingerprint still matches, so a stale base can't make a side look unchanged), `Action.Merge` and `Action.KeepBoth` (the rename is the only decision; everything after it is ordinary sync, so a run cut short is finished by the next), `DeleteLimits` and the empty-side guard as `RunPause`. Ko-op's choices: the share limit counts only once 10 or more files would go (1a); the empty-folder pause offers "Run it anyway" (2a). App: the Safety settings per pair, the "Conflicts" notification, resolutions in the run log, `ncsync trash/` at the storage root (old private trash copied over, a source removed only when its bytes match). 196 unit tests pass. Still to do: a notification when a background run pauses (Ko-op's 3a; today a pause shows only in the app), and the phone tests.
- *Session 15 (2026-11-29): tried on the phone; all checks passed.* New first: a **notification when a background run stops** (either delete limit, the empty-folder guard, or a missing phone folder; one per pair, updated in place, posted once per kind of stop and cleared by the next run that isn't stopped; its tap opens the app, where "Run it anyway" is; a missing folder isn't a pause, so it has no "Run it anyway"). Before, a missing phone folder never reached the guard: the worker stopped earlier with a failure and told nobody. On the Pixel 8, against `ncsync-test/phone` (server edits made through the desktop client's copy): the Room migration 1→2 kept the pair, all 348 runs and 13 records, and the Safety settings show with their defaults. Edits on separate lines of one file on both sides merged on both sides. Edits on the same line gave `m5-conflict (conflicted copy 2026-11-29 182301).md` beside the server's version, and the Conflicts notification. A phone file against a server folder of the same name: the folder kept the name, the file became a conflicted copy. Renaming the phone folder away gave the new "Sync stopped" notification; emptying it paused ("the phone folder is empty but 15 files were synced"), offered "Run it anyway", and deleted nothing on the server. Limits of 3 files and 20%: 4 server deletes paused a live-triggered run with a notification, then "Run it anyway" moved the 4 phone files into `ncsync trash/2026-11-29T233256/`; 11 phone deletes out of 46 synced files paused on the share, then went through to the server. Found, not fixed: (1) the run summary counts a kept-both as a merge ("2 merge(s), 0 kept both" with one of each), since it summarises the plan; (2) the desktop Nextcloud client didn't download ncsync's conflicted copies, most likely because their names match its own conflict pattern, so someone who also uses the desktop client won't see them there; (3) trash run folders are named in UTC, not local time. **Done** for the phone checks. Ko-op's calls on these: (1) fix it, next session; (2) out of scope: ncsync doesn't design around how the desktop client treats conflict copies, a distraction from the MVP; (3) fine as it is.
- *Session 16 (2026-11-29): the summary miscount fixed.* After a run, the summary now counts merges and kept-both copies from what the executor did (`RunReport.resolved`), not from the plan, and a "same on both sides" result counts as already in sync. A dry run, with no report, says "N merge(s) to try, N to keep both". New engine test (197 passing); debug build made. On the phone, one run with edits on separate lines of `m5-merge.md` and on the same line of `m5-conflict.md` said "1 merge(s), 1 kept both", with `m5-conflict (conflicted copy 2026-11-29 184725).md` beside it. **Done.** (The run started on its own, from the phone edits, before Sync now was tapped.)

**6. Polish.** **First, an easy first run (Ko-op's priority, 2026-11-29).** Today both folders are typed in as paths. Instead, a folder picker for each side: one that lists the server's folders (a WebDAV `PROPFIND` with depth 1, a level at a time) and one that lists the phone's (with all-files access, plain directory listings from the storage root), with a way to make a new folder in either. The details are still to design: the order of the first-run steps (sign in, all files access, pick folders), and whether the all-files-access step needs more help on screen. 
  - *Session 17 (2026-11-29): folder pickers built and tried on the phone.* Ko-op's choices: our own picker for both sides rather than Android's (1b), one full-screen picker per side with files shown greyed out (2a), and today's order of steps (3a). `FolderPicker.kt` has a `FolderSource` per side: `PhoneFolders` (plain file listings from shared storage) and `ServerFolders` (`WebDav.list`, a level at a time, rooted at the user's files). Breadcrumbs, Back goes up a level, hidden entries are left out, **New folder** refuses "/" and names already taken, and the root can't be picked on either side. The setup screen shows "On the phone" and "On the server" with **Choose**/**Change**, and **Start syncing**. Debug builds now install next to a release (`town.kind.ncsync.debug`, "ncsync debug"), with their own sign-in and data. On the Pixel 8, in ncsync debug: both pickers listed their sides, a duplicate name was refused, `ncsync-test/picker-test` was made on both sides from the pickers, the pair saved, and a file added on the phone was uploaded by the next run. Not done yet: a way to type a path for those who'd rather; the all-files-access step's wording.
  - *Session 18 (2026-11-29): the README's setup steps describe the pickers; a sync shows its progress.* Under **Sync now**, the pair screen names the step a running sync is on (checking the server, looking through the phone folder, listing the server folder, working out what changed) with a moving bar, then "Syncing N of M: name" with a filling bar as actions finish. The `Executor` takes a `progress` callback; `SyncWorker` passes it on through WorkManager's `setProgress`, and a queued run shows "Waiting to start". Tried on the Pixel 8 in ncsync debug with 2 × 40 files of 200 KB in `ncsync-test/progress-test`: the steps showed, the bar drew, and every file uploaded. A bulk batch (up to 100 files or 10 MB) counts only when it finishes, so while one is out the step reads "Sending N files together" (`batchStarted`); tried with 40 more files, which showed it and all uploaded.
  - *Session 19 (2026-11-30): ready for v0.2.* The all-files-access step now says where ncsync reads and writes (the folder you pick, and "ncsync trash" at the top of the phone's storage) and what to switch on next ("Allow access to manage all files"). `versionCode` 2, `versionName` "0.2"; `changelogs/2.txt`; "Limits of this first version" became "Limits for now" in the store description; two new screenshots (the phone picker, and Sync now mid-run). Typing a path waits until after v0.2.
  Then the rest: quick-settings tile, per-pair constraints, battery and data stats, F-Droid build. Publishing: after the MVP (milestone 5), on IzzyOnDroid first. The licence is GPL-3.0-or-later. A paid Google Play listing is possible later; all-files access needs Google's approval there.
- *Session 16 (2026-11-29): release prep.* The release key is in KeePassXC (entry `ncsync release key`; certificate SHA-256 `1e057d0927372f8fc5b0f571f81821bff2f00ba9f9a06a0382b60b1be3bd6462`). `scripts/release.sh` builds, signs and checks the APK locally, so the key never goes to CI. With `--publish`, it also tags and makes the GitHub release. The dependency-info block is off. README and fastlane metadata are in.
- *Session 17 (2026-11-29): **v0.1 released.*** https://github.com/kindrowboat/ncsync/releases/tag/v0.1, with `ncsync-v0.1.apk` (22 MB, signed with the key above). IzzyOnDroid's policy: APKs up to 30 MB; the tag must match versionName or versionCode (`v0.1` = `0.1`); the request form asks how AI was used. Nothing in their written policy covers all-files access or the battery exemption, so the request explains both. The inclusion request (Codeberg, `IzzyOnDroid/repodata`, "App inclusion request" template) is drafted and waits on Ko-op. F-Droid main comes later, ideally as a reproducible build so both stores share one signature.
- *Session 20 (2026-11-30): **v0.2 released.*** https://github.com/kindrowboat/ncsync/releases/tag/v0.2, with `ncsync-v0.2.apk` (22 MB, sha256 `c6d1d38a8bf001bfb3c5591256073d7e7f11fd3b3e81a3ab674bd78197807620`, signed with the same key as v0.1). It adds the folder pickers, the progress under Sync now and the clearer all-files step. The IzzyOnDroid request is still on hold.

## Spike results

### 0a: push socket (2026-11-27, desktop, spikes/push_probe.py)

Ko-op edited files first. Then Claude made timed changes in a synced test folder, through the desktop client: create, edit, nested create, rename, a burst of 20 files, an 8 MB file, a file delete and a folder delete. Every change produced a `notify_file_id` message.

- **Latency:** messages arrived about 3–25 s after the local write, and that includes the desktop client's upload. They come in steps of about 21 s, so the server seems to batch them. Expect remote changes to show up within roughly 20 s.
- **Batching:** the 20-file burst came as one message with all 20 new IDs. Good.
- **Ancestors included:** each message lists the changed item plus its parent folders (the test folder, `hands`, and what looks like the root), because folder ETags change too. Repeated ancestors are sometimes left out.
- **Renames keep the file ID.** The rename message carried the same ID as the original file, so moves can be detected by ID.
- **Deletes report only the parent folder's ID, never the deleted item's.** Deleting `sub/b.md` sent the `sub` folder's ID, and deleting the whole folder sent only its ancestors. So on any message the app has to re-list the folders named in it (`PROPFIND Depth:1`) and compare with the state DB, not just fetch the listed IDs.
- **Our own uploads will echo back.** The app has to recognise its own changes (matching ETag/file ID after an upload) and skip them.
- **Connection:** one connection, with server pings answered, stayed up for the whole test (about 11 min) with no drop. Longer sessions and mobile/Doze are still untested.
- Which ID is which folder was worked out from the timing and order, not looked up on the server.

**Design consequence:** on a push message, look up each ID in the state DB, re-list the known folders among them (`Depth:1`) and diff. Unknown IDs are new items, found through their parent's listing. A full ETag walk is only needed after reconnecting, when messages may have been missed.

### 0b: local change trigger (2026-11-28, emulator, Android 16 / API 36, spikes/trigger-probe)

The probe app registers a one-shot JobScheduler content-URI trigger on `MediaStore.Files` (external, with descendants), logs every wake, and re-arms. It has all-files access. Timed changes were made by `adb shell` (spikes/trigger_test.sh) and then by an ordinary app (the probe writing through `java.io.File`). Both gave the same results.

| Change | Woke the app? | Delay |
|---|---|---|
| Create file (`.md`, `.txt`, `.jpg`, 20 MB `.bin`) | yes | 0.1–0.5 s |
| Atomic save (write `.x.tmp`, rename over `x`) | yes (target + gone tmp) | ~0.5 s |
| Rename | yes, same MediaStore row ID, new path | ~0.1 s |
| Delete file / delete folder tree | yes ("row gone" per file) | ~0.1 s |
| File in hidden `.obsidian/` folder: create | yes | ~0.1 s |
| **Edit an existing file in place** (append, overwrite, `touch`), any type, including `.jpg`, from adb *or* from an app | **no** | — |
| `mkdir` on its own | no (folders show up when a file is created in them) | — |
| Burst of 50 files | yes, all 50, split over 2 jobs | < 1 s |
| App process killed beforehand | yes. Android cold-started the process to run the job | ~0.25 s |
| Forced Doze | deferred until Doze ended (about 23 s later here). On a real phone, expect it to wait for the next maintenance window | — |
| App in the "rare" standby bucket | yes | ~5 s |

Other notes:
- MediaStore's `date_modified` and `size` read as 0 for these files, so the app has to `stat` files itself and not trust MediaStore metadata.
- The app's own writes trigger it too, so it has to ignore its own echoes (as with push).
- Each job gets a list of row URIs. Look them up for the path, and treat "row gone" as deleted or renamed.

**What this means:** the content trigger is a free, instant, survives-process-death signal for **creates, renames, deletes and atomic saves**. It is blind to **in-place edits**. So:
- Whether it's enough for a vault depends on **how Obsidian on Android saves notes**: atomic or in place. That can only be tested on a real phone with Obsidian (the emulator image has no Play Store).
- In-place edits need one of these:
  - `FileObserver` (`CLOSE_WRITE`) while a live-mode process is running, or
  - an mtime scan of the watched folders. Do one whenever any trigger fires, and on the periodic job.
- Media from the camera and downloads arrive as new files, so they're well covered.

### 0b on a real phone: Obsidian (2026-11-28, Pixel 8, Android 17 / API 37)

The probe was installed over wireless debugging. Ko-op opened a fresh test vault (`Documents/ncsync-test-vault`) in Obsidian and edited, created, renamed and deleted notes.

- **Edits to an existing note *did* wake the app**, unlike every in-place edit on the emulator. Each Obsidian autosave (every 2–3 s while typing) fired a job for the same MediaStore row, with updated mtime and size. There was no temp-file row, so Obsidian seems to write in place, and this device reports it anyway. Why it differs from the emulator (Android 17 vs 16, or real device vs emulator image) is unknown.
- **MediaStore mtime and size were real on the phone**, not 0 as on the emulator. Still don't rely on them; `stat` anyway.
- New note: a row appears straight away (0 B), then updates as you type.
- Rename keeps the row ID, with the new path. That's good for move detection.
- **Obsidian's delete moves the note to `.trash/`** (its default setting), so it arrives as a rename into `.trash`. Decide whether `.trash` syncs or counts as a delete.
- `.obsidian/workspace-mobile.json` changes on almost every action. A likely pick in the [ignore picker](#ignore-rules); not hardcoded.
- Other apps' changes elsewhere on shared storage also wake the app. The job must filter by watched folders, and that costs a little battery.

**Unplugged follow-up (same day):** phone unplugged and locked, app in the ACTIVE standby bucket.
- Screen off, not yet dozing: a new note woke the app in about **1.5 s**.
- In forced deep Doze: the change was noticed (JobScheduler showed `CONTENT_TRIGGER` satisfied, held only by `readyNotDozing: false`; Calendar's and Office's jobs were held the same way). The job ran **the moment Ko-op unlocked**, about 14 min later in this test, batched with other pending URIs. A screen-on keypress from adb didn't end Doze; a real unlock did.
- An in-place append made from `adb shell` was **not** reported, on the phone either. Obsidian's saves are reported, a plain shell write isn't. Other editors may behave like the shell, which is another reason to keep the mtime scan.
- Doze holds network too, so a delay until unlock or the next maintenance window costs nothing in practice: the upload couldn't happen sooner anyway. Make sure the job does the scan and queues the upload, and that the upload starts once the network is allowed.

**Decision for local detection:** use the content trigger as the main signal. It's instant and works with the process dead. Keep the mtime scan on each wake and on the periodic job as a safety net, since the emulator shows in-place edits can be missed on some Android builds. `FileObserver` becomes optional for live mode, not required.

### 0c: listings, sync-token, file-ID lookup (2026-11-28, laptop on home Wi-Fi, spikes/propfind_probe.py)

A read-only script made timed WebDAV requests over one keep-alive HTTPS connection, with an app password. Folders: `Notes` (the Obsidian vault: 1,421 files in 199 folders), `InstantUpload` (721 photos in one folder, 2.5 GB) and the small test vault. Log in `spikes/propfind_probe.log`.

**"Has it changed?" checks** (median of 5):

| Request | Account root | Notes | InstantUpload | test vault |
|---|---|---|---|---|
| `PROPFIND Depth:0` (ETag only) | 272 ms | 223 ms | 261 ms | 255 ms |
| `PROPFIND Depth:1` (ETag only) | 263 ms | 316 ms (17 KB) | 249 ms | 249 ms |

Every request costs about **0.25 s**, almost all of it round trip and server time, whatever the size. So the number of requests matters, not their size.

**Full listings** (ETag, file ID, mtime, size, type):

| Method | Notes (1,620 entries) | InstantUpload (722) |
|---|---|---|
| Depth:1 walk, one folder at a time | 200 requests, **57.2 s** | 2 requests, 0.84 s |
| Depth:1 walk, 4 in parallel | 200 requests, **13.3 s** | 0.98 s |
| **`PROPFIND Depth:infinity`** | 1 request, **1.55 s**, 745 KB | 1 request, 0.64 s, 310 KB |

- **May First allows `Depth:infinity`.** Nextcloud can turn it off, so the app must fall back to a parallel Depth:1 walk if it gets a 403 or 400.
- About 460 bytes per entry, so even a 10,000-file pair is about 5 MB. That's fine on Wi-Fi, but worth avoiding on mobile data when one folder changed.

**Sync-token REPORT: no.** `PROPFIND` for `{DAV:}sync-token` on a files folder returns 404 for that property. `REPORT sync-collection` returns **415** with `Sabre\DAV\Exception\ReportNotSupported`: "not supported on this url". This matches what the Obsidian plugin found. Drop it from the design.

**File-ID lookup: yes.** WebDAV `SEARCH` (basicsearch on `/remote.php/dav/`, scope `/files/<user>`, `oc:fileid eq N`) found every ID tried, files and folders, in **240–360 ms**, and the path matched the listing. **Several IDs OR'd together in one SEARCH** also work: 5 push-log IDs in one request (306 ms) gave 4 hits. The miss was `39143651`, the ID 0a guessed was the account root. The root may sit outside the search scope, or the guess was wrong. Either way, the app learns the root's ID from its own `PROPFIND` and never has to look it up.

**The mystery 5-minute push message** from 0a (`[49373415, 49373455]`) is `Notes/.obsidian/plugins/tasknotes-google-tasks/data.json` and its folder: the TaskNotes Google Tasks plugin saves its data every 5 minutes on the desktop. That's the kind of file the [ignore picker](#ignore-rules) should surface at the top. The root cause is the plugin saving after every sync, even with no changes; a fix is handed off separately. Since 09:45 on 2026-11-28 the plugin's syncs have been failing, and Logstravaganza writes each error into `config/logs/console-log.<device>.<date>.md`, so that log churns every 5 minutes too, and FolderSync has left `*.foldersync.old` conflict copies of it about every 15 minutes. A log that only grows on one side is a good test case: ncsync must not call it a conflict.

**Correction to 0a:** the push log shows the connection *did* drop once, after 1,137 s (about 19 min), with "socket closed", and reconnected in 10 s. The "no drop for 11 min" above was true for the timed test only. So reconnects are normal, and each one has to be followed by a catch-up check.

**Design consequence (remote detection):**
1. **On a push message:** look each ID up in the state DB.
   - Known folders: re-list them with `Depth:1`, which catches deletes.
   - Known files: fetch their props, or re-list their folder.
   - Unknown IDs: resolve them all in **one batched `SEARCH`**. That gives their paths directly; ignore any outside a synced pair.
2. **Catch-up** (after a reconnect, on the periodic job, at app start): `Depth:0` on each pair root (0.25 s each). If the ETag changed, walk down only the changed folders with `Depth:1`. If that walk would take more than a few requests, or on a first sync, use one `Depth:infinity` instead.
3. **No sync-token.** It's gone from the design.

## Open questions

- Does the trigger catch in-place edits on older Android versions, or is that new? This only matters if the app is meant for other phones.

- Do May First's terms say anything about long-lived push connections or request rates? (Probably fine, since the desktop client uses push too.)
- Which folder pairs come first? A vault, a camera folder, documents?
- Should we use Nextcloud's GPL `android-library` or a small WebDAV client of our own? Leaning towards our own, since we need only a few endpoints and want control over streaming.
