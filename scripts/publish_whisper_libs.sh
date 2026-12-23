#!/bin/bash
set -e

# --- COLOR DEFINITIONS ---
# Colours and log functions. PROJECT_ROOT is set below, from this script's own path.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/build_pin.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/build_pin.sh"

# --- PATHS ---
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JNI_DIR="$PROJECT_ROOT/vox-commander/src/main/jniLibs/arm64-v8a"

# Named for the build pin (scripts/whisper_build_pin.sh: submodule + JNI wrapper + CMake config +
# OpenCL shim), so the address the app asks for identifies a build rather than a shelf. The pin and
# not the submodule commit: the tag must move whenever the bytes can. The APK records its pin with
# the same script.
#
# Scoped to the build rather than to the app version because many app versions share one whisper
# build. This script deletes no release, so the one an installed APK asks for stays. It does replace
# an asset whose digest differs from the local library, and an APK that recorded the replaced digest
# refuses the new bytes.
WHISPER_PIN=$("$PROJECT_ROOT/scripts/whisper_build_pin.sh")
TAG="whisper-libs-${WHISPER_PIN:0:12}"

# --verify: after publishing (or when everything already matches), download each asset over the
# same anonymous URL every install uses and hash it against the local build. The API digest
# comparison below answers "what does GitHub think it stored"; this answers "what does the
# release actually serve" — an interrupted --clobber can make those differ.
VERIFY=false
for arg in "$@"; do
    case "$arg" in
        --verify) VERIFY=true ;;
        *) log_error "Unknown argument: $arg"; exit 1 ;;
    esac
done

verify_remote() {
    local base lib tmp rc=0
    base="https://github.com/$REPO/releases/download/$TAG"
    for lib in "${LIBS[@]}"; do
        tmp=$(mktemp)
        if ! curl -sSLf --max-time 900 -o "$tmp" "$base/$lib"; then
            log_error "  $lib: could not download from $base"
            rc=1
        elif [ "$(vox_sha256 "$tmp")" != "$(vox_sha256 "$JNI_DIR/$lib")" ]; then
            log_error "  $lib: served bytes differ from the local build"
            rc=1
        else
            log_info "  $lib: release serves the local build's bytes"
        fi
        rm -f "$tmp"
    done
    return $rc
}

# --- LIBS TO UPLOAD (in load order) ---
#
# The build links ggml statically into libwhisper.so, so these two are the whole engine. An asset
# under any other name, such as a libggml*.so, is neither uploaded nor removed.
LIBS=("libomp.so" "libwhisper.so")

# --- PIN INPUTS AS COMMITTED ---
# The tag above is computed from the index and the libraries below were built from the working
# tree. With a pin input changed and not committed the two would name different builds, so the
# publish stops here, before any call to GitHub.
vox_build_pin_require_committed whisper || exit 1

# --- CHECK PREREQUISITES ---
if ! command -v gh &> /dev/null; then
    log_warn "GitHub CLI (gh) is not installed. Installing via brew..."
    brew install gh
fi

if ! gh auth status &> /dev/null; then
    log_error "Not authenticated with GitHub. Run: gh auth login"
    exit 1
fi

# The repository the release goes to. It is resolved before anything is created, so a checkout gh
# finds no repository for stops the publish here.
REPO=$(gh repo view --json nameWithOwner --jq .nameWithOwner)

# --- VERIFY LIBS EXIST ---
for lib in "${LIBS[@]}"; do
    if [ ! -f "$JNI_DIR/$lib" ]; then
        log_error "Missing: $JNI_DIR/$lib"
        exit 1
    fi
done

log_blue "📦 Publishing Whisper libs to GitHub release: $TAG"

# --- CREATE RELEASE IF IT DOESN'T EXIST ---
if gh release view "$TAG" &> /dev/null; then
    log_info "Release '$TAG' already exists. Updating assets..."
else
    log_info "Creating release '$TAG'..."
    gh release create "$TAG" \
        --title "Whisper Native Libraries (arm64-v8a) — build pin ${WHISPER_PIN:0:12}" \
        --notes "Compiled from whisper.cpp for Android arm64-v8a. Build pin $WHISPER_PIN: a hash over the whisper.cpp submodule, the JNI wrapper, the CMake configuration and the OpenCL shim. Downloaded on demand by app builds with that build pin; the tag names the pin, so an app cannot be served a different build." \
        --target main
fi

# --- SHA COMPARISON & UPLOAD ---
# Compare local SHA vs remote SHA for each lib. Only upload if different.
NEEDS_UPLOAD=()
ALL_MATCH=true

for lib in "${LIBS[@]}"; do
    LOCAL_SHA=$(vox_sha256 "$JNI_DIR/$lib")

    # Try to get the remote asset's SHA via the GitHub API
    REMOTE_SHA=$(gh release view "$TAG" --json assets --jq ".assets[] | select(.name == \"$lib\") | .digest" 2>/dev/null | head -1)

    # GitHub API returns digest as "sha256:<hex>" — strip the prefix
    REMOTE_SHA="${REMOTE_SHA#sha256:}"

    if [ -z "$REMOTE_SHA" ]; then
        log_warn "  $lib: not found in release. Will upload."
        NEEDS_UPLOAD+=("$lib")
        ALL_MATCH=false
    elif [ "$LOCAL_SHA" = "$REMOTE_SHA" ]; then
        log_info "  $lib: SHA matches remote. Skipping."
    else
        log_warn "  $lib: SHA differs (local=$LOCAL_SHA vs remote=$REMOTE_SHA). Will upload."
        NEEDS_UPLOAD+=("$lib")
        ALL_MATCH=false
    fi
done

if [ "$ALL_MATCH" = true ]; then
    log_info "✅ All libs are identical to release assets. Nothing to publish."
    if $VERIFY; then
        log_blue "🔍 Reading back what the release serves..."
        verify_remote || exit 1
    fi
    exit 0
fi

# --- UPLOAD ONLY CHANGED LIBS ---
for lib in "${NEEDS_UPLOAD[@]}"; do
    log_info "Uploading $lib..."
    # --clobber overwrites existing asset with the same name
    gh release upload "$TAG" "$JNI_DIR/$lib" --clobber
    log_info "  ✅ $lib uploaded ($(du -h "$JNI_DIR/$lib" | cut -f1))"
done

if $VERIFY; then
    log_blue "🔍 Reading back what the release serves..."
    verify_remote || exit 1
fi

log_info "🎉 Published ${#NEEDS_UPLOAD[@]} lib(s) to release '$TAG'"
log_info "   Download URL: https://github.com/$REPO/releases/download/$TAG/<libname>.so"
