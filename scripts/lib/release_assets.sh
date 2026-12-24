#!/bin/bash
# What this repository has released under a tag, and what that release holds. Sourced, after
# scripts/lib/common.sh, by the published-runtime checks, the DLC publish and scripts/vox.

# vox_release_query TAG
#
# Asks for the release TAG, published or a draft, in one request, and prints the answer: {"release":null}
# when there is none, and else an object under that key. When the request fails it prints gh's message on
# standard error alone and returns non-zero.
vox_release_query() {
    local found
    # shellcheck disable=SC2016 # the variables of the query
    found=$(gh api graphql -F owner='{owner}' -F name='{repo}' -f tag="$1" -f query='
        query($owner: String!, $name: String!, $tag: String!) {
            repository(owner: $owner, name: $name) { release(tagName: $tag) { isDraft } }
        }' --jq '.data.repository | tojson') || return 1
    printf '%s\n' "$found"
}

# vox_release_view TAG FIELDS FILTER
#
# Prints what the jq FILTER makes of the FIELDS of the release TAG, which may be a draft. Returns 1,
# with nothing printed, when no such release exists.
#
# Any other failure of gh leaves the question open (offline, not authenticated, rate-limited, no gh).
# Then it prints gh's message instead, as one line, and returns 2.
vox_release_view() {
    local answer status
    answer=$(gh release view "$1" --json "$2" --jq "$3" 2>&1)
    status=$?
    if [ "$status" -eq 0 ]; then
        printf '%s\n' "$answer"
        return 0
    fi
    # The exit status is the same for a release that does not exist and for most errors; the message
    # is what tells them apart. gh asks for a published release and for a draft in a request each, and
    # says the same when one of the two failed and the other found nothing, so a query for either decides.
    if grep -qx 'release not found' <<< "$answer"; then
        answer=$(vox_release_query "$1" 2>&1)
        case "$answer" in
            '{"release":null}') return 1 ;;
            '{"release":{'*) answer="gh release view finds no release $1, and there is one" ;;
        esac
    fi
    answer=$(printf '%s' "$answer" | tr -s '\r\n' ' ')
    printf '%s\n' "${answer:-gh ended with status $status and no message}"
    return 2
}

# vox_release_assets TAG [digests]
#
# Prints the asset names of the published release TAG, one a line: none when no such release exists,
# and none for a draft. A draft satisfies `gh release view` for an authenticated caller, but its
# assets 404 for the anonymous client every install is — a draft is not published.
#
# With `digests` each line is that of sha256sum: the SHA-256 that GitHub has of the asset, or `null` where
# it has none, two spaces and the name.
#
# When the lookup fails it prints the message instead and returns non-zero.
vox_release_assets() {
    local line=.name
    [ "${2:-}" != digests ] || line='"\(.digest // "null" | ltrimstr("sha256:"))  \(.name)"'
    vox_release_view "$1" assets,isDraft "select(.isDraft == false) | .assets[] | $line" || [ $? -eq 1 ]
}

# vox_release_state TAG
#
# Prints `published`, `draft` or `none` for the release TAG. When the lookup fails, or answers with
# neither `true` nor `false`, it prints that answer on standard error instead and returns non-zero.
vox_release_state() {
    local answer status=0
    answer=$(vox_release_view "$1" isDraft .isDraft) || status=$?
    case "$status:$answer" in
        0:false) echo published ;;
        0:true) echo draft ;;
        1:*) echo none ;;
        *)
            log_error "❌ The state of the release $1 is unknown: ${answer:-gh gave no answer}"
            return 1
            ;;
    esac
}
