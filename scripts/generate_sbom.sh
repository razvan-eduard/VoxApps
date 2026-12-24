#!/bin/bash
set -euo pipefail

# The bill of materials for one app, as CycloneDX JSON.
#
#     ./scripts/vox release sbom commander
#     ./scripts/vox release sbom vision --out /tmp/
#
# The SBOM goes to the repository root, or to the folder that --out names. A relative one starts at the
# caller's folder.
#
# Two sources, because one is not enough here. The CycloneDX Gradle plugin describes the resolved
# dependency graph, which is every Maven and JitPack artifact the APK links. It cannot describe what
# this repository compiles from vendored source: whisper.cpp, llama.cpp and OpenCV are built from their
# submodules, the first two against the OpenCL headers, and the openWakeWord, PaddleOCR and MakeACopy
# code is a fork or a port in this tree. They appear in no configuration and would be missing from a
# plain SBOM of an app that ships them. Each is added here as its upstream, which is a submodule: at
# the commit the tree records and under the URL .gitmodules records. A library that an app takes from a
# file of this tree is no module, so the plugin leaves it out too: it is added at the version it states.
#
# See docs/BUILD_TIME_DEPENDENCIES.md for what each vendored dependency is and how it is kept in
# step with upstream.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
CALLER_DIR=$PWD
cd "$VOX_ROOT" || exit 1

APP="${1:-}"
OUT_DIR=$VOX_ROOT
shift || true
while [ $# -gt 0 ]; do
    case "$1" in
        --out)
            OUT_DIR="${2:?--out needs a directory}"
            vox_is_absolute "$OUT_DIR" || OUT_DIR="$CALLER_DIR/$OUT_DIR"
            shift 2 ;;
        *) log_error "Unknown argument: $1"; exit 1 ;;
    esac
done

case "$APP" in
    commander|vision|notes|calendar|expenses|hub) ;;
    *) log_error "Usage: vox release sbom <commander|vision|notes|calendar|expenses|hub> [--out DIR]"; exit 1 ;;
esac

# The folder is made when there is an SBOM to put in it. Whether it can be is asked here, ahead of
# Gradle: the part of its path that exists has to be a folder to write in.
ABOVE=$OUT_DIR
until [ -e "$ABOVE" ]; do ABOVE=$(dirname "$ABOVE"); done
if [ ! -d "$ABOVE" ] || [ ! -w "$ABOVE" ]; then
    log_error "❌ No SBOM can go to $OUT_DIR: $ABOVE is no folder to write in."
    exit 1
fi

MODULE=":vox-$APP"
# The report in cyclonedx/ is made from the one in cyclonedx-direct/, which Gradle takes for up to date
# when the dependencies change and their artifacts do not. Without the two, this run writes both.
REPORTS="vox-$APP/build/reports"
rm -rf "$REPORTS/cyclonedx" "$REPORTS/cyclonedx-direct"
log_blue "📦 Resolving $MODULE's dependency graph…"
./gradlew "$MODULE:cyclonedxBom" --no-daemon -q

BOM="$REPORTS/cyclonedx/bom.json"
[ -f "$BOM" ] || { log_error "❌ The CycloneDX plugin produced no $BOM."; exit 1; }

# Which vendored sources this app actually compiles. An app that ships none gets none — an SBOM
# claiming OpenCV for Vox Notes would be worse than one that omits it. One a line: the submodule of
# its upstream, and the name of its component.
case "$APP" in
    commander) VENDORED="vox-commander/src/main/cpp/whisper.cpp|whisper.cpp
vox-commander/src/main/cpp/llama.cpp|llama.cpp
vendor/OpenCL-Headers|OpenCL-Headers
vendor/openwakeword-android-kt|openwakeword-android-kt" ;;
    vision)    VENDORED="vendor/opencv|opencv
vendor/paddleocr-upstream|PaddleOCR
vendor/makeacopy-upstream|MakeACopy" ;;
    *)         VENDORED="" ;;
esac

# Which libraries this app takes from a file of this tree. One a line: the file, the name of its
# component, the version that the file states, the SHA-256 it has at that version, and the repository of
# its owner. A file with another SHA-256 is another one, and stops the run.
case "$APP" in
    commander) FILES="vox-commander/libs/spotify-app-remote.aar|spotify-app-remote|0.8.0\
|b5a6dd880eaf01f63a871cba9ef7af77c341f8a94ffc8fdf2e9021f9a9d4c198|https://github.com/spotify/android-sdk.git" ;;
    *)         FILES="" ;;
esac

VERSION_NAME=$(grep -m1 'versionName' "vox-$APP/build.gradle.kts" | sed 's/.*"\(.*\)".*/\1/')
# Named like the APK beside it: VoxCommander-sbom.json, not Voxcommander-.
APP_NAME="Vox$(printf '%s' "${APP:0:1}" | tr '[:lower:]' '[:upper:]')${APP:1}"
TARGET="$OUT_DIR/${APP_NAME}-sbom.json"

trap 'rm -f "$TARGET.part"' EXIT
BOM="$BOM" VENDORED="$VENDORED" FILES="$FILES" TARGET="$TARGET" APP_NAME="$APP_NAME" VERSION_NAME="$VERSION_NAME" python3 <<'PY'
import hashlib, json, os, subprocess, sys

bom = json.load(open(os.environ["BOM"]))
# The plugin lists none when no configuration has the name that build-logic limits it to.
if not bom.get("components"):
    sys.exit(f"❌ No SBOM: {os.environ['BOM']} lists no component.")
added = 0

for line in filter(None, (l.strip() for l in os.environ["VENDORED"].split("\n"))):
    path, name = line.split("|")
    # The commit the submodule is pinned to *is* the version: it is more precise than the tag it may
    # or may not sit on. Where HEAD has no such path, git prints the name it was asked for and fails.
    pin = subprocess.run(["git", "rev-parse", f"HEAD:{path}"], capture_output=True, text=True)
    if pin.returncode != 0:
        sys.exit(f"❌ No SBOM: {path}, the path of {name}, does not resolve at HEAD.\n   {pin.stderr.strip()}")
    sha = pin.stdout.strip()
    url = subprocess.run(["git", "config", "-f", ".gitmodules", f"submodule.{path}.url"],
                         capture_output=True, text=True, check=True).stdout.strip()
    bom.setdefault("components", []).append({
        "type": "library",
        "name": name,
        "version": sha[:12],
        "scope": "required",
        "purl": f"pkg:github/{url.split('github.com/')[1].removesuffix('.git')}@{sha}",
        "externalReferences": [{"type": "vcs", "url": url}],
        "properties": [
            {"name": "voxapps:vendored", "value": path},
            {"name": "voxapps:builtFromSource", "value": "true"},
        ],
    })
    added += 1

for line in os.environ["FILES"].splitlines():
    path, name, version, sha256, url = line.split("|")
    with open(path, "rb") as library:
        found = hashlib.sha256(library.read()).hexdigest()
    if found != sha256:
        sys.exit(f"❌ No SBOM: {path} is not the file listed as {name} {version}: its SHA-256 is {found}.")
    bom["components"].append({
        "type": "library",
        "name": name,
        "version": version,
        "scope": "required",
        "hashes": [{"alg": "SHA-256", "content": sha256}],
        "externalReferences": [{"type": "vcs", "url": url}],
        "properties": [
            {"name": "voxapps:vendored", "value": path},
            {"name": "voxapps:builtFromSource", "value": "false"},
        ],
    })

meta = bom.setdefault("metadata", {})
meta.setdefault("component", {})
meta["component"].update({
    "type": "application",
    "name": os.environ["APP_NAME"],
    "version": os.environ["VERSION_NAME"],
})

# The SBOM takes its name once it is whole: closing the file is what writes its last block.
target = os.environ["TARGET"]
os.makedirs(os.path.dirname(target), exist_ok=True)
with open(target + ".part", "w") as out:
    json.dump(bom, out, indent=2)
os.replace(target + ".part", target)
print(f"  {len(bom.get('components', []))} components ({added} built from vendored source)")
PY

log_info "✅ $TARGET"
