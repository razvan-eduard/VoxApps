#!/bin/bash
# What a release of this repository holds. Sourced, after scripts/lib/common.sh, by the
# published-runtime checks.

# vox_release_assets TAG
#
# Prints the asset names of the published release TAG, one a line: none when no such release exists,
# and none for a draft. A draft satisfies `gh release view` for an authenticated caller, but its
# assets 404 for the anonymous client every install is — a draft is not published.
#
# Any other failure of gh leaves the question open (offline, not authenticated, rate-limited, no gh).
# Then it prints gh's message instead, as one line, and returns non-zero.
vox_release_assets() {
    local answer status
    answer=$(gh release view "$1" --json assets,isDraft \
        --jq 'select(.isDraft == false) | .assets[].name' 2>&1)
    status=$?
    if [ "$status" -eq 0 ]; then
        printf '%s\n' "$answer"
        return 0
    fi
    # The exit status is the same for a release that does not exist and for most errors; the message
    # is what tells them apart.
    ! grep -qx 'release not found' <<< "$answer" || return 0
    answer=$(printf '%s' "$answer" | tr -s '\r\n' ' ')
    printf '%s\n' "${answer:-gh ended with status $status and no message}"
    return 1
}
