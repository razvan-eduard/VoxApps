#!/bin/bash
# Generating and applying the vendored forks' patches.
#
# Shared by the regen scripts, the version checks, the verify script and the script that applies a
# fork's patches, so a patch is written in exactly the form the thing that applies it expects.
#
# The form matters. `git apply --3way` can only merge if the patch carries `index <pre>..<post>`
# lines and the pre-image blob is reachable in the object database. Plain `diff -u` output has
# neither, and then an upstream release that touches any line near an adaptation makes the whole
# patch fail — the sync workflow reports "did not apply", the re-vendored file stays pristine, and
# the adaptation is gone until somebody notices it is missing.
#
# With three-way, the same release merges: the adaptation survives an unrelated change, and a real
# collision arrives as conflict markers in the file, which is a thing a person can resolve.

# --- The forks --------------------------------------------------------------------------------

# name : folder : submodule of its upstream : folder in there : subdirectory to compare
VOX_FORKS=(
    "ppocr-sdk:vendor/ppocr-sdk:vendor/paddleocr-upstream:deploy/ppocr-android/ppocr-sdk:src/main"
    "wakeword:core/wakeword:vendor/openwakeword-android-kt:wakeword:src/main"
)

# vox_fork <name>
#
# The other fields of that fork's line in VOX_FORKS. Fails for a name that has none.
vox_fork() {
    local fork
    for fork in "${VOX_FORKS[@]}"; do
        if [ "${fork%%:*}" = "$1" ]; then
            echo "${fork#*:}"
            return 0
        fi
    done
    return 1
}

# --- Generating -------------------------------------------------------------------------------

# vox_patch_diff <pristine-file> <patched-file> <repo-relative-label>
#
# One file's diff, on stdout, labelled a/<label> and b/<label> so it applies with -p1 from the
# repository root. `git diff --no-index` rather than `diff -u`: it writes the index lines.
vox_patch_diff() {
    local pristine="$1" patched="$2" label="$3"
    # Exits 1 when the files differ, which is the normal case here.
    git diff --no-index --src-prefix=a/ --dst-prefix=b/ "$pristine" "$patched" 2>/dev/null \
        | sed -e "s|^diff --git a/.* b/.*|diff --git a/$label b/$label|" \
              -e "s|^--- a/.*|--- a/$label|" \
              -e "s|^+++ b/.*|+++ b/$label|" \
        || true
}

# --- Applying ---------------------------------------------------------------------------------

# vox_patch_files <patch-file>
#
# The files that the patch names, one per line, without the quotes git puts around a name that is not
# ASCII. git leaves out those that lie outside the directory it runs in, so call this where the patch
# is applied: at the repository root.
vox_patch_files() {
    git -c core.quotePath=false apply --numstat "$1" | cut -f 3
}

# vox_patch_merge_bases <fork> <repository> <patch-file>...
#
# Puts the merge bases of the fork's patches into the object database of the repository it runs in. The
# base of a file is the blob that the patch's index line names: the file as upstream had it when the
# patch was cut. It comes out of the objects of the submodule in <repository>, whose working tree can
# stand at any commit: from the commit that HEAD pins there, or else from the one that was pinned when
# the patch was committed last. A sync moves the pin and leaves the patches as they are, so the pin of
# HEAD can be newer than a patch. A shallow clone of <repository> whose history ends before that commit
# gives the pin at its end in place of the older one. A commit that the submodule lacks is fetched, once.
#
# Fails when a patch cannot be read or lacks a merge base then, and names it on stderr. Without its base
# git applies a patch directly, and can answer clean with our change on another copy of the same lines.
# A file that a patch adds needs none.
vox_patch_merge_bases() {
    local fork repo=$2 dir submodule subtree upstream commit patch depth="" rc=0 commits=() lacking=()
    fork=$(vox_fork "$1") || return 1
    IFS=: read -r dir submodule subtree _ <<< "$fork"
    shift 2
    while read -r commit; do
        commits+=("$commit")
    done < <(vox_patch_pins "$repo" "$submodule" "$dir" "$@")
    if [ "${#commits[@]}" -eq 0 ]; then
        echo "error: no commit of $submodule is pinned" >&2
        return 1
    fi

    upstream="$repo/$submodule/.git"
    for patch in "$@"; do
        vox_patch_read_bases "$upstream" "$dir" "$subtree" "$patch" "${commits[@]}" || lacking+=("$patch")
    done 2>/dev/null
    [ "${#lacking[@]}" -gt 0 ] || return 0

    # A depth makes a whole clone shallow, and without one a shallow clone gets all the history behind.
    [ "$(git --git-dir="$upstream" rev-parse --is-shallow-repository)" != true ] || depth=--depth=1
    for commit in "${commits[@]}"; do
        git --git-dir="$upstream" cat-file -e "$commit" 2>/dev/null \
            || git --git-dir="$upstream" fetch --quiet --no-tags ${depth:+"$depth"} origin "$commit"
    done
    for patch in "${lacking[@]}"; do
        vox_patch_read_bases "$upstream" "$dir" "$subtree" "$patch" "${commits[@]}" 2>/dev/null && continue
        vox_patch_has_bases "$patch"
        echo "error: ${patch##*/} cannot be read, or lacks a merge base in $submodule" >&2
        rc=1
    done
    return "$rc"
}

# vox_patch_pins <repository> <submodule> <fork-folder> <patch-file>...
#
# The commits of the submodule that the patches can have been cut against, each once: the one that HEAD
# pins, then the one that was pinned when each patch was committed last.
vox_patch_pins() {
    local repo=$1 submodule=$2 dir=$3 patch commit
    shift 3
    {
        echo HEAD
        for patch in "$@"; do
            git -C "$repo" rev-list -1 HEAD -- "$dir/patches/${patch##*/}"
        done
    } | while read -r commit; do
        git -C "$repo" ls-tree "$commit" "$submodule"
    done | awk '!seen[$3]++ { print $3 }'
}

# vox_patch_read_bases <git-dir> <fork-folder> <folder-in-the-submodule> <patch-file> <commit>...
#
# Writes the files of the patch as they stand in one commit after the other, until none of its merge
# bases is lacking.
vox_patch_read_bases() {
    local upstream=$1 dir=$2 subtree=$3 patch=$4 commit file
    shift 4
    for commit in "$@"; do
        vox_patch_files "$patch" | while read -r file; do
            git --git-dir="$upstream" cat-file blob "$commit:$subtree/${file#"$dir"/}" \
                | git hash-object -w --stdin
        done >/dev/null
        ! vox_patch_has_bases "$patch" || return 0
    done
    return 1
}

# vox_patch_has_bases <patch-file>
#
# git makes an index of the merge bases out of the index lines. That fails for a file with no such line
# and for a short id that names nothing here, but takes an id of full length unseen. What fails for that
# one is to write the tree of the index, which needs each of its objects.
vox_patch_has_bases() {
    (
        index=$(mktemp) || exit 1
        trap 'rm -f "$index"' EXIT
        git apply --build-fake-ancestor="$index" "$1" || exit 1
        GIT_INDEX_FILE=$index git write-tree >/dev/null || exit 1
    )
}

# vox_patch_apply_3way <patch-file>
#
# Applies <patch-file> to the working tree, merging rather than refusing when upstream has moved. The
# merge base has to be in the object database, where vox_patch_merge_bases puts it: the file as it was
# when the patch was cut, which is what the patch's index lines name. Without it git applies the patch
# directly, and refuses it when upstream has touched a line near one of ours.
#
# What git says of the patch goes to stderr, in English whatever the locale, for a caller that reads it.
# Echoes one word and returns:
#   clean     0   applied, whether or not upstream had drifted
#   conflict  1   applied with conflict markers — a person has to resolve them
#   failed    1   could not apply at all: the files are as they were, though staged
#
# `git apply --3way` exits 1 when it leaves markers behind, as it does when it refuses a patch. The
# index tells the two apart: a file with markers in it is unmerged there.
#
# --3way applies to the index as well, and refuses a file whose copy in the working tree differs from
# the one there. After a re-vendor, which stages nothing, every file of a patch does. So this patch's
# own files are staged first, those and no others, and after failed they stay staged, as the working
# tree has them. One that upstream has dropped is staged as gone, or git would put back the copy that
# the index holds and patch that. One that an earlier patch left unmerged must not be staged, which
# would mark it resolved with the markers in it: git refuses the whole of a patch that names such a
# file, so the answer is failed, with nothing staged.
vox_patch_apply_3way() {
    local patch="$1"

    if [ -n "$(vox_patch_conflicts "$patch")" ]; then
        vox_patch_conflicts "$patch" \
            | sed -e 's/^/error: /' -e 's/$/: unmerged, so none of the patch is applied/' >&2
        echo failed; return 1
    fi
    { vox_patch_files "$patch" | git update-index --add --remove --stdin; } >/dev/null 2>&1

    if LC_ALL=C git apply --3way "$patch" >/dev/null; then
        echo clean; return 0
    fi
    if [ -n "$(vox_patch_conflicts "$patch")" ]; then
        echo conflict; return 1
    fi
    echo failed; return 1
}

# vox_patch_conflicts <patch-file>
#
# Which of the patch's own files are unmerged, one per line. After the call above has answered conflict
# for the patch, those are the files it left conflict markers in.
vox_patch_conflicts() {
    local file
    vox_patch_files "$1" 2>/dev/null | while read -r file; do
        git -c core.quotePath=false diff --name-only --diff-filter=U -- "$file" 2>/dev/null
    done
}
