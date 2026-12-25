#!/bin/bash
set -euo pipefail

# Uploads to the release of an app's version the native libraries that a `minimal` build leaves out of the
# APK: those that the release lacks, or has with another digest.
#
#     ./scripts/vox release publish-dlc-libs commander
#     ./scripts/vox release publish-dlc-libs vision
#
# A release uploads its own (.github/workflows/reusable-release.yml). This is for one that is not whole.
#
# collectDlcLibs, in build-logic, copies the libraries to build/dlc-libs and writes their digests to a
# list, which the build packs into the APK. An install takes a download only with the digest that the list
# in its own APK has for it (core/nativelibs, NativeLibs.kt), and a library that another machine builds
# again can have another digest. So nothing is uploaded unless the folder holds what the list of its build
# names, with nothing beside it, and the APK on the release has the same list.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/release_assets.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/release_assets.sh"
# gh takes the repository from the folder it runs in.
cd "$VOX_ROOT" || exit 1

stop() { log_error "❌ $1"; exit 1; }

case "$#:${1:-}" in
    1:commander | 1:vision) APP=$1 ;;
    *) stop "Usage: vox release publish-dlc-libs <commander|vision>" ;;
esac
STAGED="vox-$APP/build/dlc-libs"
LIST="vox-$APP/build/generated/dlcDigests/dlc-libs.sha256"
# As .github/actions/compute-release-tag makes it.
TAG="$APP-v$(grep 'versionName' "vox-$APP/build.gradle.kts" | sed 's/.*"\(.*\)".*/\1/')"

# lacks <list> <list>
#
# The names, one a line, that the second list does not have with the digest of the first.
lacks() {
    LC_ALL=C comm -23 <(LC_ALL=C sort "$1") <(LC_ALL=C sort "$2") | awk '{ print $NF }' | LC_ALL=C sort
}

# unlike <list> <list>
#
# The names, on one line, that the two lists do not both have with one digest.
unlike() {
    { lacks "$1" "$2"; lacks "$2" "$1"; } | LC_ALL=C sort -u | paste -s -d ' ' -
}

# --- CHECK PREREQUISITES ---
command -v gh > /dev/null || stop "GitHub CLI (gh) is not installed. Please install it first."
gh auth status > /dev/null 2>&1 || stop "Not authenticated with GitHub. Run: gh auth login"

# --- WHAT THE RELEASE LACKS ---
STATE=$(vox_release_state "$TAG") || exit 1
[ "$STATE" = published ] || stop "There is no published release $TAG: its state is $STATE."
SCRATCH=$(mktemp -d) || stop "mktemp made no scratch folder."
trap 'rm -rf "$SCRATCH"' EXIT
APK="$SCRATCH/release.apk"
log_info "Reading the list in the APK of $TAG..."
gh release download "$TAG" --pattern '*.apk' --output "$APK" || stop "The APK of $TAG cannot be downloaded."
ENTRIES=$(unzip -l "$APK") || stop "The APK of $TAG cannot be read."
grep -qF "assets/${LIST##*/}" <<< "$ENTRIES" \
    || stop "The APK of $TAG has no assets/${LIST##*/}: a \`full\` build packs these libraries and downloads none."
unzip -p "$APK" "assets/${LIST##*/}" > "$SCRATCH/released" && [ -s "$SCRATCH/released" ] \
    || stop "The list in the APK of $TAG cannot be read."
vox_release_assets "$TAG" digests > "$SCRATCH/assets" || stop "What $TAG holds is unknown: $(cat "$SCRATCH/assets")"
LACKING=$(lacks "$SCRATCH/released" "$SCRATCH/assets")
if [ -z "$LACKING" ]; then
    log_info "✅ $TAG has every library that its APK lists. Nothing to upload."
    exit 0
fi

# --- WHAT THE BUILD STAGED ---
AGAIN="To build the libraries again: rm -rf $STAGED, then run this again."
if [ -z "$(ls -A "$STAGED" 2> /dev/null)" ]; then
    log_warn "Nothing is staged in $STAGED. Building..."
    ./gradlew ":vox-$APP:assembleRelease" -PvoxDlc=minimal || stop "The build failed."
    AGAIN="This run has just built the libraries, so another build changes nothing."
fi
[ -s "$LIST" ] || stop "$LIST is missing or empty. $AGAIN"
find "$STAGED" -mindepth 1 -maxdepth 1 | while IFS= read -r FILE; do
    echo "$(vox_sha256 "$FILE")  ${FILE##*/}"
done > "$SCRATCH/staged"
NAMES=$(unlike "$SCRATCH/staged" "$LIST")
[ -z "$NAMES" ] || stop "$STAGED and the list of its build differ: $NAMES. $AGAIN"
NAMES=$(unlike "$LIST" "$SCRATCH/released")
[ -z "$NAMES" ] || stop "The list of this build and the one in the APK of $TAG differ: $NAMES. An install would refuse the download. $AGAIN"

# --- UPLOAD ---
FILES=()
while read -r NAME; do FILES+=("$STAGED/$NAME"); done <<< "$LACKING"
log_blue "📦 Uploading to $TAG: ${LACKING//$'\n'/ }..."
gh release upload "$TAG" "${FILES[@]}" --clobber \
    || stop "The upload to $TAG broke off. gh deletes a library there before it uploads the new one, so some can be missing now. Run this again: it puts them back."
log_info "🎉 $TAG has every library that its APK lists."
