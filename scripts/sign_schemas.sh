#!/bin/bash
set -uo pipefail

# Signs the shipped schemas, so an app can tell "this is what the maintainer published" apart from
# "this is what the server sent me".
#
# Why this exists: every launch fetches remote-schemas/<app>/*.json and adopts what it gets, with no
# authenticity check — the SHA-256 already in RemoteSchema compares the download against the *last
# download*, which answers "did this change?", not "is this genuine?". Those schemas define engine
# endpoints and the NLU prompt, so whoever can serve that path can change where every install sends
# speech, at the next launch, without an app update.
#
# The shape is a signed manifest rather than a signature per file: one signature covers every
# filename and hash together, so removing or adding a file is as detectable as editing one.
#
#     ./scripts/vox schemas sign      # writes remote-schemas/manifest.json{,.sig}
#     ./scripts/vox schemas verify    # checks the manifest against the files and the public key
#
# Signing is local: the key is not a CI secret, and CI only verifies. That is on purpose — the
# release keystore already is a secret (it must be, or CI could not sign APKs), and putting this key
# beside it would mean a single account compromise yields both a malicious APK and malicious
# schemas. The public half is committed (remote-schemas/signing-key.pub) and compiled into the apps,
# which is what makes verification mean anything.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
cd "$VOX_ROOT" || exit 1

# Where key material lives on a developer machine: outside the repository, so `git clean -xfd`
# cannot delete it and no ignore rule is load-bearing. Same directory as the release keystore.
DEFAULT_KEY="$VOX_KEY_DIR/schema-signing.pem"
KEY_POLICY="Signing is local: the key is not a CI secret, and CI only verifies."

SCHEMA_DIR="remote-schemas"
MANIFEST="$SCHEMA_DIR/manifest.json"
SIGNATURE="$SCHEMA_DIR/manifest.json.sig"
PUBLIC_KEY="$SCHEMA_DIR/signing-key.pub"

MODE="${1:-sign}"

# What a run writes on the way to its result, removed however the run ends.
TEMPORARY=()
trap 'rm -rf ${TEMPORARY[@]+"${TEMPORARY[@]}"}' EXIT

# sha256 of a file, portable between macOS (shasum) and Ubuntu runners (sha256sum).
file_hash() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

# Every schema, keyed by the path an app actually requests (<folder>/<file>) so the manifest is
# checkable against a URL without knowing anything about this repo's layout. Returns non-zero when
# the schemas cannot be listed or one of them cannot be hashed.
build_manifest() {
    {
        echo '{'
        echo '  "version": 1,'
        # A counter the app refuses to go backwards on. Without it, an attacker who can serve files
        # but cannot sign could replay an OLD, genuinely-signed manifest and its old schemas — every
        # signature checking out while the app quietly downgrades to, say, an endpoint since moved
        # off. Seconds since the epoch: monotonic, and no state to keep between runs.
        echo "  \"serial\": ${SERIAL:-$(date -u +%s)},"
        echo '  "files": {'
        first=true
        find "$SCHEMA_DIR" -mindepth 2 -name '*.json' ! -name 'manifest.json' | sort | while IFS= read -r f; do
            rel="${f#"$SCHEMA_DIR"/}"
            hash=$(file_hash "$f") || exit 1
            [ "$first" = true ] || echo ','
            printf '    "%s": "%s"' "$rel" "$hash"
            first=false
        done || return 1
        echo
        echo '  }'
        echo '}'
    }
}

# check_signature <manifest> <signature>
#
# Fails, saying why, unless the public key verifies the base64 signature in the second file over the
# manifest in the first.
check_signature() {
    local decoded
    [ -f "$PUBLIC_KEY" ] || { log_error "❌ No $PUBLIC_KEY"; return 1; }
    decoded=$(mktemp) || { log_error "❌ mktemp made no file for the decoded signature."; return 1; }
    TEMPORARY+=("$decoded")
    openssl base64 -d -A -in "$2" -out "$decoded"
    if ! openssl dgst -sha256 -verify "$PUBLIC_KEY" -signature "$decoded" "$1" >/dev/null 2>&1; then
        log_error "❌ Manifest signature does NOT verify against $PUBLIC_KEY."
        return 1
    fi
}

case "$MODE" in
    sign)
        KEY_FILE="${SCHEMA_SIGNING_KEY_FILE:-}"
        [ -z "$KEY_FILE" ] && [ -f "$DEFAULT_KEY" ] && KEY_FILE="$DEFAULT_KEY"
        TMP_KEY=""
        if [ -z "$KEY_FILE" ] && [ -n "${SCHEMA_SIGNING_KEY:-}" ]; then
            TMP_KEY=$(mktemp)
            TEMPORARY+=("$TMP_KEY")
            printf '%s' "$SCHEMA_SIGNING_KEY" > "$TMP_KEY"
            KEY_FILE="$TMP_KEY"
        fi
        if [ -z "$KEY_FILE" ] || [ ! -f "$KEY_FILE" ]; then
            log_error "❌ No signing key."
            log_error "   $KEY_POLICY"
            log_error "   Locally: put it at $DEFAULT_KEY, or set SCHEMA_SIGNING_KEY_FILE"
            if [ -f "$PUBLIC_KEY" ]; then
                log_error "   It has to be the private half of $PUBLIC_KEY."
            else
                log_error "   To create one: ./scripts/vox schemas keygen"
            fi
            exit 1
        fi

        # The serial is a clock reading, and a clock can go backwards — a machine with a skewed or
        # just-corrected clock would sign a manifest the apps then refuse as older than the one they
        # already have, and nothing would say so: updates would simply stop arriving. Never emit a
        # serial that is not greater than the one already published.
        PREV_SERIAL=0
        [ -f "$MANIFEST" ] && PREV_SERIAL=$(grep -oE '"serial": *[0-9]+' "$MANIFEST" | grep -oE '[0-9]+' || echo 0)
        NOW=$(date -u +%s)
        if [ "$NOW" -le "$PREV_SERIAL" ]; then
            log_warn "⚠️ This machine's clock ($NOW) is not ahead of the published serial ($PREV_SERIAL)."
            log_warn "   Using $((PREV_SERIAL + 1)) so the apps still accept this — but check the clock."
            SERIAL=$((PREV_SERIAL + 1))
        else
            SERIAL="$NOW"
        fi
        export SERIAL

        # The new manifest and its signature are made in a directory beside the old ones and renamed
        # over them once both are whole and the public key verifies them, so a step that fails before
        # the renames leaves the signed set as it was.
        if ! STAGE=$(mktemp -d "$SCHEMA_DIR/.signing.XXXXXX"); then
            log_error "❌ Nothing signed: $SCHEMA_DIR cannot be written."
            exit 1
        fi
        TEMPORARY+=("$STAGE")
        if ! { CONTENT=$(build_manifest) && printf '%s\n' "$CONTENT" > "$STAGE/manifest.json"; }; then
            log_error "❌ Nothing signed: the manifest could not be made."
            exit 1
        fi
        if ! { openssl dgst -sha256 -sign "$KEY_FILE" -out "$STAGE/signature" "$STAGE/manifest.json" \
                && openssl base64 -A -in "$STAGE/signature" -out "$STAGE/manifest.json.sig"; }; then
            log_error "❌ Signing failed."
            exit 1
        fi
        if ! check_signature "$STAGE/manifest.json" "$STAGE/manifest.json.sig"; then
            log_error "❌ Nothing signed with $KEY_FILE."
            exit 1
        fi
        if ! { mv -f "$STAGE/manifest.json" "$MANIFEST" \
                && mv -f "$STAGE/manifest.json.sig" "$SIGNATURE"; }; then
            log_error "❌ The new manifest and its signature could not be put in place."
            exit 1
        fi

        log_info "✅ Signed $(grep -c '": "' "$MANIFEST") schema(s)."
        log_info "   $MANIFEST"
        log_info "   $SIGNATURE"
        ;;

    verify)
        [ -f "$MANIFEST" ]   || { log_error "❌ No $MANIFEST — run: ./scripts/vox schemas sign"; exit 1; }
        [ -f "$SIGNATURE" ]  || { log_error "❌ No $SIGNATURE"; exit 1; }

        check_signature "$MANIFEST" "$SIGNATURE" || exit 1
        log_info "✅ Manifest signature is valid."

        # A valid signature over a stale manifest still means tampering, so check the files too.
        FAILED=0
        while IFS= read -r f; do
            rel="${f#"$SCHEMA_DIR"/}"
            want=$(grep -F "\"$rel\": \"" "$MANIFEST" | grep -oE '[0-9a-f]{64}')
            got=$(file_hash "$f")
            if [ -z "$want" ]; then
                log_error "  ❌ $rel is not in the manifest"; FAILED=1
            elif [ "$want" != "$got" ]; then
                log_error "  ❌ $rel does not match the manifest"; FAILED=1
            fi
        done < <(find "$SCHEMA_DIR" -mindepth 2 -name '*.json' ! -name 'manifest.json' | sort)
        # And the other way round: every path the manifest holds has its file.
        while IFS= read -r rel; do
            [ -f "$SCHEMA_DIR/$rel" ] || { log_error "  ❌ $rel is in the manifest, but its file is gone"; FAILED=1; }
        done < <(sed -nE 's/^ *"(.+)": "[0-9a-f]{64}",?$/\1/p' "$MANIFEST")

        if [ "$FAILED" -eq 0 ]; then
            log_info "✅ Every schema matches its recorded hash."
        else
            log_error "❌ Re-sign after changing a schema: ./scripts/vox schemas sign"
            exit 1
        fi
        ;;

    keygen)
        OUT=""
        REPLACE_PUBLIC_KEY=false
        for arg in "${@:2}"; do
            case "$arg" in
                --replace-public-key) REPLACE_PUBLIC_KEY=true ;;
                -*) log_error "❌ Unknown option: $arg"; exit 1 ;;
                ?*)
                    [ -z "$OUT" ] || { log_error "❌ Two paths for one private key: $OUT and $arg"; exit 1; }
                    OUT="$arg" ;;
            esac
        done
        OUT="${OUT:-$DEFAULT_KEY}"
        if [ -f "$OUT" ]; then
            log_error "❌ $OUT already exists — refusing to overwrite a signing key."
            exit 1
        fi
        if [ -f "$PUBLIC_KEY" ] && ! $REPLACE_PUBLIC_KEY; then
            log_error "❌ $PUBLIC_KEY already exists — left as it is, and no key was made."
            log_error "   Installed apps trust only the public key compiled into them, not one that replaces it."
            log_error "   To replace it: ./scripts/vox schemas keygen --replace-public-key [out.pem]"
            exit 1
        fi
        mkdir -p "$(dirname "$OUT")" && chmod 700 "$(dirname "$OUT")" 2>/dev/null
        # ECDSA P-256: java.security verifies SHA256withECDSA on every Android version this app
        # supports, unlike Ed25519 which needs API 33+.
        if ! { openssl ecparam -name prime256v1 -genkey -noout -out "$OUT" \
                && chmod 600 "$OUT" \
                && openssl ec -in "$OUT" -pubout -out "$PUBLIC_KEY"; }; then
            log_error "❌ The key pair could not be made."
            [ ! -e "$OUT" ] || log_error "   $OUT is left, with no public half in place: remove it before the next try."
            exit 1
        fi
        log_info "✅ Private key: $OUT  (NOT in the repo — keep it; anyone holding it"
        log_info "   can sign schemas for every install)"
        log_info "   $KEY_POLICY"
        log_info "✅ Public key:  $PUBLIC_KEY  (committed, and embedded in the apps)"
        ;;

    *)
        log_error "Usage: $0 [sign|verify|keygen]"
        exit 1
        ;;
esac
