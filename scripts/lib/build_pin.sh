#!/bin/bash
# The build pins of the two native runtimes. Sourced, after scripts/lib/common.sh, by the pin scripts
# and by the publish scripts.
#
# A pin is the address of a published runtime: its release tag carries the pin's first 12
# characters. What each pin covers is written here and nowhere else, so the pin and the publish
# scripts' check for uncommitted changes always read the same paths.

# vox_build_pin_inputs <llama|whisper>
#
# Puts the engine's pin inputs in VOX_PIN_INPUTS, as git pathspecs from the repository root: the
# sources and the build configuration its library is compiled from. A directory stands for every
# tracked file under it, less what vox_build_pin_only_inputs drops.
vox_build_pin_inputs() {
    case "${1:-}" in
        llama)
            VOX_PIN_INPUTS=(
                vox-commander/src/main/cpp/llama.cpp
                vox-commander/src/main/cpp/llama_jni.cpp
                vox-commander/src/main/cpp/llama-build
                vox-commander/src/main/cpp/opencl-shim
            ) ;;
        whisper)
            VOX_PIN_INPUTS=(
                vox-commander/src/main/cpp/whisper.cpp
                vox-commander/src/main/cpp/native-lib.cpp
                vox-commander/src/main/cpp/CMakeLists.txt
                vox-commander/src/main/cpp/opencl-shim
            ) ;;
        *) return 1 ;;
    esac
}

# vox_build_pin_only_inputs
#
# A filter for lines that end in a path, written as git stores it: it drops the lines of a
# .gitignore file. Such a file sits under an input directory for git alone, beside the build trees
# it lists, and no build reads it. It is a pipe stage rather than an exclude pathspec because
# `git ls-files` matches an exclude pathspec as written only when it begins with the leading
# directory the other pathspecs share. LC_ALL=C makes grep compare bytes, so a path that is not
# valid in the locale's encoding passes like any other.
vox_build_pin_only_inputs() {
    LC_ALL=C grep -v '/\.gitignore$' || [ $? -eq 1 ]
}

# vox_build_pin <llama|whisper>
#
# Prints the engine's pin: the git blob id of its inputs' index entries, one line each of mode,
# object id, stage and path. The path is hashed beside the content, so an input that is renamed
# with every byte unchanged moves the pin. -z gives each path as the index stores it, unquoted,
# and tr, on bytes under LC_ALL=C, turns the NUL after each entry into a newline.
# --error-unmatch makes the listing fail when one of the named inputs matches no index entry.
# Prints nothing and returns non-zero then, and when git cannot list the inputs or lists none.
vox_build_pin() {
    local entries
    vox_build_pin_inputs "${1:-}" || return 1
    entries=$(set -o pipefail
              git -C "$VOX_ROOT" ls-files -s -z --error-unmatch -- "${VOX_PIN_INPUTS[@]}" \
                  | LC_ALL=C tr '\0' '\n' | vox_build_pin_only_inputs) || return 1
    [ -n "$entries" ] || return 1
    printf '%s\n' "$entries" | git -C "$VOX_ROOT" hash-object --stdin
}

# vox_build_pin_uncommitted <llama|whisper>
#
# Prints the entries of `git status --porcelain -z` over the engine's pin inputs, one a line: a
# two-letter state, a space and the path as git stores it, unquoted. An entry stands for a path
# under an input whose index entry differs from HEAD or whose file differs from its index entry,
# and for an untracked file under an input directory, whatever status.showUntrackedFiles says. A
# rename is two entries, the path that went and the path that came. A submodule has one entry, for
# a checked-out commit or a tracked file of its own that differs; its untracked files are not
# looked at, since an engine's build trees can be untracked files of its submodule. The lines pass
# through vox_build_pin_only_inputs, as the pin's do.
#
# Not seen: an untracked file that an ignore rule matches, and a change to the file of an index
# entry marked assume-unchanged or skip-worktree.
#
# Prints nothing when it sees no change, and returns non-zero when git or a filter fails.
vox_build_pin_uncommitted() {
    vox_build_pin_inputs "${1:-}" || return 1
    (
        set -o pipefail
        git -C "$VOX_ROOT" status --porcelain -z --no-renames --untracked-files=all \
            --ignore-submodules=untracked -- "${VOX_PIN_INPUTS[@]}" \
            | LC_ALL=C tr '\0' '\n' | vox_build_pin_only_inputs
    )
}

# vox_build_pin_require_committed <llama|whisper>
#
# The gate of a publish. The pin reads the index and the libraries are built from the working tree,
# so a tag names the build it holds only when every pin input is as committed. Returns 0 then;
# otherwise names each changed path through log_error and returns 1.
vox_build_pin_require_committed() {
    local engine="${1:-}" changes line
    if ! changes=$(vox_build_pin_uncommitted "$engine"); then
        log_error "❌ Cannot read the state of the $engine build-pin inputs."
        return 1
    fi
    [ -n "$changes" ] || return 0
    log_error "❌ Not publishing: the $engine build-pin inputs have uncommitted changes."
    while IFS= read -r line; do
        log_error "   $line"
    done <<< "$changes"
    log_error "   The release tag is computed from the index, the libraries from the working tree."
    log_error "   Commit the change or undo it, build again from that state, then publish."
    return 1
}
