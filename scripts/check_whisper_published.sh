#!/bin/bash
set -uo pipefail

# Does the published Whisper runtime match the build this source pins?
#
#     ./scripts/vox check whisper-published
#     ./scripts/vox check whisper-published --report    # key=value, for a workflow
#
# The Whisper libraries are in no release APK. AGP excludes them, and the app downloads them from
# the `whisper-libs-<pin12>` release when the user enables Whisper, and again, on an unmetered
# connection, when the engine loads and finds no usable set of that pin, as after an update that
# moved it. Exclusion is part of the build and always happens; publishing is
# scripts/publish_whisper_libs.sh, run by a person after checking on a device that transcription
# still sounds right — deliberately, because CI can prove "it compiles" and never "it still
# transcribes".
#
# The cost of that gate is a window where the pin has moved and the release has not, in which each
# of these downloads asks for a release that does not exist and leaves the install without Whisper.
# Nothing in the build stops for it: the release build compiles the libraries, records their digests
# when it finds no release for the pin, and packaging excludes them.
#
# The release is named for the build pin (scripts/whisper_build_pin.sh: submodule + JNI wrapper +
# CMake config + OpenCL shim), so this asks whether the runtime this build will ask for exists at
# all. It reads GitHub's API and downloads nothing, so it can gate a release.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/release_assets.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/release_assets.sh"
cd "$VOX_ROOT" || exit 1

REPORT=false
[ "${1:-}" = "--report" ] && REPORT=true

LIBS=("libomp.so" "libwhisper.so")

# Overridable so the suite can prove this gate is able to fail: a gate that has only ever passed
# is indistinguishable from one that cannot fail, so the tests point it at a pin with no release.
PINNED="${VOX_WHISPER_PIN:-$("$(dirname "$0")/whisper_build_pin.sh" 2>/dev/null)}"
if [ -z "$PINNED" ]; then
    $REPORT && echo "published=unknown"
    log_error "Cannot compute the whisper build pin."
    exit 1
fi

# The tag names the build, so this asks whether the runtime this build expects exists at all —
# not whether some shared tag happens to hold the right bytes today.
TAG="whisper-libs-${PINNED:0:12}"

# A lookup that fails says nothing about the release, so CAUSE makes the answer `unknown`.
CAUSE=""
if ! ASSETS=$(vox_release_assets "$TAG"); then
    CAUSE=$ASSETS
    ASSETS=""
fi

MISSING=()
for lib in "${LIBS[@]}"; do
    printf '%s\n' "$ASSETS" | grep -qx "$lib" || MISSING+=("$lib")
done

# ggml is linked statically into libwhisper.so, so a libggml*.so asset is no part of the runtime.
# The report and the message below name such assets, and the verdict does not depend on them.
STALE=$(printf '%s\n' "$ASSETS" | grep '^libggml' | paste -sd, - || true)

if $REPORT; then
    echo "pinned=$PINNED"
    echo "tag=$TAG"
    echo "stale_assets=$STALE"
    if [ -n "$CAUSE" ]; then
        echo "published=unknown"
        echo "cause=$CAUSE"
    else
        [ ${#MISSING[@]} -eq 0 ] && echo "published=true" || echo "published=false"
    fi
    exit 0
fi

if [ -n "$CAUSE" ]; then
    log_error "❌ published=unknown: the lookup of $TAG failed."
    log_error "   cause: $CAUSE"
    exit 1
fi

if [ ${#MISSING[@]} -eq 0 ]; then
    log_info "✅ $TAG holds the Whisper runtime this source pins."
    [ -n "$STALE" ] && log_info "   (superseded assets still on the release: $STALE)"
    exit 0
fi

log_error "❌ No published Whisper runtime for the build this source pins."
log_error "   pinned : ${PINNED:0:12}"
log_error "   tag    : $TAG"
log_error "   missing: ${MISSING[*]}"
log_error ""
log_error "   Installs of this build would ask that release for their native libraries and get a 404,"
log_error "   leaving Whisper unable to load. Check transcription on a device, then:"
log_error "     ./scripts/vox release publish-libs"
exit 1
