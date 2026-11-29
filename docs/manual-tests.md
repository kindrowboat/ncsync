# Manual server tests

The engine's unit tests run on the JVM with no server (`./gradlew :engine:test`). These tests are the other half: read-only checks against a real Nextcloud, run by hand.

## Rules

- Use a folder made for testing, such as `ncsync-test/` at the top of your files. Never point the tool at real data.
- The tool never writes to the server or to the local folder, except `write-test` (step 6) and `sync-test` (step 7), which write only to a new folder on the server. It writes one file, the state file, and only when you run `baseline`.
- Use an app password (Settings → Security → Devices & sessions), not your main password. The tool asks for it at a hidden prompt, or reads `NCSYNC_APP_PASSWORD` from the shell. It never prints or saves it.
- No server is assumed. The tool asks for the server address and login name if you don't pass `--server` and `--user`. After a run that signs in, it keeps them in `~/.config/ncsync-dev/account` and offers them at the next prompt (Enter keeps them).

## Build

```bash
./gradlew :devcli:installDist
```

The tool is then `devcli/build/install/ncsync-dev/bin/ncsync-dev`.

## Steps

1. **Probe.** `ncsync-dev probe` shows what the server offers: version, the DAV user ID, push, bulk upload, chunking.
2. **First-sync dry run.** With a test folder on the server and a different local folder:
   `ncsync-dev dry-run --remote ncsync-test --local ~/some/local/test-folder`
   Expect folders to make, uploads for local-only files, downloads for server-only files, "already in sync" for files that match, and a conflict for a file that differs on both sides.
3. **Baseline.** `ncsync-dev baseline ... --state /tmp/ncsync-test.state` records every path that already matches.
4. **Change things and dry-run again with `--state`.** Edit, add, delete, and rename/move files on each side, then run `dry-run ... --state /tmp/ncsync-test.state`. Expect each change to be classified (a server-side rename shows as "move on phone", found by file ID) and, if only a few folders changed, the listing to use few requests.
5. **Ignore rules.** Add `--ignore PATTERN` (repeatable) or `--ignore-file FILE` and check the paths move to the "ignored" section.
6. **Writes.** `ncsync-dev write-test --remote ncsync-test` is the one command that writes to the server. It makes a new `ncsync-test/write-test/run-<time>/` folder and checks plain and chunked uploads (with their ETag preconditions), mtimes, and full and resumed downloads there. It deletes nothing; clear it out afterward with `cleanup` (step 8). Run it straight in a terminal, not piped, so it can prompt.
7. **Running the plan.** `ncsync-dev sync-test --remote ncsync-test` makes `ncsync-test/sync-test/run-<time>/` and syncs a temporary local folder with it four times. It checks bulk upload, the IDs and ETags it hands back, a server edit and delete coming down, a folder delete going up (the folder is listed again just before, and the `DELETE` carries no `If-Match`, which Nextcloud refuses on folders), the same delete refused when a file was added to the folder after the plan, and that the deletes are in the trash bin. It prints the trash entries from its run, so the form of `nc:trashbin-original-location` can be seen. It deletes only inside its run folder, and those deletes go to the trash bin. Run it straight in a terminal, as with `write-test`.
8. **Cleaning up.** `ncsync-dev cleanup --remote ncsync-test` lists every `run-` folder under `write-test/` and `sync-test/` and the trash items that came from them, and asks. On `yes` it moves the folders to the trash, then deletes those trash items for good. It touches nothing else.
9. **Sign-in.** `ncsync-dev login` runs Login Flow v2: it opens the server's sign-in page, waits for the approval, and checks the new app password works. It doesn't print or keep it; revoke "ncsync" in Devices & sessions afterward.
