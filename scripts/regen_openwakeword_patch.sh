#!/bin/bash
set -uo pipefail

# Regenerates every core/wakeword/patches/*.patch from the CURRENT state of core/wakeword/ vs. the
# CURRENTLY checked-out vendor/openwakeword-android-kt submodule. Run this any time you intentionally
# change one of these local patches. sync-openwakeword.yml runs it as well, once every patch has merged
# into a new version of upstream's. Each patched file gets its own numbered patch so a future
# upstream change conflicting with only one of them doesn't block the other from re-applying cleanly.
#
# Usage: regen_openwakeword_patch.sh [--new <name>] [--section <file>]
#
# --new records what is changed in the files that no patch names yet, as one patch more. --section is for
# the sync: <file> says in its pull request which patches have nothing left in them. How a run goes, with
# them and without, is said at vox_fork_regen in scripts/lib/patches.sh.
# Colours, logging and PROJECT_ROOT — shared, not re-declared per script.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"
cd "$VOX_ROOT" || exit 1

vox_fork_regen wakeword "$@"
