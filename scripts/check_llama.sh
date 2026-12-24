#!/bin/bash
set -e

# Builds libllama.so (llama.cpp + JNI wrapper, hybrid CPU+OpenCL, static ggml) and deploys it
# beside the other jniLibs. Same shape as check_whisper.sh. The GPU inputs come from this
# repository, not from host packages: the Khronos headers, a submodule, compile in, and the import
# library ggml links against is the static dlopen shim in vox-commander/src/main/cpp/opencl-shim,
# built once per build tree — nothing OpenCL lands in the final library's DT_NEEDED, and the
# device's own vendor libOpenCL.so is resolved at first use (declared via uses-native-library), or
# reported absent as zero platforms. How much runs on the GPU is decided per model load
# (n_gpu_layers through the JNI), not here.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/native_rollback.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/native_rollback.sh"

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA_DIR="$PROJECT_ROOT/vox-commander/src/main/cpp/llama.cpp"
WRAPPER_DIR="$PROJECT_ROOT/vox-commander/src/main/cpp/llama-build"
PROJECT_JNI_DIR="$PROJECT_ROOT/vox-commander/src/main/jniLibs/arm64-v8a"
BACKUP_DIR="$PROJECT_ROOT/scripts/.llama_backup"
BUILD_DIR="build-android"

# --- OPENCL BUILD INPUTS (repo-pinned, no host packages) ---
OPENCL_HEADERS_DIR="$PROJECT_ROOT/vendor/OpenCL-Headers"
OPENCL_SHIM_DIR="$PROJECT_ROOT/vox-commander/src/main/cpp/opencl-shim"
OPENCL_STAGE_DIR="$WRAPPER_DIR/$BUILD_DIR-opencl-stub"

FORCE_REBUILD=false
MANUAL_UPGRADE=false
for arg in "$@"; do
    case "$arg" in
        --force-rebuild) FORCE_REBUILD=true ;;
        --upgrade) MANUAL_UPGRADE=true ;;
    esac
done

# --- 1. PRE-CHECK & SOURCE SNAPSHOT ---
if [ ! -f "$LLAMA_DIR/CMakeLists.txt" ]; then
    log_blue "🔄 Missing llama.cpp sources. Initializing submodule..."
    # -C "$PROJECT_ROOT": the pathspec is relative to the repo root, and a direct run of this script
    # starts in the caller's folder.
    git -C "$PROJECT_ROOT" submodule update --init "vox-commander/src/main/cpp/llama.cpp"
fi

cd "$LLAMA_DIR" || exit 1
# From this call on, an exit with a non-zero status puts back the revision and the library this
# run changed, whether an `exit 1`, a command failing under `set -e` or a signal makes it.
vox_native_snapshot_source "llama.cpp" "$LLAMA_DIR"

git fetch --tags > /dev/null 2>&1
# llama.cpp releases are b-number tags, not semver.
LATEST_STABLE_TAG=$(git tag -l "b[0-9]*" | sort -V | tail -1)
CURRENT_HEAD_TAG=$(git describe --tags --exact-match 2>/dev/null || echo "not-a-tag")

UPGRADE_TRIGGERED=false

if [ "$LATEST_STABLE_TAG" != "$CURRENT_HEAD_TAG" ] && [ "$LATEST_STABLE_TAG" != "" ]; then
    if [ "$MANUAL_UPGRADE" = true ]; then
        log_info "🚀 Manual upgrade requested. Switching to $LATEST_STABLE_TAG..."
        git checkout "$LATEST_STABLE_TAG" --quiet
        UPGRADE_TRIGGERED=true
    elif [ -t 0 ]; then
        log_warn "🆕 NEW RELEASE AVAILABLE: $LATEST_STABLE_TAG (You are on: $CURRENT_HEAD_TAG)"
        printf '%s❓ Do you want to upgrade llama.cpp and rebuild? (y/n): %s' "$YELLOW" "$NC"
        read -r REPLY
        if [[ $REPLY =~ ^[Yy]$ ]]; then
            log_info "🚀 Upgrading source to tag $LATEST_STABLE_TAG..."
            git checkout "$LATEST_STABLE_TAG" --quiet
            UPGRADE_TRIGGERED=true
        fi
    else
        log_warn "🆕 NOTE: New llama.cpp release $LATEST_STABLE_TAG is available. (You are on: $CURRENT_HEAD_TAG)"
        log_warn "💡 To upgrade, run this script manually from a terminal: ./scripts/check_llama.sh --upgrade"
    fi
fi

# --- 2. BINARY SNAPSHOT ---
# Only this engine's library: the directory also holds whisper's libraries, which this build
# neither deploys nor restores.
log_blue "📸 Creating safety backup of current libllama.so..."
vox_native_snapshot_libs "$PROJECT_JNI_DIR" "$BACKUP_DIR" "libllama.so"

# --- 3. BUILD EXECUTION ---
NDK_PATH=$(vox_android_ndk) || {
    # vox_android_ndk has already said why it gives no NDK: the pinned version and how to install
    # it, an override that names no folder, or no SDK to look in. This line marks where the build
    # stops.
    log_error "❌ No Android NDK this build may use: the lines above say why."
    exit 1
}

# The deploy step strips the library with this tool, which a Windows NDK names llvm-strip.exe. It
# is looked for here, before a build tree is cleaned or anything is compiled, so an NDK without it
# stops the build at once. `find -L`: this folder, or one below it, can be a symlink, as in an SDK
# tree assembled from them, and a find that follows none matches nothing there.
STRIP_TOOL=$(find -L "$NDK_PATH/toolchains/llvm/prebuilt" \
    \( -name "llvm-strip" -o -name "llvm-strip.exe" \) | head -1)
if [ -z "$STRIP_TOOL" ]; then
    log_error "❌ No llvm-strip under $NDK_PATH/toolchains/llvm/prebuilt."
    log_error "   The deploy needs it, so the build stops before it compiles."
    exit 1
fi

# From here on the run writes both trees from the sources that are checked out, so a rollback that
# checks the sources out removes both. A stop above this line leaves them as an earlier build
# configured them.
vox_native_build_trees "$WRAPPER_DIR/$BUILD_DIR" "$OPENCL_STAGE_DIR"

if [ "$UPGRADE_TRIGGERED" = true ] || [ "$FORCE_REBUILD" = true ]; then
    log_warn "🔥 Cleaning build directory..."
    # :? — refuse to run at all rather than delete from / if either is somehow empty.
    rm -rf "${WRAPPER_DIR:?}/${BUILD_DIR:?}"
    # The OpenCL stub's tree goes with the build tree, so the stub below is built again.
    rm -rf "${OPENCL_STAGE_DIR:?}"
fi

mkdir -p "$WRAPPER_DIR/$BUILD_DIR"
cd "$WRAPPER_DIR/$BUILD_DIR" || exit 1

# --- 3a. OPENCL IMPORT STUB (once per build tree) ---
# ggml's OpenCL backend links against this library, so it is cross-compiled first, into its own
# tree. It is a static archive: its code goes into libllama.so, and the archive itself is not
# deployed. Its source is an input of the build pin (scripts/lib/build_pin.sh). The device's vendor
# driver is what actually answers at runtime.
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
    log_info "⚙️ Configuring hybrid build (CPU + OpenCL/Adreno, static ggml, no OpenMP)..."
    if ! cmake .. \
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
LIB_LLAMA=$(find . -name "libllama.so" | head -1)

# The JNI export is the check: the wrapper is built with hidden visibility, so Java_* symbols are
# exactly what must survive — an .so that lost them loads and then does nothing.
if [ -f "$LIB_LLAMA" ] && nm -D "$LIB_LLAMA" | grep -q "Java_com_voxapps_llamacpp"; then
    log_info "✅ Integrity check passed. Deploying..."
    mkdir -p "$PROJECT_JNI_DIR"
    cp "$LIB_LLAMA" "$PROJECT_JNI_DIR/"
    # Stripped at deploy time: publish_llama_libs.sh uploads this file as it is, so the release
    # asset never passes through AGP's strip task, and unstripped it is mostly debug symbols. The
    # dynamic (Java_*) symbols survive; the unstripped original stays in the build directory for
    # symbolication.
    "$STRIP_TOOL" --strip-unneeded "$PROJECT_JNI_DIR/libllama.so"
    log_info "🎉 build successful and deployed ($(du -h "$PROJECT_JNI_DIR/libllama.so" | cut -f1) stripped)."
else
    log_error "❌ Integrity check FAILED!"
    exit 1
fi
