#!/bin/bash
set -uo pipefail

# Does the published llama runtime match the build this source pins?
#
#     ./scripts/vox check llama-published
#     ./scripts/vox check llama-published --report    # key=value, for a workflow
#
# libllama.so is not in the release APK of the DLC mode `minimal` (voxDlc in gradle.properties): AGP
# excludes it, and the app downloads it from the pinned `llama-libs-<pin12>` release on demand. A
# `full` APK holds it. Exclusion is part of the `minimal` build; publishing is
# scripts/publish_llama_libs.sh, run by a person after checking on a device that intent parsing
# still works — deliberately, because CI can prove "it compiles" and never "it still answers".
#
# The release is named for the build pin (scripts/llama_build_pin.sh: submodule + JNI bridge +
# CMake config + OpenCL shim), so this asks whether the runtime a `minimal` build will ask for exists
# at all. It reads GitHub's API and downloads nothing, so it can gate a release.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/release_assets.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/release_assets.sh"
cd "$VOX_ROOT" || exit 1

REPORT=false
[ "${1:-}" = "--report" ] && REPORT=true

LIBS=("libllama.so")

# Overridable so the suite can prove this gate is able to fail: a gate that has only ever passed
# is indistinguishable from one that cannot fail, so the tests point it at a pin with no release.
# The pin is what scripts/llama_build_pin.sh prints — a hash over the submodule, the JNI bridge, the
# CMake config and the OpenCL shim — so a bridge-only change demands a fresh runtime release exactly
# like a submodule bump does; the script prints nothing on failure, so the empty-pin guard below
# fires.
PINNED="${VOX_LLAMA_PIN:-$("$PROJECT_ROOT/scripts/llama_build_pin.sh" 2>/dev/null)}"
if [ -z "$PINNED" ]; then
    $REPORT && echo "published=unknown"
    log_error "Cannot compute the llama build pin."
    exit 1
fi

# The tag names the build, so this asks whether the runtime a `minimal` build expects exists at
# all — not whether some shared tag happens to hold the right bytes today.
TAG="llama-libs-${PINNED:0:12}"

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

if $REPORT; then
    echo "pinned=$PINNED"
    echo "tag=$TAG"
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
    log_info "✅ $TAG holds the llama runtime this source pins."
    exit 0
fi

log_error "❌ No published llama runtime for the build this source pins."
log_error "   pinned : ${PINNED:0:12}"
log_error "   tag    : $TAG"
log_error "   missing: ${MISSING[*]}"
log_error ""
log_error "   Installs of a \`minimal\` build would ask that release for their native library and get a 404,"
log_error "   leaving the local LLM unable to load. Check intent parsing on a device, then:"
log_error "     ./scripts/vox release publish-llama-libs"
exit 1
