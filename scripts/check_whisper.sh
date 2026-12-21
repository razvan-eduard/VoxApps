#!/bin/bash
set -e

# --- COLOR DEFINITIONS ---
# Colours, logging and PROJECT_ROOT — shared, not re-declared per script.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/native_rollback.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/native_rollback.sh"

# --- BASIC PATHS ---
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WHISPER_DIR="$PROJECT_ROOT/vox-commander/src/main/cpp/whisper.cpp"
PROJECT_JNI_DIR="$PROJECT_ROOT/vox-commander/src/main/jniLibs/arm64-v8a"
BACKUP_DIR="$PROJECT_ROOT/scripts/.whisper_backup"
BUILD_DIR="build-android-hybrid"
# The libraries the deploy step puts in jniLibs, as `find -name` patterns: the engine, the ggml
# libraries of a build that links ggml dynamically, and the OpenMP runtime. The snapshot and the
# rollback take these and no other file of that directory, which also holds llama's library.
WHISPER_LIBS=("libwhisper.so" "libggml*.so" "libomp.so")

# --- ARGUMENT PARSING ---
FORCE_REBUILD=false
MANUAL_UPGRADE=false
for arg in "$@"; do
    case "$arg" in
        --force-rebuild) FORCE_REBUILD=true ;;
        --upgrade) MANUAL_UPGRADE=true ;;
    esac
done

# --- OPENCL BUILD INPUTS (repo-pinned, no host packages) ---
# Same contract as check_llama.sh: the headers come from a pinned submodule and the import
# library is the static dlopen shim, built once per build tree and never shipped.
OPENCL_HEADERS_DIR="$PROJECT_ROOT/vendor/OpenCL-Headers"
OPENCL_SHIM_DIR="$PROJECT_ROOT/vox-commander/src/main/cpp/opencl-shim"
OPENCL_STAGE_DIR="$WHISPER_DIR/$BUILD_DIR-opencl-stub"

# --- 1. PRE-CHECK & SOURCE SNAPSHOT ---
if [ ! -f "$WHISPER_DIR/CMakeLists.txt" ]; then
    log_blue "🔄 Missing Whisper sources. Initializing submodule..."
    # -C "$PROJECT_ROOT": the pathspec is relative to the repo root, and Gradle runs this script
    # from the module directory — so an unqualified call looked for vox-commander/vox-commander/…
    # and died on "pathspec did not match any file(s)". It never showed until a machine without the
    # submodule ran it, because everywhere else already had the sources.
    git -C "$PROJECT_ROOT" submodule update --init --recursive "vox-commander/src/main/cpp/whisper.cpp"
fi

cd "$WHISPER_DIR" || exit 1
# From this call on, an exit with a non-zero status puts back the revision and the libraries this
# run changed, whether an `exit 1`, a command failing under `set -e` or a signal makes it.
vox_native_snapshot_source "Whisper.cpp" "$WHISPER_DIR"

# Check for official STABLE releases (Tags)
git fetch --tags > /dev/null 2>&1
LATEST_STABLE_TAG=$(git tag -l "v*" | sort -V | tail -1)
CURRENT_HEAD_TAG=$(git describe --tags --exact-match 2>/dev/null || echo "not-a-tag")

UPGRADE_TRIGGERED=false

if [ "$LATEST_STABLE_TAG" != "$CURRENT_HEAD_TAG" ] && [ "$LATEST_STABLE_TAG" != "" ]; then
    if [ "$MANUAL_UPGRADE" = true ]; then
        log_info "🚀 Manual upgrade requested. Switching to $LATEST_STABLE_TAG..."
        git checkout "$LATEST_STABLE_TAG" --quiet
        UPGRADE_TRIGGERED=true
    elif [ -t 0 ]; then
        # Running in a real terminal, we can ask
        log_warn "🆕 NEW STABLE RELEASE AVAILABLE: $LATEST_STABLE_TAG (You are on: $CURRENT_HEAD_TAG)"
        printf '%s❓ Do you want to upgrade Whisper.cpp and rebuild? (y/n): %s' "$YELLOW" "$NC"
        read -r REPLY
        if [[ $REPLY =~ ^[Yy]$ ]]; then
            log_info "🚀 Upgrading source to stable tag $LATEST_STABLE_TAG..."
            git checkout "$LATEST_STABLE_TAG" --quiet
            UPGRADE_TRIGGERED=true
        fi
    else
        # Running in Android Studio / Non-interactive
        log_warn "🆕 NOTE: New stable Whisper.cpp release $LATEST_STABLE_TAG is available. (You are on: $CURRENT_HEAD_TAG)"
        log_warn "💡 To upgrade, run this script manually from a terminal: ./scripts/check_whisper.sh --upgrade"
    fi
fi

# --- 2. BINARY SNAPSHOT ---
log_blue "📸 Creating safety backup of current Whisper libraries..."
vox_native_snapshot_libs "$PROJECT_JNI_DIR" "$BACKUP_DIR" "${WHISPER_LIBS[@]}"

# --- 3. BUILD EXECUTION ---
NDK_PATH=$(vox_android_ndk) || {
    # vox_android_ndk has already said why it gives no NDK: the pinned version and how to install
    # it, an override that names no folder, or no SDK to look in. This line marks where the build
    # stops.
    log_error "❌ No Android NDK this build may use: the lines above say why."
    exit 1
}

# The deploy step copies the NDK's OpenMP runtime beside libwhisper.so: the app loads it before
# the engine. It is the libomp.so of a folder named aarch64, whatever the path above that folder
# holds. It is looked for here, before a build tree is cleaned or anything is compiled, so an NDK
# without it stops the build at once. `find -L`: the NDK folder, or one below it, can be a symlink,
# as in an SDK tree assembled from them, and a find that follows none matches nothing there.
OMP_PATH=$(find -L "$NDK_PATH" -path "*/aarch64/libomp.so" | head -n 1)
if [ ! -f "$OMP_PATH" ]; then
    log_error "❌ No aarch64 libomp.so under $NDK_PATH."
    log_error "   The deploy needs it, so the build stops before it compiles."
    exit 1
fi

# From here on the run writes both trees from the sources that are checked out, so a rollback that
# checks the sources out removes both. A stop above this line leaves them as an earlier build
# configured them.
vox_native_build_trees "$WHISPER_DIR/$BUILD_DIR" "$OPENCL_STAGE_DIR"

if [ "$UPGRADE_TRIGGERED" = true ] || [ "$FORCE_REBUILD" = true ]; then
    log_warn "🔥 Cleaning build directory..."
    # :? — refuse to run at all rather than delete from / if either is somehow empty.
    rm -rf "${WHISPER_DIR:?}/${BUILD_DIR:?}"
    # The OpenCL stub's tree goes with the build tree, so the stub below is built again.
    rm -rf "${OPENCL_STAGE_DIR:?}"
fi

mkdir -p "$WHISPER_DIR/$BUILD_DIR"
cd "$WHISPER_DIR/$BUILD_DIR" || exit 1

# --- OPENCL IMPORT STUB (once per build tree) ---
OPENCL_STUB_LIB="$OPENCL_STAGE_DIR/libOpenCL.a"
if [ ! -f "$OPENCL_STUB_LIB" ]; then
    log_info "⚙️ Building the OpenCL dlopen shim (static import library, arm64)..."
    # Static, not the real loader: a linked loader lands in DT_NEEDED and a device without the
    # vendor driver then refuses to load the engine library itself. The shim resolves the driver
    # with dlopen at first use and reports zero platforms when there is none.
    cmake -S "$OPENCL_SHIM_DIR" -B "$OPENCL_STAGE_DIR" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK_PATH/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI=arm64-v8a \
      -DANDROID_PLATFORM=android-33 \
      -DCMAKE_BUILD_TYPE=Release \
      -DOPENCL_HEADERS_DIR="$OPENCL_HEADERS_DIR"
    cmake --build "$OPENCL_STAGE_DIR" --config Release -j 8
    [ -f "$OPENCL_STUB_LIB" ] || { log_error "❌ shim build did not produce libOpenCL.a"; exit 1; }
fi

if [ ! -f "CMakeCache.txt" ]; then
    log_info "⚙️ Configuring Hybrid Build (GPU/OpenCL support)..."
    if ! cmake ../.. \
      -DCMAKE_TOOLCHAIN_FILE="$NDK_PATH/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI=arm64-v8a \
      -DANDROID_PLATFORM=android-33 \
      -DCMAKE_BUILD_TYPE=Release \
      -DOpenCL_INCLUDE_DIR="$OPENCL_HEADERS_DIR" \
      -DOpenCL_LIBRARY="$OPENCL_STUB_LIB"; then
        # cmake writes its cache for a configure that fails too. Without the cache the next run
        # configures again.
        rm -f CMakeCache.txt
        exit 1
    fi
fi

log_info "🚀 Compiling..."
if ! cmake --build . --config Release -j 8; then
    exit 1
fi

# --- 4. VERIFICATION & DEPLOYMENT ---
log_blue "🧪 Verifying binary integrity..."
LIB_WHISPER=$(find . -name "libwhisper.so" | head -1)

if [ -f "$LIB_WHISPER" ] && nm -D "$LIB_WHISPER" | grep -q "whisper_init"; then
    log_info "✅ Integrity check passed. Deploying..."
    mkdir -p "$PROJECT_JNI_DIR"
    cp "$LIB_WHISPER" "$PROJECT_JNI_DIR/"
    find . -name "libggml*.so" -exec cp {} "$PROJECT_JNI_DIR/" \;
    cp "$OMP_PATH" "$PROJECT_JNI_DIR/"
    log_info "🎉 build successful and deployed."
else
    log_error "❌ Integrity check FAILED!"
    exit 1
fi
