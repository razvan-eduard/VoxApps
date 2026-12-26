#!/bin/bash
# Tests for the automation itself.
#
# The Kotlin tests cover the apps. What gates every release is shell and workflows, and a fault there
# that no case here catches is found by dispatching a real bot and reading the failure, i.e. by using
# production as the test environment.
#
# Among what is asserted here are the contracts that, when broken, break a bot silently:
#   - every check answers in machine-readable form, and only that, on stdout
#   - every check always states has_update as true, false or unknown, including when the network or a
#     submodule is missing
#   - the dispatcher routes to the right script and refuses nonsense
#   - a vendored fork equals upstream + patches, and the check FAILS when it does not
#
# Deliberately network-tolerant: a check that cannot reach upstream must still emit
# has_update=false rather than nothing, so these pass offline. That is itself one of the contracts.
#
#     ./scripts/vox test
set -uo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"
cd "$VOX_ROOT" || exit 1

PASS=0
FAIL=0
SKIP=0

ok()   { PASS=$((PASS + 1)); printf "  ${GREEN}✓${NC} %s\n" "$1"; }
bad()  { FAIL=$((FAIL + 1)); printf "  ${RED}✗${NC} %s\n" "$1"; [ -n "${2:-}" ] && printf "      %s\n" "$2"; }
# A case that cannot run here (no authenticated gh, no network) is neither a pass nor a failure:
# `skip "what" "why"` prints it as skipped and counts it in a tally of its own.
skip() { SKIP=$((SKIP + 1)); printf "  ${YELLOW}-${NC} %s: skipped (%s)\n" "$1" "$2"; }

# A case that plants a fault in a tracked file calls `backup FILE` first, edits FILE, and calls
# `restore FILE` once it has its verdict. The copy is FILE.testbak, written under another name and
# renamed into place, so a FILE.testbak that exists is always whole. Every file backed up is also
# restored when the script ends, whatever ends it: each signal trap turns its signal into an `exit`
# with the status a shell reports for that signal, and the EXIT trap restores, deaf to further
# signals until it is done.
PLANTED=()
backup()  { PLANTED+=("$1"); cp -p "$1" "$1.testbak.part" && mv -f "$1.testbak.part" "$1.testbak"; }
restore() {
    local f
    for f in "$@"; do
        [ ! -f "$f.testbak" ] || mv -f "$f.testbak" "$f"
        rm -f "$f.testbak.part"
    done
}

# `scratch NAME` makes a directory for a section's own files and puts its path in the variable
# NAME. The EXIT trap removes every such directory once the planted files are restored, so none
# outlives the run, whatever ends it. A directory that cannot be made ends the run.
SCRATCH=()
scratch() {
    local dir
    if ! dir=$(mktemp -d) || [ -z "$dir" ]; then
        log_error "❌ mktemp made no scratch directory"
        exit 1
    fi
    SCRATCH+=("$dir")
    printf -v "$1" '%s' "$dir"
}
trap 'trap "" INT TERM HUP; restore ${PLANTED[@]+"${PLANTED[@]}"}
      rm -rf ${SCRATCH[@]+"${SCRATCH[@]}"}' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# With VOX_TEST_PROBE_FILE set, this script only plants a fault in that file, makes a scratch
# directory whose path it writes to a file beside it, and ends as VOX_TEST_PROBE_END says: by the
# `exit` below, or by that signal, which arrives while a foreground child still has the file to
# write to, as a case's own child has. It never reaches a case, so the cases below can run it
# without starting a suite of their own.
if [ -n "${VOX_TEST_PROBE_FILE:-}" ]; then
    backup "$VOX_TEST_PROBE_FILE"
    printf 'planted\n' >> "$VOX_TEST_PROBE_FILE"
    scratch PROBE_SCRATCH
    printf '%s\n' "$PROBE_SCRATCH" > "$VOX_TEST_PROBE_FILE.scratch"
    if [ "${VOX_TEST_PROBE_END:-exit}" != exit ]; then
        (
            kill -s "$VOX_TEST_PROBE_END" $$
            sleep 0.1
            printf 'late\n' >> "$VOX_TEST_PROBE_FILE"
            : > "$VOX_TEST_PROBE_FILE.child-done"
        )
    fi
    exit 3
fi

log_blue "── a planted fault never outlives the run ──────────────────"
# The probe above, run on a throwaway file once per way a run can end. Each time the file must read
# as it did before, with no backup beside it, and the probe's scratch directory must be gone. A
# signal must also find the run waiting for its child before it restores, or the child's last write
# would land on the restored file. A signal this run was started with ignored reaches no trap, so
# it leaves no interrupt to check.
PROBE_DIR=$(mktemp -d)
for end in exit INT TERM HUP; do
    how="its own exit"; want=3
    if [ "$end" != exit ]; then
        how="SIG$end"; want=$((128 + $(kill -l "$end")))
        if ! bash -c 'trap "exit 0" "$0"; kill -s "$0" $$; exit 1' "$end"; then
            skip "a run ended by $how leaves no planted fault, backup or scratch directory" \
                "$how is ignored in this run"
            continue
        fi
    fi
    rm -f "$PROBE_DIR"/victim*
    printf 'original\n' > "$PROBE_DIR/victim"
    VOX_TEST_PROBE_FILE="$PROBE_DIR/victim" VOX_TEST_PROBE_END=$end \
        bash "$VOX_ROOT/scripts/tests/run.sh" >/dev/null 2>&1
    rc=$?
    waited=yes
    [ "$end" = exit ] || [ -e "$PROBE_DIR/victim.child-done" ] || waited=no
    backups=$(find "$PROBE_DIR" -name '*.testbak*' | wc -l | tr -d ' ')
    made=$(cat "$PROBE_DIR/victim.scratch" 2>/dev/null)
    scratch_gone=no
    [ -z "$made" ] || [ -e "$made" ] || scratch_gone=yes
    if [ "$rc" -eq "$want" ] && [ "$waited" = yes ] && [ "$backups" -eq 0 ] \
            && [ "$scratch_gone" = yes ] && [ "$(cat "$PROBE_DIR/victim")" = original ]; then
        ok "a run ended by $how leaves no planted fault, backup or scratch directory"
    else
        bad "a run ended by $how does not undo its planted fault or its scratch directory" \
            "exit $rc (expected $want), waited for its child: $waited, backups left: $backups, scratch directory gone: $scratch_gone, the file holds: $(tr '\n' ' ' < "$PROBE_DIR/victim")"
    fi
done
rm -rf "$PROBE_DIR"

CHECKS=(vosk newpipe-extractor openwakeword opencv ppocr-sdk whisper llama docquad)

log_blue "── report contract ─────────────────────────────────────────"
for name in "${CHECKS[@]}"; do
    out=$(./scripts/vox check "$name" --report 2>/dev/null)

    # stdout carries key=value and nothing else. A banner or a stray echo here goes straight into
    # $GITHUB_OUTPUT and fails the step with "Invalid format".
    strays=$(printf '%s\n' "$out" | grep -vcE '^[a-z_]+=' || true)
    if [ "$strays" -eq 0 ] && [ -n "$out" ]; then
        ok "$name: stdout is key=value only"
    else
        bad "$name: stdout has $strays non key=value line(s)" "$(printf '%s' "$out" | head -2)"
    fi

    # An answer is always required. A silent exit reads as "unknown" to the parent and as an empty
    # output to a workflow, which is how a bot retires without anyone noticing.
    if printf '%s\n' "$out" | grep -qE '^has_update=(true|false|unknown)$'; then
        ok "$name: states has_update"
    else
        bad "$name: no has_update in report"
    fi
done

log_blue "── dispatcher ──────────────────────────────────────────────"
expect_ok()   { if "$@" >/dev/null 2>&1; then ok "$DESC"; else bad "$DESC"; fi; }
expect_fail() { if "$@" >/dev/null 2>&1; then bad "$DESC"; else ok "$DESC"; fi; }

DESC="bare invocation prints usage, exit 0";   expect_ok   ./scripts/vox
DESC="unknown flow rejected";                  expect_fail ./scripts/vox nonsense
DESC="incomplete command rejected";            expect_fail ./scripts/vox patches
DESC="unknown check name rejected";            expect_fail ./scripts/vox check nonsense --report
for route in "patches revendor" "patches apply" "sync build"; do
    refusal=$(./scripts/vox "${route% *}" 2>&1)
    if [[ "$(./scripts/vox)" == *$'\n'"  $route "* ]] && [[ "${refusal%%$'\n'*}" == *[:\|]" ${route#* }"* ]]; then
        ok "the usage text and the refusal of a missing command list $route"
    else
        bad "the usage text or the refusal of a missing command does not list $route" \
            "the refusal: ${refusal%%$'\n'*}"
    fi
done

# The route of the NDK pin prints the pin and nothing else, and appends it to the job environment when
# GITHUB_ENV names one. With no version to print, or no way to append it, it fails and prints nothing.
#
# `ndk_pin JOB_ENV [ROOT]` runs the route with GITHUB_ENV set to JOB_ENV, over the catalogue of the
# repository or of the directory ROOT, and leaves its output in out and its status in rc.
scratch NDK_PIN
ndk_pin() {
    out=$(GITHUB_ENV=$1 PROJECT_ROOT="${2:-$VOX_ROOT}" ./scripts/vox native ndk-pin 2>/dev/null); rc=$?
}
if [[ "$(./scripts/vox)" == *$'\n  native ndk-pin '* ]]; then
    ok "the usage text lists native ndk-pin"
else
    bad "the usage text does not list native ndk-pin"
fi
refusal=$(./scripts/vox native 2>&1)
for target in whisper-pin llama-pin opencv-stamp; do
    if [[ "$(./scripts/vox)" == *$'\n'"  native $target "* ]] && [[ "${refusal%%$'\n'*}" == *"| $target"* ]]; then
        ok "the usage text and the refusal of a missing target list native $target"
    else
        bad "the usage text or the refusal of a missing target does not list native $target" \
            "the refusal: ${refusal%%$'\n'*}"
    fi
done
out=$(env -u GITHUB_ENV ./scripts/vox native ndk-pin 2>/dev/null); rc=$?
if [ "$rc" -eq 0 ] && [ -n "$out" ] && grep -qxF "ndk = \"$out\"" gradle/libs.versions.toml; then
    ok "native ndk-pin prints the ndk value of gradle/libs.versions.toml: $out"
else
    bad "native ndk-pin does not print the ndk value of gradle/libs.versions.toml" \
        "exit $rc, printed: $(printf '%s' "$out" | head -1)"
fi
echo KEPT=1 > "$NDK_PIN/env"
ndk_pin "$NDK_PIN/env"
if [ "$rc" -eq 0 ] && [ -n "$out" ] && [ "$(cat "$NDK_PIN/env")" = "KEPT=1"$'\n'"NDK_VERSION=$out" ]; then
    ok "native ndk-pin appends NDK_VERSION to the job environment"
else
    bad "native ndk-pin does not append NDK_VERSION to the job environment" \
        "exit $rc, GITHUB_ENV holds: $(tr '\n' ' ' < "$NDK_PIN/env")"
fi
mkdir -p "$NDK_PIN/none" "$NDK_PIN/noted/gradle" "$NDK_PIN/other/gradle" "$NDK_PIN/empty/gradle" \
    "$NDK_PIN/unread/gradle"
echo 'ndk = "1.2.3" # not "4.5.6"' > "$NDK_PIN/noted/gradle/libs.versions.toml"
echo 'agp = "1.0"' > "$NDK_PIN/other/gradle/libs.versions.toml"
echo 'ndk = ""' > "$NDK_PIN/empty/gradle/libs.versions.toml"
echo "ndk = '1.2.3'" > "$NDK_PIN/unread/gradle/libs.versions.toml"
ndk_pin "" "$NDK_PIN/noted"
if [ "$rc" -eq 0 ] && [ "$out" = 1.2.3 ]; then
    ok "native ndk-pin prints the value of the ndk key, not a quoted word of the comment after it"
else
    bad "native ndk-pin does not print the value of an ndk key with a comment after it" \
        "exit $rc, printed: $(printf '%s' "$out" | head -1)"
fi
faults=""
for root in none other empty unread; do
    echo KEPT=1 > "$NDK_PIN/env"
    ndk_pin "$NDK_PIN/env" "$NDK_PIN/$root"
    [ "$rc" -ne 0 ] && [ -z "$out" ] && [ "$(cat "$NDK_PIN/env")" = KEPT=1 ] \
        || faults="$faults$root: exit $rc, printed: $(printf '%s' "$out" | head -1), GITHUB_ENV holds: $(tr '\n' ' ' < "$NDK_PIN/env"); "
done
if [ -z "$faults" ]; then
    ok "native ndk-pin fails without a version of digits and dots, prints nothing and leaves the job environment as it was"
else
    bad "native ndk-pin does not fail cleanly without a version of digits and dots" "$faults"
fi
ndk_pin "$NDK_PIN/none"
if [ "$rc" -ne 0 ] && [ -z "$out" ]; then
    ok "native ndk-pin fails when it cannot append to the job environment"
else
    bad "native ndk-pin hides that it could not append to the job environment" \
        "exit $rc, printed: $(printf '%s' "$out" | head -1)"
fi

log_blue "── what every script takes from common.sh ──────────────────"
# This suite sources the file itself, so its functions are at hand here.
out=$({ log_warn warned; log_error failed; } 2>/dev/null)
err=$({ log_warn warned; log_error failed; } 2>&1 >/dev/null)
if [ -z "$out" ] && [[ "$err" == *warned*failed* ]]; then
    ok "log_warn and log_error write to standard error and nothing to standard output"
else
    bad "log_warn or log_error writes to standard output" "standard output holds: $(printf '%s' "$out" | tr '\n' ' ')"
fi
# Without a variable that gives a key folder there is none, wherever the file is sourced from.
scratch HOMELESS
faults=""
for dir in "$VOX_ROOT" "$HOMELESS"; do
    # shellcheck disable=SC2016 # the shell that is started expands them
    found=$(cd "$dir" && env -u HOME -u USERPROFILE -u XDG_CONFIG_HOME -u VOX_KEY_DIR \
        bash -c 'source "$1/scripts/lib/common.sh"; printf %s "$VOX_KEY_DIR"' _ "$VOX_ROOT" 2>&1)
    [ -z "$found" ] || faults="$faults$found from $dir; "
done
if [ -z "$faults" ]; then
    ok "with no variable that gives one, there is no key folder"
else
    bad "with no variable that gives one, there is still a key folder" "$faults"
fi
# A command that needs the key folder takes an absolute one, in the forms Windows gives as well.
faults=""
key_dir_taken() { (VOX_KEY_DIR="$1/.voxapps"; vox_need_key_dir "nothing") 2>/dev/null; }
for dir in /home/me 'C:\Users\me' C:/Users/me '\\server\me'; do
    key_dir_taken "$dir" || faults="$faults$dir is refused; "
done
for dir in keys ./keys ../keys C:keys '\keys'; do
    ! key_dir_taken "$dir" || faults="$faults$dir is taken; "
done
if [ -z "$faults" ]; then
    ok "a key folder is taken by its absolute path alone, on Windows too"
else
    bad "a relative key folder is taken, or an absolute one is not" "$faults"
fi
# With CDPATH set, `cd` prints the folder it finds through it. A script started by a relative path
# answers as it does without.
faults=""
for run in "./scripts/vox patches verify none" "bash scripts/vox native llama-pin"; do
    # shellcheck disable=SC2086 # the words of a command
    out=$(CDPATH=. $run 2>&1; echo "exit $?")
    # shellcheck disable=SC2086
    [ "$out" = "$($run 2>&1; echo "exit $?")" ] || faults="$faults$run: $(printf '%s' "$out" | tr '\n' ' '); "
done
if [ -z "$faults" ]; then
    ok "CDPATH changes nothing for a script started by a relative path"
else
    bad "a script started by a relative path does not find its root with CDPATH set" "$faults"
fi

log_blue "── vendored invariant ──────────────────────────────────────"
if ./scripts/vox patches verify >/dev/null 2>&1; then
    ok "every fork is upstream + patches"
else
    bad "a vendored fork differs from upstream + patches"
fi

# A module that is not one of the forks is refused by its name, beside one that is, and nothing runs.
out=$(./scripts/vox patches verify wakeword wakewrod vendor/ppocr-sdk 2>&1); rc=$?
if [ "$rc" -ne 0 ] && [[ "$out" == *"'wakewrod'"*"'vendor/ppocr-sdk'"* ]] && [[ "$out" == *"ppocr-sdk wakeword"* ]] \
        && [[ "$out" != *"'wakeword'"* ]] && [ "$(grep -c '' <<< "$out")" -eq 2 ]; then
    ok "verify refuses each module that is no fork by its name, and names the forks"
else
    bad "verify does not refuse a module that is no fork by its name" "exit $rc, printed: $(tr '\n' ' ' <<< "$out")"
fi

# The check must FAIL on an unrecorded edit — a verifier that only ever passes proves nothing, and an
# edit that no patch holds is lost at the next re-vendor, which starts from upstream's own source.
CANARY="core/wakeword/src/main/kotlin/com/rementia/openwakeword/lib/ml/MelSpectrogram.kt"
if [ -f "$CANARY" ]; then
    backup "$CANARY"
    printf '\n// unrecorded edit — the invariant must notice this\n' >> "$CANARY"
    if ./scripts/vox patches verify wakeword >/dev/null 2>&1; then
        bad "verify PASSED with an unrecorded edit present (it proves nothing)"
    else
        ok "verify fails on an unrecorded edit"
    fi
    restore "$CANARY"
    if [ -z "$(git status --porcelain "$CANARY")" ]; then
        ok "canary restored, tree clean"
    else
        bad "canary NOT restored — working tree is dirty"
    fi
fi

log_blue "── schema parity ───────────────────────────────────────────"
if ./scripts/vox schemas parity >/dev/null 2>&1; then
    ok "every shipped schema entry is also published"
else
    bad "an app ships a schema entry the repository does not publish" \
        "run: ./scripts/vox schemas parity"
fi

# A build writes an app's assets over from remote-schemas/ (copyShippedSchemas), so a term in the
# assets alone is in no APK. A guard that cannot see that is worse than none.
PARITY_VICTIM="vox-expenses/src/main/assets/schemas/field_vocabularies.json"
if [ -f "$PARITY_VICTIM" ]; then
    backup "$PARITY_VICTIM"
    python3 - "$PARITY_VICTIM" <<'PYEOF'
import json, io, sys, collections
p = sys.argv[1]
d = json.load(io.open(p, encoding='utf-8'), object_pairs_hook=collections.OrderedDict)
d["banks"].append("ZZParityCanary")
io.open(p, 'w', encoding='utf-8').write(json.dumps(d, ensure_ascii=False, indent=2) + "\n")
PYEOF
    if ./scripts/vox schemas parity >/dev/null 2>&1; then
        bad "parity PASSED with a shipped-only term (it proves nothing)"
    else
        ok "parity fails on a term shipped but not published"
    fi
    restore "$PARITY_VICTIM"
fi

# Publishing an object no app ships yet is allowed wherever it stands in its list, so each shipped
# object is compared with its published namesake. The object published ahead here holds every endpoint
# of the shipped one behind it, the unpublished endpoint included. `plant_backend FILE WHAT` adds that
# endpoint to the first backend, or puts a backend ahead with no endpoints (empty) or with all (full),
# or puts two with no identity at the end, the first with all (nameless).
PARITY_SHIPPED="vox-commander/src/main/assets/schemas/media_services.json"
PARITY_PUBLISHED="remote-schemas/commander/media_services.json"
plant_backend() {
    python3 - "$@" <<'PYEOF'
import json, io, sys
path, planted = sys.argv[1:]
d = json.load(io.open(path, encoding='utf-8'))
first = d["backends"][0]
endpoints = first["endpoints"] + ["https://parity-canary.example"]
if planted == "endpoint":
    first["endpoints"] = endpoints
elif planted == "nameless":
    d["backends"] += [{"endpoints": endpoints}, {"endpoints": []}]
else:
    d["backends"].insert(0, {"id": "parity-canary", "endpoints": endpoints if planted == "full" else []})
io.open(path, 'w', encoding='utf-8').write(json.dumps(d, ensure_ascii=False, indent=2) + "\n")
PYEOF
}
backup "$PARITY_PUBLISHED"
plant_backend "$PARITY_PUBLISHED" empty
if out=$(./scripts/vox schemas parity 2>&1); then
    ok "an object published ahead of the shipped ones is no mismatch"
else
    bad "an object published ahead of the shipped ones is reported as a mismatch" \
        "$(printf '%s\n' "$out" | grep '^  - ' | head -1)"
fi
restore "$PARITY_PUBLISHED"
backup "$PARITY_PUBLISHED"
backup "$PARITY_SHIPPED"
plant_backend "$PARITY_PUBLISHED" full
plant_backend "$PARITY_SHIPPED" endpoint
out=$(./scripts/vox schemas parity 2>&1)
found=$(printf '%s\n' "$out" | grep '^  - ')
if [ "$(printf '%s\n' "$found" | grep -c .)" -eq 1 ] \
        && [[ "$found" == *"is missing ['https://parity-canary.example']"* ]]; then
    ok "an endpoint missing from an object behind one published ahead is the one mismatch reported"
else
    bad "an endpoint missing from an object behind one published ahead is not the one mismatch reported" \
        "$(printf '%s\n' "${found:-$out}" | tail -2 | tr '\n' ' ')"
fi
restore "$PARITY_PUBLISHED" "$PARITY_SHIPPED"
backup "$PARITY_SHIPPED"
plant_backend "$PARITY_SHIPPED" nameless
out=$(./scripts/vox schemas parity 2>&1)
if [[ "$out" == *"'backends[#0].endpoints' is missing"* ]]; then
    ok "a mismatch in the first of two objects with no identity is reported"
else
    bad "a mismatch in the first of two objects with no identity is hidden by the second"
fi
restore "$PARITY_SHIPPED"

log_blue "── schema validation ───────────────────────────────────────"
# The two PYTHON variables keep Python from reading the C locale as UTF-8, so its encoding is ASCII:
# there too the schemas are read as UTF-8 and every finding can be printed.
if out=$(LC_ALL=C PYTHONUTF8=0 PYTHONCOERCECLOCALE=0 ./scripts/vox schemas validate 2>&1); then
    ok "the published schemas pass validation in an ASCII locale"
else
    bad "the published schemas do not pass validation in an ASCII locale" \
        "$(printf '%s\n' "$out" | tail -1)"
fi

# `refuses WHAT MESSAGE` makes stdin the one schema of a folder: the validator has to fail on it with
# MESSAGE among its lines, and not with a traceback.
scratch SCHEMAS
refuses() {
    local out rc
    cat > "$SCHEMAS/planted.json"
    out=$(./scripts/vox schemas validate "$SCHEMAS" 2>&1); rc=$?
    if [ "$rc" -eq 1 ] && [[ "$out" == *"$2"* ]] && [[ "$out" != *Traceback* ]]; then
        ok "validation fails on $1"
    else
        bad "validation does not fail as it should on $1" "exit $rc: $(printf '%s\n' "$out" | tail -1)"
    fi
}
refuses "a probe that is an absolute URL to another host in upper case" "leaves the service's own host" \
    <<< '{"services": [{"id": "s", "endpoint": "https://api.example", "probe_url": "HTTPS://other.example/v1"}]}'
refuses "a probe that is an absolute URL to the service's own host" "probe_url must be a path" \
    <<< '{"services": [{"id": "s", "endpoint": "https://api.example", "probe_url": "HTTP://api.example/v1"}]}'
# The probe is an absolute URL and leaves the host; the endpoint has the one fault.
refuses "a probe and an endpoint whose host cannot be parsed" " 3 problem(s)" <<'EOF'
{"services": [{"id": "p", "endpoint": "https://api.example", "probe_url": "https://[bad/v1"},
              {"id": "e", "endpoint": "https://[bad/v1", "probe_url": "/v1"}]}
EOF
LC_ALL=C PYTHONUTF8=0 PYTHONCOERCECLOCALE=0 \
    refuses "a file that is not UTF-8, in an ASCII locale" "planted.json: not valid UTF-8" \
    < <(printf '{"services": [], "note": "caf\xe9"}\n')
refuses "a document that is a list" "planted.json: the top level is not an object" <<< '[{"services": []}]'
# The first section is sound and each of the other three has one fault.
refuses "a fault in each section behind the first" " 3 problem(s)" <<'EOF'
{"categories": [], "integrations": [{"id": "i"}], "backends": [{"id": "b", "default": true}], "services": [{"id": "s"}]}
EOF
refuses "each section that does not hold objects" " 5 problem(s)" <<'EOF'
{"engines": [], "categories": null, "integrations": {}, "backends": ["b"], "services": 1}
EOF

# The workflow reaches both checks through the dispatcher, so an edit of the dispatcher starts it too.
SCHEMA_WF=$(sed 's/^[[:space:]]*//' .github/workflows/validate-schemas.yml)
fault=""
printf '%s\n' "$SCHEMA_WF" | grep -q '^[^#]*python' && fault="it runs python directly; "
for line in '- run: ./scripts/vox schemas validate' '- run: ./scripts/vox schemas parity' '- "scripts/vox"'; do
    printf '%s\n' "$SCHEMA_WF" | grep -qxF -- "$line" || fault="${fault}it has no line $line; "
done
if [ -z "$fault" ]; then
    ok "validate-schemas.yml runs both schema checks through vox and starts on an edit of it"
else
    bad "validate-schemas.yml bypasses vox" "$fault"
fi

log_blue "── schema signing ──────────────────────────────────────────"
if [ -f remote-schemas/manifest.json ] && [ -f remote-schemas/manifest.json.sig ]; then
    if ./scripts/vox schemas verify >/dev/null 2>&1; then
        ok "manifest signature and every schema hash verify"
    else
        bad "schemas do not match the signed manifest — run: ./scripts/vox schemas sign"
    fi

    # A verifier that only ever passes proves nothing: the apps refuse a schema the manifest does
    # not cover, so this check has to notice an edited one.
    VICTIM="remote-schemas/commander/normalization.json"
    if [ ! -f "$VICTIM" ]; then
        bad "no $VICTIM — the edited-schema canary has no schema to edit"
    else
        backup "$VICTIM"
        printf ' ' >> "$VICTIM"
        if ./scripts/vox schemas verify >/dev/null 2>&1; then
            bad "verify PASSED with an edited schema (it proves nothing)"
        else
            ok "verify fails on an edited schema"
        fi
        restore "$VICTIM"
    fi
else
    bad "no signed manifest — the apps will refuse every schema change from this repo"
fi

# The cases below run in a repository of their own: a copy of remote-schemas/ and of the scripts, with
# a throwaway key in a key folder under the same scratch directory. None reads the real key folder or
# writes to this repository's manifest, signature or public key.
#
# `signing ARGS...` runs `vox schemas ARGS...` there, KEYS being its key folder, and leaves what it
# printed in out and its status in rc. STUB_OPENSSL_FAIL names an openssl command that fails, and
# STUB_MV_FAIL a file that mv fails to replace. With STUB_STAGE_TAKEN set, each directory mktemp makes
# holds a directory named manifest.json, so no file can be written there under that name. The umask that
# openssl makes a private key under goes to the file made-under.
# `signed_set` puts the signed schemas back as they were first signed. `sign_fails_on WHAT [SAYS]`
# wants a `sign` that fails, prints SAYS and never "Signed", and leaves the manifest and its signature
# byte-identical and nothing of its own beside them.
scratch SIGNING
SIGNING_SET="$SIGNING/repo/remote-schemas"
KEYS="$SIGNING/keys"
signing() {
    out=$(env -u SCHEMA_SIGNING_KEY -u SCHEMA_SIGNING_KEY_FILE VOX_KEY_DIR="$KEYS" \
        PATH="$SIGNING/bin:$PATH" REAL_OPENSSL="$(command -v openssl)" \
        bash "$SIGNING/repo/scripts/vox" schemas "$@" 2>&1); rc=$?
}
signed_set() { rm -rf "$SIGNING_SET" && cp -R "$SIGNING/signed" "$SIGNING_SET"; }
signing_seen() { printf 'exit %s, printed: %s' "$rc" "$(printf '%s' "$out" | tr '\n' ' ')"; }
sign_fails_on() {
    local fault="" file
    signing sign
    [ "$rc" -ne 0 ] || fault="it succeeds; "
    [[ "$out" != *Signed* ]] || fault="${fault}it says Signed; "
    [[ "$out" == *"${2:-}"* ]] || fault="${fault}it does not say $2; "
    for file in manifest.json manifest.json.sig; do
        cmp -s "$SIGNING/signed/$file" "$SIGNING_SET/$file" || fault="${fault}$file is changed; "
    done
    [ "$(find "$SIGNING_SET" | wc -l)" -eq "$(find "$SIGNING/signed" | wc -l)" ] \
        || fault="${fault}it leaves files behind; "
    if [ -z "$fault" ]; then
        ok "sign fails on $1 and leaves the signed set as it was"
    else
        bad "sign does not stop at $1" "$fault$(signing_seen)"
    fi
}

mkdir -p "$SIGNING/repo/scripts/lib" "$SIGNING/bin" "$SIGNING/unreadable" "$SIGNING/other"
cp scripts/vox scripts/sign_schemas.sh "$SIGNING/repo/scripts/"
cp scripts/lib/common.sh "$SIGNING/repo/scripts/lib/"
cp -R remote-schemas "$SIGNING_SET"
cat > "$SIGNING/bin/openssl" <<'EOF'
#!/bin/bash
[ "$1" != "${STUB_OPENSSL_FAIL:-}" ] || exit 1
[ "$1" != ecparam ] || umask > "$(dirname "$0")/../made-under"
exec "$REAL_OPENSSL" "$@"
EOF
cat > "$SIGNING/bin/mktemp" <<'EOF'
#!/bin/bash
made=$(command -p mktemp "$@") || exit 1
[ -z "${STUB_STAGE_TAKEN:-}" ] || [ ! -d "$made" ] || mkdir "$made/manifest.json"
echo "$made"
EOF
cat > "$SIGNING/bin/mv" <<'EOF'
#!/bin/bash
[ "${!#}" != "${STUB_MV_FAIL:-}" ] || exit 1
command -p mv "$@"
EOF
chmod +x "$SIGNING"/bin/*
rm -f "$SIGNING_SET/signing-key.pub"
signing keygen
hint=$out
[ "$rc" -ne 0 ] || signing sign
[ "$rc" -ne 0 ] || signing verify
if [ "$rc" -ne 0 ]; then
    bad "a new key does not make a signed set that verifies" "$(signing_seen)"
else
    ok "a new key signs the schemas, and the signed set verifies"
    cp -R "$SIGNING_SET" "$SIGNING/signed"

    chmod a-w "$SIGNING_SET" "$SIGNING_SET/manifest.json"
    if [ -w "$SIGNING_SET" ]; then
        skip "sign fails on a manifest that cannot be written" "file modes do not bind this user"
    else
        sign_fails_on "a manifest that cannot be written"
    fi
    chmod u+w "$SIGNING_SET"
    signed_set
    STUB_STAGE_TAKEN=yes sign_fails_on "a failed manifest write" "the manifest could not be made"
    signed_set
    STUB_MV_FAIL=remote-schemas/manifest.json sign_fails_on "a manifest that cannot be replaced"
    signed_set
    STUB_OPENSSL_FAIL=base64 sign_fails_on "a failed base64 step"
    signed_set
    printf 'no key\n' > "$SIGNING/unreadable/schema-signing.pem"
    chmod 000 "$SIGNING/unreadable/schema-signing.pem"
    KEYS="$SIGNING/unreadable" sign_fails_on "a key that cannot be read"
    signed_set
    ln -s nowhere "$SIGNING/signed/commander/dangling.json"
    signed_set
    sign_fails_on "a schema that cannot be hashed"
    rm -f "$SIGNING/signed/commander/dangling.json"
    signed_set
    openssl ecparam -name prime256v1 -genkey -noout -out "$SIGNING/other/schema-signing.pem" 2> /dev/null
    KEYS="$SIGNING/other" sign_fails_on "a key the public key does not belong to" signing-key.pub
    mv "$SIGNING/signed/signing-key.pub" "$SIGNING/signing-key.pub"
    signed_set
    sign_fails_on "a missing public key" signing-key.pub
    mv "$SIGNING/signing-key.pub" "$SIGNING/signed/signing-key.pub"

    signed_set
    rm "$SIGNING_SET/commander/normalization.json"
    signing verify
    if [ "$rc" -ne 0 ] && [[ "$out" == *"commander/normalization.json"* ]]; then
        ok "verify names a schema of the manifest whose file is gone"
    else
        bad "verify does not name a schema of the manifest whose file is gone" "$(signing_seen)"
    fi
    # The two names differ in one character, which is a dot in the name the manifest does not hold.
    signed_set
    echo '{}' > "$SIGNING_SET/commander/planted-1.json"
    signing sign
    mv "$SIGNING_SET/commander/planted-1.json" "$SIGNING_SET/commander/planted.1.json"
    signing verify
    if [ "$rc" -ne 0 ] && [[ "$out" == *"commander/planted.1.json is not in the manifest"* ]]; then
        ok "verify looks a schema up by its literal path"
    else
        bad "verify takes a dot in a schema's path for any character" "$(signing_seen)"
    fi

    signed_set
    signing keygen "$SIGNING/keys/second.pem"
    if [ "$rc" -ne 0 ] && [[ "$out" == *"compiled into them"*"--replace-public-key"* ]] \
            && [ ! -e "$SIGNING/keys/second.pem" ] \
            && cmp -s "$SIGNING/signed/signing-key.pub" "$SIGNING_SET/signing-key.pub"; then
        ok "keygen refuses to replace a public key, and names what that costs and the option that does"
    else
        bad "keygen does not refuse to replace a public key" "$(signing_seen)"
    fi
    signed_set
    STUB_OPENSSL_FAIL=ecparam signing keygen --replace-public-key "$SIGNING/keys/third.pem"
    if [ "$rc" -ne 0 ] && [[ "$out" != *"Public key:"* ]] \
            && cmp -s "$SIGNING/signed/signing-key.pub" "$SIGNING_SET/signing-key.pub"; then
        ok "keygen that makes no private key fails and leaves the public key as it was"
    else
        bad "keygen that makes no private key does not fail with the public key as it was" "$(signing_seen)"
    fi
    STUB_OPENSSL_FAIL=ec signing keygen --replace-public-key "$SIGNING/keys/left.pem"
    if [ "$rc" -ne 0 ] && [ -f "$SIGNING/keys/left.pem" ] && [[ "$out" == *"$SIGNING/keys/left.pem is left"* ]]; then
        ok "keygen that fails after the private key names the file it leaves"
    else
        bad "keygen that fails after the private key does not name the file it leaves" "$(signing_seen)"
    fi
    # Without a path keygen aims at the key that signed the set.
    signed_set
    cp "$SIGNING/keys/schema-signing.pem" "$SIGNING/first.pem"
    signing keygen --replace-public-key
    if [ "$rc" -ne 0 ] && cmp -s "$SIGNING/first.pem" "$SIGNING/keys/schema-signing.pem" \
            && cmp -s "$SIGNING/signed/signing-key.pub" "$SIGNING_SET/signing-key.pub"; then
        ok "keygen --replace-public-key never overwrites a private key"
    else
        bad "keygen --replace-public-key does not stop at a private key that exists" "$(signing_seen)"
    fi
    signed_set
    fault=""
    signing keygen --replace-public-key --planted
    [ "$rc" -ne 0 ] && [[ "$out" == *"Unknown option: --planted"* ]] || fault="an unknown option: $(signing_seen); "
    signing keygen --replace-public-key "$SIGNING/keys/a.pem" "$SIGNING/keys/b.pem"
    [ "$rc" -ne 0 ] && [ ! -e "$SIGNING/keys/a.pem" ] && [ ! -e "$SIGNING/keys/b.pem" ] \
        || fault="${fault}a second path: $(signing_seen)"
    if [ -z "$fault" ]; then
        ok "keygen refuses an unknown option and a second path"
    else
        bad "keygen does not refuse what it cannot use" "$fault"
    fi
    signed_set
    KEYS="$SIGNING/none" signing sign
    beside_public=$out
    rm "$SIGNING_SET/signing-key.pub"
    KEYS="$SIGNING/none" signing sign
    if [[ "$beside_public" == *signing-key.pub* ]] && [[ "$beside_public" != *"schemas keygen"* ]] \
            && [[ "$out" == *"schemas keygen"* ]]; then
        ok "the error for a missing key offers keygen only where there is no public key"
    else
        bad "the error for a missing key offers a new key beside a public key" "$beside_public"
    fi
    signed_set
    rm -f "$SIGNING/keys/second.pem"
    signing keygen --replace-public-key "$SIGNING/keys/second.pem"
    if [ "$rc" -eq 0 ] && ! cmp -s "$SIGNING/signed/signing-key.pub" "$SIGNING_SET/signing-key.pub" \
            && [ "$(openssl ec -in "$SIGNING/keys/second.pem" -pubout 2> /dev/null)" = "$(cat "$SIGNING_SET/signing-key.pub")" ]; then
        ok "keygen --replace-public-key puts the new key's public half in place"
    else
        bad "keygen --replace-public-key does not put the new key's public half in place" "$(signing_seen)"
    fi

    # `key_from FOLDER PATH` runs keygen from that folder, with that path for the new key.
    key_from() {
        cd "$1" || exit 1
        signing keygen --replace-public-key "$2"
        cd "$VOX_ROOT" || exit 1
    }
    # A relative path starts at the caller's folder, whose mode stays as it is.
    signed_set
    mkdir -m 755 "$SIGNING/caller" "$SIGNING/open"
    mask=$(umask)
    umask 022
    key_from "$SIGNING/caller" mine.pem
    umask "$mask"
    if [ "$rc" -eq 0 ] && [ -f "$SIGNING/caller/mine.pem" ] && [ ! -e "$SIGNING/repo/mine.pem" ] \
            && [ -n "$(find "$SIGNING/caller" -prune -perm 755)" ]; then
        ok "keygen starts a relative path at the caller's folder, whose mode stays as it is"
    else
        bad "keygen does not start a relative path at the caller's folder, or changes the folder's mode" \
            "$(signing_seen)"
    fi
    # The umask counts, since an openssl can make the file with every mode bit the umask leaves.
    if [ "$(cat "$SIGNING/made-under")" = 0077 ]; then
        ok "keygen makes the private key under a umask that closes it to others"
    else
        bad "keygen makes the private key open to others for a moment" "umask $(cat "$SIGNING/made-under")"
    fi
    fault=""
    key_from "$SIGNING/caller" new/mine.pem
    [ "$rc" -eq 0 ] && [ -n "$(find "$SIGNING/caller/new" -prune -perm 700)" ] || fault="a new folder: $(signing_seen); "
    KEYS="$SIGNING/open" signing keygen --replace-public-key
    [ "$rc" -eq 0 ] && [ -n "$(find "$SIGNING/open" -prune -perm 700)" ] || fault="${fault}the key folder: $(signing_seen)"
    if [ -z "$fault" ]; then
        ok "keygen closes the folder it makes for a key, and a key folder that was open"
    else
        bad "keygen leaves the folder of a private key open to others" "$fault"
    fi
    # The repository as the caller's folder, by its path, through a link to it, to a folder in it and to a
    # file in it, back out of a folder that is there and of one that is not, and in the other letter case
    # where the file system takes both. After a link `..` is the folder above the one it leads to.
    signed_set
    ln -s "$SIGNING/repo" "$SIGNING/link"
    ln -s "$SIGNING/repo/scripts" "$SIGNING/caller/sub"
    ln -s "$SIGNING/repo/in.pem" "$SIGNING/caller/dangling.pem"
    spelled=("repo/scripts in.pem" "repo/scripts ../new/in.pem" "caller $SIGNING/repo/in.pem"
        "caller $SIGNING/link/in.pem" "caller $SIGNING/caller/sub/in.pem" "caller $SIGNING/caller/sub/../in.pem"
        "caller/sub ../in.pem" "caller $SIGNING/caller/dangling.pem" "caller $SIGNING/caller/../repo/in.pem"
        "caller $SIGNING/none/../repo/in.pem")
    [ ! "$SIGNING/REPO" -ef "$SIGNING/repo" ] || spelled+=("caller $SIGNING/REPO/in.pem")
    fault=""
    for path in "${spelled[@]}"; do
        key_from "$SIGNING/${path%% *}" "${path#* }"
        [ "$rc" -ne 0 ] && [ -z "$(find "$SIGNING/repo" -name in.pem)" ] || fault="$fault${path#* } from ${path%% *}; "
        rm -rf "$SIGNING/repo/new" "$SIGNING/none"
        find "$SIGNING/repo" -name in.pem -exec rm -f {} +
    done
    if [ -z "$fault" ] && cmp -s "$SIGNING/signed/signing-key.pub" "$SIGNING_SET/signing-key.pub"; then
        ok "keygen refuses a path in the repository, however it is spelled (${#spelled[@]} ways)"
    else
        bad "keygen makes a private key in the repository" "$fault"
    fi
    ln -s "$SIGNING/other" "$SIGNING/repo/out"
    key_from "$SIGNING/caller" "$SIGNING/repo/out/../beside.pem"
    if [ "$rc" -eq 0 ] && [ -f "$SIGNING/beside.pem" ]; then
        ok "keygen takes a path that a link in the repository leads out of it"
    else
        bad "keygen refuses a path that a link in the repository leads out of it" "$(signing_seen)"
    fi
    # Each command that needs the key folder stops where nothing gives one, and at a relative one, though
    # the repository holds a key under it. Verifying needs none.
    #
    # `keyless VARIABLE COMMAND...` runs the command with VARIABLE as the one that gives the folder.
    keyless() {
        local given=$1
        shift
        out=$(cd "$SIGNING/caller" && env -u HOME -u USERPROFILE -u XDG_CONFIG_HOME -u VOX_KEY_DIR \
            -u SCHEMA_SIGNING_KEY -u SCHEMA_SIGNING_KEY_FILE -u RELEASE_KEYSTORE_PATH \
            -u RELEASE_KEYSTORE_PASSWORD ${given:+"$given"} \
            bash "$SIGNING/repo/scripts/vox" "$@" 2>&1); rc=$?
    }
    signed_set
    cp -R "$SIGNING/keys" "$SIGNING/repo/keys"
    fault=""
    for given in "" VOX_KEY_DIR=keys; do
        for command in "schemas sign" "schemas keygen --replace-public-key" "release package"; do
            # shellcheck disable=SC2086 # the words of a command
            keyless "$given" $command
            [ "$rc" -ne 0 ] && [[ "$out" == *VOX_KEY_DIR*XDG_CONFIG_HOME*HOME*USERPROFILE* ]] \
                || fault="$fault$command with ${given:-no folder}: exit $rc, printed: ${out%%$'\n'*}; "
        done
    done
    keyless "" schemas verify
    [ "$rc" -eq 0 ] || fault="${fault}schemas verify: exit $rc, printed: ${out%%$'\n'*}"
    if [ -z "$fault" ]; then
        ok "a command that needs the key folder stops without one and at a relative one, and names the variables"
    else
        bad "a command goes on without a key folder it can use, or does not say what gives one" "$fault"
    fi
fi

# One sentence states the key policy, in the script's header, in the error for a missing key, in
# keygen's closing hint and beside the key the apps compile in. No other tracked text names the
# variable that can hold the key, .gitignore apart, which is not searched.
KEY_POLICY="Signing is local: the key is not a CI secret, and CI only verifies."
KEYS="$SIGNING/none" signing sign
fault=""
grep '^#' scripts/sign_schemas.sh | grep -qF "$KEY_POLICY" || fault="the header does not state it; "
[[ "$out" == *"$KEY_POLICY"* ]] || fault="${fault}the error for a missing key does not; "
[[ "$hint" == *"$KEY_POLICY"* ]] || fault="${fault}keygen's hint does not; "
grep -qF "$KEY_POLICY" core/services/src/main/java/com/voxapps/services/SchemaSignature.kt \
    || fault="${fault}SchemaSignature.kt does not; "
others=$(git grep -nE '(^|[^A-Z_{$])SCHEMA_SIGNING_KEY([^A-Z_]|$)' -- . ':!.gitignore' ':!scripts/tests/run.sh' | cut -d: -f1,2)
[ -z "$others" ] || fault="${fault}the variable is named at $(printf '%s' "$others" | tr '\n' ' ')"
if [ -z "$fault" ]; then
    ok "every text on the schema key states that signing is local"
else
    bad "the texts on the schema key do not state one policy" "$fault"
fi
if grep -qF '/tmp/' scripts/sign_schemas.sh; then
    bad "sign_schemas.sh names a fixed temporary path" "$(grep -nF '/tmp/' scripts/sign_schemas.sh | head -1)"
else
    ok "sign_schemas.sh names no fixed temporary path"
fi

log_blue "── the dispatcher runs scripts with the shell they need ────"
# Every shell script in scripts/ sources scripts/lib/common.sh through ${BASH_SOURCE[0]} and uses
# `source`, both of which dash lacks. macOS's /bin/sh is bash in POSIX mode and runs them anyway, so
# invoking one with `sh` works on a laptop and fails only on an Ubuntu runner — and only in the jobs
# that reach it, so a green CI run does not rule it out.
SH_INVOCATIONS=$(grep -nE '^\s*[a-z-]+\)\s*exec sh ' "$VOX_ROOT/scripts/vox" || true)
if [ -z "$SH_INVOCATIONS" ]; then
    ok "every dispatched script is run with bash"
else
    bad "the dispatcher runs a script with sh; on Ubuntu that is dash" "$(printf '%s' "$SH_INVOCATIONS" | tr '\n' ' ')"
fi

log_blue "── patches survive upstream drift ──────────────────────────"
# The precondition for a three-way apply: git finds the merge base of a file by the patch's index
# line. `vox patches verify` takes a stored patch that has none, as plain `diff -u` writes it, but
# `vox patches apply` stops at one in a sync and applies none of the patches.
NO_INDEX=""
for patch in core/wakeword/patches/*.patch vendor/ppocr-sdk/patches/*.patch; do
    [ -f "$patch" ] || continue
    diffs=$(grep -c '^diff --git' "$patch" || true)
    idx=$(grep -c '^index ' "$patch" || true)
    [ "$diffs" -eq "$idx" ] && [ "$idx" -gt 0 ] || NO_INDEX="$NO_INDEX $(basename "$patch")"
done
if [ -z "$NO_INDEX" ]; then
    ok "every stored patch carries the index lines a three-way apply needs"
else
    bad "patches without index lines — three-way silently degrades to all-or-nothing:$NO_INDEX"
fi

# And that it does what it is for: an upstream release touching a line *near* an adaptation must
# merge with the adaptation kept, where a plain `git apply` refuses the patch.
# shellcheck source=scripts/lib/patches.sh
source "$VOX_ROOT/scripts/lib/patches.sh"
DRIFT=$(mktemp -d)
(
    cd "$DRIFT" || exit 1
    git init -q . && git config user.email t@t && git config user.name t
    printf 'alpha\nbeta\ngamma\ndelta\nepsilon\n' > pristine.txt
    printf 'alpha\nbeta\nOUR ADAPTATION\ndelta\nepsilon\n' > f.txt
    git add f.txt && git commit -qm vendored
    vox_patch_diff pristine.txt f.txt f.txt > p.patch
    # upstream moves a different line and we re-vendor: working tree and index become pristine+drift
    printf 'alpha\nbeta\ngamma\ndelta\nepsilon CHANGED UPSTREAM\n' > f.txt
    git add f.txt
    git apply --check p.patch 2>/dev/null && echo "PLAIN_APPLIED" || echo "PLAIN_REFUSED"
    git hash-object -w pristine.txt
    vox_patch_apply_3way p.patch
    grep -q 'OUR ADAPTATION' f.txt && grep -q 'CHANGED UPSTREAM' f.txt && echo "BOTH_KEPT"
) > "$DRIFT/out.txt" 2>&1
if grep -q PLAIN_REFUSED "$DRIFT/out.txt" && grep -q '^clean$' "$DRIFT/out.txt" && grep -q BOTH_KEPT "$DRIFT/out.txt"; then
    ok "an upstream change near an adaptation merges (plain apply refuses it)"
else
    bad "three-way apply did not preserve the adaptation across upstream drift" \
        "$(tr '\n' ' ' < "$DRIFT/out.txt")"
fi
rm -rf "$DRIFT"

# What the apply answers for each way upstream can meet a patch, and what it leaves. `revendored NAME`
# makes a repository, goes into it and leaves it as a re-vendor that stages nothing does: the fork is
# committed with a change of ours in each of its files `one`, `two` and `three`, and upstream's copies have
# taken their place in the working tree. A file holds the letters a to h, a line each, `three` holds
# them twice, and our change, which a patch named after the file records, makes the first e OURS.
# pristine/ has the files that the patches were cut against. `apply_patch NAME [PRISTINE-FILE]` puts that
# file, the merge base, into the object database, applies NAME.patch and prints the answer, the exit
# status and the files that are then listed for it. `apply_verdict HOLDS FAILS WANT` holds what a case
# printed, $out, against WANT.
scratch REVENDORED
revendored() {
    local name
    exec 2>&1
    export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
    git init -q "$REVENDORED/$1" && cd "$REVENDORED/$1" && mkdir pristine || exit 1
    printf '%s\n' a b c d e f g h | tee pristine/one > pristine/two
    cat pristine/one pristine/two > pristine/three
    for name in one two three; do
        sed '5s/e/OURS/' "pristine/$name" > "$name"
        vox_patch_diff "pristine/$name" "$name" "$name" > "$name.patch"
    done
    git add one two three && git -c user.email=t@t -c user.name=t commit -qm fork || exit 1
    cp pristine/* .
}
apply_patch() {
    local answer rc
    [ $# -eq 1 ] || git hash-object -w "$2" > /dev/null
    answer=$(vox_patch_apply_3way "$1.patch" 2> /dev/null); rc=$?
    { echo "$1: $answer $rc"; vox_patch_conflicts "$1.patch"; } | paste -s -d ' ' -
}
apply_verdict() {
    if [ "$out" = "$3" ]; then ok "$1"; else bad "$2" "$(printf '%s' "$out" | tr '\n' ';')"; fi
}

out=$(
    revendored drift
    sed 's/g/UPSTREAM/' pristine/one > one
    apply_patch one pristine/one
    paste -s -d ' ' one
    git status --porcelain one two
)
apply_verdict "a patch merges into a file as the re-vendor left it, and stages no other file" \
    "a patch does not merge into a file as the re-vendor left it, or stages another file" \
    'one: clean 0
a b c d OURS f UPSTREAM h
M  one
 M two'

# Upstream has changed the line of ours in `one` and `three`, and one near it in `two`. After the
# collision a plain apply would still find a place: that of three.patch at the second e, and that of
# again.patch, which is for another line of `one`, beside the conflict markers. git is not asked about
# the last one, so the library says why it fails.
for state in unstaged staged; do
    out=$(
        revendored "$state"
        sed '5s/e/THEIRS/' pristine/one > one
        sed 's/g/UPSTREAM/' pristine/two > two
        sed '5s/e/THEIRS/' pristine/three > three
        sed 's/a/OURS/' one > again
        vox_patch_diff one again one > again.patch
        [ "$state" = unstaged ] || git add one two three
        apply_patch one pristine/one
        apply_patch two pristine/two
        apply_patch three pristine/three
        apply_patch again
        vox_patch_apply_3way again.patch > /dev/null
        paste -s -d ' ' one two three
    )
    apply_verdict "a collision answers conflict, and each patch lists its own files alone (a re-vendor left $state)" \
        "a collision, or a patch that comes after it, gets the wrong answer (a re-vendor left $state)" \
        'one: conflict 1 one
two: clean 0
three: conflict 1 three
again: failed 1 one
error: one: unmerged, so none of the patch is applied
a b c d <<<<<<< ours THEIRS ======= OURS >>>>>>> theirs f g h
a b c d OURS f UPSTREAM h
a b c d <<<<<<< ours THEIRS ======= OURS >>>>>>> theirs f g h a b c d e f g h'
done

# A patch for three files, two of which collide. A name can hold a space, and git quotes one that is
# not ASCII.
out=$(
    revendored several
    sed 's/e/OURS/' pristine/one > ours
    for name in one 'x y' é; do
        vox_patch_diff pristine/one ours "$name"
    done > several.patch
    sed 's/e/THEIRS/' pristine/one | tee one > é
    sed 's/g/UPSTREAM/' pristine/one > 'x y'
    apply_patch several pristine/one
    paste -s -d ' ' one 'x y' é
)
apply_verdict "a patch for several files covers each of them, whatever its name" \
    "a patch for several files leaves one of them out" \
    'several: conflict 1 one é
a b c d <<<<<<< ours THEIRS ======= OURS >>>>>>> theirs f g h
a b c d OURS f UPSTREAM h
a b c d <<<<<<< ours THEIRS ======= OURS >>>>>>> theirs f g h'

# Without the pristine file, or without index lines, there is no merge base and git applies the patch
# directly: it lands where upstream has left the lines around our change alone.
out=$(
    revendored no-base
    sed 's/e/THEIRS/' pristine/one > one
    sed 's/a/UPSTREAM/' pristine/two > two
    sed '/^index /d' two.patch > unindexed.patch
    apply_patch one
    apply_patch unindexed pristine/two
    paste -s -d ' ' one two
)
apply_verdict "a patch with no merge base is applied directly, or answers failed" \
    "a patch with no merge base is not applied directly, or does not answer failed" \
    'one: failed 1
unindexed: clean 0
a b c d THEIRS f g h
UPSTREAM b c d OURS f g h'

# After a re-vendor a file can be in the index alone, or in the working tree alone. One that upstream has
# dropped stays away, one that our patch adds is there again, and one that our patch leaves out goes.
out=$(
    revendored dropped
    echo OURS > added
    vox_patch_diff /dev/null added added > added.patch
    git add added
    rm one added
    echo THEIRS > extra
    vox_patch_diff extra /dev/null extra > extra.patch
    apply_patch one pristine/one
    apply_patch added
    apply_patch extra
    git status --porcelain one added extra
)
apply_verdict "a file that upstream dropped stays away, one that a patch adds comes back, one it leaves out goes" \
    "a file that upstream dropped, or that a patch adds or leaves out, is not as the patch wants it" \
    'one: failed 1
added: clean 0
extra: clean 0
A  added
D  one'

# Which files a patch covers is read out of the patch, in one place for every script and workflow.
out=$(grep -rnE 'apply --num[s]tat' scripts .github)
if [[ "$out" == scripts/lib/patches.sh:* && "$out" != *$'\n'* ]]; then
    ok "one helper reads the files of a patch"
else
    bad "the files of a patch are read in more places than the helper in scripts/lib/patches.sh" \
        "$(printf '%s' "$out" | cut -d: -f1,2 | tr '\n' ' ')"
fi

# One loop regenerates the patches of a fork. The script of each fork calls it, and is nothing beside.
out=$(grep -nE '^([^#]*[ (;])?(for|while|git|cp|mktemp|vox_patch_[a-z_]*) ' scripts/regen_*_patch.sh
    grep -LE '^vox_fork_regen [a-z-]+ "\$@"$' scripts/regen_*_patch.sh)
if [ -z "$out" ]; then
    ok "each regen script only calls the regen loop of the library"
else
    bad "a regen script has a loop of its own, or does not call that of the library" \
        "$(cut -d : -f 1,2 <<< "$out" | tr '\n' ' ')"
fi

log_blue "── the published schemas repository ────────────────────────"
# schemas-repo/ is the template; razvan-eduard/VoxApps-schemas is what people fork. The mirror there
# syncs remote-schemas and validate_schemas.py — never its own workflow — so a change made here to
# .github/workflows/ never reaches it, and the two drift with nothing but this case to say so. A live
# copy that has drifted can name this repository by a name it has given up, which resolves only
# through GitHub's rename redirect: claim that name and the fork-ready repository starts mirroring
# somebody else's schemas.
#
# Network-tolerant like the checks above: no gh, no auth, no network — no verdict, not a failure.
MIRROR_TEMPLATE="schemas-repo/.github/workflows/mirror.yml"
if [ ! -f "$MIRROR_TEMPLATE" ]; then
    bad "no $MIRROR_TEMPLATE — the fork-ready repository has no mirror to compare against"
elif ! command -v gh >/dev/null 2>&1 || ! gh auth status >/dev/null 2>&1; then
    skip "live mirror workflow" "no authenticated gh"
else
    # To a file, not a variable: command substitution strips trailing newlines, which shows up as a
    # drift the file does not have.
    LIVE_COPY="$(mktemp)"
    gh api repos/razvan-eduard/VoxApps-schemas/contents/.github/workflows/mirror.yml \
        -q '.content' 2>/dev/null | base64 -d > "$LIVE_COPY" 2>/dev/null
    if [ ! -s "$LIVE_COPY" ]; then
        skip "live mirror workflow" "unreachable"
    elif diff -q "$LIVE_COPY" "$MIRROR_TEMPLATE" >/dev/null 2>&1; then
        ok "live mirror workflow matches this template"
    else
        bad "razvan-eduard/VoxApps-schemas' mirror.yml has drifted from $MIRROR_TEMPLATE" \
            "$(diff "$LIVE_COPY" "$MIRROR_TEMPLATE" | head -6 | tr '\n' ' ')"
    fi
    rm -f "$LIVE_COPY"
fi

log_blue "── the releases share one workflow ─────────────────────────"
# The file of a release holds its triggers and one job, a call of reusable-release.yml, where the steps
# stand. What the release of an app does follows from the two, so the cases on a release read it in
# $RELEASES, which holds each release-<app>.yml as `release_of FILE` prints it: the name of FILE, then
# the jobs of the reusable workflow, with what FILE passes, or else the default, in place of each
# `${{ inputs.NAME }}`. Nothing is printed for a FILE that does not call the reusable workflow: it has
# no steps. A copy of the reusable workflow as FILE is read as the release of Notes gets it.
#
# A step stays when each part of its `if:`, split at &&, is an input that is true, an input that is not
# empty where it is compared with '', or a question the run answers: $IF_PUBLISHED, or a value of github or
# steps compared with a text. A step with any other condition is left out. What release_of cannot read is
# printed behind `unread in the steps:` or `unread in the call:`: such a condition, one that stands
# elsewhere than on the `if:` line of a step, and an input that is not passed as `NAME: VALUE`.
#
# `uncommented FILE` prints a workflow without its comments, so a line that is commented out counts
# neither for a check nor against it.
RELEASE_WF=.github/workflows/reusable-release.yml
IF_PUBLISHED="(github.event_name != 'workflow_dispatch' || inputs.publish)"
uncommented() { sed -E 's/(^|[[:space:]])#.*$//' "$1"; }
release_of() {
    local caller=$1 called=$RELEASE_WF
    case "$1" in *reusable-release.yml) caller=.github/workflows/release-notes.yml called=$1 ;; esac
    { uncommented "$caller"; echo ---; uncommented "$called"; } | awk -v published="$IF_PUBLISHED" '
        function value(name,    text) {
            text = (name in given) ? given[name] : preset[name]
            return text ~ /^(\047\047|"")$/ ? "" : text
        }
        function filled(text,    out) {
            while (match(text, /[$][{][{] inputs[.][a-z-]+ [}][}]/)) {
                out = out substr(text, 1, RSTART - 1) value(substr(text, RSTART + 11, RLENGTH - 14))
                text = substr(text, RSTART + RLENGTH)
            }
            return out text
        }
        function unread(text) {
            sub(/^ +/, "", text)
            faults = faults "unread in the " (reusable ? "steps" : "call") ": " text "\n"
            off = 1
        }
        function end_step() { if (!off) printf "%s", step; step = off = "" }
        { sub(/ +$/, "") }
        /^---$/ { if (!called) exit; print title; reusable = 1; next }
        /^      - / { end_step() }
        /(^|[-{, "\047])if["\047]? *:/ && !(reusable && /^        if: /) { unread($0) }
        !reusable {
            if (/^name: /) title = $0
            if ($0 == "    uses: ./.github/workflows/reusable-release.yml") called = 1
            if (/^    [^ ]/) block = $1
            if (block == "with:" && /^      [^ ]/) {
                if (match($0, /^      [a-z-]+: /)) given[substr($0, 7, RLENGTH - 8)] = substr($0, RLENGTH + 1)
                else unread($0)
            }
            next
        }
        /^jobs:/ { jobs = 1 }
        !jobs {
            if (/^      [^ ]/) name = substr($1, 1, length($1) - 1)
            if ($1 == "default:") preset[name] = $2
            next
        }
        /^        if: / {
            for (i = split(substr($0, 13), part, " && "); i > 0; i--) {
                if (part[i] == published || part[i] ~ /^(github|steps)[.][a-z_.]+ [!=]= \047[^\047]*\047$/) continue
                if (part[i] ~ /^inputs[.][a-z-]+$/) want = "^true$"
                else if (part[i] ~ /^inputs[.][a-z-]+ != \047\047$/) want = "."
                else { unread($0); break }
                sub(/ .*/, "", part[i])
                if (value(substr(part[i], 8)) !~ want) off = 1
            }
        }
        { step = step filled($0) "\n" }
        END { end_step(); if (called) printf "%s", faults }'
}
scratch RELEASES
for wf in .github/workflows/release-*.yml; do
    release_of "$wf" > "$RELEASES/$(basename "$wf")"
done
without=$(find "$RELEASES" -type f -empty -exec basename {} \; | sort | tr '\n' ' ')
if [ -z "$without" ]; then
    ok "every release workflow calls the reusable one and has its steps"
else
    bad "a release workflow does not call the reusable one, so it has no steps" "$without"
fi

log_blue "── the published Whisper runtime ───────────────────────────"
#
# AGP excludes the Whisper libraries from every release build and the app downloads them from a
# release published by hand, so the pin can move without the runtime moving with it. The gate that
# notices is only useful while the release job still runs it.
if grep -q "check whisper-published" "$RELEASES/release-commander.yml"; then
    ok "the release gates on the published Whisper runtime matching the pin"
else
    bad "release-commander.yml no longer checks the published Whisper runtime"
fi

# --report is what a workflow would consume; it must answer, not exit silently. With no answer from
# GitHub that is published=unknown.
out=$(./scripts/vox check whisper-published --report 2>/dev/null)
if printf '%s\n' "$out" | grep -qE '^published=(true|false|unknown)$'; then
    ok "whisper-published states published"
else
    bad "whisper-published --report gave no verdict" "$(printf '%s' "$out" | head -2)"
fi

# The gate and the app each derive a tag from the whisper build pin. If they derived it differently
# the gate would pass on one release while the app asked for another and got a 404. Here the tag the
# gate reports is checked against the pin; the app's own tag and the publish script's are not.
pin=$(./scripts/whisper_build_pin.sh 2>/dev/null | cut -c1-12)
reported=$(printf '%s\n' "$out" | grep '^tag=' | cut -d= -f2)
if [ -n "$pin" ] && [ "$reported" = "whisper-libs-$pin" ]; then
    ok "the published runtime is addressed by the build it came from"
else
    bad "whisper-libs tag does not follow the pin" "pin=$pin reported=$reported"
fi

# A gate that has only ever passed is indistinguishable from one that cannot fail, so both
# directions are exercised: the real pin must pass, and a pin nothing was published for must fail.
# --report keeps exit 0 by contract, which is why the gating form is what is tested here.
if ! command -v gh >/dev/null 2>&1 || ! gh auth status >/dev/null 2>&1; then
    skip "whisper-published gate both ways" "no authenticated gh"
else
    if ./scripts/vox check whisper-published >/dev/null 2>&1; then
        ok "the gate passes on the real pin"
    else
        bad "the gate fails on the real pin — is the runtime published?"
    fi
    FAKE_PIN="0000000000000000000000000000000000000000"
    if VOX_WHISPER_PIN=$FAKE_PIN ./scripts/vox check whisper-published >/dev/null 2>&1; then
        bad "the gate PASSED for a pin with no release (it proves nothing)"
    else
        ok "the gate fails for a pin with no release"
    fi
    rep=$(VOX_WHISPER_PIN=$FAKE_PIN ./scripts/vox check whisper-published --report 2>/dev/null)
    if printf '%s\n' "$rep" | grep -qx 'published=false'; then
        ok "and its report says published=false for that pin"
    else
        bad "the report did not say published=false for a pin with no release" \
            "$(printf '%s' "$rep" | head -3 | tr '\n' ' ')"
    fi
fi

log_blue "── the published llama runtime ─────────────────────────────"
#
# Same shape as the Whisper gate above, in `minimal` alone: that mode excludes libllama.so from the
# release build and the app downloads it from a release named for the build pin and published by
# hand, so the pin can move without the runtime moving with it.
if grep -q "check llama-published" "$RELEASES/release-commander.yml"; then
    ok "the release gates on the published llama runtime matching the pin"
else
    bad "release-commander.yml no longer checks the published llama runtime"
fi

out=$(./scripts/vox check llama-published --report 2>/dev/null)
if printf '%s\n' "$out" | grep -qE '^published=(true|false|unknown)$'; then
    ok "llama-published states published"
else
    bad "llama-published --report gave no verdict" "$(printf '%s' "$out" | head -2)"
fi

pin=$(./scripts/llama_build_pin.sh 2>/dev/null | cut -c1-12)
reported=$(printf '%s\n' "$out" | grep '^tag=' | cut -d= -f2)
if [ -n "$pin" ] && [ "$reported" = "llama-libs-$pin" ]; then
    ok "the published llama runtime is addressed by the build it was compiled from"
else
    bad "llama-libs tag does not follow the build pin" "pin=$pin reported=$reported"
fi

if ! command -v gh >/dev/null 2>&1 || ! gh auth status >/dev/null 2>&1; then
    skip "llama-published gate both ways" "no authenticated gh"
else
    if ./scripts/vox check llama-published >/dev/null 2>&1; then
        ok "the llama gate passes on the real pin"
    else
        bad "the llama gate fails on the real pin — is the runtime published?"
    fi
    FAKE_PIN="0000000000000000000000000000000000000000"
    if VOX_LLAMA_PIN=$FAKE_PIN ./scripts/vox check llama-published >/dev/null 2>&1; then
        bad "the llama gate PASSED for a pin with no release (it proves nothing)"
    else
        ok "the llama gate fails for a pin with no release"
    fi
    rep=$(VOX_LLAMA_PIN=$FAKE_PIN ./scripts/vox check llama-published --report 2>/dev/null)
    if printf '%s\n' "$rep" | grep -qx 'published=false'; then
        ok "and its report says published=false for that pin"
    else
        bad "the llama report did not say published=false for a pin with no release" \
            "$(printf '%s' "$rep" | head -3 | tr '\n' ' ')"
    fi
fi

log_blue "── the native library pairing ──────────────────────────────"
# A stand-in APK holds one library that needs six which Android provides, and libabsent.so, which
# nothing does until a staged directory holds it. The libraries are ELF files with a .dynamic
# section and no symbol, so the verdict is the same with an NDK as without; HOME and the two NDK
# variables point at none, which is the versions-only mode unless the machine has a runner's NDK.
scratch PAIRING
python3 - "$PAIRING" <<'PYEOF'
import os, struct, sys, zipfile

def elf(*needed):
    names, dynamic = b"\0", b""
    for lib in needed:
        dynamic += struct.pack("<QQ", 1, len(names))                      # DT_NEEDED
        names += lib.encode() + b"\0"
    dynamic += struct.pack("<QQ", 0, 0)                                   # DT_NULL
    def section(kind, offset, size, link=0):
        return struct.pack("<IIQQQQIIQQ", 0, kind, 0, 0, offset, size, link, 0, 1, 0)
    end = 64 + len(names) + len(dynamic)
    header = b"\x7fELF\2\1\1" + bytes(9) + struct.pack(
        "<HHIQQQIHHHHHH", 3, 183, 1, 0, 0, end, 0, 64, 0, 0, 64, 3, 1)
    return (header + names + dynamic + section(0, 0, 0) + section(3, 64, len(names))
            + section(6, 64 + len(names), len(dynamic), 1))

root = sys.argv[1]
with zipfile.ZipFile(os.path.join(root, "app.apk"), "w") as apk:
    apk.writestr("lib/arm64-v8a/libbridge.so", elf(
        "libc.so", "libGLESv1_CM.so", "libOpenMAXAL.so", "libamidi.so", "libbinder_ndk.so", "libsync.so",
        "libabsent.so"))
for staged, lib in (("other", "libother.so"), ("runtime", "libabsent.so")):
    os.mkdir(os.path.join(root, staged))
    with open(os.path.join(root, staged, lib), "wb") as out:
        out.write(elf("libc.so"))

app = os.path.join(root, "release", "vox-commander")
for folder, libs in (("build/dlc-libs", ("libonnxruntime.so", "libsherpa-onnx-jni.so", "libvosk.so")),
                     ("src/main/jniLibs/arm64-v8a", ("libllama.so",))):
    os.makedirs(os.path.join(app, folder))
    for lib in libs:
        with open(os.path.join(app, folder, lib), "wb") as out:
            out.write(elf("libabsent.so"))
zipfile.ZipFile(os.path.join(root, "release", "VoxCommander-v0.apk"), "w").close()

os.mkdir(os.path.join(root, "opencv"))
for lib, needed in (("core", ("libc.so",)), ("imgproc", ("libopencv_core.so",)),
                    ("java5", ("libopencv_core.so", "libopencv_imgproc.so")), ("odd", ("libabsent.so",))):
    with open(os.path.join(root, "opencv", f"libopencv_{lib}.so"), "wb") as out:
        out.write(elf(*needed))
PYEOF
pairing() {
    env -u ANDROID_NDK_HOME -u ANDROID_NDK_ROOT HOME="$PAIRING" \
        ./scripts/vox check pairing "$PAIRING/app.apk" "$@" 2>&1
}
for staged in "" other; do
    how="with no staged library"
    [ -z "$staged" ] || how="with --with-libs on a directory that lacks it"
    out=$(pairing ${staged:+--with-libs "$PAIRING/$staged"}); rc=$?
    if [ "$rc" -eq 1 ] && [[ "$out" == *"libbridge.so needs libabsent.so"* ]] && [[ "$out" != *✓* ]]; then
        ok "pairing fails on a needed library that nothing provides, $how"
    else
        bad "pairing PASSED an APK with a needed library that nothing provides, $how" \
            "exit $rc: $(printf '%s' "$out" | tail -2 | tr '\n' ' ')"
    fi
done
out=$(pairing --with-libs "$PAIRING/runtime"); rc=$?
if [ "$rc" -eq 0 ] && [[ "$out" == *✓* ]]; then
    ok "pairing passes once the staged directory holds the needed library"
else
    bad "pairing fails with every needed library there" \
        "exit $rc: $(printf '%s' "$out" | tail -2 | tr '\n' ' ')"
fi

mkdir "$PAIRING/empty"
out=$(pairing "$PAIRING/empty"); rc=$?
if [ "$rc" -eq 2 ] && [[ "$out" == *"no library in $PAIRING/empty"* ]] && [[ "$out" != *✓* ]]; then
    ok "pairing refuses a folder that holds no library"
else
    bad "pairing passes over a folder that holds no library" "exit $rc: $(printf '%s' "$out" | tail -2 | tr '\n' ' ')"
fi

# What Commander's release gives the check: the step of the workflow runs in a tree that holds, where
# the build puts it, a stand-in for each library that only a `minimal` APK leaves out. Each of them
# needs libabsent.so, so the check names every library it was given; the stand-in APK holds none.
# `release_step APP NAME MODE` prints the script of that step in the release of APP, in that DLC mode and
# at the version v0. `release_pairing MODE` puts the step's output in $out, its exit code in $rc and those
# names in $given.
release_step() {
    awk -v want="- name: $2" '/^ *- name: / { sub(/^ +/, ""); on = $0 == want; body = 0 }
        on && body
        /^ *run: \|$/ { body = 1 }' "$RELEASES/release-$1.yml" \
        | sed -e "s/\${{ steps\.dlc\.outputs\.mode }}/$3/" -e "s/\${{ steps\.version\.outputs\.tag }}/v0/"
}
cp -R scripts "$PAIRING/release/"
release_pairing() {
    local step
    step=$(release_step commander "Native libraries satisfy each other" "$1")
    out=$(cd "$PAIRING/release" \
        && env -u ANDROID_NDK_HOME -u ANDROID_NDK_ROOT HOME="$PAIRING" bash -c "$step" 2>&1); rc=$?
    given=$(printf '%s\n' "$out" | awk '$3 == "needs" { print $2 }' | sort | tr '\n' ' ')
}
release_pairing minimal
if [ "$given" = "libllama.so libonnxruntime.so libsherpa-onnx-jni.so libvosk.so " ]; then
    ok "in minimal mode, commander's release checks each library that only a minimal APK leaves out"
else
    bad "in minimal mode, commander's release does not check each library that only a minimal APK leaves out" \
        "checked: ${given:-none}: $(printf '%s' "$out" | tail -1)"
fi
release_pairing full
if [ "$rc" -eq 0 ] && [ -z "$given" ] && [[ "$out" == *✓* ]]; then
    ok "in full mode, commander's release checks the APK alone"
else
    bad "in full mode, commander's release does not check the APK alone" \
        "exit $rc, also checked: ${given:-none}: $(printf '%s' "$out" | tail -1)"
fi
rm "$PAIRING/release/vox-commander/src/main/jniLibs/arm64-v8a/libllama.so"
release_pairing minimal
if [ "$rc" -ne 0 ] && [ -z "$given" ] && [[ "$out" == *"::error::"*libllama.so* ]]; then
    ok "in minimal mode, commander's release stops when libllama.so is not there to check"
else
    bad "in minimal mode, commander's release goes on to the check without libllama.so" \
        "exit $rc, checked: ${given:-none}: $(printf '%s' "$out" | tail -1)"
fi

# An APK that leaves libraries out has to hold what its app checks the downloads against: the digests of
# the splash download, and in Commander the digest and the build pin of libllama.so. The step that looks
# for them gets an APK with all of them, and one that lacks each in turn, which it has to name.
#
# `digest_faults APP NAME ASSET...` prints what of that does not hold for the release of APP, whose APK is
# named NAME.
mkdir "$PAIRING/digests"
digest_faults() {
    local app=$1 apk="$PAIRING/digests/$2-v0.apk" step lacking asset has out rc
    shift 2
    step=$(release_step "$app" "Verification assets are inside the APK" minimal)
    for lacking in "" "$@"; do
        has=()
        for asset in "$@"; do [ "$asset" = "$lacking" ] || has+=("assets/$asset"); done
        python3 -c '
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as apk:
    for asset in ["AndroidManifest.xml"] + sys.argv[2:]:
        apk.writestr(asset, "")' "$apk" ${has[@]+"${has[@]}"}
        out=$(cd "$PAIRING/digests" && bash -c "$step" 2>&1); rc=$?
        if [ -z "$lacking" ]; then
            [ "$rc" -eq 0 ] || echo "$app, an APK with all of them: exit $rc, $out"
        else
            [ "$rc" -ne 0 ] && [[ "$out" == *"::error::assets/$lacking missing"* ]] \
                || echo "$app, an APK without $lacking: exit $rc, $out"
        fi
    done
}
faults=$(digest_faults commander VoxCommander dlc-libs.sha256 llama-libs.sha256 llama-libs.commit
    digest_faults vision VoxVision dlc-libs.sha256)
if [ -z "$faults" ]; then
    ok "in minimal mode, a release stops at an APK without the digests of the libraries it leaves out"
else
    bad "in minimal mode, a release does not look for the digests of the libraries its APK leaves out" "$faults"
fi

log_blue "── the syncs and releases check out what they build ────────"
# A sync or a release inits the submodules its own job reads, each once, and no other: the clone of a
# repository the job does not build can fail the run, and a recursive fetch goes on into the
# submodules of a submodule. The order is checked in the syncs that check out a submodule's newest tag.
#
# `run_block FILE N` prints the script of the N-th `run: |` of a workflow, without its comments.
#
# `submodule_calls FILE` prints what a workflow does with submodules, one call a line, in the order of
# the file, behind a line `job NAME` for each job, whose checkout is its own. It joins a command that a
# backslash continues, follows `cd` and `git -C` inside a `run:` block, and reads a git call behind any
# other words, as in `until timeout 9 git ...`. It reads the `submodules:` input of the checkout action
# on a line of its own or inside `with: { ... }`. DIR is a path from the repository root:
#     recursive           a fetch that goes into nested submodules, by the checkout action or by git
#     init DIR            an init of the submodule at DIR, by `submodule init` or an --init, or a clone
#                         into DIR; the DIR `*` is every submodule
#     tags DIR            a fetch of the tags of the repository at DIR
#     newest DIR          a checkout there of the newest upstream tag
run_block() {
    uncommented "$1" | awk -v want="$2" '
        n == want && /[^ ]/ { match($0, /[^ ]/); if (RSTART <= base) exit; print }
        /^ *run: \|$/ { n++; match($0, /[^ ]/); base = RSTART }'
}
submodule_calls() {
    uncommented "$1" | awk '
        function under(dir, path) {
            if (path == "$GITHUB_WORKSPACE") return ""
            return dir == "" ? path : dir "/" path
        }
        function call(text,    w, n, i, k, dir, verb, args, init) {
            gsub(/["\047)]/, "", text)
            n = split(text, w, " ")
            if (w[1] == "cd") {
                dir = w[2] == "-" ? last : under(cwd, w[2])
                last = cwd
                cwd = dir
            }
            for (i = 1; i <= n && w[i] !~ /(^|[(])git$/; i++);
            dir = cwd
            for (i++; w[i] ~ /^-/; i++) {
                if (w[i] == "-C") dir = under(dir, w[++i])
                else if (w[i] == "-c") i++
            }
            verb = w[i++]
            if (verb !~ /^(submodule|clone|fetch|checkout)$/) return
            if (verb == "submodule" && w[i++] == "init") init = 1
            for (; i <= n; i++) {
                if (w[i] ~ /^--recurs/) print "recursive"
                else if (w[i] == "--init") init = 1
                else if (w[i] == "--tags") print "tags " dir
                else if (w[i] !~ /^(-|[0-9]+$)/) args[++k] = w[i]
            }
            if (verb == "checkout" && args[k] ~ /LATEST_TAG/) print "newest " dir
            if (verb == "clone") print "init " under(dir, args[k])
            if (init && !k) print "init *"
            if (init) for (i = 1; i <= k; i++) print "init " under(dir, args[i])
        }
        /^jobs:/ { jobs = 1 }
        jobs && /^  [^ ]/ { print "job " substr($1, 1, length($1) - 1) }
        /(^|[{,])[ \t]*submodules:/ {
            sub(/^.*submodules:[ \t]*/, "")
            gsub(/["\047]|[ \t,}].*$/, "")
            if ($0 == "recursive") print "recursive"
            if ($0 != "false") print "init *"
            next
        }
        {
            text = text $0
            if (sub(/\\$/, " ", text)) next
            if (sub(/^[ \t]*(- )?run:/, "", text)) cwd = last = ""
            n = split(text, part, /&&|[;|]/)
            text = ""
            for (p = 1; p <= n; p++) call(part[p])
        }'
}

# `workflow_inits NAME` prints the submodules a workflow has to init, a line `JOB SUBMODULE...` for each
# job that has any, sorted, and fails for a workflow that has no entry here: those the job reads, less
# llama.cpp in the Commander release, which leaves the init of it to check_llama.sh. The whisper and
# llama syncs assemble Commander, which compiles both engines. An SBOM names upstreams its job does not
# read: it takes their commits from the tree.
workflow_inits() {
    local cpp=vox-commander/src/main/cpp
    case "$1" in
        sync-whisper|sync-llama) echo "build vendor/OpenCL-Headers $cpp/llama.cpp $cpp/whisper.cpp" ;;
        sync-openwakeword) echo "build vendor/openwakeword-android-kt" ;;
        sync-opencv) echo "build vendor/opencv" ;;
        sync-ppocr-sdk) echo "build vendor/opencv vendor/paddleocr-upstream" ;;
        sync-vosk|sync-newpipe-extractor) echo "" ;;
        release-commander) echo "build vendor/OpenCL-Headers $cpp/whisper.cpp" ;;
        release-vision) echo "build vendor/opencv" ;;
        release-calendar|release-expenses|release-hub|release-notes) echo "" ;;
        *) return 1 ;;
    esac
}

# Each check takes workflow files and prints one line for each fault it finds, so none for a file
# that is as it should be.
recursion_faults() {
    local wf
    for wf in "$@"; do
        if [ "$(submodule_calls "$wf" | grep -cx recursive)" -gt 0 ]; then
            echo "$(basename "$wf" .yml) goes into nested submodules"
        fi
    done
}
init_faults() {
    local wf name entry calls job want got
    for wf in "$@"; do
        name=$(basename "$wf" .yml)
        if ! entry=$(workflow_inits "$name"); then
            echo "$name has no entry in workflow_inits"
            continue
        fi
        [ -s "$wf" ] || echo "$name has no steps"
        calls=$(submodule_calls "$wf" | awk '$1 == "job" { job = $2 } $1 == "init" { print job, $2 }')
        while read -r job; do
            want=$(sed -n "s/^$job //p" <<< "$entry")
            got=$(sed -n "s/^$job //p" <<< "$calls" | LC_ALL=C sort | tr '\n' ' ')
            [ "${got% }" = "$want" ] \
                || echo "$name, job $job, inits: ${got:-nothing }- it has to init: ${want:-nothing}"
        done < <(printf '%s\n' "$entry" "$calls" | cut -d ' ' -f 1 | grep . | LC_ALL=C sort -u)
    done
}
# The newest tag of a submodule is there to check out once the submodule is inited and its tags are
# fetched, in the same job.
order_faults() {
    local wf
    for wf in "$@"; do
        submodule_calls "$wf" | awk -v name="$(basename "$wf" .yml)" '
            $1 == "job" { split("", init); split("", tagged) }
            $1 == "init" { init[$2] }
            $1 == "tags" && ($2 in init || "*" in init) { tagged[$2] }
            $1 == "newest" { bumps++ }
            $1 == "newest" && !($2 in tagged) {
                print name " checks out the newest tag of " $2 " without fetching its tags first"
            }
            END { if (!bumps) print name " checks out no newest tag in a submodule" }'
    done
}
# The setup action takes the licence input under one name, and only warns about an input it does not
# define. LICENCE_WORKFLOWS lists the workflows that use the action.
LICENCE_WORKFLOWS=(.github/workflows/sync-*.yml "$RELEASE_WF"
    .github/workflows/ci.yml .github/workflows/instrumented-tests.yml)
licence_faults() {
    local wf text
    for wf in "$@"; do
        text=$(uncommented "$wf")
        case "$text" in *accept-android-licenses*)
            echo "$(basename "$wf" .yml) names accept-android-licenses, which the setup action does not define" ;;
        esac
        case "$text" in *"accept-android-sdk-licenses: true"*) ;; *)
            echo "$(basename "$wf" .yml) does not pass accept-android-sdk-licenses: true" ;;
        esac
    done
}

# The workflows of NDK_WORKFLOWS take the NDK pin from `vox native ndk-pin`. The steps after that call
# have it in NDK_VERSION; a step that needs it at once assigns what the call prints, on a line of its
# own, where a call that fails stops the step. A call is the end of its line, so that nothing after it
# hides that it failed. A job runs `sdkmanager --licenses` in one step at most, the one with the call.
# The key of the OpenCV cache names the NDK, which decides what it holds. NDK_WORKFLOWS lists the
# workflows that install an NDK. The reusable release does so for all six apps, in the job that runs
# Gradle: ahead of the first call, of gradlew or of a vox route that runs it, and under the condition of
# each call's step. So a run that builds has the NDK, and one that builds nothing downloads none.
NDK_WORKFLOWS=(.github/workflows/ci.yml .github/workflows/instrumented-tests.yml "$RELEASE_WF"
    .github/workflows/sync-llama.yml .github/workflows/sync-opencv.yml
    .github/workflows/sync-ppocr-sdk.yml .github/workflows/sync-whisper.yml)
ndk_faults() {
    local wf
    for wf in "$@"; do
        uncommented "$wf" | awk -v name="$(basename "$wf" .yml)" '
            BEGIN { route = "./scripts/vox native ndk-pin"; release = (name ~ /release/) }
            function fault(text) { if (!told[text]++) print name " " text }
            function step_end() {
                if (accepts && !calls) fault("accepts the SDK licences away from the route call")
                if (accepts && ++accepting == 2) fault("accepts the SDK licences in two steps of a job")
                if (calls) set = 1
                accepts = calls = assigned = 0
                cond = ""
            }
            /^  [^ ]/ { step_end(); accepting = set = ready = 0 }
            /^      - / { step_end() }
            /^        if: / { cond = $0 }
            /sdkmanager.* --licenses/ { accepts = 1 }
            {
                line = $0
                gsub(/^ +| +$/, "", line)
                if (line == "NDK_VERSION=$(" route ")") { assigned = calls = called = 1; next }
                if (substr(line, length(line) - length(route) + 1) == route) calls = called = 1
            }
            /[$][{]?NDK_VERSION|env\.NDK_VERSION/ && !set && !assigned {
                fault("reads NDK_VERSION before the route has set it")
            }
            /ndk;/ {
                if (gsub(/ndk;[$][{]NDK_VERSION[}]"/, "")) { installs = ready = 1; ready_if = cond }
                if (/ndk;/) fault("installs another NDK than the pinned one")
            }
            release && /gradlew |vox release (package|sbom)/ {
                if (!ready) fault("runs Gradle before it installs the pinned NDK")
                else if (cond != ready_if) fault("installs the pinned NDK under another condition than a Gradle step")
            }
            /key: opencv-/ && !/[$][{][{] env\.NDK_VERSION [}][}]/ { fault("has an OpenCV cache key without the NDK") }
            END {
                step_end()
                if (!called) fault("does not call the route")
                if (!installs) fault("does not install the pinned NDK")
            }'
    done
}
# No workflow reads the pin out of the version catalogue itself, one that installs no NDK included. A
# line is such a read when it names the catalogue and the ndk key, in either order, or anchors the key.
inline_pin_faults() {
    local wf
    for wf in "$@"; do
        uncommented "$wf" | awk -v name="$(basename "$wf" .yml)" '
            /ndk.*libs\.versions\.toml|libs\.versions\.toml.*ndk|\^ndk/ { print name " parses the NDK pin inline" }'
    done
}
# A workflow or an action reaches the script library through vox alone, so none of its lines names
# scripts/lib, whatever the line does with it. The one exception is a line that only runs shellcheck.
library_faults() {
    local file
    for file in "$@"; do
        uncommented "$file" | grep -F scripts/lib | grep -vE '^ *shellcheck [^;&|]*$' \
            | sed "s|^ *|${file#.github/} reaches past vox: |"
    done
}

# Gradle runs its daemon on the Java version that gradle/gradle-daemon-jvm.properties names, whatever
# JDK a workflow sets up: where the two differ, the build runs on a JDK that no step chose.
java_faults() {
    local wf daemon
    daemon=$(sed -n 's/^toolchainVersion=//p' gradle/gradle-daemon-jvm.properties)
    for wf in "$@"; do
        uncommented "$wf" | awk -v name="$wf" -v daemon="$daemon" '
            function step_end() {
                if (sets && java != daemon) print name " sets up Java " java ", the daemon runs on " daemon
                sets = 0; java = "of no stated version"
            }
            /^ *- / { step_end() }
            /uses: actions\/setup-java@/ { sets = 1 }
            /^ *java-version:/ { java = $2; gsub(/["\047]/, "", java) }
            END { step_end() }'
    done
}

# A build of OpenCV stamps its output last. Gradle makes the two folders of the cache before that build
# starts, so they are there after one that failed as well, and a save has to ask for the stamp.
save_faults() {
    local wf
    for wf in "$@"; do
        uncommented "$wf" | awk -v name="$(basename "$wf" .yml)" '
            function step_end() {
                if (saves && opencv && !asks) print name " saves OpenCV without asking for the stamp of a whole build"
                saves = opencv = asks = 0
            }
            /^ *- / { step_end() }
            /uses: actions\/cache(\/save)?@/ { saves = 1 }
            /vendor\/ppocr-sdk\/opencv *$/ { opencv = 1 }
            /^ *if:.* && hashFiles\(\047vendor\/ppocr-sdk\/opencv\/\.built-commit\047\) != \047\047 *$/ { asks = 1 }
            END { step_end() }'
    done
}

# git keeps a submodule's settings and its git directory under its name, and a workflow or a script
# inits it by its path: the two are one string, so that the config reads the same as the tree. The
# submodules of the tree are its gitlinks, and the file lists each of them and nothing else.
gitmodules_faults() {
    local key path name listed="" gitlinks
    while read -r key path; do
        listed="$listed$path"$'\n'
        name=${key#submodule.}
        name=${name%.path}
        [ "$name" = "$path" ] || echo "the submodule at $path is named $name"
    done < <(git config -f "$1" --get-regexp '^submodule\..*\.path$')
    listed=$(printf '%s' "$listed" | LC_ALL=C sort -u)
    gitlinks=$(git ls-files -s | awk -F'\t' '/^160000 / { print $2 }' | LC_ALL=C sort)
    LC_ALL=C comm -23 <(echo "$listed") <(echo "$gitlinks") | sed 's/$/ is listed and is no gitlink/'
    LC_ALL=C comm -13 <(echo "$listed") <(echo "$gitlinks") | sed 's/$/ is a gitlink and is not listed/'
}

# `none_of OK BAD FAULTS` is the verdict on real files, FAULTS being what a check printed for them.
none_of() {
    if [ -z "$3" ]; then ok "$1"; else bad "$2" "$(printf '%s' "$3" | tr '\n' ';')"; fi
}
none_of "no sync or release fetches submodules recursively" "a workflow fetches submodules recursively" \
    "$(recursion_faults .github/workflows/sync-*.yml "$RELEASES"/release-*.yml)"
for wf in .github/workflows/sync-*.yml "$RELEASES"/release-*.yml; do
    name=$(basename "$wf" .yml)
    inits=$(workflow_inits "$name" | paste -s -d , -)
    none_of "$name: inits what it has to and no other: ${inits:-no submodule}" \
        "$name: does not init exactly the submodules it has to" "$(init_faults "$wf")"
done
for name in whisper llama opencv openwakeword; do
    none_of "sync-$name: inits the submodule and fetches its tags before it checks out the newest" \
        "sync-$name: a step reads a submodule that is not ready for it" \
        "$(order_faults ".github/workflows/sync-$name.yml")"
done
none_of "LICENCE_WORKFLOWS lists the workflows that use the setup action and no other" \
    "LICENCE_WORKFLOWS differs from the workflows that use the setup action" \
    "$(LC_ALL=C comm -3 <(printf '%s\n' "${LICENCE_WORKFLOWS[@]}" | LC_ALL=C sort) \
        <(grep -l 'uses: android-actions/setup-android@' .github/workflows/*.yml | LC_ALL=C sort))"
none_of "${#LICENCE_WORKFLOWS[@]} workflows pass the licence input under the name the setup action defines" \
    "a workflow passes the licence input under another name" \
    "$(licence_faults "${LICENCE_WORKFLOWS[@]}")"
every_workflow=(.github/workflows/*.y*ml)
none_of "none of the ${#every_workflow[@]} workflows parses the NDK pin inline" "a workflow parses the NDK pin inline" \
    "$(inline_pin_faults "${every_workflow[@]}")"
none_of "every setup-java step sets up the Java that the Gradle daemon runs on" \
    "a setup-java step sets up another Java than the Gradle daemon runs on" \
    "$(java_faults "${every_workflow[@]}" .github/actions/*/action.y*ml)"
none_of "a workflow saves the OpenCV cache only with the stamp of a whole build in it" \
    "a workflow saves the OpenCV cache after a build that failed" "$(save_faults "${every_workflow[@]}")"
none_of "NDK_WORKFLOWS lists the workflows that install an NDK and no other" \
    "NDK_WORKFLOWS differs from the workflows that install an NDK" \
    "$(LC_ALL=C comm -3 <(printf '%s\n' "${NDK_WORKFLOWS[@]}" | LC_ALL=C sort) \
        <(grep -lE '^[^#]*ndk;' "${every_workflow[@]}" | LC_ALL=C sort))"
for wf in "${NDK_WORKFLOWS[@]}"; do
    [ "$wf" != "$RELEASE_WF" ] || continue
    name=$(basename "$wf" .yml)
    none_of "$name: takes the NDK pin from its vox route, and accepts the SDK licences beside it or not at all" \
        "$name: does not take the NDK pin from its vox route, with the SDK licences accepted beside it" \
        "$(ndk_faults "$wf")"
done
for wf in "$RELEASE_WF" "$RELEASES"/release-*.yml; do
    name=$(basename "$wf" .yml)
    none_of "$name: installs the NDK of its vox route ahead of every Gradle step, in the runs that build and no other" \
        "$name: does not install the NDK of its vox route ahead of every Gradle step, in the runs that build and no other" \
        "$(ndk_faults "$wf")"
done
every_action=(.github/actions/*/*)
none_of "none of ${#every_workflow[@]} workflows and ${#every_action[@]} action files reaches scripts/lib past vox" \
    "a workflow or an action reaches scripts/lib past vox" \
    "$(library_faults "${every_workflow[@]}" "${every_action[@]}")"
none_of ".gitmodules lists the submodules of the tree, each named by its path" \
    ".gitmodules does not list the submodules of the tree, each named by its path" \
    "$(gitmodules_faults .gitmodules)"

# Each check has to find a fault planted in a scratch copy of a real file. `finds CHECK FILE FAULT
# SAYS SED-ARGUMENT...` makes the copy with sed and wants a line that holds SAYS. FILE is a workflow
# by its name, which has no dot, or another file by its path. The name of a release stands for its
# file in $RELEASES, which has the steps.
scratch COPIES
finds() {
    local check=$1 file=$2 real=".github/workflows/$2.yml" copy fault=$3 says=$4 faults
    case "$file" in *.*) real=$file ;; release-*) real="$RELEASES/$file.yml" ;; esac
    copy="$COPIES/$(basename "$real")"
    shift 4
    sed -E "$@" "$real" > "$copy"
    faults=$("$check" "$copy")
    if cmp -s "$real" "$copy"; then
        bad "$fault could not be planted in $file: the check is untested"
    elif [[ "$faults" == *"$says"* ]]; then
        ok "$fault in $file is found"
    else
        bad "$fault in $file is NOT found (the check proves nothing)" "$faults"
    fi
}
finds recursion_faults sync-vosk "a planted submodules: recursive" "goes into nested submodules" \
    -e 's/submodules: false/submodules: recursive/'
finds recursion_faults sync-opencv "a planted git submodule update --recursive" "goes into nested submodules" \
    -e 's/submodule update --init/submodule update --init --recursive/'
finds init_faults sync-newpipe-extractor "an init of every submodule" "inits: * " \
    -e 's/submodules: false/submodules: true/'
finds init_faults sync-vosk "an init of a submodule the job does not build" "inits: vendor/makeacopy-upstream " \
    -e 's|run: chmod .*|run: git submodule update --init vendor/makeacopy-upstream|'
finds init_faults sync-vosk "an init of every submodule behind other words" "inits: * " \
    -e 's|run: chmod .*|run: until X=0 timeout 9 git -c a=b -C . submodule update --init; do sleep 9; done|'
finds init_faults sync-openwakeword "a commented-out init of the submodule the job builds" "inits: nothing " \
    -e 's/run: git submodule/# &/'
finds init_faults sync-llama "a missing init of one of the submodules the job builds" \
    "inits: vendor/OpenCL-Headers vox-commander/src/main/cpp/llama.cpp - " \
    -e 's|vox-commander/src/main/cpp/whisper\.cpp ||'
finds recursion_faults release-vision "a planted submodules: recursive" "goes into nested submodules" \
    -e 's/submodules: false/submodules: recursive/'
finds recursion_faults release-vision "a submodules: recursive inside with: { }" "goes into nested submodules" \
    -e '/uses: actions\/checkout/{n;s/with:/with: { submodules: recursive, fetch-depth: 1 }/;}' \
    -e '/^ *(submodules|fetch-depth): /d'
finds init_faults release-vision "a commented-out init of the submodule the job builds" "inits: nothing " \
    -e 's/run: git submodule/# &/'
finds init_faults release-vision "a git submodule init apart from its update" \
    "inits: vendor/makeacopy-upstream vendor/opencv - " \
    -e 's|run: chmod .*|run: git submodule init vendor/makeacopy-upstream; git submodule update vendor/makeacopy-upstream|'
finds init_faults release-commander "an init of an upstream that only the SBOM names" \
    "inits: vendor/OpenCL-Headers vendor/openwakeword-android-kt vox-commander/src/main/cpp/whisper.cpp - " \
    -e 's|vendor/OpenCL-Headers$|& vendor/openwakeword-android-kt|'
finds init_faults release-notes "an init of a submodule the job does not build" "inits: vendor/opencv " \
    -e 's|run: chmod .*|run: git submodule update --init vendor/opencv|'
for name in whisper llama; do
    finds order_faults "sync-$name" "a commented-out fetch of the $name tags" \
        "newest tag of vox-commander/src/main/cpp/$name.cpp without fetching" \
        -e 's/git fetch --tags/# &/'
done
# What one job inits, or the pin it reads, is not there in the next.
finds init_faults sync-openwakeword "an init in the job of the version check alone" "job build, inits: nothing " \
    -e 's/run: git submodule/# &/' \
    -e 's|run: \./scripts/vox check .*|run: git submodule update --init vendor/openwakeword-android-kt|'
finds order_faults sync-openwakeword "a newest tag of a submodule that only an earlier job inits" \
    "newest tag of vendor/openwakeword-android-kt without fetching" -e 's/run: git submodule/# &/' \
    -e 's|run: \./scripts/vox check .*|run: git submodule update --init vendor/openwakeword-android-kt|'
finds licence_faults sync-ppocr-sdk "the licence input under its old name" "names accept-android-licenses" \
    -e 's/accept-android-sdk-licenses/accept-android-licenses/'
finds licence_faults sync-opencv "a commented-out licence input" "does not pass accept-android-sdk-licenses" \
    -e 's/accept-android-sdk-licenses/# &/'
for name in instrumented-tests ci reusable-release; do
    finds licence_faults "$name" "the licence input under its old name" "names accept-android-licenses" \
        -e 's/accept-android-sdk-licenses/accept-android-licenses/'
done
finds inline_pin_faults sync-llama "an inline parse of the NDK pin" "parses the NDK pin inline" \
    -e 's|[.]/scripts/vox native ndk-pin|grep -m1 "ndk = " gradle/libs.versions.toml|'
finds inline_pin_faults sync-whisper "an inline parse that names the file first" "parses the NDK pin inline" \
    -e 's#[.]/scripts/vox native ndk-pin#cat gradle/libs.versions.toml | grep "ndk = "#'
finds inline_pin_faults sync-vosk "an inline parse where no NDK is installed" "parses the NDK pin inline" \
    -e 's|run: chmod .*|run: grep -m1 "^ndk = " catalogue|'
for call in "source scripts/lib/patches.sh" ". \"\$GITHUB_WORKSPACE/scripts/lib/patches.sh\"" \
        "bash -e scripts/lib/patches.sh" "./scripts/lib/patches.sh" "shellcheck x; . scripts/lib/patches.sh"; do
    finds library_faults sync-vosk "a run of '$call'" "reaches past vox" -e "s|run: chmod .*|run: true \&\& $call|"
done
finds library_faults .github/actions/compute-release-tag/action.yml "a source of the library" "reaches past vox" \
    -e 's|^( +)run: [|]|\1run: source scripts/lib/common.sh|'
finds ndk_faults ci "a commented-out call of the NDK route" "does not call the route" \
    -e 's|run: [.]/scripts/vox native ndk-pin|# &|'
finds ndk_faults ci "a call of the NDK route whose failure is ignored" "does not call the route" \
    -e 's#run: [.]/scripts/vox native ndk-pin#& || true#'
finds ndk_faults ci "a call of the NDK route after the cache restore" "before the route has set it" \
    -e '/run: [.]\/scripts\/vox native ndk-pin/d' \
    -e 's|run: git submodule update --init --depth 1 vendor/opencv|run: ./scripts/vox native ndk-pin|'
finds ndk_faults ci "a call of the NDK route in another job" "before the route has set it" \
    -e '/run: [.]\/scripts\/vox native ndk-pin/d' -e 's|run: [.]/scripts/vox test|run: ./scripts/vox native ndk-pin|'
finds ndk_faults sync-llama "a call whose failure is ignored" "before the route has set it" \
    -e 's/(vox native ndk-pin[)])/\1 || true/'
finds ndk_faults sync-llama "a call of the NDK route in the job of the version check" \
    "before the route has set it" -e 's|NDK_VERSION=.*/vox native ndk-pin.*|true|' \
    -e 's|run: [.]/scripts/vox check .*|run: ./scripts/vox native ndk-pin|'
finds ndk_faults sync-opencv "a call of the NDK route whose output goes nowhere" "before the route has set it" \
    -e 's|NDK_VERSION=.*(\./scripts/vox native ndk-pin).*|\1|'
finds ndk_faults instrumented-tests "an install of another NDK" "installs another NDK" \
    -e 's/ndk;[^"]*"/ndk;0.0.0"/'
finds ndk_faults ci "an OpenCV cache key without the NDK" "cache key without the NDK" -e 's/-ndk[^-]*-/-/'
finds ndk_faults sync-whisper "a second step that accepts the SDK licences" "in two steps of a job" \
    -e 's/run: chmod .*/run: yes | sdkmanager --sdk_root=sdk --licenses/'
finds ndk_faults sync-ppocr-sdk "a licence acceptance in a step of its own" "away from the route call" \
    -e 's/run: chmod .*/run: yes | sdkmanager --licenses/' -e '/^ +yes [|] sdkmanager --licenses/d'
finds ndk_faults release-hub "another NDK beside the pinned one" "installs another NDK" \
    -e 's/"ndk;[^"]*"/& "ndk;0.0.0"/'
finds ndk_faults reusable-release "an NDK install behind the unit tests" "runs Gradle before it installs" \
    -e '/name: Install the pinned NDK/,/sdkmanager --install/{H;d;}' -e '/name: Decode signing/{x;G;}'
finds ndk_faults reusable-release "a Gradle call in another job than the NDK install" "runs Gradle before it installs" \
    -e '/name: Generate SBOM/{h;s/.*/  planted:/p;g;}'
finds ndk_faults reusable-release "an NDK install whose condition leaves an app out" "under another condition" \
    -e "/name: Install the pinned NDK/,/ if: /s/ if: .*/ if: inputs.sdk-packages != ''/"
finds ndk_faults reusable-release "unit tests in a run that installs no NDK" "under another condition" \
    -e '/name: Run unit tests/,/ if: /{/ if: /d;}'
finds ndk_faults reusable-release "a build in a run that has neither the NDK nor the unit tests" "under another condition" \
    -e "/name: Install the pinned NDK/,/gradlew/s/!= 'false'/== 'true'/"
finds java_faults sync-vosk "another Java than the daemon's" "sets up Java 0, " -e "s/java-version: .*/java-version: '0'/"
finds java_faults ci "a setup-java step with no version" "sets up Java of no stated version" -e '/java-version:/d'
finds save_faults ci "a save of the cache that does not ask for the stamp" "without asking for the stamp" \
    -e 's/ && hashFiles.*//'
finds gitmodules_faults .gitmodules "a submodule named by another path" \
    "the submodule at vendor/opencv is named elsewhere/opencv" \
    -e 's|submodule "vendor/opencv"|submodule "elsewhere/opencv"|'
finds gitmodules_faults .gitmodules "a name and a path that agree on a wrong path" \
    "elsewhere/whisper.cpp is listed and is no gitlink" \
    -e 's|vox-commander/src/main/cpp/whisper\.cpp|elsewhere/whisper.cpp|'
finds gitmodules_faults .gitmodules "a submodule with no path" "vendor/opencv is a gitlink and is not listed" \
    -e '/path = vendor\/opencv$/d'

cp .github/workflows/sync-vosk.yml "$COPIES/sync-planted.yml"
if [[ "$(init_faults "$COPIES/sync-planted.yml")" == *"no entry"* ]]; then
    ok "a workflow that the expected list does not name is found"
else
    bad "a workflow that the expected list does not name passes unseen"
fi

# The same faults, each on a line that is commented out, in a sync that has none.
cp .github/workflows/sync-whisper.yml "$COPIES/sync-whisper.yml"
cat >> "$COPIES/sync-whisper.yml" <<'EOF'
      # - uses: actions/checkout@v7
      #   with:
      #     submodules: recursive
      #     accept-android-licenses: true
      # - run: yes | sdkmanager --licenses
      - run: |
          # NDK_VERSION=$(grep -m1 '^ndk = ' gradle/libs.versions.toml)
          # git submodule update --init --recursive vendor/makeacopy-upstream
          # source scripts/lib/patches.sh
          true # git submodule update --init vendor/opencv
EOF
faults=$(for check in recursion_faults init_faults order_faults licence_faults ndk_faults inline_pin_faults \
                 library_faults; do
             "$check" "$COPIES/sync-whisper.yml"
         done)
if [ -z "$faults" ]; then
    ok "a commented-out line trips none of these checks"
else
    bad "a commented-out line trips one of these checks" "$(printf '%s' "$faults" | tr '\n' ';')"
fi

log_blue "── the syncs share one tail ────────────────────────────────"
# A sync has four jobs. `versions` asks upstream for a newer version, `dedup` and `propose` call the
# tail, which holds the dedup, commit, push and PR of all seven, and `build`, between the two, hands its
# change on as an artifact that the write-sync-change action fills. Each of the last three has to wait
# for the word of the one before it, or a declined bump is built and proposed again on every schedule.
TAIL=.github/workflows/reusable-sync-tail.yml
HANDOVER=.github/actions/write-sync-change/action.yml

# `job FILE NAME` prints a job of a workflow, and `step FILE NAME` the step of that name.
job() { uncommented "$1" | awk -v want="$2:" '/^jobs:/ { f = 1 } /^  [^ ]/ { name = $1 } f && name == want'; }
step() {
    uncommented "$1" | awk -v want="- name: $2" '
        /^  [^ ]/ { on = 0 }
        /^ +- name: / { sub(/^ +/, ""); on = $0 == want }
        on'
}

# `sync_paths NAME` prints the paths a sync commits.
sync_paths() {
    case "$1" in
        sync-whisper|sync-llama) echo "vox-commander/src/main/cpp/${1#sync-}.cpp" ;;
        sync-openwakeword) echo "vendor/openwakeword-android-kt core/wakeword/src/main core/wakeword/patches" ;;
        sync-opencv) echo "vendor/opencv" ;;
        sync-ppocr-sdk) echo "vendor/paddleocr-upstream vendor/ppocr-sdk/src/main vendor/ppocr-sdk/patches" ;;
        sync-vosk|sync-newpipe-extractor) echo "gradle/libs.versions.toml" ;;
        *) echo "no entry in sync_paths" ;;
    esac
}

# `gradle_call NAME` prints what a sync asks Gradle for, the unit tests too where its PR says that they pass.
gradle_call() {
    local commander=":vox-commander:compileDebugKotlin :vox-commander:testDebugUnitTest -PvoxSkipNativePrep"
    case "$1" in
        sync-whisper|sync-llama) echo ":vox-commander:assembleDebug :vox-commander:testDebugUnitTest --no-daemon" ;;
        sync-openwakeword) echo ":core:wakeword:compileDebugKotlin $commander --no-daemon" ;;
        sync-vosk|sync-newpipe-extractor) echo "$commander --no-daemon" ;;
        sync-opencv|sync-ppocr-sdk) echo ":vendor:ppocr-sdk:compileDebugKotlin :vox-vision:compileDebugKotlin --no-daemon" ;;
        *) echo "no entry in gradle_call" ;;
    esac
}

sync_faults() {
    local wf name job line says
    for wf in "$@"; do
        name=$(basename "$wf" .yml)
        [ "$(uncommented "$wf" | awk '/^jobs:/ { f = 1; next } f && /^  [^ ]/ { printf "%s", $1 }')" \
            = versions:dedup:build:propose: ] || echo "$name has other jobs than versions, dedup, build and propose"
        ! uncommented "$wf" | grep -E 'gh pr |git (commit|push)' > /dev/null \
            || echo "$name commits, pushes or opens a PR beside the tail"
        while IFS='|' read -r job line says; do
            grep -qxF -- "$line" <<< "$(job "$wf" "$job")" || echo "$name $says"
        done <<'EOF'
versions|      has_update: ${{ steps.versions.outputs.has_update }}|never has an update
dedup|    uses: ./.github/workflows/reusable-sync-tail.yml|does not take its dedup from the tail
dedup|    if: needs.versions.outputs.has_update == 'true'|asks for the dedup with no update to propose
dedup|      branch: ${{ needs.versions.outputs.branch }}|asks for the dedup of another branch
dedup|      force: ${{ inputs.force == true }}|has no way to re-propose a declined version
dedup|      pull-requests: read|gives the dedup no access to the PRs it lists
build|    needs: [versions, dedup]|does not order its build after the dedup
build|    if: needs.dedup.outputs.proceed == 'true'|builds whatever the dedup says
build|        uses: ./.github/actions/write-sync-change|does not write its change for the tail
build|          name: sync-change|uploads its change under another name
build|          path: ${{ runner.temp }}/sync-change|uploads another directory than the one with its change
propose|    uses: ./.github/workflows/reusable-sync-tail.yml|does not propose through the tail
propose|      propose: true|does not ask the tail to propose
propose|    needs: [versions, build]|proposes without a build
propose|      branch: ${{ needs.versions.outputs.branch }}|proposes on another branch than the dedup looked for
propose|      force: ${{ inputs.force == true }}|does not hand a forced run on to the call that proposes
EOF
        ! grep -q '^    if:' <<< "$(job "$wf" propose)" || echo "$name proposes on a condition of its own"
        [ "$(job "$wf" propose | grep -cE '^      (commit-message|title): .')" -eq 2 ] \
            || echo "$name proposes without a commit message or a title"
        [ "$(job "$wf" versions | grep -o 'chore/[a-z-]*')" = "chore/$name-" ] \
            || echo "$name names its branch after another sync"
        [ "$(job "$wf" build | sed -n 's/^ *paths: //p')" = "$(sync_paths "$name")" ] \
            || echo "$name commits other paths than its own"
    done
}

# A PR opened with GITHUB_TOKEN never triggers a workflow, so its required checks are absent rather than
# pending, and a merge blocks on absent exactly as it does on failing. So the PR is opened with
# SYNC_PR_TOKEN, a token that can do nothing else, and that name stands in two places: where a sync hands
# the secret to the call that proposes, and where the step that opens the PR takes it, with no other
# token to fall back on. All else runs on the workflow's own token, which writes in that one job.
token_faults() {
    local wf name text holder line
    for wf in "$@"; do
        name=$(basename "$wf" .yml)
        text=$(uncommented "$wf")
        if [ "$name" = "$(basename "$TAIL" .yml)" ]; then
            holder=$(step "$wf" "Push the branch and open the PR" | grep -B 99 'gh pr create')
            line="          GH_TOKEN: \${{ secrets.SYNC_PR_TOKEN }}"
            ! grep -q 'permissions:' <<< "$text" || echo "$name asks for permissions, which one of its two calls does not grant"
        else
            holder=$(job "$wf" propose)
            line="      SYNC_PR_TOKEN: \${{ secrets.SYNC_PR_TOKEN }}"
            [ "$(grep -E '^ *[a-z-]+: *write' <<< "$text")" = "      contents: write" ] \
                && grep -qx '      contents: write' <<< "$holder" && grep -qx '  contents: read' <<< "$text" \
                || echo "$name does not grant write access to its propose job alone"
        fi
        [ "$(grep -E 'secrets.*SYNC_PR_TOKEN' <<< "$text")" = "$line" ] && grep -qxF -- "$line" <<< "$holder" \
            || echo "$name does not use SYNC_PR_TOKEN for its PR alone"
        ! grep -q 'secrets: *inherit' <<< "$text" || echo "$name hands over every secret"
        ! grep -qE '(^|[{,]) *token:' <<< "$text" || echo "$name checks out with a token it names"
        ! grep -q README_PUSH_TOKEN "$wf" || echo "$name names README_PUSH_TOKEN"
    done
}

SYNC_WF_COUNT=0
for wf in .github/workflows/sync-*.yml; do
    name=$(basename "$wf" .yml)
    SYNC_WF_COUNT=$((SYNC_WF_COUNT + 1))
    none_of "$name: builds and proposes only what the tail's dedup lets through" \
        "$name: does not go through the tail" "$(sync_faults "$wf")"
    none_of "$name: opens its PR with SYNC_PR_TOKEN, and does all else with the workflow's own token" \
        "$name: does not keep its tokens apart" "$(token_faults "$wf")"
done
if [ "$SYNC_WF_COUNT" -eq 7 ]; then
    ok "the sync loop saw all 7 sync workflows"
else
    bad "the sync loop saw $SYNC_WF_COUNT workflows, expected 7 — coverage shrank silently"
fi
none_of "the tail opens the PR with SYNC_PR_TOKEN, and does all else with the workflow's own token" \
    "the tail does not keep its tokens apart" "$(token_faults "$TAIL")"
none_of "README_PUSH_TOKEN stands in the README workflow alone, SYNC_PR_TOKEN in the syncs and their tail" \
    "a token's name stands where it has no use" \
    "$(grep -rlF README_PUSH_TOKEN .github | grep -vxF .github/workflows/update-readme-releases.yml
       grep -rlF SYNC_PR_TOKEN .github | grep -vxF "$TAIL" | grep -v '^\.github/workflows/sync-[a-z-]*\.yml$')"

finds sync_faults sync-vosk "a build that does not ask the dedup" "builds whatever the dedup says" \
    -e '/needs\.dedup\.outputs/d'
finds sync_faults sync-opencv "a dedup that takes no force" "no way to re-propose" -e '/^      force: /d'
finds sync_faults sync-whisper "a PR that waits for no build" "proposes without a build" \
    -e 's/^    needs: \[versions, build\]/    if: always()/'
finds sync_faults sync-openwakeword "a PR with no title" "without a commit message or a title" -e '/^      title: /d'
finds sync_faults sync-ppocr-sdk "a push beside the tail" "beside the tail" -e 's/run: chmod .*/run: git push origin HEAD/'
finds sync_faults sync-vosk "a version check whose answer goes nowhere" "never has an update" \
    -e 's/(has_update: .*outputs\.)has_update/\1hasupdate/'
finds sync_faults sync-whisper "the branch of another sync" "names its branch after another sync" \
    -e 's|chore/sync-whisper|chore/sync-llama|'
finds sync_faults sync-whisper "the paths of another sync" "commits other paths than its own" \
    -e '/^ +paths:/s/whisper\.cpp/llama.cpp/'
finds token_faults sync-vosk "a token on a checkout" "checks out with a token" \
    -e 's/^( +)submodules: false/\1token: \$\{\{ secrets.GITHUB_TOKEN }}/'
finds token_faults sync-llama "README_PUSH_TOKEN" "names README_PUSH_TOKEN" -e 's/secrets\.GITHUB_TOKEN/secrets.README_PUSH_TOKEN/'
finds token_faults sync-opencv "SYNC_PR_TOKEN on the version check" "for its PR alone" \
    -e 's/secrets\.GITHUB_TOKEN/secrets.SYNC_PR_TOKEN/'
finds token_faults sync-whisper "a hand-over of every secret" "hands over every secret" -e 's/^    secrets:$/    secrets: inherit/'
finds token_faults sync-ppocr-sdk "write access for every job" "to its propose job alone" \
    -e 's/^  contents: read/  contents: write/'
finds token_faults reusable-sync-tail "SYNC_PR_TOKEN on the dedup" "for its PR alone" \
    -e 's/secrets\.GITHUB_TOKEN/secrets.SYNC_PR_TOKEN/'
finds token_faults reusable-sync-tail "a fallback to the workflow's own token" "for its PR alone" \
    -e 's/(secrets\.SYNC_PR_TOKEN) /\1 || github.token /'

# `call_faults FILE` prints what the tail does otherwise than below in taking a call and in the
# dedup, and `change_faults FILE` what it and the write-sync-change action do otherwise with a
# change, FILE being a copy of either. Both run the scripts of the steps. `run_step FILE NAME DIR`
# runs a step in DIR, as a runner would: under `bash -e`, with the step's `env:`, whose expressions
# have the values given there. DIR.temp is the runner's directory for files and DIR.output takes the
# step's outputs. Its gh logs the PR it is asked for in DIR.gh, with what the branch on origin is by
# then, and fails for the token `refused`. It lists $LISTED_PR as the PR of the branch, or, as gh does
# for a list with none, what the query makes of null, and fails for `unreachable`. The open PRs of the
# branch are $OPEN_PR, when set, and one of a fork. $OPEN_PR stays open without its branch and no other PR
# opens beside it, until it is closed, which DIR.gh.closed logs. The list of the open ones fails for the
# token `blind`, and closing one for `unclosing`. The commands in $STEP_BIN, when set, stand in the place
# of these. Its sed takes the -i of GNU, which has no suffix.
scratch SYNC_RUN
SYNC_BRANCH=chore/sync-planted-v2
SYNC_TITLE="chore: planted \"v2\" \$(touch ran) — ready to review"
SYNC_MESSAGE="chore: bump planted to \$(touch ran) v2"
mkdir "$SYNC_RUN/bin"
cat > "$SYNC_RUN/bin/gh" <<'EOF'
#!/bin/bash
PATH=${PATH#*:}
case "$1 $2" in
    "pr list")
        if [[ -z "$GH_REPO" && " $* " == *" --head $SYNC_BRANCH --state open "* ]]; then
            [ "$GH_TOKEN" != blind ] || exit 1
            fork='{"number":7,"isCrossRepository":true}'
            [ -z "$OPEN_PR" ] || [ -e "$GH_LOG.closed" ] || own=',{"number":'$OPEN_PR',"isCrossRepository":false}'
            jq -r "${!#}" <<< "[$fork$own]"
            exit
        fi
        [[ -n "$GH_REPO" && " $* " == *" --head $SYNC_BRANCH --state all "* ]] || exit 1
        [ "$LISTED_PR" != unreachable ] || exit 1
        if [ -n "$LISTED_PR" ]; then echo "$LISTED_PR"
        elif [[ "$*" != *"select(.)"* ]]; then echo "null null"
        fi ;;
    "pr close")
        [ "$GH_TOKEN" != unclosing ] || exit 1
        echo "$3 with $GH_TOKEN" >> "$GH_LOG.closed" ;;
    "pr create")
        [ "$GH_TOKEN" != refused ] || exit 1
        [ -z "$OPEN_PR" ] || [ -e "$GH_LOG.closed" ] || exit 1
        echo "with $GH_TOKEN for $(git ls-remote origin "refs/heads/$SYNC_BRANCH" | cut -f 1)" > "$GH_LOG"
        for ((i = 3; i < $#; i += 2)); do
            value=$((i + 1)); value=${!value}
            [ "${!i}" != --body-file ] || value=$(cat "$value")
            echo "${!i} $value" >> "$GH_LOG"
        done ;;
esac
EOF
cat > "$SYNC_RUN/bin/sed" <<'EOF'
#!/bin/bash
PATH=${PATH#*:}
[ "$1" = -i ] || exec sed "$@"
sed "$2" "$3" > "$3.new" && mv "$3.new" "$3"
EOF
printf '#!/bin/bash\nexit 0\n' > "$SYNC_RUN/bin/sdkmanager"
chmod +x "$SYNC_RUN"/bin/*
# A git with which something else happens, the git command $MEANWHILE, once the branch on origin has been
# looked up.
mkdir "$SYNC_RUN/moving"
ln -s ../bin/gh "$SYNC_RUN/moving/gh"
cat > "$SYNC_RUN/moving/git" <<'EOF'
#!/bin/bash
PATH=${PATH#*:}
git "$@" || exit
[ "$1" != ls-remote ] || git $MEANWHILE > /dev/null 2>&1 || true
EOF
chmod +x "$SYNC_RUN/moving/git"
SYNC_PATHS="vendor/sub src"
run_step() {
    local text key expr script vars=()
    text=$(step "$1" "$2")
    script=$(run_block <(printf '%s\n' "$text") 1)
    [ -n "$script" ] || script=$(sed -n 's/^ *run: //p' <<< "$text")
    while read -r key expr; do
        expr=${expr#*\{\{ }
        case "${expr% \}\}}" in
            inputs.branch) expr=$SYNC_BRANCH ;;
            inputs.commit-message) expr=$SYNC_MESSAGE ;;
            inputs.title) expr=$SYNC_TITLE ;;
            inputs.paths) expr=$SYNC_PATHS ;;
            inputs.force) expr=${FORCED:-false} ;;
            inputs.publish) expr=$TO_PUBLISH ;;
            secrets.SYNC_PR_TOKEN) expr=$PR_TOKEN ;;
        esac
        vars+=("${key%:}=$expr")
    done < <(awk '/^ +env:$/ { f = 1; next } f && !/^ +[A-Z_]+: / { exit } f' <<< "$text")
    mkdir -p "$3.temp"
    (cd "$3" && env -u GITHUB_ENV GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 \
        PATH="${STEP_BIN:-$SYNC_RUN/bin}:$PATH" SYNC_BRANCH="$SYNC_BRANCH" LISTED_PR="${LISTED_PR:-}" \
        GH_LOG="$3.gh" RUNNER_TEMP="$3.temp" GITHUB_OUTPUT="$3.output" ${vars[@]+"${vars[@]}"} \
        bash -e -c "$script" 2>&1)
}

# `sync_fixture DIR` makes the repositories of a sync in DIR. origin.git is what every job checks out, and
# moved.git the same with one commit more, which taken.git has on the branch of the sync. The file pushed
# in taken.git names each change of a branch there. shut.git is taken.git, but takes no new branch, and
# stuck.git gives up no branch but the one that it has. `bumped` is the checkout of a build job that has changed what a
# sync can change: a submodule's commit, and under src/ a file of each kind, one of them unmerged after a
# patch that collides. It has changed as well what the sync does not name. `unchanged` is the same
# checkout as it was before. The file `tree` names the tree that a commit of vendor/sub and src gives.
sync_fixture() (
    set -e
    export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 GIT_ALLOW_PROTOCOL=file
    commit() { git -C "$1" -c user.email=t@t -c user.name=t commit -q --allow-empty -m planted; }
    cd "$1"
    git init -q upstream
    commit upstream
    git init -q bumped
    cd bumped
    git checkout -q -b main
    git clone -q ../upstream vendor/sub
    mkdir src
    echo text | tee src/edited src/deleted src/script outside > src/kept
    printf 'one\ntwo\nthree\n' > src/merged
    printf 'a\000b' > src/binary
    git add . 2> /dev/null
    commit .
    git clone -q --bare . ../origin.git
    cp -R . ../unchanged
    git clone -q ../origin.git ../moved
    echo moved > ../moved/outside
    git -C ../moved add outside
    commit ../moved
    git clone -q --bare ../moved ../moved.git
    cp -R ../origin.git ../taken.git
    git -C ../moved push -q ../taken.git "HEAD:refs/heads/$SYNC_BRANCH"
    printf '#!/bin/sh\ncat >> pushed\n' > ../taken.git/hooks/post-receive
    chmod +x ../taken.git/hooks/post-receive
    cp -R ../taken.git ../shut.git
    printf "#!/bin/sh\n[ \$2 != %040d ]\n" 0 > ../shut.git/hooks/update
    cp -R ../taken.git ../stuck.git
    printf "#!/bin/sh\n[ \$3 != %040d ] || [ \$2 = %s ]\n" 0 "$(git -C ../moved rev-parse HEAD)" \
        > ../stuck.git/hooks/update
    chmod +x ../shut.git/hooks/update ../stuck.git/hooks/update

    commit ../upstream
    git -C vendor/sub fetch -q origin HEAD
    git -C vendor/sub checkout -q FETCH_HEAD
    echo edited >> src/edited
    rm src/deleted
    chmod +x src/script
    printf 'a\000c\377' > src/binary
    mkdir "src/new directory"
    printf 'carriage\r\nno newline' > "src/new directory/added"
    : > src/empty
    ln -s edited src/link
    printf 'one\nours\nthree\n' > src/merged
    git diff src/merged > ../ours.patch
    printf 'one\nupstream\nthree\n' > src/merged
    git add src/merged
    if git apply --3way ../ours.patch 2> /dev/null; then exit 1; fi
    [ -n "$(git ls-files -u src/merged)" ]
    echo built | tee -a outside > untracked
    cp -R . ../staged
    git -C ../staged add vendor/sub src
    git -C ../staged write-tree > ../tree
)

# `propose TAIL BUILD DIR ORIGIN` runs the tail on the change that BUILD has written, in the clone DIR of a
# copy of ORIGIN, a path from $SYNC_RUN. The second step runs when the first says that it has committed.
propose() {
    (cd "$SYNC_RUN" && cp -R "$4" "$3.git")
    git clone -q --depth 1 "file://$3.git" "$3"
    cp -R "$2.temp" "$3.temp"
    run_step "$1" "Commit the change" "$3" || return 1
    ! grep -qx committed=true "$3.output" || run_step "$1" "Push the branch and open the PR" "$3"
}
call_faults() {
    local run pr force want n script line
    run=$(mktemp -d "$SYNC_RUN/run.XXXXXX")
    for n in 1 2 3; do
        script=$(run_block "$1" "$n")
        [[ -n "$script" && "$script" != *"\${{"* ]] || echo "script $n takes a value from elsewhere than env"
    done
    for line in "          name: sync-change" "          path: \${{ runner.temp }}/sync-change"; do
        grep -qxF -- "$line" <<< "$(step "$1" "Download the change")" || echo "does not download: $line"
    done
    [ "$(uncommented "$1" | awk '/^jobs:/ { f = 1; next } f && /^  [^ ]/ { print $1 } f && /^    if:/')" = tail: ] \
        || echo "skips a job in one of its two calls, and with it the jobs of a sync that wait for the call"
    [ "$(job "$1" tail | sed -nE 's/^ +(- name|if): //p')" = "\
Check whether this target was already proposed
\${{ !inputs.propose }}
Checkout
inputs.propose
Download the change
inputs.propose
Commit the change
inputs.propose
Push the branch and open the PR
steps.commit.outputs.committed == 'true'" ] || echo "takes a step that its call does not ask for, or leaves one out"
    [ "$(uncommented "$1" | grep -E '^ +(value|proceed): ')" = "\
        value: \${{ jobs.tail.outputs.proceed }}
      proceed: \${{ steps.dedup.outputs.proceed }}" ] || echo "does not hand on what the dedup says"
    [ "$(uncommented "$1" | grep -A 3 '^      propose:$' | sed -n 's/^ *default: //p')" = false ] \
        || echo "proposes without being asked"

    mkdir "$run/dedup"
    while IFS='|' read -r pr force want; do
        : > "$run/dedup.output"
        LISTED_PR=$pr FORCED=$force run_step "$1" "Check whether this target was already proposed" "$run/dedup" > /dev/null
        [ "$(cat "$run/dedup.output")" = "proceed=$want" ] \
            || echo "with ${pr:-no PR} for the branch and force $force the dedup says: $(cat "$run/dedup.output")"
    done <<'EOF'
|false|true
77 CLOSED|false|false
77 CLOSED|true|true
EOF
    : > "$run/dedup.output"
    ! LISTED_PR=unreachable run_step "$1" "Check whether this target was already proposed" "$run/dedup" > /dev/null \
        && [ ! -s "$run/dedup.output" ] || echo "a lookup that fails does not end the job"
}
change_faults() {
    local tail=$TAIL action=$HANDOVER run dir
    case "$1" in *action.yml) action=$1 ;; *) tail=$1 ;; esac
    run=$(mktemp -d "$SYNC_RUN/run.XXXXXX")
    for dir in bumped unchanged; do
        cp -R "$SYNC_RUN/$dir" "$run/$dir"
        mkdir "$run/$dir.temp"
        echo "The body" > "$run/$dir.temp/pr-body.md"
        run_step "$action" "Write the change" "$run/$dir" > /dev/null || echo "the change of a build is not written: $dir"
    done
    PR_TOKEN=planted-token propose "$tail" "$run/bumped" "$run/proposed" origin.git > "$run/log" \
        || echo "a change is not proposed: $(tail -1 "$run/log")"
    [ "$(git -C "$run/proposed.git" log -1 --format='%an, %T, %P, %s' "$SYNC_BRANCH" 2>&1)" \
        = "github-actions[bot], $(cat "$SYNC_RUN/tree"), $(git -C "$run/proposed.git" rev-parse main), $SYNC_MESSAGE" ] \
        || echo "what is pushed is not one commit of the change on the commit the build had"
    [ "$(cat "$run/proposed.gh" 2> /dev/null)" = "with planted-token for $(git -C "$run/proposed" rev-parse HEAD)
--title $SYNC_TITLE
--body-file The body
--base main
--head $SYNC_BRANCH" ] || echo "the PR is not the one asked for, opened on the pushed branch"

    ! PR_TOKEN="" propose "$tail" "$run/bumped" "$run/tokenless" origin.git > "$run/log" \
        && grep -q SYNC_PR_TOKEN "$run/log" || echo "without SYNC_PR_TOKEN the run does not fail by that name"
    ! PR_TOKEN=planted-token propose "$tail" "$run/bumped" "$run/other-base" moved.git > /dev/null \
        || echo "a change goes on another commit than the build had"
    PR_TOKEN=planted-token propose "$tail" "$run/unchanged" "$run/nothing" origin.git > /dev/null \
        || echo "a run with nothing to commit fails"
    ! PR_TOKEN=refused propose "$tail" "$run/bumped" "$run/refused" origin.git > /dev/null \
        || echo "a run whose PR is refused does not fail"
    ! PR_TOKEN=planted-token propose "$tail" "$run/bumped" "$run/taken" taken.git > /dev/null && [ ! -e "$run/taken.gh" ] \
        && [ "$(git -C "$run/taken.git" rev-parse "$SYNC_BRANCH")" = "$(git -C "$SYNC_RUN/moved.git" rev-parse main)" ] \
        || echo "a rejected push does not end the run and leave the branch on origin as it was"
    for dir in tokenless other-base nothing refused; do
        [ "$(git -C "$run/$dir.git" for-each-ref --format='%(refname)')" = refs/heads/main ] && [ ! -e "$run/$dir.gh" ] \
            || echo "a branch is pushed or a PR opened: $dir"
    done
}
# `force_faults FILE` prints what the tail does otherwise than below in a forced run, and in one that has to
# stop, FILE being a copy of the tail.
force_faults() {
    local run dir earlier head none state forced token origin meanwhile stands says
    run=$(mktemp -d "$SYNC_RUN/run.XXXXXX")
    cp -R "$SYNC_RUN/bumped" "$run/bumped"
    mkdir "$run/bumped.temp"
    echo "The body" > "$run/bumped.temp/pr-body.md"
    run_step "$HANDOVER" "Write the change" "$run/bumped" > /dev/null

    # A forced run takes the branch of an earlier proposal off origin and closes a PR of it that is open, also
    # one that is left without its branch. The PR of a fork stays. What it pushes then is a branch of its own.
    # One that somebody else has deleted by then is no fault. Where the run cannot propose, the earlier branch
    # stays.
    earlier=$(git -C "$SYNC_RUN/moved.git" rev-parse main)
    none=$(printf '%040d' 0)
    for state in bin moving; do
        dir=$run/forced-$state
        FORCED=true PR_TOKEN=planted-token STEP_BIN=$SYNC_RUN/$state MEANWHILE="push origin :$SYNC_BRANCH" OPEN_PR=79 \
            propose "$1" "$run/bumped" "$dir" taken.git > "$run/log" \
            || echo "a forced run proposes nothing over an earlier branch: $(tail -1 "$run/log")"
        head=$(git -C "$dir" rev-parse HEAD)
        [ "$(cut -d ' ' -f 1,2 "$dir.git/pushed" 2> /dev/null)" = "$earlier $none"$'\n'"$none $head" ] \
            && [ "$(head -1 "$dir.gh" 2> /dev/null)" = "with planted-token for $head" ] \
            || echo "a forced run does not put its branch and its PR in the place of the earlier ones"
        [ "$(cat "$dir.gh.closed" 2>&1)" = "79 with planted-token" ] \
            || echo "a forced run does not close the open PR of the branch, and that alone"
    done
    ! FORCED=true PR_TOKEN="" propose "$1" "$run/bumped" "$run/forced-tokenless" taken.git > /dev/null \
        && [ ! -e "$run/forced-tokenless.git/pushed" ] || echo "a forced run deletes a branch and cannot open a PR"
    FORCED=true PR_TOKEN=planted-token propose "$1" "$run/bumped" "$run/forced-first" origin.git > /dev/null \
        && [ -e "$run/forced-first.gh" ] || echo "a forced run proposes nothing without an earlier branch"
    FORCED=true PR_TOKEN=planted-token OPEN_PR=79 propose "$1" "$run/bumped" "$run/forced-left" origin.git > /dev/null \
        && [ -e "$run/forced-left.gh" ] || echo "a forced run proposes nothing over an open PR that has no branch"

    # A run that has to stop says where the branch stands there by then, and that
    # it takes force to go on: a branch in the way rejects the next push, and the dedup takes the PR that was
    # closed with an earlier branch for a declined version. In the last row origin does not answer any more.
    while IFS='|' read -r state forced token origin meanwhile stands; do
        ! FORCED=$forced PR_TOKEN=$token STEP_BIN=$SYNC_RUN/moving MEANWHILE=$meanwhile OPEN_PR=79 \
            propose "$1" "$run/bumped" "$run/$state" "$origin" > "$run/log" || echo "a run ends well: $state"
        case "$stands" in
            earlier | unknown) head=$earlier ;;
            base) head=$(git -C "$run/$state.git" rev-parse main) ;;
            own) head=$(git -C "$run/$state" rev-parse HEAD) ;;
            none) head="" ;;
        esac
        [ "$(git -C "$run/$state.git" rev-parse --verify --quiet "refs/heads/$SYNC_BRANCH")" = "$head" ] \
            && [ ! -e "$run/$state.gh" ] || echo "a run leaves another branch on origin, or a PR: $state"
        case "$stands" in
            unknown) says="does not say what it has as $SYNC_BRANCH" ;;
            none) says="no branch $SYNC_BRANCH" ;;
            *) says="$SYNC_BRANCH stands at $head" ;;
        esac
        [[ "$(grep '^::error::' "$run/log")" == *"$says"*" with force."* ]] \
            || echo "a run does not say what origin has and that it takes force: $state: $(grep '^::error::' "$run/log")"
        [ "$state" != unclosed ] || grep -q '^::error::The PR 79 .*could not be closed' "$run/log" \
            || echo "a run goes on past a PR that it cannot close"
    done <<EOF
rejected|false|planted-token|taken.git||earlier
refused|false|refused|origin.git||none
moved|true|planted-token|taken.git|push -f origin HEAD~1:$SYNC_BRANCH|base
unpushed|true|planted-token|shut.git||none
unopened|true|refused|taken.git||none
stuck|true|refused|stuck.git||own
unlisted|true|blind|taken.git||earlier
unclosed|true|unclosing|taken.git||none
unanswered|true|planted-token|taken.git|remote set-url origin nowhere|unknown
EOF
}
none_of "the tail lets a version through that no PR has proposed yet, or that a forced run proposes again" \
    "the tail does not take a call as a sync makes it" "$(call_faults "$TAIL")"
finds call_faults reusable-sync-tail "a job that one of the calls skips" "skips a job" \
    -e 's/^    runs-on: .*/    if: inputs.propose/'
finds call_faults reusable-sync-tail "a push with no commit behind it" "its call does not ask for" \
    -e '/if: steps\.commit\.outputs/d'
finds call_faults reusable-sync-tail "a dedup that reads null as a PR" "with no PR for the branch and force false" \
    -e 's/ \| select\(\.\)//'
finds call_faults reusable-sync-tail "a dedup of open PRs alone" "with 77 CLOSED for the branch and force false" \
    -e 's/--state all/--state open/'
finds call_faults reusable-sync-tail "a dedup with no force" "with 77 CLOSED for the branch and force true" \
    -e 's/"[$]FORCE" = "true"/"" = true/'
finds call_faults reusable-sync-tail "a word of its own to the sync" "does not hand on what the dedup says" \
    -e "s/^( +value:).*/\1 'true'/"
finds call_faults reusable-sync-tail "an output the dedup does not set" "does not hand on what the dedup says" \
    -e 's/steps\.dedup\.outputs\.proceed/steps.dedup.outputs.go/'
finds call_faults reusable-sync-tail "a call that proposes unasked" "proposes without being asked" \
    -e '/^      propose:/,/default:/s/false/true/'
finds call_faults reusable-sync-tail "a title inside the script" "from elsewhere than env" \
    -e 's/--title "[$]TITLE"/--title "\$\{\{ inputs.title }}"/'
sync_fixture "$SYNC_RUN" > "$SYNC_RUN/log" 2>&1; rc=$?
if [ "$rc" -ne 0 ]; then
    bad "no throwaway repositories for the tail: what it does with a change is untested" "$(tail -1 "$SYNC_RUN/log")"
else
    none_of "the tail commits the change of a build whole, pushes it and opens its PR, or does none of it" \
        "the tail does not do with a change what a sync asks of it" "$(change_faults "$TAIL")"
    finds change_faults reusable-sync-tail "a push that does not wait for the token" "opened: tokenless" -e 's/exit 1$/true/'
    finds change_faults reusable-sync-tail "a commit of a tree the build did not stage" "opened: other-base" \
        -e 's/!= "[$]TREE"/= ""/'
    finds change_faults reusable-sync-tail "a commit of nothing" "with nothing to commit fails" -e 's/\{tree\}/{commit}/'
    finds change_faults reusable-sync-tail "a branch left behind by a refused PR" "opened: refused" \
        -e '/rev-parse HEAD[)]" --delete/d'
    finds change_faults reusable-sync-tail "a rejected push that takes the branch away" "a rejected push does not end" \
        -e 's/^( +)(git push origin) ("[$]BRANCH") [|][|] .*/\1\2 \3 || \2 --delete \3/'
    if ! command -v jq > /dev/null 2>&1; then
        skip "a forced run over an earlier proposal" "jq is not on PATH"
    else
        none_of "a forced run replaces the branch of an earlier proposal, and one that has to stop says what origin has" \
            "a forced run does not replace an earlier proposal, or one that stops does not say what origin has" \
            "$(force_faults "$TAIL")"
        finds force_faults reusable-sync-tail "a forced run that pushes over the earlier branch" "in the place of the earlier" \
            -e 's/--force-with-lease="[$]BRANCH:[$][{]EARLIER[^ ]* --delete/--force/'
        finds force_faults reusable-sync-tail "a forced run that leaves the open PR to GitHub" \
            "over an open PR that has no branch" -e 's/gh pr close "[$]PR"/true/'
        finds force_faults reusable-sync-tail "a forced run that goes on past a PR it cannot close" "past a PR that it cannot" \
            -e 's/(gh pr close "[$]PR") [|][|] .*/\1 || true/'
        finds force_faults reusable-sync-tail "a forced run that closes the PR of a fork" "and that alone" \
            -e 's/select[(][.]isCrossRepository [|] not[)] [|] //'
    fi
    finds change_faults "$HANDOVER" "a patch without its binary files" "a change is not proposed" -e 's/ --binary//'
    finds change_faults "$HANDOVER" "a commit of every file in the tree" "not one commit of the change" -e 's/-- [$]PATHS/-A/'
fi

log_blue "── a sync names the patches that did not apply ─────────────"
# The syncs of the two forks, and the route that applies the patches for them, on a throwaway repository.
# `forks_fixture` makes it in $FORKS, where `with_forks COMMAND...` leads every address of GitHub.
#
# upstream is the upstream of every submodule. In the folder of each fork it has the files one to six,
# whose text is a line of its own, a code fence, an annotation, a line e and some lines more, the file
# unwanted, and two that no patch is for: plain beside them, and a manifest at the top of the source. Its
# versions:
#     v1.0.0  the one that the patches were cut against, and the pin
#     v1.1.0  a line near e differs in three and four, and so does the manifest. plain is gone, and two new
#             folders have a file each, one of them at the top, under a name that .gitignore hides
#     v1.1.1  one has our change
#     v1.2.0  one is as before, the line e itself differs in two as well, and five is gone
#     v1.3.0  all but one have two thousand lines in place of e, and five a line of 3000 backticks too. 100
#             files are new, with names of 200 characters
# repo has the scripts of this repository, its .gitignore and its catalogue, the pins of the submodules, a
# Gradle, and the forks, whose patches make the line e OURS: 0001-one in one, 0002-two in two and three,
# 0003-four in four, beside a file that it adds and unwanted, which it leaves out, and 0004-five in five and
# six. No commit of repo has a file that a patch names as upstream has it, and its openWakeWord submodule
# stands at the pin.
#
# The Gradle prints what it is asked for. With STUB_GRADLE=fail it then fails as a native build does, and
# prints a log longer than a PR may quote, the last line of it to stderr.
scratch FORKS
WAKEWORD=core/wakeword/src/main/kotlin/com/rementia
PPOCR=vendor/ppocr-sdk/src/main/java/com/paddle
with_forks() {
    GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 GIT_ALLOW_PROTOCOL="file" GIT_CONFIG_COUNT=1 \
        GIT_CONFIG_KEY_0="url.file://$FORKS/.insteadOf" GIT_CONFIG_VALUE_0=https://github.com/ "$@"
}
forks_fixture() (
    set -e
    git() { with_forks command git "$@"; }
    commit() { git -C "$1" -c user.email=t@t -c user.name=t commit -qm planted; }
    text() { printf '%s\n' "${dir##*/} $file" '```' @Keep; cat; printf '%s\n' f g h; }
    lines() {
        seq -f 'line %g of upstream' 1 200
        [ "$file" != five ] || printf '%3000s\n' "" | tr ' ' '`'
        seq -f 'line %g of upstream' 201 2000
    }
    cd "$FORKS"
    git init -q upstream
    git -C upstream config uploadpack.allowFilter true
    git -C upstream config uploadpack.allowAnySHA1InWant true
    : > upstream/CMakeLists.txt
    while read -r _ url; do
        mkdir -p "$(dirname "${url#https://github.com/}")"
        ln -s ../upstream "${url#https://github.com/}"
    done < <(git config -f "$VOX_ROOT/.gitmodules" --get-regexp '\.url$')
    for version in v1.0.0 v1.1.0 v1.1.1 v1.2.0 v1.3.0; do
        for dir in "deploy/ppocr-android/${PPOCR#vendor/}" "${WAKEWORD#core/}"; do
            mkdir -p "upstream/$dir"
            cd "upstream/$dir"
            for file in one two three four five six; do
                case "$version $file" in
                    v1.0.0* | "v1.2.0 one") echo e | text > "$file" ;;
                    "v1.1.1 one") echo OURS | text > "$file" ;;
                    "v1.1.0 three" | "v1.1.0 four") echo e | text | sed s/g/UPSTREAM/ > "$file" ;;
                    "v1.2.0 two") echo THEIRS | text > "$file" ;;
                    "v1.2.0 five") rm "$file" ;;
                    "v1.3.0 one") ;;
                    v1.3.0*) lines | text > "$file" ;;
                esac
            done
            case "$version" in
                v1.0.0)
                    echo "$version" | tee plain > ../../../AndroidManifest.xml
                    echo unwanted > unwanted ;;
                v1.1.0)
                    rm plain
                    mkdir -p deeper "../../../assets/new folder"
                    echo "$version" | tee ../../../AndroidManifest.xml deeper/seven \
                        > "../../../assets/new folder/model.bin" ;;
                v1.3.0) seq -f "%0200.0f" 1 100 | xargs touch ;;
            esac
            cd "$FORKS"
        done
        git -C upstream add -A
        commit upstream
        git -C upstream tag --no-sign "$version"
    done

    git init -q repo
    mkdir -p repo/scripts/lib
    cp "$VOX_ROOT/scripts/vox" "$VOX_ROOT"/scripts/*patch*.sh repo/scripts/
    cp "$VOX_ROOT"/scripts/check_{upstream,openwakeword_version,ppocr_sdk_version}.sh repo/scripts/
    cp "$VOX_ROOT"/scripts/lib/*.sh repo/scripts/lib/
    cp "$VOX_ROOT/.gitmodules" repo/
    cp "$VOX_ROOT"/scripts/{revendor_fork,run_sync_build,check_whisper,check_whisper_version,check_llama}.sh repo/scripts/
    mkdir repo/gradle
    cp "$VOX_ROOT/gradle/libs.versions.toml" repo/gradle/
    cp "$VOX_ROOT/.gitignore" repo/
    cat > repo/gradlew <<'EOF'
#!/bin/bash
echo "Gradle runs $*"
[ "$STUB_GRADLE" != interrupt ] || { trap '' INT; kill -s INT 0; exit 130; }
[ "$STUB_GRADLE" != killed ] || kill -s KILL $$
[ "$STUB_GRADLE" = fail ] || exit 0
case "$*" in *:assembleDebug*)
    for engine in whisper llama; do VOX_NDK=/nowhere bash "scripts/check_$engine.sh" < /dev/null; done ;;
esac
seq -f 'line %g of the log' 1 2000
printf '%s\n' '```' @Keep
echo 'BUILD FAILED' >&2
exit 1
EOF
    for dir in "$PPOCR" "$WAKEWORD"; do
        patches=repo/${dir%%/src/*}/patches
        mkdir -p "$patches" "repo/$dir"
        while read -r name files; do
            for file in $files; do
                echo e | text > pristine
                echo OURS | text > "repo/$dir/$file"
                vox_patch_diff pristine "repo/$dir/$file" "$dir/$file"
            done > "$patches/$name.patch"
        done <<< $'0001-one one\n0002-two two three\n0003-four four\n0004-five five six'
        echo OURS > "repo/$dir/added"
        echo unwanted > pristine
        {
            vox_patch_diff /dev/null "repo/$dir/added" "$dir/added"
            vox_patch_diff pristine /dev/null "$dir/unwanted"
        } >> "$patches/0003-four.patch"
        echo v1.0.0 | tee "repo/$dir/plain" > "repo/$dir/../../../AndroidManifest.xml"
    done
    git -C repo add -A
    while read -r _ dir; do
        git -C repo update-index --add --cacheinfo "160000,$(git -C upstream rev-parse v1.0.0),$dir"
    done < <(git config -f "$VOX_ROOT/.gitmodules" --get-regexp '\.path$')
    commit repo
    git -C repo submodule --quiet update --init vendor/openwakeword-android-kt
    git clone -q --bare repo origin.git
)

# `sync_steps FILE VERSION DIR [STEP...]` runs steps of the build job of the sync FILE as run_step does, in
# their order, and without a STEP each of them that has a script or writes the change. VERSION is the newest
# one upstream. DIR is a copy of repo that the first call makes, DIR.yml the job as that run has it, and
# DIR.log takes what the steps print. A step is left out when its `if:` compares an output with another
# value than it has. In DIR.known stands what an expression can name: the version check's outputs and
# those of the steps before. Any other expression is empty, as on a runner.
#
# `filled KNOWN` prints its input with the value that KNOWN has in the place of each expression.
filled() {
    awk -v known="$1" '
        BEGIN {
            while ((getline line < known) > 0) value[substr(line, 1, index(line, "=") - 1)] = substr(line, index(line, "=") + 1)
        }
        {
            out = ""
            while (match($0, /[$][{][{] [^}]* [}][}]/)) {
                n = split(substr($0, RSTART + 4, RLENGTH - 7), name, / [|][|] /)
                text = ""
                for (i = 1; i <= n && text == ""; i++) text = value[name[i]]
                out = out substr($0, 1, RSTART - 1) text
                $0 = substr($0, RSTART + RLENGTH)
            }
            print out $0
        }'
}
sync_steps() {
    local file=$1 version=$2 dir=$3 step text cond id seen
    shift 3
    [ -d "$dir" ] || cp -R "$FORKS/repo" "$dir"
    if [ ! -e "$dir.known" ]; then
        printf 'needs.versions.outputs.%s\n' "latest_tag=$version" "latest=$version" current_tag=v1.0.0 current=v1.0.0 \
            "latest_sha=$(git -C "$FORKS/upstream" rev-parse "$version")" \
            "current_sha=$(git -C "$FORKS/upstream" rev-parse v1.0.0)" "branch=$SYNC_BRANCH" > "$dir.known"
        : > "$dir.output"
    fi
    if [ $# -eq 0 ]; then
        while IFS= read -r step; do set -- "$@" "$step"; done < <(job "$file" build | sed -n 's/^ *- name: //p')
    fi
    for step in "$@"; do
        job "$file" build | filled "$dir.known" > "$dir.yml"
        text=$(step "$dir.yml" "$step")
        cond=$(sed -n "s/^ *if: \(.*\) == '\(.*\)'$/\1=\2/p" <<< "$text")
        [ -z "$cond" ] || grep -qxF -- "$cond" "$dir.known" || continue
        seen=$(grep -c '' "$dir.output")
        case "$text" in
            *"uses: ./.github/actions/write-sync-change"*)
                SYNC_PATHS=$(sed -n 's/^ *paths: //p' <<< "$text") run_step "$HANDOVER" "Write the change" "$dir" ;;
            *" run: "*) GITHUB_WORKSPACE=$dir with_forks run_step "$dir.yml" "$step" "$dir" ;;
        esac >> "$dir.log" || { echo "the job ends at the step '$step'" >> "$dir.log"; return 1; }
        id=$(sed -n 's/^ *id: //p' <<< "$text")
        tail -n "+$((seen + 1))" "$dir.output" | sed "s/^/steps.$id.outputs./" >> "$dir.known"
    done
}
# `sync_tail FILE DIR` runs the tail on the change that sync_steps has left in DIR, with what the sync FILE
# hands to it, in the clone DIR.proposed of a repository that has repo.
sync_tail() {
    local handed
    handed=$(job "$1" build | filled "$2.known" | sed -n 's/^      \([a-z_]*\): /needs.build.outputs.\1=/p')
    echo "$handed" >> "$2.known"
    handed=$(job "$1" propose | filled "$2.known" | sed -n 's/^      \([a-z-]*\): "*\([^"]*\)"*$/\1=\2/p')
    SYNC_TITLE=$(sed -n 's/^title=//p' <<< "$handed") SYNC_MESSAGE=$(sed -n 's/^commit-message=//p' <<< "$handed") \
        PR_TOKEN=planted-token propose "$TAIL" "$2" "$2.proposed" "$FORKS/origin.git"
}
# `markdown FILE text|code` prints what a Markdown reader takes for text, or for code: a line of three
# backticks or more opens a code block, and the next line of as many or more, and nothing else, ends it.
markdown() {
    awk -v want="$2" '
        { line = $0; sub(/^ ? ? ?/, "", line); run = match(line, /^`+/) ? RLENGTH : 0 }
        open && run >= open && line ~ /^`+ *$/ { open = 0; next }
        !open && run >= 3 { open = run; next }
        (open > 0) == (want == "code")
        END { if (open) print "a code block is left open" }' "$1"
}

# `patch_faults FILE` prints what the sync FILE of a fork does otherwise than this, in two runs. In the first
# each patch merges, two of them beside a change near ours, and the PR speaks of all. It names each file that
# upstream has added or removed, and says that nothing is left to do by hand. What the tail commits is
# upstream and our patches, as `vox patches verify` finds in a clone of it. The second starts from that
# clone, as on a runner, and two of the patches do not apply. The PR names these alone, each with its
# outcome, its files and its reject output, which stands in a file of its own as well. The patches stay as
# they are, since the files have conflict markers in them. A body step that has nothing to name them with
# fails, and so does an apply step without the route.
WAKEWORD_BUMP="Bump submodule + re-vendor sources"
patch_faults() {
    local run body rejects upstream module=wakeword dir=$WAKEWORD apply="Apply local patches"
    case "$1" in *ppocr*) module=ppocr-sdk dir=$PPOCR apply="Re-apply our patches" ;; esac
    IFS=: read -r _ upstream _ <<< "$(vox_fork "$module")"
    run=$(mktemp -d "$FORKS/run.XXXXXX")
    { sync_steps "$1" v1.1.0 "$run/first" && sync_tail "$1" "$run/first" >> "$run/first.log"; } \
        || { echo "the first sync fails: $(tail -1 "$run/first.log")"; return; }
    body=$run/first.temp/pr-body.md
    grep -qx status=clean "$run/first.output" || echo "a change near ours does not merge"
    grep -qF "${dir%%/src/*}/patches/" "$body" && ! grep -qE '[0-9]{4}-' "$body" \
        || echo "the PR of a clean apply speaks of one patch, or of none"
    grep -q 'nothing left to hand-merge' "$body" || echo "the PR of a clean apply does not say that nothing is left to do"
    [ "$(markdown "$body" code)" = "\
+ ${dir%/*/*/*}/assets/new folder/model.bin
+ $dir/deeper/seven
- $dir/plain" ] || echo "the PR names as added or removed: $(markdown "$body" code | tr '\n' ' ')"
    # The clone that the PP-OCR sync makes holds the files of its checkout and those that are read out of
    # it. So it lacks the six of the other fork, and it had no merge base before that was read.
    [ "$module" = wakeword ] || [ "$(git -C "$run/first/vendor/paddleocr-upstream" rev-list --objects \
        --missing=print HEAD:wakeword | grep -c '^?')" -eq 6 ] || echo "the clone holds more than its checkout"

    echo steps.build.outputs.status=fail >> "$run/first.known"
    echo planted > "$run/first.temp/build/section.md"
    sync_steps "$1" v1.1.0 "$run/first" "Prepare PR body" && [ "$(tail -2 "$body" | tr -d '\n')" = planted ] \
        || echo "the PR of a build that failed says more of the patches than that they apply, or there is none"

    [ "$(job "$1" build | grep -c '^ *fetch-depth: 0$')" -eq 1 ] || echo "the job checks out no older pin"
    with_forks git clone -q --branch "$SYNC_BRANCH" "file://$run/first.proposed.git" "$run/next"
    with_forks git -C "$run/next" submodule --quiet update --init "$upstream"
    with_forks "$run/next/scripts/vox" patches verify "$module" > "$run/verify" 2>&1 \
        || echo "the commit is not upstream and our patches: $(grep -o '❌.*' "$run/verify" | tr '\n' ' ')"
    sync_steps "$1" v1.2.0 "$run/next" || { echo "the next sync fails: $(tail -1 "$run/next.log")"; return; }
    body=$run/next.temp/pr-body.md
    rejects=$run/next.temp/patch-rejects
    grep -qx status=conflict "$run/next.output" || echo "a collision is no conflict to the steps that follow"
    [ "$(cd "$rejects" 2> /dev/null && printf '%s ' *.rej)" = "0002-two.patch.rej 0004-five.patch.rej " ] \
        || echo "the reject files are not those of the two patches"
    [ "$(markdown "$body" text | sed -n '/Manual merge/,$p' | grep .)" = "\
**⚠️ Manual merge needed** — 2 of the 4 patches under \`${dir%%/src/*}/patches/\` did not apply cleanly. Everything else is merged.
\`0002-two.patch\`: conflict. These files have conflict markers (\"ours\" is upstream, \"theirs\" is the patch):
- \`$dir/two\`
\`0004-five.patch\`: failed. git applies a patch whole or not at all, so all of its files lack our change:
- \`$dir/five\`
- \`$dir/six\`
After resolving, regenerate the patches with \`./scripts/vox patches regen $module\`." ] \
        || echo "the PR says: $(markdown "$body" text | sed -n '/Manual merge/,$p' | tr '\n' ' ')"
    [ "$(markdown "$body" code)" = "- $dir/five
$(cat "$rejects"/*.rej 2> /dev/null)" ] \
        && [ "$(grep -cE '^[ +]{2}(<<<<<<< ours|THEIRS|OURS|>>>>>>> theirs)$' "$body")" -eq 4 ] \
        && grep -q "^error: $dir/five: " "$body" || echo "the PR does not quote what was rejected"
    [ -z "$(git -C "$run/next" status --porcelain "${dir%%/src/*}/patches")" ] \
        || echo "a patch is cut out of files with conflict markers in them"
    # Of the refused patch git says that six was patched, which is not so in the tree.
    [ "$(grep -c "^Applied patch to '$dir/t" "$body")" -eq 2 ] && ! grep -q "^Applied patch to '$dir/six" "$body" \
        || echo "the PR quotes git on a file that it has not patched, or not on one that it has"

    rm -f "$rejects/section.md" "$run/first/scripts/apply_vendored_patches.sh"
    ! run_step "$run/next.yml" "Prepare PR body" "$run/next" > /dev/null \
        || echo "a PR asks for a manual merge and names no patch"
    ! run_step "$run/first.yml" "$apply" "$run/first" > /dev/null \
        && [ "$(grep -c '^status=' "$run/first.output")" -eq 2 ] || echo "the sync goes on without the route"
}

# `build_faults FILE` prints what the sync FILE does otherwise than this. A version that does not build is
# proposed like any other. The title and the body of its PR say that the build failed, with the status that
# gradlew gave, and of nothing that it works or what is to blame. The body asks for the repair ahead of any
# check, and quotes the end of the log, which the log of the job has whole. For a version that builds the PR
# says none of it. The whisper and the llama sync name the check that the runtime needs in both. The version
# is one that has 0001-one of the forks, so that this patch cannot be cut anew. That does not keep the PR
# back: it names the patch and what to do, whether the version builds or not, and with that done the fork is
# upstream and our patches again.
build_faults() {
    local name run dir step body text code count path module patch check=""
    name=$(basename "$1" .yml)
    run=$(mktemp -d "$FORKS/run.XXXXXX")
    case "$name" in
        sync-whisper) check="a transcription on \`emulator-5554\` with the debug APK" ;;
        sync-llama) check="the intent check on the maintainer's phone with a release install" ;;
    esac

    # No step is called none, so the call only makes the folder. The steps for the PR then find a build that passed.
    sync_steps "$1" v1.1.1 "$run/built" none
    printf 'steps.%s\n' apply.outputs.status=clean build.outputs.status=pass >> "$run/built.known"
    mkdir "$run/built.temp"
    : | tee "$run/built.temp/taken-over.md" > "$run/built.temp/file-set.md"
    while IFS= read -r step; do sync_steps "$1" v1.1.1 "$run/built" "$step"; done \
        < <(job "$1" build | sed -n 's/^ *- name: \(.* PR .*\)/\1/p')
    body=$run/built.temp/pr-body.md
    grep -qF -- "$check" "$body" || echo "the PR asks for: $(grep -o '1\. .*' "$body")"
    ! grep -E 'build failed|⚠️|repair' "$run/built.known" "$body" || echo "a build that passes is said to have failed"

    dir=$run/failed
    { STUB_GRADLE=fail sync_steps "$1" v1.1.1 "$dir" && sync_tail "$1" "$dir" >> "$dir.log" \
        && [ -e "$dir.proposed.gh" ]; } \
        || { echo "no PR for a version that does not build: $(tail -1 "$dir.log")"; return; }
    [[ "$(sed -n 's/^--title //p' "$dir.proposed.gh")" == *" build failed" ]] \
        || echo "the title is: $(sed -n 's/^--title //p' "$dir.proposed.gh")"
    body=$dir.temp/pr-body.md
    text=$(markdown "$body" text)
    grep -q '^\*\*⚠️ .*build.* failed\.*\*\*' <<< "$text" && [[ "$text" == *"exit status 1."* ]] \
        && ! grep -iE 'compiles|compile cleanly|tests pass|✅|broke' <<< "$text" \
        || echo "the body does not say that the build failed, or not how, or says what works or what is to blame"
    [ -z "$check" ] || [[ "$text" == *"repair it on this branch first"*"$check"* ]] || echo "the body does not ask for the repair first"
    code=$(markdown "$body" code | grep -v '^[+-] ')
    count=$(grep -c '' <<< "$code")
    [ "$count" -gt 500 ] && [[ "$code" == *$'\nBUILD FAILED' ]] \
        && [ "$code" = "$(tail -n "$count" "$dir.temp/build/build.log")" ] \
        && [[ "$text" == *"The last $count of $(grep -c '' "$dir.temp/build/build.log") lines."* ]] \
        && [[ "$text" != *@* ]] && [ "$(wc -c < "$body")" -lt 20000 ] \
        || echo "the body does not quote the end of the log, or more than its share"
    [ "$(grep -c '^line .* of the log$' "$dir.log")" -eq 2000 ] || echo "the log of the job does not have that of the build"
    grep -qx steps.build.outputs.status=fail "$dir.known" || echo "the build has no outcome for the steps after it"
    [ "$(grep '^Gradle runs ' "$dir.log")" = "Gradle runs $(gradle_call "$name")" ] \
        || echo "what it asks for is: $(grep '^Gradle runs ' "$dir.log")"
    read -r path _ <<< "$(sync_paths "$name")"
    if [ "$path" = gradle/libs.versions.toml ]; then
        git -C "$dir.proposed.git" show "$SYNC_BRANCH:$path" | grep -q '= "v1\.1\.1"$'
    else
        [ "$(git -C "$dir.proposed.git" rev-parse "$SYNC_BRANCH:$path")" = "$(git -C "$FORKS/upstream" rev-parse v1.1.1)" ]
    fi || echo "what is proposed is not the new version"

    case "$name" in
        sync-openwakeword) module=wakeword patch=core/wakeword/patches/0001-one.patch ;;
        sync-ppocr-sdk) module=ppocr-sdk patch=vendor/ppocr-sdk/patches/0001-one.patch ;;
        *) return ;;
    esac
    for step in fail pass; do
        echo "steps.build.outputs.status=$step" >> "$dir.known"
        sync_steps "$1" v1.1.1 "$dir" "Prepare PR body" || echo "no body for a build with the outcome $step"
        [ "$(markdown "$body" text | sed -n '/These patches/,$p' | grep .)" = "\
**⚠️ These patches could not be cut anew**: what they change is as upstream has it now, so nothing is left of them.
- \`$patch\`
Before merging, delete each of these patch files, run \`./scripts/vox patches regen $module\`, then \`./scripts/vox patches verify $module\`." ] \
            && ! grep -q 'nothing left to hand-merge' "$body" \
            || echo "with the outcome $step the PR says of the patch: $(grep -E 'nothing left|patches/' "$body" | tr '\n' ' ')"
    done
    rm -f "$dir/$patch"
    for step in regen verify; do
        with_forks "$dir/scripts/vox" patches "$step" "$module" > "$run/$step" 2>&1 \
            || echo "with the patch deleted the $step fails: $(grep -o '❌.*' "$run/$step" | tr '\n' ' ')"
    done
}
forks_fixture > "$FORKS/log" 2>&1; rc=$?
if [ "$rc" -ne 0 ]; then
    bad "no throwaway forks: the apply of their patches is untested" "$(tail -1 "$FORKS/log")"
else
    for name in sync-ppocr-sdk sync-openwakeword; do
        none_of "$name: the PR names each patch that did not apply, its files and its reject output, and no other" \
            "$name: the PR does not name the patches that did not apply, with their files and reject output" \
            "$(patch_faults ".github/workflows/$name.yml")"
    done
    for wf in .github/workflows/sync-*.yml; do
        name=$(basename "$wf" .yml)
        none_of "$name: a version that does not build gets a PR too, which says so and quotes the end of the log" \
            "$name: a version that does not build gets no PR, or one that does not say so" "$(build_faults "$wf")"
    done

    # The route of the builds by itself, with a Gradle that says what it is asked for. The outcome stands
    # alone on stdout, and the section has the status that gradlew gave. There is no outcome without a folder
    # for the log, or for the whole of it, with nothing for Gradle to run, and for a build that is
    # interrupted. No part of an earlier run is left. The interrupt goes to the whole process group, as a
    # terminal sends it, so the run has a session of its own.
    faults=""
    cp -R "$FORKS/repo" "$FORKS/tree"
    chmod +x "$FORKS/tree/gradlew"
    mkdir "$FORKS/built" "$FORKS/stub-full"
    printf '#!/bin/bash\ncat >&2\nexit 1\n' > "$FORKS/stub-full/tee"
    chmod +x "$FORKS/stub-full/tee"
    while IFS='|' read -r gradle arguments want; do
        # A signal that this run was started with ignored reaches no trap.
        [ "$gradle" != interrupt ] || bash -c 'trap "exit 0" "$0"; kill -s "$0" $$; exit 1' INT || continue
        touch "$FORKS/built/section.md"
        # shellcheck disable=SC2086 # the words of a command
        out=$(cd "$FORKS" && STUB_GRADLE=$gradle PATH="$FORKS/stub-$gradle:$PATH" python3 -c \
            'import os, sys; os.setsid(); os.execvp("bash", ["bash"] + sys.argv[1:])' \
            tree/scripts/vox sync build $arguments 2> /dev/null); rc=$?
        seen="exit $rc $out, $(cd "$FORKS/built" && { echo *; grep -o 'status [0-9]*' section.md 2> /dev/null; } | paste -s -d ' ' -)"
        [ "$seen" = "$want" ] || faults="$faults${gradle:-a pass} of '$arguments': $seen"$'\n'
    done <<EOF
|$FORKS/built a:b --no-daemon|exit 0 status=pass, build.log
fail|$FORKS/built a:b --no-daemon|exit 0 status=fail, build.log section.md status 1
killed|$FORKS/built a:b|exit 0 status=fail, build.log section.md status 137
interrupt|$FORKS/built a:b|exit 130 , build.log
full|$FORKS/built a:b|exit 1 , build.log
|$FORKS/built|exit 1 , build.log section.md
|:a:b --no-daemon|exit 1 , build.log section.md
|$FORKS/log/built a:b|exit 1 , build.log section.md
EOF
    none_of "vox sync build prints how the build ended, or nothing where it has not run to its end" \
        "vox sync build gives another outcome than that of the build" "$faults"

    # GitHub refuses a body of more than 65,536 characters. With three patches in a conflict that is
    # longer the quotes take half of that, an equal share for each of the three, and with 100 new files the
    # list takes a quarter. The PR says after how many lines they are cut. That of five ends above the line
    # of backticks: it would fit, and two fences longer than it would not. The log has every line. No line
    # ends its code block: an annotation outside of one mentions a user.
    sync_steps .github/workflows/sync-openwakeword.yml v1.3.0 "$FORKS/v1.3.0" \
        "$WAKEWORD_BUMP" "Apply local patches" "Prepare PR body"
    body=$FORKS/v1.3.0.temp/pr-body.md
    size=$(wc -c < "$body" | tr -d ' ')
    text=$(markdown "$body" text)
    cat "$FORKS"/v1.3.0.temp/patch-rejects/*.rej > "$FORKS/rejected" 2> /dev/null
    count=$(grep -c '^[+-] core/wakeword/' "$FORKS/v1.3.0.log")
    lines="$(markdown "$body" code | grep -c '') of $((count + $(grep -c '' "$FORKS/rejected")))"
    if [ "$(grep -oE '[0-9]{4}-[a-z]+\.patch|^Cut' <<< "$text" | paste -s -d ' ' -)" \
            = "Cut 0002-two.patch Cut 0003-four.patch Cut 0004-five.patch Cut" ] && [ "$count" -eq 103 ] \
            && [ "$(awk '/^Cut/ { cut += $3; all += $5 } END { print cut " of " all }' <<< "$text")" = "$lines" ] \
            && [ "$size" -gt 42000 ] && [ "$size" -lt 47000 ] && [[ "$text" != *@* ]] \
            && [ "$(grep -c 'of upstream$' "$FORKS/rejected")" -eq 10000 ] \
            && sed -n 's/^   | //p' "$FORKS/v1.3.0.log" | cmp -s - "$FORKS/rejected"; then
        ok "a PR quotes the start of what is too long for it, and the log has the whole of it"
    else
        bad "a PR quotes more than its share, or outside its code blocks, or the log lacks a part" \
            "$size bytes and lines $lines in the PR, outside the code: $(head -c 400 <<< "$text" | tr '\n' ' ')"
    fi

    # A line is cut to a quarter of the room, with a mark, so no quote of something is empty: one line with its
    # fences fits, of whatever it consists.
    # shellcheck source=scripts/lib/pr_body.sh
    source "$VOX_ROOT/scripts/lib/pr_body.sh"
    faults=""
    for sign in x '`'; do
        line=$(printf '%70000s' "" | tr ' ' "$sign")
        for end in start end; do
            echo "$line" > "$FORKS/long"
            vox_quote "$FORKS/long" 4000 "$end" > "$FORKS/quote"
            text=$(markdown "$FORKS/quote" code)
            [ "$text" = "${line:0:1000} … (cut, the line has 70000 bytes)" ] && [ "$(wc -c < "$FORKS/quote")" -le 4000 ] \
                || faults="$faults$sign, $end: $(wc -c < "$FORKS/quote") bytes, and the quote is: ${text:0:40}"$'\n'
        done
    done
    none_of "a line that is longer than a PR may quote is cut, whatever is in it" \
        "a line that is longer than a PR may quote is left out, or takes more than its share" "$faults"

    # The route by itself. $FORKS/VERSION is a copy of repo as the bump of the openWakeWord sync leaves
    # it, and `tree VERSION` makes a copy of it, $FORKS/tree. `route ARGUMENT...` runs the route there,
    # with its stdout in out and its status in rc. `verdicts` prints the name and the outcome of each
    # patch in that report, with the files below it. `state` sums up the tree and the index there, and
    # the folder of the rejects. `pins COMMIT...` makes the first the pin in the commit of the patches
    # and each other the pin in a commit after it, the second of which changes the mode of 0001-one. An
    # empty one is no pin.
    tree() { rm -rf "$FORKS/tree"; cp -R "$FORKS/$1" "$FORKS/tree"; }
    route() { out=$(with_forks "$FORKS/tree/scripts/vox" patches apply "$@" 2> "$FORKS/err"); rc=$?; }
    verdicts() {
        sed -nE -e 's/^.* ([0-9]{4}-[a-z]+\.patch: [a-z]+).*/\1/p' \
            -e "s~^   (($WAKEWORD|$PPOCR)/[a-z]+)$~\1~p" <<< "$out" | paste -s -d ' ' -
    }
    state() {
        (cd "$FORKS/tree" && git status --porcelain --ignored --untracked-files=all && git ls-files -s && git diff) | cksum
        (cd "$FORKS/rejects" && cksum ./*)
    }
    pins() {
        local commit number=0 amend=--amend
        for commit in "$@"; do
            git -C "$FORKS/tree" update-index --force-remove vendor/openwakeword-android-kt
            [ -z "$commit" ] || git -C "$FORKS/tree" update-index --add \
                --cacheinfo "160000,$commit,vendor/openwakeword-android-kt"
            number=$((number + 1))
            [ "$number" -ne 2 ] || git -C "$FORKS/tree" update-index --chmod=+x core/wakeword/patches/0001-one.patch
            with_forks git -C "$FORKS/tree" -c user.email=t@t -c user.name=t \
                commit -q --allow-empty ${amend:+"$amend"} -m pin
            amend=""
        done
    }
    for version in v1.1.0 v1.2.0; do
        sync_steps .github/workflows/sync-openwakeword.yml "$version" "$FORKS/$version" "$WAKEWORD_BUMP"
    done

    # The folder of the rejects holds a file of a run before, and one that is none of the route's.
    mkdir "$FORKS/rejects"
    touch "$FORKS/rejects/0001-one.patch.rej" "$FORKS/rejects/notes"
    tree v1.2.0
    route wakeword --rejects "$FORKS/rejects"
    collided="exit $rc, $(cd "$FORKS/rejects" && echo *), $(verdicts)"

    # Where a patch cannot be judged none is applied, the reason is given, and all is as it was, the
    # reject files of the run before included. The first state is what that run has left. In the last
    # three no commit has a pin, or neither pin has the merge base of one patch: its index line names an
    # object that is nowhere, by a short id or by one of full length, which git takes for one that is
    # there.
    unjudged=""
    for what in "an unmerged file" "no module" "a second module" "an unknown option" "no folder" \
            "no patches" "no upstream checked out" "no pin" "another merge base" "an absent merge base"; do
        [ "$what" = "an unmerged file" ] || tree v1.1.0
        arguments=(wakeword --rejects "$FORKS/rejects")
        patches=core/wakeword/patches
        case "$what" in
            "an unmerged file") says=$WAKEWORD/two ;;
            "no module") arguments=(--rejects "$FORKS/rejects") says="No fork is named ''" ;;
            "a second module") arguments+=(ppocr-sdk) says="One module at a time" ;;
            "an unknown option") arguments+=(--reject) says="Unknown option: --reject" ;;
            "no folder") arguments=(wakeword --rejects) says="--rejects needs a folder" ;;
            "no patches") rm "$FORKS/tree/$patches"/*; says="No patches found under $patches/" ;;
            "no upstream checked out")
                rm "$FORKS/tree/vendor/openwakeword-android-kt/.git"
                says="git submodule update --init --depth 1 vendor/openwakeword-android-kt" ;;
            "no pin") pins ""; says="no commit of vendor/openwakeword-android-kt" ;;
            "another merge base")
                sed 's/^index [0-9a-f]*/index 1234567/' "$FORKS/repo/$patches/0002-two.patch" \
                    > "$FORKS/tree/$patches/0002-two.patch"
                says=0002-two.patch ;;
            "an absent merge base")
                sed "s/^index [0-9a-f]*/index $(printf '%040d' 4)/" "$FORKS/repo/$patches/0004-five.patch" \
                    > "$FORKS/tree/$patches/0004-five.patch"
                says=0004-five.patch ;;
        esac
        before=$(state)
        route "${arguments[@]}"
        [ "$rc" -eq 1 ] && [ -z "$(verdicts)" ] && [ "$(state)" = "$before" ] \
            && grep -qF -- "$says" - "$FORKS/err" <<< "$out" \
            || unjudged="$unjudged$what: exit $rc, reported: $(verdicts)"$'\n'
    done
    none_of "vox patches apply ends with 1 and leaves all as it was where it cannot judge every patch" \
        "vox patches apply gives a verdict, or changes a file, where it cannot judge every patch" "$unjudged"

    # The re-vendor by itself. It stops where it would lose a change or has no source to put in, says why,
    # and leaves all as it was. git shows this user no new files.
    revendor() { out=$(with_forks "$FORKS/tree/scripts/vox" patches revendor "$@" 2>&1); rc=$?; }
    submodule=vendor/openwakeword-android-kt
    replaced=""
    for what in "no module" "a second module" "no upstream checked out" "a commit without the source" "an edit" \
            "a staged edit" "a new file" "a new file that .gitignore hides" "a section in no folder"; do
        tree repo
        arguments=(wakeword) says=$WAKEWORD/one
        case "$what" in
            "no module") arguments=() says="No fork is named ''" ;;
            "a second module") arguments+=(ppocr-sdk) says="--section <file>" ;;
            "no upstream checked out")
                rm "$FORKS/tree/$submodule/.git"
                says="git submodule update --init --depth 1 $submodule" ;;
            "a commit without the source")
                git -C "$FORKS/tree/$submodule" rm -qr wakeword
                git -C "$FORKS/tree/$submodule" -c user.email=t@t -c user.name=t commit -qm planted
                says="has no folder wakeword/src/main" ;;
            *edit) echo MORE >> "$FORKS/tree/$WAKEWORD/one" ;;
            "a new file")
                echo NEW > "$FORKS/tree/$WAKEWORD/one more"
                git -C "$FORKS/tree" config status.showUntrackedFiles no ;;
            "a new file that .gitignore hides") echo NEW > "$FORKS/tree/$WAKEWORD/one.bin" ;;
            "a section in no folder") arguments+=(--section "$FORKS/nowhere/section.md") says="Cannot write to" ;;
        esac
        [ "$what" != "a staged edit" ] || git -C "$FORKS/tree" add "$WAKEWORD/one"
        before=$(state)
        revendor ${arguments[@]+"${arguments[@]}"}
        [ "$rc" -eq 1 ] && [ "$(state)" = "$before" ] && [[ "$out" == *"$says"* ]] \
            || replaced="$replaced$what: exit $rc, printed: $out"$'\n'
    done
    none_of "vox patches revendor leaves all as it was where it would lose a change or has no source, and says why" \
        "vox patches revendor loses a change, or changes a file without a source to put in, or does not say why" "$replaced"

    # The submodule stands at a commit of its own, which has a file under the name of one that our patch adds,
    # six under the name Six, and a submodule in a folder of the source. Beside the files of that commit lie
    # an edit, a new file and attributes that ask for other line ends, as the settings of the user do, and git
    # archive would leave out all of them. The source is then staged as the commit has it, a carriage return
    # included, less the submodule, and nothing else lies there. The second run is for the version of the pin:
    # the file that our patch adds is none that upstream has removed, and the one that it leaves out none that
    # upstream has added.
    tree repo
    upstream=$FORKS/tree/$submodule
    git -C "$upstream" checkout -q v1.1.0
    printf 'THEIRS\r\n' > "$upstream/${WAKEWORD#core/}/added"
    git -C "$upstream" add .
    git -C "$upstream" mv "${WAKEWORD#core/}/six" "${WAKEWORD#core/}/Six"
    git -C "$upstream" update-index --add --cacheinfo "160000,$(git -C "$upstream" rev-parse HEAD),wakeword/src/main/cpp/engine"
    git -C "$upstream" -c user.email=t@t -c user.name=t commit -qm planted
    echo OTHER | tee "$upstream/${WAKEWORD#core/}/one" > "$upstream/${WAKEWORD#core/}/other"
    echo '* eol=crlf' > "$upstream/.gitattributes"
    echo '* export-ignore' > "$(git -C "$upstream" rev-parse --absolute-git-dir)/info/attributes"
    touch "$FORKS/tree/$WAKEWORD/.DS_Store"
    GIT_CONFIG_PARAMETERS="'core.autocrlf'='true'" revendor wakeword --section "$FORKS/section.md"
    main=core/wakeword/src/main
    seen="exit $rc, $(grep '^[!+-] ' <<< "$out" | paste -s -d ' ' -), unstaged: $(git -C "$FORKS/tree" \
        status --porcelain --ignored "$main" | grep -v '^[ADMR]  '), "
    if [ "$(git -C "$FORKS/tree" ls-files -s "$main" | tr '\t' ' ' | sed 's/ 0 / /')" \
            != "$(git -C "$upstream" ls-tree -r HEAD:wakeword/src/main | tr '\t' ' ' \
                | sed -n "s| blob \([^ ]*\) | \1 $main/|p")" ]; then
        seen="${seen}the source is not that of the commit, "
    fi
    tree repo
    revendor wakeword --section "$FORKS/section.md"
    seen="$seen""then exit $rc, listed: $(cat "$FORKS/section.md")$(grep '^[!+-] ' <<< "$out")"
    if [ "$seen" = "exit 0, ! $main/cpp/engine (a submodule, not copied)\
 + $main/assets/new folder/model.bin + $WAKEWORD/Six + $WAKEWORD/added\
 + $WAKEWORD/deeper/seven - $WAKEWORD/plain - $WAKEWORD/six, unstaged: , then exit 0, listed: " ]; then
        ok "vox patches revendor stages the source of the commit, and names what upstream has added or removed"
    else
        bad "vox patches revendor puts in another source than that of the commit, or names other files" "$seen"
    fi

    clean="0001-one.patch: clean 0002-two.patch: clean 0003-four.patch: clean 0004-five.patch: clean"
    tree v1.1.0
    route wakeword --rejects "$FORKS/rejects"
    if [ "$collided" = "exit 3, 0002-two.patch.rej 0004-five.patch.rej notes section.md, 0001-one.patch: clean\
 0002-two.patch: conflict $WAKEWORD/two 0003-four.patch: clean 0004-five.patch: failed $WAKEWORD/five\
 $WAKEWORD/six" ] && [ "exit $rc, $(cd "$FORKS/rejects" && echo *), $(verdicts)" = "exit 0, notes, $clean" ]; then
        ok "vox patches apply reports each patch, and leaves the reject files of its own run alone"
    else
        bad "vox patches apply reports otherwise, or leaves other reject files than its own" \
            "after a collision: $collided; after a clean run: exit $rc, $(cd "$FORKS/rejects" && echo *)"
    fi

    # The re-vendor and the apply for the same version, by a user who has git write other line ends, refuse a
    # space at the end of a line, which 0001-one adds here, and keep both sides of a collision. One setting has
    # to count: it lets git work in a checkout that belongs to somebody else.
    tree repo
    git -C "$FORKS/tree/$submodule" checkout -q v1.2.0
    sed 's/^+OURS$/& /' "$FORKS/repo/core/wakeword/patches/0001-one.patch" \
        > "$FORKS/tree/core/wakeword/patches/0001-one.patch"
    echo '* merge=union' > "$FORKS/union"
    printf '%s\n' '[safe]' 'directory = *' '[apply]' 'whitespace = error' '[core]' 'autocrlf = true' \
        "attributesFile = $FORKS/union" > "$FORKS/settings"
    seen=""
    for step in revendor apply; do
        out=$(GIT_TEST_ASSUME_DIFFERENT_OWNER=1 with_forks env GIT_CONFIG_GLOBAL="$FORKS/settings" \
            "$FORKS/tree/scripts/vox" patches "$step" wakeword 2>&1); rc=$?
        seen="$seen$step: exit $rc, $(verdicts) "
    done
    if [ "$seen" = "revendor: exit 0,  apply: exit 3, ${collided##*, } " ]; then
        ok "the settings of the user change no outcome of vox patches apply after a re-vendor"
    else
        bad "a setting of the user changes an outcome of vox patches apply, or ends the re-vendor" "$seen"
    fi

    # A merge base is read out of the commit that HEAD pins, or else out of the one that was pinned when
    # the patch, and not another one, was committed last. The one of the two that has it is on no branch
    # here, so the submodule lacks it. It is fetched, once: into a whole clone with the history behind
    # it, into a shallow one without, though git gets it by itself in one that has no blobs. The pin of the
    # index is neither: a re-vendor by hand can have staged the new version.
    aside=$(git -C "$FORKS/upstream" -c user.email=t@t -c user.name=t \
        commit-tree -m aside -p v1.0.0 "v1.0.0^{tree}")
    bumped=$(git -C "$FORKS/upstream" rev-parse v1.1.0)
    fetched=""
    for clone in "whole 2" "shallow 1" "blobless 1"; do
        tree v1.1.0
        if [ "${clone% *}" = whole ]; then
            pins "$bumped" "$bumped" "$aside"
            git -C "$FORKS/tree" add "$submodule"
        else
            pins "$aside" "$bumped"
            rm -rf "$FORKS/tree/$submodule"
            filter=""
            [ "${clone% *}" = shallow ] || filter=--filter=blob:none
            with_forks git clone -q --depth 1 ${filter:+"$filter"} --branch v1.1.0 \
                https://github.com/Re-MENTIA/openwakeword-android-kt.git "$FORKS/tree/$submodule" 2> /dev/null
            # A git that does not know the variable has the commit now.
            ! GIT_NO_LAZY_FETCH=1 with_forks git -C "$FORKS/tree/$submodule" cat-file -e "$aside" 2> /dev/null || continue
        fi
        rm -f "$FORKS/trace"
        GIT_TRACE="$FORKS/trace" route wakeword
        seen="exit $rc, $(verdicts), $(grep -c 'built-in: git fetch --quiet' "$FORKS/trace") fetch"
        seen="$seen, commits: $(git -C "$FORKS/tree/$submodule" rev-list --count "$aside" 2> /dev/null)"
        [ "$seen" = "exit 0, $clean, 1 fetch, commits: ${clone#* }" ] || fetched="$fetched$clone: $seen"$'\n'
    done
    none_of "a merge base comes from the pin of HEAD or that of the patch, and an absent pin is fetched once" \
        "a merge base is not taken from the two pins, or an absent pin is not fetched once" "$fetched"

    # A caller in a repository of its own gets them there, out of the repository that has the pin.
    out=$(
        git init -q "$FORKS/apart" && cd "$FORKS/apart" && mkdir -p "$WAKEWORD" || exit 1
        cp -R "$FORKS/v1.1.0/$WAKEWORD"/* "$WAKEWORD"
        with_forks vox_patch_merge_bases wakeword ../v1.1.0 ../v1.1.0/core/wakeword/patches/*.patch || exit 1
        vox_patch_apply_3way ../v1.1.0/core/wakeword/patches/0002-two.patch 2> /dev/null
    )
    if [ "$out" = clean ]; then
        ok "the merge bases of a fork's patches go into the repository that asks for them"
    else
        bad "the merge bases of a fork's patches do not go into the repository that asks for them" "${out:-no answer}"
    fi

    log_blue "── the regen and the verify of a vendored fork ─────────────"
    # On copies of repo without its history. $FORKS/both has the upstream of each fork checked out. In
    # $FORKS/changed each fork has a line more in its files one, two, four and five, which puts each patch
    # out of date, and $FORKS/fresh is what a regen makes of that.
    #
    # `fork_run ARGUMENT...` runs `vox patches` in $FORKS/tree, and `tree_run ARGUMENT...` any route of vox,
    # with its output in out and its status in rc.
    # The locale is one where a-z can take in capitals and letters with accents. What mktemp makes is in
    # $FORKS/tmp, which is a repository. $at interferes, as PATTERN|NUMBER|ACTION: of the calls of git, cp,
    # find and mktemp that PATTERN matches, the one of that number fails, or kills the run, or interrupts or
    # terminates it. A copy that fails or kills has written a part of the file, and a `late` call fails when
    # it has done its work. A signal goes to the whole process group, as a terminal sends it, and such a run
    # has a session of its own, so it ends nothing else.
    # `seen` sums up what a run has left: its status, and each patch of the fork in $folder, `was` for one as
    # in $FORKS/changed, `now` for one as in $FORKS/fresh, `part` for what is no patch yet and its name for
    # any other. Behind them stands a change of the files of a fork, which no run may make, and a folder that
    # is still in $FORKS/tmp.
    # `wants WHAT SEEN SAYS...` adds to faults what the last run, of WHAT, left otherwise or did not say.
    mkdir "$FORKS/bin"
    cat > "$FORKS/bin/git" << 'EOF'
#!/bin/bash
PATH=${PATH#*:}
name=${0##*/}
[ "$name $1" != "mktemp -d" ] || made=$(mktemp -d "$STUB_DIR/tmp/XXXXXX")
[ "$name $#" != "mktemp 0" ] || made=$(mktemp "$STUB_DIR/tmp/XXXXXX")
IFS='|' read -r pattern number action <<< "$STUB_AT"
if [[ "$name $*" == $pattern ]]; then
    echo >> "$STUB_DIR/calls"
    if [ "$(grep -c '' "$STUB_DIR/calls")" -eq "$number" ]; then
        [ "$name $#" != "cp 2" ] || [ "$action" = interrupt ] || head -c 20 "$1" > "$2"
        case "$action" in
            fail) exit 128 ;;
            late) "$name" "$@"; exit 1 ;;
            kill) kill -s KILL 0 ;;
            interrupt) kill -s INT 0; [ "$name" != git ] || sleep 5 ;;
            terminate) kill -s TERM 0 ;;
        esac
    fi
fi
[ -z "$made" ] || exec echo "$made"
exec "$name" "$@"
EOF
    chmod +x "$FORKS/bin/git"
    for name in cp find mktemp; do ln -s git "$FORKS/bin/$name"; done
    git init -q "$FORKS/tmp"
    at=""
    folder=core/wakeword
    settings=()
    sources() { (cd "$FORKS/tree" && find core/wakeword/src vendor/ppocr-sdk/src -type f -exec cksum {} + | sort); }
    fork_run() { tree_run patches "$@"; }
    tree_run() {
        local run=(bash)
        case "$at" in
            *"|interrupt" | *"|terminate" | *"|kill")
                run=(python3 -c 'import os, sys; os.setsid(); os.execvp("bash", ["bash"] + sys.argv[1:])') ;;
        esac
        before=$(sources)
        rm -rf "$FORKS/calls" "$FORKS"/tmp/*
        out=$({ LC_ALL=en_US.UTF-8 PATH="$FORKS/bin:$PATH" STUB_DIR=$FORKS STUB_AT=$at with_forks \
            ${settings[@]+"${settings[@]}"} "${run[@]}" "$FORKS/tree/scripts/vox" "$@"; } 2>&1); rc=$?
    }
    seen() {
        local file name
        printf 'exit %s' "$rc"
        for file in "$FORKS/tree/$folder"/patches/*; do
            name=${file##*/}
            if [[ "$name" == *.part ]]; then
                name=part
            elif cmp -s "$file" "$FORKS/changed/$folder/patches/$name"; then
                name=was
            elif cmp -s "$file" "$FORKS/fresh/$folder/patches/$name"; then
                name=now
            fi
            printf ' %s' "$name"
        done
        [ "$(sources)" = "$before" ] || printf ', a fork is changed'
        [ -z "$(ls "$FORKS/tmp")" ] || printf ', a folder is left'
    }
    wants() {
        local what=$1 left says
        left=$(seen)
        [ "$left" = "$2" ] || faults="$faults$what: $left"$'\n'
        shift 2
        for says in "$@"; do
            [[ "$out" == *"$says"* ]] || faults="$faults$what: it does not say $says"$'\n'
        done
    }
    # `pristine FILE` makes a file of the openWakeWord fork the one that upstream has.
    upstream=vendor/openwakeword-android-kt/${WAKEWORD#core/}
    pristine() { cp "$FORKS/tree/$upstream/$1" "$FORKS/tree/$WAKEWORD/$1"; }

    cp -R "$FORKS/repo" "$FORKS/both"
    rm -rf "$FORKS/both/.git"
    mkdir -p "$FORKS/both/vendor/paddleocr-upstream"
    git -C "$FORKS/upstream" archive v1.0.0 deploy | tar -x -C "$FORKS/both/vendor/paddleocr-upstream"
    cp -R "$FORKS/both" "$FORKS/changed"
    for dir in "$PPOCR" "$WAKEWORD"; do
        for name in one two four five; do echo MORE >> "$FORKS/changed/$dir/$name"; done
    done
    faults=""
    tree changed
    fork_run regen ppocr-sdk
    wants "regen ppocr-sdk" "exit 0 was was was was"
    fork_run regen wakeword
    cp -R "$FORKS/tree" "$FORKS/fresh"
    wants "regen wakeword" "exit 0 now now now now"
    fork_run verify
    wants verify "exit 0 now now now now"
    none_of "a regen takes a change of either fork into the patch that names the file, and the verify passes" \
        "a regen does not take a change of a fork into its patch, or the verify fails" "$faults"

    # What git is told by the repository, the machine, the user and the environment. Each of the settings
    # would change what a patch looks like or what it gives. The ids in the index lines have the length that
    # those of the stored patches have.
    faults=""
    ids() { sed -nE 's/^index ([0-9a-f]+)\.\..*/\1/p' "$@" | awk '{ print length }' | sort -u; }
    [ "$(ids "$FORKS"/both/core/wakeword/patches/*)" = "$(ids core/wakeword/patches/* vendor/ppocr-sdk/patches/*)" ] \
        || faults="the ids have another length than those of the stored patches"$'\n'
    tree both
    git -C "$FORKS/tree" init -q
    git -C "$FORKS/tree" config diff.context 1
    mkdir -p "$FORKS/home/git"
    echo '* -diff' > "$FORKS/home/git/attributes"
    printf '[core]\n\tautocrlf = true\n' > "$FORKS/home/user"
    printf '[color]\n\tui = always\n' > "$FORKS/home/machine"
    settings=(env -u GIT_CONFIG_NOSYSTEM GIT_CONFIG_SYSTEM="$FORKS/home/machine" GIT_CONFIG_GLOBAL="$FORKS/home/user"
        XDG_CONFIG_HOME="$FORKS/home" GIT_CONFIG_KEY_0=diff.context GIT_CONFIG_VALUE_0=1
        GIT_CONFIG_PARAMETERS="'diff.context'='1'" GIT_EXTERNAL_DIFF=true GIT_DIFF_OPTS=-u1)
    for command in regen verify; do
        fork_run "$command" wakeword
        wants "$command wakeword" "exit 0 was was was was"
    done
    settings=()
    none_of "a regen of an unchanged fork leaves each patch byte for byte as it was, whatever git is told elsewhere" \
        "a regen changes the patches of an unchanged fork, or a setting of git reaches one" "$faults"

    # With --section such a patch is no failure, since the file names it, and any other one is.
    faults=""
    tree changed
    pristine one
    fork_run regen wakeword
    wants "regen wakeword" "exit 1 was now now now" "0001-one.patch is kept as it was" \
        "our change is not in the fork" "upstream has it"
    for says in "|exit 0 was now now now" "git *diff *two|1|fail|exit 1 was was now now"; do
        at=${says%|*}
        tree changed
        pristine one
        fork_run regen wakeword --section "$FORKS/section.md"
        wants "regen wakeword --section, $at" "${says##*|}" "0001-one.patch is kept as it was"
        [ "$(grep -o '[0-9]*-[a-z]*\.patch' "$FORKS/section.md")" = 0001-one.patch ] \
            || faults="${faults}the section names: $(cat "$FORKS/section.md")"$'\n'
    done
    at=""
    none_of "a patch that comes out empty is kept and named, and the others are regenerated" \
        "a patch that comes out empty is lost, or not named, or stops the others" "$faults"

    faults=""
    tree changed
    pristine three
    fork_run regen wakeword
    wants "regen wakeword" "exit 0 now 0002-two.patch now now" "0002-two.patch no longer names $WAKEWORD/three"
    fork_run verify wakeword
    wants "verify wakeword" "exit 0 now 0002-two.patch now now"
    none_of "a patch loses a file that is as upstream has it, and the regen says so" \
        "a patch keeps a file that is as upstream has it, or loses it unsaid" "$faults"

    # The second patch: git cannot compare its file, it does not apply, and it cannot be written. Then its
    # file has a line that the patch shows as one of its own header, and that of the last patch is a link
    # that leads nowhere.
    faults=""
    for says in "git *diff *two|1|fail=cannot be compared" "git *apply /*|2|fail=does not apply" \
            "cp *two*|1|fail=cannot take it"; do
        at=${says%%=*}
        tree changed
        fork_run regen wakeword
        wants "$at" "exit 1 now was now now" "0002-two.patch is not written: " "${says#*=}"
    done
    at=""
    tree changed
    echo '++ b/two' >> "$FORKS/tree/$WAKEWORD/two"
    ln -sf nowhere "$FORKS/tree/$WAKEWORD/five"
    fork_run regen wakeword
    wants "a line and a link" "exit 1 now was now was" "0002-two.patch is not written: cut anew, it does not give" \
        "0004-five.patch is not written: $WAKEWORD/five cannot be compared"
    ! vox_patch_diff "$FORKS/absent" "$FORKS/log" log > /dev/null 2>&1 || faults="${faults}a diff of no file passes"$'\n'
    rm -f "$FORKS/calls"
    ! PATH="$FORKS/bin:$PATH" STUB_DIR=$FORKS STUB_AT="git *|1|fail" \
        vox_patch_diff "$FORKS/log" "$FORKS/log" log > /dev/null 2>&1 || faults="${faults}a diff that git ends with 128 passes"
    none_of "a patch that fails is kept and named, and the others are regenerated" \
        "a patch that fails is lost, or not named, or stops the others" "$faults"

    # The copy of upstream, and the search of the fork, which has a file that no patch names.
    faults=""
    tree changed
    echo OURS > "$FORKS/tree/$WAKEWORD/seven"
    for says in "cp -R *|1|fail=cannot be copied to a scratch folder" \
            "find *|2|fail=cannot be compared with upstream's files"; do
        at=${says%%=*}
        for command in verify regen; do
            fork_run "$command" wakeword
            wants "$command wakeword, $at" "exit 1 was was was was" "${says#*=}"
        done
    done
    none_of "a verify and a regen that cannot copy upstream, or compare with it, fail and leave no folder" \
        "a verify or a regen goes on without a copy of upstream or a comparison, or leaves a folder" "$faults"

    # An end from outside: while the second patch is written, while it is checked, and while the scratch
    # folder is made. Nothing cleans up after a kill, and the run after it writes under another name.
    faults=""
    at="cp *two*|1|kill"
    tree changed
    fork_run regen wakeword
    wants "regen wakeword, $at" "exit 137 now was part was was, a folder is left"
    at=""
    fork_run regen wakeword
    wants "the regen after it" "exit 0 now now part now now"
    none_of "a kill in the middle of a regen leaves each patch whole, and a part that no other run touches" \
        "a kill in the middle of a regen leaves a patch torn, or a part that another run takes for its own" "$faults"
    faults=""
    what="an interrupt ends a regen or a verify at once: the fork is as it was, each patch whole, no folder left"
    if bash -c 'trap "exit 0" "$0"; kill -s "$0" $$; exit 1' INT; then
        tree changed
        at="mktemp *|1|interrupt"
        fork_run regen wakeword
        wants "regen wakeword, $at" "exit 130 was was was was"
        at="git *apply /*|2|interrupt"
        fork_run regen wakeword
        wants "regen wakeword, $at" "exit 130 now was was was"
        fork_run verify wakeword
        wants "verify wakeword, $at" "exit 130 now was was was"
        tree changed
        at="cp *two*|1|interrupt"
        fork_run regen wakeword
        wants "regen wakeword, $at" "exit 130 now now was was"
        none_of "$what" "an interrupt does not end a regen or a verify, or leaves a fork, a patch or a folder behind" \
            "$faults"
        tree repo
        at="cp -R *|1|interrupt"
        fork_run revendor wakeword
        seen="exit $rc, $(git -C "$FORKS/tree" status --porcelain core/wakeword | grep -v '^[ADMR]  ')$(ls "$FORKS/tmp")"
        if [ "$seen" = "exit 130, " ] && [ "$(cat "$FORKS/tree/$WAKEWORD/six")" = "$(cat "$FORKS/tree/$upstream/six")" ]; then
            ok "an interrupt ends a re-vendor once the new source is in its place and staged, no folder left"
        else
            bad "an interrupt leaves a part of the new source, or a folder behind" "$seen"
        fi
    else
        skip "$what" "SIGINT is ignored in this run"
    fi

    # A copy that fails in the middle of a re-vendor leaves files that upstream has added, one of them under a
    # name that .gitignore hides. What the run prints puts the old source back.
    tree repo
    git -C "$FORKS/tree/$submodule" checkout -q v1.1.0
    at="cp -R *|1|late"
    fork_run revendor wakeword
    at=""
    sed -nE $'s/\033\\[[0-9;]*m//g; s/^   ((rm|git) .*)/\\1/p' <<< "$out" > "$FORKS/back"
    (cd "$FORKS/tree" && bash "$FORKS/back") > /dev/null 2>&1
    seen="exit $rc, left: $(git -C "$FORKS/tree" status --porcelain --ignored core/wakeword)"
    if [ "$seen" = "exit 1, left: " ]; then
        ok "the commands that a re-vendor prints when its copy fails put the old source back"
    else
        bad "a re-vendor whose copy fails prints no way back, or one that leaves files behind" "$seen"
    fi

    # Files that no patch names: one that differs, one that upstream alone has and one that the fork alone
    # has. A run without a name for them names them. One with a name for none, or with another argument than
    # a name, writes nothing.
    faults=""
    [[ "$(./scripts/vox)" == *"--new <name>"* ]] || faults="the usage text does not name --new"$'\n'
    tree changed
    fork_run regen wakeword --new comments
    wants "regen wakeword --new comments, with no such file" "exit 1 was was was was" "Nothing is written as comments"
    echo OURS | tee "$FORKS/tree/$WAKEWORD/a new one" > "$FORKS/tree/$WAKEWORD/é"
    echo e | tee "$FORKS/tree/$upstream/é" > "$FORKS/tree/$upstream/gone"
    for arguments in --new "--new Comments" "--new é" "--new ../comments" "--new comments more" comments --section; do
        # shellcheck disable=SC2086 # the words of a command
        fork_run regen wakeword $arguments
        wants "regen wakeword $arguments" "exit 1 was was was was"
    done
    fork_run regen wakeword
    wants "regen wakeword" "exit 1 now now now now" "$WAKEWORD/é"$'\n' "$WAKEWORD/gone"$'\n' \
        "$WAKEWORD/a new one"$'\n' "./scripts/vox patches regen wakeword --new <name>"
    fork_run verify wakeword
    wants "verify wakeword" "exit 1 now now now now" "--new <name>"
    fork_run regen wakeword --new comments
    wants "regen wakeword --new comments" "exit 0 now now now now 0005-comments.patch"
    out=$(cd "$FORKS/tree" && vox_patch_files core/wakeword/patches/0005-comments.patch 2>&1)
    [ "$out" = "$WAKEWORD/a new one"$'\n'"$WAKEWORD/gone"$'\n'"$WAKEWORD/é" ] \
        || faults="${faults}0005-comments.patch names: $out"$'\n'
    fork_run verify wakeword
    wants "verify wakeword after it" "exit 0 now now now now 0005-comments.patch"
    none_of "a regen names the changed files that no patch names, and with --new records them as a new patch" \
        "a regen does not name the changed files that no patch names, or --new does not record them" "$faults"

    faults=""
    for what in outside shared unreadable none; do
        tree changed
        left="was was was was 0005-more.patch"
        more=$FORKS/tree/core/wakeword/patches/0005-more.patch
        case "$what" in
            none)
                rm "$FORKS"/tree/core/wakeword/patches/*
                left="*"
                says="No patches found under core/wakeword/patches/." ;;
            outside)
                vox_patch_diff /dev/null "$FORKS/log" core/wakeword/build.gradle.kts > "$more"
                says="0005-more.patch names core/wakeword/build.gradle.kts, outside core/wakeword/src/main/. \
Upstream that would be vendor/openwakeword-android-kt/wakeword/build.gradle.kts." ;;
            shared)
                cp "$FORKS/tree/core/wakeword/patches/0001-one.patch" "$more"
                says="0005-more.patch names $WAKEWORD/one, and so does 0001-one.patch." ;;
            unreadable)
                : > "$more"
                says="0005-more.patch names no file" ;;
        esac
        fork_run regen wakeword
        wants "$what" "exit 1 $left" "$says"
    done
    none_of "a regen writes nothing without a patch, or with one that names no file, one outside or one of another patch" \
        "a regen goes on without a patch, or with one that names no file, one outside or one of another patch" "$faults"

    # The other fork, with what a hand or another tool can leave there. Its patches have a gap in their
    # numbers, a number that is no octal one, and two parts for one file. No patch names a file of bytes, one
    # of text that is not UTF-8, with a space at the end of its name, and a link. Of one with a line break in
    # its name none can be cut. The run without that one starts the script itself, from another folder. A
    # file that is renamed in its capitals is another file, also on a disk that finds it by both names.
    faults=""
    folder=vendor/ppocr-sdk
    tree changed
    mv "$FORKS/tree/$folder/patches/0002-two.patch" "$FORKS/tree/$folder/patches/0008-two.patch"
    cat "$FORKS/changed/$folder/patches/0001-one.patch" >> "$FORKS/tree/$folder/patches/0001-one.patch"
    printf 'a\0b\n' > "$FORKS/tree/$PPOCR/bytes"
    printf 'caf\351\n' > "$FORKS/tree/$PPOCR/latin "
    ln -s one "$FORKS/tree/$PPOCR/link"
    echo OURS > "$FORKS/tree/$PPOCR/new"$'\n'line
    fork_run regen ppocr-sdk --new more
    wants "regen ppocr-sdk --new more" "exit 1 now now now 0008-two.patch" "0009-more.patch is not written: "
    rm "$FORKS/tree/$PPOCR/new"$'\n'line
    before=$(sources)
    out=$(cd / && with_forks bash "$FORKS/tree/scripts/regen_ppocr_sdk_patch.sh" --new more 2>&1); rc=$?
    wants "regen_ppocr_sdk_patch.sh --new more" "exit 0 now now now 0008-two.patch 0009-more.patch"
    out=$(cd "$FORKS/tree" && vox_patch_files "$folder/patches/0009-more.patch" 2>&1)
    [ "$out" = "$PPOCR/bytes"$'\n'"$PPOCR/latin "$'\n'"$PPOCR/link" ] || faults="${faults}0009-more.patch names: $out"$'\n'
    fork_run verify ppocr-sdk
    wants "verify ppocr-sdk" "exit 0 now now now 0008-two.patch 0009-more.patch"
    mv "$FORKS/tree/$PPOCR/six" "$FORKS/tree/$PPOCR/Six"
    fork_run verify ppocr-sdk
    wants "verify ppocr-sdk, six as Six" "exit 1 now now now 0008-two.patch 0009-more.patch" "$PPOCR/Six"$'\n'
    folder=core/wakeword
    none_of "a regen records what no patch names whatever it is, under the next number, and names what it cannot" \
        "a regen takes a wrong number, loses a file that it cannot record, or a patch in two parts stops it" "$faults"

    # The commands are those that the CI job runs.
    faults=""
    tree repo
    rm -rf "$FORKS/tree/vendor/openwakeword-android-kt"
    for command in verify regen apply; do
        says=""
        for name in ppocr-sdk wakeword; do
            fork_run "$command" "$name"
            says=$says$(sed -nE $'s/\033\\[[0-9;]*m//g; s/^ +(git .*)/\\1/p' <<< "$out")$'\n'
        done
        [ "$says" = "$(step .github/workflows/ci.yml "Fetch the pristine upstream sources" | grep -o 'git .*')"$'\n' ] \
            || faults="$faults$command: $(paste -s -d ' ' - <<< "$says")"$'\n'
    done
    none_of "without the upstream, verify, regen and apply say how to check it out, as CI does" \
        "without the upstream, verify, regen or apply does not say how to check it out" "$faults"

    log_blue "── the version checks try the patches of a fork ────────────"
    # On $FORKS/tree, a copy of repo in which the upstream of each fork is a whole clone. The one of
    # openWakeWord stands at a commit of its own, without the source, and fetches every tag unless it is told
    # not to. `release VERSION TREE` puts a commit with the files of TREE upstream, which neither clone has.
    # openWakeWord finds it by its tag, and PP-OCR, which goes by the newest commit, from the API of GitHub,
    # for which a stub curl answers. `checked WHAT VERDICTS` runs both checks and adds to faults what they say
    # otherwise of the patches, or change.
    #
    # v2.0.0 has the files of v1.2.0, and v2.1.0 those of v1.1.0 and one more, which a checkout writes with
    # other line ends. Upstream marks them all as text, and to be left out by git archive.
    cat > "$FORKS/bin/curl" << 'EOF'
#!/bin/bash
echo "\"sha\": \"$STUB_NEWEST\""
EOF
    chmod +x "$FORKS/bin/curl"
    release() {
        newest=$(git -C "$FORKS/upstream" -c user.email=t@t -c user.name=t commit-tree -m "$1" -p v1.0.0 "$2")
        git -C "$FORKS/upstream" tag --no-sign "$1" "$newest"
        settings=(env GH_TOKEN=none STUB_NEWEST="$newest")
    }
    checked() {
        local left
        left=$(state; find "$FORKS/tree/.git" ! -path '*/modules/*' | sort | cksum)
        tree_run check openwakeword ppocr-sdk --report
        [ "$rc, $(verdicts)" = "0, $2 ${2//$WAKEWORD/$PPOCR}" ] \
            || faults="$faults$1: exit $rc, $(grep -F .patch <<< "$out" | paste -s -d ' ' -)"$'\n'
        [ "$(state; find "$FORKS/tree/.git" ! -path '*/modules/*' | sort | cksum)" = "$left" ] && [ -z "$(ls "$FORKS/tmp")" ] \
            || faults="$faults$1: the checkout is changed, or a folder is left"$'\n'
    }
    tree repo
    with_forks git -C "$FORKS/tree" submodule --quiet update --init vendor/paddleocr-upstream
    git -C "$FORKS/tree/$submodule" rm -qr wakeword
    git -C "$FORKS/tree/$submodule" -c user.email=t@t -c user.name=t commit -qm planted
    git -C "$FORKS/tree/$submodule" config remote.origin.tagOpt --tags
    pin=$(git -C "$FORKS/upstream" rev-parse v1.0.0)
    merges="0001-one.patch: applies 0002-two.patch: applies 0003-four.patch: applies 0004-five.patch: applies"

    faults=""
    release v2.0.0 "v1.2.0^{tree}"
    checked "a collision" "0001-one.patch: applies 0002-two.patch: would $WAKEWORD/two 0003-four.patch: applies\
 0004-five.patch: cannot"
    # git says why it refuses the last one, and of six, which could take it, that it was applied.
    { grep -q '^   error: .*/five: does not exist in index$' <<< "$out" && ! grep -q 'Applied patch to' <<< "$out"; } \
        || faults="${faults}of the refused patch: $(grep -E '/(five|six)' <<< "$out" | paste -s -d ' ' -)"$'\n'
    report=$(grep -E '^[a-z_]+=' <<< "$out" | paste -s -d ' ' -)
    if [ "$report" = "current_tag=v1.0.0 current_sha=$pin latest_tag=v2.0.0 has_update=true\
 current_sha=$pin latest_sha=$newest has_update=true" ]; then
        ok "the version checks report the commit that HEAD pins, wherever a submodule stands"
    else
        bad "a version check reports another commit than the one that HEAD pins" "$report"
    fi
    git_upstream() { GIT_INDEX_FILE=$FORKS/index git -C "$FORKS/upstream" "$@"; }
    git_upstream read-tree v1.1.0
    attributes=$(printf '%s\n' '* text=auto export-ignore' 'plain eol=crlf' | git_upstream hash-object -w --stdin)
    for file in {,wakeword/,deploy/ppocr-android/ppocr-sdk/}.gitattributes wakeword/src/main/plain; do
        git_upstream update-index --add --cacheinfo "100644,$attributes,$file"
    done
    release v2.1.0 "$(git_upstream write-tree)"
    checked "a change near ours" "$merges"
    for dir in vendor/paddleocr-upstream "$submodule"; do
        [ "$(git -C "$FORKS/tree/$dir" rev-parse --is-shallow-repository)" = false ] \
            || faults="$faults$dir has lost its history"$'\n'
        [ -z "$(git -C "$FORKS/tree/$dir" tag -l 'v2*')" ] || faults="$faults$dir has a tag more"$'\n'
    done
    none_of "the version checks merge the patches of a fork as a sync does, and leave the checkout as it was" \
        "a version check judges a patch otherwise than a sync, or changes the checkout" "$faults"
    out=$(
        # As the checks have it, where a pipe ends as its last command does.
        set +o pipefail
        cd "$FORKS/tree" && mkdir "$FORKS/taken" || exit 1
        ! VOX_SCRATCH=$FORKS/taken with_forks vox_fork_source wakeword v1.0.0:deploy 2> /dev/null \
            || echo "one without the folder passes"
        VOX_SCRATCH=$FORKS/taken with_forks vox_fork_source wakeword "$newest"
        git -C "$submodule" checkout -q "$newest"
        diff -r "$submodule/wakeword/src/main" "$FORKS/taken/upstream/wakeword/src/main" 2>&1
        grep -c $'\r$' "$FORKS/taken/upstream/wakeword/src/main/plain"
    )
    if [ "$out" = 2 ]; then
        ok "the files of a commit are taken as a checkout of it writes them, wherever the submodule stands"
    else
        bad "the files of a commit are not taken as a checkout of it writes them" "$(paste -s -d ' ' - <<< "$out")"
    fi

    # A patch that changes a mode alone and one that gives a file another name, neither of which has an index
    # line, and one that renames a file and changes it, where upstream has changed it too. The openWakeWord
    # submodule stands at that version, so a re-vendor and an apply are what a sync does then.
    faults=""
    echo v1.0.0 | tee "$FORKS/ours" > "$FORKS/theirs"
    echo OURS >> "$FORKS/ours"
    for dir in core/wakeword vendor/ppocr-sdk; do
        renamed() {
            printf '%s\n' "diff --git a/$dir/src/main/$1 b/$dir/src/main/$2" "similarity index $3%" \
                "rename from $dir/src/main/$1" "rename to $dir/src/main/$2"
        }
        file=$WAKEWORD/deeper/seven
        [ "$dir" = core/wakeword ] || file=$PPOCR/deeper/seven
        printf '%s\n' "diff --git a/$file b/$file" "old mode 100644" "new mode 100755" \
            > "$FORKS/tree/$dir/patches/0005-mode.patch"
        renamed "assets/new folder/model.bin" assets/model.bin 100 > "$FORKS/tree/$dir/patches/0006-name.patch"
        {
            renamed AndroidManifest.xml Ours.xml 50
            vox_patch_diff "$FORKS/theirs" "$FORKS/ours" "$dir/src/main/Ours.xml" \
                | sed -e 1d -e "s|^--- .*|--- a/$dir/src/main/AndroidManifest.xml|"
        } > "$FORKS/tree/$dir/patches/0007-both.patch"
    done
    merges="$merges 0005-mode.patch: applies 0006-name.patch: applies 0007-both.patch: would"
    checked "a mode and two names" "$merges"
    fork_run revendor wakeword
    fork_run apply wakeword
    [ "$(verdicts)" = "$(sed 's/applies/clean/g; s/would/conflict/' <<< "$merges")" ] \
        || faults="${faults}a sync says otherwise: $(verdicts)"$'\n'
    git -C "$FORKS/tree" reset -q --hard
    none_of "a patch that changes a mode alone or renames a file gets the verdict that a sync gives it" \
        "a patch that changes a mode alone or renames a file gets another verdict than in a sync, or none" "$faults"

    # What the user has set for git, with a patch that puts a space at the end of a line, and what git tells
    # a hook of the repository.
    faults=""
    for dir in core/wakeword vendor/ppocr-sdk; do
        sed 's/^+OURS$/& /' "$FORKS/repo/$dir/patches/0001-one.patch" > "$FORKS/tree/$dir/patches/0001-one.patch"
    done
    echo '* eol=crlf -merge working-tree-encoding=UTF-16' > "$FORKS/home/git/attributes"
    echo '*' > "$FORKS/home/git/ignore"
    printf '%s\n' '[core]' 'autocrlf = true' 'eol = crlf' '[apply]' 'whitespace = error' '[init]' \
        'defaultObjectFormat = sha256' "templateDir = $FORKS/home" > "$FORKS/home/config"
    settings+=(GIT_CONFIG_GLOBAL="$FORKS/home/config" XDG_CONFIG_HOME="$FORKS/home")
    checked "the settings of a user" "$merges"
    settings+=(GIT_DIR="$FORKS/tree/.git" GIT_WORK_TREE="$FORKS/tree" GIT_INDEX_FILE="$FORKS/tree/.git/index"
        GIT_OBJECT_DIRECTORY="$FORKS/tree/.git/objects" GIT_COMMON_DIR="$FORKS/tree/.git")
    checked "the environment of a hook" "$merges"
    none_of "neither the settings of the user nor the environment of a git hook change what a version check says" \
        "the settings of the user or the environment of a git hook change what a version check says" "$faults"

    # A person whose clone is there, and whose folder for temporary files has a relative name.
    out=$(cd "$FORKS/tree" && TMPDIR=. with_forks bash scripts/check_openwakeword_version.sh 2>&1)
    if [ "$(verdicts)" = "$merges" ] && grep -q "^  1\. cd $submodule " <<< "$out" \
            && [ -z "$(find "$FORKS/tree" -maxdepth 1 -name 'vox-*.*')" ]; then
        ok "a person whose clone is there is told of each patch, and begins in the clone"
    else
        bad "a person whose clone is there is not told of each patch, or does not begin in the clone" \
            "$(verdicts), $(grep '^  1\. ' <<< "$out")"
    fi

    # An interrupt while the second patch is tried. A run that is killed there cannot put anything back, so
    # what it leaves is what an interrupt finds. The check behind the one that is interrupted does not run.
    faults=""
    what="an interrupt ends a version check while it tries a patch: no later patch is tried, and nothing has to be put back"
    if bash -c 'trap "exit 0" "$0"; kill -s "$0" $$; exit 1' INT; then
        tree repo
        with_forks git -C "$FORKS/tree" submodule --quiet update --init vendor/paddleocr-upstream
        release v2.2.0 "v1.2.0^{tree}"
        left=$(state)
        for names in "openwakeword ppocr-sdk" "ppocr-sdk openwakeword"; do
            for end in "interrupt|exit 130 was was was was" "kill|exit 137 was was was was, a folder is left"; do
                at="git apply --[c3]*two*|1|${end%%|*}"
                # shellcheck disable=SC2086 # two names
                tree_run check $names --report
                wants "$names, ${end%%|*}" "${end#*|}"
                [ "$(verdicts)" = "0001-one.patch: applies" ] \
                    || faults="$faults$names, ${end%%|*}: $(grep -F .patch <<< "$out" | paste -s -d ' ' -)"$'\n'
                [ "$(state)" = "$left" ] || faults="$faults$names, ${end%%|*}: the checkout is changed"$'\n'
            done
        done
        none_of "$what" "an interrupt does not end a version check, or finds the checkout changed" "$faults"
    else
        skip "$what" "SIGINT is ignored in this run"
    fi
    faults=""
    what="a check that is terminated while it looks for the merge bases leaves no file behind"
    if bash -c 'trap "exit 0" "$0"; kill -s "$0" $$; exit 1' TERM; then
        tree repo
        release v2.2.1 "v1.2.0^{tree}"
        at="git *--build-fake-ancestor=*|1|terminate"
        tree_run check openwakeword --report
        wants "$at" "exit 143 was was was was"
        none_of "$what" "a check that is terminated while it looks for the merge bases leaves a file behind" "$faults"
    else
        skip "$what" "SIGTERM is ignored in this run"
    fi
    at=""

    # Without upstream's files or a merge base nothing is said of any patch, and the reason is given. The
    # report is the one of a check that can try them.
    faults=""
    tree repo
    patches=core/wakeword/patches
    for what in "no merge base" "no folder" "no commit" "no clone"; do
        case "$what" in
            "no merge base")
                sed 's/^index [0-9a-f]*/index 1234567/' "$FORKS/repo/$patches/0002-two.patch" \
                    > "$FORKS/tree/$patches/0002-two.patch"
                says="0002-two.patch cannot be read, or lacks a merge base" ;;
            "no folder")
                release v2.3.0 v1.0.0:deploy
                says="pathspec 'wakeword/src/main'*wakeword of $newest cannot be copied" ;;
            "no commit")
                git -C "$FORKS/tree/$submodule" remote set-url origin "$FORKS/gone"
                release v2.4.0 "v1.1.0^{tree}"
                says="$submodule lacks the commit $newest" ;;
            "no clone")
                rm -rf "$FORKS/tree/$submodule"
                says="git submodule update --init --depth 1 $submodule" ;;
        esac
        tree_run check openwakeword --report
        [ "$rc, $(verdicts), $(grep -c '^has_update=true$' <<< "$out")" = "0, , 1" ] && [[ "$out" == *$says* ]] \
            && [[ "$out" == *"it is not known whether our patches would still apply"* ]] && [ -z "$(ls "$FORKS/tmp")" ] \
            || faults="$faults$what: exit $rc, $(paste -s -d ' ' - <<< "$out")"$'\n'
    done
    none_of "a version check that cannot try the patches says why, and nothing of any of them" \
        "a version check judges a patch without upstream's files or a merge base, or gives no reason" "$faults"
    settings=()
fi

log_blue "── the issue chooser's links ───────────────────────────────"
# With blank issues off, the new-issue page offers a reader the configured forms alone, so a contact
# link to that page leads back to them unless it opens one by its file name. `link_faults CONFIG` prints
# each link of the chooser's config that leads back, and each that names no form with a body.
CHOOSER=.github/ISSUE_TEMPLATE/config.yml
link_faults() {
    local text urls url form
    text=$(uncommented "$1")
    urls=$(sed -nE 's/^ *(- )?url: *//p' <<< "$text" | tr -d "\"'")
    [ -n "$urls" ] || echo "the config holds no contact link"
    while read -r url; do
        case "$url" in */issues/new|*/issues/new[/?]*) ;; *) continue ;; esac
        form=$(sed -nE 's|.*/issues/new[?](.*&)?template=([^&]+).*|\2|p' <<< "$url")
        if [ -n "$form" ]; then
            grep -qs '^body:' "$(dirname "$CHOOSER")/$form" || echo "$url names no form with a body"
        elif grep -q '^blank_issues_enabled: *false' <<< "$text"; then
            echo "$url leads back to the forms"
        fi
    done <<< "$urls"
}
none_of "each contact link leads to a page where a reader can write" \
    "a contact link leads to no page where a reader can write" "$(link_faults "$CHOOSER")"
finds link_faults "$CHOOSER" "a contact link to the bare new-issue page, in quotes, a comment behind it," \
    "leads back to the forms" -e 's|  url: (.*/issues/new).*|- url: "\1" # planted|'
finds link_faults "$CHOOSER" "a contact link to the chooser itself" "leads back to the forms" \
    -e 's|/issues/new|/issues/new/choose|'
finds link_faults "$CHOOSER" "a contact link to an absent form" "names no form with a body" \
    -e 's|/issues/new.*|/issues/new?title=planted\&template=absent.yml|'
finds link_faults "$CHOOSER" "a contact link to a file with no form body" "names no form with a body" \
    -e 's|/issues/new.*|/issues/new?template=config.yml|'
finds link_faults "$CHOOSER" "a commented-out contact link" "holds no contact link" -e 's/url:/# &/'
none_of "with blank issues on, a contact link may name no form" \
    "with blank issues on, a contact link that names no form is reported" \
    "$(link_faults <(sed -E -e 's/^(blank_issues_enabled:).*/\1 true/' \
        -e 's|/issues/new.*|/issues/new|' "$CHOOSER"))"

log_blue "── the release workflows do the same things ────────────────"
# A release starts on its own app's tag and build file, and hands that app to the reusable workflow, with
# the name its files begin with and both keystore secrets by name. An app with a DLC mode hands over
# `default` for a push, which has no value for the mode. The grants for the tag, the release and the
# provenance stand with the call, since a called workflow cannot raise what the calling job grants. The
# reusable workflow sets none itself, and no concurrency group: the run that calls it holds the group of
# its app. Its steps in PUBLISHING ask for a run that publishes: a push, or a dispatch that is told to.
# The gates stand ahead of the step that moves the tag, and behind it stand the delete and the create
# alone, so a gate that fails leaves the tag and the release as they are. The skip check, which stops at a
# draft, runs for a push to main alone, so that a dispatch can put a release in the draft's place.
# Every build checks the certificate of its APK, and fetches the history and the tags before it writes
# the changelog, which reads both. A run with nothing to build resolves no DLC mode. A gate on a published
# runtime stands for the APKs that leave the runtime out: of an app that downloads its runtimes, Whisper in
# every DLC mode and llama in `minimal`. The same goes for the digests that such an APK has to hold. The
# failure of a step ends the job, whichever step it is.
#
# `release_faults FILE...` prints what of the above does not hold, for a release or for the reusable
# workflow, and what release_of cannot read in it.
SKIP_CHECK="Detect versionCode bump (skip build if this version was already released)"
PUBLISHING=("Refuse to move a published tag" "Point the tag at this commit"
    "Delete existing release for a fresh publish date" "Attest build provenance" "Create GitHub Release")
release_faults() {
    local wf name app text line says
    for wf in "$@"; do
        name=$(basename "$wf" .yml)
        app=${name#release-}
        text=$(uncommented "$wf")
        if [ "$name" = "$(basename "$RELEASE_WF" .yml)" ]; then
            release_of "$wf" | sed -n "s/^unread in the steps: /$name has a condition that release_of cannot read: /p"
            [ "$(awk '/^    [^ ]/ { block = $1 } block == "secrets:" && /^      [^ ]/ { name = $1 }
                    block == "secrets:" && $1 == "required:" { print name, $2 }' <<< "$text")" = "\
RELEASE_KEYSTORE_BASE64: true
RELEASE_KEYSTORE_PASSWORD: true" ] || echo "$name does not require the two keystore secrets"
            ! grep -qE '^ *(permissions|concurrency):' <<< "$text" \
                || echo "$name sets permissions or a concurrency group, which are its caller's"
            ! grep -q continue-on-error <<< "$text" || echo "$name goes on after a step that fails"
            [ "$(grep -E '^ +(run: git fetch|- name: Generate CHANGELOG)' <<< "$text")" = "\
        run: git fetch --prune --unshallow --tags origin
      - name: Generate CHANGELOG.md" ] || echo "$name writes the changelog without the history and the tags"
            [ "$(sed -nE 's/^      - (name: )?//p' <<< "$text" | tail -n 9)" = "\
Generate SBOM
The published Whisper runtime matches this source
The published llama runtime matches this source
Native libraries satisfy each other
Refuse to move a published tag
Attest build provenance
Point the tag at this commit
Delete existing release for a fresh publish date
Create GitHub Release" ] || echo "$name does not end with its gates, the tag, the delete and the create, in that order"
            grep -qxF "        if: github.event_name == 'push' && github.ref == 'refs/heads/main'" \
                <<< "$(step "$wf" "$SKIP_CHECK")" || echo "$name does not run its skip check for a push to main alone"
            for line in "${PUBLISHING[@]}"; do
                grep -qxF "        if: steps.check_bump.outputs.changed != 'false' && $IF_PUBLISHED" \
                    <<< "$(step "$wf" "$line")" || echo "$name does not ask for a run that publishes: $line"
            done
            while IFS='|' read -r line says; do
                grep -qxF "        if: steps.check_bump.outputs.changed != 'false'$says" \
                    <<< "$(step "$wf" "$line")" || echo "$name does not run this step for the builds it is for and no other: $line"
            done <<'EOF'
Verify the APK is signed|
Deepen checkout for changelog|
Resolve DLC mode| && inputs.dlc-mode != ''
Verification assets are inside the APK| && steps.dlc.outputs.mode == 'minimal'
Verification assets of the Whisper runtime are inside the APK| && inputs.published-runtimes
The published Whisper runtime matches this source| && inputs.published-runtimes
The published llama runtime matches this source| && inputs.published-runtimes && steps.dlc.outputs.mode == 'minimal'
EOF
            continue
        fi
        release_of "$wf" | sed -n "s/^unread in the call: /$name has a line that release_of cannot read: /p"
        [ "$(awk '/^jobs:/ { f = 1; next } f && /^  [^ ]/ { print $1 }' <<< "$text")" = release: ] \
            || echo "$name has another job than the call"
        [ "$(awk '/^    [^ ]/ { on = $1 == "tags:"; next } /^  [^ ]/ { on = 0 } on' <<< "$text")" = "      - '$app-v[0-9]*'" ] \
            || echo "$name does not start on the version tags of its app alone"
        grep -qx "      artifact: Vox$(tr '[:lower:]' '[:upper:]' <<< "${app:0:1}")${app:1}" <<< "$text" \
            || echo "$name does not name its files after its app"
        [[ "$app" != commander && "$app" != vision ]] \
            || grep -qxF "      dlc-mode: \${{ inputs.dlc_mode || 'default' }}" <<< "$text" \
            || echo "$name does not hand over a DLC mode for a push"
        while IFS='|' read -r line says; do
            grep -qxF -- "${line//APP/$app}" <<< "$text" || echo "$name $says"
        done <<'EOF'
      - 'vox-APP/build.gradle.kts'|does not start on a push of its app's build file
      contents: write|does not grant what its tag and its release need
      id-token: write|does not grant the identity that signs the provenance
      attestations: write|does not grant what records the provenance
    uses: ./.github/workflows/reusable-release.yml|does not call the reusable release
      app: APP|releases another app than its own
      publish: ${{ inputs.publish == true }}|does not hand over whether a dispatch publishes
      RELEASE_KEYSTORE_BASE64: ${{ secrets.RELEASE_KEYSTORE_BASE64 }}|does not hand over the keystore
      RELEASE_KEYSTORE_PASSWORD: ${{ secrets.RELEASE_KEYSTORE_PASSWORD }}|does not hand over the keystore password
EOF
    done
}

# Six apps are published with the same stakes, and an input of the call can turn a gate off for one of
# them: five releases have it, and the sixth simply publishes green without it. Parity is asserted per
# release, with the missing pieces named, and the loop counts the releases so a renamed glob cannot
# quietly assert nothing.
#
# `missing_gates FILE` prints the gates that are not among the steps release_of gives for FILE.
missing_gates() {
    local name wf=$COPIES/gates missing=""
    name=$(basename "$1" .yml)
    release_of "$1" > "$wf"
    grep -q 'apksigner" verify' "$wf" || missing="$missing apksigner-verify"
    grep -q 'prerelease:' "$wf" || missing="$missing prerelease-flag"
    grep -q 'check pairing' "$wf" || missing="$missing native-pairing"
    grep -q 'release sbom' "$wf" || missing="$missing sbom"
    grep -q 'attest-build-provenance' "$wf" || missing="$missing attestation"
    # Vision is the one exemption, and it has to say so beside the input that turns the gate off. The gate
    # boots an x86_64 image and reaches arm64-v8a libraries through translation; vision is the only
    # app carrying OpenCV, and OpenCV does not survive that — the process dies right after
    # launch while the same APK runs on real arm64. No hosted runner can boot a real arm64 AVD
    # (Linux arm64 has no emulator package, arm64 macOS cannot nest the VM), so there is nowhere to
    # move it to. An exemption that is merely absent is indistinguishable from one somebody deleted,
    # so the absence must be argued in the file.
    if [ "$name" = "release-vision" ]; then
        grep -q 'check smoke' "$wf" && missing="$missing unexpected-smoke-gate"
        grep -q 'No smoke test here' "$1" || missing="$missing unexplained-smoke-exemption"
    else
        grep -q 'check smoke' "$wf" || missing="$missing smoke-gate"
    fi
    # A test step that swallows its own failure is a gate in name only.
    if grep -E 'gradlew.*[tT]est' "$wf" | grep -qE '\|\| (echo|true)'; then
        missing="$missing softened-tests"
    fi
    echo "$missing"
}
RELEASE_WF_COUNT=0
for wf in .github/workflows/release-*.yml; do
    name=$(basename "$wf" .yml)
    RELEASE_WF_COUNT=$((RELEASE_WF_COUNT + 1))
    none_of "$name: calls the reusable release for its app, with the grants and the secrets it needs" \
        "$name: does not call the reusable release as it has to" "$(release_faults "$wf")"
    missing=$(missing_gates "$wf")
    if [ -z "$missing" ]; then
        ok "$name: every release gate present"
    else
        bad "$name: missing$missing"
    fi
done
if [ "$RELEASE_WF_COUNT" -eq 6 ]; then
    ok "the parity loop saw all 6 release workflows"
else
    bad "the parity loop saw $RELEASE_WF_COUNT release workflows, expected 6"
fi
none_of "the reusable release requires both keystore secrets, runs its gates for the builds they are for and ahead of the tag, publishes from no dispatch unasked, and leaves its grants to the caller" \
    "the reusable release does not take a call as a release makes it" "$(release_faults "$RELEASE_WF")"

finds release_faults .github/workflows/release-expenses.yml "a call without the keystore password" \
    "does not hand over the keystore password" -e '/^      RELEASE_KEYSTORE_PASSWORD: /d'
finds release_faults .github/workflows/release-calendar.yml "a second pattern, for a tag that is no version" \
    "the version tags of its app alone" -e "/^ +- 'calendar-v/{p;s/-v.*/-v*'/;}"
finds release_faults .github/workflows/release-notes.yml "a hand-over of every secret" \
    "does not hand over the keystore" -e 's/^    secrets:$/& inherit/' -e '/^      RELEASE_KEYSTORE_/d'
finds release_faults .github/workflows/release-hub.yml "a job that may not sign" "the identity that signs" \
    -e 's/id-token: write/id-token: read/'
finds release_faults .github/workflows/release-calendar.yml "a job that may not record what it signs" \
    "what records the provenance" -e '/attestations: write/d'
finds release_faults .github/workflows/release-commander.yml "the app of another release" \
    "another app than its own" -e 's/app: commander/app: vision/'
finds release_faults .github/workflows/release-commander.yml "a file name in another case" \
    "not name its files after its app" -e 's/artifact: .*/artifact: Voxcommander/'
finds release_faults .github/workflows/release-vision.yml "a DLC mode that is empty on a push" "a DLC mode for a push" \
    -e "s/ \|\| 'default'//"
finds release_faults .github/workflows/release-hub.yml "an input whose name is quoted" "cannot read" \
    -e '/^      app: /{p;s/app: .*/"smoke-test": false/;}'
finds release_faults .github/workflows/release-vision.yml "a job beside the call" "another job than the call" \
    -e '/^  release:$/{p;s/release/planted/;}'
finds release_faults reusable-release "a keystore secret that a call may leave out" "require the two keystore secrets" \
    -e '/^    secrets:/,$ s/required: true/required: false/'
finds release_faults reusable-release "permissions of its own" "are its caller's" \
    -e 's/^    runs-on: .*/    permissions: read-all/'
finds release_faults reusable-release "a condition on the job" "cannot read" \
    -e 's/^    runs-on: .*/    if: inputs.smoke-test/'
finds release_faults reusable-release "a condition of another form on a step that is no gate" "cannot read" \
    -e '/name: Run unit tests/,/ if: /s/ if: .*/ if: contains(inputs.app, 1)/'
for line in "${PUBLISHING[@]}"; do
    finds release_faults reusable-release "a dropped condition of '$line'" "a run that publishes: $line" \
        -e "/name: $line$/,/ if: /s/ && \(github.*//"
    finds release_faults reusable-release "an inverted condition of '$line'" "a run that publishes: $line" \
        -e "/name: $line$/,/ if: /s/\(github.event_name !=/(github.event_name ==/"
done

finds release_faults reusable-release "a certificate step that a build skips" "no other: Verify the APK is signed" \
    -e "/name: Verify the APK is signed/,/ if: /s/!= 'false'/== 'false'/"
finds release_faults reusable-release "a step whose failure counts for nothing" "goes on after a step that fails" \
    -e '/name: Native libraries satisfy/{p;s/- name: .*/  continue-on-error: true/;}'
finds release_faults reusable-release "a changelog from a shallow checkout" "without the history and the tags" \
    -e '/name: Deepen checkout/,/ run: /d'
finds release_faults reusable-release "a checkout deepened after the changelog" "without the history and the tags" \
    -e '/name: Deepen checkout/,/ run: /{H;d;}' -e '/name: Upload artifact/{x;G;}'
finds release_faults reusable-release "a skip check on a dispatch from main" "its skip check for a push to main alone" \
    -e "/name: Detect versionCode/,/ if: /s/github\.event_name == 'push' && //"
finds release_faults reusable-release "a DLC mode resolved with nothing to build" "no other: Resolve DLC mode" \
    -e "/name: Resolve DLC mode/,/ if: /s/steps\.check_bump.* && //"
finds release_faults reusable-release "a gate behind the step that moves the tag" "in that order" \
    -e '/- name: Delete existing release/{h;s/- name: .*/- run: .\/scripts\/vox check planted/;p;g;}'
finds release_faults reusable-release "a llama gate for every DLC mode" "no other: The published llama" \
    -e "/name: The published llama/,/ if: /s/ && steps\.dlc.*//"
finds release_faults reusable-release "a llama gate for the APKs that hold the runtime" "no other: The published llama" \
    -e "/name: The published llama/,/ if: /s/mode == /mode != /"
finds release_faults reusable-release "a look for digests in the APKs that hold the libraries" \
    "no other: Verification assets are inside" \
    -e "/name: Verification assets are inside/,/ if: /s/mode == /mode != /"
finds release_faults reusable-release "a Whisper gate for one DLC mode" "no other: The published Whisper" \
    -e "/name: The published Whisper/,/ if: /s/( if: .*)/\1 \&\& steps.dlc.outputs.mode == 'full'/"

for off in false "false  # planted" False "\${{ false }}"; do
    finds missing_gates .github/workflows/release-hub.yml "a smoke test turned off by '$off'" "smoke-gate" \
        -e "/^      app: /{p;s/app: .*/smoke-test: $off/;}"
done
finds missing_gates .github/workflows/release-vision.yml "a smoke test turned off for no stated reason" \
    "unexplained-smoke-exemption" -e '/No smoke test here/d'
built="steps.check_bump.outputs.changed != 'false'"
for asks in "$built \&\& inputs.upload-artifact" "$built \&\& inputs.upload-artifact == true" \
        "$built \&\& inputs.dlc-mode == 'full'" "\${{ $built \&\& inputs.upload-artifact }}" ">-"; do
    finds missing_gates reusable-release "a gate with the condition ${asks//\\/}" "native-pairing" \
        -e "/name: Native libraries satisfy/,/ if: /s/ if: .*/ if: $asks/"
done

# The emulator action runs each line of its `script:` input as a separate `sh -c` — a multi-line
# script there is N independent commands, so an `if` block is a syntax error and a line
# continuation a stray argument, discovered only when the workflow actually runs. Logic belongs
# in scripts/; the action's input names one command.
for wf in .github/workflows/*.yml "$RELEASES"/*.yml; do
    grep -q 'android-emulator-runner' "$wf" || continue
    name=$(basename "$wf" .yml)
    if grep -qE '^[[:space:]]*script:[[:space:]]*[|>]' "$wf"; then
        bad "$name: multi-line script in the emulator action — each line runs as its own sh -c"
    else
        ok "$name: the emulator action gets a single-line script"
    fi
done

# A published tag is an address: the download link of its APK holds it, and the DLC downloader of a
# `minimal` Commander or Vision builds its URLs from the version it was compiled with. The guard that
# refuses to repoint one must exist in every release workflow, or a build at an unbumped version
# silently replaces the assets behind every one of those addresses.
#
# `releases_with PATTERN` prints the number of releases with a line that matches PATTERN.
releases_with() { grep -l "$1" "$RELEASES"/release-*.yml 2>/dev/null | wc -l | tr -d ' '; }
guarded=$(releases_with 'Refuse to move a published tag')
if [ "$guarded" -eq 6 ]; then
    ok "every release workflow refuses to move a published tag"
else
    bad "only $guarded of 6 release workflows carry the republish guard"
fi

# What a run publishes, and under which tag, follows from its ref. A run on a tag has that tag, and a run
# on a branch the version in the app's build file, whatever the name of the branch. The first step of a
# release stops a dispatch that would publish from another ref than main, and names the ref.
#
# `tag_faults FILE` prints each line of its table that the tag action does not match: the ref of the run,
# and what the action gives for an app at version 0.9-beta. `dispatch_faults FILE` prints each line of its
# table that the first step of a release does not match: the event, whether it asks to publish, the ref of
# the run, and what the step does.
scratch REFS
mkdir "$REFS/run" "$REFS/vox-planted"
echo 'versionName = "0.9-beta"' > "$REFS/vox-planted/build.gradle.kts"
tag_faults() {
    local ref want script said
    while IFS='|' read -r ref want; do
        script=$(run_block "$1" 1 \
            | sed -e 's/\${{ inputs\.app-prefix }}/planted/g' -e "s|\${{ github\.ref }}|$ref|g")
        : > "$REFS/output"
        (cd "$REFS" && GITHUB_REF=$ref GITHUB_REF_NAME=${ref#refs/*/} GITHUB_OUTPUT=$REFS/output \
            bash -eo pipefail -c "$script")
        said=$(paste -s -d ' ' "$REFS/output")
        [ "$said" = "$want" ] || echo "$ref gives ${said:-nothing}, and not $want"
    done <<'EOF'
refs/heads/main|tag=planted-v0.9-beta is_prerelease=true
refs/heads/feature/planted|tag=planted-v0.9-beta is_prerelease=true
refs/tags/planted-v0.8|tag=planted-v0.8 is_prerelease=false
EOF
}
dispatch_faults() {
    local first event told ref want out did
    first=$(uncommented "$1" | awk '/^ +steps:/ { f = 1 } f && /^ +- / { n++ } n == 1')
    ! grep -q '^        if:' <<< "$first" || echo "the first step runs on a condition"
    first=$(sed -n 's/^      - name: //p' <<< "$first")
    while IFS='|' read -r event told ref want; do
        did="goes on"
        if ! out=$(GITHUB_EVENT_NAME=$event TO_PUBLISH=$told GITHUB_REF=$ref run_step "$1" "$first" "$REFS/run"); then
            did=stops
            [[ "$(grep '^::error::' <<< "$out")" == *"$ref"* ]] || did="stops without a word of the ref"
        fi
        [ "$did" = "$want" ] || echo "a $event from $ref with publish $told $did"
    done <<'EOF'
workflow_dispatch|true|refs/heads/main|goes on
workflow_dispatch|true|refs/heads/feature/planted|stops
workflow_dispatch|true|refs/heads/main-planted|stops
workflow_dispatch|true|refs/tags/main|stops
workflow_dispatch|false|refs/heads/feature/planted|goes on
push|true|refs/tags/notes-v0.1|goes on
EOF
}
TAG_ACTION=.github/actions/compute-release-tag/action.yml
none_of "a run on a tag has that tag, and a run on any branch the version in the app's build file" \
    "a run has another tag than its ref or the app's build file gives" "$(tag_faults "$TAG_ACTION")"
none_of "a dispatch publishes from main alone: from any other ref its first step stops it, and names the ref" \
    "a dispatch that asks to publish is not judged by its ref" "$(dispatch_faults "$RELEASE_WF")"
finds tag_faults "$TAG_ACTION" "a branch that gives its name to the tag" "feature/planted gives tag=feature/planted" \
    -e 's|!= refs/tags/\*|== refs/heads/main|'
finds dispatch_faults reusable-release "a step ahead of the refusal" "from refs/heads/feature/planted with publish true goes on" \
    -e '/- name: Refuse to publish a dispatch/{h;s/- name: .*/- run: planted/;p;g;}'
finds dispatch_faults reusable-release "a dispatch from a tag let through" "from refs/tags/main with publish true goes on" \
    -e 's|!= refs/heads/main \]|= refs/heads/feature/planted ]|'

# The tag action, the SBOM, the F-Droid metadata and the library publish each grep an app's build file
# for the bare name versionName or versionCode, and take the first line that matches or all of them.
# One line of each name, a comment that names it included, gives every reader the same value.
#
# `version_line_faults FILE...` prints each file that does not hold one line of each name.
version_line_faults() {
    local file name lines
    for file in "$@"; do
        for name in versionName versionCode; do
            lines=$(grep -c "$name" "$file")
            [ "$lines" = 1 ] || echo "$file has ${lines:-no} $name lines"
        done
    done
}
APP_BUILDS=(vox-*/build.gradle.kts)
none_of "each of the ${#APP_BUILDS[@]} app build files has one versionName line and one versionCode line" \
    "an app build file does not have one versionName line and one versionCode line" \
    "$(version_line_faults "${APP_BUILDS[@]}"
        [ "${#APP_BUILDS[@]}" -eq "$RELEASE_WF_COUNT" ] \
            || echo "${#APP_BUILDS[@]} app build files for $RELEASE_WF_COUNT release workflows")"
for file in "${APP_BUILDS[@]}"; do
    for name in versionName versionCode; do
        finds version_line_faults "$file" "a second $name line" "has 2 $name lines" \
            -e "/$name/{p;s|.*|// $name|;}"
    done
done

log_blue "── what a release says and who signs it ────────────────────"
# `release_run FILE TAG STEP DIR` runs a step of FILE in DIR as `run_step` does, for the release of TAG.
# FILE is a release, or a copy of the reusable workflow, which is read as the release of Notes gets it.
scratch ISSUED
release_run() {
    release_of "$1" | sed -e "s|\${{ steps\.version\.outputs\.tag }}|$2|g" \
        -e 's|\${{ github\.repository }}|planted/repository|g' > "$ISSUED/workflow.yml"
    run_step "$ISSUED/workflow.yml" "$3" "$4"
}

none_of "no workflow has GitHub generate notes, which list the changes of every app" \
    "a workflow has GitHub generate notes, which list the changes of every app" \
    "$(grep -l generate_release_notes "${every_workflow[@]}")"

# A changelog begins at the newest version among the tags of its own app in the history before the
# release, less the tag of the release itself: one without a published release is moved forward. A tag
# with no number behind its `-v` is no version.
#
# `changelog_faults FILE` prints each line of its table that the changelog of FILE does not match: where
# a release is made, its tag, the tag the changelog begins at, and how many changes it lists. The
# repository has the commits one to five on main, one beside the last and one on top of the first, each
# a change to three apps.
changelog_fixture() (
    set -e
    git() { GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 command git -c user.email=t@t -c user.name=t "$@"; }
    change() {
        local tag
        echo "$1" | tee vox-notes/file vox-commander/file > vox-hub/file
        git add .
        git commit -qm "feat: $1"
        for tag in "${@:2}"; do git tag "$tag"; done
    }
    git init -q "$1"
    cd "$1"
    git checkout -q -b main
    mkdir vox-notes vox-commander vox-hub
    change one notes-v0.1 commander-v0.9-beta
    change two notes-v0.2-beta.10
    change three notes-v0.2-beta.1 notes-v0.2-beta.2
    change four notes-v0.2 notes-vnext
    git checkout -q -b beside
    change beside notes-v0.9 commander-v1.0
    git checkout -q main
    change five
    git checkout -q -b patched notes-v0.1
    change patched
)
changelog_faults() {
    local repo=$ISSUED/repo app at tag from changes want said
    app=$(basename "$1" .yml)
    app=${app#release-}
    [ "$app" != reusable-release ] || app=notes
    while IFS='|' read -r at tag from changes; do
        [ "${tag%-v*}" = "$app" ] || continue
        git -C "$repo" checkout -q "$at"
        rm -f "$repo/CHANGELOG.md"
        release_run "$1" "$tag" "Generate CHANGELOG.md" "$repo" > /dev/null
        said=$(awk '/^https:/ { link = $0; sub(/.*planted\/repository\/(commits\/)?/, "", link) }
            /^- feat: / { n++ } END { print link " with " (n + 0) }' "$repo/CHANGELOG.md" 2>&1)
        want="${from:+compare/$from...}$tag with $changes"
        [ "$said" = "$want" ] || echo "$tag on $at gives $said, and not $want"
    done <<'EOF'
main|notes-v1.0|notes-v0.2|1
patched|notes-v0.1.1|notes-v0.1|1
main|notes-v0.2|notes-v0.2-beta.10|3
notes-v0.2|notes-v0.3|notes-v0.2-beta.10|2
notes-v0.1|notes-v0.1||1
main|commander-v0.10-beta|commander-v0.9-beta|4
main|hub-v0.1||5
EOF
}
changelog_fixture "$ISSUED/repo" > "$ISSUED/log" 2>&1; rc=$?
if [ "$rc" -ne 0 ]; then
    bad "no throwaway repository for the changelogs: the tag they begin at is untested" "$(tail -1 "$ISSUED/log")"
else
    for app in notes commander hub; do
        none_of "$app: a changelog begins at the app's own newest tag before the release" \
            "$app: a changelog does not begin at the app's own newest tag before the release" \
            "$(changelog_faults ".github/workflows/release-$app.yml")"
    done
    finds changelog_faults reusable-release "a tag that is not in the history of the release" \
        "gives compare/notes-v0.9..." -e 's/ --merged HEAD\^//'
    finds changelog_faults reusable-release "a tag of the release compared as a pattern" \
        "gives compare/notes-v0.1...notes-v0.2 with" -e 's/grep -vxF/grep -v/'
    finds changelog_faults reusable-release "a pre-release taken as later than its final release" \
        "gives compare/notes-v0.2-beta.10...notes-v1.0 with" -e 's/ -c versionsort\.suffix=-//'
fi

# An APK passes when apksigner verifies it and its one signer has the certificate whose digest the step
# names. The stand-in for apksigner prints the lines apksigner has for a signer. It calls the one signer
# of an APK `Signer #1` up to build-tools 36. From 37 on it names the newest signature scheme of the APK:
# `V3.0 Signer:` with a v3 signature, `V2 Signer:` with none newer than v2.
#
# `signature_faults FILE` prints each line of its table that the step does not match: what it does, the
# exit code of apksigner, and what that prints a digest of, the expected one (KEY) or another (OTHER).
# A step that fails has to show the expected digest and each one it was given.
APKSIGNER=$ISSUED/sdk/build-tools/36.0.0/apksigner
mkdir -p "${APKSIGNER%/*}" "$ISSUED/signed"
cat > "$APKSIGNER" <<'EOF'
#!/bin/bash
[ "$*" = "verify --print-certs VoxNotes-notes-v0.1.apk" ] || exit 64
cat "$0.printed"
exit "$(cat "$0.exit")"
EOF
chmod +x "$APKSIGNER"
signature_faults() {
    local key other does code items out rc verdict digest
    key=$(step "$1" "Verify the APK is signed" | sed -n 's/^ *EXPECTED_CERTIFICATE: //p')
    [[ "$key" =~ ^[0-9a-f]{64}$ ]] || echo "expects no SHA-256 digest: ${key:-none}"
    other=$(printf '%064d' 0)
    while IFS='|' read -r does code items; do
        echo "$code" > "$APKSIGNER.exit"
        awk -F ';' -v KEY="$key" -v OTHER="$other" '{
            for (i = 1; i <= NF; i++) {
                digest = ($i ~ / KEY$/) ? KEY : OTHER
                sub(/ [A-Z]+$/, "", $i)
                print $i " DN: CN=Planted\n" $i " SHA-256 digest: " digest "\n" $i " SHA-1 digest: 0\n" $i " MD5 digest: 0"
            }
        }' <<< "$items" > "$APKSIGNER.printed"
        out=$(ANDROID_HOME=$ISSUED/sdk release_run "$1" notes-v0.1 "Verify the APK is signed" "$ISSUED/signed"); rc=$?
        verdict=passes
        if [ "$rc" -ne 0 ]; then
            verdict=fails
            for digest in "$key" $(grep -oE '[0-9a-f]{64}$' "$APKSIGNER.printed"); do
                [[ "$(grep '^::error::' <<< "$out")" == *"$digest"* ]] || verdict="fails without a word of $digest"
            done
        fi
        [ "$verdict" = "$does" ] || echo "$verdict on exit $code with ${items:-no signer}"
    done <<'EOF'
passes|0|Signer #1 certificate KEY
passes|0|V3.0 Signer: certificate KEY
passes|0|Signer #1 certificate KEY;Signer #1 public key OTHER;Source Stamp Signer certificate OTHER
fails|0|Signer #1 certificate OTHER
fails|0|V3.0 Signer: certificate OTHER
fails|0|Signer #1 certificate KEY;Signer #2 certificate OTHER
fails|0|V3.0 Signer: certificate OTHER;Source Stamp Signer: certificate KEY
fails|0|
fails|1|Signer #1 certificate KEY
EOF
}
none_of "a release passes an APK that is signed with the expected certificate alone, and names both digests of any other" \
    "a release does not judge an APK by the certificate it is signed with" "$(signature_faults "$RELEASE_WF")"
finds signature_faults reusable-release "a failure of apksigner that counts for nothing" "passes on exit 1" \
    -e 's/\|\| STATUS=.*/|| true/'
finds signature_faults reusable-release "a source stamp taken for a signer" "Source Stamp Signer certificate OTHER" \
    -e 's, && !/\^Source Stamp /,,'
finds signature_faults reusable-release "a second signer left unread" "with Signer #1 certificate KEY;Signer #2 certificate OTHER" \
    -e "s/paste -sd ' ' -/head -n 1/"

log_blue "── the smoke check judges the app's own process ────────────"
# `vox check smoke` on a stub adb: the app is alive, and the crash buffer is the file crashes,
# which adb fails to read when there is none.
# `java_crash NAME` and `native_crash NAME` print what Android logs for the death of the process NAME,
# with the app's own code in the trace whatever the name. `smoke_verdict` prints `up` for exit 0,
# `crashed` for exit 1 with a recorded crash, `unread` for exit 1 with no buffer to judge, and else what
# the run printed.
scratch SMOKE
mkdir "$SMOKE/bin"
: > "$SMOKE/app.apk"
cat > "$SMOKE/bin/adb" <<'EOF'
#!/bin/bash
case "$*" in
    "install -r "*|"logcat -c"|"shell monkey "*) ;;
    "shell pidof com.voxapps.notes") echo 4242 ;;
    "logcat -d -b crash") cat "$(dirname "$0")/../crashes" ;;
    *) exit 1 ;;
esac
EOF
chmod +x "$SMOKE/bin/adb"
java_crash() {
    printf '12-22 10:00:00.000  4343  4343 E AndroidRuntime: %s\n' "FATAL EXCEPTION: main" \
        "Process: $1, PID: 4343" "java.lang.IllegalStateException: planted" \
        "    at com.voxapps.notes.MainActivity.onCreate(MainActivity.kt:7)"
}
native_crash() {
    printf '12-22 10:00:00.000  4343  4343 F DEBUG   : %s\n' \
        "pid: 4343, tid: 4350, name: worker  >>> $1 <<<" \
        "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0" \
        "      #00 pc 0000000000000abc  /data/app/com.voxapps.notes-1/lib/arm64/libplanted.so"
}
smoke_verdict() {
    local out rc
    out=$(PATH="$SMOKE/bin:$PATH" VOX_SMOKE_WAIT=0 \
        ./scripts/vox check smoke "$SMOKE/app.apk" com.voxapps.notes 2>&1); rc=$?
    case "$rc:$out" in
        0:*) echo up ;;
        1:*"A crash was recorded for com.voxapps.notes"*) echo crashed ;;
        1:*"The crash buffer could not be read"*) echo unread ;;
        *) echo "exit $rc: $out" ;;
    esac
}
for kind in java native; do
    for name in com.voxapps.notes.helper org.com.voxapps.notes com.voxapps.notes:probe comxvoxapps.notes; do
        "${kind}_crash" "$name"
    done > "$SMOKE/crashes"
    verdict=$(smoke_verdict)
    if [ "$verdict" = up ]; then
        ok "vox check smoke: a $kind crash of a process whose name only contains the id does not fail it"
    else
        bad "vox check smoke: a $kind crash of a process whose name only contains the id fails it" "$verdict"
    fi
    "${kind}_crash" com.voxapps.notes >> "$SMOKE/crashes"
    verdict=$(smoke_verdict)
    if [ "$verdict" = crashed ]; then
        ok "vox check smoke: a $kind crash of the app's own process fails it"
    else
        bad "vox check smoke: a $kind crash of the app's own process does not fail it" "$verdict"
    fi
done
# More than a pipe holds, so a reader that stops at the first match cuts adb off.
{ java_crash com.voxapps.notes; for _ in {1..1000}; do native_crash org.example.other; done; } \
    > "$SMOKE/crashes"
verdict=$(smoke_verdict)
if [ "$verdict" = crashed ]; then
    ok "vox check smoke: a crash of the app ahead of a long crash buffer fails it"
else
    bad "vox check smoke: a crash of the app ahead of a long crash buffer does not fail it" "$verdict"
fi
rm "$SMOKE/crashes"
verdict=$(smoke_verdict)
if [ "$verdict" = unread ]; then
    ok "vox check smoke: a crash buffer that adb cannot read fails it"
else
    bad "vox check smoke: a crash buffer that adb cannot read does not fail it" "$verdict"
fi

log_blue "── the follow-ups of a release start on its name ───────────"
# workflow_run triggers match on the display name. Renaming a release workflow silently detaches
# its F-Droid deploy and its row of the README table: GitHub does not warn about a trigger that
# matches nothing — the follow-up just stops firing for that app.
#
# `trigger_faults FILE` prints each name that the triggers of FILE and the releases in $RELEASES do not
# hold equally often. A release without a name stands there by its file, which no trigger names.
DEPLOY=.github/workflows/deploy-fdroid.yml
FOLLOW_UPS=("$DEPLOY" .github/workflows/update-readme-releases.yml)
trigger_faults() {
    local wf name
    name=$(basename "$1" .yml)
    LC_ALL=C comm -3 \
        <(for wf in "$RELEASES"/release-*.yml; do
              sed -n 's/^name: //p' "$wf" | grep . || basename "$wf"
          done | tr -d "\"'" | LC_ALL=C sort) \
        <(uncommented "$1" | awk '
              f && /^ *- / { sub(/^ *- */, ""); print; next }
              f && NF { exit }
              $1 == "workflows:" { f = 1 }' | tr -d "\"'" | LC_ALL=C sort) \
        | sed -e $'s/^\t/'"$name has a trigger too many: /" -e t -e "s/^/$name has no trigger for: /"
}
# The releases with that of Hub under a new name, and beside them one without a name.
mkdir "$COPIES/planted"
cp "$RELEASES"/release-*.yml "$COPIES/planted"
sed 's/^name: .*/name: Planted/' "$RELEASES/release-hub.yml" > "$COPIES/planted/release-hub.yml"
sed '/^name: /d' "$RELEASES/release-hub.yml" > "$COPIES/planted/release-nameless.yml"
hub=$(sed -n 's/^name: //p' "$RELEASES/release-hub.yml")
notes=$(sed -n 's/^name: //p' "$RELEASES/release-notes.yml")
for wf in "${FOLLOW_UPS[@]}"; do
    name=$(basename "$wf" .yml)
    none_of "$name starts on the name of each of the $RELEASE_WF_COUNT release workflows, once each" \
        "$name does not start on the name of each release workflow, once each" "$(trigger_faults "$wf")"
    finds trigger_faults "$name" "a trigger on a name that no release has" \
        "$name has a trigger too many: Planted" -e "/$hub/{p;s/$hub/Planted/;}"
    finds trigger_faults "$name" "a release named twice" "$name has a trigger too many: $hub" -e "/$hub/p"
    finds trigger_faults "$name" "a release named twice in place of another" \
        "$name has no trigger for: $hub" -e "s/$hub/$notes/"
    finds trigger_faults "$name" "an empty list of triggers" "$name has no trigger for: $hub" \
        -e '/workflows:/,/types:/{/^ +- /d;}'
    faults=$(RELEASES=$COPIES/planted trigger_faults "$wf")
    if [[ "$faults" == *"no trigger for: Planted"*"no trigger for: release-nameless.yml"* ]]; then
        ok "a release under a new name and one without a name, neither in $name, are found"
    else
        bad "a release under a new name or one without a name, neither in $name, is NOT found" "$faults"
    fi
done

# The deploy pushes to another repository, on which the workflow token has no right: FDROID_REPO_TOKEN
# is the one token its checkout takes, and a run without that secret stops at its first step. A release
# run whose version is out already skips its build step and still succeeds, so the deploy asks for the
# conclusion of that step and goes no further on `skipped`. Runs that deploy share one group, where a
# later one waits; a run that is stopped names a group of its own.
#
# `deploy_faults FILE` prints what of the above does not hold. It runs the first two scripts of the
# workflow in an empty directory, where the one command beside the shell's own is a gh that answers
# $BUILD_STEP to a request for that step of the release run, and fails on any other and when $BUILD_STEP
# is `down`: whatever step stands there, it finds no git, no rm and no script of this repository.
run_alone() { (cd "$GUARD/empty" && env -i PATH="$GUARD/bin" "${@:2}" /bin/bash -e -c "$1") > /dev/null 2>&1; }
deploy_faults() {
    local text first step wf state out jobs
    text=$(uncommented "$1")
    [ "$(sed -nE 's/^ +token: *//p' <<< "$text")" = "\${{ secrets.FDROID_REPO_TOKEN }}" ] \
        || echo "the F-Droid checkout takes another token than FDROID_REPO_TOKEN"

    first=$(awk '/^ +steps:/ { f = 1 } f && /^ +- / { n++ } n == 1' <<< "$text")
    if [[ "$first" != *"FDROID_REPO_TOKEN: \${{ secrets.FDROID_REPO_TOKEN }}"* ]] \
            || run_alone "$(run_block "$1" 1)" FDROID_REPO_TOKEN="" \
            || ! run_alone "$(run_block "$1" 1)" FDROID_REPO_TOKEN=set; then
        echo "the first step does not stop a run without FDROID_REPO_TOKEN, and that run alone"
    fi

    jobs=$(sed -nE 's/^ +JOBS: *//p' <<< "$text")
    for state in skipped success down; do
        : > "$GUARD/output"
        run_alone "$(run_block "$1" 2)" BUILD_STEP="$state" JOBS="$jobs" GITHUB_OUTPUT="$GUARD/output" \
            || echo "the check of the release run fails on: $state"
        out=$(cat "$GUARD/output")
        case "$state:$out" in
            skipped:built=false | success: | down:) ;;
            *) echo "a release run whose build step reads $state gives: ${out:-nothing}" ;;
        esac
    done
    grep -qE "^ +if: needs\.check\.outputs\.built != 'false'$" <<< "$text" \
        && grep -qE '^ +built: .*[{] steps\.release_run\.outputs\.built }}$' <<< "$text" \
        || echo "no job waits for the check of the release run"
    # A run that waits for the group replaces the one that waited before it.
    ! grep -q '^concurrency:' <<< "$text" || echo "a run with nothing to deploy enters the concurrency group"
    [ "$(awk '/^  [^ ]/ { job = $1 } job == "sync:"' <<< "$text" | grep -A2 '^    concurrency:$')" = "\
    concurrency:
      group: \${{ needs.check.result == 'success' && needs.check.outputs.built != 'false' && 'deploy-fdroid-metadata' || github.run_id }}
      cancel-in-progress: false" ] \
        || echo "the runs that deploy do not wait for each other in one group that a stopped run stays out of"

    step=$(sed -nE 's/.*endswith\("([^"]+)"\).*/\1/p' <<< "$text")
    for wf in "$RELEASES"/release-*.yml; do
        [ -n "$step" ] && [ "$(grep -A1 -E "^ +- name: .*$step$" "$wf" \
            | grep -cE "^ +(- name: |if: steps\.check_bump\.outputs\.changed != 'false'$)")" -eq 2 ] \
            || echo "$(basename "$wf") has no build step, skipped with check_bump, that ends in: ${step:-nothing}"
    done
}
scratch GUARD
mkdir "$GUARD/bin" "$GUARD/empty"
cat > "$GUARD/bin/gh" <<'EOF'
#!/bin/bash
case "$*" in
    'api repos/${{ github.repository }}/actions/runs/${{ github.event.workflow_run.id }}/jobs --jq'\
' .jobs[].steps[] | select(.name | endswith("'*'")) | .conclusion') ;;
    *) exit 1 ;;
esac
[ "$BUILD_STEP" != down ] && echo "$BUILD_STEP"
EOF
chmod +x "$GUARD/bin/gh"
none_of "deploy-fdroid stops without its secret, skips after a release run that built nothing, and deploys one run at a time" \
    "deploy-fdroid runs without its secret, after a release run that built nothing, or two runs at a time" \
    "$(deploy_faults "$DEPLOY")"
finds deploy_faults deploy-fdroid "a fallback to the workflow token" "takes another token" \
    -e '/ token: /s/ \}\}$/ || secrets.GITHUB_TOKEN }}/'
finds deploy_faults deploy-fdroid "a first step that ignores the missing secret" "the first step does not stop" \
    -e 's/exit 1$/exit 0/'
finds deploy_faults deploy-fdroid "a deploy that waits for no check" "no job waits" -e '/needs\.check\.outputs/d'
finds deploy_faults deploy-fdroid "a concurrency group over the whole workflow" "enters the concurrency group" \
    -e 's/^ +concurrency:/concurrency:/'
finds deploy_faults deploy-fdroid "a build step under another name" "release-hub.yml has no build step" \
    -e 's/endswith\("/&planted /'
finds deploy_faults deploy-fdroid "a request for another field of the step" "reads skipped gives: nothing" \
    -e "s/ \.conclusion'/ .status'/"
finds deploy_faults deploy-fdroid "a request for another run" "reads skipped gives: nothing" \
    -e 's/github\.event\.workflow_run\.id/github.run_id/'
finds deploy_faults deploy-fdroid "a group per run" "do not wait for each other" \
    -e "s/'deploy-fdroid-metadata'/github.run_id/"
finds deploy_faults deploy-fdroid "a deploy that cancels the one in progress" "do not wait for each other" \
    -e 's/cancel-in-progress: false/cancel-in-progress: true/'

# The F-Droid repository holds the metadata of apps from other repositories beside that of the six apps
# here. The sync replaces the folder of each app that the generator wrote, keeps the changelogs that
# only the deployed folder has, and leaves every other folder as it is.
#
# `metadata_faults FILE` prints what of that does not hold. It runs the third script of the workflow in
# a tree of its own, where the generator is a stub that writes one app and git does nothing.
metadata_faults() {
    local tree=$GUARD/sync step ours=fdroid-repo/metadata/com.voxapps.notes/en-US
    local theirs=fdroid-repo/metadata/com.example.other/en-US
    step=$(run_block "$1" 3)
    rm -rf "$tree"
    mkdir -p "$tree/bin" "$tree/scripts" "$tree/$ours/changelogs" "$tree/$ours/phoneScreenshots" \
        "$tree/$theirs/changelogs"
    printf '#!/bin/bash\n' > "$tree/bin/git"
    cat > "$tree/scripts/vox" <<'EOF'
#!/bin/bash
rm -rf metadata
mkdir -p metadata/com.voxapps.notes/en-US/changelogs
echo fresh > metadata/com.voxapps.notes/en-US/summary.txt
echo fresh > metadata/com.voxapps.notes/en-US/changelogs/2.txt
EOF
    chmod +x "$tree/bin/git" "$tree/scripts/vox"
    echo old | tee "$tree/$ours/summary.txt" "$tree/$ours/changelogs/1.txt" "$tree/$ours/changelogs/2.txt" \
        "$tree/$ours/phoneScreenshots/1.png" "$tree/$theirs/summary.txt" "$tree/$theirs/changelogs/1.txt" \
        > /dev/null
    (cd "$tree" && PATH="$tree/bin:$PATH" /bin/bash -e -c "$step") > /dev/null 2>&1 \
        || echo "the sync fails"
    [ "$(cat "$tree/$theirs/summary.txt" "$tree/$theirs/changelogs/1.txt" 2>&1)" = $'old\nold' ] \
        || echo "the sync changes the metadata of an app from another repository"
    [ "$(cat "$tree/$ours/changelogs/1.txt" 2>&1)" = old ] || echo "the sync loses an earlier changelog"
    [ "$(cat "$tree/$ours/summary.txt" "$tree/$ours/changelogs/2.txt" 2>&1)" = $'fresh\nfresh' ] \
        || echo "the sync keeps an old text in place of the fresh one"
    [ ! -e "$tree/$ours/phoneScreenshots/1.png" ] || echo "the sync keeps a screenshot that is gone here"
}
none_of "deploy-fdroid replaces the metadata of the apps generated here, keeps their changelogs, and touches no other app" \
    "deploy-fdroid does not sync the metadata of the apps generated here alone" "$(metadata_faults "$DEPLOY")"
finds metadata_faults deploy-fdroid "a sync that clears every app" "an app from another repository" \
    -e 's|rm -rf "[$]deployed"|rm -rf fdroid-repo/metadata/*|'
finds metadata_faults deploy-fdroid "a sync that carries no changelog over" "loses an earlier changelog" \
    -e 's|^( +)cp "[$]deployed[$]f" .*|\1:|'
finds metadata_faults deploy-fdroid "a deployed changelog that wins over the fresh one" "keeps an old text" \
    -e '/\[ ! -e "[$]fresh[$]f" \]/d'
finds metadata_faults deploy-fdroid "a sync that removes nothing" "keeps a screenshot" \
    -e '/rm -rf "[$]deployed"/d'

# A release that calls nothing has no steps, whatever its own file says of it, so no check of the
# releases may pass on one. `hollow_passes` makes such a release of Hub and prints each check that does.
hollow_passes() {
    local RELEASES=$COPIES/hollow hub=$COPIES/release-hub.yml wf
    mkdir "$RELEASES"
    cp "$1"/release-*.yml "$RELEASES"
    sed '/^    uses: /d' .github/workflows/release-hub.yml > "$hub"
    release_of "$hub" > "$RELEASES/release-hub.yml"
    [ -n "$(release_faults "$hub")" ] || echo "the call"
    [ -n "$(missing_gates "$hub")" ] || echo "the gates"
    [ "$(releases_with 'Refuse to move a published tag')" -eq 5 ] || echo "the republish guard"
    for wf in "${FOLLOW_UPS[@]}"; do
        [ -n "$(trigger_faults "$wf")" ] || echo "the triggers of $wf"
    done
    [[ "$(deploy_faults "$DEPLOY")" == *"release-hub.yml has no build step"* ]] || echo "the build step"
    [ -n "$(init_faults "$RELEASES/release-hub.yml")" ] || echo "the submodules"
    [ -n "$(ndk_faults "$RELEASES/release-hub.yml")" ] || echo "the NDK"
}
none_of "a release that calls nothing passes no check of the releases" \
    "a release that calls nothing passes a check of the releases" "$(hollow_passes "$RELEASES")"

log_blue "── writer and reader agree on the library lists ────────────"
# Each list exists in more than one place: what the build excludes, what the app loads, what the
# publish script uploads, what the release gate looks for. Nothing but these assertions ties the
# copies together, and a name missing from one of them can leave an install without that library.
# The end marker is a line that is only `)` or `),` — a `)` inside a comment must not close the
# range early. The grep takes every quoted library name in the range, one in a comment too, and keeps
# prose out of the list.
# so_seq prints the names in the order the file lists them; so_list sorts them, for the copies
# where only membership counts.
so_seq() {
    sed -n "/$2/,/^[[:space:]]*),\{0,1\}[[:space:]]*$/p" "$1" \
        | grep -oE '"lib[A-Za-z0-9._-]+\.so"' | tr -d '"'
}
so_list() { so_seq "$1" "$2" | sort; }

WEM="vox-commander/src/main/java/com/voxapps/commander/data/remote/WhisperEngineManager.kt"
W_KT=$(so_list "$WEM" 'WHISPER_LIBS = listOf(')
W_GRADLE=$(so_list vox-commander/build.gradle.kts 'val whisperLibs = listOf(')
W_PUB=$(grep -m1 '^LIBS=' scripts/publish_whisper_libs.sh | grep -oE '"[^"]+\.so"' | tr -d '"' | sort)
W_CHECK=$(grep -m1 '^LIBS=' scripts/check_whisper_published.sh | grep -oE '"[^"]+\.so"' | tr -d '"' | sort)
w_count=$(printf '%s\n' "$W_KT" | grep -c . || true)
if [ "$w_count" -eq 2 ] && [ "$W_KT" = "$W_GRADLE" ] && [ "$W_KT" = "$W_PUB" ] && [ "$W_KT" = "$W_CHECK" ]; then
    ok "the whisper lib list agrees across its four copies (2 libs)"
else
    bad "whisper lib list drift across engine/build/publish/gate" \
        "kt=[${W_KT//$'\n'/ }] gradle=[${W_GRADLE//$'\n'/ }] publish=[${W_PUB//$'\n'/ }] gate=[${W_CHECK//$'\n'/ }]"
fi

# In the Kotlin copy order is load semantics: the list is walked into System.load() calls and
# libwhisper.so NEEDs libomp.so, so libomp must come first. The other copies only name files.
first=$(so_seq "$WEM" 'WHISPER_LIBS = listOf(' | head -1)
if [ "$first" = "libomp.so" ]; then
    ok "the engine loads libomp before libwhisper"
else
    bad "WHISPER_LIBS no longer loads libomp first — libwhisper cannot resolve its dependency" \
        "first listed: ${first:-nothing}"
fi

LEM="vox-commander/src/main/java/com/voxapps/commander/data/remote/LlamaEngineManager.kt"
L_KT=$(so_list "$LEM" 'LLAMA_LIBS = listOf(')
L_GRADLE=$(so_list vox-commander/build.gradle.kts 'val llamaLibs = listOf(')
L_PUB=$(grep -m1 '^LIBS=' scripts/publish_llama_libs.sh | grep -oE '"[^"]+\.so"' | tr -d '"' | sort)
L_CHECK=$(grep -m1 '^LIBS=' scripts/check_llama_published.sh | grep -oE '"[^"]+\.so"' | tr -d '"' | sort)
l_count=$(printf '%s\n' "$L_KT" | grep -c . || true)
if [ "$l_count" -eq 1 ] && [ "$L_KT" = "$L_GRADLE" ] && [ "$L_KT" = "$L_PUB" ] && [ "$L_KT" = "$L_CHECK" ]; then
    ok "the llama lib list agrees across its four copies (1 lib)"
else
    bad "llama lib list drift across engine/build/publish/gate" \
        "kt=[${L_KT//$'\n'/ }] gradle=[${L_GRADLE//$'\n'/ }] publish=[${L_PUB//$'\n'/ }] gate=[${L_CHECK//$'\n'/ }]"
fi

C_GRADLE=$(so_list vox-commander/build.gradle.kts 'val dlcLibs = listOf(')
C_KT=$(so_list vox-commander/src/main/java/com/voxapps/commander/data/remote/NativeLibManager.kt 'libs = listOf(')
c_count=$(printf '%s\n' "$C_KT" | grep -c . || true)
if [ "$c_count" -eq 3 ] && [ "$C_GRADLE" = "$C_KT" ]; then
    ok "commander's DLC list agrees between build and loader (3 libs)"
else
    bad "commander dlcLibs and NativeLibManager.libs disagree" \
        "gradle=[${C_GRADLE//$'\n'/ }] kt=[${C_KT//$'\n'/ }]"
fi

# The task that stages those libraries is one class with one registration, which both apps configure.
staging=$(git grep --untracked -hcE 'class StageDlcLibs|register<StageDlcLibs>' -- 'build-logic/*.kt' 'build-logic/*.kts' \
    | awk '{ n += $1 } END { print n + 0 }')
elsewhere=$(git grep --untracked -lE 'class StageDlcLibs|register<StageDlcLibs>' -- '*.kt' '*.kts' ':!build-logic')
if [ "$staging" -eq 2 ] && [ -z "$elsewhere" ]; then
    ok "the DLC staging task is defined and registered once, in build-logic"
else
    bad "the DLC staging task is not defined and registered once, in build-logic" \
        "lines in build-logic: $staging, files elsewhere: ${elsewhere//$'\n'/ }"
fi

# The release workflows name that task, the folder it stages to and its digest asset, the DLC publish
# reads the folder and the list, and the app reads the asset: each name is the one build-logic gives.
# build-logic wires the task into the release of `minimal`, the mode that downloads, and of no other.
dlc_name() { sed -nE "s/.*$1\"([^\"]+)\".*/\1/p" "build-logic/src/main/kotlin/$2"; }
dlc_name_faults() {
    local task folder digests asset app text
    task=$(dlc_name 'register<StageDlcLibs>\(' voxapps.dlc-libs.gradle.kts)
    folder=$(dlc_name 'stagingDir\.set\(.*dir\(' voxapps.dlc-libs.gradle.kts)
    digests=$(dlc_name 'assetsDir\.set\(.*dir\(' voxapps.dlc-libs.gradle.kts)
    asset=$(dlc_name 'File\(assets, ' StageDlcLibs.kt)
    [ -n "$task" ] && [ -n "$folder" ] && [ -n "$digests" ] && [ -n "$asset" ] \
        || echo "not found in build-logic: task [$task], folder [$folder], digests [$digests], asset [$asset]"
    [ "$(grep -ohE 'findProperty\("voxDlc"\).*' build-logic/src/main/kotlin/*)" \
            = 'findProperty("voxDlc") == "minimal" && variant.buildType == "release") {' ] \
        || echo "build-logic does not pack the digests for a \`minimal\` release alone"
    for text in "$folder" "$digests/$asset"; do
        grep -qF "\"vox-\$APP/build/$text\"" scripts/publish_essential_libs.sh \
            || echo "the DLC publish does not read build/$text"
    done
    grep -qwF -- "$task" "$RELEASE_WF" || echo "the reusable release does not name the task $task"
    for app in commander vision; do
        text=$(cat "$RELEASES/release-$app.yml")
        [[ "$text" == *"id: dlc"* ]] || echo "release-$app hands over no DLC mode"
        [[ "$text" == *"--with-libs vox-$app/build/$folder"[\ \"]* ]] \
            || echo "release-$app does not check the libraries in build/$folder"
        [[ "$text" == *"format('vox-{0}/build/$folder/*.so', inputs.app)"* ]] \
            || echo "release-$app does not upload build/$folder"
        [[ "$text" == *"\"assets/$asset\""* ]] || echo "release-$app does not look for assets/$asset"
    done
    grep -qF "DIGEST_ASSET = \"$asset\"" core/nativelibs/src/main/java/com/voxapps/nativelibs/NativeLibs.kt \
        || echo "NativeLibs.kt does not read the asset $asset"
}
none_of "build-logic, the release workflows, the DLC publish and NativeLibs.kt agree on the DLC mode, task, folders and asset" \
    "build-logic and a reader of the DLC mode, task, folder or asset disagree" "$(dlc_name_faults)"

# The release signing config is defined once, in build-logic, with the key and the schemes that every
# release has, and put on the release build type there: six lines of code. No other build file holds a
# signing block, a keystore val or a read of the keystore environment; a comment may name them.
signing_lines='signingConfigs( \{|\.(create|register)\()|signingConfig = |keyAlias = "vox-apps"$'
signing_lines="$signing_lines|enableV1Signing = false\$|enableV[23]Signing = true\$"
release_signing=$(git grep --untracked -hE "^ +($signing_lines)" -- 'build-logic/*.kt' 'build-logic/*.kts' \
    | wc -l | tr -d ' ')
release_wired=$(git grep --untracked -hE -A1 '^ +release \{$' -- 'build-logic/*.kt' 'build-logic/*.kts' \
    | grep -cE '^ +signingConfig = signingConfigs\.getByName\("release"\)$' || true)
elsewhere=$(git grep --untracked -nE 'signingConfig|releaseKeystorePath|RELEASE_KEYSTORE_' \
    -- '*.gradle.kts' '*.gradle' ':!build-logic' | grep -vE '^[^:]*:[0-9]+:[[:space:]]*(//|\*)' | cut -d: -f1 | sort -u)
if [ "$release_signing" -eq 6 ] && [ "$release_wired" -eq 1 ] && [ -z "$elsewhere" ]; then
    ok "the release signing config is defined and applied once, in build-logic"
else
    bad "the release signing config is not defined and applied once, in build-logic" \
        "lines in build-logic: $release_signing of 6, on the release build type: $release_wired, build files elsewhere: ${elsewhere//$'\n'/ }"
fi

# `vox release package` gives Gradle the keystore and its password, each from its variable or else from
# its file in the key folder. White space alone is no password, in the variable or in the file, and the
# password in the file is its text without the line ends and the white space around it. With none, it stops
# ahead of Gradle and names the variable and the file. A relative path to the keystore starts at the
# caller's folder.
#
# `package_run [NAME=VALUE...]` runs the route through a copy of the dispatcher, from the folder caller/
# and with these variables beside the key folder keys/. It leaves the output in out, the status in rc,
# and in $RELEASING/gradle the environment that the gradlew of that copy was started with.
# `package_faults PASSWORD [NAME=VALUE...]` prints a line unless such a run gives Gradle that password and
# the keystore of the key folder.
scratch RELEASING
mkdir -p "$RELEASING/repo/scripts/lib" "$RELEASING/keys" "$RELEASING/caller"
cp scripts/vox "$RELEASING/repo/scripts/"
cp scripts/lib/common.sh "$RELEASING/repo/scripts/lib/"
cat > "$RELEASING/repo/gradlew" <<'EOF'
#!/bin/bash
env > "$(dirname "$0")/../gradle"
EOF
chmod +x "$RELEASING/repo/gradlew"
touch "$RELEASING/keys/voxapps-release.jks" "$RELEASING/caller/mine.jks" "$RELEASING/repo/mine.jks"
package_run() {
    rm -f "$RELEASING/gradle"
    out=$(cd "$RELEASING/caller" && env -u RELEASE_KEYSTORE_PATH -u RELEASE_KEYSTORE_PASSWORD \
        VOX_KEY_DIR="$RELEASING/keys" "$@" bash "$RELEASING/repo/scripts/vox" release package 2>&1); rc=$?
}
package_seen() {
    local got
    got=$(grep '^RELEASE_' "$RELEASING/gradle" 2> /dev/null | tr '\n' ' ')
    printf 'exit %s, Gradle got: %s, printed: %s' "$rc" "${got:-nothing}" "${out%%$'\n'*}"
}
package_faults() {
    package_run "${@:2}"
    [ "$rc" -eq 0 ] && grep -qxF "RELEASE_KEYSTORE_PATH=$RELEASING/keys/voxapps-release.jks" "$RELEASING/gradle" \
        && grep -qxF "RELEASE_KEYSTORE_PASSWORD=$1" "$RELEASING/gradle" || echo "not '$1': $(package_seen)"
}
faults=""
for held in missing "" $' \t\r\n'; do
    [ "$held" = missing ] || printf '%s' "$held" > "$RELEASING/keys/keystore_password.txt"
    for variable in "" RELEASE_KEYSTORE_PASSWORD=$' \t'; do
        package_run ${variable:+"$variable"}
        [ "$rc" -ne 0 ] && [ ! -e "$RELEASING/gradle" ] \
            && [[ "${out%%$'\n'*}" == *RELEASE_KEYSTORE_PASSWORD*"$RELEASING/keys/keystore_password.txt"* ]] \
            || faults="$faults$(printf 'the file %q, the variable %q: ' "$held" "${variable#*=}")$(package_seen); "
    done
done
none_of "release package with no password, or white space for one, stops ahead of Gradle and names the variable and the file" \
    "release package with no password starts Gradle, or does not name the variable and the file" "$faults"
printf '\r\n \tplanted pass  word \r\n' > "$RELEASING/keys/keystore_password.txt"
none_of "release package gives Gradle the keystore, and the password of the variable as it is or else that of the file, without line ends and outer white space" \
    "release package gives Gradle another keystore or password than the variable or the key folder has" \
    "$(package_faults "planted pass  word"
        package_faults "planted pass  word" RELEASE_KEYSTORE_PASSWORD=$' \t'
        package_faults " own " RELEASE_KEYSTORE_PASSWORD=" own ")"
package_run RELEASE_KEYSTORE_PATH=mine.jks
given=$(sed -n 's/^RELEASE_KEYSTORE_PATH=//p' "$RELEASING/gradle" 2> /dev/null)
if [[ "$given" == /* ]] && [ "$given" -ef "$RELEASING/caller/mine.jks" ]; then
    ok "release package starts a relative keystore path at the caller's folder, and gives Gradle the whole path"
else
    bad "release package does not start a relative keystore path at the caller's folder, or gives Gradle a relative one" \
        "$(package_seen)"
fi

# The two go by the names that voxapps.android reads: `vox release package` exports them for a build on
# this machine, and the build step of the reusable release sets them for one on a runner.
#
# `signing_names FILE` prints those names on one line, for the plugin, a dispatcher or a workflow.
# `signing_name_faults FILE` takes FILE for the one of the three that it is, and prints a line for a
# dispatcher or a workflow that has other names than the plugin.
signing_names() {
    case "$1" in
        *.kts) sed -n 's/.*System\.getenv("\([^"]*\)").*/\1/p' "$1" ;;
        *.yml) step "$1" "Build release APK and AAB" | sed -n 's/^ *\([A-Z_]*\): .*/\1/p' | grep -vx GITHUB_TOKEN ;;
        *)
            cp "$1" "$RELEASING/repo/scripts/vox"
            package_run
            sed -nE "s#=($RELEASING/keys/voxapps-release[.]jks|planted pass  word)\$##p" "$RELEASING/gradle" ;;
    esac | LC_ALL=C sort -u | paste -s -d ' ' -
}
signing_name_faults() {
    local plugin=build-logic/src/main/kotlin/voxapps.android.gradle.kts dispatcher=./scripts/vox workflow=$RELEASE_WF
    local file names want
    case "$1" in *.kts) plugin=$1 ;; *.yml) workflow=$1 ;; *) dispatcher=$1 ;; esac
    want=$(signing_names "$plugin")
    for file in "$dispatcher" "$workflow"; do
        names=$(signing_names "$file")
        [ -n "$names" ] && [ "$names" = "$want" ] \
            || echo "${file##*/} has ${names:-none}, and voxapps.android reads ${want:-none}"
    done
}
none_of "vox release package and the reusable release name the signing environment as voxapps.android reads it" \
    "vox release package or the reusable release names the signing environment in another way than voxapps.android reads it" \
    "$(signing_name_faults ./scripts/vox)"
finds signing_name_faults ./scripts/vox "a password exported under another name" \
    "vox has RELEASE_KEYSTORE_PATH RELEASE_STORE_PASSWORD, " -e 's/RELEASE_KEYSTORE_PASSWORD/RELEASE_STORE_PASSWORD/g'
finds signing_name_faults reusable-release "a keystore set under another name" \
    "reusable-release.yml has KEYSTORE_PATH RELEASE_KEYSTORE_PASSWORD, " -e 's/^( +)RELEASE_KEYSTORE_PATH:/\1KEYSTORE_PATH:/'
finds signing_name_faults build-logic/src/main/kotlin/voxapps.android.gradle.kts "a password read under another name" \
    "voxapps.android reads RELEASE_KEYSTORE_PATH RELEASE_STORE_PASSWORD" -e 's/"RELEASE_KEYSTORE_PASSWORD"/"RELEASE_STORE_PASSWORD"/'

# The SBOM of an app covers its release runtime classpath and fails when a module of it is missing.
# voxapps.android sees to both where the CycloneDX plugin is applied, by the id that the catalogue has
# for it, and each app applies the two plugins. No other line of a build file picks the configurations.
sbom_rules=build-logic/src/main/kotlin/voxapps.android.gradle.kts
sbom_id=$(sed -n 's/^cyclonedx = { id = "\([^"]*\)".*/\1/p' gradle/libs.versions.toml)
sbom_want=$(tr -s ' \n' ' ' << EOF
pluginManager.withPlugin("$sbom_id") {
    tasks.withType<CyclonedxDirectTask>().configureEach {
        includeConfigs.set(listOf("releaseRuntimeClasspath"))
        inputs.files(configurations.named("releaseRuntimeClasspath").map { classpath ->
            classpath.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.files
        })
    }
}
EOF
)
sbom_has=$(sed -n "/^pluginManager.withPlugin(\"$sbom_id\")/,/^}/p" "$sbom_rules" | grep -vE '^ *//' | tr -s ' \n' ' ')
sbom_picks=$(git grep --untracked -cE '(include|skip)Configs' -- '*.gradle.kts' '*.gradle' 'build-logic/*.kt')
sbom_apps=$(git grep --untracked --all-match -lE -e '^ +alias\(libs\.plugins\.cyclonedx\)$' \
    -e '^ +id\("voxapps\.android"\)$' -- "${APP_BUILDS[@]}" | wc -l | tr -d ' ')
if [ "$sbom_has" = "$sbom_want" ] && [ "$sbom_apps" -eq "${#APP_BUILDS[@]}" ] && [ "$sbom_picks" = "$sbom_rules:1" ]; then
    ok "build-logic has the SBOM of each of the ${#APP_BUILDS[@]} apps cover its release runtime classpath, all of it and nothing else"
else
    bad "build-logic alone does not have the SBOM of each app cover its release runtime classpath, all of it and nothing else" \
        "voxapps.android has: ${sbom_has:-nothing}, apps that apply it and the CycloneDX plugin: $sbom_apps, lines that pick configurations: ${sbom_picks//$'\n'/ }"
fi

# An app ships the schemas of its own folder in remote-schemas, which $app names, and the signed manifest.
# A Sync puts them into its assets, so a file that neither source has goes, and it runs in every build,
# since a file that something else puts there is no change to Gradle. A changed schema runs the tests
# again. The build file has no more on schemas than that, and no other line that copies.
shipping_faults() {
    local want
    want=$(cat << EOF
val copyShippedSchemas = tasks.register<Sync>("copyShippedSchemas") {
    from("\${project.rootDir}/remote-schemas/${app#vox-}") { include("*.json") }
    from("\${project.rootDir}/remote-schemas") { include("manifest.json") }
    into("\${projectDir}/src/main/assets/schemas")
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") {
    dependsOn(copyShippedSchemas)
}
tasks.withType<Test>().configureEach {
    inputs.dir("\${project.rootDir}/remote-schemas").withPathSensitivity(PathSensitivity.RELATIVE)
}
EOF
)
    # The task whole, less its comments, group and description. Of the rest, each line on schemas or a copy,
    # in the block that it stands in.
    awk '/^ *(\/\/|\/?\*)/ { next }
        /^[^ }]/ { block = $0 }
        /^val copyShippedSchemas = /, /^}/ { if (!/^    (group|description) = "[^"]*"$/) print; next }
        /chemas|Sync|Copy|into\(/ { if ($0 != block) print block; print; print "}" }' "$1" \
        | diff <(echo "$want") - | sed -n 's/^< */lacks: /p; s/^> */has: /p'
}
for folder in vox-*/src/main/assets/schemas; do
    app=${folder%%/*}
    none_of "$app: every build ships the schemas published for it with the signed manifest and no other file, and a changed one runs its tests" \
        "$app: a build does not ship just the schemas published for it with the signed manifest, or a changed one does not run its tests" \
        "$(shipping_faults "$app/build.gradle.kts")"
    while IFS='|' read -r fault says script; do
        finds shipping_faults "$app/build.gradle.kts" "$fault" "$says" -e "$script"
    done << 'EOF'
a Copy in the place of the Sync|has: val copyShippedSchemas = tasks.register<Copy>|s/register<Sync>/register<Copy>/
a source beside the app's own folder|has: from("remote-schemas/shared")|/^val copyShippedSchemas/,/^}/s/^    group = .*/    from("remote-schemas\/shared")/
a Sync that Gradle may call up to date|lacks: outputs.upToDateWhen|/^val copyShippedSchemas/,/^}/{/upToDateWhen/d;}
a preBuild that does not depend on the task|lacks: dependsOn(copyShippedSchemas)|/^    dependsOn.copyShippedSchemas/d
a second task that copies|has: tasks.register("more")|s/^dependencies .$/tasks.register("more") { doLast { copy { into("more") } } }; &/
an exclude set outside the task|has: copyShippedSchemas.configure|s/^dependencies .$/copyShippedSchemas.configure { exclude("a*") }; &/
the task switched off outside its block|has: tasks.named("copyShippedSchemas")|s/^dependencies .$/tasks.named("copyShippedSchemas") { enabled = false }; &/
a test run that does not have the schemas as input|lacks: inputs.dir(|/^    inputs.dir.*remote-schemas/d
EOF
done

V_GRADLE=$(so_list vox-vision/build.gradle.kts 'val dlcLibs = listOf(')
V_KT=$(so_list vox-vision/src/main/java/com/voxapps/vision/data/NativeLibManager.kt 'libs = listOf(')
v_count=$(printf '%s\n' "$V_KT" | grep -c . || true)
if [ "$v_count" -eq 9 ] && [ "$V_GRADLE" = "$V_KT" ]; then
    ok "vision's DLC list agrees between build and loader (9 libs)"
else
    bad "vision dlcLibs and NativeLibManager.libs disagree" \
        "gradle=[${V_GRADLE//$'\n'/ }] kt=[${V_KT//$'\n'/ }]"
fi

log_blue "── every downloadable model declares its hash ──────────────"
# The runtime check refuses a mismatch only where the schema declares a sha256; an entry without
# one downloads unverified, with at most a log line saying so. The field is what extends the
# schema signature from "this URL is the maintainer's" to "these bytes are what must arrive there"
# — so a new model landing without it silently reopens the gap for exactly that model. Asserted
# over every registry with downloadable entries, with their exact count, so an emptied or unparseable
# registry cannot read as fully covered. A model added or removed needs the new count here.
MODEL_HASH_REPORT=$(python3 - <<'PY'
import json
missing, total = [], 0

doc = json.load(open("remote-schemas/commander/models.json"))
for engine_key, engine in (doc.get("engines") or {}).items():
    for model in (engine.get("models") or []):
        if (model.get("path") or "").startswith("http"):
            total += 1
            if len(model.get("sha256") or "") != 64:
                missing.append(f"{engine_key}/{model.get('id', '?')}")

ocr = json.load(open("vox-vision/src/main/assets/ocr_models.json"))
for name, entry in ocr.items():
    if isinstance(entry, dict) and (entry.get("url") or "").startswith("http"):
        total += 1
        if len(entry.get("sha256") or "") != 64:
            missing.append(f"ocr/{name}")

print(total)
print(" ".join(missing))
PY
)
MODEL_TOTAL=$(printf '%s\n' "$MODEL_HASH_REPORT" | sed -n 1p)
MODEL_MISSING=$(printf '%s\n' "$MODEL_HASH_REPORT" | sed -n 2p)
if [ -z "$MODEL_MISSING" ] && [ "${MODEL_TOTAL:-0}" -eq 112 ]; then
    ok "all $MODEL_TOTAL downloadable models declare a sha256"
else
    bad "downloadable models without a sha256 (of ${MODEL_TOTAL:-?}) — their downloads are unverified" \
        "$MODEL_MISSING"
fi

log_blue "── the LLM runtime ships inside the default APK ───────────"
# The default mode stands in four places: gradle.properties, which a release reads, the fallback of the
# build files of Commander and Vision, and scripts/vox, which reads no property. Both modes are valid
# everywhere, so a place with the other one builds another APK and raises no error.
default_mode_faults() {
    local place mode
    while IFS='|' read -r place mode; do
        [ "$mode" = full ] || echo "$place: ${mode:-no mode}"
    done <<EOF
gradle.properties|$(sed -n 's/^voxDlc=//p' gradle.properties)
vox-commander|$(sed -nE 's/^val dlcMode = .*"voxDlc".* \?: "([a-z]+)"$/\1/p' vox-commander/build.gradle.kts)
vox-vision|$(sed -nE 's/^val dlcMode = .*"voxDlc".* \?: "([a-z]+)"$/\1/p' vox-vision/build.gradle.kts)
scripts/vox|$(sed -nE 's/.*-PvoxDlc="\$\{VOX_DLC:-([a-z]+)\}"$/\1/p' scripts/vox)
EOF
}
none_of "full is the default DLC mode of a release, of both build files and of vox release package" \
    "the default DLC mode is not full everywhere" "$(default_mode_faults)"

# The default mode compiles the llama runtime into the APK, and the app takes it from there and from
# nowhere else. The lean `minimal` variant strips it out to a release asset. Asserted as placement, not
# prose: the llama exclusion must live inside the minimal-mode branch, never beside whisper's
# unconditional one.
#
# The branch is the block from the `if (dlcMode == "minimal") {` line to the brace that closes it,
# found by brace depth, so its else block and the rest of the release block are outside it. Every
# line that excludes the llama libraries is counted as inside or outside, inside meaning the branch
# is open both before and after the line; a line comment is dropped first, so a brace or an
# exclusion in one counts for nothing.
read -r llama_in llama_out llama_out_lines <<< "$(awk -v branch='if (dlcMode == "minimal") {' '
    {
        code = $0
        sub(/^\/\/.*/, "", code)
        sub(/[ \t]\/\/.*/, "", code)
        was = depth
        from = (depth > 0) ? 1 : index(code, branch)
        if (from) for (i = from; i <= length(code); i++) {
            c = substr(code, i, 1)
            if (c == "{") depth++
            else if (c == "}" && --depth == 0) break
        }
        if (code ~ /excludes/ && code ~ /llamaLibs|libllama/) {
            if (was > 0 && depth > 0) inside++
            else { outside++; lines = lines (lines ? "," : "") NR }
        }
    }
    END { print inside + 0, outside + 0, lines }
' vox-commander/build.gradle.kts)"
if [ "${llama_in:-0}" -ge 1 ] && [ "${llama_out:-1}" -eq 0 ]; then
    ok "libllama.so is excluded only by the lean (minimal) variant"
else
    bad "the llama exclusion is not inside the minimal-mode branch — the default APK may ship without its LLM runtime" \
        "exclusions inside the branch: ${llama_in:-?}, outside: ${llama_out:-?}${llama_out_lines:+ (line $llama_out_lines)}"
fi

log_blue "── both engines are hybrid CPU+OpenCL builds ──────────"
# The GPU backend is forced flags in the pinned CMakeLists files (the shell scripts are outside
# the build fingerprints, so a flag living only there would move the bytes without moving the
# tag). OpenCL, never Vulkan: the Adreno Vulkan driver aborts creating compute pipelines at
# backend registration, before any toggle or probe can intervene, so a build config that turns
# Vulkan on ships that crash.
for cmake in vox-commander/src/main/cpp/llama-build/CMakeLists.txt vox-commander/src/main/cpp/CMakeLists.txt; do
    if grep -qE '^set\(GGML_OPENCL ON CACHE' "$cmake" \
        && grep -qE '^set\(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE' "$cmake" \
        && ! grep -qE '^set\(GGML_VULKAN ON CACHE' "$cmake"; then
        ok "$(basename "$(dirname "$cmake")")/CMakeLists.txt forces OpenCL+Adreno, Vulkan stays off"
    else
        bad "$cmake does not force GGML_OPENCL(+ADRENO_KERNELS) with Vulkan off — the working GPU backend is not compiled in, or the Adreno-fatal one is back"
    fi
done

log_blue "── the WHISPER_VULKAN pseudo-engine stays retired ──────────"
# GPU is a per-engine boolean, never a fake processor key. WHISPER_VULKAN stands in the one-shot
# migration that rewrites the stored value and in the remap of a backup import, as a string literal
# on purpose, so a quoted name passes here, as one on a line that starts with * or // does. Any
# other, such as a constant in engine wiring or the UI, would make GPU a processor key.
stray=$(grep -rn 'WHISPER_VULKAN' vox-commander/src/main --include='*.kt' \
    | grep -v 'migrateWhisperVulkanRetirement' \
    | grep -v 'normalizeEngineKey' \
    | grep -vE '"WHISPER_VULKAN"' \
    | grep -vE ':[[:space:]]*(\*|//)' || true)
if [ -z "$stray" ]; then
    ok "no WHISPER_VULKAN reference outside the migration and the key remap"
else
    bad "WHISPER_VULKAN is referenced as live engine wiring again" "$(printf '%s' "$stray" | head -3)"
fi

log_blue "── report contract without CI's environment ────────────────"
# CI exports GH_TOKEN and friends, so a broken \${VAR:-\$(fallback)} in a check script fails only
# on a developer machine — the environment masks the defect exactly where the report gates a bot.
# The contract is therefore pinned on the no-env path explicitly.
for name in ppocr-sdk whisper llama; do
    out=$(env -u GH_TOKEN -u GITHUB_TOKEN -u GITHUB_REPOSITORY \
              -u VULKAN_HEADERS_BASE -u SPIRV_HEADERS_BASE -u SHADERC_BASE \
              ./scripts/vox check "$name" --report 2>/dev/null)
    if printf '%s\n' "$out" | grep -qE '^has_update=(true|false|unknown)$'; then
        ok "$name: report contract holds with no ambient environment"
    else
        bad "$name: report breaks when CI's env vars are absent" "$(printf '%s' "$out" | head -2)"
    fi
done

log_blue "── upstream checks with the network stubbed ────────────────"
# A stub bin directory first on PATH stands in for the network. `curl` answers per URL from
# STUB_CURL_<n> pairs, answers every URL with the HTTP error page STUB_CURL_ERROR_PAGE (exit 22 under
# --fail, as the real one), or fails as unreachable, and writes its answer to the file `-o` names
# when there is one; `git` answers `ls-remote`, `fetch` and an `ls-tree` of the stubbed upstream
# commit itself, fails an `ls-files` or answers it with no entry when STUB_LS_FILES is `fail` or
# `empty`, and hands every other command to the real git.
STUB_BIN=$(mktemp -d)
REAL_GIT=$(command -v git)
cat > "$STUB_BIN/curl" <<'EOF'
#!/bin/bash
url="${*: -1}"
out=""; prev=""
for a in "$@"; do
    [ "$prev" != -o ] || out="$a"
    prev="$a"
done
[ -z "$out" ] || exec > "$out"
if [ -n "${STUB_CURL_ERROR_PAGE:-}" ]; then
    for a in "$@"; do
        case "$a" in --fail|-f*|-[a-zA-Z]*f*) exit 22 ;; esac
    done
    printf '%s\n' "$STUB_CURL_ERROR_PAGE"
    exit 0
fi
for i in 1 2 3; do
    pat="STUB_CURL_URL_$i"; body="STUB_CURL_BODY_$i"
    if [ -n "${!pat:-}" ] && [[ "$url" == *"${!pat}"* ]]; then
        printf '%s\n' "${!body}"
        exit 0
    fi
done
exit 7
EOF
cat > "$STUB_BIN/git" <<EOF
#!/bin/bash
for a in "\$@"; do
    case "\$a" in
        ls-remote)
            [ -n "\${STUB_LS_REMOTE:-}" ] || exit 128
            printf '%s\tHEAD\n' "\$STUB_LS_REMOTE"
            exit 0 ;;
        fetch) exit "\${STUB_FETCH_EXIT:-128}" ;;
        ls-tree)
            if [ -n "\${STUB_LS_REMOTE:-}" ] && [ "\${STUB_TREE:-}" = changed ]; then
                for b in "\$@"; do
                    if [ "\$b" = "\$STUB_LS_REMOTE" ]; then
                        printf '100644 blob %s\t%s\n' 0123456789abcdef0123456789abcdef01234567 "\${*: -1}"
                        exit 0
                    fi
                done
            fi
            break ;;
        ls-files)
            case "\${STUB_LS_FILES:-}" in
                fail)  exit 128 ;;
                empty) exit 0 ;;
            esac
            break ;;
        -C) ;;
        -*) ;;
        *) [ -d "\$a" ] || break ;;
    esac
done
exec "$REAL_GIT" "\$@"
EOF
chmod +x "$STUB_BIN/curl" "$STUB_BIN/git"
FAKE_UPSTREAM=ffffffffffffffffffffffffffffffffffffffff

if [ -e vendor/makeacopy-upstream/.git ]; then
    out=$(PATH="$STUB_BIN:$PATH" STUB_LS_REMOTE=$FAKE_UPSTREAM STUB_FETCH_EXIT=0 STUB_TREE=changed \
          ./scripts/vox check docquad --report 2>/dev/null)
    strays=$(printf '%s\n' "$out" | grep -vcE '^[a-z_]+=' || true)
    if [ "$strays" -eq 0 ]; then
        ok "docquad: a changed ported file keeps stdout key=value only"
    else
        bad "docquad: a changed ported file puts $strays non key=value line(s) on stdout" \
            "$(printf '%s' "$out" | grep -vE '^[a-z_]+=' | head -2)"
    fi

    all=$(PATH="$STUB_BIN:$PATH" STUB_LS_REMOTE=$FAKE_UPSTREAM STUB_FETCH_EXIT=128 \
          bash scripts/check_docquad_sdk_version.sh 2>&1); rc=$?
    if [ "$rc" -ne 0 ] && ! printf '%s' "$all" | grep -q 'no longer exists upstream'; then
        ok "docquad: a failed upstream fetch fails the check, ported files not reported gone"
    else
        bad "docquad: a failed upstream fetch reads as a result (exit $rc)" \
            "$(printf '%s' "$all" | grep -m1 'no longer exists upstream')"
    fi
else
    # Both cases read the pinned commit out of the checkout, so neither runs without one.
    skip "docquad: a changed ported file keeps stdout key=value only" \
        "vendor/makeacopy-upstream is not initialized"
    skip "docquad: a failed upstream fetch fails the check, ported files not reported gone" \
        "vendor/makeacopy-upstream is not initialized"
fi

for name in newpipe_extractor vosk; do
    all=$(PATH="$STUB_BIN:$PATH" bash "scripts/check_${name}_version.sh" 2>&1)
    if printf '%s' "$all" | grep -qi 'could not determine' && ! printf '%s' "$all" | grep -qi 'up to date'; then
        ok "$name: an unreachable upstream reads as could not determine"
    else
        bad "$name: an unreachable upstream is not reported as could not determine" \
            "$(printf '%s' "$all" | grep -i -m1 'up to date')"
    fi

    out=$(PATH="$STUB_BIN:$PATH" STUB_CURL_ERROR_PAGE='<html><release>7.7.7</release> proxy v7.7.7</html>' \
          bash "scripts/check_${name}_version.sh" --report 2>&1)
    if printf '%s' "$out" | grep -qi 'could not determine' && ! printf '%s\n' "$out" | grep -q '^latest='; then
        ok "$name: an HTTP error page is not read for a version"
    else
        bad "$name: an HTTP error page is read for a version" "$(printf '%s' "$out" | grep -m1 '^latest=')"
    fi
done

all=$(PATH="$STUB_BIN:$PATH" ./scripts/vox check vosk newpipe-extractor 2>&1)
if printf '%s' "$all" | grep -q 'Could not determine: vosk newpipe-extractor' \
        && ! printf '%s' "$all" | grep -qE 'up to date|Everything is on its pinned version'; then
    ok "vox check: unreachable upstreams are listed as could not determine"
else
    bad "vox check: an unreachable upstream reads as up to date" \
        "$(printf '%s' "$all" | grep -E -m1 'up to date|Everything is on')"
fi

out=$(PATH="$STUB_BIN:$PATH" \
      STUB_CURL_URL_1=jitpack.io STUB_CURL_BODY_1='{ "version" : "8.8.8", "latestOk" : "8.8.8" }' \
      STUB_CURL_URL_2=com/alphacephei/vosk-android/maven-metadata.xml \
      STUB_CURL_BODY_2='<metadata><versioning><latest>9.9.9</latest><release>9.9.9</release></versioning></metadata>' \
      STUB_CURL_URL_3=search.maven.org \
      STUB_CURL_BODY_3='{"response":{"docs":[{"g":"com.alphacephei","a":"vosk-android","latestVersion":"7.7.7"}]}}' \
      ./scripts/vox check vosk --report 2>/dev/null)
if printf '%s\n' "$out" | grep -qx 'latest=9.9.9'; then
    ok "vosk: latest is com.alphacephei:vosk-android from Maven Central"
else
    bad "vosk: latest is not Maven Central's com.alphacephei:vosk-android" \
        "$(printf '%s' "$out" | grep -m1 '^latest=')"
fi

# The search index can lag the repository by several releases, so its answer is not a latest version.
out=$(PATH="$STUB_BIN:$PATH" STUB_CURL_URL_1=search.maven.org \
      STUB_CURL_BODY_1='{"response":{"docs":[{"g":"com.alphacephei","a":"vosk-android","latestVersion":"0.0.1"}]}}' \
      bash scripts/check_vosk_version.sh --report 2>&1)
if printf '%s' "$out" | grep -qi 'could not determine' && ! printf '%s\n' "$out" | grep -q '^latest='; then
    ok "vosk: a lagging search index is not read as the latest version"
else
    bad "vosk: the search index stands in for the repository metadata" \
        "$(printf '%s' "$out" | grep -m1 '^latest=')"
fi

# The catalogue pin with its `v` dropped, restored byte for byte afterwards.
TOML=gradle/libs.versions.toml
TOML_SUM=$(cksum < "$TOML")
backup "$TOML"
sed -E 's/^(newpipeExtractor = ")v/\1/' "$TOML.testbak" > "$TOML"
out=$(PATH="$STUB_BIN:$PATH" STUB_CURL_URL_1=jitpack.io \
      STUB_CURL_BODY_1='{ "version" : "v999.0.0", "latestOk" : "v999.0.0" }' \
      ./scripts/vox check newpipe-extractor --report 2>/dev/null); rc=$?
restore "$TOML"
if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -qE '^current=v[0-9]+\.[0-9]+\.[0-9]+$' \
        && printf '%s\n' "$out" | grep -qx 'has_update=true'; then
    ok "newpipe-extractor: a pin without its v prefix is read and compared"
else
    bad "newpipe-extractor: a pin without its v prefix is not read (exit $rc)" "$(printf '%s' "$out" | head -2)"
fi
if [ "$(cksum < "$TOML")" = "$TOML_SUM" ]; then
    ok "catalogue restored byte for byte"
else
    bad "catalogue NOT restored — $TOML differs from before the test"
fi

log_blue "── the model hashes are fetched and recorded ───────────────"
# `vox schemas hash-models` on a copy of the script, in a root of its own. The stub curl has the bytes of
# each model on models.example and reaches no other host.
#
# `hash_models ARGS...` writes the schemas anew, runs the route with ARGS, and leaves what it printed in
# out and its status in rc. `hash_seen` is the detail line of a case that fails.
scratch HASHING
HASHED=remote-schemas/commander/models.json
FLAT=vox-vision/ocr_models.json
mkdir -p "$HASHING"/repo/{scripts/lib,remote-schemas/commander,remote-schemas.old,other/remote-schemas,vox-vision}
cp scripts/vox scripts/hash_models.sh "$HASHING/repo/scripts/"
cp scripts/lib/common.sh "$HASHING/repo/scripts/lib/"
ln -s repo/remote-schemas/commander "$HASHING/link"
printf 'model bytes\n' > "$HASHING/served"
cat > "$HASHING/schema" <<'EOF'
{"engines": {
  "stt": {"models": [{"id": "gone", "path": "https://gone.example/a"},
                     {"id": "whole", "path": "https://models.example/b"}]},
  "tts": {"models": [{"id": "lost", "path": "https://gone.example/c"}]},
  "nlu": {"models": [{"id": "small", "path": "https://models.example/d"}]}
}}
EOF
echo '{"nlu": {"url": "https://models.example/e"}, "note": "text"}' > "$HASHING/flat"
hash_models() {
    local path
    for path in "$HASHED" remote-schemas.old/models.json other/remote-schemas/models.json; do
        cp "$HASHING/schema" "$HASHING/repo/$path"
    done
    cp "$HASHING/flat" "$HASHING/repo/$FLAT"
    out=$(PATH="$STUB_BIN:$PATH" STUB_CURL_URL_1=models.example STUB_CURL_BODY_1='model bytes' \
        bash "$HASHING/repo/scripts/vox" schemas hash-models "$@" 2>&1); rc=$?
}
hash_seen() { printf 'exit %s, output ends: %s' "$rc" "$(tail -4 <<< "$out" | tr '\n' ' ')"; }

hash_models
if [ "$rc" -eq 1 ] && grep -q ': stt/gone, tts/lost$' <<< "$out" && [[ "$out" == *"schemas sign"* ]] \
        && [ "$(grep -c '"sha256"' "$HASHING/repo/$HASHED")" -eq 2 ] \
        && [ "$(grep -c "\"sha256\": \"$(vox_sha256 "$HASHING/served")\"" "$HASHING/repo/$HASHED")" -eq 2 ]; then
    ok "hash-models: failed downloads fail the run by name, and the hashes that were fetched are written"
else
    bad "hash-models: failed downloads do not fail the run by name, or cost a hash that was fetched" "$(hash_seen)"
fi

# A download would leave its hash in the schema.
while IFS='|' read -r what list says; do
    read -ra args <<< "$list"
    hash_models "${args[@]}"
    if [ "$rc" -ne 0 ] && [[ "$out" == *$says* ]] && cmp -s "$HASHING/schema" "$HASHING/repo/$HASHED" \
            && cmp -s "$HASHING/flat" "$HASHING/repo/$FLAT"; then
        ok "hash-models: $what stops the run before any download"
    else
        bad "hash-models: $what does not stop the run before any download" "$(hash_seen)"
    fi
done <<EOF
an unknown option|--dryrun nlu|option: --dryrun*Usage:
an unknown option of one letter|nlu -n|option: -n*Usage:
a second engine|nlu stt|nlu and stt*Usage:
an engine that the schema does not have|planted|No engine planted
an entry of a flat schema that is no model|--schema $FLAT note|No engine note
EOF

# The manifest covers what remote-schemas/ of the root holds, however the path of a schema there is written.
while IFS='|' read -r want what path; do
    hash_models nlu --schema "$path"
    said=no
    [[ "$out" != *"schemas sign"* ]] || said=yes
    if [ "$rc" -eq 0 ] && [[ "$out" == *"Wrote 1 hash"* ]] && [ "$said" = "$want" ]; then
        ok "hash-models: a write to $what asks for a new signature: $want"
    else
        bad "hash-models: a write to $what asks for a new signature: $said, expected $want" "$(hash_seen)"
    fi
done <<EOF
yes|./remote-schemas/|./$HASHED
yes|remote-schemas/ by an absolute path|$HASHING/repo/$HASHED
yes|remote-schemas/ by way of a link|$HASHING/link/models.json
no|another folder of that name|other/remote-schemas/models.json
no|a folder whose name begins with it|remote-schemas.old/models.json
no|a schema of an app|$FLAT
EOF

log_blue "── the runtime build pins ──────────────────────────────────"
# A pin is the address of a published runtime, so there is none over no input: when git cannot list
# a pin's inputs, or lists none, the pin script prints nothing and fails, and the published check
# then answers that it does not know. The stub git gives both listings.
for engine in llama whisper; do
    for listing in fail empty; do
        what="a failed input listing"
        [ "$listing" = fail ] || what="an input listing with no entry"
        out=$(PATH="$STUB_BIN:$PATH" STUB_LS_FILES=$listing bash "scripts/${engine}_build_pin.sh" 2>/dev/null); rc=$?
        if [ "$rc" -ne 0 ] && [ -z "$out" ]; then
            ok "$engine pin: $what prints no pin and fails"
        else
            bad "$engine pin: $what still yields a pin" "exit $rc, printed: $out"
        fi
    done
done

# A stub gh for the cases on the published runtimes, every publish and the README table. It appends each
# call to the file STUB_GH_LOG names, says it is logged in, resolves the repository to $GH_STUB_REPO, or
# fails to with STUB_GH_NO_REPO set, answers a plain `release view` as no such release and one with --json
# as a release with the assets in STUB_GH_ASSETS, none when it is unset, or either with the error in
# STUB_GH_VIEW_ERROR, lists the releases of that repository from the file STUB_GH_RELEASES names, and
# accepts a create or an upload without doing anything. Asked for isDraft alone it answers STUB_GH_DRAFT,
# `false` when that is unset. Its query for a release by the tag finds the one STUB_GH_QUERY names and no
# other, or fails with STUB_GH_QUERY, an error that begins with `gh: `. A download puts the file that
# STUB_GH_APK names where its last argument says, and finds no asset when that is unset. An upload fails
# with the error in STUB_GH_UPLOAD_ERROR. With a release in STUB_GH_RELEASE, as JSON, a `release view`
# answers what its filter makes of that.
export GH_STUB_REPO=someone-else/VoxFork
scratch GH_STUB
cat > "$GH_STUB/gh" <<'EOF'
#!/bin/bash
[ -z "${STUB_GH_LOG:-}" ] || printf '%s\n' "$*" >> "$STUB_GH_LOG"
case "${1:-} ${2:-}" in
    "auth status"|"release create") exit 0 ;;
    "release upload") [ -z "${STUB_GH_UPLOAD_ERROR:-}" ] || { printf '%s\n' "$STUB_GH_UPLOAD_ERROR" >&2; exit 1; }; exit 0 ;;
    "repo view") [ -z "${STUB_GH_NO_REPO:-}" ] || exit 1; echo "$GH_STUB_REPO"; exit 0 ;;
    "api repos/$GH_STUB_REPO/releases") cat "$STUB_GH_RELEASES"; exit ;;
    "release view")
        [ -z "${STUB_GH_VIEW_ERROR:-}" ] || { printf '%s\n' "$STUB_GH_VIEW_ERROR" >&2; exit 1; }
        [ -z "${STUB_GH_RELEASE:-}" ] || { jq -r "${*: -1}" <<< "$STUB_GH_RELEASE"; exit; }
        [[ "$* " != *" --json isDraft "* ]] || { echo "${STUB_GH_DRAFT-false}"; exit 0; }
        for a in "$@"; do
            [ "$a" != --json ] || { printf '%s' "${STUB_GH_ASSETS:-}"; exit 0; }
        done
        exit 1 ;;
    "api graphql")
        [[ "${STUB_GH_QUERY:-}" != "gh: "* ]] || { printf '%s\n' "$STUB_GH_QUERY" >&2; exit 1; }
        [[ "$*" != "api graphql -F owner={owner} -F name={repo} -f tag=${STUB_GH_QUERY:-none} "* ]] \
            || { echo '{"release":{"isDraft":false}}'; exit 0; }
        echo '{"release":null}'; exit 0 ;;
    "release download")
        [ -n "${STUB_GH_APK:-}" ] || { echo "no assets match the file pattern" >&2; exit 1; }
        cp "$STUB_GH_APK" "${*: -1}"; exit ;;
esac
exit 1
EOF
chmod +x "$GH_STUB/gh"

for engine in llama whisper; do
    rep=$(env -u VOX_LLAMA_PIN -u VOX_WHISPER_PIN PATH="$GH_STUB:$STUB_BIN:$PATH" STUB_LS_FILES=fail \
              ./scripts/vox check "$engine-published" --report 2>/dev/null); rc=$?
    if [ "$rc" -ne 0 ] && printf '%s\n' "$rep" | grep -qx 'published=unknown'; then
        ok "$engine-published: with no pin it reports published=unknown and fails"
    else
        bad "$engine-published: a failed input listing does not reach the empty-pin guard" \
            "exit $rc, reported: $(printf '%s' "$rep" | tr '\n' ' ')"
    fi
done

# A lookup that fails says nothing about the release, so the check answers published=unknown and
# gives gh's message as one line: the gate then fails, and the report exits 0 as it does with any
# answer about a pin. A release that gh does not find and one that lacks the library are answers; a
# gh that fails without a message is not, and neither is one that finds no release where there is one.
GH_ERROR=$'error connecting to api.github.com\ncheck your internet connection'
for engine in llama whisper; do
    for form in gate report; do
        flag=(); want=1
        [ "$form" = gate ] || { flag=(--report); want=0; }
        out=$(PATH="$GH_STUB:$PATH" STUB_GH_VIEW_ERROR=$GH_ERROR \
                  ./scripts/vox check "$engine-published" ${flag[@]+"${flag[@]}"} 2>&1); rc=$?
        if [ "$rc" -eq "$want" ] && [[ "$out" == *published=unknown* ]] \
                && [[ "$out" == *"${GH_ERROR/$'\n'/ }"* ]] && [[ "$out" != *"No published"* ]]; then
            ok "$engine-published: a failed lookup is published=unknown with its cause ($form)"
        else
            bad "$engine-published: a failed lookup is not told from an unpublished runtime ($form)" \
                "exit $rc: $(printf '%s' "$out" | head -3 | tr '\n' ' ')"
        fi
    done
    for state in missing hidden empty whole silent; do
        error=""; assets=""; want=false; query=""
        case "$state" in
            missing) what="a release that does not exist"; error="release not found" ;;
            hidden) what="a release that gh does not find and that is there"; want=unknown
                    error="release not found"; query=$(sed -n 's/^tag=//p' <<< "$rep") ;;
            empty) what="a release with no asset" ;;
            whole) what="a release with every library"; want=true
                   assets=$'libllama.so\nlibomp.so\nlibwhisper.so\n' ;;
            silent) what="a lookup that fails without a message"; want=unknown; error=$'\n' ;;
        esac
        rep=$(PATH="$GH_STUB:$PATH" STUB_GH_VIEW_ERROR=$error STUB_GH_ASSETS=$assets STUB_GH_QUERY=$query \
                  ./scripts/vox check "$engine-published" --report 2>/dev/null); rc=$?
        if [ "$rc" -eq 0 ] && printf '%s\n' "$rep" | grep -qx "published=$want"; then
            ok "$engine-published: $what is published=$want"
        else
            bad "$engine-published: $what is not reported as published=$want" \
                "exit $rc, reported: $(printf '%s' "$rep" | tr '\n' ' ')"
        fi
    done
done

# vox_release_assets gives those checks the names of a release's assets, and the DLC publish each name
# behind its digest, as sha256sum prints the two. A draft has none.
#
# `assets_of DRAFT [digests]` prints on one line what it makes of a release with two assets.
if ! command -v jq > /dev/null 2>&1; then
    skip "what vox_release_assets makes of a release" "jq is not on PATH"
else
    assets_of() (
        # shellcheck source=scripts/lib/release_assets.sh
        source scripts/lib/release_assets.sh
        export STUB_GH_RELEASE="{\"isDraft\": $1, \"assets\": [{\"name\": \"a.so\", \"digest\": \"sha256:1\"},
            {\"name\": \"b.so\", \"digest\": null}]}"
        PATH="$GH_STUB:$PATH" vox_release_assets planted "${@:2}" | paste -s -d , -
    )
    got="$(assets_of false); $(assets_of false digests); $(assets_of true)$(assets_of true digests)"
    if [ "$got" = "a.so,b.so; 1  a.so,null  b.so; " ]; then
        ok "vox_release_assets prints the names of a published release's assets, or each behind its digest, and none of a draft"
    else
        bad "vox_release_assets does not print the names of a published release's assets, or their digests, or prints those of a draft" "$got"
    fi
fi

# `pin_fixture DIR` makes DIR a repository of its own that holds, committed, every tracked path
# under vox-commander/src/main/cpp as this tree's index has it, a submodule as its gitlink over an
# empty directory, which is how a checkout that has not initialised it looks. It adds one tracked
# file of its own, $SHIM_IGNORE: an ignore list inside the OpenCL shim, which both pins list, in a
# directory whose name has a space. Beside them it puts a copy of the dispatcher, the pin scripts,
# the publish scripts and scripts/lib. A script run from that copy reads and writes DIR only, so a
# case can rename, edit and stage a pin input there.
SHIM=vox-commander/src/main/cpp/opencl-shim
IGNORE=vox-commander/src/main/cpp/llama-build/.gitignore
SHIM_IGNORE="$SHIM/build trees/.gitignore"
pin_fixture() {
    local dir=$1
    mkdir -p "$dir/scripts/lib" || return 1
    cp "$VOX_ROOT/scripts/vox" "$VOX_ROOT"/scripts/*_build_pin.sh \
        "$VOX_ROOT/scripts/publish_llama_libs.sh" "$VOX_ROOT/scripts/publish_whisper_libs.sh" \
        "$dir/scripts/" || return 1
    cp "$VOX_ROOT"/scripts/lib/*.sh "$dir/scripts/lib/" || return 1
    (
        cd "$dir" || exit 1
        git init -q . || exit 1
        git config user.email t@t || exit 1
        git config user.name t || exit 1
        git config commit.gpgsign false || exit 1
        git -C "$VOX_ROOT" ls-files -s -- vox-commander/src/main/cpp | while read -r mode oid _ path; do
            if [ "$mode" = 160000 ]; then
                mkdir -p "$path" || exit 1
                git update-index --add --cacheinfo "$mode,$oid,$path" || exit 1
            else
                mkdir -p "$(dirname "$path")" || exit 1
                git -C "$VOX_ROOT" cat-file blob "$oid" > "$path" || exit 1
                git add -- "$path" || exit 1
            fi
        done || exit 1
        mkdir -p "$(dirname "$SHIM_IGNORE")" || exit 1
        echo planted/ > "$SHIM_IGNORE" || exit 1
        git add -- "$SHIM_IGNORE" || exit 1
        git commit -qm inputs
    ) > /dev/null 2>&1
}

# Each pin hashes what its build reads, path included. Renaming a file of the OpenCL shim, which
# both builds compile, keeps every byte and moves both pins. An ignore list under an input is read
# by git alone, so an edit to the one beside the llama build trees and to the fixture's own moves
# neither. A single-file input that is renamed matches nothing under the name the pin lists, and a
# pin with a named input missing is no pin: the script prints nothing and fails. A path with a byte
# that is not UTF-8, which only the index can hold on some file systems, is listed like any other
# in a UTF-8 locale. The vox route of a pin answers as the script does, for a pin and for none; with
# CDPATH set, `cd` prints the folder it finds through it, and no part of that may reach the pin.
#
# `pin_answer COMMAND...` prints the exit code, the standard output and the standard error of COMMAND.
scratch PINS
pin_answer() {
    local out rc
    out=$("$@" 2> "$PINS/stderr"); rc=$?
    printf 'exit %s, printed: %s, messages: %s' "$rc" "$out" "$(cat "$PINS/stderr")"
}
if ! pin_fixture "$PINS/repo"; then
    bad "the pin inputs could not be copied into a repository of their own"
else
    victim=$(cd "$PINS/repo" && git ls-files -- "$SHIM" | grep -v '/\.gitignore$' | head -1)
    blob=$(cd "$PINS/repo" && git rev-parse "HEAD:$victim")
    odd="$SHIM/"$'\377'"odd.c"
    for engine in llama whisper; do
        single=vox-commander/src/main/cpp/llama_jni.cpp
        [ "$engine" = llama ] || single=vox-commander/src/main/cpp/native-lib.cpp
        pin_script="$PINS/repo/scripts/${engine}_build_pin.sh"
        base=$(bash "$pin_script" 2>/dev/null)
        pin_route=("$PINS/repo/scripts/vox" native "$engine-pin")
        routed=$(pin_answer env CDPATH=. bash "${pin_route[@]}")
        (cd "$PINS/repo" && git mv "$victim" "$victim.renamed") > /dev/null 2>&1
        renamed=$(bash "$pin_script" 2>/dev/null)
        (cd "$PINS/repo" && git mv "$victim.renamed" "$victim") > /dev/null 2>&1
        back=$(bash "$pin_script" 2>/dev/null)
        if [ -n "$base" ] && [ -n "$renamed" ] && [ "$renamed" != "$base" ] && [ "$back" = "$base" ]; then
            ok "$engine pin: a build input renamed with its content unchanged moves the pin"
        else
            bad "$engine pin: a same-content rename of a build input does not move the pin" \
                "before=$base renamed=$renamed renamed back=$back"
        fi

        (cd "$PINS/repo" && echo planted/ >> "$IGNORE" && echo planted/ >> "$SHIM_IGNORE" \
            && git add -- "$IGNORE" "$SHIM_IGNORE") > /dev/null 2>&1
        ignored=$(bash "$pin_script" 2>/dev/null)
        if [ -n "$base" ] && [ "$ignored" = "$base" ]; then
            ok "$engine pin: an edit to llama-build/.gitignore and to one under the shim leaves the pin as it was"
        else
            bad "$engine pin: an edit to a .gitignore file, which no build reads, moves the pin" \
                "before=$base after=$ignored"
        fi

        (cd "$PINS/repo" && git mv "$single" "$single.moved") > /dev/null 2>&1
        out=$(bash "$pin_script" 2>/dev/null); rc=$?
        refused=$(pin_answer bash "$pin_script")
        routed_refusal=$(pin_answer bash "${pin_route[@]}")
        (cd "$PINS/repo" && git mv "$single.moved" "$single") > /dev/null 2>&1
        if [ "$rc" -ne 0 ] && [ -z "$out" ]; then
            ok "$engine pin: a named input that matches no index entry prints no pin and fails"
        else
            bad "$engine pin: a named input that matches no index entry still yields a pin" \
                "exit $rc, printed: $out"
        fi
        if [ -n "$base" ] && [ "$routed" = "exit 0, printed: $base, messages: " ] \
            && [ "$rc" -ne 0 ] && [ -z "$out" ] && [ "$routed_refusal" = "$refused" ]; then
            ok "native $engine-pin prints the $engine pin and nothing else, and fails as the script does without one"
        else
            bad "native $engine-pin does not answer as ${engine}_build_pin.sh does" \
                "$(printf '%s; without a pin: %s' "$routed" "$routed_refusal" | tr '\n' ' ' | cut -c1-300)"
        fi

        (cd "$PINS/repo" && git update-index --add --cacheinfo "100644,$blob,$odd") > /dev/null 2>&1
        out=$(LC_ALL=en_US.UTF-8 bash "$pin_script" 2>/dev/null); rc=$?
        (cd "$PINS/repo" && git update-index --force-remove -- "$odd") > /dev/null 2>&1
        if [ "$rc" -eq 0 ] && [ "${#out}" -eq 40 ] && [ "$out" != "$base" ]; then
            ok "$engine pin: a path byte that is not UTF-8 is hashed in a UTF-8 locale"
        else
            bad "$engine pin: a path byte that is not UTF-8 leaves no pin in a UTF-8 locale" \
                "exit $rc, printed: $out"
        fi
    done
fi

# Commander's build file and the workflows take a build pin from its vox route. A line that holds
# `build_pin` counts as a call of a pin script by its path, a comment line excepted.
pin_path_faults() { grep -HnE 'build_pin' "$@" | grep -vE '^[^:]*:[0-9]+:[[:space:]]*(#|//|\*)'; }
none_of "Commander's build file and the workflows call no pin script by path" \
    "a pin script is called by path, not through its vox route" \
    "$(pin_path_faults vox-commander/build.gradle.kts .github/workflows/*)"
finds pin_path_faults reusable-release "a pin script called by its path" "whisper_build_pin.sh" \
    -e 's|[.]/scripts/vox native whisper-pin|./scripts/whisper_build_pin.sh|'
finds pin_path_faults reusable-release "a pin script called through bash" "whisper_build_pin.sh" \
    -e 's|[.]/scripts/vox native whisper-pin|bash scripts/whisper_build_pin.sh|'
for engine in whisper llama; do
    finds pin_path_faults vox-commander/build.gradle.kts "the $engine pin script resolved from the root directory" \
        "${engine}_build_pin.sh" \
        -e "s|\"scripts/vox\"(.*), \"native\", \"$engine-pin\"|\"scripts/${engine}_build_pin.sh\"\\1|"
done

log_blue "── a release is looked up before it is replaced ────────────"
# `vox release state TAG` prints the state of a release: published, draft or none. When the lookup fails
# it prints gh's message, on standard error alone, and fails. Without a tag it fails as well, since gh
# then answers with the latest release.
#
# `gh release view` asks for a published release and for a draft. It says that it finds none as well when
# one of the two requests failed, so a query for either decides: there is none when that finds none.
#
# `state_faults` prints each line of its table that the route does not match: what gh says of isDraft, the
# error that it fails with, what the query gives, as in STUB_GH_QUERY, and the answer of the route as
# pin_answer prints it, its beginning and a word further on.
state_faults() {
    local draft error query want says said
    while IFS='|' read -r draft error query want says; do
        said=$(PATH="$GH_STUB:$PATH" STUB_GH_DRAFT=$draft STUB_GH_VIEW_ERROR=$error STUB_GH_QUERY=$query \
            pin_answer ./scripts/vox release state planted-v1)
        [[ "$said" == "$want"*"$says"* ]] \
            || echo "with ${error:-isDraft=$draft} and ${query:-no release} from gh: $(tail -n 1 <<< "$said")"
    done <<'EOF'
false|||exit 0, printed: published, |
true|||exit 0, printed: draft, |
false|release not found||exit 0, printed: none, |
false|release not found|planted-v1|exit 1, printed: , |there is one
false|release not found|gh: HTTP 502|exit 1, printed: , |gh: HTTP 502
false|HTTP 403: rate limit exceeded||exit 1, printed: , |HTTP 403: rate limit exceeded
false|gh: command not found||exit 1, printed: , |command not found
|||exit 1, printed: , |unknown
EOF
    said=$(PATH="$GH_STUB:$PATH" pin_answer ./scripts/vox release state "")
    [[ "$said" == "exit 1, "*"needs a tag"* ]] || echo "with no tag: $(tail -n 1 <<< "$said")"
    said=$(./scripts/vox release 2>&1)
    [[ "$(./scripts/vox)" == *$'\n  release state '* && "${said%%$'\n'*}" == *"| state"* ]] \
        || echo "the usage text or the refusal of a missing command does not list release state"
}
none_of "vox release state tells a published release, a draft and none apart, and fails when the lookup does" \
    "vox release state does not tell a published release, a draft, none and a failed lookup apart" "$(state_faults)"

# Two steps of a release act on that state. The skip check builds when it is none, and stops at a draft
# with the dispatch that replaces it. The guard of a published tag stops when it is published, unless the
# run is on the commit of the tag, and when origin does not answer. Both stop when the lookup fails, and
# at a word they do not know.
#
# `lookup_faults FILE` prints each line of its table that a step of FILE does not match: the step, the
# commit it runs on, origin, the state, what the step does, and what it says or hands to the later steps.
# The steps run in the repository of the changelogs, for the tag notes-v0.2, which main has left behind.
# The vox in it takes the token of the step and prints the state. With no state it runs the vox of this
# repository, whose gh fails.
LOOKUP_REPO=$ISSUED/repo
mkdir -p "$LOOKUP_REPO/scripts"
cat > "$LOOKUP_REPO/scripts/vox" <<EOF
#!/bin/bash
[ "\$*" = "release state notes-v0.2" ] && [ -n "\$GH_TOKEN" ] || exit 64
[ -z "\$STUB_STATE" ] || { echo "\$STUB_STATE"; exit; }
exec bash "$VOX_ROOT/scripts/vox" "\$@"
EOF
chmod +x "$LOOKUP_REPO/scripts/vox"
lookup_faults() {
    local step at origin state want says name out did
    while IFS='|' read -r step at origin state want says; do
        name=$SKIP_CHECK
        [ "$step" = skip ] || name="Refuse to move a published tag"
        git -C "$LOOKUP_REPO" checkout -q "$at"
        git -C "$LOOKUP_REPO" config remote.origin.url "$origin"
        : > "$LOOKUP_REPO.output"
        did=stops
        ! out=$(STEP_BIN=$GH_STUB STUB_GH_VIEW_ERROR="HTTP 403: rate limit exceeded" STUB_STATE=$state GH_TOKEN="" \
            release_run "$1" notes-v0.2 "$name" "$LOOKUP_REPO") || did="goes on"
        out="$out $(cat "$LOOKUP_REPO.output")"
        [[ "$did" == "$want" && "$out" == *"$says"* ]] \
            || echo "the $step step on $at, origin $origin, with ${state:-a gh that fails} $did:$out"
    done <<'EOF'
skip|main|.|published|goes on|changed=false
skip|main|.|none|goes on|changed=true
skip|main|.|draft|stops|notes-v0.2 is a draft, so nothing is published under it. To build and publish it again: gh workflow run release-notes.yml --ref main -f publish=true
skip|main|.|planted|stops|'planted'
skip|main|.||stops|HTTP 403
guard|main|.|published|stops|already published from
guard|main|.|draft|goes on|
guard|main|.|none|goes on|
guard|main|.|planted|stops|'planted'
guard|main|.||stops|HTTP 403
guard|notes-v0.2|.|published|goes on|
guard|main|nowhere|published|stops|nowhere
EOF
}
none_of "the skip check and the guard of a release act on its state, and stop when a lookup fails" \
    "the skip check or the guard of a release does not act on its state, or goes on when a lookup fails" \
    "$(lookup_faults "$RELEASE_WF")"
finds lookup_faults reusable-release "a failed lookup taken for no release" "the guard step on main, origin ., with a gh that fails goes on" \
    -e 's/(release state [^)]*)\)/\1 || echo none)/'
finds lookup_faults reusable-release "an unknown state taken for no release" "the skip step on main, origin ., with planted goes on" \
    -e 's/none\)/none|planted)/'

log_blue "── a native build publishes nothing ────────────────────────"
# Publishing a runtime is `./scripts/vox release publish-libs` or `publish-llama-libs`, run by hand
# after a check on a device. A build script therefore names no publish script and no publish route
# outside its comments, whatever flag it is given.
for engine in llama whisper; do
    calls=$(grep -nE 'publish_[a-z_]*libs|release[[:space:]]+publish' "scripts/check_$engine.sh" \
        | grep -vE '^[0-9]+:[[:space:]]*#' || true)
    if [ -z "$calls" ]; then
        ok "check_$engine.sh names no publish script and no publish route"
    else
        bad "check_$engine.sh can run a publish" "$(printf '%s' "$calls" | head -2 | tr '\n' ' ')"
    fi
done

# `native_sandbox DIR ENGINE` puts a tree of its own around a copy of ENGINE's build script, of the
# version check the whisper build calls and of scripts/lib: an engine source directory that needs no
# submodule, an NDK folder with a strip tool and an OpenMP runtime, a version catalogue that pins
# $NATIVE_NDK_PIN, an NDK no machine has, and a bin directory whose git, cmake, nm and gh are stubs.
# The strip tool exits with STUB_STRIP_EXIT, 0 when unset.
#
# The stub cmake writes CMakeCache.txt for a configure, a libOpenCL.a holding `built` for a build of
# a tree named *-opencl-stub, and the engine's library beside a libggml-base.so for any other build.
# It logs each call to DIR/cmake.log under the name of its step: shim-configure, shim-build, configure or build. The step
# STUB_CMAKE_FAIL names fails, a configure after it has written its cache, as cmake's does; with
# STUB_CMAKE_FAIL=shim-library the shim build ends well and leaves no library. Before an engine
# build the stub copies the files of DIR/arrives, when there is such a directory, into jniLibs with
# their times: the libraries another build deploys while this one compiles. With STUB_BUILD_HOLD
# set, an engine build first writes the pid of the script that called it to DIR/building and waits,
# 10 s at most, until DIR/go exists, so a case can act while the build runs and then let it end.
#
# The stub git keeps the revision that is checked out in DIR/head, $NATIVE_PIN at first: `rev-parse`
# prints it and `checkout` replaces it. It answers the tag questions from STUB_LATEST_TAG and
# STUB_HEAD_TAG: the first is in the submodule for `tag` and upstream for `ls-remote`, at another
# commit than $NATIVE_PIN, and `rev-parse` finds no tag. It logs its calls to DIR/git.log. The stub
# nm lists a JNI export of each engine and a whisper_init symbol, or with STUB_NM_NO_JNI set that
# symbol alone. The two publish scripts and the dispatcher are files that only append their call to
# DIR/published, and the stub gh appends its own to DIR/gh.log, so a publish by any route leaves a
# line and reaches nothing.
NATIVE_PIN=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
NATIVE_NDK_PIN=0.0.0-sandbox
native_sandbox() {
    local dir=$1 engine=$2 cpp="$1/vox-commander/src/main/cpp" ndk="$1/ndk/toolchains/llvm/prebuilt/host" tool
    mkdir -p "$dir/scripts/lib" "$dir/bin" "$dir/gradle" "$ndk/bin" "$ndk/lib/aarch64" \
        "$cpp/llama.cpp" "$cpp/whisper.cpp" "$cpp/llama-build" || return 1
    cp "$VOX_ROOT/scripts/check_$engine.sh" "$VOX_ROOT/scripts/check_whisper_version.sh" \
        "$dir/scripts/" || return 1
    cp "$VOX_ROOT"/scripts/lib/*.sh "$dir/scripts/lib/" || return 1
    : > "$cpp/llama.cpp/CMakeLists.txt"
    : > "$cpp/whisper.cpp/CMakeLists.txt"
    : > "$ndk/lib/aarch64/libomp.so"
    cat > "$ndk/bin/llvm-strip" <<'EOF'
#!/bin/bash
exit "${STUB_STRIP_EXIT:-0}"
EOF
    printf 'ndk = "%s"\n' "$NATIVE_NDK_PIN" > "$dir/gradle/libs.versions.toml"
    printf '%s\n' "$NATIVE_PIN" > "$dir/head"
    for tool in vox publish_llama_libs.sh publish_whisper_libs.sh; do
        cat > "$dir/scripts/$tool" <<'EOF'
#!/bin/bash
printf '%s\n' "$0 $*" >> "$(dirname "$0")/../published"
EOF
    done
    cat > "$dir/bin/gh" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "$SANDBOX/gh.log"
exit 1
EOF
    cat > "$dir/bin/git" <<'EOF'
#!/bin/bash
printf '%s\n' "$*" >> "$SANDBOX/git.log"
prev=""
for a in "$@"; do
    if [ "$prev" = checkout ]; then
        printf '%s\n' "$a" > "$SANDBOX/head"
        exit 0
    fi
    case "$a" in
        rev-parse)
            case "$*" in *refs/tags/*) exit 1 ;; esac
            cat "$SANDBOX/head"; exit 0 ;;
        fetch) exit 0 ;;
        ls-remote)
            [ -z "${STUB_LATEST_TAG:-}" ] \
                || printf '%040d\trefs/tags/%s\n' 1 "$STUB_LATEST_TAG"
            exit 0 ;;
        tag) [ -z "${STUB_LATEST_TAG:-}" ] || echo "$STUB_LATEST_TAG"; exit 0 ;;
        describe) [ -n "${STUB_HEAD_TAG:-}" ] || exit 1; echo "$STUB_HEAD_TAG"; exit 0 ;;
    esac
    prev=$a
done
exit 0
EOF
    cat > "$dir/bin/cmake" <<'EOF'
#!/bin/bash
tree=""; build=""; prev=""
for a in "$@"; do
    case "$prev" in
        -B) tree=$a ;;
        --build) build=$a ;;
    esac
    prev=$a
done
step=configure
if [ -n "$build" ]; then
    step=build
    case "$build" in *-opencl-stub) step=shim-build ;; esac
elif [ -n "$tree" ]; then
    step=shim-configure
fi
printf '%s: %s\n' "$step" "$*" >> "$SANDBOX/cmake.log"
fail="${STUB_CMAKE_FAIL:-}"
case "$step" in
    shim-configure) mkdir -p "$tree" && : > "$tree/CMakeCache.txt" ;;
    configure) : > CMakeCache.txt ;;
    shim-build)
        [ "$fail" = shim-build ] || [ "$fail" = shim-library ] || echo built > "$build/libOpenCL.a" ;;
    build)
        if [ -n "${STUB_BUILD_HOLD:-}" ]; then
            echo "$PPID" > "$SANDBOX/building"
            n=0
            while [ ! -e "$SANDBOX/go" ] && [ "$n" -lt 100 ]; do
                sleep 0.1
                n=$((n + 1))
            done
        fi
        if [ -d "$SANDBOX/arrives" ]; then
            cp -p "$SANDBOX"/arrives/* "$SANDBOX/vox-commander/src/main/jniLibs/arm64-v8a/"
        fi
        echo ggml > "$build/libggml-base.so"
        [ "$fail" = build ] || echo engine > "$build/$STUB_ENGINE_LIB" ;;
esac
[ "$fail" != "$step" ]
EOF
    cat > "$dir/bin/nm" <<'EOF'
#!/bin/bash
if [ -z "${STUB_NM_NO_JNI:-}" ]; then
    echo "0000000000000000 T Java_com_voxapps_llamacpp_LlamaBridgeImpl_nativeLoadModel"
    echo "0000000000000000 T Java_com_whispercpp_whisper_WhisperLib_00024Companion_initContext"
fi
echo "0000000000000000 T whisper_init_from_file_with_params"
EOF
    chmod +x "$dir"/bin/* "$dir/scripts/vox" "$dir"/scripts/*.sh "$ndk/bin/llvm-strip"
}

# `native_run DIR ENGINE [flag]` runs that copy with stdin from /dev/null and its output in DIR/out.
native_run() {
    local dir=$1 engine=$2
    shift 2
    (
        cd "$dir" || exit 1
        PATH="$dir/bin:$PATH" SANDBOX="$dir" VOX_NDK="$dir/ndk" STUB_ENGINE_LIB="lib$engine.so" \
            bash "scripts/check_$engine.sh" "$@"
    ) < /dev/null > "$dir/out" 2>&1
}

# `native_tags ENGINE` puts in latest and head_tag a release tag and an older one that is checked
# out, in the engine's own form: b-numbers for llama, v-versions for whisper.
native_tags() {
    latest=b9999; head_tag=b1
    [ "$1" = llama ] || { latest=v9.9.9; head_tag=v1.0.0; }
}

# One sandbox for each engine, four builds in a row. The first builds the stub of a new build tree. The
# stub's library is then overwritten with `stale` before each later build: a build with no flag
# leaves it, a forced one and an upgrade to a newer tag put a built one in its place, and the
# upgrade also removes the build tree with a file left in it. Neither of those two leaves a line in
# DIR/published or DIR/gh.log. After the first build jniLibs holds what the engine deploys and not
# the ggml library of its build tree.
for engine in llama whisper; do
    scratch NATIVE
    native_tags "$engine"
    if ! native_sandbox "$NATIVE" "$engine" || ! native_run "$NATIVE" "$engine" \
            || [ ! -f "$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a/lib$engine.so" ]; then
        bad "the stubbed $engine build does not run to its deploy" \
            "$(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
        continue
    fi
    stub_lib=$(find "$NATIVE/vox-commander" -name libOpenCL.a)
    if [ ! -f "$stub_lib" ]; then
        bad "the stubbed $engine build leaves no single OpenCL stub library" "found: $stub_lib"
        continue
    fi
    held=$(cd "$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a" && printf '%s ' *)
    own="libllama.so "
    [ "$engine" = llama ] || own="libomp.so libwhisper.so "
    if [ "$held" = "$own" ]; then
        ok "a $engine build deploys its own libraries and no ggml library of its build tree"
    else
        bad "a $engine build does not deploy its own libraries alone" "jniLibs holds: $held"
    fi

    echo stale > "$stub_lib"
    native_run "$NATIVE" "$engine"; rc=$?
    if [ "$rc" -eq 0 ] && [ "$(cat "$stub_lib" 2>/dev/null)" = stale ]; then
        ok "a plain $engine build keeps the OpenCL stub of its build tree"
    else
        bad "a plain $engine build does not keep the OpenCL stub of its build tree" \
            "exit $rc, the stub library holds: $(cat "$stub_lib" 2>/dev/null)"
    fi

    native_run "$NATIVE" "$engine" --force-rebuild; rc=$?
    if [ "$rc" -eq 0 ] && [ ! -e "$NATIVE/published" ] && [ ! -s "$NATIVE/gh.log" ]; then
        ok "a forced $engine rebuild publishes nothing"
    else
        bad "a forced $engine rebuild publishes" \
            "exit $rc: $(cat "$NATIVE/published" "$NATIVE/gh.log" 2>/dev/null | head -2 | tr '\n' ' ')"
    fi
    if [ "$rc" -eq 0 ] && [ "$(cat "$stub_lib" 2>/dev/null)" = built ]; then
        ok "a forced $engine rebuild rebuilds its OpenCL stub"
    else
        bad "a forced $engine rebuild keeps the OpenCL stub it found" \
            "exit $rc, the stub library holds: $(cat "$stub_lib" 2>/dev/null)"
    fi

    rm -f "$NATIVE/published" "$NATIVE/gh.log" "$NATIVE/git.log"
    echo stale > "$stub_lib"
    older="${stub_lib%-opencl-stub/*}/older"
    : > "$older"
    STUB_LATEST_TAG=$latest STUB_HEAD_TAG=$head_tag native_run "$NATIVE" "$engine" --upgrade; rc=$?
    if [ "$rc" -eq 0 ] && grep -q "^checkout $latest" "$NATIVE/git.log" 2>/dev/null \
            && [ ! -e "$NATIVE/published" ] && [ ! -s "$NATIVE/gh.log" ]; then
        ok "an upgrade of $engine to a newer tag publishes nothing"
    else
        bad "an upgrade of $engine to a newer tag publishes, or checks out no tag" \
            "exit $rc: $(cat "$NATIVE/published" "$NATIVE/gh.log" 2>/dev/null | head -2 | tr '\n' ' ')"
    fi
    if [ "$rc" -eq 0 ] && [ ! -e "$older" ] && [ "$(cat "$stub_lib" 2>/dev/null)" = built ]; then
        ok "an upgrade of $engine to a newer tag builds in new trees"
    else
        bad "an upgrade of $engine to a newer tag keeps a tree of the older revision" \
            "exit $rc, the stub library holds: $(cat "$stub_lib" 2>/dev/null), left in the build tree: $(ls "$older" 2>/dev/null)"
    fi
done

log_blue "── a failed native build puts back what it changed ─────────"
# Each case has a sandbox of its own. `native_before DIR ENGINE` makes it as a tree is before an
# upgrade: the sources at $NATIVE_PIN and, in jniLibs, each library the engine deploys holding
# `previous`. `native_upgrade DIR ENGINE` runs the build with --upgrade while the stub git offers
# the newer tag of `native_tags`, and leaves the exit status in rc. `native_put_back DIR ENGINE`
# says that the sources are at $NATIVE_PIN again and that each of those libraries holds `previous`;
# `native_seen DIR ENGINE` is the detail line of a case that fails.
#
# `native_hold DIR ENGINE [flag]` starts the build in the background with the stub cmake holding
# the engine build, and returns once that build runs: non-zero when the script ended before it, or
# when it has not begun within 10 s. `native_release DIR` lets the build end, waits for the script
# and leaves its exit status in rc.
native_before() {
    local jni="$1/vox-commander/src/main/jniLibs/arm64-v8a"
    native_sandbox "$1" "$2" || return 1
    mkdir -p "$jni" || return 1
    echo previous > "$jni/lib$2.so"
    [ "$2" = llama ] || echo previous > "$jni/libomp.so"
}
native_upgrade() {
    native_tags "$2"
    STUB_LATEST_TAG=$latest STUB_HEAD_TAG=$head_tag native_run "$1" "$2" --upgrade
    rc=$?
}
native_put_back() {
    local jni="$1/vox-commander/src/main/jniLibs/arm64-v8a"
    [ "$(cat "$1/head" 2>/dev/null)" = "$NATIVE_PIN" ] || return 1
    [ "$(cat "$jni/lib$2.so" 2>/dev/null)" = previous ] || return 1
    [ "$2" = llama ] || [ "$(cat "$jni/libomp.so" 2>/dev/null)" = previous ]
}
native_seen() {
    printf 'exit %s, sources at %s, lib%s.so holds: %s' "$rc" "$(cat "$1/head" 2>/dev/null)" "$2" \
        "$(cat "$1/vox-commander/src/main/jniLibs/arm64-v8a/lib$2.so" 2>/dev/null)"
}
native_hold() {
    local n=0
    rm -f "$1/building" "$1/go"
    STUB_BUILD_HOLD=1 native_run "$@" &
    NATIVE_JOB=$!
    while [ ! -s "$1/building" ] && [ "$n" -lt 100 ] && kill -0 "$NATIVE_JOB" 2>/dev/null; do
        sleep 0.1
        n=$((n + 1))
    done
    [ -s "$1/building" ]
}
native_release() {
    : > "$1/go"
    wait "$NATIVE_JOB"
    rc=$?
}

# After the upgrade checkout a build can stop at the NDK lookup, at the configure of the OpenCL
# shim, at its build, or at the check that the build left a library. The NDK lookup fails with the
# sandbox's NDK folder gone: VOX_NDK then names no folder, and the lookup refuses an override that
# names none. A case holds only when the run checked out the newer tag and stopped at the exit it
# names: the last step the stub cmake logged is that exit's, and it logged none before the NDK
# lookup.
for engine in llama whisper; do
    for fault in ndk shim-configure shim-build shim-library; do
        scratch NATIVE
        if ! native_before "$NATIVE" "$engine"; then
            bad "the $engine sandbox for a failed $fault could not be made"
            continue
        fi
        what="NDK lookup"; last=""
        case "$fault" in
            ndk) rm -rf "$NATIVE/ndk" ;;
            shim-configure) what="shim configure"; last=$fault ;;
            shim-build) what="shim build"; last=$fault ;;
            shim-library) what="shim check"; last=shim-build ;;
        esac
        STUB_CMAKE_FAIL=$fault native_upgrade "$NATIVE" "$engine"
        if [ "$rc" -eq 0 ] || ! grep -q "^checkout $latest" "$NATIVE/git.log" 2>/dev/null \
                || [ "$(tail -1 "$NATIVE/cmake.log" 2>/dev/null | cut -d: -f1)" != "$last" ]; then
            bad "the stubbed $engine upgrade does not stop at the $what (it proves nothing)" \
                "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
        elif native_put_back "$NATIVE" "$engine"; then
            ok "a failed $what after an upgrade of $engine leaves the previous pin and library"
        else
            bad "a failed $what after an upgrade of $engine leaves the newer tag checked out" \
                "$(native_seen "$NATIVE" "$engine")"
        fi
    done
done

# The strip tool runs once the new library is in jniLibs, so its failure is an exit after the
# deploy began. With a library there before the upgrade, that one is back; with none, none is left.
for before in previous none; do
    scratch NATIVE
    if ! native_before "$NATIVE" llama; then
        bad "the llama sandbox for a failed strip could not be made"
        continue
    fi
    lib="$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a/libllama.so"
    state="the previous library"
    [ "$before" = previous ] || { rm -f "$lib"; state="no library where there was none"; }
    STUB_STRIP_EXIT=1 native_upgrade "$NATIVE" llama
    now=$(cat "$lib" 2>/dev/null || echo none)
    if [ "$rc" -eq 0 ] || ! grep -q 'Deploying' "$NATIVE/out" 2>/dev/null; then
        bad "the stubbed llama upgrade does not stop at the strip (it proves nothing)" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    elif [ "$(cat "$NATIVE/head" 2>/dev/null)" = "$NATIVE_PIN" ] && [ "$now" = "$before" ]; then
        ok "a failed strip after an upgrade of llama leaves the previous pin and $state"
    else
        bad "a failed strip after an upgrade of llama does not leave the previous pin and $state" \
            "exit $rc, sources at $(cat "$NATIVE/head" 2>/dev/null), libllama.so holds: $now"
    fi
done

# The NDK's libomp.so is there when the whisper build looks for it and gone when the deploy copies
# it: the case removes it while the stub cmake holds the engine build. That is an exit after the
# deploy began, with the new libwhisper.so in jniLibs already, and the previous one is back.
scratch NATIVE
if ! native_before "$NATIVE" whisper; then
    bad "the whisper sandbox for a deploy that fails after its first copy could not be made"
else
    native_tags whisper
    STUB_LATEST_TAG=$latest STUB_HEAD_TAG=$head_tag native_hold "$NATIVE" whisper --upgrade
    began=$?
    find "$NATIVE/ndk" -name libomp.so -exec rm -f {} +
    native_release "$NATIVE"
    if [ "$began" -ne 0 ] || ! grep -q 'Deploying' "$NATIVE/out" 2>/dev/null; then
        bad "the stubbed whisper upgrade does not reach its deploy (it proves nothing)" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    elif [ "$rc" -ne 0 ] && native_put_back "$NATIVE" whisper; then
        ok "a whisper deploy that fails after its first copy puts the previous libraries back"
    else
        bad "a whisper deploy that fails after its first copy leaves the new libwhisper.so" \
            "$(native_seen "$NATIVE" whisper)"
    fi
fi

# A TERM reaches the script alone while the engine build of an upgrade runs. bash runs the trap of a
# signal once the command it waits for has ended, so the case lets the build end after the signal.
# The script then ends with 143, the status a shell reports for TERM, and has put the pin back.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for a TERM during the build could not be made"
        continue
    fi
    native_tags "$engine"
    STUB_LATEST_TAG=$latest STUB_HEAD_TAG=$head_tag native_hold "$NATIVE" "$engine" --upgrade
    began=$?
    [ "$began" -ne 0 ] || kill -s TERM "$(cat "$NATIVE/building")" 2>/dev/null
    native_release "$NATIVE"
    if [ "$began" -ne 0 ]; then
        bad "the stubbed $engine upgrade does not reach its build (it proves nothing)" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    elif [ "$rc" -eq 143 ] && native_put_back "$NATIVE" "$engine"; then
        ok "a TERM during the build after an upgrade of $engine leaves the previous pin and library"
    else
        bad "a TERM during the build after an upgrade of $engine leaves the newer tag checked out" \
            "$(native_seen "$NATIVE" "$engine")"
    fi
done

# The backup folder goes while the build runs, as a clean of untracked files takes it, and the
# build then fails. The rollback has no copy to compare a library in jniLibs with or to put back:
# it removes none of them and says that it is incomplete.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for a backup folder that goes could not be made"
        continue
    fi
    native_tags "$engine"
    STUB_CMAKE_FAIL=build STUB_LATEST_TAG=$latest STUB_HEAD_TAG=$head_tag \
        native_hold "$NATIVE" "$engine" --upgrade
    began=$?
    rm -rf "$NATIVE/scripts/.${engine}_backup"
    native_release "$NATIVE"
    if [ "$began" -ne 0 ] || [ "$rc" -eq 0 ]; then
        bad "the stubbed $engine upgrade does not fail in its build (it proves nothing)" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    elif native_put_back "$NATIVE" "$engine" && grep -q 'Rollback incomplete' "$NATIVE/out"; then
        ok "a failed $engine build whose backup folder is gone keeps its libraries and says so"
    else
        bad "a failed $engine build whose backup folder is gone removes a library or says nothing" \
            "$(native_seen "$NATIVE" "$engine"), lines that say incomplete: $(grep -c 'Rollback incomplete' "$NATIVE/out")"
    fi
done

# An upgrade is configured and its build fails. The sources go back, and the two trees that were
# configured from the newer tag go with them, so the next build makes both again.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for an upgrade that fails in its build could not be made"
        continue
    fi
    STUB_CMAKE_FAIL=build native_upgrade "$NATIVE" "$engine"
    first=$rc
    rm -f "$NATIVE/cmake.log"
    native_run "$NATIVE" "$engine"; rc=$?
    steps=$(cut -d: -f1 "$NATIVE/cmake.log" 2>/dev/null | tr '\n' ' ')
    if [ "$first" -ne 0 ] && [ "$rc" -eq 0 ] \
            && [ "$steps" = "shim-configure shim-build configure build " ]; then
        ok "the $engine build after an upgrade that failed in its build makes both trees again"
    else
        bad "the $engine build after an upgrade that failed in its build keeps a tree of the newer tag" \
            "exits $first then $rc, steps of the second build: $steps"
    fi
done

# An upgrade stops before the run has written a tree: at the check for the file the engine's deploy
# takes from the NDK, which follows the NDK lookup. The two trees of the build before it are still
# configured from the pin the sources go back to, so both stay and the next build has only to
# build.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for an upgrade that stops before it writes a tree could not be made"
        continue
    fi
    needs="$NATIVE/ndk/toolchains/llvm/prebuilt/host/bin/llvm-strip"
    [ "$engine" = llama ] || needs="$NATIVE/ndk/toolchains/llvm/prebuilt/host/lib/aarch64/libomp.so"
    native_run "$NATIVE" "$engine"; first=$?
    mv "$needs" "$needs.away"
    native_upgrade "$NATIVE" "$engine"
    mv "$needs.away" "$needs"
    rm -f "$NATIVE/cmake.log"
    native_run "$NATIVE" "$engine"; second=$?
    steps=$(cut -d: -f1 "$NATIVE/cmake.log" 2>/dev/null | tr '\n' ' ')
    if [ "$first" -ne 0 ] || [ "$rc" -eq 0 ] \
            || ! grep -q "^checkout $latest" "$NATIVE/git.log" 2>/dev/null; then
        bad "the stubbed $engine upgrade does not stop after a build that ended well (it proves nothing)" \
            "exits $first then $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    elif [ "$second" -eq 0 ] && [ "$steps" = "build " ] \
            && [ "$(cat "$NATIVE/head" 2>/dev/null)" = "$NATIVE_PIN" ]; then
        ok "an upgrade of $engine that stops before it writes a tree keeps both trees"
    else
        bad "an upgrade of $engine that stops before it writes a tree removes a tree" \
            "exits $first, $rc, $second, sources at $(cat "$NATIVE/head" 2>/dev/null), steps of the last build: $steps"
    fi
done

# jniLibs holds llama's library beside whisper's, and a llama build can deploy while whisper
# compiles: the stub cmake puts a libllama.so there during the build that then fails. It differs
# from the one that was there when the whisper build began, and its time is before or after that
# build's snapshot.
for age in older newer; do
    scratch NATIVE
    if ! native_before "$NATIVE" whisper; then
        bad "the whisper sandbox for a libllama.so $age than the snapshot could not be made"
        continue
    fi
    lib="$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a/libllama.so"
    echo "llama at the snapshot" > "$lib"
    mkdir -p "$NATIVE/arrives"
    echo "llama deployed since" > "$NATIVE/arrives/libllama.so"
    stamp=200001010000
    [ "$age" = older ] || stamp=203001010000
    touch -t "$stamp" "$NATIVE/arrives/libllama.so"
    STUB_CMAKE_FAIL=build native_upgrade "$NATIVE" whisper
    if [ "$rc" -ne 0 ] && cmp -s "$NATIVE/arrives/libllama.so" "$lib"; then
        ok "a failed whisper build leaves a libllama.so $age than its snapshot byte for byte"
    else
        bad "a failed whisper build overwrites a libllama.so $age than its snapshot" \
            "exit $rc, libllama.so holds: $(cat "$lib" 2>/dev/null)"
    fi
done

# Two failed whisper builds, the second with one of whisper's two libraries gone from jniLibs, so the
# backup folder of the first holds a library that jniLibs no longer does. The snapshot of each holds
# the libraries whisper deploys, as jniLibs has them then, and no other file: not llama's, nor the
# one that is gone.
scratch NATIVE
if ! native_before "$NATIVE" whisper; then
    bad "the whisper sandbox for a backup folder with an earlier library could not be made"
else
    jni="$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a"
    echo llama > "$jni/libllama.so"
    STUB_CMAKE_FAIL=build native_upgrade "$NATIVE" whisper
    both=$(cd "$NATIVE/scripts/.whisper_backup" 2>/dev/null && printf '%s ' *)
    rm -f "$jni/libomp.so"
    STUB_CMAKE_FAIL=build native_upgrade "$NATIVE" whisper
    if [ "$rc" -ne 0 ] && [ ! -e "$jni/libomp.so" ]; then
        ok "a failed whisper build restores no library that only its backup folder held"
    else
        bad "a failed whisper build restores a library that only its backup folder held" \
            "exit $rc, libomp.so in jniLibs holds: $(cat "$jni/libomp.so" 2>/dev/null)"
    fi
    held=$(cd "$NATIVE/scripts/.whisper_backup" 2>/dev/null && printf '%s ' *)
    if [ "$both" = "libomp.so libwhisper.so " ] && [ "$held" = "libwhisper.so " ]; then
        ok "the whisper snapshot holds whisper's libraries of this run and no other file"
    else
        bad "the whisper snapshot does not hold whisper's libraries of this run alone" \
            "with both in jniLibs it holds: $both; with libomp.so gone: $held"
    fi
fi

# cmake writes CMakeCache.txt for a configure that fails as well, and so does the stub. A build
# that reads that file as a finished configure would skip the configure from then on. The first
# build here moves no source, so both its trees stay: the second configures again and builds, and
# has no shim to build.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for a failed configure could not be made"
        continue
    fi
    STUB_CMAKE_FAIL=configure native_run "$NATIVE" "$engine"; first=$?
    rm -f "$NATIVE/cmake.log"
    native_run "$NATIVE" "$engine"; rc=$?
    steps=$(cut -d: -f1 "$NATIVE/cmake.log" 2>/dev/null | tr '\n' ' ')
    if [ "$first" -ne 0 ] && [ "$rc" -eq 0 ] && [ "$steps" = "configure build " ]; then
        ok "the $engine build after a failed configure configures again"
    else
        bad "the $engine build after a failed configure skips the configure, or builds the shim again" \
            "exits $first then $rc, steps of the second build: $steps"
    fi
done

# A build that fails with the sources where it found them has no revision to go back to. It checks
# out nothing, so a branch that is checked out in the submodule stays checked out, and it keeps both
# its trees: the next build has only to build.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for a failed build with no upgrade could not be made"
        continue
    fi
    STUB_CMAKE_FAIL=build native_run "$NATIVE" "$engine"; rc=$?
    rm -f "$NATIVE/cmake.log"
    native_run "$NATIVE" "$engine"; second=$?
    steps=$(cut -d: -f1 "$NATIVE/cmake.log" 2>/dev/null | tr '\n' ' ')
    if [ "$rc" -ne 0 ] && ! grep -q checkout "$NATIVE/git.log" 2>/dev/null \
            && [ "$second" -eq 0 ] && [ "$steps" = "build " ]; then
        ok "a failed $engine build that moved no source checks out nothing and keeps its trees"
    else
        bad "a failed $engine build that moved no source checks a revision out, or loses a tree" \
            "exits $rc then $second, steps of the second build: $steps, git ran: $(grep checkout "$NATIVE/git.log" 2>/dev/null | head -1)"
    fi
done

# The whisper build compiles a library whose dynamic symbols hold whisper_init and none of the JNI
# exports the app calls. The integrity check refuses it, and jniLibs keeps the libraries it held.
scratch NATIVE
if ! native_before "$NATIVE" whisper; then
    bad "the whisper sandbox for a library without its JNI exports could not be made"
else
    STUB_NM_NO_JNI=1 native_run "$NATIVE" whisper; rc=$?
    if [ "$rc" -ne 0 ] && grep -q 'Integrity check FAILED' "$NATIVE/out" \
            && native_put_back "$NATIVE" whisper; then
        ok "a libwhisper.so without its JNI exports fails the integrity check and is not deployed"
    else
        bad "a libwhisper.so without its JNI exports is deployed" "$(native_seen "$NATIVE" whisper)"
    fi
fi

log_blue "── a native build stops where its fault is ─────────────────"
# The llama deploy strips its library with the NDK's llvm-strip, and the whisper deploy copies the
# NDK's aarch64 libomp.so beside its own library. An NDK that lacks the file an engine needs stops
# that engine's build as soon as the NDK is found: the stub cmake runs no step, jniLibs keeps what
# it held, and the output names the file and says neither `stripped` nor `deployed`. After an
# upgrade checkout the stop puts the pin back, as every failure exit does.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine"; then
        bad "the $engine sandbox for an NDK that lacks a file could not be made"
        continue
    fi
    lacks=llvm-strip
    [ "$engine" = llama ] || lacks=libomp.so
    find "$NATIVE/ndk" -name "$lacks" -exec rm -f {} +
    native_upgrade "$NATIVE" "$engine"
    if ! grep -q "^checkout $latest" "$NATIVE/git.log" 2>/dev/null; then
        bad "the stubbed $engine upgrade checks out no newer tag (it proves nothing)" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    elif [ "$rc" -ne 0 ] && [ ! -e "$NATIVE/cmake.log" ] && grep -q "$lacks" "$NATIVE/out" \
            && ! grep -qE 'stripped|deployed' "$NATIVE/out" && native_put_back "$NATIVE" "$engine"; then
        ok "an NDK with no $lacks stops the $engine build before it compiles, and the upgrade goes back"
    else
        bad "an NDK with no $lacks does not stop the $engine build before it compiles" \
            "$(native_seen "$NATIVE" "$engine"), steps: $(cut -d: -f1 "$NATIVE/cmake.log" 2>/dev/null | tr '\n' ' ')"
    fi
done

# The OpenMP runtime is the libomp.so of a folder named aarch64. Here the host folder of the NDK
# has that word in its name and the only libomp.so is in the folder of another architecture: the
# whisper build stops as it does with none.
scratch NATIVE
prebuilt="$NATIVE/ndk/toolchains/llvm/prebuilt"
if ! native_before "$NATIVE" whisper || ! mv "$prebuilt/host" "$prebuilt/linux-aarch64" \
        || ! mv "$prebuilt/linux-aarch64/lib/aarch64" "$prebuilt/linux-aarch64/lib/arm"; then
    bad "the whisper sandbox for a libomp.so of another architecture could not be made"
else
    native_run "$NATIVE" whisper; rc=$?
    if [ "$rc" -ne 0 ] && [ ! -e "$NATIVE/cmake.log" ] && grep -q 'libomp\.so' "$NATIVE/out"; then
        ok "a libomp.so of another architecture stops the whisper build, in an NDK whose path holds aarch64"
    else
        bad "the whisper build takes a libomp.so of another architecture in an NDK whose path holds aarch64" \
            "exit $rc, steps: $(cut -d: -f1 "$NATIVE/cmake.log" 2>/dev/null | tr '\n' ' ')"
    fi
fi

# A Windows NDK names its strip tool llvm-strip.exe. An NDK that holds only that name builds and
# deploys as one that holds llvm-strip does.
scratch NATIVE
prebuilt="$NATIVE/ndk/toolchains/llvm/prebuilt"
if ! native_before "$NATIVE" llama \
        || ! mv "$prebuilt/host/bin/llvm-strip" "$prebuilt/host/bin/llvm-strip.exe"; then
    bad "the llama sandbox for an NDK whose strip tool is llvm-strip.exe could not be made"
else
    native_run "$NATIVE" llama; rc=$?
    if [ "$rc" -eq 0 ] && grep -q stripped "$NATIVE/out" \
            && [ "$(cat "$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a/libllama.so" 2>/dev/null)" = engine ]; then
        ok "an NDK whose strip tool is llvm-strip.exe builds and deploys llama"
    else
        bad "an NDK whose strip tool is llvm-strip.exe stops the llama build" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    fi
fi

# An NDK reached through symlinks, as an SDK tree assembled from them is: VOX_NDK names a symlink to
# the NDK folder, and the host folder under `prebuilt`, below the folder the strip lookup starts in,
# is a symlink too. The lookups of the two files follow both, so each engine builds and deploys.
for engine in llama whisper; do
    scratch NATIVE
    prebuilt="$NATIVE/ndk.real/toolchains/llvm/prebuilt"
    if ! native_before "$NATIVE" "$engine" || ! mv "$NATIVE/ndk" "$NATIVE/ndk.real" \
            || ! ln -s "$NATIVE/ndk.real" "$NATIVE/ndk" || ! mv "$prebuilt/host" "$NATIVE/host.real" \
            || ! ln -s "$NATIVE/host.real" "$prebuilt/host"; then
        bad "the $engine sandbox for an NDK behind symlinks could not be made"
        continue
    fi
    native_run "$NATIVE" "$engine"; rc=$?
    if [ "$rc" -eq 0 ] \
            && [ "$(cat "$NATIVE/vox-commander/src/main/jniLibs/arm64-v8a/lib$engine.so" 2>/dev/null)" = engine ]; then
        ok "an NDK behind symlinks builds and deploys $engine"
    else
        bad "an NDK behind symlinks stops the $engine build" \
            "exit $rc: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    fi
done

# VOX_NDK names no folder while the NDK the catalogue pins is installed, in the SDK that ANDROID_HOME
# names. The lookup refuses the override by name, and no build runs with the pinned NDK in its
# place.
for engine in llama whisper; do
    scratch NATIVE
    if ! native_before "$NATIVE" "$engine" || ! mkdir -p "$NATIVE/sdk/ndk" \
            || ! mv "$NATIVE/ndk" "$NATIVE/sdk/ndk/$NATIVE_NDK_PIN"; then
        bad "the $engine sandbox for a VOX_NDK that names no folder could not be made"
        continue
    fi
    ANDROID_HOME="$NATIVE/sdk" native_run "$NATIVE" "$engine"; rc=$?
    if [ "$rc" -ne 0 ] && [ ! -e "$NATIVE/cmake.log" ] \
            && grep -F "$NATIVE/ndk" "$NATIVE/out" 2>/dev/null | grep -q VOX_NDK; then
        ok "a VOX_NDK that names no folder stops the $engine build, with the pinned NDK installed"
    else
        bad "a VOX_NDK that names no folder lets the $engine build go on with the pinned NDK" \
            "exit $rc, built with: $(grep -o 'CMAKE_TOOLCHAIN_FILE=[^ ]*' "$NATIVE/cmake.log" 2>/dev/null | head -1)"
    fi
done

# The NDK lookup with no SDK to find. The script below runs it over the catalogue of $NATIVE with
# vox_android_sdk replaced by a function that finds none: one of the paths the real one reads is
# fixed, and a machine that has it could not run the case. `ndk_with_no_sdk VAR PATH` runs that
# script with VAR set to PATH and no other NDK variable. The lookup returns the folder VAR names
# when its name ends in the pinned version, and none for a folder of another version.
scratch NATIVE
mkdir -p "$NATIVE/gradle" "$NATIVE/kept/$NATIVE_NDK_PIN" "$NATIVE/kept/another"
printf 'ndk = "%s"\n' "$NATIVE_NDK_PIN" > "$NATIVE/gradle/libs.versions.toml"
cat > "$NATIVE/lookup.sh" <<'EOF'
#!/bin/bash
source "$1/scripts/lib/common.sh"
vox_android_sdk() { return 1; }
PROJECT_ROOT=$2
vox_android_ndk
EOF
ndk_with_no_sdk() {
    env -u VOX_NDK -u ANDROID_NDK_HOME -u ANDROID_NDK_ROOT "$1=$2" \
        bash "$NATIVE/lookup.sh" "$VOX_ROOT" "$NATIVE" 2>/dev/null
}
for var in ANDROID_NDK_HOME ANDROID_NDK_ROOT; do
    pinned=$(ndk_with_no_sdk "$var" "$NATIVE/kept/$NATIVE_NDK_PIN"); rc=$?
    other=$(ndk_with_no_sdk "$var" "$NATIVE/kept/another"); other_rc=$?
    if [ "$rc" -eq 0 ] && [ "$pinned" = "$NATIVE/kept/$NATIVE_NDK_PIN" ] \
            && [ "$other_rc" -ne 0 ] && [ -z "$other" ]; then
        ok "with no SDK found, the NDK lookup returns the pinned NDK that $var names, and no other"
    else
        bad "with no SDK found, the NDK lookup does not return the pinned NDK that $var names" \
            "exit $rc, returned: $pinned; for another NDK exit $other_rc, returned: $other"
    fi
done

log_blue "── a native build inits its own submodule ──────────────────"
# A checkout that has not initialised the engine's submodule, built with the real git: the sandbox is
# a repository whose index holds the gitlink over an empty directory. The upstream of that gitlink is
# a repository beside it with a submodule of its own, `nested`. The build inits the engine's sources
# and leaves the nested directory empty. The upstream of llama then gets a release tag on a commit
# that is on no branch, which a fetch that does not ask for the tags leaves out, and the next build
# names it.
#
# GIT_ALLOW_PROTOCOL lets git use a path on this machine and no URL, so none of these builds reaches
# the network, and the version check the whisper build calls gets no answer for its GitHub URL.
#
# `fixture_repo DIR FILE` makes DIR a repository of its own with one commit, which holds FILE.
# `native_gitlink DIR PATH UPSTREAM` records the commit of the repository at UPSTREAM as the
# submodule PATH in the index of the repository at DIR.
fixture_repo() {
    (
        mkdir -p "$1" || exit 1
        cd "$1" || exit 1
        git init -q . || exit 1
        git config user.email t@t || exit 1
        git config user.name t || exit 1
        git config commit.gpgsign false || exit 1
        echo source > "$2" || exit 1
        git add "$2" || exit 1
        git commit -qm one
    ) > /dev/null 2>&1
}
native_gitlink() {
    git config -f "$1/.gitmodules" "submodule.$2.path" "$2" || return 1
    git config -f "$1/.gitmodules" "submodule.$2.url" "$3" || return 1
    git -C "$1" update-index --add --cacheinfo "160000,$(git -C "$3" rev-parse HEAD),$2"
}
native_uninitialised() {
    local dir=$1 link="vox-commander/src/main/cpp/$2.cpp"
    native_sandbox "$dir" "$2" || return 1
    rm "$dir/bin/git" "$dir/$link/CMakeLists.txt" || return 1
    fixture_repo "$dir/nested" CMakeLists.txt || return 1
    fixture_repo "$dir/upstream" CMakeLists.txt || return 1
    native_gitlink "$dir/upstream" nested "$dir/nested" || return 1
    git -C "$dir/upstream" add .gitmodules || return 1
    git -C "$dir/upstream" commit -qm nested || return 1
    git init -q "$dir" || return 1
    native_gitlink "$dir" "$link" "$dir/upstream" || return 1
    git -C "$dir" -c user.email=t@t -c user.name=t -c commit.gpgsign=false commit -qm pin
}
for engine in llama whisper; do
    scratch NATIVE
    native_tags "$engine"
    if ! native_uninitialised "$NATIVE" "$engine" > /dev/null 2>&1; then
        bad "the $engine sandbox with an uninitialised submodule could not be made"
        continue
    fi
    sources="$NATIVE/vox-commander/src/main/cpp/$engine.cpp"
    GIT_ALLOW_PROTOCOL="file" native_run "$NATIVE" "$engine"; rc=$?
    if [ "$rc" -eq 0 ] && [ -f "$sources/CMakeLists.txt" ] && [ ! -e "$sources/nested/CMakeLists.txt" ]; then
        ok "a $engine build with no sources inits its submodule, and no submodule nested in it"
    else
        bad "a $engine build with no sources does not init its submodule, or inits one nested in it" \
            "exit $rc, sources: $(cd "$sources" 2>/dev/null && find . -name CMakeLists.txt | tr '\n' ' '), output ends: $(tail -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    fi

    [ "$engine" = llama ] || continue
    release=$(git -C "$NATIVE/upstream" commit-tree -m release "HEAD^{tree}")
    git -C "$NATIVE/upstream" tag "$latest" "$release"
    GIT_ALLOW_PROTOCOL="file" native_run "$NATIVE" "$engine"; rc=$?
    if [ "$rc" -eq 0 ] && grep -qF "release $latest is available" "$NATIVE/out"; then
        ok "a $engine build fetches the tags of its submodule"
    else
        bad "a $engine build does not fetch the tags of its submodule" \
            "exit $rc, output: $(head -2 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
    fi
done

log_blue "── OpenCV is built again when its output does not hold ─────"
# The OpenCV build script in a repository of its own that pins one commit of a submodule. Its home holds
# an SDK, which no variable names, and the artifacts of two onnxruntime versions; a third lies in another
# Gradle home. cmake and ninja are stubs. cmake makes a file named configured and, as OpenCV's own CMake
# files do, fails without an SDK in its environment. ninja makes a file named built and what a build
# leaves: a Java source, the JNI library and the two module libraries that one needs, each a stand-in of
# the pairing cases. STUB_LOST names a module it does not leave, and with STUB_JNI=odd the JNI library
# needs one that nothing provides.
#
# `opencv_run` runs `vox native opencv` there, `opencv_run -stamp` the route of the stamp, both with the
# variable that OPENCV_ENV sets, and leaves the output in out, the status in rc, and yes or no in built.
scratch OPENCV
opencv_run() {
    rm -f "$OPENCV/built" "$OPENCV/configured"
    out=$(env -u VOX_NDK -u ANDROID_NDK_HOME -u ANDROID_NDK_ROOT -u ANDROID_HOME -u ANDROID_SDK_ROOT \
        -u GRADLE_USER_HOME HOME="$OPENCV/home" PATH="$OPENCV/bin:$PATH" STANDINS="$PAIRING/opencv" \
        ${OPENCV_ENV:+"$OPENCV_ENV"} bash "$OPENCV/scripts/vox" native "opencv${1:-}" 2>&1); rc=$?
    built=no
    [ ! -e "$OPENCV/built" ] || built=yes
}
opencv_seen() { printf 'exit %s, built: %s, output ends: %s' "$rc" "$built" "$(tail -2 <<< "$out" | tr '\n' ' ')"; }
opencv_pin() { sed -i.old "s/^$1 = .*/$1 = \"$2\"/" "$OPENCV/gradle/libs.versions.toml"; }
opencv_commit() { git -C "$OPENCV/vendor/opencv" -c commit.gpgsign=false commit -q --allow-empty -m "$1"; }
app_onnxruntime() { cat "$app/libonnxruntime.so" 2>/dev/null || echo none; }
opencv_fixture() {
    local version home cached=caches/modules-2/files-2.1/com.microsoft.onnxruntime/onnxruntime-android
    mkdir -p "$OPENCV/bin" "$OPENCV/gradle" "$OPENCV/scripts/lib" || return 1
    cp scripts/vox scripts/build_opencv_android.sh scripts/check_native_pairing.py "$OPENCV/scripts/" || return 1
    cp scripts/lib/common.sh "$OPENCV/scripts/lib/" || return 1
    printf '%s = "1.0"\n' ndk onnxruntime > "$OPENCV/gradle/libs.versions.toml"
    for version in 1.0 2.0 3.0; do
        home="$OPENCV/home/.gradle"
        [ "$version" != 3.0 ] || home="$OPENCV/gradle-home"
        mkdir -p "$OPENCV/home/Android/Sdk/ndk/$version/toolchains/llvm/prebuilt/linux-host" \
            "$home/$cached/$version" || return 1
        python3 -c 'import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as aar: aar.writestr("jni/arm64-v8a/libonnxruntime.so", sys.argv[2])' \
            "$home/$cached/$version/onnxruntime-android-$version.aar" "$version" || return 1
    done
    cat > "$OPENCV/bin/cmake" <<'EOF'
#!/bin/bash
: > "$(dirname "$0")/../configured"
[ -d "${ANDROID_HOME:-}" ]
EOF
    cat > "$OPENCV/bin/ninja" <<'EOF'
#!/bin/bash
[ $# -eq 0 ] || exit 0
mkdir -p jni/arm64-v8a lib/arm64-v8a modules/java_bindings_generator/gen/java/org/opencv
cp "$STANDINS/libopencv_${STUB_JNI:-java5}.so" jni/arm64-v8a/libopencv_java5.so
cp "$STANDINS/libopencv_core.so" "$STANDINS/libopencv_imgproc.so" lib/arm64-v8a/
[ -z "${STUB_LOST:-}" ] || rm "lib/arm64-v8a/libopencv_$STUB_LOST.so"
echo 'class Mat {}' > modules/java_bindings_generator/gen/java/org/opencv/Mat.java
: > "$(dirname "$0")/../built"
EOF
    chmod +x "$OPENCV/bin/cmake" "$OPENCV/bin/ninja"
    fixture_repo "$OPENCV/vendor/opencv" README || return 1
    git init -q "$OPENCV" && native_gitlink "$OPENCV" vendor/opencv "$OPENCV/vendor/opencv" \
        && git -C "$OPENCV" -c user.email=t@t -c user.name=t -c commit.gpgsign=false commit -qm pin
}
module="$OPENCV/vendor/ppocr-sdk/opencv"
app="$OPENCV/vox-vision/src/main/jniLibs/arm64-v8a"
if ! opencv_fixture > /dev/null 2>&1 || ! opencv_run || [ "$built" = no ]; then
    bad "the stubbed OpenCV build does not run to its end" "$(opencv_seen)"
else
    # Each change, whether it makes one build, and the onnxruntime the app then holds. The run after it
    # builds nothing.
    faults=""
    for step in "none no 1.0" "commit yes 1.0" "ndk yes 1.0" "script yes 1.0" "onnxruntime no 2.0" \
            "old-stamp yes 2.0" "module-library yes 2.0" "app-library yes 2.0" "app-onnxruntime no 2.0" \
            "java yes 2.0"; do
        read -r change want version <<< "$step"
        case "$change" in
            commit) opencv_commit two ;;
            ndk | onnxruntime) opencv_pin "$change" 2.0 ;;
            script) echo '# another script' >> "$OPENCV/scripts/build_opencv_android.sh" ;;
            old-stamp) git -C "$OPENCV/vendor/opencv" rev-parse HEAD > "$module/.built-commit"; rm "$module/.built-files" ;;
            module-library) rm "$module/libs/arm64-v8a/libopencv_core.so" ;;
            app-library) rm "$app/libopencv_core.so" ;;
            app-onnxruntime) rm "$app/libonnxruntime.so" ;;
            java) rm "$module/java/org/opencv/Mat.java" ;;
        esac
        opencv_run
        [ "$rc $built $(app_onnxruntime)" = "0 $want $version" ] \
            || faults="$faults$change: exit $rc, built: $built, onnxruntime $(app_onnxruntime); "
        opencv_run
        [ "$rc$built" = 0no ] || faults="$faults$change, the run after it: exit $rc, built: $built; "
    done
    none_of "OpenCV is built again for another commit, NDK or script, for a stamp without them and for a file that is gone, and not for another onnxruntime" \
        "OpenCV is not built again for what changes it alone, or the app holds another onnxruntime than the pinned one" "$faults"

    # VOX_NDK is the NDK of a build in place of the pinned one, and so in its stamp.
    seen=""
    for OPENCV_ENV in "VOX_NDK=$OPENCV/home/Android/Sdk/ndk/1.0" "VOX_NDK=$OPENCV/home/Android/Sdk/ndk/1.0" ""; do
        opencv_run
        seen="$seen$rc$built "
    done
    if [ "$seen" = "0yes 0no 0yes " ]; then
        ok "OpenCV is built again for a VOX_NDK, and again without it"
    else
        bad "OpenCV output of one NDK is taken for that of another" "$seen"
    fi

    # The third version's artifact is in no Gradle home until GRADLE_USER_HOME names the one that has it.
    opencv_pin onnxruntime 3.0
    opencv_run
    seen="$rc$built $(app_onnxruntime)"
    [[ "$out" == *"onnxruntime-android 3.0 in $OPENCV/home/.gradle/caches"* ]] || seen="$seen, unnamed"
    OPENCV_ENV="GRADLE_USER_HOME=$OPENCV/gradle-home" opencv_run
    seen="$seen, $rc$built $(app_onnxruntime)"
    if [ "$seen" = "0no none, 0no 3.0" ]; then
        ok "an onnxruntime artifact that is not found is named, and no other version is left in its place"
    else
        bad "a missing onnxruntime artifact stops the run, or leaves the library of another version" "$seen"
    fi

    opencv_run -stamp
    if [ "$rc" -eq 0 ] && [ "$built" = no ] && [ "$out" = "$(cat "$module/.built-commit")" ]; then
        ok "native opencv-stamp prints the stamp that the build left, and builds nothing"
    else
        bad "native opencv-stamp does not print the stamp that the build left" "$(opencv_seen)"
    fi

    # The JNI library is there and one of the two it needs is not.
    opencv_commit three
    STUB_LOST=imgproc opencv_run
    lost="$(opencv_seen)"
    if [ "$rc" -ne 0 ] && [ "$built" = yes ] && [[ "$out" == *"libopencv_java5.so needs libopencv_imgproc.so"* ]] \
            && opencv_run && [ "$rc$built" = 0yes ]; then
        ok "an OpenCV build that lacks a library its JNI library needs fails, and the next run builds again"
    else
        bad "an OpenCV build that lacks a library its JNI library needs passes" "$lost; the next run: $(opencv_seen)"
    fi
    # This build fails with every file of the last one still there, but not all of them its own.
    opencv_commit four
    STUB_JNI=odd opencv_run
    seen="$rc$built"
    git -C "$OPENCV/vendor/opencv" reset -q --hard HEAD~1
    opencv_run
    if [ "$seen $rc$built" = "1yes 0yes" ]; then
        ok "OpenCV is built again when the change that a build failed on is taken back"
    else
        bad "the output of a failed OpenCV build is taken for that of the build before it" "$seen, then $(opencv_seen)"
    fi

    # No SDK is found from here on, by a function in place of the lookup: one of the paths it reads is
    # fixed. Whole output needs none, and a build stops before it configures anything.
    echo 'vox_android_sdk() { return 1; }' >> "$OPENCV/scripts/lib/common.sh"
    opencv_run
    seen="$rc$built"
    opencv_run -stamp
    seen="$seen $rc"
    rm "$module/.built-commit"
    for OPENCV_ENV in "" "VOX_NDK=$OPENCV/home/Android/Sdk/ndk/1.0"; do
        opencv_run
        [[ "$out" == *"no Android SDK found"* ]] || seen="$seen, no message"
        [ ! -e "$OPENCV/configured" ] || seen="$seen, configured"
        seen="$seen $rc$built"
    done
    OPENCV_ENV=""
    cp scripts/lib/common.sh "$OPENCV/scripts/lib/"
    if [ "$seen" = "0no 0 1no 1no" ]; then
        ok "without an SDK, whole OpenCV output is used and a build stops with a message before it configures"
    else
        bad "without an SDK, whole OpenCV output is refused or a build goes on" "$seen"
    fi

    # Without the submodule's sources, whole output is used as it is, with the pinned onnxruntime, and
    # there is no build for any other. The stamp then has the commit that the repository records.
    opencv_run
    mv "$OPENCV/vendor/opencv/.git" "$OPENCV/away"
    opencv_pin onnxruntime 1.0
    opencv_run
    seen="$rc$built $(app_onnxruntime)"
    opencv_run -stamp
    [ "${out%%$'\n'*}" = "opencv $(git -C "$OPENCV" rev-parse HEAD:vendor/opencv)" ] || seen="$seen, printed $out"
    rm "$app/libopencv_core.so"
    opencv_run
    seen="$seen, $rc$built"
    if [ "$seen" = "0no 1.0, 1no" ]; then
        ok "without the submodule's sources, OpenCV output is used while it is whole"
    else
        bad "without the submodule's sources, whole OpenCV output is refused or a part of it is used" \
            "with whole output and with a part: $seen"
    fi

    # A stamp has one line for each part, and says so where the repository records no commit. Without a
    # version in the catalogue the script stops, and names it.
    git -C "$OPENCV" update-index --force-remove vendor/opencv
    git -C "$OPENCV" -c user.email=t@t -c user.name=t -c commit.gpgsign=false commit -qm "no pin"
    opencv_run -stamp
    seen="$rc $(cut -d ' ' -f 1 <<< "$out" | tr '\n' ' ')${out%%$'\n'*}"
    sed -i.old '/^onnxruntime = /d' "$OPENCV/gradle/libs.versions.toml"
    opencv_run
    [ "$rc" -ne 0 ] && [[ "$out" == *"no onnxruntime version"* ]] || seen="$seen, onnxruntime: exit $rc"
    sed -i.old '/^ndk = /d' "$OPENCV/gradle/libs.versions.toml"
    opencv_run -stamp
    [ "$rc" -ne 0 ] && [[ "$out" == *"no ndk version"* ]] || seen="$seen, ndk: exit $rc"
    if [ "$seen" = "0 opencv script ndk opencv unknown" ]; then
        ok "native opencv-stamp prints three lines without a recorded commit, and stops without an NDK version"
    else
        bad "native opencv-stamp prints a stamp that names no commit or no NDK" "$seen"
    fi
fi

log_blue "── the whisper upgrade offer follows its version check ─────"
# One sandbox made as those of the section above, whose first build inits the submodule. Its pin gets
# the release tag v1.7.1 upstream, and the cases then tag further commits there, none on a branch.
#
# `with_upstream REPO COMMAND...` runs the command with the repository at REPO in place of the GitHub
# URLs that the version checks of the submodules ask, and with git kept off the network as above.
# `tag_upstream TAG` puts an annotated TAG on a new commit upstream and leaves that commit in release.
# `record_pin COMMIT` commits COMMIT as the pin of the sandbox. `offer_run REPO [flag]` runs the whisper
# build that way and leaves its status in rc and the submodule's commit in at; `offer_seen` is the
# detail line of a case that fails.
with_upstream() {
    local repo=$1
    shift
    GIT_ALLOW_PROTOCOL="file" GIT_CONFIG_COUNT=5 GIT_CONFIG_KEY_0="url.$repo.insteadOf" \
        GIT_CONFIG_VALUE_0="https://github.com/ggerganov/whisper.cpp.git" \
        GIT_CONFIG_KEY_1="url.$repo.insteadOf" \
        GIT_CONFIG_VALUE_1="https://github.com/ggml-org/llama.cpp.git" \
        GIT_CONFIG_KEY_2="url.$repo.insteadOf" \
        GIT_CONFIG_VALUE_2="https://github.com/opencv/opencv.git" \
        GIT_CONFIG_KEY_3="url.$repo.insteadOf" \
        GIT_CONFIG_VALUE_3="https://github.com/Re-MENTIA/openwakeword-android-kt.git" \
        GIT_CONFIG_KEY_4="url.$repo.insteadOf" \
        GIT_CONFIG_VALUE_4="https://github.com/PaddlePaddle/PaddleOCR.git" "$@"
}
tag_upstream() {
    release=$(git -C "$NATIVE/upstream" commit-tree -m "$1" "HEAD^{tree}") \
        && git -C "$NATIVE/upstream" tag --no-sign -a -m "$1" "$1" "$release"
}
record_pin() {
    git -C "$NATIVE" update-index --cacheinfo "160000,$1,vox-commander/src/main/cpp/whisper.cpp" \
        && git -C "$NATIVE" -c user.email=t@t -c user.name=t -c commit.gpgsign=false commit -qm pin
}
offer_run() {
    local repo=$1
    shift
    with_upstream "$repo" native_run "$NATIVE" whisper "$@"
    rc=$?
    at=$(git -C "$sources" rev-parse HEAD)
}
offer_seen() {
    printf 'exit %s, submodule at %s, output: %s' "$rc" "${at:0:9}" \
        "$(head -3 "$NATIVE/out" 2>/dev/null | tr '\n' ' ')"
}
scratch NATIVE
sources="$NATIVE/vox-commander/src/main/cpp/whisper.cpp"
rc=""; at=""
if ! native_uninitialised "$NATIVE" whisper > /dev/null 2>&1 || ! offer_run "$NATIVE/upstream" \
        || [ "$rc" -ne 0 ] || ! git -C "$NATIVE/upstream" tag --no-sign v1.7.1; then
    bad "the whisper sandbox for the upgrade offer could not be made" "$(offer_seen)"
else
    pinned=$at

    tag_upstream v1.7.2-pre
    offer_run "$NATIVE/upstream"
    report=$(with_upstream "$NATIVE/upstream" \
        bash "$NATIVE/scripts/check_whisper_version.sh" --report 2>/dev/null)
    if [ "$rc" -eq 0 ] && ! grep -q 'available' "$NATIVE/out" \
            && printf '%s\n' "$report" | grep -qx 'latest_tag=v1.7.1'; then
        ok "a pre-release tag is offered by neither the whisper build nor its version check"
    else
        bad "a pre-release tag is offered by the whisper build or its version check" \
            "$(offer_seen), reported: $(printf '%s' "$report" | tr '\n' ' ')"
    fi

    tag_upstream v1.7.2
    offer_run "$NATIVE/upstream"
    held=$(git -C "$sources" tag -l | tr '\n' ' ')
    if [ "$rc" -eq 0 ] && grep -qF "release v1.7.2 is available. (You are on: ${pinned:0:7}" "$NATIVE/out" \
            && [ "$at" = "$pinned" ] && [ -z "$held" ]; then
        ok "a whisper build names a newer release and fetches no tag for it"
    else
        bad "a whisper build does not name a newer release, or fetches a tag for it" \
            "$(offer_seen), tags in the submodule: $held"
    fi

    offer_run "$NATIVE/upstream" --upgrade
    if [ "$rc" -eq 0 ] && [ "$at" = "$release" ]; then
        ok "a whisper build with --upgrade fetches the newer release and checks it out"
    else
        bad "a whisper build with --upgrade does not check the newer release out" "$(offer_seen)"
    fi

    # The release is checked out and the commit HEAD records is still the older one, which the version
    # check goes by. The submodule holds the tag after a fetch of it, and lacks it after a fetch of
    # the commit alone.
    for held in "with its tag" "without its tag"; do
        [ "$held" = "with its tag" ] || git -C "$sources" tag -d v1.7.2 > /dev/null 2>&1
        offer_run "$NATIVE/upstream"
        if [ "$rc" -eq 0 ] && [ "$at" = "$release" ] && ! grep -q 'available' "$NATIVE/out"; then
            ok "a release checked out $held and not committed is not offered again"
        else
            bad "a release checked out $held and not committed is offered again" "$(offer_seen)"
        fi
    done

    # HEAD then records a commit upstream does not have, and the older one is checked out again. The
    # version check cannot compare that pin, and it still names the release, which is what the build needs.
    record_pin 4040404040404040404040404040404040404040 > /dev/null 2>&1
    git -C "$sources" checkout -q "$pinned"
    offer_run "$NATIVE/upstream"
    named=$(grep -c 'release v1\.7\.2 is available' "$NATIVE/out")
    offer_run "$NATIVE/upstream" --upgrade
    if [ "$named" -eq 1 ] && [ "$rc" -eq 0 ] && [ "$at" = "$release" ]; then
        ok "a whisper build whose recorded pin cannot be compared names the newer release and upgrades to it"
    else
        bad "a whisper build whose recorded pin cannot be compared does not name the newer release, or upgrade to it" \
            "named $named times, with --upgrade: $(offer_seen)"
    fi
    git -C "$sources" checkout -q "$release"
    at=$release
    record_pin "$pinned" > /dev/null 2>&1

    # From here on the submodule's remote is gone. The version check still answers for a newer release,
    # and the submodule first holds its tag, so its commit is known and the fetch is what fails.
    checked_out=$at
    tag_upstream v1.7.3
    git -C "$sources" fetch -q origin tag v1.7.3
    git -C "$sources" remote set-url origin "$NATIVE/gone"
    offer_run "$NATIVE/upstream" --upgrade
    if [ "$rc" -ne 0 ] && [ "$at" = "$checked_out" ] && grep -q 'Could not fetch v1\.7\.3' "$NATIVE/out"; then
        ok "an upgrade whose tag cannot be fetched stops the whisper build and says so"
    else
        bad "an upgrade whose tag cannot be fetched goes on, or stops with no line that says why" \
            "$(offer_seen)"
    fi
    # Without that tag the commit of the release cannot be looked up, and with no network there is no
    # release to look up. A plain build then goes on, and one asked for an upgrade runs no step.
    git -C "$sources" tag -d v1.7.3 > /dev/null 2>&1
    for repo in upstream gone; do
        what="with no answer from the submodule's remote"
        [ "$repo" = upstream ] || what="with no network"
        offer_run "$NATIVE/$repo"
        if [ "$rc" -eq 0 ] && [ "$at" = "$checked_out" ] && ! grep -q 'available' "$NATIVE/out" \
                && grep -q 'successful and deployed' "$NATIVE/out"; then
            ok "a whisper build $what goes on, and offers nothing"
        else
            bad "a whisper build $what ends, or offers a release" "$(offer_seen)"
        fi
        rm -f "$NATIVE/cmake.log"
        offer_run "$NATIVE/$repo" --upgrade
        if [ "$rc" -eq 1 ] && [ "$at" = "$checked_out" ] && [ ! -e "$NATIVE/cmake.log" ] \
                && grep -q 'No upgrade: could not read' "$NATIVE/out"; then
            ok "a whisper build $what stops before it builds when an upgrade is asked for"
        else
            bad "a whisper build $what builds, or gives no reason, when an upgrade is asked for" \
                "$(offer_seen)"
        fi
    done
fi

log_blue "── a pin at or past the latest release is no update ────────"
# The version checks of the submodules, run from a repository of their own that pins the five and holds
# none of their sources. Their upstream is a repository on this machine:
#
#     OLD (a release) ── BETWEEN ── RELEASE (the latest release) ── PAST
#      └── ASIDE
#
# There are two such upstreams with the same commits: the release tags of $VERSIONS/annotated are
# annotated, those of $VERSIONS/lightweight are not. PAST has the tags of a pre-release, which are none of a
# release. MISSING is a commit that neither has. The PP-OCR check goes by commits: RELEASE is the one that
# the API of GitHub, a stub curl, names as the newest past its floor.
#
# `version_fixture` makes all of it, and `pin_at COMMIT` pins the submodules to that commit, or with an
# empty COMMIT to none. `version_run UPSTREAM COMMAND...` runs the command with that upstream, and
# `version_check NAME UPSTREAM [VARIABLE=VALUE...]` one check in report mode, with those variables: its
# answer goes to out, its status to rc, its stderr to $VERSIONS/err and git's own trace to $VERSIONS/trace.
# `upstream_commit PARENT` prints a new commit on top of PARENT.
VERSION_CHECKS=(openwakeword opencv ppocr-sdk whisper llama)
MISSING=4040404040404040404040404040404040404040
OLD=""; BETWEEN=""; RELEASE=""; PAST=""; ASIDE=""
scratch VERSIONS
upstream_commit() {
    git -C "$VERSIONS/annotated" commit-tree -p "$1" -m "on $1" "HEAD^{tree}"
}
version_fixture() {
    local tag up=$VERSIONS/annotated
    fixture_repo "$up" source.c || return 1
    # What GitHub's server grants and git's own leaves off by default.
    git -C "$up" config uploadpack.allowFilter true || return 1
    git -C "$up" config uploadpack.allowAnySHA1InWant true || return 1
    OLD=$(git -C "$up" rev-parse HEAD) || return 1
    BETWEEN=$(upstream_commit "$OLD") || return 1
    RELEASE=$(upstream_commit "$BETWEEN") || return 1
    PAST=$(upstream_commit "$RELEASE") || return 1
    ASIDE=$(git -C "$up" commit-tree -p "$OLD" -m aside "HEAD^{tree}") || return 1
    git -C "$up" branch past "$PAST" || return 1
    git -C "$up" branch aside "$ASIDE" || return 1
    cp -R "$up" "$VERSIONS/lightweight" || return 1
    for tag in "5.0.0 $OLD" "5.1.0 $RELEASE" "v1.7.1 $OLD" "v1.7.2 $RELEASE" "b999 $OLD" "b1000 $RELEASE" \
            "5.1.1-rc1 $PAST" "v1.7.3-rc1 $PAST" "b1001-rc1 $PAST"; do
        git -C "$up" tag --no-sign -a -m release "${tag% *}" "${tag#* }" || return 1
        git -C "$VERSIONS/lightweight" tag --no-sign "${tag% *}" "${tag#* }" || return 1
    done

    mkdir "$VERSIONS/tmp" "$VERSIONS/bin" "$VERSIONS/api" || return 1
    cat > "$VERSIONS/api/curl" << EOF || return 1
#!/bin/bash
[ ! -e "\$STUB_UPSTREAM" ] || echo '"sha": "$RELEASE"'
EOF
    chmod +x "$VERSIONS/api/curl" || return 1
    fixture_repo "$VERSIONS/repo" file || return 1
    # git goes on with its maintenance behind a commit, and has a lock file there until it is done.
    git -C "$VERSIONS/repo" config maintenance.auto false || return 1
    mkdir -p "$VERSIONS/repo/scripts/lib" || return 1
    cp "$VOX_ROOT"/scripts/check_{openwakeword,opencv,ppocr_sdk,whisper,llama}_version.sh \
        "$VOX_ROOT/scripts/check_upstream.sh" "$VERSIONS/repo/scripts/" || return 1
    cp "$VOX_ROOT"/scripts/lib/*.sh "$VERSIONS/repo/scripts/lib/"
}
pin_at() {
    local path
    for path in vendor/opencv vendor/openwakeword-android-kt vendor/paddleocr-upstream \
            vox-commander/src/main/cpp/whisper.cpp vox-commander/src/main/cpp/llama.cpp; do
        if [ -n "$1" ]; then
            git -C "$VERSIONS/repo" update-index --add --cacheinfo "160000,$1,$path" || return 1
        else
            git -C "$VERSIONS/repo" update-index --force-remove -- "$path" || return 1
        fi
    done
    git -C "$VERSIONS/repo" commit -q --allow-empty -m pin
}
version_run() {
    local upstream="$VERSIONS/$1"
    shift
    TMPDIR="$VERSIONS/tmp" PATH="$VERSIONS/api:$PATH" STUB_UPSTREAM=$upstream GH_TOKEN=none \
        with_upstream "$upstream" "$@"
}
version_check() {
    local script="$VERSIONS/repo/scripts/check_${1//-/_}_version.sh" upstream=$2
    shift 2
    rm -f "$VERSIONS/trace"
    out=$(GIT_TRACE="$VERSIONS/trace" version_run "$upstream" \
        env "$@" bash "$script" --report < /dev/null 2> "$VERSIONS/err"); rc=$?
}
# `version_report NAME PIN HAS_UPDATE` prints the whole report NAME owes for that pin: its keys, their
# order and their values.
version_report() {
    local old=v1.7.1 latest=v1.7.2 tag=""
    case "$1" in
        opencv) old=5.0.0; latest=5.1.0 ;;
        llama)  old=b999;  latest=b1000 ;;
    esac
    case "$2" in
        "$OLD")     tag=$old ;;
        "$RELEASE") tag=$latest ;;
    esac
    case "$1" in
        openwakeword) printf '%s\n' "current_tag=$tag" "current_sha=$2" "latest_tag=$latest" ;;
        opencv)       printf '%s\n' "current_sha=$2" "latest_tag=$latest" "latest_sha=$RELEASE" ;;
        ppocr-sdk)    printf '%s\n' "current_sha=$2" "latest_sha=$RELEASE" ;;
        *)            printf '%s\n' "current_sha=$2" "current_tag=$tag" "latest_tag=$latest" ;;
    esac
    echo "has_update=$3"
}
# `history_fetches` counts the fetches of the last check that ask for commits alone.
history_fetches() {
    grep -cE 'built-in: git (.* )?fetch .*--filter=tree:0 .*--no-tags ' "$VERSIONS/trace"
}

if ! version_fixture > /dev/null 2>&1; then
    bad "the upstream with two releases, or the repository that pins it, could not be made"
else
    # Each line is a pin, the update it has, the fetches it takes and what it is. A pin that is itself a
    # release needs no history: the tag list places it. The PP-OCR check has no such list.
    fetch_faults=""
    while read -r pin update fetches what; do
        pin_at "${!pin}" > /dev/null 2>&1
        verdict="is no update"
        [ "$update" = false ] || verdict="is an update"
        for name in "${VERSION_CHECKS[@]}"; do
            wrong="" due=$fetches
            [ "$name $pin" != "ppocr-sdk OLD" ] || due=1
            for kind in annotated lightweight; do
                version_check "$name" "$kind"
                if [ "$rc" -ne 0 ] || [ "$out" != "$(version_report "$name" "${!pin}" "$update")" ]; then
                    wrong="$wrong$kind tags: exit $rc, $(printf '%s' "$out" | tr '\n' ' ')"$'\n'
                fi
                [ "$(history_fetches)" = "$due" ] \
                    || fetch_faults="$fetch_faults$name fetched $(history_fetches) times for $what"$'\n'
            done
            none_of "$name: a pin at $what $verdict, with annotated tags and with lightweight ones" \
                "$name: a pin at $what does not get the report it is owed" "$wrong"
        done
    done << 'EOF'
OLD true 0 an older release
BETWEEN true 1 a commit before the latest release that is no tag
RELEASE false 0 the latest release
PAST false 1 a commit past the latest release
ASIDE true 1 a commit on a line without the latest release
EOF
    none_of "an upstream check fetches commits alone, once, for a pin that is no release tag and for no other" \
        "an upstream check fetches the wrong history, or fetches it for the wrong pins" "$fetch_faults"

    # The history goes into a directory of its own under TMPDIR, which is gone when the check ends. The
    # repository the check runs in has the files it had.
    pin_at "$PAST" > /dev/null 2>&1
    files=$(find "$VERSIONS/repo" | LC_ALL=C sort | cksum)
    version_check opencv annotated
    if [ "$(history_fetches)" = 1 ] && [ -z "$(ls -A "$VERSIONS/tmp")" ] \
            && [ "$(find "$VERSIONS/repo" | LC_ALL=C sort | cksum)" = "$files" ]; then
        ok "a comparison with upstream leaves no scratch repository, and no file in this one"
    else
        bad "a comparison with upstream leaves files behind, or was not made" \
            "history fetches: $(history_fetches), left in TMPDIR: $(ls -A "$VERSIONS/tmp")"
    fi

    # So too for a caller whose environment names a repository of its own, as a git hook's does: the
    # check reads the pin there, and the history stays out of it. A variable at a time, then all four.
    own="$VERSIONS/repo/.git"
    leaks=""
    for vars in "GIT_DIR=$own" "GIT_WORK_TREE=$VERSIONS/repo" "GIT_OBJECT_DIRECTORY=$own/objects" \
            "GIT_COMMON_DIR=$own" all; do
        files=$(find "$VERSIONS/repo" | LC_ALL=C sort | cksum)
        if [ "$vars" = all ]; then
            version_check opencv annotated "GIT_DIR=$own" "GIT_WORK_TREE=$VERSIONS/repo" \
                "GIT_OBJECT_DIRECTORY=$own/objects" "GIT_COMMON_DIR=$own"
        else
            version_check opencv annotated "$vars"
        fi
        what=""
        [ "$out" = "$(version_report opencv "$PAST" false)" ] || what="reported ${out##*$'\n'}"
        [ "$(find "$VERSIONS/repo" | LC_ALL=C sort | cksum)" = "$files" ] || what="$what, wrote to it"
        [ -z "$what" ] || leaks="$leaks${vars%%=*}: $what"$'\n'
    done
    none_of "a git environment that names the caller's repository changes no answer, and nothing is written there" \
        "a git environment that names the caller's repository changes the answer, or the history is written there" \
        "$leaks"

    # The same when a signal ends it, sent to the whole process group while git fetches, as a terminal
    # sends an interrupt. The check runs in a session of its own, so the signal ends nothing else. The
    # stub git, with STUB_SIGNAL set, notes the scratch directory that is there at a fetch and sends that
    # signal; with STUB_NO_ANSWER set, it fails a merge-base as git does for a commit it does not have. It
    # hands every other command to the real git. The part of the check that holds the directory can
    # outlast the check itself by the time it takes to remove it.
    cat > "$VERSIONS/bin/git" << EOF
#!/bin/bash
for a in "\$@"; do
    case "\$a" in
        fetch)
            [ -n "\${STUB_SIGNAL:-}" ] || break
            ls -A "$VERSIONS/tmp" > "$VERSIONS/during"
            kill -s "\$STUB_SIGNAL" 0
            sleep 5 ;;
        merge-base) [ -z "\${STUB_NO_ANSWER:-}" ] || exit 128 ;;
    esac
done
exec "$REAL_GIT" "\$@"
EOF
    chmod +x "$VERSIONS/bin/git"
    for signal in INT TERM HUP; do
        what="a SIG$signal while upstream's history is fetched ends the check and leaves no scratch repository"
        if ! bash -c 'trap "exit 0" "$0"; kill -s "$0" $$; exit 1' "$signal"; then
            skip "$what" "SIG$signal is ignored in this run"
            continue
        fi
        rm -f "$VERSIONS/during"
        out=$(TMPDIR="$VERSIONS/tmp" STUB_SIGNAL=$signal PATH="$VERSIONS/bin:$PATH" \
            with_upstream "$VERSIONS/annotated" \
            python3 -c 'import os, sys; os.setsid(); os.execvp("bash", ["bash"] + sys.argv[1:])' \
            "$VERSIONS/repo/scripts/check_opencv_version.sh" --report 2> /dev/null); rc=$?
        tries=0
        while [ -n "$(ls -A "$VERSIONS/tmp")" ] && [ "$tries" -lt 50 ]; do
            sleep 0.1
            tries=$((tries + 1))
        done
        if [ "$rc" -eq $((128 + $(kill -l "$signal"))) ] && [ -s "$VERSIONS/during" ] \
                && [ -z "$(ls -A "$VERSIONS/tmp")" ] && ! grep -q '^has_update=' <<< "$out"; then
            ok "$what"
        else
            bad "a SIG$signal while upstream's history is fetched does not end the check, or leaves its scratch repository" \
                "exit $rc, there during the fetch: $(cat "$VERSIONS/during" 2> /dev/null), left: $(ls -A "$VERSIONS/tmp"), reported: $(printf '%s' "$out" | tr '\n' ' ')"
            rm -rf "$VERSIONS"/tmp/*
        fi
    done

    # A pin that upstream does not have cannot be placed, and neither can one that git fails to compare,
    # which the stub git stands in for, or one that HEAD does not record, for which nothing is fetched. The
    # report then has its usual keys, the latest release among them, and has_update=unknown. An upstream
    # that is not reached has no latest release to report, and is no update.
    left=""
    for name in "${VERSION_CHECKS[@]}"; do
        wrong=""
        for unknown in missing uncompared unrecorded unreached; do
            pin=$PAST; upstream=annotated; no_answer=""; fetches=1
            case "$unknown" in
                missing)    pin=$MISSING ;;
                uncompared) no_answer=yes ;;
                unrecorded) pin=""; fetches=0 ;;
                unreached)  upstream=gone; fetches=0 ;;
            esac
            pin_at "$pin" > /dev/null 2>&1
            want=$(version_report "$name" "$pin" unknown)
            says="Could not compare the pin"
            if [ "$unknown" = unreached ]; then
                want="current_sha=$pin"$'\n'"has_update=false"
                case "$name" in
                    openwakeword) want="current_tag="$'\n'"current_sha=$pin"$'\n'"latest_tag="$'\n'"has_update=false" ;;
                    ppocr-sdk) want="current_sha=$pin"$'\n'"latest_sha="$'\n'"has_update=false" ;;
                esac
                says="Could not reach upstream"
            fi
            PATH="$VERSIONS/bin:$PATH" STUB_NO_ANSWER=$no_answer version_check "$name" "$upstream"
            [ "$rc" -eq 0 ] && [ "$out" = "$want" ] && grep -q "$says" "$VERSIONS/err" \
                && [ "$(history_fetches)" = "$fetches" ] \
                || wrong="$wrong$unknown: exit $rc, $(printf '%s' "$out" | tr '\n' ' ')"$'\n'
            [ -z "$(ls -A "$VERSIONS/tmp")" ] || left="$left$name, $unknown"$'\n'
            rm -rf "$VERSIONS"/tmp/*
        done
        none_of "$name: a pin that cannot be compared is unknown beside the latest release, an upstream not reached has none" \
            "$name: a pin that cannot be compared, or an upstream that is not reached, is not reported as such" "$wrong"
    done
    none_of "a comparison that gets no answer leaves no scratch repository" \
        "a comparison that gets no answer leaves its scratch repository" "$left"
    pin_at "$MISSING" > /dev/null 2>&1
    out=$(version_run annotated bash "$VERSIONS/repo/scripts/check_upstream.sh" "${VERSION_CHECKS[@]}" 2>&1)
    if grep -q "Could not determine: ${VERSION_CHECKS[*]}" <<< "$out" \
            && ! grep -qE 'UPDATE|up to date' <<< "$out"; then
        ok "vox check: pins that cannot be compared are listed as could not determine"
    else
        bad "vox check: a pin that cannot be compared reads as an update or as up to date" \
            "$(grep -E -m1 'UPDATE|up to date' <<< "$out")"
    fi

    # The table has the commit of a pin that is no release, beside an update and beside none.
    wrong=""
    for pin in BETWEEN PAST; do
        pin_at "${!pin}" > /dev/null 2>&1
        out=$(version_run annotated bash "$VERSIONS/repo/scripts/check_upstream.sh" "${VERSION_CHECKS[@]}" 2>&1)
        [ "$(grep -cE "(UPDATE|up to date).* ${!pin}( → |$)" <<< "$out")" -eq "${#VERSION_CHECKS[@]}" ] \
            || wrong="$wrong$(grep -vF "${!pin}" <<< "$out" | grep -E 'UPDATE|up to date')"$'\n'
    done
    none_of "vox check: a pin that is no release is shown by its commit" \
        "vox check: a pin that is no release is not shown by its commit" "$wrong"

    # What a person reads, without --report, goes with that answer. The steps for a fork are routes of vox,
    # and begin with the init of its submodule, which is not checked out here.
    for name in "${VERSION_CHECKS[@]}"; do
        wrong="" steps="" newer="" init="1. git submodule update --init --depth 1 vendor"
        case "$name" in
            openwakeword)
                init="$init/openwakeword-android-kt && cd"
                steps="$init revendor wakeword apply wakeword regen wakeword " ;;
            ppocr-sdk)
                init="$init/paddleocr-upstream && git -C vendor/paddleocr-upstream sparse-checkout set"
                newer="is newer "
                steps="$init revendor ppocr-sdk apply ppocr-sdk regen ppocr-sdk " ;;
        esac
        for pin in OLD RELEASE PAST MISSING; do
            pin_at "${!pin}" > /dev/null 2>&1
            out=$(version_run annotated bash "$VERSIONS/repo/scripts/check_${name//-/_}_version.sh" 2>&1)
            says=$(grep -oE "UPDATE AVAILABLE|To update:|$init|[0-9]\. \./scripts/vox patches [a-z]+ [a-z-]+|is up to date|is newer|is not known|Could not compare" \
                <<< "$out" | sed 's/^.*vox patches //' | tr '\n' ' ')
            case "$pin: $says" in
                "OLD: UPDATE AVAILABLE To update: $steps" | "RELEASE: is up to date " | "PAST: is up to date $newer" \
                    | "MISSING: Could not compare ") ;;
                *) wrong="$wrong$pin: $says"$'\n' ;;
            esac
        done
        none_of "$name: a person is told of an update, of none, or that the pin could not be compared" \
            "$name: a person is told something else than what the report says" "$wrong"
    done
fi

# Every version check finds the two files it sources beside itself in the same way, which holds however
# the script is started. `source_faults FILE...` prints what one of the files does otherwise.
source_faults() {
    local file lib
    for file in "$@"; do
        for lib in common upstream_report; do
            # shellcheck disable=SC2016 # the line as the script has it, not expanded here
            [ "$(grep -E "^[[:space:]]*(source|\.) .*/$lib\.sh" "$file")" \
                    = 'source "$(dirname "${BASH_SOURCE[0]}")/lib/'"$lib.sh\"" ] \
                || echo "$(basename "$file") does not source $lib.sh once by BASH_SOURCE"
        done
    done
}
none_of "every version check sources common.sh and upstream_report.sh by the same form" \
    "a version check sources a shared file by a form of its own" \
    "$(source_faults scripts/check_*_version.sh)"
# shellcheck disable=SC2016 # sed gets the two $ as they are
finds source_faults scripts/check_opencv_version.sh "a shared file sourced by the name the script was started with" \
    "does not source upstream_report.sh once by BASH_SOURCE" \
    -e '/upstream_report\.sh"/s/\$\{BASH_SOURCE\[0\]\}/$0/'

log_blue "── vox check runs the checks it is asked for ───────────────"
# The parent of the version checks, run from a directory where each of them is a stand-in: it adds its
# name to the file ran and reports itself as up to date, or, when STUB_FAILS holds NAME=STATUS for it,
# prints nothing and exits with that status. `asked_for ARGUMENT...` runs the parent through a copy of
# the dispatcher, with its output in out and its status in rc; `reports NAME...` prints the reports of
# those checks, one after the other.
scratch ASKED
mkdir -p "$ASKED/scripts/lib"
cp scripts/vox scripts/check_upstream.sh "$ASKED/scripts/"
cp scripts/lib/*.sh "$ASKED/scripts/lib/"
for script in scripts/check_*_version.sh; do
    cat > "$ASKED/$script" << 'EOF'
#!/bin/bash
name=$(basename "$0" _version.sh)
name=${name#check_}
echo "$name" >> "$(dirname "$0")/../ran"
for fails in ${STUB_FAILS:-}; do
    [ "$name" != "${fails%=*}" ] || exit "${fails#*=}"
done
printf 'current=%s\nlatest=%s\nhas_update=false\n' "$name" "$name"
EOF
done
asked_for() {
    rm -f "$ASKED/ran"
    out=$(bash "$ASKED/scripts/vox" check "$@" 2>&1); rc=$?
}
reports() {
    local name
    for name in "$@"; do
        printf 'current=%s\nlatest=%s\nhas_update=false\n' "$name" "$name"
    done
}
asked_seen() { printf 'exit %s, printed: %s' "$rc" "$(printf '%s' "$out" | tr '\n' ' ')"; }

asked_for llama vosk opencv --report
if [ "$rc" -eq 0 ] && [ "$out" = "$(reports llama vosk opencv)" ]; then
    ok "vox check --report: several names are reported in the order they are given"
else
    bad "vox check --report: several names are not reported in the order they are given" "$(asked_seen)"
fi
asked_for vosk opencv vosk --report
if [ "$rc" -eq 0 ] && [ "$out" = "$(reports vosk opencv vosk)" ]; then
    ok "vox check --report: a name given twice is reported twice, each in its place"
else
    bad "vox check --report: a name given twice is not reported in both places" "$(asked_seen)"
fi
for mode in "" " --report"; do
    # shellcheck disable=SC2086 # no argument at all for the empty mode
    asked_for vosk nonsense opencv $mode
    if [ "$rc" -eq 1 ] && grep -q 'Unknown check: nonsense' <<< "$out" && [ ! -e "$ASKED/ran" ]; then
        ok "vox check$mode: an unknown name among several stops it before any check runs"
    else
        bad "vox check$mode: an unknown name among several does not stop it before a check runs" \
            "$(asked_seen), ran: $(tr '\n' ' ' < "$ASKED/ran" 2> /dev/null)"
    fi
done
# Two of three checks fail, each with a status of its own. The one between them is reported all the same.
STUB_FAILS="opencv=3 llama=4" asked_for opencv vosk llama --report
several=$(asked_seen)
last=no
[ "$rc" -ne 4 ] || [ "$out" != "$(reports vosk)" ] || last=yes
STUB_FAILS="opencv=3" asked_for opencv --report
if [ "$last" = yes ] && [ "$rc" -eq 3 ] && [ -z "$out" ]; then
    ok "vox check --report: the exit status is that of the last check that failed, and the others are reported"
else
    bad "vox check --report: the exit status is not that of the last check that failed, or a failure ends the run" \
        "two of three fail: $several; one alone: $(asked_seen)"
fi

# `failed_faults FILE` runs FILE as the parent with one check of two failing, and prints the list of
# failed checks when it is not that one, named once.
failed_faults() {
    local listed='Could not determine: ([a-z -]*)'
    cp "$1" "$ASKED/scripts/check_upstream.sh"
    STUB_FAILS="vosk=3" asked_for vosk opencv
    [[ "$out" =~ $listed ]]
    [ "${BASH_REMATCH[1]:-}" = vosk ] || echo "could not determine: ${BASH_REMATCH[1]:-no check}"
}
none_of "vox check: a check that fails with no report is named once" \
    "vox check: a check that fails with no report is not named once" "$(failed_faults scripts/check_upstream.sh)"
# shellcheck disable=SC2016 # sed gets the $ as it is
finds failed_faults scripts/check_upstream.sh "a second place that lists a failed check" \
    "could not determine: vosk vosk" -e 's/\|\| OUT=""$/|| FAILED+=("$NAME")/'

log_blue "── a runtime publish needs its pin inputs committed ────────"
# The release tag comes from the index and the libraries from the working tree, so a publish goes
# on only when every pin input is as committed: otherwise it names the changed path and stops before
# it creates a release or uploads to one. Each publish script runs here from a repository of its
# own, through that copy's dispatcher, with the stub gh first on PATH and no gh login behind it.
#
# `fixture_submodules DIR` makes each engine's gitlink directory in the fixture DIR a repository of
# its own with one commit, and commits that commit as the gitlink: an initialised submodule at its
# pin, whose checked-out commit, tracked file and untracked files a case can then change.
fixture_submodules() {
    local dir=$1 engine link head
    for engine in llama whisper; do
        link="vox-commander/src/main/cpp/$engine.cpp"
        fixture_repo "$dir/$link" source.c || return 1
        head=$(cd "$dir/$link" && git rev-parse HEAD) || return 1
        (cd "$dir" && git update-index --cacheinfo "160000,$head,$link") || return 1
    done
    (cd "$dir" && git commit -qm submodules) > /dev/null 2>&1
}

scratch PUB
if ! pin_fixture "$PUB/repo" || ! fixture_submodules "$PUB/repo"; then
    bad "the pin inputs could not be copied into a repository of their own"
else
    mkdir -p "$PUB/nologin" "$PUB/repo/vox-commander/src/main/jniLibs/arm64-v8a"
    grep -h -m1 '^LIBS=' scripts/publish_llama_libs.sh scripts/publish_whisper_libs.sh \
        | grep -oE '"[^"]+\.so"' | tr -d '"' | while read -r lib; do
            echo bytes > "$PUB/repo/vox-commander/src/main/jniLibs/arm64-v8a/$lib"
        done

    # `publish ENGINE` leaves the script's output in $PUB/out, the stub gh's calls in $PUB/gh.log
    # and the exit status in rc. `went_on` says that publish ended well and uploaded; `refused PATH`
    # that it failed, created and uploaded nothing, and named PATH. `seen` is the detail line of a
    # case that fails.
    publish() {
        local route=publish-llama-libs
        [ "$1" = llama ] || route=publish-libs
        : > "$PUB/gh.log"
        env -u GH_TOKEN -u GITHUB_TOKEN GH_CONFIG_DIR="$PUB/nologin" STUB_GH_LOG="$PUB/gh.log" \
            PATH="$GH_STUB:$PATH" bash "$PUB/repo/scripts/vox" release "$route" > "$PUB/out" 2>&1
        rc=$?
    }
    wrote() { grep -qE '^release (create|upload) ' "$PUB/gh.log"; }
    went_on() { [ "$rc" -eq 0 ] && wrote; }
    refused() { [ "$rc" -ne 0 ] && ! wrote && LC_ALL=C grep -qF -- "$1" "$PUB/out"; }
    seen() {
        printf 'exit %s, gh calls: %s output ends: %s' "$rc" \
            "$(cut -d' ' -f1,2 "$PUB/gh.log" | tr '\n' ';')" "$(tail -3 "$PUB/out" | tr '\n' ' ')"
    }

    victim=$(cd "$PUB/repo" && git ls-files -- "$SHIM" | grep -v '/\.gitignore$' | head -1)
    blob=$(cd "$PUB/repo" && git rev-parse "HEAD:$victim")
    odd="$SHIM/"$'\377'"odd.c"
    for engine in llama whisper; do
        link="vox-commander/src/main/cpp/$engine.cpp"
        pinned=$(cd "$PUB/repo" && git rev-parse "HEAD:$link")

        publish "$engine"
        if went_on; then
            ok "$engine publish: with every pin input committed it uploads"
        else
            bad "$engine publish: stops with every pin input committed (its refusals prove nothing)" "$(seen)"
        fi

        # The release that publish created says what it holds: its title and notes are on one line of
        # the stub gh's log. Neither gives the build pin as a commit.
        created=$(grep '^release create ' "$PUB/gh.log")
        pin=$(bash "$PUB/repo/scripts/${engine}_build_pin.sh")
        says=no
        case "$engine: $created" in
            *"CPU backend"* | *".cpp ${pin:0:12}"* | *[Cc]"ommit"*"${pin:0:12}"*) ;;
            "llama: "*"a hybrid CPU and OpenCL build"*"build pin $pin"*) says=yes ;;
            "whisper: "*"build pin ${pin:0:12} --notes "*"Build pin $pin"*) says=yes ;;
        esac
        if [ "$says" = yes ]; then
            ok "$engine publish: the new release's title and notes say what it holds"
        else
            bad "$engine publish: the new release's title and notes do not say what it holds" "$created"
        fi
        last=$(tail -1 "$PUB/out")
        if [[ $last == *"https://github.com/$GH_STUB_REPO/releases/download/$engine-libs-${pin:0:12}/"* ]]; then
            ok "$engine publish: the last line names the repository gh resolved"
        else
            bad "$engine publish: the last line does not name the repository gh resolved" "$last"
        fi

        STUB_GH_NO_REPO=1 publish "$engine"
        if [ "$rc" -ne 0 ] && grep -q '^repo view ' "$PUB/gh.log" && ! wrote; then
            ok "$engine publish: a repository gh cannot resolve stops it before it creates a release"
        else
            bad "$engine publish: goes on with a repository gh cannot resolve" "$(seen)"
        fi

        cp "$PUB/repo/$victim" "$PUB/kept"
        echo '/* planted */' >> "$PUB/repo/$victim"
        publish "$engine"
        cp "$PUB/kept" "$PUB/repo/$victim"
        if refused "$victim"; then
            ok "$engine publish: an unstaged edit to a pin input stops it before any upload, by name"
        else
            bad "$engine publish: goes on with an unstaged edit to a pin input, or does not name it" "$(seen)"
        fi

        (cd "$PUB/repo" && git update-index --cacheinfo "160000,4040404040404040404040404040404040404040,$link")
        publish "$engine"
        (cd "$PUB/repo" && git update-index --cacheinfo "160000,$pinned,$link")
        if refused "$link"; then
            ok "$engine publish: a staged move of its submodule stops it before any upload, by name"
        else
            bad "$engine publish: goes on with a staged move of its submodule, or does not name it" "$(seen)"
        fi

        (cd "$PUB/repo/$link" && git commit -q --allow-empty -m two) > /dev/null 2>&1
        publish "$engine"
        (cd "$PUB/repo/$link" && git reset -q --soft "$pinned") > /dev/null 2>&1
        if refused "$link"; then
            ok "$engine publish: its submodule checked out at another commit stops it, by name"
        else
            bad "$engine publish: goes on with its submodule at another commit, or does not name it" "$(seen)"
        fi

        echo edited >> "$PUB/repo/$link/source.c"
        publish "$engine"
        echo source > "$PUB/repo/$link/source.c"
        if refused "$link"; then
            ok "$engine publish: an edited tracked file of its submodule stops it, by name"
        else
            bad "$engine publish: goes on with an edited tracked file of its submodule, or does not name it" "$(seen)"
        fi

        mkdir -p "$PUB/repo/$link/build-android" && echo object > "$PUB/repo/$link/build-android/built.o"
        publish "$engine"
        rm -rf "$PUB/repo/$link/build-android"
        if went_on; then
            ok "$engine publish: an untracked build tree inside its submodule does not stop it"
        else
            bad "$engine publish: stops for an untracked build tree inside its submodule" "$(seen)"
        fi

        echo planted > "$PUB/repo/$SHIM/planted.c"
        publish "$engine"
        if refused "$SHIM/planted.c"; then
            ok "$engine publish: an untracked file in an input directory stops it, by name"
        else
            bad "$engine publish: goes on with an untracked file in an input directory, or does not name it" "$(seen)"
        fi
        (cd "$PUB/repo" && git config status.showUntrackedFiles no)
        publish "$engine"
        (cd "$PUB/repo" && git config --unset status.showUntrackedFiles)
        rm -f "$PUB/repo/$SHIM/planted.c"
        if refused "$SHIM/planted.c"; then
            ok "$engine publish: and with status.showUntrackedFiles=no in the repository"
        else
            bad "$engine publish: status.showUntrackedFiles=no hides an untracked file in an input directory" "$(seen)"
        fi

        cp "$PUB/repo/$IGNORE" "$PUB/kept"
        cp "$PUB/repo/$SHIM_IGNORE" "$PUB/kept2"
        echo planted/ >> "$PUB/repo/$IGNORE"
        echo planted/ >> "$PUB/repo/$SHIM_IGNORE"
        publish "$engine"
        cp "$PUB/kept" "$PUB/repo/$IGNORE"
        cp "$PUB/kept2" "$PUB/repo/$SHIM_IGNORE"
        if went_on; then
            ok "$engine publish: an edit to llama-build/.gitignore and to one under the shim does not stop it"
        else
            bad "$engine publish: stops for an edit to a .gitignore file, which is no pin input" "$(seen)"
        fi

        (cd "$PUB/repo" && git update-index --add --cacheinfo "100644,$blob,$odd")
        LC_ALL=en_US.UTF-8 publish "$engine"
        (cd "$PUB/repo" && git update-index --force-remove -- "$odd") > /dev/null 2>&1
        if refused "$odd"; then
            ok "$engine publish: a staged path with a byte that is not UTF-8 stops it, by name, in a UTF-8 locale"
        else
            bad "$engine publish: does not name a staged path with a byte that is not UTF-8 in a UTF-8 locale" "$(seen)"
        fi
    done
fi

log_blue "── a DLC publish uploads what the release's APK lists ──────"
# `vox release publish-dlc-libs APP` uploads the libraries that a `minimal` build of APP staged to the release
# of its version, those that the release lacks. Ahead of the upload the files have to be the ones on the
# list of that build, and the APK on the release has to have the same list. Otherwise it stops, names the
# libraries that differ, and says how to build them again.
#
# The script runs in a root of its own, through a copy of the dispatcher and with the stub gh. The gradlew
# there stages two libraries for the app of its task and lists them, as collectDlcLibs does, and with
# STUB_GRADLE_FAIL set it fails after that. Each app has a library in src/main/jniLibs as well, which no
# build staged.
#
# `dlc_apk [LIST]` makes the APK on the release, with LIST as its list or with none. `dlc_publish APP...`
# runs the route, and leaves its output in out, its status in rc, the uploads in uploads and the calls of
# gradlew in built.
scratch DLC
mkdir -p "$DLC/repo/scripts/lib"
cp scripts/vox scripts/publish_essential_libs.sh "$DLC/repo/scripts/"
cp scripts/lib/*.sh "$DLC/repo/scripts/lib/"
for app in commander vision; do
    mkdir -p "$DLC/repo/vox-$app/src/main/jniLibs/arm64-v8a"
    cp "vox-$app/build.gradle.kts" "$DLC/repo/vox-$app/"
    echo unstaged > "$DLC/repo/vox-$app/src/main/jniLibs/arm64-v8a/libone.so"
done
cat > "$DLC/repo/gradlew" <<'EOF'
#!/bin/bash
cd "$(dirname "$0")" || exit 1
source scripts/lib/common.sh
echo "$*" >> ../built
build=${1#:}
build=${build%%:*}/build
rm -rf "$build"
mkdir -p "$build/dlc-libs" "$build/generated/dlcDigests"
for lib in libone.so libtwo.so; do
    echo "$1 $lib" > "$build/dlc-libs/$lib"
    echo "$(vox_sha256 "$build/dlc-libs/$lib")  $lib" >> "$build/generated/dlcDigests/dlc-libs.sha256"
done
[ -z "${STUB_GRADLE_FAIL:-}" ] || exit 1
EOF
chmod +x "$DLC/repo/gradlew"
dlc_apk() {
    python3 -c '
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as apk:
    apk.writestr("AndroidManifest.xml", "")
    for path in sys.argv[2:]:
        apk.write(path, "assets/dlc-libs.sha256")' "$DLC/release.apk" "$@"
}
dlc_publish() {
    rm -f "$DLC/built"
    : > "$DLC/gh.log"
    out=$(STUB_GH_LOG="$DLC/gh.log" STUB_GH_APK="${STUB_GH_APK-$DLC/release.apk}" PATH="$GH_STUB:$PATH" \
        bash "$DLC/repo/scripts/vox" release publish-dlc-libs "$@" 2>&1); rc=$?
    uploads=$(grep '^release upload ' "$DLC/gh.log")
    built=$(cat "$DLC/built" 2> /dev/null)
}
dlc_seen() {
    local said
    said=$(tr '\n' ' ' <<< "$out")
    printf 'exit %s, uploads: %s, builds: %s, printed: %s; ' "$rc" "${uploads:-none}" "${built:-none}" "${said:0:200}"
}

faults=""
for app in commander vision; do
    staged=vox-$app/build
    "$DLC/repo/gradlew" ":vox-$app:assembleRelease" -PvoxDlc=minimal
    dlc_apk "$DLC/repo/$staged/generated/dlcDigests/dlc-libs.sha256"
    dlc_publish "$app"
    tag=$app-v$(sed -n 's/.*versionName = "\(.*\)"$/\1/p' "vox-$app/build.gradle.kts")
    download=$(grep '^release download ' "$DLC/gh.log")
    [ "$rc" -eq 0 ] && [ -z "$built" ] && [[ "$download" == "release download $tag --pattern *.apk --output "* ]] \
        && [ "$uploads" = "release upload $tag $staged/dlc-libs/libone.so $staged/dlc-libs/libtwo.so --clobber" ] \
        || faults="$faults$app, ${download:-no download}: $(dlc_seen)"
done
none_of "a DLC publish uploads what the build of its app staged to the release of its version, and nothing else" \
    "a DLC publish does not upload what the build of its app staged to the release of its version, or uploads more" "$faults"

# `dlc_stop_faults` prints each line of its table that does not hold: what is wrong, and what the route
# says when it stops there, with nothing built and nothing uploaded.
dlc_stop_faults() {
    local wrong says made=$DLC/repo/vox-vision/build
    local staged=$made/dlc-libs list=$made/generated/dlcDigests/dlc-libs.sha256
    local again="To build the libraries again: rm -rf vox-vision/build/dlc-libs, then run this again."
    while IFS='|' read -r wrong says; do
        "$DLC/repo/gradlew" :vox-vision:assembleRelease -PvoxDlc=minimal
        dlc_apk "$list"
        (
            case "$wrong" in
                "a library with another digest") echo planted > "$staged/libone.so" ;;
                "a library that is gone") rm "$staged/libtwo.so" ;;
                "a library that no build listed") echo planted > "$staged/libthree.so" ;;
                "a folder in the folder") mkdir "$staged/sub" ;;
                "libraries with no list") rm "$list" ;;
                "an APK with another digest") sed 's/^.*  libtwo/0  libtwo/' "$list" > "$DLC/other"; dlc_apk "$DLC/other" ;;
                "an APK that lists more") echo "0  libthree.so" | cat "$list" - > "$DLC/other"; dlc_apk "$DLC/other" ;;
                "an APK with no list, and nothing staged") rm -rf "$made"; dlc_apk ;;
                "an APK with an empty list") : > "$DLC/other"; dlc_apk "$DLC/other" ;;
                "an APK that is no archive") echo planted > "$DLC/release.apk" ;;
                "no APK") export STUB_GH_APK="" ;;
                "a draft") export STUB_GH_DRAFT=true ;;
                "no release") export STUB_GH_VIEW_ERROR="release not found" ;;
                "a lookup that fails") export STUB_GH_VIEW_ERROR="HTTP 502" ;;
            esac
            dlc_publish vision
            [ "$rc" -ne 0 ] && [ -z "$uploads" ] && [ -z "$built" ] && [[ "$out" == *"$says"* ]] \
                || echo "$wrong: $(dlc_seen)"
        )
    done <<EOF
a library with another digest|the list of its build differ: libone.so. $again
a library that is gone|the list of its build differ: libtwo.so. $again
a library that no build listed|the list of its build differ: libthree.so. $again
a folder in the folder|the list of its build differ: sub. $again
libraries with no list|dlc-libs.sha256 is missing or empty. $again
an APK with another digest|differ: libtwo.so. An install would refuse the download. $again
an APK that lists more|differ: libthree.so. An install would refuse the download. $again
an APK with no list, and nothing staged|has no assets/dlc-libs.sha256
an APK with an empty list|cannot be read
an APK that is no archive|cannot be read
no APK|cannot be downloaded
a draft|its state is draft
no release|its state is none
a lookup that fails|HTTP 502
EOF
}
none_of "a DLC publish stops ahead of any upload unless the staged files, the list of their build and the APK on the release agree" \
    "a DLC publish goes on where the staged files, the list of their build and the APK on the release do not agree, or does not say what differs" \
    "$(dlc_stop_faults)"

# With nothing staged it builds first, as a release in `minimal` does, whatever list an earlier build has left.
# A build that fails ends it. So does one whose list is not the one in the APK, and then it does not say to
# build again, since that changes nothing.
made=$DLC/repo/vox-vision/build
list=$made/generated/dlcDigests/dlc-libs.sha256
"$DLC/repo/gradlew" :vox-vision:assembleRelease -PvoxDlc=minimal
cp "$list" "$DLC/list"
dlc_apk "$DLC/list"
faults=""
for left in "no folder" "an empty folder" "an earlier list"; do
    rm -rf "$made"
    case "$left" in
        "an empty folder") mkdir -p "$made/dlc-libs" ;;
        "an earlier list") mkdir -p "$(dirname "$list")" && echo planted > "$list" ;;
    esac
    dlc_publish vision
    [ "$rc" -eq 0 ] && [ -n "$uploads" ] && [ "$built" = ":vox-vision:assembleRelease -PvoxDlc=minimal" ] \
        || faults="$faults$left: $(dlc_seen)"
done
rm -rf "$made"
STUB_GRADLE_FAIL=1 dlc_publish vision
[ "$rc" -ne 0 ] && [ -z "$uploads" ] && [ -n "$built" ] || faults="${faults}a build that fails: $(dlc_seen)"
rm -rf "$made"
sed 's/^.*  libtwo/0  libtwo/' "$DLC/list" > "$DLC/other"
dlc_apk "$DLC/other"
dlc_publish vision
[ "$rc" -ne 0 ] && [ -z "$uploads" ] && [ -n "$built" ] && [[ "$out" == *"differ: libtwo.so."* && "$out" != *"rm -rf"* ]] \
    || faults="${faults}a build with another list: $(dlc_seen)"
none_of "a DLC publish with nothing staged builds in minimal mode first, and a build that fails or has another list ends it" \
    "a DLC publish with nothing staged does not build in minimal mode first, or goes on after a build it cannot use" "$faults"

# gh deletes a library on the release before it uploads the new one. So what the release has with the digest
# of the list stays, and an upload that fails says that libraries can be missing and what puts them back.
dlc_apk "$DLC/list"
STUB_GH_UPLOAD_ERROR="HTTP 502" dlc_publish vision
if [ "$rc" -ne 0 ] && [ -n "$uploads" ] && [[ "$out" == *"HTTP 502"*"can be missing now. Run this again"* ]] \
        && [[ "$out" != *"has every library"* ]]; then
    ok "a DLC publish ends with an error when its upload fails, and says that libraries can be missing and that a second run puts them back"
else
    bad "a DLC publish ends well when its upload fails, or does not say what that can have left and what puts it right" "$(dlc_seen)"
fi

# `dlc_held_faults` prints each line of its table that does not hold: what the release has, as a change to
# one that has every library, and the libraries that go there.
dlc_held_faults() {
    local held change want
    while IFS=';' read -r held change want; do
        STUB_GH_RELEASE=$(jq -c "$change" <<< "$whole") dlc_publish vision
        want=" $want"
        [ "$rc" -eq 0 ] && [ "$uploads" = "release upload $tag${want// / vox-vision/build/dlc-libs/} --clobber" ] \
            && [[ "$out" == *"$tag has every library that its APK lists"* ]] || echo "$held: $(dlc_seen)"
    done <<'EOF'
no library;del(.assets[1, 2]);libone.so libtwo.so
one library less;del(.assets[2]);libtwo.so
a library with another digest;.assets[1].digest = "sha256:0";libone.so
a library that GitHub has no digest of;.assets[2].digest = null;libtwo.so
EOF
}
if ! command -v jq > /dev/null 2>&1; then
    skip "a DLC publish to a release that has libraries" "jq is not on PATH"
else
    whole=$(jq -cRn '{isDraft: false, assets: [{name: "planted.apk", digest: "sha256:1"},
        (inputs | split("  ") | {name: .[1], digest: "sha256:\(.[0])"})]}' "$DLC/list")
    none_of "a DLC publish uploads the libraries that the release lacks or has with another digest, and no other" \
        "a DLC publish does not upload just the libraries that the release lacks or has with another digest" "$(dlc_held_faults)"
    rm -rf "$made"
    STUB_GH_RELEASE=$whole dlc_publish vision
    if [ "$rc" -eq 0 ] && [ -z "$uploads" ] && [ -z "$built" ] \
            && [[ "$out" == *"$tag has every library that its APK lists"*"Nothing to upload"* ]]; then
        ok "a DLC publish to a release with every library says so, builds nothing and uploads nothing"
    else
        bad "a DLC publish to a release with every library builds or uploads, or does not say that there is nothing to do" "$(dlc_seen)"
    fi
    STUB_GH_RELEASE='{"isDraft": false, "assets": "planted"}' dlc_publish vision
    if [ "$rc" -ne 0 ] && [ -z "$uploads" ] && [ -z "$built" ] && [[ "$out" == *"What $tag holds is unknown"* ]]; then
        ok "a DLC publish stops where gh does not say what the release has"
    else
        bad "a DLC publish goes on where gh does not say what the release has" "$(dlc_seen)"
    fi
fi

faults=""
for args in "" hub "commander vision"; do
    # shellcheck disable=SC2086 # the words of a command
    dlc_publish $args
    [ "$rc" -ne 0 ] && [ ! -s "$DLC/gh.log" ] && [[ "$out" == *"<commander|vision>"* ]] \
        || faults="$faults'$args': $(dlc_seen)"
done
refusal=$(./scripts/vox release 2>&1)
[[ "$(./scripts/vox)" == *$'\n  release publish-dlc-libs '* && "${refusal%%$'\n'*}" == *"| publish-dlc-libs"* ]] \
    || faults="${faults}the usage text or the refusal of a missing command does not list it"
none_of "release publish-dlc-libs takes one of the two apps, and the usage text and the refusal of a missing command list it" \
    "release publish-dlc-libs takes something else than one of the two apps, or is not listed" "$faults"

# A workflow, an action or a build file reaches the script through that route alone, so none names it.
dlc_path_faults() { grep -HnF publish_essential_libs "$@"; }
build_files=(*.gradle.kts */*.gradle.kts */*/*.gradle.kts build-logic/src/main/kotlin/*.kt*)
none_of "none of ${#every_workflow[@]} workflows, ${#every_action[@]} action files and ${#build_files[@]} build files names the script of the DLC publish" \
    "a workflow, an action or a build file reaches the script of the DLC publish past vox" \
    "$(dlc_path_faults "${every_workflow[@]}" "${every_action[@]}" "${build_files[@]}")"
finds dlc_path_faults reusable-release "the DLC publish called by its path" publish_essential_libs.sh \
    -e 's|[.]/scripts/vox release sbom|bash scripts/publish_essential_libs.sh|'

log_blue "── the SBOM names an upstream the job did not check out ────"
# To the components Gradle resolves, `vox release sbom APP` adds the upstreams the app vendors, each at
# the commit the tree records. A release inits only the submodules its job reads, so the directory of
# another upstream is empty there. The script runs here through a copy of the dispatcher, in a
# repository that holds this one's .gitmodules and its gitlinks, each over an empty directory, and a
# gradlew that writes the two reports of the CycloneDX plugin, each with one component, named after the
# folder of the report.
#
# `sbom_fixture DIR` makes that repository. `sbom_faults DIR APP UPSTREAM...` prints a line unless the
# SBOM of APP holds the report in cyclonedx/ and names each UPSTREAM and no other, at the commit this
# repository records and under the URL .gitmodules records. An UPSTREAM is "PATH NAME
# OWNER/REPOSITORY": its submodule, the name of its component and the repository in its purl. Where PATH
# is a library file, its component has the version that `aar_version FILE` reads out of the file, the
# file's SHA-256, no purl and the URL of the repository.
aar_version() {
    python3 -c '
import io, re, sys, zipfile
jar = zipfile.ZipFile(io.BytesIO(zipfile.ZipFile(sys.argv[1]).read("classes.jar")))
for name in jar.namelist():
    if name.endswith("/BuildConfig.class"):
        print(*re.findall(r"[0-9]+(?:\.[0-9]+)+", jar.read(name).decode("latin-1")))' "$1"
}
sbom_fixture() {
    local dir=$1 app oid path
    mkdir -p "$dir/scripts/lib" || return 1
    cp "$VOX_ROOT/scripts/vox" "$VOX_ROOT/scripts/generate_sbom.sh" "$dir/scripts/" || return 1
    cp "$VOX_ROOT"/scripts/lib/*.sh "$dir/scripts/lib/" || return 1
    cp "$VOX_ROOT/.gitmodules" "$dir/" || return 1
    for app in vox-commander vox-vision; do
        mkdir -p "$dir/$app" && cp "$VOX_ROOT/$app/build.gradle.kts" "$dir/$app/" || return 1
    done
    cp -R "$VOX_ROOT/vox-commander/libs" "$dir/vox-commander/" || return 1
    cat > "$dir/gradlew" <<'EOF'
#!/bin/bash
module=${1#:}
for report in cyclonedx-direct cyclonedx; do
    dir="${module%%:*}/build/reports/$report"
    mkdir -p "$dir" && echo "{\"components\": [{\"name\": \"$report\"}]}" > "$dir/bom.json" || exit 1
done
EOF
    chmod +x "$dir/gradlew" || return 1
    fixture_repo "$dir" source || return 1
    git ls-files -s | awk '$1 == "160000" { print $2, $4 }' | while read -r oid path; do
        mkdir -p "$dir/$path" || exit 1
        git -C "$dir" update-index --add --cacheinfo "160000,$oid,$path" || exit 1
    done || return 1
    git -C "$dir" commit -qm gitlinks
}
sbom_faults() {
    local dir=$1 app=$2 want got upstream path name repo oid
    shift 2
    want=$(for upstream in "$@"; do
               read -r path name repo <<< "$upstream"
               if [ -f "$path" ]; then
                   echo "$path $name $(aar_version "$path") $(vox_sha256 "$path") https://github.com/$repo.git false"
                   continue
               fi
               oid=$(git rev-parse --verify --quiet ":$path")
               echo "$path $name ${oid:0:12} pkg:github/$repo@$oid" \
                   "$(git config -f .gitmodules "submodule.$path.url") true"
           done | LC_ALL=C sort)
    if ! bash "$dir/scripts/vox" release sbom "$app" --out "$dir/$app" > "$dir/out" 2>&1; then
        echo "no $app SBOM was written: $(tail -1 "$dir/out")"
    else
        got=$(python3 -c '
import glob, json, sys
for c in json.load(open(glob.glob(sys.argv[1] + "/*-sbom.json")[0])).get("components", []):
    if "properties" not in c:
        print(c["name"])
    for p in c.get("properties", []):
        if p["name"] == "voxapps:vendored":
            print(p["value"], c["name"], c["version"], c.get("purl") or c["hashes"][0]["content"],
                  *(r["url"] for r in c["externalReferences"] if r["type"] == "vcs"),
                  *(q["value"] for q in c["properties"] if q["name"] == "voxapps:builtFromSource"))
' "$dir/$app" | LC_ALL=C sort)
        [ "$got" = cyclonedx$'\n'"$want" ] \
            || echo "the $app SBOM names: ${got:-nothing}; the report in cyclonedx/ and the tree have: cyclonedx $want"
    fi
}

scratch SBOM
if ! sbom_fixture "$SBOM" > /dev/null 2>&1; then
    bad "the repository the SBOM cases run in could not be made"
else
    # Each repository is written out here, so a wrong owner in .gitmodules is seen as well.
    sbom_commander=(
        "vendor/OpenCL-Headers OpenCL-Headers KhronosGroup/OpenCL-Headers"
        "vendor/openwakeword-android-kt openwakeword-android-kt Re-MENTIA/openwakeword-android-kt"
        "vox-commander/src/main/cpp/llama.cpp llama.cpp ggml-org/llama.cpp"
        "vox-commander/src/main/cpp/whisper.cpp whisper.cpp ggml-org/whisper.cpp"
        "vox-commander/libs/spotify-app-remote.aar spotify-app-remote spotify/android-sdk")
    # `sbom_script_faults FILE` is the Commander check with FILE as the SBOM script.
    sbom_script_faults() {
        cp "$1" "$SBOM/scripts/generate_sbom.sh"
        sbom_faults "$SBOM" commander "${sbom_commander[@]}"
    }
    none_of "the Commander SBOM takes the report in cyclonedx/ and names the OpenCL headers, openWakeWord, llama.cpp and whisper.cpp at their recorded commits, none checked out, and the Spotify library at the version and SHA-256 of its file" \
        "the Commander SBOM takes another report or does not name each upstream at its recorded commit and the Spotify library at the version and SHA-256 of its file" \
        "$(sbom_script_faults scripts/generate_sbom.sh)"
    # A library that a build file takes from a file is no module, so each has to be on the script's list. A
    # line in another form than this one stays as it is here, and is then no path that the SBOM has.
    taken=$(git grep --untracked -E -e '(^|[^.A-Za-z])(files|fileTree)\(' \
            -e '^ *(implementation|api|runtimeOnly|release[A-Za-z]+)\(.*(files|fileTree)\(' -- '*build.gradle.kts' \
        | grep -vE ':[[:space:]]*(//|\*|(test|androidTest|debug|compileOnly|ksp)[A-Za-z]*\()' \
        | sed -E 's,^(.*)/build\.gradle\.kts: *[A-Za-z]+\(files\("([^"]*)"\)\)$,\1/\2,')
    listed=$(python3 -c '
import json, sys
for c in json.load(open(sys.argv[1]))["components"]:
    if "hashes" in c:
        print(*(p["value"] for p in c["properties"] if p["name"] == "voxapps:vendored"))
' "$SBOM/commander/VoxCommander-sbom.json" 2>&1)
    if [ "$listed" = "$taken" ]; then
        ok "the Commander SBOM has each library that a build file takes from a file, and no other file"
    else
        bad "the Commander SBOM does not have each library that a build file takes from a file, or has another file" \
            "the build files take: ${taken:-none}; the SBOM has: ${listed:-none}"
    fi
    none_of "the Vision SBOM names OpenCV, PaddleOCR and MakeACopy at their recorded commits, none checked out" \
        "the Vision SBOM does not name each upstream at its recorded commit" \
        "$(sbom_faults "$SBOM" vision "vendor/opencv opencv opencv/opencv" \
            "vendor/paddleocr-upstream PaddleOCR PaddlePaddle/PaddleOCR" \
            "vendor/makeacopy-upstream MakeACopy egdels/makeacopy")"

    finds sbom_script_faults scripts/generate_sbom.sh "a commit taken from the upstream's checkout" \
        "the commander SBOM names: " \
        -e 's/"git", "rev-parse", f"HEAD:\{path\}"/"git", "-C", path, "rev-parse", "HEAD"/'
    finds sbom_script_faults scripts/generate_sbom.sh "a component under another name" \
        "vendor/openwakeword-android-kt planted " -e 's/[|]openwakeword-android-kt/|planted/'
    finds sbom_script_faults scripts/generate_sbom.sh "a component under another repository" \
        "pkg:github/planted/" -e 's,pkg:github/[{],pkg:github/planted/{,'
    finds sbom_script_faults scripts/generate_sbom.sh "a component under a URL that .gitmodules does not record" \
        " https://github.com/planted" -e 's,"url": url,"url": "https://github.com/planted",'
    finds sbom_script_faults scripts/generate_sbom.sh "a version that the library file does not state" \
        " spotify-app-remote planted " -e 's/([|]spotify-app-remote[|])[0-9.]+/\1planted/'
    finds sbom_script_faults scripts/generate_sbom.sh "the report in cyclonedx-direct/" \
        "the commander SBOM names: cyclonedx-direct" -e 's,/cyclonedx/,/cyclonedx-direct/,'
    cp scripts/generate_sbom.sh "$SBOM/scripts/"

    # A relative --out starts at the caller's folder, through the dispatcher and without it. Without
    # --out the SBOM goes to the repository root, where a release looks for it, and the last line says so.
    mkdir "$SBOM/caller"
    sbom_from_caller() { (cd "$SBOM/caller" && bash "$@") > "$SBOM/out" 2>&1; }
    sbom_from_caller "$SBOM/scripts/vox" release sbom vision --out routed
    sbom_from_caller "$SBOM/scripts/generate_sbom.sh" vision --out direct
    sbom_from_caller "$SBOM/scripts/vox" release sbom vision
    written=$(cd "$SBOM" && find . -name VoxVision-sbom.json ! -path './vision/*' | LC_ALL=C sort | tr '\n' ' ')
    if [ "$written" = "./VoxVision-sbom.json ./caller/direct/VoxVision-sbom.json ./caller/routed/VoxVision-sbom.json " ] \
            && [[ "$(tail -1 "$SBOM/out")" == *" $SBOM/VoxVision-sbom.json"* ]]; then
        ok "the SBOM goes to the repository root, or to a relative --out that starts at the caller's folder"
    else
        bad "the SBOM does not go to the repository root, or a relative --out does not start at the caller's folder" \
            "written: $written, the last run ends: $(tail -1 "$SBOM/out")"
    fi

    # What can be no folder to write in is refused ahead of Gradle.
    echo kept > "$SBOM/plain"
    mkdir -m 555 "$SBOM/closed"
    refused=(plain plain/sub)
    [ -w "$SBOM/closed" ] || refused+=(closed closed/sub)
    faults=""
    for out in "${refused[@]}"; do
        said=$(bash "$SBOM/scripts/vox" release sbom vision --out "$SBOM/$out" 2>&1); rc=$?
        [ "$rc" -ne 0 ] && [[ "$said" == *"$SBOM/${out%/sub} is no folder"* ]] && [[ "$said" != *Resolving* ]] \
            || faults="$faults$out: exit $rc, output ends: $(tail -1 <<< "$said"); "
    done
    none_of "an --out that names a file or a folder closed to writing, or lies below one, is refused ahead of Gradle" \
        "an --out that names a file or a folder closed to writing, or lies below one, is not refused ahead of Gradle" \
        "$faults"

    # `sbom_stop_faults SAYS [LEFT]` prints a line unless the route for Commander fails with SAYS and leaves
    # nothing at --out, or the folder alone where LEFT is its name.
    sbom_stop_faults() {
        local said rc left
        rm -rf "$SBOM/written"
        said=$(bash "$SBOM/scripts/vox" release sbom commander --out "$SBOM/written" 2>&1); rc=$?
        left=$(cd "$SBOM" && find written 2> /dev/null | tr '\n' ' ')
        [ "$rc" -ne 0 ] && [[ "$said" == *"$1"* ]] && [ "$left" = "${2:+$2 }" ] \
            || echo "exit $rc, left: ${left:-nothing}, output ends: $(tail -2 <<< "$said" | tr '\n' ' ')"
    }
    # A python3 that can write no file past its first KiB stands in for a disk that is full.
    mkdir "$SBOM/full"
    printf '%s\n' '#!/bin/bash' 'ulimit -f 1' "exec '$(command -v python3)' \"\$@\"" > "$SBOM/full/python3"
    chmod +x "$SBOM/full/python3"
    none_of "an SBOM that cannot be written to its end stops the route, and no part of it is left" \
        "an SBOM that cannot be written to its end does not stop the route, or a part of it is left" \
        "$(PATH="$SBOM/full:$PATH" sbom_stop_faults "File too large" written)"
    echo >> "$SBOM/vox-commander/libs/spotify-app-remote.aar"
    none_of "another file in the place of a listed library stops the SBOM, by name, and nothing is written" \
        "another file in the place of a listed library does not stop the SBOM, or is not named" \
        "$(sbom_stop_faults "vox-commander/libs/spotify-app-remote.aar is not the file listed as spotify-app-remote")"
    cp vox-commander/libs/spotify-app-remote.aar "$SBOM/vox-commander/libs/"
    git -C "$SBOM" update-index --force-remove vendor/OpenCL-Headers
    git -C "$SBOM" commit -qm "one upstream less"
    none_of "a vendored path that HEAD does not have stops the SBOM, by name, and nothing is written" \
        "a vendored path that HEAD does not have does not stop the SBOM, or is not named" \
        "$(sbom_stop_faults vendor/OpenCL-Headers)"
    echo '#!/bin/bash' > "$SBOM/gradlew"
    none_of "the SBOM takes no report of an earlier run, and none is left for Gradle to take for up to date" \
        "the SBOM takes a report of an earlier run, or leaves one for Gradle to take for up to date" \
        "$(sbom_stop_faults "no vox-commander/build/reports/cyclonedx/bom.json"
            find "$SBOM/vox-commander/build" -name bom.json)"
    printf '%s\n' 'cd vox-commander && rm -rf build && mkdir -p build/reports/cyclonedx' \
        "echo '{}' > build/reports/cyclonedx/bom.json" >> "$SBOM/gradlew"
    none_of "a report that lists no component stops the SBOM" \
        "a report that lists no component does not stop the SBOM" "$(sbom_stop_faults "lists no component")"
fi

log_blue "── the F-Droid metadata follows the tags ───────────────────"
# `vox release fdroid` writes each app's metadata from its files and its tags. The script runs here,
# logged out, in a repository that holds one app, vox-notes, and has no remote to push to.
#
# `fdroid_commit CODE SUBJECT [TAG]` commits CODE as the app's versionCode under SUBJECT, with TAG on it.
# `fdroid_run DIR` runs the script from DIR and leaves its output in $FDROID/out, its status in rc and
# the names of the changelogs it filed in filed; `fdroid_seen` is the detail line of a case that fails.
FDROID_APP=metadata/com.voxapps.notes/en-US
fdroid_fixture() {
    local listing="$1/vox-notes/fastlane/metadata/android/en-US"
    mkdir -p "$1/scripts/lib" "$listing" || return 1
    cp "$VOX_ROOT/scripts/sync_fdroid_metadata.sh" "$1/scripts/" || return 1
    cp "$VOX_ROOT"/scripts/lib/*.sh "$1/scripts/lib/" || return 1
    echo summary > "$listing/short_description.txt" || return 1
    fixture_repo "$1" source || return 1
    git -C "$1" add scripts vox-notes
}
fdroid_commit() {
    printf '// %s\nversionCode = %s\n' "$2" "$1" > "$FDROID/repo/vox-notes/build.gradle.kts" || return 1
    git -C "$FDROID/repo" add vox-notes || return 1
    git -C "$FDROID/repo" commit -qm "$2" || return 1
    [ -z "${3:-}" ] || git -C "$FDROID/repo" tag --no-sign "$3"
}
fdroid_run() {
    (cd "$1" && env -u GH_TOKEN -u GITHUB_TOKEN GH_CONFIG_DIR="$FDROID/nologin" \
        bash "$FDROID/repo/scripts/sync_fdroid_metadata.sh") > "$FDROID/out" 2>&1
    rc=$?
    filed=$(cd "$FDROID/repo/$FDROID_APP/changelogs" 2>/dev/null && echo *)
}
fdroid_seen() {
    printf 'exit %s, filed: %s, output: %s' "$rc" "${filed:-nothing}" "$(grep -iE 'latest tag|changelog from|error|fatal' "$FDROID/out" | tr '\n' ' ')"
}

scratch FDROID
mkdir -p "$FDROID/nologin" "$FDROID/caller/metadata"
echo kept > "$FDROID/caller/metadata/own.txt"
if ! fdroid_fixture "$FDROID/repo" || ! fdroid_commit 1 "feat: the first" notes-v0.1; then
    bad "the repository the F-Droid cases run in could not be made"
else
    fdroid_run "$FDROID/caller"
    caller=$(cd "$FDROID/caller" && find . | LC_ALL=C sort | tr '\n' ' ')
    stray=$(git -C "$FDROID/repo" status --porcelain -uall | grep -v '^?? metadata/')
    if [ "$rc" -eq 0 ] && [ "$filed" = 1.txt ] && [ -f "$FDROID/repo/$FDROID_APP/summary.txt" ] \
            && [ -z "$stray" ] && [ "$caller" = ". ./metadata ./metadata/own.txt " ]; then
        ok "called from another folder, the F-Droid script writes the repository's metadata/ and nothing else"
    else
        bad "called from another folder, the F-Droid script writes there or misses the repository" \
            "$(fdroid_seen); the caller's folder holds: $caller; changed beside metadata/: $stray"
    fi

    fdroid_commit 2 "chore: bump the version"
    fdroid_run "$FDROID/repo"
    if [ "$rc" -eq 0 ] && [ "$filed" = 1.txt ]; then
        ok "between a version bump and its tag, the changelog is filed under the latest tag's versionCode"
    else
        bad "between a version bump and its tag, the changelog is filed under another versionCode" "$(fdroid_seen)"
    fi

    fdroid_commit 2 "feat: the pre-release" notes-v0.2-beta
    fdroid_commit 3 "feat: the candidate" notes-v0.2-rc.1
    fdroid_commit 4 "feat: the final release" notes-v0.2
    fdroid_run "$FDROID/repo"
    if [ "$rc" -eq 0 ] && grep -qx '  Latest tag: notes-v0.2' "$FDROID/out" \
            && [ "$(cat "$FDROID/repo/$FDROID_APP/changelogs/4.txt")" = "- feat: the final release" ]; then
        ok "a final release is later than its pre-releases"
    else
        bad "a pre-release is taken as later than its final release" "$(fdroid_seen)"
    fi

    fdroid_commit 5 "feat: the next" notes-vnext
    fdroid_run "$FDROID/repo"
    if [ "$rc" -eq 0 ] && grep -qx '  Latest tag: notes-v0.2' "$FDROID/out"; then
        ok "a newer tag that is no version is not the latest"
    else
        bad "a newer tag that is no version is taken as the latest" "$(fdroid_seen)"
    fi

    fdroid_commit 5 "fix: a short subject"
    fdroid_commit 5 "feat: $(printf '%0600d' 0)" notes-v0.3
    fdroid_run "$FDROID/repo"
    length=$(tr -d '\n' < "$FDROID/repo/$FDROID_APP/changelogs/5.txt" | wc -c | tr -d ' ')
    if [ "$rc" -eq 0 ] && [ "$length" -gt 0 ] && [ "$length" -le 500 ]; then
        ok "a first subject over 500 characters leaves a changelog of 1 to 500 characters"
    else
        bad "a first subject over 500 characters leaves a changelog of ${length:-no} characters" "$(fdroid_seen)"
    fi
fi

log_blue "── the README table names the newest versions ──────────────"
# `vox release readme` on a copy of the script, in a root of its own. The stub gh lists releases of each
# app but Vision, on two pages. The newest version of an app was published first.
#
# `readme_links EDIT` puts a copy of README.md there, edited by the sed script EDIT, runs the route, and
# leaves what it printed in out and its status in rc. `links_stop WHAT SAYS` wants a run that failed and
# printed SAYS, that README.md as it was, and no README.md.tmp beside it.
if ! command -v jq > /dev/null 2>&1; then
    skip "the README table" "jq is not on PATH"
else
    scratch LINKS
    mkdir -p "$LINKS/repo/scripts/lib" "$LINKS/bin"
    cp scripts/vox scripts/update_release_readme_links.sh "$LINKS/repo/scripts/"
    cp scripts/lib/common.sh "$LINKS/repo/scripts/lib/"
    jq -Rn '[inputs | split(" ") as [$tag, $day] | ($tag | split("-")[0]) as $app | {
        tag_name: $tag, published_at: "2026-01-\($day)T00:00:00Z", draft: false, prerelease: false,
        assets: [{name: "Vox\($app[:1] | ascii_upcase)\($app[1:])-\($tag).apk", size: 3145728,
                  created_at: "2025-12-\($day)T08:30:00Z"}]}] | [.[:7], .[7:]]' > "$LINKS/releases" <<'EOF'
commander-v0.35beta 09
commander-v0.36-beta 02
calendar-v0.9 09
calendar-v0.10 02
calendar-v0.10-rc.1 08
expenses-v1.0.0-beta.2 09
expenses-v1.0.0-beta.10 02
expenses-v1.0.0-alpha.11 08
notes-v1.2.0-beta.3 09
notes-v1.2.0-rc.1 02
notes-v1.1.10 08
hub-v0.15+2 08
hub-v0.15.1 02
hub-vision-v1 09
EOF
    readme_links() {
        rm -f "$LINKS/repo/README.md.tmp"
        sed -E "$1" README.md > "$LINKS/planted"
        cp "$LINKS/planted" "$LINKS/repo/README.md"
        out=$(PATH="$GH_STUB:$PATH" GITHUB_REPOSITORY=$GH_STUB_REPO STUB_GH_RELEASES="$LINKS/releases" \
            bash "$LINKS/repo/scripts/vox" release readme 2>&1); rc=$?
    }
    links_stop() {
        if [ "$rc" -ne 0 ] && [[ "$out" == *"$2"* ]] && cmp -s "$LINKS/planted" "$LINKS/repo/README.md" \
                && [ ! -e "$LINKS/repo/README.md.tmp" ]; then
            ok "the README table: $1 stops the run and leaves README.md as it was"
        else
            bad "the README table: $1 does not stop the run, or does not leave README.md as it was" \
                "exit $rc, printed: $(tail -1 <<< "$out"), beside it: $(cd "$LINKS/repo" && echo *)"
        fi
    }

    # The first line of this README.md has both markers within its text, where they mark nothing.
    readme_links '1s/$/ <!-- LATEST_RELEASES:START --> <!-- LATEST_RELEASES:END -->/'
    marked='/^<!-- LATEST_RELEASES:START/,/^<!-- LATEST_RELEASES:END/'
    table=$(sed -n "${marked}p" "$LINKS/repo/README.md")
    named=$(grep -oE 'releases/tag/[^)]*' <<< "$table" | cut -d/ -f3 | tr '\n' ' ')
    if [ "$rc" -eq 0 ] && [[ "$out" == *"release found for: vision ("* ]] && [ "$named" = "\
commander-v0.36-beta calendar-v0.10 expenses-v1.0.0-beta.10 notes-v1.2.0-rc.1 hub-v0.15.1 " ]; then
        ok "the README table names the newest version of each app, not the one published last, and warns of an app without one"
    else
        bad "the README table does not name the newest version of each app, or does not warn of an app without one" \
            "exit $rc, named: $named"
    fi
    row="| 2025-12-02 08:30 UTC | 3.0 MB | [Download APK](https://github.com/$GH_STUB_REPO/releases/download"
    if [[ "$table" == *"$row/calendar-v0.10/VoxCalendar-calendar-v0.10.apk) |"* ]] \
            && [ "$(sed "${marked}d" "$LINKS/planted")" = "$(sed "${marked}d" "$LINKS/repo/README.md")" ]; then
        ok "the README table has the date, the size and the link of that APK, and the text around it stays"
    else
        bad "the README table has not the date, the size and the link of that APK, or the text around it changes" \
            "$(grep 'Vox Calendar' <<< "$table" | cut -d'|' -f5-)"
    fi

    while IFS='|' read -r what edit; do
        readme_links "$edit"
        links_stop "$what" "LATEST_RELEASES:START"
    done <<'EOF'
a README.md without the END marker|/RELEASES:END/d
a README.md without the START marker|/RELEASES:START/d
a second START marker|/RELEASES:START/p
a second END marker|/RELEASES:END/p
an END marker above the START marker|s/RELEASES:START/RELEASES:X/;s/RELEASES:END/RELEASES:START/;s/RELEASES:X/RELEASES:END/
a START marker in another spelling|s/<!-- (LATEST_RELEASES:START) -->/<!--\1-->/
an END marker on the line of the START marker|/RELEASES:END/d;s/RELEASES:START -->/& <!-- LATEST_RELEASES:END -->/
EOF

    # The script takes the size of an APK from awk too, so only the call that writes the table fails.
    cat > "$LINKS/bin/awk" <<'EOF'
#!/bin/bash
case "$*" in *blockfile=*) echo partial; exit 2 ;; esac
command -p awk "$@"
EOF
    chmod +x "$LINKS/bin/awk"
    PATH="$LINKS/bin:$PATH" readme_links ''
    links_stop "an awk that fails halfway" ""

    echo '[[]]' > "$LINKS/releases"
    readme_links ''
    links_stop "a list with no release at all" "no published release of any app"
fi

log_blue "── actionlint over the workflows ───────────────────────────"
# actionlint checks every workflow under .github/workflows, and shellcheck, called by it, checks
# each of their `run:` blocks. Of a reusable workflow it also checks each call against the inputs
# and secrets the workflow declares. Of a local action it checks the metadata only, the inputs and
# outputs, and only through a workflow that uses the action: the steps of a composite action, their
# `run:` blocks included, are not linted. Its binary comes from the release archive pinned in
# scripts/lib/actionlint.sh.
# shellcheck source=scripts/lib/actionlint.sh
source "$VOX_ROOT/scripts/lib/actionlint.sh"
scratch LINT

# The download, driven through the stubbed curl: what arrives is kept only under the sha256 asked
# for, and only a host that cannot be reached reads as unreachable.
printf 'archive bytes\n' > "$LINT/served"
SERVED_SHA=$(vox_sha256 "$LINT/served")
OTHER_SHA=$(printf '%064d' 0)

PATH="$STUB_BIN:$PATH" STUB_CURL_URL_1=tool.example STUB_CURL_BODY_1='archive bytes' \
    vox_fetch_verified https://tool.example/a "$SERVED_SHA" "$LINT/kept/a" 2>/dev/null
rc=$?
if [ "$rc" -eq 0 ] && cmp -s "$LINT/served" "$LINT/kept/a"; then
    ok "a download that matches its sha256 is kept"
else
    bad "a download that matches its sha256 is not kept (exit $rc)"
fi

PATH="$STUB_BIN:$PATH" STUB_CURL_URL_1=tool.example STUB_CURL_BODY_1='archive bytes' \
    vox_fetch_verified https://tool.example/b "$OTHER_SHA" "$LINT/kept/b" 2>"$LINT/err"
rc=$?
left=$(find "$LINT/kept" -name 'b*' | wc -l | tr -d ' ')
if [ "$rc" -eq 1 ] && [ "$left" -eq 0 ] && grep -q 'sha256 mismatch' "$LINT/err"; then
    ok "a download with another sha256 fails and is not kept"
else
    bad "a download with another sha256 is accepted or kept (exit $rc, files left: $left)" \
        "$(tr '\n' ' ' < "$LINT/err")"
fi

PATH="$STUB_BIN:$PATH" STUB_CURL_ERROR_PAGE='<html>404 Not Found</html>' \
    vox_fetch_verified https://tool.example/c "$SERVED_SHA" "$LINT/kept/c" 2>/dev/null
rc=$?
left=$(find "$LINT/kept" -name 'c*' | wc -l | tr -d ' ')
if [ "$rc" -eq 1 ] && [ "$left" -eq 0 ]; then
    ok "an HTTP error fails the download, it does not read as an unreachable host"
else
    bad "an HTTP error does not fail the download (exit $rc, files left: $left)"
fi

# A destination whose directory cannot be made: its parent is a file.
: > "$LINT/blocked"
PATH="$STUB_BIN:$PATH" STUB_CURL_URL_1=tool.example STUB_CURL_BODY_1='archive bytes' \
    vox_fetch_verified https://tool.example/d "$SERVED_SHA" "$LINT/blocked/d" 2>"$LINT/err"
rc=$?
if [ "$rc" -eq 1 ] && grep -qF "cannot write to $LINT/blocked" "$LINT/err"; then
    ok "a cache directory that cannot be written is named as the cause"
else
    bad "a cache directory that cannot be written is not named as the cause (exit $rc)" \
        "$(tr '\n' ' ' < "$LINT/err")"
fi

# No sha256 to match, and a sha256sum that prints none: one empty value does not match another.
mkdir -p "$LINT/nosum"
printf '#!/bin/sh\n' > "$LINT/nosum/sha256sum"
chmod +x "$LINT/nosum/sha256sum"
PATH="$LINT/nosum:$STUB_BIN:$PATH" STUB_CURL_URL_1=tool.example STUB_CURL_BODY_1='archive bytes' \
    vox_fetch_verified https://tool.example/e "" "$LINT/kept/e" 2>/dev/null
rc=$?
left=$(find "$LINT/kept" -name 'e*' | wc -l | tr -d ' ')
if [ "$rc" -eq 1 ] && [ "$left" -eq 0 ]; then
    ok "a download is refused when no sha256 is given and none can be computed"
else
    bad "a download with no sha256 given and none computed is kept (exit $rc, files left: $left)"
fi

# A cache that holds another archive under the pinned archive's name, here one whose `actionlint`
# is a script, and a host that cannot be reached.
ARCHIVE="actionlint_${ACTIONLINT_VERSION}_$(vox_actionlint_platform).tar.gz"
mkdir -p "$LINT/cache/voxapps" "$LINT/other" "$LINT/unpacked"
printf '#!/bin/sh\n' > "$LINT/other/actionlint"
tar -czf "$LINT/cache/voxapps/$ARCHIVE" -C "$LINT/other" actionlint
out=$(PATH="$STUB_BIN:$PATH" XDG_CACHE_HOME="$LINT/cache" \
      vox_actionlint "$LINT/unpacked" 2>/dev/null); rc=$?
left=$(find "$LINT/cache" "$LINT/unpacked" -type f | wc -l | tr -d ' ')
if [ "$rc" -eq 2 ] && [ -z "$out" ] && [ "$left" -eq 0 ]; then
    ok "a cached archive with another sha256 is removed, not unpacked; an unreachable host reads as one"
else
    bad "a cached archive with another sha256 is used, or an unreachable host is misread" \
        "exit $rc, files left: $left, printed: $out"
fi

# obtain <dir>: fetches the pinned actionlint into <dir> and prints the verdict: "run <path of the
# binary>", "skip" when its release host cannot be reached, "bad" for every other failure. Where
# GITHUB_ACTIONS is true, which is on a GitHub runner, an unreachable host is "bad" as well: there
# the lint is never skipped.
obtain() {
    local bin rc
    bin=$(vox_actionlint "$1" 2>"$LINT/err"); rc=$?
    if [ "$rc" -eq 0 ]; then
        printf 'run %s\n' "$bin"
    elif [ "$rc" -eq 2 ] && [ "${GITHUB_ACTIONS:-}" != true ]; then
        echo skip
    else
        echo bad
    fi
}

# A host that cannot be reached and a cache that holds nothing, on a GitHub runner and off one.
mkdir -p "$LINT/cold"
verdict=$(PATH="$STUB_BIN:$PATH" XDG_CACHE_HOME="$LINT/cold" GITHUB_ACTIONS=true \
          obtain "$LINT/unpacked")
if [ "$verdict" = bad ]; then
    ok "on a GitHub runner an unreachable release host fails the lint"
else
    bad "on a GitHub runner an unreachable release host does not fail the lint" "verdict: $verdict"
fi
verdict=$(PATH="$STUB_BIN:$PATH" XDG_CACHE_HOME="$LINT/cold" GITHUB_ACTIONS='' \
          obtain "$LINT/unpacked")
if [ "$verdict" = skip ]; then
    ok "off a GitHub runner an unreachable release host skips the lint"
else
    bad "off a GitHub runner an unreachable release host does not skip the lint" "verdict: $verdict"
fi

verdict=$(obtain "$LINT/bin")
if [ "$verdict" = skip ]; then
    skip "actionlint over the workflows" "its release host is unreachable"
elif [ "$verdict" = bad ]; then
    bad "actionlint $ACTIONLINT_VERSION could not be obtained" "$(tr '\n' ' ' < "$LINT/err")"
elif ! command -v shellcheck >/dev/null 2>&1; then
    bad "shellcheck is not on PATH: actionlint checks the run: blocks through it"
else
    ACTIONLINT=${verdict#run }
    ok "actionlint $ACTIONLINT_VERSION: the release archive matches its pinned sha256"

    # lint_tree <root> [flag...]: one finding per line; no line, no finding. Run from the repository
    # root it is given, which is where actionlint resolves a workflow or an action named by path and
    # reads .github/actionlint.yaml.
    lint_tree() { (cd "$1" && shift && "$ACTIONLINT" -oneline -no-color "$@") 2>&1; }

    # workflow_files <root>: the workflow files of a tree, one per line.
    workflow_files() {
        find "$1/.github/workflows" -maxdepth 1 -type f \( -name '*.yml' -o -name '*.yaml' \) | sort
    }

    # copy_tree <dir>: a copy of .github under <dir>, which is made the root of a repository of its
    # own, as actionlint lints a tree only inside a repository. Fails when either step does.
    copy_tree() { mkdir -p "$1" && cp -R .github "$1/.github" && git init -q "$1" >/dev/null 2>&1; }

    # The findings come on stdout. With -verbose, stderr tells how many files actionlint linted,
    # which has to be every workflow file there is.
    wf_count=$(workflow_files "$VOX_ROOT" | wc -l | tr -d ' ')
    out=$(cd "$VOX_ROOT" && "$ACTIONLINT" -oneline -no-color -verbose 2>"$LINT/verbose"); rc=$?
    linted=$(sed -n 's/^verbose: Linting \([0-9][0-9]*\) files$/\1/p' "$LINT/verbose" | head -1)
    if [ "$rc" -eq 0 ] && [ -z "$out" ] && [ "$wf_count" -gt 0 ] \
            && [ "${linted:-0}" -eq "$wf_count" ]; then
        ok "actionlint reports nothing over the $wf_count workflows"
    else
        found=$(printf '%s\n' "$out" | grep -c . || true)
        bad "actionlint reports $found finding(s), and linted ${linted:-0} of the $wf_count workflows (exit $rc)"
        printf '%s\n' "$out" | grep . | sed 's/^/      /'
        [ "$rc" -le 1 ] || tail -1 "$LINT/verbose" | sed 's/^/      /'
    fi

    # .github/actionlint.yaml filters one message in two workflows. What it filters is the findings
    # actionlint reports when it reads no configuration, less those it reports with it.
    # filtered_fault <root> prints what is wrong with that set, and nothing when it is one finding
    # in each of the two workflows, each on an `options:` line that holds an empty option.
    filtered_fault() {
        local root="$1" hidden f n at
        hidden=$(comm -13 <(lint_tree "$root" | sort) \
                          <(lint_tree "$root" -config-file /dev/null | sort))
        for f in .github/workflows/release-commander.yml .github/workflows/release-vision.yml; do
            n=$(printf '%s\n' "$hidden" | grep -c "^$f:" || true)
            at=$(printf '%s\n' "$hidden" | grep -m1 "^$f:" | cut -d: -f2)
            if [ "$n" -ne 1 ]; then
                printf '%s: %s findings filtered, expected 1; ' "$f" "$n"
            elif ! sed -n "${at}p" "$root/$f" | grep -qE "^[[:space:]]*options:.*(''|\"\")"; then
                printf '%s:%s: filtered, and not an options line with an empty option; ' "$f" "$at"
            fi
        done
        n=$(printf '%s\n' "$hidden" | grep -c . || true)
        [ "$n" -eq 2 ] || printf '%s findings filtered in all, expected 2' "$n"
    }
    fault=$(filtered_fault "$VOX_ROOT")
    if [ -z "$fault" ]; then
        ok "the actionlint configuration filters 2 findings, each an empty choice option"
    else
        bad "the actionlint configuration filters more than the two empty choice options" "$fault"
    fi

    # The same question of a copy in which one of the two workflows ends with a job whose step runs an
    # empty string, which the configuration filters too. The answer has to be that one finding
    # more, and no other fault: a copy that actionlint does not lint has none filtered at all.
    SCOPE="$LINT/scope"
    want=".github/workflows/release-vision.yml: 2 findings filtered, expected 1; "
    want="${want}3 findings filtered in all, expected 2"
    if ! copy_tree "$SCOPE"; then
        bad "no throwaway repository for a second empty string: what the configuration filters is untested"
    else
        printf "  planted:\n    runs-on: ubuntu-latest\n    steps:\n      - run: ''\n" \
            >> "$SCOPE/.github/workflows/release-vision.yml"
        fault=$(filtered_fault "$SCOPE")
        if [ "$fault" = "$want" ]; then
            ok "a second empty string that the configuration filters is reported"
        else
            bad "a second empty string that the configuration filters is not reported as one (it proves nothing)" \
                "$fault"
        fi
    fi

    # actionlint checks the inputs and outputs of a local action only where a workflow uses it.
    # unused_actions <root>: the directory of each local action of a tree that no workflow of the
    # tree names in a `uses:` key, one per line. A `uses:` inside a comment is no use.
    unused_actions() {
        local root="$1" meta dir used files=()
        while IFS= read -r meta; do files+=("$meta"); done < <(workflow_files "$root")
        while IFS= read -r meta; do
            dir=$(dirname "${meta#"$root"/}")
            used="^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]*[\"']?\./$dir/?[\"']?[[:space:]]*(#.*)?\$"
            if [ "${#files[@]}" -eq 0 ] || ! grep -qE "$used" "${files[@]}"; then
                printf '%s\n' "$dir"
            fi
        done < <(find "$root/.github/actions" -type f \( -name action.yml -o -name action.yaml \) \
                     2>/dev/null | sort)
    }
    action_count=$(find .github/actions -type f \( -name action.yml -o -name action.yaml \) \
        2>/dev/null | wc -l | tr -d ' ')
    unused=$(unused_actions "$VOX_ROOT" | tr '\n' ' ')
    if [ -z "$unused" ]; then
        ok "each of the $action_count local actions is used by a workflow, so its inputs and outputs are checked"
    else
        bad "local actions no workflow uses, so nothing checks their inputs and outputs: $unused"
    fi

    # A lint that only ever passes proves nothing. Each fault is planted in a copy of .github under
    # a throwaway repository root, and has to come back as a finding of its own kind.
    TREE="$LINT/tree"
    if ! copy_tree "$TREE"; then
        bad "no throwaway repository for the planted faults: the lint is untested"
    else
        cat > "$TREE/.github/workflows/planted-reusable.yml" <<'EOF'
name: Planted reusable
on:
  workflow_call:
    inputs:
      app:
        required: true
        type: string
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - run: echo built
EOF
        cat > "$TREE/.github/workflows/planted-caller.yml" <<'EOF'
name: Planted caller
on: workflow_dispatch
jobs:
  call:
    uses: ./.github/workflows/planted-reusable.yml
    with:
      appp: commander
EOF
        cat > "$TREE/.github/workflows/planted-shell.yml" <<'EOF'
name: Planted shell error
on: workflow_dispatch
jobs:
  run:
    runs-on: ubuntu-latest
    steps:
      - run: |
          if true; then
            echo unclosed
EOF
        first_action=$(find .github/actions -type f \( -name action.yml -o -name action.yaml \) \
            2>/dev/null | sort | head -1)
        [ -z "$first_action" ] || printf 'name: Planted\n' > "$TREE/$first_action"
        out=$(lint_tree "$TREE")

        if printf '%s\n' "$out" | grep -qE '^\.github/workflows/planted-caller\.yml:.*\[workflow-call\]$'; then
            ok "actionlint fails on an input the called workflow does not declare"
        else
            bad "actionlint PASSED a caller whose input the called workflow does not declare (it proves nothing)"
        fi
        if printf '%s\n' "$out" | grep -qE '^\.github/workflows/planted-shell\.yml:.*\[shellcheck\]$'; then
            ok "actionlint fails on a shell error in a run: block"
        else
            bad "actionlint PASSED a run: block with a shell error (it proves nothing)"
        fi
        if [ -z "$first_action" ]; then
            :
        elif printf '%s\n' "$out" | grep -qE '\[action\]$'; then
            ok "actionlint fails on a local action whose metadata is not valid"
        else
            bad "actionlint PASSED a local action whose metadata is not valid (it proves nothing)"
        fi

        # Two more local actions in the copy: one that only a comment names, and one that a
        # workflow with the .yaml extension uses.
        mkdir -p "$TREE/.github/actions/planted-unused" "$TREE/.github/actions/planted-used"
        cat > "$TREE/.github/actions/planted-unused/action.yml" <<'EOF'
name: Planted
description: Planted
runs:
  using: composite
  steps:
    - run: echo planted
      shell: bash
EOF
        cp "$TREE/.github/actions/planted-unused/action.yml" "$TREE/.github/actions/planted-used/"
        cat > "$TREE/.github/workflows/planted-user.yaml" <<'EOF'
name: Planted user
on: workflow_dispatch
jobs:
  use:
    runs-on: ubuntu-latest
    steps:
      # uses: ./.github/actions/planted-unused
      - uses: ./.github/actions/planted-used
EOF
        unused=$(unused_actions "$TREE" | tr '\n' ' ')
        if [ "$unused" = ".github/actions/planted-unused " ]; then
            ok "a local action that only a comment names is reported unused, one a .yaml workflow uses is not"
        else
            bad "the unused local action is not the one reported (it proves nothing)" "reported: $unused"
        fi
    fi
fi
rm -rf "$STUB_BIN"

echo
if [ "$FAIL" -eq 0 ]; then
    log_info "✅ $PASS passed, $SKIP skipped."
else
    log_error "❌ $FAIL failed, $PASS passed, $SKIP skipped."
fi
exit $(( FAIL > 0 ? 1 : 0 ))
