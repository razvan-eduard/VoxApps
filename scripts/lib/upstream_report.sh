#!/bin/bash
# Sourced by every scripts/check_*_version.sh, AFTER their log_* definitions (it overrides them).
#
# Gives each check script a `--report` mode: machine-readable `key=value` lines on stdout, all human
# logging diverted to stderr. That is what lets one script serve two callers — a person reading the
# output, and a sync workflow doing:
#
#     ./scripts/check_vosk_version.sh --report >> "$GITHUB_OUTPUT"
#
# Before this, every sync-*.yml carried its own copy of its script's detection logic in a `run:`
# block. Four of the six pairs happened to agree; keeping them agreeing was manual, and the one that
# drifted (PaddleOCR) drifted silently.
#
# Each script emits the key names its own workflow already consumes — has_update always, plus
# whatever identifies a version there (current/latest, current_tag/latest_tag, current_sha/…).
#
# has_update has one of three values: `true` for an update, `false` for none, and `unknown` when
# upstream names its latest release and the pin cannot be compared with it, in a report that has all its
# other keys. An upstream that is not reached is `false` with no latest version. A workflow acts on
# `true` alone.

REPORT=false
for _arg in "$@"; do
    [ "$_arg" = "--report" ] && REPORT=true
done

# In report mode stdout is reserved for key=value pairs, so anything human goes to stderr.
if [ "$REPORT" = true ]; then
    log_info()  { printf '%s\n' "$1" >&2; }
    log_warn()  { printf '%s\n' "$1" >&2; }
    log_error() { printf '%s\n' "$1" >&2; }
    log_blue()  { printf '%s\n' "$1" >&2; }
fi

# Emits only in report mode — a no-op for a human run.
emit() {
    [ "$REPORT" = true ] && printf '%s=%s\n' "$1" "$2"
    return 0
}

# vox_tag_commit TAGS TAG
#
# Prints the commit TAG points at. TAGS is the listing `git ls-remote --tags` gives, which has an
# annotated tag twice: the tag object first, then, under TAG^{}, the commit it points at.
vox_tag_commit() {
    awk -v ref="refs/tags/$2" '$2 == ref || $2 == ref "^{}" { sha = $1 } END { print sha }' <<< "$1"
}

# vox_newest_tag TAGS [COMMIT]
#
# Prints the newest tag that TAGS, a listing as above, has, or the newest of those that point at COMMIT.
# Prints nothing when there is none.
vox_newest_tag() {
    awk -v all="$(($# == 1))" -v commit="${2:-}" 'all || $1 == commit { print $2 }' <<< "$1" \
        | sed 's#refs/tags/##; s#\^{}##' | sort -V | tail -1
}

# vox_pin_update URL PIN RELEASE TAGS
#
# Says whether the newest release of the upstream at URL is an update for a submodule pinned to the
# commit PIN: prints `false` for a pin at the release or past it, and `true` for any other. RELEASE is
# the release's commit and TAGS the release tags' part of `git ls-remote --tags`, empty for an upstream
# that is followed by its commits. A pin is past the release when its history holds RELEASE, so one on a
# line of its own that lacks it is an update.
#
# A pin that TAGS lists is an older release. Any other is looked up in the history of the two
# commits, which is fetched without a tree or a file into a bare repository that lasts for this call:
# the submodule need not be initialised, and it and this repository stay as they are.
#
# Prints nothing and returns non-zero when upstream does not give that history, and when PIN is empty.
vox_pin_update() {
    local url=$1 pin=$2 release=$3 tags=$4
    [ -n "$pin" ] || return 1
    if [ "$pin" = "$release" ]; then
        echo false
        return 0
    fi
    if grep -q "^${pin}[[:space:]]" <<< "$tags"; then
        echo true
        return 0
    fi
    # A subshell, so that the trap is its own. --git-dir names the repository whatever GIT_DIR says, and
    # without the three variables unset here git puts its objects and refs there and nowhere else.
    # `history` is not a local: an `exit` can leave the function, and its locals, before the trap runs.
    (
        unset GIT_WORK_TREE GIT_OBJECT_DIRECTORY GIT_COMMON_DIR
        history=$(mktemp -d "${TMPDIR:-/tmp}/vox-history.XXXXXX") || exit 1
        trap 'rm -rf "$history"' EXIT
        git --git-dir="$history" init -q --bare --object-format=sha1 || exit 1
        git --git-dir="$history" fetch -q --filter=tree:0 --no-tags --no-auto-gc \
            "$url" "$pin" "$release" || exit 1
        git --git-dir="$history" merge-base --is-ancestor "$release" "$pin"
        case $? in
            0) echo false ;;
            1) echo true ;;
            *) exit 1 ;;
        esac
    ) 2>/dev/null
}
