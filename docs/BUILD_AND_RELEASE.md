# Build & Release Guide

How to build APKs locally, what runs on every push, how the per-app GitHub Actions release workflows
work, how to publish without bumping a version, and how fastlane screenshots are captured. For
vendored native-library build steps (Whisper.cpp, llama.cpp, OpenCV, etc.) see
`BUILD_TIME_DEPENDENCIES.md` instead — this doc is about the app APKs themselves.

## Local builds

**Debug** (emulator-only — see the release-only install rule below):

```
./gradlew :vox-<app>:assembleDebug
```

**Signed release** (installable on a real device without wiping its signed data). For Commander, `vox`
fills in the keystore from the [key folder](#where-the-keys-live):

```
./scripts/vox release package
```

For the other apps, set the two variables yourself:

```
export RELEASE_KEYSTORE_PATH=~/.voxapps/voxapps-release.jks
export RELEASE_KEYSTORE_PASSWORD=$(cat ~/.voxapps/keystore_password.txt | tr -d '\r\n')
./gradlew :vox-<app>:assembleRelease --no-daemon
```

`<app>` is one of `commander`, `expenses`, `calendar`, `notes`, `hub`, `vision`. Multiple
`assembleRelease` targets can be listed in one invocation. Without the two env vars set,
`assembleRelease` still succeeds but produces an **unsigned** APK that can't be installed over an
existing signed install.

**Never install a debug APK over a real device's existing release install** — the signature
mismatch forces Android to uninstall first, wiping that app's local data. Debug APKs are fine on a
disposable emulator only.

### Where the keys live

All key material sits in one folder outside the repository: the one `VOX_KEY_DIR` names, else
`$XDG_CONFIG_HOME/voxapps` when that folder exists, else `~/.voxapps`, else `%USERPROFILE%/.voxapps`
where `HOME` is not set. Give it mode 700 yourself: `./scripts/vox schemas keygen` does so only when it
makes a key there, and it makes none while `remote-schemas/signing-key.pub` exists. Its option
`--replace-public-key` lifts that, but installed apps trust only the public key compiled into them.

| File | What it signs |
|---|---|
| `voxapps-release.jks` | every app's APK — alias `vox-apps`, shared across the family so the signature-level IPC permissions match |
| `keystore_password.txt` | that keystore's password |
| `schema-signing.pem` | the schema manifest, so a fetched schema can change what an install does |

Outside the repository on purpose. `git clean -xfd` deletes ignored files, so a key kept in the
project folder — however well gitignored — is one routine cleanup away from gone, and losing the
schema key means an app release to embed a replacement.

`./scripts/vox release package` and `./scripts/vox schemas sign` both look here by default, so
neither needs arguments or environment variables.

**The schema key is deliberately not in GitHub.** The release keystore has to be — CI cannot build
signed APKs otherwise — and putting the schema key beside it would mean one account compromise
yields both: malicious schemas *and* a malicious signed APK. So schemas are signed on your machine
and CI only verifies (`verify-schemas.yml`). After editing anything under `remote-schemas/`:

```
./scripts/vox schemas sign      # then commit manifest.json and manifest.json.sig
```

When a schema gains or changes a downloadable model URL, run `./scripts/vox schemas hash-models`
before signing — every downloadable model URL carries a `sha256` beside it, and `./scripts/vox
test` fails when one is missing. The command fills in missing hashes alone, so remove the old `sha256`
of a changed URL first. A model added or removed also changes the count that
`scripts/tests/run.sh` expects.

Forget to sign, and the apps simply ignore the change — safe, but silent, which is why CI fails the
check rather than leaving it to be noticed.

### The APK that ships

`assembleRelease` **is** the published APK — set the keystore variables and Gradle signs it too:

```
export RELEASE_KEYSTORE_PATH=~/.voxapps/voxapps-release.jks
export RELEASE_KEYSTORE_PASSWORD=$(cat ~/.voxapps/keystore_password.txt | tr -d '\r\n')
./gradlew :vox-commander:assembleRelease -PvoxDlc=minimal    # or omit -P for the default, full
```

Output: `vox-commander/build/outputs/apk/release/vox-commander-release.apk`. A release runs the same
task, and no later step repacks the APK. `./scripts/vox release package` is the same command with the
keystore filled in from the key folder; `VOX_DLC=minimal` in front of it picks the mode, which is
`full` without it.

AGP does the packaging, in both modes, for the APK and the bundle alike, so a locally built release
exercises the same DLC download path the published one does. The splash screen of a `minimal` APK
downloads from the release of the APK's own `versionName` and checks each library against the digest
the APK carries. So a local `minimal` APK stays on the splash screen unless that release was published
in `minimal` with the same libraries.

### How much ships inside the APK (`voxDlc`)

One property decides how much of the native payload a release of Commander or Vision leaves out of its
APK for the app to download, and it is **`full` by default** (`gradle.properties`): the APK holds every
library that the app needs, and the app downloads none of them.

```
./gradlew :vox-commander:assembleRelease                     # full — the default
./gradlew :vox-commander:assembleRelease -PvoxDlc=minimal    # smaller APK, more libs downloaded
```

LiteRT-LM's `liblitertlm_jni.so` is the one technical exception of `minimal` and ships in both modes —
the vendor SDK loads it by name from the APK's own library directory, so there is no download path
that could satisfy it (see [`BUILD_TIME_DEPENDENCIES.md`](BUILD_TIME_DEPENDENCIES.md)).

| | `full` (default) | `minimal` |
|---|---|---|
| Commander APK | 51 MB, 10 libs inside (libllama.so among them) | 35 MB, 6 libs inside |
| Vision APK | 66 MB, 14 libs inside | 18 MB, 5 libs inside |
| First launch | the splash screen downloads no library | 36 MB (Commander) / 48 MB (Vision) fetched on the splash |
| Whisper | 19 MB, on demand | 19 MB, on demand |
| llama.cpp runtime | inside the APK, 10 MB unpacked | 10 MB, fetched when a llama.cpp model loads |
| LiteRT-LM (Commander) | inside the APK, 21 MB unpacked | inside the APK, 21 MB unpacked |

1 MB is 1,000,000 bytes here, and each size is rounded to a whole number.

**Whisper is unaffected by the switch.** It is the genuinely optional payload (libwhisper.so +
libomp.so, hybrid CPU+OpenCL): AGP excludes it from a release in both modes, and the app fetches it
only if you choose Whisper STT. The llama.cpp runtime is governed by the switch: `full` compiles
libllama.so (hybrid CPU+OpenCL) from source into the APK — an offline-ready engine that never
downloads its library; when the packed one does not load, the app logs it and llama.cpp stays off.
`minimal` excludes it, and the app fetches it from the release of its build pin when a llama.cpp model
loads, on an unmetered connection. Each engine's GPU use is a separate opt-in toggle, proven per
device by a sandboxed compatibility probe (see `TECHNICAL_DOCUMENTATION.md`). The other libraries that
the switch governs are mandatory: the app cannot run without them, so in `minimal` they are a required
download on the splash, which is why `full` is the default.

The property reaches the app through `BuildConfig.DLC_MODE`, which is what each app's
`NativeLibManager` reads to decide whether to fetch anything; Commander's `LlamaEngineManager` takes
the answer from there. **That is deliberate and load-bearing**: the packaging decision and the download
decision have to be the same decision. Build one way and package the other and you ship an APK missing
libraries nothing will ever fetch. A debug build packs every library in both modes, so it reports
`full` in both.

**`gradle.properties` is where the mode of a published release is declared.** The releases of Commander
and Vision read it in the "Resolve DLC mode" step of `reusable-release.yml` and use that answer both
for the build and for whether to attach the `.so` assets. A dispatched run can override it for that
run through the `dlc_mode` input; blank means "whatever `gradle.properties` says".
`./scripts/vox release package` goes by `VOX_DLC` alone.

An invalid value fails the build rather than silently choosing:

```
voxDlc must be 'minimal' or 'full', got 'nonsense'
```

**Both apps exclude the same way** — AGP's `packaging.jniLibs.excludes`, applied per variant. They
differ in where the libraries of the splash download come from: Vision's are files in
`vox-vision/src/main/jniLibs/`, which its OpenCV build writes, while Commander's come from AAR
dependencies and are excluded before any build output contains them. Both apps have the task
`collectDlcLibs`, from the plugin `voxapps.dlc-libs` in `build-logic/`, and tell it where to look. In
a `minimal` release it runs before the APK is packed, puts the libraries into the app's
`build/dlc-libs/`, from which a release uploads them, and their digests into the APK.

In Commander, two artifacts provide a `libonnxruntime.so`: sherpa-onnx's own build and
onnxruntime-android. They are different binaries, and Commander ships sherpa's. The two have to carry the
same version, which `core/wakeword/build.gradle.kts` declares and `./scripts/vox check pairing` checks.
`collectDlcLibs` picks by artifact rather than by file name, and fails the build if the choice is ever
ambiguous.

### Skipping the native prep

`vox-commander`'s `preBuild` attaches the compiles of whisper.cpp and llama.cpp, each from its
submodule, and both produce output the app links. Each compile script also looks for a newer release of
its own engine and names the one it finds, and moves to it only on `--upgrade` or on a yes typed in a
terminal. The other upstream-version checks run on demand or in the scheduled sync workflows, and in no
build.

```
./gradlew :vox-commander:assembleDebug -PvoxSkipNativePrep
```

skips the whisper and llama compiles, and nothing else, for a build that only needs to know whether the
Kotlin compiles. The OpenCV build of Vision has no such switch. Everything downstream of `preBuild`
still runs. `copyShippedSchemas` is **not** skippable — the schema tests read the assets it generates.

Both native compiles produce hybrid CPU+OpenCL libraries with Adreno-tuned kernels embedded in the
binary. The GPU inputs are repo-pinned — the Khronos headers are the `vendor/OpenCL-Headers`
submodule and the import library is a static dlopen shim built per build tree from
`vox-commander/src/main/cpp/opencl-shim/` — so the compiles take the SDK/NDK/CMake and python3 (kernel
embedding) from a build machine, and no host GPU packages. A Commander build needs more. The llama
compile fetches the tags of its submodule and stops without a network. A release build, and a debug
build that finds the compiled Whisper libraries on disk, asks `gh` for the digests of the published
Whisper runtime, and a `minimal` release for those of the llama.cpp runtime as well. The build fails
where `gh` is not on the PATH. The CI workflows that compile an engine set up the SDK with
`android-actions/setup-android` so `sdkmanager` is on PATH, install NDK+CMake, and check out
`vendor/OpenCL-Headers`.

### What a release does before it publishes

Each `release-*.yml` calls `reusable-release.yml`, which runs these steps between building the
artifacts and creating the release, in this order:

| step | what it establishes |
|---|---|
| `apksigner verify` | the APK is signed with the release certificate alone: the SHA-256 digest of its certificate equals the one in `reusable-release.yml` |
| digest assets inside the APK | *(Commander)* `assets/whisper-libs.sha256`/`.commit` are packaged, and the recorded whisper digests equal what the published `whisper-libs` release serves — the digests describe what an install downloads, not what this runner compiled; in `minimal`, Commander and Vision also require `assets/dlc-libs.sha256`, and Commander `assets/llama-libs.sha256`/`.commit` |
| `vox check smoke <apk> <app-id>` | the APK installs and survives a cold launch on an x86_64 emulator, the arm64-v8a libraries running under the image's ARM binary translation — every release but Vision's: OpenCV does not survive that translation, so Vision has no smoke test |
| `vox release sbom <app>` | a CycloneDX SBOM — the Maven modules of the app's `releaseRuntimeClasspath`, plus the vendored sources this app compiles, recorded by the commit each submodule is pinned to, and for Commander the Spotify App Remote library, which the app takes from a file; a part that cannot be resolved stops the run |
| `vox check whisper-published` | *(Commander)* the release the app will fetch its Whisper runtime from exists, so an install cannot 404 on libraries its APK expects ([detail](BUILD_TIME_DEPENDENCIES.md#addressing-the-runtime-by-its-build-pin)) |
| `vox check llama-published` | *(Commander, in `minimal` alone)* the release the app fetches `libllama.so` from exists, named for the llama build pin ([detail](BUILD_TIME_DEPENDENCIES.md#pattern-b-llamacpp-vendored-unmodified-compiled-at-build-time)) |
| `vox check pairing` | every native library in the APK satisfies what its dependants were built against ([detail](BUILD_TIME_DEPENDENCIES.md#do-the-native-libraries-satisfy-each-other)) |
| "Refuse to move a published tag" | *(a run that publishes)* a tag that holds a published release stays on its commit: a run from another commit stops, and needs a version bump |
| `actions/attest-build-provenance` | *(a run that publishes)* signed provenance over the APK, AAB and SBOM, recorded in Sigstore's public transparency log |

A failure in any of them stops the run before anything is attested, tagged or released. Commander and
Vision pass `--with-libs` in `minimal` mode so the pairing check sees the libraries the device will
download rather than only what is inside the APK.

Anyone can check a downloaded APK against the attestation:

```
gh attestation verify VoxCommander-<tag>.apk --repo razvan-eduard/VoxApps
```

### Build hosts

macOS and Linux directly; Windows through WSL, since the scripts are bash. The scripts resolve the
Android SDK from `ANDROID_HOME`/`ANDROID_SDK_ROOT` and each platform's default location, so none of
them needs a particular layout. The NDK is *pinned* in `gradle/libs.versions.toml`: the scripts compile
with it, whatever the machine happens to have installed, unless `VOX_NDK` names another, and
`./scripts/vox native ndk-pin` prints it for the workflows — see
[BUILD_TIME_DEPENDENCIES.md](BUILD_TIME_DEPENDENCIES.md#where-the-toolchain-comes-from).

Every Android module applies the plugin `voxapps.android` (`build-logic/`), which sets that pin as its
`ndkVersion` and gives all of them one `compileSdk`. AGP strips the packed libraries with that NDK, and
without it packs them unstripped, with no more than a warning, so a release job installs it ahead of
its first Gradle call.

## How `main` is protected

A ruleset covers `refs/heads/main`. It binds everyone but repository admins, who bypass all four rules:

| rule | effect |
|---|---|
| `deletion`, `non_fast_forward` | the branch cannot be deleted or force-pushed |
| `pull_request` | changes arrive as a PR; no approvals required |
| `required_status_checks` | `scripts` and `verify` must pass before a PR merges |

So an admin pushes to `main` directly, and deletion and force-push are blocked for non-admins only.
Everything that is not an admin — Dependabot above all — goes through a PR that cannot merge until both
checks are green. Auto-merge is enabled, so a PR can be queued rather than watched:

```
gh pr create --fill && gh pr merge --auto --squash
```

`update-readme-releases.yml` regenerates the release table after a release and commits it. It pushes
with `README_PUSH_TOKEN`, a fine-grained token owned by an admin, which needs `contents:write` on this
repository and nothing else — `GITHUB_TOKEN` is not a bypass actor, and on a personal account the GitHub
Actions app cannot be named as one. A fork has no such secret and falls back to the default token, which
its own unprotected `main` accepts. No other workflow uses this secret.

The `sync-*.yml` workflows check out and push their branch with the workflow's own `GITHUB_TOKEN`: the
job that pushes is granted `contents: write`, the others only read. `SYNC_PR_TOKEN`, a fine-grained
token with "Pull requests: write" on this repository and nothing else, is used only to create the PR
and, in a forced run, to find and close the earlier one. A PR that `GITHUB_TOKEN` opens starts no CI
run, so both required checks would be missing from it. Without the secret a sync stops ahead of its
push.

Both required checks come from `ci.yml`, which has no path filters, so they report on every PR against
`main`. A required check that can fail to *run* blocks a PR permanently instead of gating it, which is
why the path-filtered workflows (`validate-schemas`, `verify-schemas`) are not required here.

`scripts` covers shellcheck and `./scripts/vox test`. `verify` covers the unit tests, a debug build of
each app, the compile of the instrumented tests and `vox check pairing`. Release packaging, R8 and
anything that only appears once the app is installed are outside them.

## What runs on every push

| Workflow | Trigger | What it does |
| --- | --- | --- |
| `ci.yml` | every push to `main`, every PR against `main` | a fast `scripts` job (shellcheck over the shell scripts in `scripts/` + `./scripts/vox test`, which also runs `vox patches verify`: `src/main` of both vendored forks is the pinned upstream plus `patches/`) and, beside it, the `verify` job: `./gradlew test` for all modules, the DLC tests again in `minimal`, `assembleDebug` for all six apps, `compileDebugAndroidTestSources`, and `vox check pairing` over the six APKs |
| `validate-schemas.yml` | pushes and PRs touching `remote-schemas/**`, the schemas in an app's assets (`vox-*/src/main/assets/schemas/**`), `scripts/validate_schemas.py`, `scripts/check_schema_parity.py` or `scripts/vox` | `vox schemas validate` validates the schema files in `remote-schemas/`, and `vox schemas parity` fails when a list of plain values that an app ships has an entry they lack |
| `verify-schemas.yml` | pushes to `main` touching `remote-schemas/**` or `scripts/sign_schemas.sh` | verifies the schema manifest signature and every schema hash |
| CodeQL | GitHub's own setup | `actions`, `c-cpp`, `python` analyses |

CI runs with `-PvoxSkipNativePrep` and asks for 6 GB of heap, since one run dexes all six apps;
`gradle.properties` requests 4 GB, which is sized for building one app at a time. It restores the
OpenCV build from a cache keyed on the pinned `vendor/opencv` commit,
`scripts/build_opencv_android.sh` and the NDK version; on a hit, the submodule fetch, the Android SDK
setup and the NDK install are all skipped. OpenCV cannot be skipped the way whisper can —
`vendor/ppocr-sdk/opencv/java` is generated by that build and `org.opencv.*` comes from it.

A release workflow does **not** run on an ordinary commit. Each is filtered to one path.

## GitHub Actions release workflows

Each app has its own `.github/workflows/release-<app>.yml` (e.g. `release-expenses.yml`). They're
independent — releasing one app never touches another's release history. Common shape:

```yaml
on:
  push:
    tags: ["<app>-v[0-9]*"]
    branches: [main]
    paths: ["vox-<app>/build.gradle.kts"]
  workflow_dispatch:
    inputs:
      publish:
        type: boolean
        default: false
      dlc_mode:          # commander/vision only; blank = whatever gradle.properties says
        type: choice
        options: ['', 'minimal', 'full']
```

The steps stand once, in `.github/workflows/reusable-release.yml`, which the one job of each release
workflow calls. The caller grants the job's permissions, passes the two keystore secrets, and names the
app (`app: expenses`) and its files (`artifact: VoxExpenses`). What only some of the apps need is an
input too: Commander and Vision name submodules to check out and SDK packages to install for the build,
Commander asks for the checks of the runtimes it downloads (`published-runtimes: true`), and Vision
turns the smoke test off (`smoke-test: false`).

Commander and Vision also ask for a DLC mode. The "Resolve DLC mode" step takes the one that a dispatch
picks, else the one in `gradle.properties`, and uses that answer for the build **and** for whether to
attach the `.so` release assets. The mode is never declared in the workflow — see
[How much ships inside the APK](#how-much-ships-inside-the-apk-voxdlc).

Gradle signs the APK and the bundle directly: the build step sets `RELEASE_KEYSTORE_PATH` and
`RELEASE_KEYSTORE_PASSWORD`, and the plugin `voxapps.android`
(`build-logic/src/main/kotlin/voxapps.android.gradle.kts`) signs the release of every app with the one
alias `vox-apps`. Each release then compares the certificate of its APK with the SHA-256 digest in
`reusable-release.yml`. Gradle only signs when it sees the keystore path, which is exactly the
kind of thing worth asserting rather than assuming — an unsigned or differently-signed APK installs
over nothing, and for signature-level IPC it breaks first-party routing silently. The schemes are
stated in `signingConfigs` (`v1=false, v2=true, v3=true`) rather than left to AGP's default of v2
alone. An installed app updates only from an APK carrying the same certificate.

- **Push to `main` that touches `vox-<app>/build.gradle.kts`** — the usual path. A `check_bump` step
  asks GitHub whether a Release already exists for the computed tag. If a published one does, every
  later step that builds, checks or publishes is skipped via
  `if: steps.check_bump.outputs.changed != 'false'`; a draft stops the run with an error. This is what
  makes "bump versionCode and versionName, commit, push" the normal release trigger. The tag comes from
  `versionName`, so a new `versionCode` under a `versionName` that is already published releases nothing.

  It asks GitHub rather than diffing `HEAD~1`, because in a push of more than one commit `HEAD~1` can
  lie *inside* the same push and already show the bumped value: a diff would then skip a version that
  has no release.
- **Direct tag push** (`<app>-v1.2`) — builds and releases under that exact tag.
- **`workflow_dispatch`** — builds. It publishes only when you tick `publish`:

  ```
  gh workflow run release-<app>.yml -f publish=true
  ```

  or **Actions → "Build Vox \<App> Release APK" → Run workflow** ("Build Commander Release APK" for
  Commander), which shows the checkbox. Default is off, so a run that is started by accident publishes
  nothing. Ticking it is the way to re-publish a version whose build succeeded and whose publish step
  failed. A version that is already published goes through from the commit of its tag alone, for a fresh
  publish date; from any other commit the "Refuse to move a published tag" step stops the run, and the
  version needs a bump.

  Dispatch a release from `main` alone. The shared workflow refuses to publish from another ref, but
  GitHub runs the workflow file of the ref that is picked, and older tags and branches hold files
  without that refusal.

  `check_bump` doesn't run on a dispatch at all (its own `if` asks for a push to `main`), so a
  dispatch builds a version that is already released too.

Tag convention: `<app>-v<versionName>` (e.g. `expenses-v0.15`), resolved by the shared
`.github/actions/compute-release-tag` action. A `versionName` containing `-beta`/`-rc`/`-alpha` is
marked as a GitHub prerelease automatically. The release notes are the app's own `CHANGELOG.md`, which
the run writes from the newest earlier tag of the app.

The runs of one app are serialised by `concurrency: release-<app>`: the next run waits for the one in
progress, and GitHub cancels a waiting run when a third arrives. Two runs of one version that overlap in
their last steps would otherwise both force-move the same tag and both delete the same release before
recreating it. A run that reaches "Refuse to move a published tag" after another has published the
version from a different commit is refused.

### The tag step, and the one way it fails

Publishing force-moves the app's tag onto the built commit:

```bash
git tag -f "$TAG"
git push origin "$TAG" --force
```

`GITHUB_TOKEN` can never hold the `workflows` scope, and what that scope gates is making a ref point
at a tree whose `.github/workflows` content differs from the repository's own. So this step fails
when a workflow edit lands on `main` while a release is building — the tag then moves to a commit
whose workflow files are already stale:

```
! [remote rejected] commander-v0.16-beta -> commander-v0.16-beta
  (refusing to allow a GitHub App to create or update workflow `.github/workflows/release-cale…`)
```

**Don't edit workflow files while a release is building.** The `git/refs` REST API is subject to the
identical rule — it only trades an error that names the offending file for a bare
`Resource not accessible by integration (HTTP 403)`. A PAT with `workflow` scope is exempt from the
rule; the release jobs have none.

## Fastlane screenshots

Each app's F-Droid/IzzyOnDroid metadata screenshots live at
`vox-<app>/fastlane/metadata/android/en-US/images/phoneScreenshots/` as numbered `.png`/`.jpeg` files,
some carrying a descriptive suffix (`1.jpeg`, `21_rules_manager_mode_selector.png`). Captured
manually against the emulator (or, for UI that only exists after real usage — e.g. the expense
duplicate-review screen — copied in from a physical-device screenshot):

```
adb exec-out screencap -p > shot.png
```

For navigating to a specific screen precisely (rather than guessing tap coordinates from a
screenshot), dump the current layout and read exact element bounds instead of eyeballing
coordinates:

```
adb shell uiautomator dump
adb pull /sdcard/window_dump.xml
# grep the target element's `bounds="[x1,y1][x2,y2]"` and tap its center
```

## F-Droid distribution

VoxApps APKs are also mirrored into a separate, serverless F-Droid repo:
[`razvan-eduard/vox-fdroid-repo`](https://github.com/razvan-eduard/vox-fdroid-repo) (see that
repo's own `USAGE.md`).

Two halves, in this repo and that one:

- **Metadata** is pushed from here. `deploy-fdroid.yml` triggers on `workflow_run` completion of any
  of the six release workflows, gated on `conclusion == 'success'`, runs `./scripts/vox release fdroid`
  (`scripts/sync_fdroid_metadata.sh`), and commits the regenerated `metadata/` tree into
  `vox-fdroid-repo`. There it replaces the folder of each app it generated, the changelogs of earlier
  versions kept, and touches no folder of an app from another repository. It pushes with
  `FDROID_REPO_TOKEN`, since the workflow's own token holds no right on another repository; without
  that secret the run fails. Each deploy regenerates metadata for *all* apps, and deploys are
  serialised (`concurrency: deploy-fdroid-metadata`) so two releases finishing minutes apart don't
  race on the same push: the one in progress is not cancelled, and a newer one replaces one that
  waits.
- **APKs** are pulled by that repo, from this repo's GitHub Releases, on its own daily cron or via
  `gh workflow run deploy.yml --repo razvan-eduard/vox-fdroid-repo`.

Changelogs are filtered to `feat|fix|perf|refactor` commits (`KEEP_TYPES` in
`sync_fdroid_metadata.sh`) and the *What's New* field is capped at 500 characters.

Note the gate is on the release workflow *succeeding*, not on it publishing: a dispatched build with
`publish=false` still counts as success, so `deploy-fdroid` runs and regenerates metadata against
whatever tags already exist. Harmless, just not useful. A release run that skipped its build, since its
version is already released, deploys nothing.

## Dependencies and bots

`.github/dependabot.yml` covers two ecosystems, `gradle` and `github-actions`, weekly, limit 5 open
PRs each. Minor and patch updates are **grouped** into one PR per ecosystem (`gradle-routine`,
`actions-routine`); majors arrive one apiece, deliberately — those are the ones that change
behaviour. **Nothing auto-merges.** CI runs on Dependabot's PRs like any other, and a person merges.

The `sync-*.yml` workflows each watch one upstream, **one per day** at 06:00 UTC — vosk (Mon),
newpipe-extractor (Tue), openwakeword (Wed), opencv (Thu), ppocr-sdk (Fri) — plus, monthly, whisper
(2nd, 09:00 UTC) and llama (3rd, 09:00 UTC, the day after). They apply the update, try to build it,
and open a PR for the new version, with "build failed" in the title when it does not build. A fork
with a patch that does not apply is not built, and its title says "manual merge needed". The check for
an earlier proposal, the push and the PR stand once, in `.github/workflows/reusable-sync-tail.yml`.

**None of them merges itself**, and the version of a PR you close is not proposed again unless you
dispatch the sync with `force`. That deletes the branch of the earlier proposal, closes its PR if it is
open, and opens a new one. A build does not show that an engine still answers correctly, so ahead of the
merge whisper gets a transcription check on `emulator-5554`, llama the intent check on the phone, vosk a
wake-word check, and newpipe-extractor a check of YouTube search and playback.

See `BUILD_TIME_DEPENDENCIES.md` for what each vendored fork patches, how those patches are kept, and
why PaddleOCR is deliberately followed a week behind its tip.
