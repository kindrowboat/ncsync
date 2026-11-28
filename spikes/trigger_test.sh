#!/bin/bash
# Spike 0b: make timed file changes on the emulator and log each step (host time).
# The probe app logs, on the device, when Android wakes it. Compare the two afterwards.
A=~/Android/Sdk/platform-tools/adb
P=town.kind.ncsync.probe
V=/sdcard/Documents/vault-test
T="$(dirname "$0")/trigger_timeline.txt"
: > "$T"
step() { echo "$(date '+%H:%M:%S.%3N')  $1" | tee -a "$T"; }
sh() { $A shell "$1"; }
gap() { sleep "${1:-6}"; }

step "== phase A: app in background (process alive)"
sh "mkdir -p $V";                                   step "A1 mkdir vault-test"; gap
sh "echo hello > $V/note.md";                       step "A2 create note.md"; gap
sh "echo more >> $V/note.md";                       step "A3 append to note.md"; gap
sh "echo saved > $V/.note.md.tmp && mv $V/.note.md.tmp $V/note.md"; step "A4 atomic save (tmp + rename over)"; gap
sh "mv $V/note.md $V/renamed.md";                   step "A5 rename note.md -> renamed.md"; gap
sh "mkdir -p $V/.obsidian && echo '{}' > $V/.obsidian/workspace.json"; step "A6 file in hidden .obsidian folder"; gap
sh "echo '{\"a\":1}' > $V/.obsidian/workspace.json"; step "A7 edit file in hidden folder"; gap
sh "rm $V/renamed.md";                              step "A8 delete renamed.md"; gap
sh "for i in \$(seq 1 50); do echo \$i > $V/burst-\$i.md; done"; step "A9 burst: 50 files"; gap 8
sh "dd if=/dev/urandom of=$V/big.bin bs=1048576 count=20 2>/dev/null"; step "A10 20 MB file"; gap 8

step "== phase B: app process killed"
$A shell am kill $P; gap 2
step "B0 process alive? $($A shell pidof $P || echo no)"
sh "echo after-kill > $V/killed.md";                step "B1 create killed.md with process dead"; gap 10
step "B2 process alive? $($A shell pidof $P || echo no)"

step "== phase C: forced Doze (deep idle)"
$A shell dumpsys battery unplug; $A shell dumpsys deviceidle force-idle >/dev/null;   step "C0 forced idle: $($A shell dumpsys deviceidle get deep)"
sh "echo in-doze > $V/doze.md";                     step "C1 create doze.md while idle"; gap 20
$A shell dumpsys deviceidle unforce >/dev/null; $A shell dumpsys battery reset >/dev/null
step "C2 left idle"; gap 10

step "== phase D: app in 'rare' standby bucket"
$A shell am set-standby-bucket $P rare;             step "D0 bucket: $($A shell am get-standby-bucket $P)"
sh "echo rare > $V/rare.md";                        step "D1 create rare.md"; gap 15
$A shell am set-standby-bucket $P active

sh "rm -r $V";                                      step "E1 cleanup: delete vault-test"; gap 6
step "done"
