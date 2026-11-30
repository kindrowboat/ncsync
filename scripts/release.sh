#!/usr/bin/env bash
# Build, sign and publish a release of ncsync.
#
#   scripts/release.sh            # dry: build and sign only, publish nothing
#   scripts/release.sh --publish  # also tag, push the tag and make the GitHub release
#
# The signing key never touches the repo. It lives in a KeePassXC database, in an
# entry whose password is the keystore's password and which has the keystore attached:
#   NCSYNC_KEEPASS_DB     path to the .kdbx (required)
#   NCSYNC_KEEPASS_ENTRY  entry name (default: "ncsync release key")
#   NCSYNC_KEY_ATTACHMENT attachment name (default: ncsync-release.jks)
#   NCSYNC_KEY_ALIAS      key alias in the keystore (default: ncsync)
# keepassxc-cli asks for the database password (twice: once for the key, once for
# its password). The keystore is copied to a private temporary folder and removed
# when the script ends.
set -euo pipefail
cd "$(dirname "$0")/.."

publish=false
[[ "${1:-}" == "--publish" ]] && publish=true

: "${NCSYNC_KEEPASS_DB:?set NCSYNC_KEEPASS_DB to your KeePassXC database}"
entry="${NCSYNC_KEEPASS_ENTRY:-ncsync release key}"
attachment="${NCSYNC_KEY_ATTACHMENT:-ncsync-release.jks}"
alias="${NCSYNC_KEY_ALIAS:-ncsync}"

version=$(sed -n 's/^ *versionName = "\(.*\)"/\1/p' app/build.gradle.kts)
code=$(sed -n 's/^ *versionCode = \([0-9]*\)/\1/p' app/build.gradle.kts)
tag="v$version"
changelog="fastlane/metadata/android/en-US/changelogs/$code.txt"

# Checks before building anything.
[[ -z "$(git status --porcelain)" ]] || { echo "The working tree isn't clean; commit first." >&2; exit 1; }
[[ "$(git branch --show-current)" == main ]] || { echo "Not on main." >&2; exit 1; }
[[ -f "$changelog" ]] || { echo "No changelog for versionCode $code ($changelog)." >&2; exit 1; }
(( $(wc -c < "$changelog") <= 500 )) || { echo "$changelog is over 500 characters (F-Droid's limit)." >&2; exit 1; }
if git rev-parse -q --verify "refs/tags/$tag" >/dev/null; then echo "Tag $tag already exists; bump versionName and versionCode." >&2; exit 1; fi

bt=$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/* | sort -V | tail -1)
work=$(mktemp -d); chmod 700 "$work"
trap 'rm -rf "$work"' EXIT

echo "Building $tag (versionCode $code) from $(git rev-parse --short HEAD)…"
./gradlew -q clean :app:assembleRelease
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
out="build/release/ncsync-$tag.apk"
mkdir -p build/release

echo "Reading the key from KeePassXC ($entry)…"
keepassxc-cli attachment-export "$NCSYNC_KEEPASS_DB" "$entry" "$attachment" "$work/key.jks"
keepassxc-cli show -s -a password "$NCSYNC_KEEPASS_DB" "$entry" > "$work/pass"

"$bt/apksigner" sign --ks "$work/key.jks" --ks-key-alias "$alias" --ks-pass "file:$work/pass" \
  --out "$out" "$unsigned"
"$bt/apksigner" verify --print-certs "$out" | grep -i "SHA-256"
sha256sum "$out"

if ! $publish; then
  echo "Signed: $out. Nothing published (run with --publish to tag and release)."
  exit 0
fi

echo "Tagging $tag, pushing the tag, and making the GitHub release…"
git tag -a "$tag" -m "ncsync $version"
git push origin "$tag"
gh release create "$tag" "$out" --title "ncsync $version" --notes-file "$changelog"
echo "Released: $(gh release view "$tag" --json url -q .url)"
