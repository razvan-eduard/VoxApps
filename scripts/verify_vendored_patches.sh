#!/bin/bash
set -e

# Asserts that each vendored fork is exactly its pinned upstream plus the patches in its patches/
# folder — nothing more, nothing less.
#
# The failure this exists for: an adaptation made directly in the vendored copy and never captured
# as a patch. It works, it is committed, it passes review — and the next sync copies upstream over
# it and it is gone. Five such edits existed across the two forks when this was written. Only one of
# them would have stopped compiling; the rest would have shipped as an intermittent native crash, an
# OpenCV that never initialises, and wake-word logging noise.
#
# Run it after editing anything under a vendored source tree. If it fails and the change was
# deliberate, capture it: ./scripts/vox patches regen <module> takes it into the patch that names the
# file. With --new <name>, the changes in files that no patch names go into a new patch.
#
# Usage: verify_vendored_patches.sh [module ...]   (default: every fork in VOX_FORKS)
# Colours, logging and PROJECT_ROOT — shared, not re-declared per script.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"

WANTED=("$@")
FAILED=0
for w in "$@"; do
    vox_fork "$w" > /dev/null || FAILED=1
done
[ "$FAILED" -eq 0 ] || exit 1
vox_scratch

for ENTRY in "${VOX_FORKS[@]}"; do
    IFS=':' read -r NAME PATCHED_DIR _ _ SUBDIR <<< "$ENTRY"

    if [ ${#WANTED[@]} -gt 0 ]; then
        SKIP=true
        for w in "${WANTED[@]}"; do [ "$w" = "$NAME" ] && SKIP=false; done
        [ "$SKIP" = true ] && continue
    fi

    if ! vox_scratch_tree "$NAME"; then
        FAILED=1
        continue
    fi

    shopt -s nullglob
    PATCH_FILES=("$PATCHED_DIR"/patches/*.patch)
    shopt -u nullglob

    log_blue "🔍 $NAME: rebuilding $PATCHED_DIR/$SUBDIR from pristine + ${#PATCH_FILES[@]} patch(es)..."

    MODULE_FAILED=false
    for PATCH_FILE in "${PATCH_FILES[@]}"; do
        if vox_scratch_apply "$PROJECT_ROOT/$PATCH_FILE" 2>/dev/null; then
            log_info "  ✅ applied $(basename "$PATCH_FILE")"
        else
            log_error "  ❌ $(basename "$PATCH_FILE") does not apply to the pinned upstream tree."
            MODULE_FAILED=true
        fi
    done

    if [ "$MODULE_FAILED" = true ]; then
        log_error "❌ $NAME: at least one patch no longer applies. Run its regen script."
        FAILED=1
        continue
    fi

    if ! EDITS=$(vox_fork_edits "$NAME"); then
        FAILED=1
    elif [ -z "$EDITS" ]; then
        log_info "✅ $NAME: $PATCHED_DIR/$SUBDIR is exactly upstream + patches."
    else
        log_error "❌ $NAME: $PATCHED_DIR/$SUBDIR differs from upstream + patches."
        echo
        log_warn "The difference below is a local modification that no patch records. A re-vendor"
        log_warn "will silently discard it — including changes that still compile afterwards, which"
        log_warn "are the ones that reach users."
        echo
        echo "$EDITS"
        echo
        diff -r -x '.DS_Store' "$VOX_SCRATCH/tree/$PATCHED_DIR/$SUBDIR" "$PATCHED_DIR/$SUBDIR" 2>&1 | head -60
        echo
        log_warn "If the change is deliberate, record it: ./scripts/vox patches regen $NAME"
        log_warn "For a file that no patch names, add --new <name>: it goes into a new patch of that name."
        FAILED=1
    fi
done

exit $FAILED
