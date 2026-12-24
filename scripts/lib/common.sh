#!/bin/bash
# Sourced by scripts/vox and by the shell scripts in scripts/ and scripts/tests/, each ahead of any
# file of scripts/lib/ it sources. Holds what more than one of them needs, such as the colours, the
# log functions and the project root.
#
# It is deliberately tiny and dependency-free. Gradle runs the build pins and the native builds, so
# anything slow or networked here would be paid by a build.
#
# Sourcing this does NOT make a script dependent on being launched by `vox` — every script under
# scripts/ must still run correctly when invoked directly. The dispatcher routes and documents; it
# never initialises anything a script needs.

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[0;33m'
BLUE='\033[0;34m'
NC='\033[0m'

# Warnings and errors go to standard error, so that a caller who captures the standard output of a
# script gets its answer alone.
log_info()  { printf "${GREEN}%s${NC}\n" "$1"; }
log_warn()  { printf "${YELLOW}%s${NC}\n" "$1" >&2; }
log_error() { printf "${RED}%s${NC}\n" "$1" >&2; }
log_blue()  { printf "${BLUE}%s${NC}\n" "$1"; }

# With CDPATH set, `cd` prints the folder it finds for a relative path, and a root taken from
# `$(cd ... && pwd)` then holds two lines. Each script sources this file ahead of its own first `cd`.
unset CDPATH

# Resolves from this file's own location, so it is correct whether the caller is scripts/vox,
# a script in scripts/, a Gradle Exec task with its own working directory, or a CI step.
VOX_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$VOX_ROOT}"

# Where key material lives on a developer machine — deliberately outside the repository, since
# `git clean -xfd` deletes gitignored files and losing the schema key costs an app release.
#
# Resolved rather than hardcoded to "$HOME/.voxapps": these scripts run under bash, but bash runs on
# Linux and on Windows (Git Bash / WSL) as well as macOS, and "the home directory" is not the same
# question on each. XDG first because that is the Linux convention, then $HOME, then Windows'
# %USERPROFILE% for a shell that did not set HOME. VOX_KEY_DIR overrides the lot.
#
# Where none of them gives a folder there is none, and VOX_KEY_DIR is empty. A script calls
# vox_need_key_dir before it names a file in the folder: after an empty VOX_KEY_DIR the name would be
# a path at the root of the file system, and after a relative one a path under whatever folder the
# script is in.
if [ -n "${VOX_KEY_DIR:-}" ]; then
    :
elif [ -n "${XDG_CONFIG_HOME:-}" ] && [ -d "${XDG_CONFIG_HOME}/voxapps" ]; then
    VOX_KEY_DIR="${XDG_CONFIG_HOME}/voxapps"
elif [ -n "${HOME:-}" ]; then
    VOX_KEY_DIR="${HOME}/.voxapps"
elif [ -n "${USERPROFILE:-}" ]; then
    VOX_KEY_DIR="${USERPROFILE}/.voxapps"
else
    VOX_KEY_DIR=""
fi

# vox_is_absolute <path>
#
# Whether a path names the same file from every folder. On Windows it starts with a drive, as C:\ or
# C:/, or with the \\ of a network share.
vox_is_absolute() {
    case "$1" in
        /* | [A-Za-z]:[/\\]* | \\\\*) return 0 ;;
    esac
    return 1
}

# vox_need_key_dir <alternative>
#
# Fails when there is no key folder, or a relative one. It then names the variables that can give one,
# and says the alternative: what the caller takes in place of the folder.
vox_need_key_dir() {
    if vox_is_absolute "$VOX_KEY_DIR"; then
        return 0
    elif [ -z "$VOX_KEY_DIR" ]; then
        log_error "❌ No key folder: none of VOX_KEY_DIR, XDG_CONFIG_HOME, HOME and USERPROFILE gives one."
    else
        log_error "❌ The key folder is a relative path, $VOX_KEY_DIR: it comes from VOX_KEY_DIR, XDG_CONFIG_HOME, HOME or USERPROFILE."
    fi
    log_error "   Set VOX_KEY_DIR to its absolute path, or $1."
    return 1
}

# --- Where the Android toolchain lives ---------------------------------------------------------
#
# Resolved rather than assumed. These scripts run on a developer's machine as much as on a runner —
# vox-commander's preBuild calls check_whisper.sh, unless -PvoxSkipNativePrep leaves it out — and the
# SDK sits somewhere different on each platform. Hardcoding one of them means the other two cannot
# build the app, and means a workflow has to fake the expected layout with symlinks before the script
# will run.
#
# Order: what the environment says, then each platform's default. ANDROID_HOME and ANDROID_SDK_ROOT
# are what the Android Gradle plugin reads and android-actions/setup-android sets.

vox_android_sdk() {
    local candidate
    for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" \
                     "$HOME/Library/Android/sdk" \
                     "$HOME/Android/Sdk" \
                     "${LOCALAPPDATA:-}/Android/Sdk" \
                     "/usr/local/lib/android/sdk"; do
        [ -n "$candidate" ] && [ -d "$candidate" ] && { printf '%s' "$candidate"; return 0; }
    done
    return 1
}

# The one NDK this repo compiles with, from gradle/libs.versions.toml — the same file the OpenCV
# script reads onnxruntime's version out of. This gives its version alone; vox_android_ndk finds it
# on the machine.
vox_ndk_version() {
    grep -m1 '^ndk = ' "$PROJECT_ROOT/gradle/libs.versions.toml" 2>/dev/null | sed 's/^[^"]*"\([^"]*\)".*/\1/'
}

# Where that NDK lives: the folder VOX_NDK names, when it is set, else the one ANDROID_NDK_HOME or
# ANDROID_NDK_ROOT names when that is the pinned version, else the pinned version under the SDK.
#
# Never the newest NDK on the machine in place of the pinned one: the same commit would then build
# different binaries on a laptop and on a runner. A native library that changes without the source
# changing makes every comparison meaningless, and a crash that appears only on one machine has
# nowhere to be traced to.
#
# The pin outranks ANDROID_NDK_HOME, which is the opposite of what looks polite. That variable is
# not usually a decision: CI images export it pointing at whichever NDK they happen to preinstall,
# and honouring it there would build a release with another compiler than the tests ran against. A
# deliberate override says so out loud, with VOX_NDK.
#
# Anything else is refused by name rather than substituted, because a build that quietly used a
# different compiler is the failure this exists to prevent.
#
# That holds while the catalogue names a version. Without one there is no pin to hold an NDK to, and
# the first of these that is there is taken: ANDROID_NDK_HOME, ANDROID_NDK_ROOT, the newest NDK under
# the SDK, the SDK's ndk-bundle.
vox_android_ndk() {
    local sdk want candidate
    if [ -n "${VOX_NDK:-}" ]; then
        [ -d "$VOX_NDK" ] && { printf '%s' "$VOX_NDK"; return 0; }
        # An override that names no folder ends the lookup: going on to the pin would build with
        # another NDK than the one asked for.
        echo "ERROR: VOX_NDK names no folder: $VOX_NDK" >&2
        echo "       Point it at an installed NDK, or unset it to build with the pinned one." >&2
        return 1
    fi
    want=$(vox_ndk_version)
    # Only once the pin has had its say: an ambient NDK that happens to be the pinned one is fine.
    if [ -n "$want" ]; then
        for candidate in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}"; do
            case "$candidate" in *"$want") [ -d "$candidate" ] && { printf '%s' "$candidate"; return 0; };; esac
        done
    else
        for candidate in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}"; do
            [ -n "$candidate" ] && [ -d "$candidate" ] && { printf '%s' "$candidate"; return 0; }
        done
    fi
    # The SDK is looked for only here: an NDK that one of those two variables names needs none.
    if ! sdk=$(vox_android_sdk); then
        echo "ERROR: no Android SDK found, so no NDK${want:+ $want} under one." >&2
        echo "       Set ANDROID_HOME to it, or VOX_NDK to a specific NDK to override deliberately." >&2
        return 1
    fi
    if [ -n "$want" ]; then
        [ -d "$sdk/ndk/$want" ] && { printf '%s' "$sdk/ndk/$want"; return 0; }
        echo "ERROR: NDK $want is not installed (gradle/libs.versions.toml pins it)." >&2
        echo "       sdkmanager --install 'ndk;$want'" >&2
        echo "       or Android Studio: SDK Manager > SDK Tools > NDK (Side by side) > $want" >&2
        echo "       or set VOX_NDK to a specific NDK to override deliberately." >&2
        return 1
    fi
    if [ -d "$sdk/ndk" ]; then
        # -L: on a runner the SDK path can be a tree of symlinks, and an unfollowed find matches
        # nothing.
        candidate=$(find -L "$sdk/ndk" -maxdepth 1 -mindepth 1 -type d -exec basename {} \; 2>/dev/null \
                 | sort -V | tail -1)
        [ -n "$candidate" ] && { printf '%s' "$sdk/ndk/$candidate"; return 0; }
    fi
    [ -d "$sdk/ndk-bundle" ] && { printf '%s' "$sdk/ndk-bundle"; return 0; }
    echo "ERROR: no NDK found under $sdk." >&2
    return 1
}

# sha256 of a file, on either coreutils or macOS.
vox_sha256() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}
