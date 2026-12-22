#!/bin/bash
set -uo pipefail

# Applies the patches of a vendored fork to the tree as it stands, and reports on each of them. It is for
# a fork whose source has just been replaced by that of another upstream version, as a sync does it.
#
# Usage: apply_vendored_patches.sh <module> [--rejects <dir>]
#
# Every patch under the fork's patches/ is merged in, in name order, by vox_patch_apply_3way, which
# stages the files of the patch. The merge bases come from vox_patch_merge_bases.
#
# The report goes to stdout: a line for each patch with its outcome, and below one that is not clean its
# files and its reject output. The files are those with conflict markers in them, or all that the patch
# names when git has applied none of it. The reject output is what git says of the patch, and after a
# conflict the conflicted sections as the tree has them.
#
# With --rejects, <dir> gets the reject output of each such patch as <patch>.rej, and section.md, the
# part of a pull request's body that names them all. They take the place of what an earlier run left
# there. A <dir> that is not absolute is one under the repository root.
#
# Exit status:
#   0  every patch is clean
#   3  at least one is not
#   1  no verdict. The tree, the index and <dir> are as they were when the module is unknown, has no
#      patches or no upstream checked out, has a file that is unmerged, or when a patch cannot be read or
#      lacks a merge base. A <dir> that cannot be written to ends the run at that point.
# 3 and not 2, since a shell ends with 1, 2 or more than 125 for a fault of its own.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"
cd "$VOX_ROOT" || exit 1

# GitHub refuses a body of more than 65,536 characters. What section.md quotes takes half of that at
# most, an equal share for each patch, and leaves the other half to the names and the rest of the body.
QUOTED_BYTES=32768

stop() { log_error "❌ $1"; exit 1; }

# quote <file> <bytes>
#
# The file as a Markdown code block. The fence is longer than any run of backticks in the text, so no
# line of it ends the block. The text is cut before the first line that does not fit in <bytes>, the two
# fences that it needs counted, and a note says so.
quote() {
    LC_ALL=C awk -v room="$2" '
        BEGIN { fence = "```" }
        !cut {
            longer = fence
            for (rest = $0; match(rest, /`+/); rest = substr(rest, RSTART + RLENGTH))
                while (length(longer) <= RLENGTH) longer = longer "`"
            size += length($0) + 1
            cut = size + 2 * length(longer) > room
        }
        !cut { kept[++count] = $0; fence = longer }
        END {
            print fence
            for (i = 1; i <= count; i++) print kept[i]
            print fence
            if (cut) printf "\nCut after %d of %d lines. The log of the run has them all.\n", count, NR
        }' "$1"
}

MODULE=""
REJECTS=""
while [ $# -gt 0 ]; do
    case "$1" in
        --rejects)
            REJECTS=${2:-}
            [ -n "$REJECTS" ] || stop "--rejects needs a folder."
            shift ;;
        -*) stop "Unknown option: $1" ;;
        *)
            [ -z "$MODULE" ] || stop "One module at a time, not $MODULE and $1."
            MODULE=$1 ;;
    esac
    shift
done

FORK=$(vox_fork "$MODULE") || stop "No fork is named '$MODULE'. The modules: ${VOX_FORKS[*]%%:*}"
IFS=: read -r DIR SUBMODULE _ <<< "$FORK"
PATCHES=("$DIR"/patches/*.patch)
[ -f "${PATCHES[0]}" ] || stop "No patches found under $DIR/patches/."
[ -e "$SUBMODULE/.git" ] \
    || stop "No upstream checked out at $SUBMODULE. Run: git submodule update --init $SUBMODULE"
UNMERGED=$(git -c core.quotePath=false diff --name-only --diff-filter=U -- "$DIR" | paste -s -d ' ' -)
[ -z "$UNMERGED" ] || stop "Resolve and stage first what is unmerged: $UNMERGED"
vox_patch_merge_bases "$MODULE" . "${PATCHES[@]}" || stop "No patch is applied."
if [ -n "$REJECTS" ]; then
    { mkdir -p "$REJECTS" && rm -f "$REJECTS"/*.patch.rej "$REJECTS/section.md"; } \
        || stop "Cannot write to $REJECTS."
fi

SCRATCH=$(mktemp -d) || stop "mktemp made no scratch folder."
trap 'rm -rf "$SCRATCH"' EXIT
REJECTED=()
for PATCH in "${PATCHES[@]}"; do
    NAME=$(basename "$PATCH")
    case "$(vox_patch_apply_3way "$PATCH" 2> "$SCRATCH/said")" in
        clean)
            echo "✅ $NAME: clean"
            continue ;;
        conflict)
            SIGN="⚠️"
            SAYS='conflict. These files have conflict markers ("ours" is upstream, "theirs" is the patch):'
            vox_patch_conflicts "$PATCH" > "$SCRATCH/files"
            cp "$SCRATCH/said" "$SCRATCH/reject"
            while read -r FILE; do git diff -- "$FILE"; done < "$SCRATCH/files" >> "$SCRATCH/reject" ;;
        *)
            SIGN="❌"
            SAYS="failed. git applies a patch whole or not at all, so all of its files lack our change:"
            vox_patch_files "$PATCH" > "$SCRATCH/files"
            # Before git refuses a patch it says of each file that would take it that it was applied.
            grep -v "^Applied patch to '" "$SCRATCH/said" > "$SCRATCH/reject" ;;
    esac
    echo "$SIGN $NAME: $SAYS"
    sed 's/^/   /' "$SCRATCH/files"
    sed 's/^/   | /' "$SCRATCH/reject"

    REJECTED+=("$NAME")
    [ -z "$REJECTS" ] || cp "$SCRATCH/reject" "$REJECTS/$NAME.rej" || stop "Cannot write to $REJECTS."
    {
        printf "\n\`%s\`: %s\n\n" "$NAME" "$SAYS"
        sed "s/.*/- \`&\`/" "$SCRATCH/files"
        echo
    } > "$SCRATCH/$NAME.md"
done
[ "${#REJECTED[@]}" -gt 0 ] || exit 0

if [ -n "$REJECTS" ]; then
    {
        echo "**⚠️ Manual merge needed** — ${#REJECTED[@]} of the ${#PATCHES[@]} patches under \`$DIR/patches/\` did not apply cleanly. Everything else is merged."
        for NAME in "${REJECTED[@]}"; do
            cat "$SCRATCH/$NAME.md" || exit 1
            quote "$REJECTS/$NAME.rej" $((QUOTED_BYTES / ${#REJECTED[@]})) || exit 1
        done
        echo
        echo "After resolving, regenerate the patches with \`./scripts/vox patches regen $MODULE\`."
    } > "$REJECTS/section.md" || stop "Cannot write to $REJECTS."
fi
exit 3
