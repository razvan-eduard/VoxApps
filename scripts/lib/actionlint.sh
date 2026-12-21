#!/bin/bash
# The pinned actionlint. Sourced by scripts/tests/run.sh, after scripts/lib/common.sh.
#
# actionlint (rhysd/actionlint, MIT) runs from a release archive, so every host lints with the same
# release. That release and the sha256 of its archive for each platform are written here and nowhere
# else. The archive is kept in a cache directory outside the repository and compared with its sha256
# on every use, before anything is unpacked from it.

# The release, and the sha256 of each of its archives as that release's own
# actionlint_<version>_checksums.txt lists them. A new version takes its four lines from its own
# checksums file.
ACTIONLINT_VERSION=1.7.12
vox_actionlint_sha256() {
    case "$1" in
        linux_amd64)  echo 8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8 ;;
        linux_arm64)  echo 325e971b6ba9bfa504672e29be93c24981eeb1c07576d730e9f7c8805afff0c6 ;;
        darwin_amd64) echo 5b44c3bc2255115c9b69e30efc0fecdf498fdb63c5d58e17084fd5f16324c644 ;;
        darwin_arm64) echo aba9ced2dee8d27fecca3dc7feb1a7f9a52caefa1eb46f3271ea66b6e0e6953f ;;
        *) return 1 ;;
    esac
}

# This host as a release archive names it: <os>_<arch>.
vox_actionlint_platform() {
    local os arch
    case "$(uname -s)" in
        Linux)  os=linux ;;
        Darwin) os=darwin ;;
        *) return 1 ;;
    esac
    case "$(uname -m)" in
        x86_64|amd64)  arch=amd64 ;;
        arm64|aarch64) arch=arm64 ;;
        *) return 1 ;;
    esac
    printf '%s_%s' "$os" "$arch"
}

# vox_fetch_verified <url> <sha256> <file>
#
# Leaves <file> holding the bytes that sha256 names: the file already there when it matches, else a
# download of <url>. A file that does not match, found there or just downloaded, is removed, so no
# other bytes are ever left under that name. The download goes to a file of its own beside <file>,
# made by mktemp, and takes the name only once its sha256 matches, so two calls for one <file> do
# not write into each other; that file is removed on every failure. A connection that is refused or
# times out is tried again, three times. Returns 0 with the file in place, 2 when the host could not
# be reached (a name that does not resolve, a connection still refused or timed out), and 1 for
# everything else: no sha256 given, a directory that cannot be written, an HTTP error, a sha256
# that does not match or cannot be computed. The reason goes to stderr.
vox_fetch_verified() {
    local url="$1" sha="$2" dest="$3" dir tmp got rc
    if [ -z "$sha" ]; then
        echo "no sha256 given for $url" >&2
        return 1
    fi
    if [ -f "$dest" ]; then
        [ "$(vox_sha256 "$dest" 2>/dev/null)" != "$sha" ] || return 0
        rm -f "$dest"
    fi
    dir=$(dirname "$dest")
    if ! mkdir -p "$dir" 2>/dev/null || ! tmp=$(mktemp "$dest.XXXXXX" 2>/dev/null); then
        echo "cannot write to $dir, where the download of $url is kept" >&2
        return 1
    fi
    curl -fsSL --retry 3 --retry-connrefused --connect-timeout 10 --max-time 120 -o "$tmp" "$url"
    rc=$?
    if [ "$rc" -ne 0 ]; then
        rm -f "$tmp"
        case "$rc" in
            5|6|7|28) echo "could not reach $url (curl exit $rc)" >&2; return 2 ;;
            *)        echo "could not download $url (curl exit $rc)" >&2; return 1 ;;
        esac
    fi
    got=$(vox_sha256 "$tmp" 2>/dev/null)
    if [ -z "$got" ] || [ "$got" != "$sha" ]; then
        rm -f "$tmp"
        echo "sha256 mismatch for $url: expected $sha, got ${got:-none}" >&2
        return 1
    fi
    if ! mv -f "$tmp" "$dest"; then
        rm -f "$tmp"
        echo "cannot write to $dir, where the download of $url is kept" >&2
        return 1
    fi
}

# vox_actionlint <dir>
#
# Unpacks the pinned actionlint binary into <dir> and prints its path. The archive comes from the
# cache directory, or from the release when the cache holds none that matches the pinned sha256.
# Returns as vox_fetch_verified does.
vox_actionlint() {
    local dir="$1" platform sha archive cache
    if ! platform=$(vox_actionlint_platform) || ! sha=$(vox_actionlint_sha256 "$platform"); then
        echo "no actionlint archive is pinned for $(uname -sm)" >&2
        return 1
    fi
    mkdir -p "$dir" || return 1
    archive="actionlint_${ACTIONLINT_VERSION}_${platform}.tar.gz"
    cache="${XDG_CACHE_HOME:-${HOME:-${TMPDIR:-/tmp}}/.cache}/voxapps"
    vox_fetch_verified \
        "https://github.com/rhysd/actionlint/releases/download/v${ACTIONLINT_VERSION}/$archive" \
        "$sha" "$cache/$archive" || return $?
    if ! tar -xzf "$cache/$archive" -C "$dir" actionlint; then
        echo "could not unpack $cache/$archive" >&2
        return 1
    fi
    printf '%s\n' "$dir/actionlint"
}
