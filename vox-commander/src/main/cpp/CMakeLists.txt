cmake_minimum_required(VERSION 3.22)
project(whisper_android)

set(CMAKE_CXX_STANDARD 17)

# --- OPENCL INPUTS ---
# Kernel embedding runs python on the build host while everything else cross-compiles, so
# program lookup must escape the NDK sysroot. Headers and the import stub arrive as -D inputs
# from check_whisper.sh: the headers are the vendor/OpenCL-Headers submodule, the stub is built
# from opencl-shim/ beside this file.
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)

# Whisper configuration. OpenCL over Vulkan for the same reason as the llama build: the Adreno
# Vulkan driver aborts creating compute pipelines, while the OpenCL stack is the one Qualcomm
# maintains for this hardware, with the Adreno-tuned kernels on.
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL ON CACHE BOOL "" FORCE)
set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

# --- MACHINE-INDEPENDENT BUILD (no build-host identity in the binary) ---
# Same reason as the llama build: ggml's GGML_ASSERT bakes __FILE__ into .rodata, so the absolute
# build path survives a strip. -ffile-prefix-map neutralises the prefix in __FILE__ and debug
# info; --build-id=none drops the linker's per-build hash. Set before the submodule so it covers
# whisper's and ggml's own sources.
get_filename_component(VOX_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${VOX_REPO_ROOT}=.")
add_link_options("-Wl,--build-id=none")

# --- 16 KB PAGES ---
# Same reason as the llama build: the loader maps a LOAD segment only where its alignment covers the
# device's page size, and this NDK's linker aligns to 4 KB unless told otherwise.
add_link_options("-Wl,-z,max-page-size=16384")

add_subdirectory(whisper.cpp)

# With debug info on, clang writes the source path of every OpenMP region into .rodata, for the
# OpenMP runtime to report, and -ffile-prefix-map does not reach that string. The two targets that
# compile OpenMP regions therefore build without debug info, which puts the word "unknown" in its
# place; their function names stay in the symbol table.
target_compile_options(ggml-base PRIVATE -g0)
target_compile_options(ggml-cpu PRIVATE -g0)

add_library(
    whisper_final 
    SHARED
    native-lib.cpp
)

set_target_properties(whisper_final PROPERTIES OUTPUT_NAME "whisper")

target_include_directories(
    whisper_final
    PRIVATE
    whisper.cpp/include
    whisper.cpp/ggml/include
)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(
    whisper_final
    PRIVATE
    whisper
    # No per-backend entry: ggml's umbrella target links and defines its compiled-in backends
    # itself, same as the llama build. A backend named here breaks the link as soon as the backend
    # selection above stops building it.
    ggml-base
    ${log-lib}
    ${android-lib}
)
