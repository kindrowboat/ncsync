#!/bin/bash
# Spike 0a check: make timed changes in the synced test folder, log each step.
set -e
D="$HOME/Nextcloud/hands/2026-11-27 ncsync/claude-test"
T="$(dirname "$0")/push_test_timeline.txt"
: > "$T"
step() { echo "$(date '+%Y-%m-%d %H:%M:%S')  $1" | tee -a "$T"; }
gap() { sleep 25; }

mkdir -p "$D";                          step "1 mkdir claude-test + create a.md"; echo "hello" > "$D/a.md"; gap
echo "edit" >> "$D/a.md";               step "2 edit a.md"; gap
mkdir -p "$D/sub"; echo b > "$D/sub/b.md"; step "3 create sub/b.md (nested)"; gap
mv "$D/a.md" "$D/a-renamed.md";         step "4 rename a.md -> a-renamed.md"; gap
for i in $(seq -w 1 20); do echo "$i" > "$D/burst-$i.md"; done; step "5 burst: 20 small files"; sleep 40
head -c 8M /dev/urandom > "$D/big.bin"; step "6 create 8 MB big.bin"; sleep 40
rm "$D/sub/b.md";                       step "7 delete sub/b.md"; gap
rm -r "$D";                             step "8 delete whole claude-test folder"; sleep 30
step "done"
