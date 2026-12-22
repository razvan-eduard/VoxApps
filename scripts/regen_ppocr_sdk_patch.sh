#!/bin/bash
set -uo pipefail

# Regenerates every patch under vendor/ppocr-sdk/patches/ from the CURRENT state of
# vendor/ppocr-sdk/ vs. the CURRENTLY pinned vendor/paddleocr-upstream submodule (sparse-checked-out
# to deploy/ppocr-android/ppocr-sdk). Run this any time you intentionally change one of the patches
# (not for upstream syncs — that's what scripts/check_ppocr_sdk_version.sh handles).
#
# Usage: regen_ppocr_sdk_patch.sh [--new <name>]
#
# --new records what is changed in the files that no patch names yet, as one patch more. How a run goes,
# with it and without, is said at vox_fork_regen in scripts/lib/patches.sh.
# Colours, logging and PROJECT_ROOT — shared, not re-declared per script.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"
cd "$VOX_ROOT" || exit 1

vox_fork_regen ppocr-sdk "$@"
