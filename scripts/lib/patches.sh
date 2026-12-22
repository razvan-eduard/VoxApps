#!/bin/bash
# Generating and applying the vendored forks' patches.
#
# Shared by the regen scripts, the verify script and the sync workflows, so a patch is written in
# exactly the form the thing that applies it expects.
#
# The form matters. `git apply --3way` can only merge if the patch carries `index <pre>..<post>`
# lines and the pre-image blob is reachable in the object database. Plain `diff -u` output has
# neither, and then an upstream release that touches any line near an adaptation makes the whole
# patch fail — the sync workflow reports "did not apply", the re-vendored file stays pristine, and
# the adaptation is gone until somebody notices it is missing.
#
# With three-way, the same release merges: the adaptation survives an unrelated change, and a real
# collision arrives as conflict markers in the file, which is a thing a person can resolve.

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

# vox_patch_apply_3way <patch-file> [pristine-file ...]
#
# Applies <patch-file> to the working tree, merging rather than refusing when upstream has moved.
# Each pristine file is written into the object database first, because that is what the patch's
# index lines name as the merge base: the file as it was when the patch was cut. Without it git
# applies the patch directly, and refuses it when upstream has touched a line near one of ours.
#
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
    local patch="$1"; shift
    local pristine

    for pristine in "$@"; do
        [ -f "$pristine" ] && git hash-object -w "$pristine" >/dev/null 2>&1
    done

    if [ -n "$(vox_patch_conflicts "$patch")" ]; then
        echo failed; return 1
    fi
    { vox_patch_files "$patch" | git update-index --add --remove --stdin; } >/dev/null 2>&1

    if git apply --3way "$patch" >/dev/null 2>&1; then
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
