#!/bin/bash

# Colours, logging and PROJECT_ROOT — shared, not re-declared per script.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

# --report: key=value on stdout for sync-openwakeword.yml, human logging on stderr.
# shellcheck source=scripts/lib/upstream_report.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/upstream_report.sh"

# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT" || exit 1
UPSTREAM_URL="https://github.com/Re-MENTIA/openwakeword-android-kt.git"
SUBMODULE_PATH="vendor/openwakeword-android-kt"

# Unlike Vosk (consumed as an unmodified binary artifact), OpenWakeWord is vendored as source into
# core/wakeword with local patches (RMS silence gate + adaptive noise-floor margin in
# AudioRecorder.kt, constructor-param forwarding in WakeWordEngine.kt — see core/wakeword/NOTICE),
# each maintained as a real diff under core/wakeword/patches/. When a new upstream tag appears, the
# scheduled CI workflow (.github/workflows/sync-openwakeword.yml) re-vendors the sources and tries
# to auto-apply every patch — a PR arrives already merged/tested in the common case, and only needs
# manual work if a patch genuinely conflicts. This script does the same "would it still apply?"
# dry-run locally, non-destructively (the working tree is left untouched either way).
#
# Only the dry-run reads the submodule. The rest is answered by the remote and by the commit that HEAD
# pins, so it holds where the submodule is not initialized, or has another commit checked out.

CURRENT_SHA=$(git -C "$PROJECT_ROOT" ls-tree HEAD "$SUBMODULE_PATH" | awk '{print $3}')

log_blue "🔍 Checking OpenWakeWord version (submodule pin vs. upstream release tags)..."

# tag -> commit for every vX.Y.Z tag, peeling annotated tags to the commit the submodule can pin.
TAGS=$(git ls-remote --tags "$UPSTREAM_URL" 2>/dev/null | grep -E "refs/tags/v[0-9]+\.[0-9]+\.[0-9]+(\^\{\})?$")

# Which tag is our pin? (empty when pinned to a commit that is not a release tag)
CURRENT_TAG=$(vox_newest_tag "$TAGS" "$CURRENT_SHA")
LATEST_TAG=$(vox_newest_tag "$TAGS")

emit current_tag "$CURRENT_TAG"
emit current_sha "$CURRENT_SHA"
emit latest_tag "$LATEST_TAG"

if [ -z "$LATEST_TAG" ]; then
    emit has_update false
    log_warn "⚠️ Could not reach upstream (network?) — skipping version check."
    exit 0
fi

LATEST_SHA=$(vox_tag_commit "$TAGS" "$LATEST_TAG")
HAS_UPDATE=$(vox_pin_update "$UPSTREAM_URL" "$CURRENT_SHA" "$LATEST_SHA" "$TAGS") || HAS_UPDATE=unknown
emit has_update "$HAS_UPDATE"

if [ -n "$CURRENT_TAG" ]; then
    log_info "Current: $CURRENT_TAG (${CURRENT_SHA:0:9})"
else
    log_info "Current: ${CURRENT_SHA:0:9} (not an exact tag match)"
fi

if [ "$HAS_UPDATE" = true ]; then
    log_warn "🚀 UPDATE AVAILABLE: ${CURRENT_TAG:-${CURRENT_SHA:0:9}} -> $LATEST_TAG"
    vox_patch_dry_run wakeword "$LATEST_SHA" "$LATEST_TAG"
    if [ "$REPORT" != true ]; then
        echo -e "\nThis is a ${YELLOW}vendored + patched${NC} fork. To update:"
        echo "  1. $(vox_fork_step wakeword "git fetch --tags && git checkout $LATEST_TAG")"
        echo "  2. git add $SUBMODULE_PATH   # re-pin the submodule"
        echo "  3. ./scripts/vox patches revendor wakeword   # upstream's files in place of ours"
        echo "  4. ./scripts/vox patches apply wakeword      # our patches on top, conflicts to resolve by hand"
        echo "  5. ./scripts/vox patches regen wakeword      # the patches anew, against the new version"
        echo -e "  6. Rebuild + retest before committing.\n"
        echo "(The scheduled sync-openwakeword.yml workflow does all of this automatically and opens a PR —"
        echo " already merged+tested in the common case, or clearly flagged if it needs manual attention.)"
    fi
elif [ "$HAS_UPDATE" = unknown ]; then
    log_warn "⚠️ Could not compare the pin with the latest release, $LATEST_TAG (network?)."
else
    log_info "✅ OpenWakeWord fork is up to date ($LATEST_TAG)."
fi
