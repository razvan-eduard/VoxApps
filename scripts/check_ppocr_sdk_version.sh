#!/bin/bash

# Colours and log functions. PROJECT_ROOT is set below, from this script's own path.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

# --report: key=value on stdout for sync-ppocr-sdk.yml, human logging on stderr.
# shellcheck source=scripts/lib/upstream_report.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/upstream_report.sh"

# shellcheck source=scripts/lib/patches.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/patches.sh"

# Must match STALENESS_FLOOR_DAYS in .github/workflows/sync-ppocr-sdk.yml: the workflow takes the
# commit that this script reports, and states the floor in its PR from that copy. This upstream is
# followed by default branch rather than by tag, so nobody upstream decides a commit is ready — the
# wait stands in for that.
STALENESS_FLOOR_DAYS=7

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT" || exit 1
UPSTREAM_URL="https://github.com/PaddlePaddle/PaddleOCR.git"

# Unlike Vosk (consumed as an unmodified binary artifact), the PaddleOCR Android SDK is vendored as
# source into vendor/ppocr-sdk with local patches, each maintained as a real diff under
# vendor/ppocr-sdk/patches/ (vendor/ppocr-sdk/NOTICE says what they change). This script checks
# whether upstream has moved past our pinned commit on its default branch, and whether each stored
# patch would still apply cleanly against the newer tree — non-destructively (the working tree is left
# untouched either way).

# Read the pin out of the repo tree, not out of the submodule working copy: detection has to work
# where the submodule was never checked out — which is exactly how sync-ppocr-sdk.yml runs
# (submodules: false, it clones the sparse upstream itself later). Detection that needed the submodule
# would find no update on that runner, and the sync would never open a PR.
CURRENT_SHA=$(git -C "$PROJECT_ROOT" ls-tree HEAD vendor/paddleocr-upstream | awk '{print $3}')
CURRENT_SHORT=${CURRENT_SHA:0:9}

log_blue "🔍 Checking PaddleOCR ppocr-android SDK version (submodule vs. upstream default branch)..."
log_info "Current: $CURRENT_SHORT"

# Deliberately NOT the tip: the newest commit at least STALENESS_FLOOR_DAYS old, which is what the
# sync workflow will actually take.
UNTIL=$(date -u -v-"${STALENESS_FLOOR_DAYS}"d +%Y-%m-%dT%H:%M:%SZ 2>/dev/null \
        || date -u -d "${STALENESS_FLOOR_DAYS} days ago" +%Y-%m-%dT%H:%M:%SZ)
# Authenticated when a token is around (sync-ppocr-sdk.yml passes GH_TOKEN, a local `gh auth token`
# counts if you have one): unauthenticated GitHub API calls from Actions runners share heavily
# rate-limited IPs, so a bare curl there is a coin flip. Unauthenticated is ample for a manual run.
GH_API_TOKEN="${GH_TOKEN:-${GITHUB_TOKEN:-$(gh auth token 2>/dev/null || true)}}"
AUTH_HEADER=()
[ -n "$GH_API_TOKEN" ] && AUTH_HEADER=(-H "Authorization: Bearer $GH_API_TOKEN")

LATEST_SHA=$(curl -s --connect-timeout 5 --max-time 10 "${AUTH_HEADER[@]}" \
    "https://api.github.com/repos/PaddlePaddle/PaddleOCR/commits?until=$UNTIL&per_page=1" \
    | grep -m1 -oE '"sha": *"[0-9a-f]{40}"' | grep -oE '[0-9a-f]{40}')

emit current_sha "$CURRENT_SHA"
emit latest_sha "$LATEST_SHA"

if [ -z "$LATEST_SHA" ]; then
    emit has_update false
    log_warn "⚠️ Could not reach upstream (network?) — skipping version check."
    exit 0
fi

# A pin can be younger than the floor, and then its history holds the commit found above.
HAS_UPDATE=$(vox_pin_update "$UPSTREAM_URL" "$CURRENT_SHA" "$LATEST_SHA" "") || HAS_UPDATE=unknown
LATEST_SHORT=${LATEST_SHA:0:9}
emit has_update "$HAS_UPDATE"

if [ "$HAS_UPDATE" = true ]; then
    log_warn "🚀 UPDATE AVAILABLE: $CURRENT_SHORT -> $LATEST_SHORT (upstream default branch)"
    vox_patch_dry_run ppocr-sdk "$LATEST_SHA" "$LATEST_SHORT"
    if [ "$REPORT" != true ]; then
        echo -e "\nThis is a ${YELLOW}vendored + patched${NC} module. To update:"
        echo "  1. $(vox_fork_step ppocr-sdk "git fetch --depth 1 origin $LATEST_SHA && git checkout $LATEST_SHA")"
        echo "  2. git add vendor/paddleocr-upstream   # re-pin the submodule"
        echo "  3. ./scripts/vox patches revendor ppocr-sdk   # upstream's files in place of ours"
        echo "  4. ./scripts/vox patches apply ppocr-sdk      # our patches on top, conflicts to resolve by hand"
        echo "  5. ./scripts/vox patches regen ppocr-sdk      # the patches anew, against the new version"
        echo -e "  6. Rebuild + retest before committing.\n"
    fi
elif [ "$HAS_UPDATE" = unknown ]; then
    log_warn "⚠️ Could not compare the pin with $LATEST_SHORT, upstream's newest commit past the floor (network?)."
elif [ "$CURRENT_SHA" != "$LATEST_SHA" ]; then
    log_info "✅ ppocr-sdk vendor is up to date: its pin, $CURRENT_SHORT, is newer than $LATEST_SHORT, upstream's newest commit past the floor."
else
    log_info "✅ ppocr-sdk vendor is up to date ($CURRENT_SHORT)."
fi
