#!/bin/bash
set -uo pipefail

# Puts upstream's source in the place of a vendored fork's, and names each file that upstream has added or
# removed. A re-vendor is a wholesale copy of someone else's tree, and a file that comes with it is what a
# person is least likely to notice in the diff.
#
# Usage: revendor_fork.sh <module> [--section <file>]
#
# The source is the whole folder that verify_vendored_patches.sh compares. It becomes that of the commit
# which the submodule of the upstream has checked out, and nothing else that lies in the submodule comes
# along. The new files are staged, those too that .gitignore hides, so that a commit has all of them. Our
# patches are not in them: apply_vendored_patches.sh merges those in. A submodule that upstream has inside
# the folder is a commit of another repository, and is named beside the files: it is not copied.
#
# What upstream had before is what the fork had, less the files that our patches add, and with those that
# they leave out. The report goes to stdout. With --section, <file> gets the part of a pull request's body
# that lists the names, and is empty when there are none. A <file> that is not absolute is one under the
# repository root.
#
# Exit status: 0, or 1 when the source cannot be replaced. It is as it was then when the module is unknown,
# when its upstream is not checked out or has no such folder, when <file> cannot be written to, and when
# the source holds a change that is not committed, which would be lost.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"
# shellcheck source=scripts/lib/pr_body.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/pr_body.sh"
cd "$VOX_ROOT" || exit 1

stop() { log_error "❌ $1"; exit 1; }

MODULE=${1:-}
SECTION=""
if [ $# -gt 1 ]; then
    { [ $# -eq 3 ] && [ "$2" = --section ] && [ -n "$3" ]; } \
        || stop "After the module comes --section <file>, or nothing."
    SECTION=$3
fi

FORK=$(vox_fork "$MODULE") || exit 1
IFS=: read -r DIR SUBMODULE SUBTREE SUBDIR <<< "$FORK"
SOURCE=$DIR/$SUBDIR
[ -e "$SUBMODULE/.git" ] || stop "No upstream checked out at $SUBMODULE. Run:
$(vox_fork_init_hint "$MODULE")"
COMMIT=$(git -C "$SUBMODULE" rev-parse HEAD) || stop "$SUBMODULE has no commit checked out."
[ "$(git -C "$SUBMODULE" cat-file -t "$COMMIT:$SUBTREE/$SUBDIR" 2> /dev/null)" = tree ] \
    || stop "${COMMIT:0:9} of $SUBMODULE has no folder $SUBTREE/$SUBDIR."
# .DS_Store is Finder litter.
CHANGED=$(git -c core.quotePath=false status --porcelain --ignored --untracked-files=all \
    -- "$SOURCE" ':(exclude,glob)**/.DS_Store') || stop "git cannot say whether $SOURCE is committed."
[ -z "$CHANGED" ] || stop "A re-vendor would lose what is not committed:
$CHANGED"

[ -z "$SECTION" ] || : > "$SECTION" || stop "Cannot write to $SECTION."

# The new source, as a checkout of the commit writes it, by way of an index of its own. git archive would
# leave out a file that upstream marks export-ignore.
vox_scratch || exit 1
NEW=$VOX_SCRATCH/$SUBTREE/$SUBDIR
(
    export GIT_INDEX_FILE=$VOX_SCRATCH/index
    git -C "$SUBMODULE" read-tree --prefix="$SUBTREE/$SUBDIR/" "$COMMIT:$SUBTREE/$SUBDIR" \
        && git -C "$SUBMODULE" checkout-index --all --prefix="$VOX_SCRATCH/"
) || stop "The files of ${COMMIT:0:9} cannot be read out of $SUBMODULE."

# files <word>
#
# Notes the files that the source has in the index, one per line behind the word.
files() {
    git -c core.quotePath=false ls-files -- "$SOURCE" | LC_ALL=C sed "s/^/$1 /" >> "$VOX_SCRATCH/files" \
        || stop "The files of $SOURCE cannot be listed."
}

files old
for PATCH in "$DIR"/patches/*.patch; do
    [ ! -f "$PATCH" ] || git apply --summary "$PATCH" | LC_ALL=C sed -nE 's/^ (create|delete) mode [0-9]+ /\1 /p' \
        || stop "${PATCH##*/} cannot be read."
done >> "$VOX_SCRATCH/files"
git -C "$SUBMODULE" -c core.quotePath=false ls-tree -r "$COMMIT:$SUBTREE/$SUBDIR" \
    | LC_ALL=C sed -n "s|^160000 commit [0-9a-f]*[[:space:]]|submodule $SOURCE/|p" >> "$VOX_SCRATCH/files" \
    || stop "The submodules of ${COMMIT:0:9} cannot be listed."
# Deaf to signals, so that the source is the old one or the new one, whole. The old names leave the index
# first: on a disk that takes two names for one, git would keep the old name of a file renamed in its
# capitals.
(
    trap '' INT TERM HUP
    git rm -r --cached --quiet --ignore-unmatch -- "$SOURCE" && rm -rf "$SOURCE" \
        && cp -R "$NEW" "$SOURCE" && git add --force -- "$SOURCE"
) || stop "$SOURCE is not whole. These put the old files back:
   rm -rf $SOURCE
   git restore --source=HEAD --staged --worktree -- $SOURCE"
files new
LC_ALL=C awk '
    { kind = $1; name = substr($0, length(kind) + 2) }
    kind == "old" || kind == "delete" { old[name] }
    kind == "create" { delete old[name] }
    kind == "new" { new[name] }
    kind == "submodule" { print "! " name " (a submodule, not copied)" }
    END {
        for (name in new) if (!(name in old)) print "+ " name
        for (name in old) if (!(name in new)) print "- " name
    }' "$VOX_SCRATCH/files" | LC_ALL=C sort > "$VOX_SCRATCH/names" || stop "The old files and the new ones cannot be compared."

log_info "✅ $SOURCE is that of ${COMMIT:0:9} in $SUBMODULE, without our patches."
if [ ! -s "$VOX_SCRATCH/names" ]; then
    echo "Upstream has added no file and removed none."
    exit 0
fi
echo "Upstream has changed the set of files:"
cat "$VOX_SCRATCH/names"
[ -n "$SECTION" ] || exit 0
{
    echo "**📂 Upstream changed the file set.** Added files are the part of a re-vendor a diff review is least likely to catch — read these before the rest:"
    echo
    vox_quote "$VOX_SCRATCH/names" 16384
} > "$SECTION" || stop "Cannot write to $SECTION."
