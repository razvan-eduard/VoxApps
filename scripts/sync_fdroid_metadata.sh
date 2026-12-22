#!/bin/bash
set -e

# Syncs GitHub release bodies (changelogs) and fastlane assets to F-Droid metadata structure.
# Format: metadata/<applicationId>/en-US/changelogs/<versionCode>.txt
# Assets: metadata/<applicationId>/en-US/icon.png, summary.txt, description.txt, phoneScreenshots/*.png

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
cd "$VOX_ROOT" || exit 1

APPS=(
    "vox-commander:com.voxapps.commander:commander"
    "vox-notes:com.voxapps.notes:notes"
    "vox-expenses:com.voxapps.expenses:expenses"
    "vox-calendar:com.voxapps.calendar:calendar"
    "vox-hub:com.voxapps.hub:hub"
    "vox-vision:com.voxapps.vision:vision"
)

METADATA_DIR="metadata"
rm -rf "$METADATA_DIR"
mkdir -p "$METADATA_DIR"

# Check if gh is authenticated (still used for checks, though git log is primary now)
if ! gh auth status >/dev/null 2>&1; then
    if [ -z "$GH_TOKEN" ] && [ -z "$GITHUB_TOKEN" ]; then
        echo "Warning: gh CLI is not authenticated. Some remote checks might fail."
    fi
fi

for entry in "${APPS[@]}"; do
    IFS=":" read -r DIR APP_ID TAG_PREFIX <<< "$entry"

    echo "Processing $APP_ID..."

    # Get the latest two tags for this app to generate a range. The suffix setting makes git order
    # every <version>-<pre-release> before <version> itself; without it the longer name is the later.
    TAGS=$(git -c versionsort.suffix=- tag -l "${TAG_PREFIX}-v[0-9]*" --sort=-v:refname | head -n 2)
    LATEST_TAG=$(echo "$TAGS" | sed -n '1p')
    PREV_TAG=$(echo "$TAGS" | sed -n '2p')

    if [ -z "$LATEST_TAG" ]; then
        echo "  No tags found for $TAG_PREFIX, skipping changelog."
    else
        echo "  Latest tag: $LATEST_TAG"

        # Extract versionCode from the build.gradle.kts of the tag, the build the changelog is for.
        # Bounded to one number: `grep -oE` emits every number on every matching line, so a second
        # versionCode mention (a comment, a flavor) would otherwise turn this into a multi-line
        # value and the changelog path with it.
        VERSION_CODE=$(git show "$LATEST_TAG:$DIR/build.gradle.kts" | grep -m1 'versionCode' | grep -oE '[0-9]+' | head -1 || echo "")

        if [ -z "$VERSION_CODE" ]; then
            echo "  Warning: Could not find versionCode for $DIR at $LATEST_TAG, skipping changelog."
        else
            # Generate changelog using git log, scoped to this app's own directory only —
            # a shared core/* touch still shows up here whenever it happens to land in the
            # same commit as a change to this app's own files (build.gradle.kts, manifest,
            # source), but a pure core-only commit no longer leaks into every app's changelog
            # just because every app depends on that module.
            #
            # Kept: feat, fix, perf and refactor. Refactor was excluded as noise, on the reasoning
            # that nobody releases an app for one — but in this repo a refactor is routinely what
            # changes the app: a settings screen rebuilt on a shared component, a model list that
            # starts listing something it never showed. A release made only of those reported
            # "Maintenance update and performance improvements", which tells the user nothing and
            # is not even true.
            #
            # Still dropped: docs, chore, ci, deps, test, style, build — changes to the project
            # rather than to the thing installed on someone's phone.
            KEEP_TYPES='^- (feat|fix|perf|refactor)(\(|!?:)'
            if [ -n "$PREV_TAG" ]; then
                echo "  Generating changelog from $PREV_TAG to $LATEST_TAG..."
                CHANGELOG=$(git log "$PREV_TAG..$LATEST_TAG" --pretty=format:"- %s" --no-merges -- "$DIR" \
                    | grep -iE "$KEEP_TYPES" || true)
            else
                echo "  No previous tag found. Using last 1 commit for $LATEST_TAG..."
                CHANGELOG=$(git log "$LATEST_TAG" -1 --pretty=format:"- %s" --no-merges -- "$DIR" \
                    | grep -iE "$KEEP_TYPES" || true)
            fi

            # F-Droid's whatsNew field has a hard 500-character limit; fdroid update silently
            # truncates anything longer mid-character, which can cut a bullet off mid-word.
            # Trim to whole bullet lines that fit instead, so a long changelog degrades to
            # "here are the first few things" rather than a garbled half-word fragment.
            if [ ${#CHANGELOG} -gt 500 ]; then
                TRIMMED=""
                while IFS= read -r line; do
                    CANDIDATE="${TRIMMED:+$TRIMMED$'\n'}$line"
                    if [ ${#CANDIDATE} -gt 500 ]; then
                        break
                    fi
                    TRIMMED="$CANDIDATE"
                done <<< "$CHANGELOG"
                CHANGELOG="$TRIMMED"
            fi

            # After the trim, which keeps nothing when the first line alone is over the limit.
            if [ -z "$CHANGELOG" ]; then
                echo "  No changelog line to file, falling back to generic message."
                CHANGELOG="Maintenance update and performance improvements."
            fi

            # Create directory structure for changelogs
            CHANGELOG_DIR="$METADATA_DIR/$APP_ID/en-US/changelogs"
            mkdir -p "$CHANGELOG_DIR"

            # Write changelog file
            echo "$CHANGELOG" > "$CHANGELOG_DIR/${VERSION_CODE}.txt"
            echo "  Changelog written to $CHANGELOG_DIR/${VERSION_CODE}.txt"
        fi
    fi

    # --- Sync Fastlane Assets (Icons, Descriptions, Screenshots) ---
    FASTLANE_DIR="$DIR/fastlane/metadata/android/en-US"
    TARGET_EN_DIR="$METADATA_DIR/$APP_ID/en-US"
    mkdir -p "$TARGET_EN_DIR"

    # Icon
    if [ -f "$FASTLANE_DIR/images/icon.png" ]; then
        cp "$FASTLANE_DIR/images/icon.png" "$TARGET_EN_DIR/icon.png"
        echo "  Icon synced."
    fi

    # Summary (short description)
    if [ -f "$FASTLANE_DIR/short_description.txt" ]; then
        cp "$FASTLANE_DIR/short_description.txt" "$TARGET_EN_DIR/summary.txt"
        echo "  Summary synced."
    fi

    # Description (full description)
    if [ -f "$FASTLANE_DIR/full_description.txt" ]; then
        cp "$FASTLANE_DIR/full_description.txt" "$TARGET_EN_DIR/description.txt"
        echo "  Description synced."
    fi

    # Screenshots (Standard F-Droid structure: en-US/phoneScreenshots/)
    if [ -d "$FASTLANE_DIR/images/phoneScreenshots" ]; then
        mkdir -p "$TARGET_EN_DIR/phoneScreenshots"
        mkdir -p "$TARGET_EN_DIR/images/phoneScreenshots"
        for ext in png jpg jpeg; do
            cp "$FASTLANE_DIR/images/phoneScreenshots"/*.$ext "$TARGET_EN_DIR/phoneScreenshots/" 2>/dev/null || true
            cp "$FASTLANE_DIR/images/phoneScreenshots"/*.$ext "$TARGET_EN_DIR/images/phoneScreenshots/" 2>/dev/null || true
        done
        echo "  Screenshots synced."
    fi
done

echo "F-Droid metadata generation complete."
