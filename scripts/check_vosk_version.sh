#!/bin/bash

# Colours and log functions. PROJECT_ROOT is set below, from this script's own path.
# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

# --report: key=value on stdout for sync-vosk.yml, human logging on stderr. See the header there.
# shellcheck source=scripts/lib/upstream_report.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/upstream_report.sh"

PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TOML_FILE="$PROJECT_ROOT/gradle/libs.versions.toml"

# 1. Get current version from TOML file
CURRENT_VERSION=$(grep "^vosk =" "$TOML_FILE" | grep -oE "[0-9]+\.[0-9]+\.[0-9]+")

if [ -z "$CURRENT_VERSION" ]; then
    log_error "❌ Could not find Vosk version in libs.versions.toml"
    exit 1
fi

log_blue "🔍 Checking Vosk version (via Maven Central)..."
log_info "Current version: $CURRENT_VERSION"

# 2. Latest release of com.alphacephei:vosk-android, the artifact the catalogue resolves, from its
# Maven Central metadata. -f: an HTTP error page is no answer.
LATEST_VERSION=$(curl -fs --connect-timeout 5 --max-time 10 https://repo1.maven.org/maven2/com/alphacephei/vosk-android/maven-metadata.xml \
    | sed -n 's:.*<release>\([^<]*\)</release>.*:\1:p' | grep -oE "^[0-9]+\.[0-9]+\.[0-9]+$" | head -1)

# 3. Final Comparison
emit current "$CURRENT_VERSION"

# No answer is reported as such, never as "up to date".
if [ -z "$LATEST_VERSION" ]; then
    emit has_update false
    log_warn "⚠️ Could not reach Maven Central — could not determine the latest Vosk version."
    exit 0
fi

emit latest "$LATEST_VERSION"

if [ "$CURRENT_VERSION" != "$LATEST_VERSION" ]; then
    HIGHER_VERSION=$(printf "%s\n%s" "$CURRENT_VERSION" "$LATEST_VERSION" | sort -V | tail -1)

    if [ "$HIGHER_VERSION" == "$LATEST_VERSION" ]; then
        emit has_update true
        log_warn "🚀 UPDATE AVAILABLE: $CURRENT_VERSION -> $LATEST_VERSION"
        if [ "$REPORT" != true ]; then
            echo -e "\nTo update, modify your ${BLUE}gradle/libs.versions.toml${NC}:"
            grep -n "^vosk =" "$TOML_FILE" | sed 's/^/Line /'
            echo -e "Change to: ${GREEN}vosk = \"$LATEST_VERSION\"${NC}\n"
        fi
    else
        emit has_update false
        log_info "✅ Vosk is up to date ($CURRENT_VERSION)."
    fi
else
    emit has_update false
    log_info "✅ Vosk is up to date ($CURRENT_VERSION)."
fi
