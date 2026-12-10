# **Beware: vibe coding ahead**

Most of ncsync's code was written by an AI model (Claude), directed and tested by its author. It has been used on two devices (a Pixel 8 phone and a tablet) against one Nextcloud server. Keep a backup of anything you sync with it.

ncsync is a two-way Nextcloud folder sync for Android. It keeps a folder on your phone and a folder on your Nextcloud server in sync, and it syncs when something changes rather than rescanning everything on a timer.

## What it does

- **Notices changes on both sides.** On the phone, Android tells ncsync when files in the folder change. On the server, live mode listens to Nextcloud's push notifications; otherwise ncsync checks every 15 minutes, which is one small request when nothing changed.
- **Live mode** runs while the app is open, by a switch, or while the phone is charging ("Live while charging"; Android takes about 15 minutes on a charger before it counts).
- **Merges text edits** made on both sides when they touch different lines. Otherwise **both versions are kept**: the server's keeps the name, and the phone's becomes `name (conflicted copy YYYY-MM-DD HHMMSS).ext` on both sides. A notification says so. Nothing is overwritten silently.
- **Moves deletes to a trash.** Files a sync deletes on the phone go to `ncsync trash/` in the phone's storage (kept 30 days by default); server deletes go to Nextcloud's trash bin.
- **Pauses before big deletes**, past 50 files or a third of the folder (both can be changed or turned off), and when either folder is suddenly empty or missing. You can then run it anyway.

## What it needs

- Android 11 or later.
- A Nextcloud server. You sign in through your browser (Login Flow v2), and ncsync gets its own app password, which you can revoke from Nextcloud's security settings.
- "All files access", so it can read and write the folder you pick.
- Optionally, an exemption from battery optimisation, which "Live while charging" asks for.

## Setting it up

1. Install the app and open it.
2. Enter your server's address and sign in in the browser.
3. Grant all files access.
4. Under **On the phone**, choose a folder; then under **On the server**, choose one. Each opens a picker that lists the folders a level at a time (files show greyed out) and can make a new folder with **New folder**. Tap **Use this folder** to pick the one you're in. On the server, using the top level syncs all your files.
5. Tap **Start syncing**. The first run only adds files, never deletes, and starts on its own; **Sync now** runs one any time. Turn on live mode if you want changes to arrive within seconds.

## Limits

- One folder pair.
- A server file or folder whose name the phone can't store (one with `:`, for example) is skipped. The sync log says which, and why.
- No in-app conflict resolver; conflicted copies are listed in the notification and the sync log.
- Ignore rules exist in the sync engine but aren't in the app yet.
- The Nextcloud desktop client doesn't download ncsync's conflicted copies, most likely because their names match its own conflict pattern.

## Building

```bash
./gradlew :engine:test :app:assembleDebug
```

The sync engine (`engine/`) is plain Kotlin with JVM unit tests; `devcli/` runs it from a desktop against a real server. [PLAN.md](PLAN.md) has the design, the milestones and where things stand; [HISTORY.md](HISTORY.md) has the session-by-session record.

## Licence

ncsync is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. See [LICENSE](LICENSE).
