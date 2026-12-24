#!/bin/bash
# Generating and applying the vendored forks' patches.
#
# Shared by the regen scripts, the version checks of the forks, the verify script and the scripts that
# re-vendor a fork and apply its patches, so a patch is written in exactly the form the thing that
# applies it expects. Each of them sources scripts/lib/common.sh ahead of this file.
#
# The form matters. `git apply --3way` can only merge if the patch carries `index <pre>..<post>`
# lines and the pre-image blob is reachable in the object database. Plain `diff -u` output has no such
# lines. vox_patch_merge_bases fails at such a patch of a file that upstream has, and then no patch of
# the fork is applied or tried: a sync ends there, and a version check cannot say whether the patches
# would still apply.
#
# A plain `git apply` refuses a whole patch when an upstream release touches a line near an
# adaptation. With three-way, the same release merges: the adaptation survives an unrelated change,
# and a real collision arrives as conflict markers in the file, which is a thing a person can resolve.

# --- The forks --------------------------------------------------------------------------------

# name : folder : submodule of its upstream : folder in there : subdirectory to compare
VOX_FORKS=(
    "ppocr-sdk:vendor/ppocr-sdk:vendor/paddleocr-upstream:deploy/ppocr-android/ppocr-sdk:src/main"
    "wakeword:core/wakeword:vendor/openwakeword-android-kt:wakeword:src/main"
)

# vox_fork <name>
#
# The other fields of that fork's line in VOX_FORKS. Fails for a name that has none, and says which have.
vox_fork() {
    local fork
    for fork in "${VOX_FORKS[@]}"; do
        if [ "${fork%%:*}" = "$1" ]; then
            echo "${fork#*:}"
            return 0
        fi
    done
    log_error "❌ No fork is named '$1'. The modules: ${VOX_FORKS[*]%%:*}"
    return 1
}

# vox_fork_init_hint <fork>
#
# The commands that check out the fork's upstream, one per line, for a message that says to run them.
# PaddleOCR is a repository of many projects, so of that one the checkout has the fork's folder alone.
vox_fork_init_hint() {
    local fork submodule subtree
    fork=$(vox_fork "$1") || return 1
    IFS=: read -r _ submodule subtree _ <<< "$fork"
    echo "   git submodule update --init --depth 1 $submodule"
    [ "$1" != ppocr-sdk ] || echo "   git -C $submodule sparse-checkout set $subtree"
}

# vox_fork_step <fork> <commands>
#
# The step of a person that runs the commands in the fork's upstream checkout, on one line. It begins
# with the init where that is not checked out: in its empty folder git would work on this repository.
vox_fork_step() {
    local fork submodule step
    fork=$(vox_fork "$1") || return 1
    IFS=: read -r _ submodule _ <<< "$fork"
    step="cd $submodule && $2 && cd -"
    [ -e "$VOX_ROOT/$submodule/.git" ] \
        || step="$(vox_fork_init_hint "$1" | awk '{ $1 = $1; printf "%s && ", $0 }')$step"
    echo "$step"
}

# --- The scratch tree --------------------------------------------------------------------------

# vox_scratch
#
# Makes the folder VOX_SCRATCH for the script that calls it, once, and takes over its traps: the folder
# goes however the script ends, and a signal ends the script as soon as the command that is running has
# ended, with the status that a shell reports for that signal. An interrupt is passed on: the shell that
# runs the script goes on after one that only exits. The traps come before the folder, and a signal does
# not reach mktemp, which could end between making the folder and naming it. The path is absolute.
vox_scratch() {
    VOX_SCRATCH=""
    trap 'trap "" INT TERM HUP; [ -z "$VOX_SCRATCH" ] || rm -rf "$VOX_SCRATCH"' EXIT
    trap 'trap - INT; kill -s INT $$' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP
    VOX_SCRATCH=$(trap '' INT TERM HUP; cd "${TMPDIR:-/tmp}" && mktemp -d "$PWD/vox-patches.XXXXXX")
}

# vox_scratch_tree <fork> [<commit>]
#
# Puts the fork's files as upstream has them into $VOX_SCRATCH/tree: as the submodule has them checked out,
# or as they are in <commit>, which is fetched when the submodule lacks it. The tree is shaped like the
# repository, so a patch, which names its files from the repository root, applies there. Fails, and says
# why, when upstream is not checked out or cannot be copied.
vox_scratch_tree() {
    local fork dir submodule subtree subdir commit=${2:-} upstream
    fork=$(vox_fork "$1") || return 1
    IFS=: read -r dir submodule subtree subdir <<< "$fork"
    upstream=$submodule/$subtree/$subdir
    [ -z "$commit" ] || upstream=$submodule/.git
    if [ ! -e "$upstream" ]; then
        log_error "❌ $1: pristine upstream not checked out at $submodule/$subtree/$subdir. Run:"
        log_error "$(vox_fork_init_hint "$1")"
        return 1
    fi
    upstream=$submodule
    if [ -n "$commit" ]; then
        upstream=$VOX_SCRATCH/upstream
        if ! vox_fork_fetch "$submodule/.git" "$commit"; then
            log_error "❌ $1: $submodule lacks the commit $commit, and it cannot be fetched."
            return 1
        fi
        vox_fork_source "$1" "$commit"
    fi && mkdir -p "$VOX_SCRATCH/tree/$dir" \
        && cp -R "$upstream/$subtree/${subdir%%/*}" "$VOX_SCRATCH/tree/$dir/" && return 0
    log_error "❌ $1: $submodule/$subtree${commit:+ of $commit} cannot be copied to a scratch folder."
    return 1
}

# vox_fork_source <fork> <commit>
#
# Puts upstream's side of the fork's source into $VOX_SCRATCH/upstream, by its paths there, as a checkout of
# <commit> writes it: with the .gitattributes of that commit, whatever the submodule has checked out, and
# with the line ends of the commit, whatever the user has set for a checkout. It goes by an index and a
# working tree of its own, since git archive leaves out a file that upstream marks export-ignore. A clone
# that lacks a blob fetches it. Fails, and git says why, when the submodule lacks the commit, or the commit
# the folder.
vox_fork_source() {
    local fork submodule subtree subdir commit=$2
    fork=$(vox_fork "$1") || return 1
    IFS=: read -r _ submodule subtree subdir <<< "$fork"
    (
        set -o pipefail
        export GIT_DIR=$PWD/$submodule/.git GIT_ATTR_NOSYSTEM=1
        mkdir -p "$VOX_SCRATCH/upstream" && cd "$VOX_SCRATCH/upstream" || exit 1
        export GIT_WORK_TREE=$PWD GIT_INDEX_FILE=$PWD/../index
        git read-tree "$commit" && git ls-files -z --error-unmatch -- "$subtree/$subdir" \
            | git -c core.attributesFile=/dev/null -c core.autocrlf=false -c core.eol=lf checkout-index -z --stdin
    )
}

# vox_scratch_apply <patch-file>
#
# Applies the patch, given by an absolute path, to $VOX_SCRATCH/tree. The folder for temporary files can
# lie in a repository, and as a part of one git would leave out each file that the patch names, and end
# well.
vox_scratch_apply() {
    (cd "$VOX_SCRATCH/tree" && vox_git_alone apply "$1")
}

# vox_fork_edits <fork>
#
# The files of the compared subdirectory that the fork does not have as $VOX_SCRATCH/tree has them, one
# per line, by their paths from the repository root: those that differ, those that the fork adds and those
# that it leaves out. .DS_Store is Finder litter, untracked and irrelevant to what the module compiles.
# Fails, and says so, when the two cannot be compared: no line then means nothing.
vox_fork_edits() (
    set -o pipefail
    fork=$(vox_fork "$1") || exit 1
    IFS=: read -r dir _ _ subdir <<< "$fork"
    # A name that both sides have is there twice. cmp alone would miss a file that is renamed in its
    # capitals only, on a disk that takes the two names for one.
    for side in "$VOX_SCRATCH/tree" .; do
        (cd "$side" && find "$dir/$subdir" ! -type d ! -name .DS_Store) || exit 1
    done | LC_ALL=C sort | LC_ALL=C uniq -c | while IFS= read -r line; do
        line=${line#"${line%%[! ]*}"}
        count=${line%% *} file=${line#* }
        { [ "$count" -eq 2 ] && cmp -s "$VOX_SCRATCH/tree/$file" "$file"; } || echo "$file"
    done && exit 0
    log_error "❌ $1: $dir/$subdir cannot be compared with upstream's files."
    exit 1
)

# --- Generating -------------------------------------------------------------------------------

# vox_without_settings <command>...
#
# Runs the command, which can be a function of this file, with git kept from the settings of the machine,
# the user and the environment, and from the attributes of the machine and the user. Those of the
# repository that git works on count. One that belongs to somebody else git refuses unless a setting of the
# user lets it in, so that setting is given.
vox_without_settings() {
    GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=2 \
        GIT_CONFIG_KEY_0=core.attributesFile GIT_CONFIG_VALUE_0=/dev/null \
        GIT_CONFIG_KEY_1=safe.directory GIT_CONFIG_VALUE_1='*' \
        GIT_CONFIG_PARAMETERS="" GIT_ATTR_NOSYSTEM=1 GIT_DIFF_OPTS="" "$@"
}

# vox_git_alone <argument>...
#
# git with neither a repository nor settings. A patch is cut and applied with it, so the same files give
# the same patch everywhere, and the same patch the same files.
vox_git_alone() {
    GIT_DIR=/dev/null vox_without_settings git -c core.quotePath=false "$@"
}

# vox_patch_diff <pristine-file> <patched-file> <repo-relative-label>
#
# One file's diff, on stdout, labelled a/<label> and b/<label> so it applies with -p1 from the
# repository root. `git diff --no-index` rather than `diff -u`: it writes the index lines. /dev/null
# stands for a file that is not there. Fails when git cannot compare the two, and git then says why.
#
# --no-ext-diff keeps out the program that GIT_EXTERNAL_DIFF names. --binary writes a file that is not text
# in a form that applies. 8 is the length that the ids in the stored patches have.
vox_patch_diff() {
    local pristine="$1" patched="$2" label="$3" file ended
    for file in "$pristine" "$patched"; do
        [ -f "$file" ] || [ "$file" = /dev/null ] || { echo "error: $file is not a file" >&2; return 1; }
    done
    # Exits 1 when the files differ, which is the normal case here.
    { vox_git_alone diff --no-index --no-ext-diff --binary --abbrev=8 --src-prefix=a/ --dst-prefix=b/ \
            "$pristine" "$patched" || [ $? -eq 1 ]; } \
        | LC_ALL=C sed -e "s|^diff --git a/.* b/.*|diff --git a/$label b/$label|" \
              -e "s|^--- a/.*|--- a/$label|" \
              -e "s|^+++ b/.*|+++ b/$label|"
    ended=("${PIPESTATUS[@]}")
    [ "${ended[0]}${ended[1]}" = 00 ]
}

# --- Regenerating -----------------------------------------------------------------------------

# vox_fork_regen <fork> [--new <name>] [--section <file>]
#
# Cuts each patch of the fork anew from the fork as it stands, for the files that the patch names: a list
# of them elsewhere would be a second place to keep. A patch that fails is named and stays as it was, the
# others go on, and the run fails at the end. The fork itself is only read.
#
# A file that vox_fork_edits finds and that no patch names has a change that is not recorded. With --new
# these files get a patch of their own, patches/<next number>-<name>.patch. Without it the run names them
# and fails at the end: after a re-vendor such a file can also be left over from the version of before.
#
# A patch whose files are all as upstream has them cannot be cut anew, since nothing is left of it. With
# --section this is no failure: <file> gets the part of a pull request's body that names these patches and
# says what to do, and is empty when there are none.
#
# Nothing is written when an argument is unknown, when <name> has a character other than a-z, 0-9 and "-",
# when --new finds no such file, or when a patch is not in order: git reads no file out of it, or it names
# one outside the compared subdirectory, or one that another patch names, so that both would get the whole
# difference of it.
vox_fork_regen() {
    local module=$1 new="" section="" fork dir submodule subtree subdir patch number file named="" faults found
    local patch_files=() edits=() files=() spent=() last=0 failed=0
    fork=$(vox_fork "$module") || return 1
    IFS=: read -r dir submodule subtree subdir <<< "$fork"
    shift
    while [ $# -gt 0 ]; do
        if [ "$1" = --section ] && [ -n "${2:-}" ]; then
            section=$2
            shift 2
            continue
        fi
        if [ "$1" != --new ]; then
            log_error "❌ Unknown argument: $1"
            return 1
        fi
        new=${2:-}
        # In the C locale, since in others a-z can take in capitals and letters with accents.
        if ! (LC_ALL=C; case "$new" in "" | *[!a-z0-9-]*) exit 1 ;; esac); then
            log_error "❌ --new needs a name for the patch, of a-z, 0-9 and \"-\" alone."
            return 1
        fi
        shift 2
    done

    # $named has a line for each file of each patch: the file, a tab and the patch.
    for patch in "$dir"/patches/*.patch; do
        [ -f "$patch" ] || continue
        patch_files+=("$patch")
        named=$named$(vox_patch_files "$patch" | awk -v patch="${patch##*/}" '
            !seen[$0]++ { print $0 "\t" patch }
            END { if (!NR) print "\t" patch }')$'\n'
        number=${patch##*/}
        number=${number%%[!0-9]*}
        [ "$((10#${number:-0}))" -le "$last" ] || last=$((10#$number))
    done
    if [ "${#patch_files[@]}" -eq 0 ] && [ -z "$new" ]; then
        log_error "❌ No patches found under $dir/patches/."
        return 1
    fi
    faults=$(awk -F '\t' -v fork="$dir/" -v compared="$dir/$subdir/" -v upstream="$submodule/$subtree/" '
        !NF { next }
        $1 == "" { print "   " $2 " names no file that git can read."; next }
        index($1, compared) != 1 {
            path = index($1, fork) == 1 ? substr($1, length(fork) + 1) : $1
            print "   " $2 " names " $1 ", outside " compared ". Upstream that would be " upstream path "."
        }
        $1 in patch { print "   " $2 " names " $1 ", and so does " patch[$1] "." }
        { patch[$1] = $2 }' <<< "$named")
    if [ -n "$faults" ]; then
        log_error "❌ Nothing is written, since a patch is not in order:"
        log_error "$faults"
        return 1
    fi

    vox_scratch || return 1
    vox_scratch_tree "$module" || return 1
    found=$(vox_fork_edits "$module") || return 1
    while IFS= read -r file; do
        case $'\n'$named in *$'\n'"$file"$'\t'*) continue ;; esac
        [ -z "$file" ] || edits+=("$file")
    done <<< "$found"
    if [ -n "$new" ] && [ "${#edits[@]}" -eq 0 ]; then
        log_error "❌ Nothing is written as $new: each changed file of $dir/$subdir is named by a patch."
        log_error "   Without --new its change goes into that patch."
        return 1
    fi

    if [ -n "$section" ] && ! : > "$section"; then
        log_error "❌ $section cannot be written."
        return 1
    fi

    for patch in ${patch_files[@]+"${patch_files[@]}"}; do
        files=()
        while IFS= read -r file; do
            files+=("$file")
        done < <(awk -F '\t' -v patch="${patch##*/}" '$2 == patch { print $1 }' <<< "$named")
        vox_patch_regen "$patch" "$module" "${files[@]}"
        case $? in
            0) ;;
            3) spent+=("$patch") ;;
            *) failed=1 ;;
        esac
    done
    if [ "${#spent[@]}" -gt 0 ] && [ -z "$section" ]; then
        failed=1
    elif [ "${#spent[@]}" -gt 0 ]; then
        {
            echo "**⚠️ These patches could not be cut anew**: what they change is as upstream has it now, so nothing is left of them."
            echo
            printf -- "- \`%s\`\n" "${spent[@]}"
            echo
            echo "Before merging, delete each of these patch files, run \`./scripts/vox patches regen $module\`, then \`./scripts/vox patches verify $module\`."
        } > "$section" || failed=1
    fi
    if [ -n "$new" ]; then
        patch=$dir/patches/$(printf '%04d' "$((last + 1))")-$new.patch
        vox_patch_regen "$patch" "$module" "${edits[@]}" || failed=1
    elif [ "${#edits[@]}" -gt 0 ]; then
        log_error "❌ These files are not as upstream has them, and no patch names them:"
        printf '   %s\n' "${edits[@]}" >&2
        log_error "   To record them as a patch: ./scripts/vox patches regen $module --new <name>"
        failed=1
    fi
    return "$failed"
}

# vox_patch_regen <patch-file> <fork> <file>...
#
# Cuts the patch for these files, which no other patch names, and writes it if it holds: applied to
# upstream's files in the scratch tree, it has to give the files of the fork. A file that is as upstream
# has it leaves the patch, and is named. When all of them are, the old one stays and 3 is returned.
vox_patch_regen() {
    local patch=$1 module=$2 name=${1##*/} cut=$VOX_SCRATCH/cut part=$VOX_SCRATCH/part
    local fork dir submodule subtree file pristine ours same=()
    fork=$(vox_fork "$module") || return 1
    IFS=: read -r dir submodule subtree _ <<< "$fork"
    shift 2
    : > "$cut"
    for file in "$@"; do
        pristine=$(vox_path_or_null "$submodule/$subtree/${file#"$dir"/}")
        ours=$(vox_path_or_null "$file")
        if ! vox_patch_diff "$pristine" "$ours" "$file" > "$part"; then
            log_error "❌ $name is not written: $ours cannot be compared with $pristine."
            return 1
        fi
        if [ -s "$part" ]; then
            cat "$part" >> "$cut"
        elif [ -e "$patch" ]; then
            same+=("$file")
        else
            log_error "❌ $name is not written: $file is not as upstream has it, but git sees no change in it."
            return 1
        fi
    done
    if [ ! -s "$cut" ]; then
        log_error "❌ $name is kept as it was: what it changes is now as upstream has it."
        log_error "   Either our change is not in the fork, or upstream has it too and the patch can go."
        return 3
    fi

    if ! vox_scratch_apply "$cut"; then
        log_error "❌ $name is not written: cut anew, it does not apply to upstream's files."
        return 1
    fi
    for file in "$@"; do
        cmp -s "$(vox_path_or_null "$VOX_SCRATCH/tree/$file")" "$(vox_path_or_null "$file")" && continue
        log_error "❌ $name is not written: cut anew, it does not give $file as the fork has it."
        return 1
    done

    if cmp -s "$cut" "$patch"; then
        log_info "✅ $name: as it was."
    elif vox_patch_put "$cut" "$patch"; then
        log_info "✅ $name: written, $(grep -c '' "$patch") lines."
    else
        log_error "❌ $name is not written: $dir/patches cannot take it."
        return 1
    fi
    for file in ${same[@]+"${same[@]}"}; do
        log_warn "⚠️ $name no longer names $file: it is as upstream has it."
    done
}

# vox_path_or_null <path>
#
# The path, or /dev/null when nothing has that name. A link that leads nowhere is something.
vox_path_or_null() {
    if [ -e "$1" ] || [ -L "$1" ]; then echo "$1"; else echo /dev/null; fi
}

# vox_patch_put <file> <patch-file>
#
# Puts the file in the place of the patch by a rename in that folder, so what stands there is the old one
# or the new one, whole, whenever a run ends. No other run uses the name that it has until then, and
# a signal waits for the rename. A run that is killed can leave the file under that name, which does not
# end in .patch, so nothing reads it.
vox_patch_put() (
    trap '' INT TERM HUP
    new=$2.$$.part
    { cp "$1" "$new" && mv -f "$new" "$2"; } || { rm -f "$new"; exit 1; }
)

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
# the patch was committed last. A sync moves the pin, and cuts the patches anew only when all of them are
# clean, so the pin of HEAD can be newer than a patch. A shallow clone of <repository> whose history ends
# before that commit gives the pin at its end in place of the older one. A commit that the submodule lacks is
# fetched, once.
#
# Fails when a patch cannot be read or lacks a merge base then, and names it on stderr. Without its base
# git applies a patch directly, and can answer clean with our change on another copy of the same lines.
# A file that a patch adds needs none.
vox_patch_merge_bases() {
    local fork repo=$2 dir submodule subtree upstream commit patch rc=0 commits=() lacking=()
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
        GIT_NO_LAZY_FETCH=1 \
            vox_patch_read_bases "$upstream" "$dir" "$subtree" "$patch" "${commits[@]}" || lacking+=("$patch")
    done 2>/dev/null
    [ "${#lacking[@]}" -gt 0 ] || return 0

    vox_fork_fetch "$upstream" "${commits[@]}"
    for patch in "${lacking[@]}"; do
        vox_patch_read_bases "$upstream" "$dir" "$subtree" "$patch" "${commits[@]}" 2>/dev/null && continue
        vox_patch_has_bases "$patch"
        echo "error: ${patch##*/} cannot be read, or lacks a merge base in $submodule" >&2
        rc=1
    done
    return "$rc"
}

# vox_fork_fetch <git-dir> <commit>...
#
# Fetches each of the commits that the submodule lacks, once. Fails when one cannot be fetched. In a clone
# without blobs git gets by itself what it does not find, and a commit with all the history behind it, so
# whatever looks for a commit ahead of this fetch does so with GIT_NO_LAZY_FETCH.
vox_fork_fetch() {
    local upstream=$1 commit depth="" rc=0
    shift
    # A depth makes a whole clone shallow, and without one a shallow clone gets all the history behind.
    [ "$(git --git-dir="$upstream" rev-parse --is-shallow-repository)" != true ] || depth=--depth=1
    for commit in "$@"; do
        GIT_NO_LAZY_FETCH=1 git --git-dir="$upstream" cat-file -e "$commit" 2>/dev/null \
            || git --git-dir="$upstream" fetch --quiet --no-tags ${depth:+"$depth"} origin "$commit" || rc=1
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
# bases is lacking. The merge base of a file that the patch renames or copies has the old name.
vox_patch_read_bases() {
    local upstream=$1 dir=$2 subtree=$3 patch=$4 commit file
    shift 4
    for commit in "$@"; do
        {
            vox_patch_files "$patch"
            LC_ALL=C sed -nE 's/^(rename|copy) from //p' "$patch"
        } | while read -r file; do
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
# one is to write the tree of the index, which needs each of its objects. Whitespace in the patch that the
# user has git refuse does not count. The index lies in the folder of vox_scratch where a script has one,
# since bash 3.2 ends a subshell at a signal without its trap.
vox_patch_has_bases() {
    (
        index=$(mktemp ${VOX_SCRATCH:+"$VOX_SCRATCH/index.XXXXXX"}) || exit 1
        trap 'rm -f "$index"' EXIT
        git -c apply.whitespace=nowarn apply --build-fake-ancestor="$index" "$1" || exit 1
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
# the one there, as after a re-vendor that stages nothing every file of a patch does. So this patch's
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

# --- Trying -----------------------------------------------------------------------------------

# vox_patch_dry_run <fork> <commit> <version>
#
# Says of each patch of the fork whether it would apply to the files that upstream has in <commit>, which
# it calls <version>. The patches are merged as a sync merges them, in name order and each on top of the
# one before, but in a repository of their own in the folder of vox_scratch, which has upstream's files
# staged as a re-vendor leaves them. Of the repository that this runs at the root of nothing is written but
# a commit that the submodule lacks, so there is nothing to put back when the script ends in the middle.
#
# Fails without a verdict, and says why, when upstream's files or a merge base cannot be had.
vox_patch_dry_run() {
    local version=$3 root=$PWD fork patch_files patch name answer
    fork=$(vox_fork "$1") || return 1
    patch_files=("$root/${fork%%:*}"/patches/*.patch)
    [ -f "${patch_files[0]}" ] || return 0
    # git sets these for a hook, and they outrank the folder that a call runs in.
    unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_COMMON_DIR
    if ! { vox_scratch && vox_scratch_tree "$1" "$2" && (
            cd "$VOX_SCRATCH/tree" \
                && git init -q --template= --object-format=sha1 && vox_without_settings git add --force . \
                && vox_patch_merge_bases "$1" "$root" "${patch_files[@]}"
        ); }; then
        log_warn "⚠️ So it is not known whether our patches would still apply to $version."
        return 1
    fi
    for patch in "${patch_files[@]}"; do
        name=${patch##*/}
        answer=$(cd "$VOX_SCRATCH/tree" && vox_without_settings vox_patch_apply_3way "$patch" 2> ../said)
        case "$answer" in
            clean) log_info "✅ $name: applies to $version." ;;
            conflict)
                log_warn "⚠️ $name: would conflict with $version in these files:"
                log_warn "$(cd "$VOX_SCRATCH/tree" && vox_without_settings vox_patch_conflicts "$patch" | sed 's/^/   /')" ;;
            *)
                log_warn "❌ $name: cannot be applied to $version at all:"
                log_warn "$(sed -e "/^Applied patch to '/d" -e 's/^/   /' "$VOX_SCRATCH/said")" ;;
        esac
    done
}
