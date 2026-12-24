#!/bin/bash
# The snapshot and the rollback of a native build. Sourced, after scripts/lib/common.sh, by
# check_llama.sh and check_whisper.sh.
#
# A build script calls vox_native_snapshot_source before it can check out another revision of the
# engine's sources, vox_native_snapshot_libs before it can write a library, and
# vox_native_build_trees before it writes a build tree. From the first of those calls on, the
# script's EXIT trap is vox_native_exit, which runs vox_native_rollback when the script ends with a
# non-zero status, and an INT, a TERM or a HUP ends the script through that trap with the status a
# shell reports for the signal. A failure exit therefore only has to exit: whichever line it is on,
# and whether an `exit 1`, a command failing under `set -e` or one of those signals makes it, what
# the run changed is put back. bash runs the trap of a signal once the command it waits for has
# ended.

# vox_native_snapshot_source <engine name> <source directory>
#
# Records the commit the engine's sources are checked out at, with no build tree, then sets the EXIT
# trap and the three signal traps. Returns non-zero, with nothing recorded and no trap set, when git
# names no commit.
vox_native_snapshot_source() {
    local rev
    rev=$(git -C "$2" rev-parse HEAD) || return 1
    [ -n "$rev" ] || return 1
    VOX_NATIVE_NAME=$1
    VOX_NATIVE_SOURCE_DIR=$2
    VOX_NATIVE_TREES=()
    VOX_NATIVE_REV=$rev
    VOX_NATIVE_SNAPSHOT=false
    trap vox_native_exit EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP
}

# vox_native_build_trees <build tree>...
#
# Records the build trees, at the point where the run starts to write them from the sources that
# are checked out. Before this call the run has written none: the trees, when there are any, are
# those of an earlier build.
vox_native_build_trees() {
    VOX_NATIVE_TREES=("$@")
}

# vox_native_snapshot_libs <jniLibs directory> <backup directory> <pattern>...
#
# Records the engine's own libraries: the files of the jniLibs directory that match one of the
# `find -name` patterns, which name what the build script deploys. The backup directory is emptied,
# then each own library is copied into it with its times and its name is added to the recorded
# list, so the backup holds what jniLibs holds at this call and no file of an earlier run. A file
# that matches no pattern is another engine's: it is not copied, and a rollback neither writes nor
# removes it.
#
# Returns non-zero when the backup was not written whole; a rollback then leaves jniLibs as it is.
vox_native_snapshot_libs() {
    local lib
    VOX_NATIVE_SNAPSHOT=false
    VOX_NATIVE_JNI_DIR=$1
    VOX_NATIVE_BACKUP_DIR=$2
    shift 2
    VOX_NATIVE_PATTERNS=("$@")
    VOX_NATIVE_RECORDED=()
    rm -rf "${VOX_NATIVE_BACKUP_DIR:?}" || return 1
    mkdir -p "$VOX_NATIVE_BACKUP_DIR" || return 1
    while IFS= read -r lib; do
        cp -p "$lib" "$VOX_NATIVE_BACKUP_DIR/" || return 1
        VOX_NATIVE_RECORDED+=("${lib##*/}")
    done < <(vox_native_own_libs "$VOX_NATIVE_JNI_DIR")
    VOX_NATIVE_SNAPSHOT=true
}

# vox_native_own_libs <directory>
#
# Prints the path of each file of the directory that matches one of the engine's patterns, one a
# line, and nothing for a directory that does not exist.
vox_native_own_libs() {
    local pattern names=()
    [ -d "$1" ] || return 0
    for pattern in "${VOX_NATIVE_PATTERNS[@]}"; do
        names+=(-o -name "$pattern")
    done
    find "$1" -mindepth 1 -maxdepth 1 -type f \( "${names[@]:1}" \)
}

# vox_native_rollback
#
# Puts back what the run changed since the snapshots, from the source directory: the script can be
# inside a build tree that this removes.
#
# The sources are checked out at the recorded commit when they are at another one. That checkout is
# a change of source revision, so the build trees this run began to write from the other revision,
# those vox_native_build_trees recorded, are removed with it. A run that moved no source keeps its
# trees, and so does a run that ends before it records them: they are still configured from the
# commit the sources go back to.
#
# When the libraries were recorded, the recorded list says what jniLibs held. A recorded library
# that differs from its copy in the backup, or is gone, is copied back with its times. An own
# library whose name is not in the list is removed. A recorded library whose copy is gone from the
# backup can be neither compared nor copied back: it is left as it is and the rollback fails.
#
# Says and does nothing when the run changed neither. Returns non-zero when a step fails.
vox_native_rollback() {
    local lib name tree at known failed=false
    local restore=() lost=() remove=()

    cd "$VOX_NATIVE_SOURCE_DIR" || return 1
    at=$(git -C "$VOX_NATIVE_SOURCE_DIR" rev-parse HEAD 2>/dev/null)
    if [ "$VOX_NATIVE_SNAPSHOT" = true ]; then
        for name in "${VOX_NATIVE_RECORDED[@]}"; do
            if [ ! -f "$VOX_NATIVE_BACKUP_DIR/$name" ]; then
                lost+=("$name")
            elif ! cmp -s "$VOX_NATIVE_BACKUP_DIR/$name" "$VOX_NATIVE_JNI_DIR/$name"; then
                restore+=("$name")
            fi
        done
        while IFS= read -r lib; do
            known=false
            for name in "${VOX_NATIVE_RECORDED[@]}"; do
                [ "$name" != "${lib##*/}" ] || known=true
            done
            [ "$known" = true ] || remove+=("$lib")
        done < <(vox_native_own_libs "$VOX_NATIVE_JNI_DIR")
    fi
    if [ "$at" = "$VOX_NATIVE_REV" ] \
            && [ $((${#restore[@]} + ${#lost[@]} + ${#remove[@]})) -eq 0 ]; then
        return 0
    fi

    log_error "🚨 BUILD FAILED! Initiating automatic rollback..."
    if [ "$at" != "$VOX_NATIVE_REV" ]; then
        log_warn "🔄 Rolling back $VOX_NATIVE_NAME source to revision: $VOX_NATIVE_REV"
        if git -C "$VOX_NATIVE_SOURCE_DIR" checkout "$VOX_NATIVE_REV" --quiet; then
            for tree in "${VOX_NATIVE_TREES[@]}"; do
                log_warn "🔥 Removing the build tree ${tree##*/}..."
                rm -rf "${tree:?}" || failed=true
            done
        else
            failed=true
        fi
    fi
    for name in "${restore[@]}"; do
        log_warn "📦 Restoring previous stable $name to jniLibs..."
        { mkdir -p "$VOX_NATIVE_JNI_DIR" \
            && cp -p "$VOX_NATIVE_BACKUP_DIR/$name" "$VOX_NATIVE_JNI_DIR/"; } || failed=true
    done
    for name in "${lost[@]}"; do
        log_error "❌ The backup copy of $name is gone: jniLibs keeps what it holds under that name."
        failed=true
    done
    for lib in "${remove[@]}"; do
        log_warn "🧹 Removing ${lib##*/}: jniLibs did not hold it before this build..."
        rm -f "$lib" || failed=true
    done
    [ "$failed" = false ] || return 1
    log_info "✅ Rollback complete. Application remains functional at previous stable state."
}

# vox_native_exit
#
# The EXIT trap. Ignores INT, TERM and HUP from its first line on, so no further signal ends the
# script while it puts a file back. Leaves a script that ends with status 0 alone. For any other
# status it runs vox_native_rollback, says so when a step of it failed, and ends the script with
# that status.
vox_native_exit() {
    local status=$?
    trap '' INT TERM HUP
    trap - EXIT
    if [ "$status" -ne 0 ] && ! vox_native_rollback; then
        log_error "❌ Rollback incomplete: $VOX_NATIVE_NAME may not be at $VOX_NATIVE_REV again,"
        log_error "   or jniLibs may not hold the libraries it held before this build."
    fi
    exit "$status"
}
