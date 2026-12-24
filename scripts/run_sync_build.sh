#!/bin/bash
set -uo pipefail

# Runs the build of a sync and prints its outcome. A sync proposes a version that does not build as well,
# and its pull request says so, so a build that fails is no failure of this script.
#
# Usage: run_sync_build.sh <dir> <gradle argument>...
#
# stdout gets status=pass or status=fail and nothing else, as a step puts it among its outputs. What Gradle
# prints goes to stderr as it comes, so that the log of the job has all of it, and into <dir>/build.log.
# After a build that failed, <dir>/section.md is the part of a pull request's body that gives the status of
# gradlew, more than 128 for one that a signal has ended, and quotes the end of that log. The two take the
# place of those of an earlier run. A <dir> that is not absolute is one under the repository root.
#
# Exit status: 0 for either outcome. 1, with no outcome, when an argument is missing or <dir> cannot be
# written to. A signal ends the run without one too, with the status that a shell reports for it.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/pr_body.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/pr_body.sh"
cd "$VOX_ROOT" || exit 1

stop() { log_error "❌ $1"; exit 1; }

{ [ $# -ge 2 ] && [[ "$1" != [-:]* ]]; } || stop "A folder for the log comes first, then what Gradle is to run."
DIR=$1
shift
{ mkdir -p "$DIR" && rm -f "$DIR/section.md" && : > "$DIR/build.log"; } || stop "Cannot write to $DIR."

# Gradle ends an interrupted build with a status of its own, which says nothing about the version.
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP
./gradlew "$@" 2>&1 | tee "$DIR/build.log" >&2
ENDED=("${PIPESTATUS[@]}")
[ "${ENDED[1]}" -eq 0 ] || stop "Cannot write to $DIR."
if [ "${ENDED[0]}" -eq 0 ]; then
    echo status=pass
    exit
fi
{
    echo "\`gradlew\` ended with exit status ${ENDED[0]}. The end of its log:"
    echo
    vox_quote "$DIR/build.log" 16384 end
} > "$DIR/section.md" || stop "Cannot write to $DIR."
echo status=fail
