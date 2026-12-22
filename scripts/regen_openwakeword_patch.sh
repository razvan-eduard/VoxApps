#!/bin/bash
set -uo pipefail

# Regenerates every core/wakeword/patches/*.patch from the CURRENT state of core/wakeword/ vs. the
# CURRENTLY pinned vendor/openwakeword-android-kt submodule. Run this any time you intentionally
# change one of these local patches (not for upstream syncs — that's what sync-openwakeword.yml /
# check_openwakeword_version.sh handle). Each patched file gets its own numbered patch so a future
# upstream change conflicting with only one of them doesn't block the other from re-applying cleanly.
#
# Usage: regen_openwakeword_patch.sh [--new <name>]
#
# --new records what is changed in the files that no patch names yet, as one patch more. How a run goes,
# with it and without, is said at vox_fork_regen in scripts/lib/patches.sh.
# Colours, logging and PROJECT_ROOT — shared, not re-declared per script.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"
cd "$VOX_ROOT" || exit 1

vox_fork_regen wakeword "$@"
