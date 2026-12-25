# Build-Time Native & Vendored Dependencies

> Monorepo-wide reference (not scoped to a single app — covers `vox-commander` and `vox-vision`
> dependencies alike). For `vox-commander`-specific feature detail on Wake Word engines and STT, see
> [`docs/TECHNICAL_DOCUMENTATION.md`](TECHNICAL_DOCUMENTATION.md) §2–3; this document is about the
> *build-time mechanism* — what gets fetched, built, or patched before compilation, and how it stays
> in sync with upstream — as its own cross-cutting topic.

This document covers the external dependencies below, most of them native or ML libraries. Each falls
into one of two patterns:

| Pattern | Meaning | Used by |
|---|---|---|
| **A — binary dependency** | A normal Maven/JitPack artifact; no source vendored, nothing compiled locally. For Vosk and NewPipeExtractor a script checks whether a newer published version exists. | Vosk, NewPipeExtractor, LiteRT-LM, onnxruntime-android, sherpa-onnx |
| **B — vendored source, built and/or patched locally** | The actual source (unmodified, with a small local patch, or ported) lives in this repo/is compiled from a submodule at build time, because the upstream binary is broken, unmaintained, or missing a feature we need. | Whisper.cpp, llama.cpp, OpenCL-Headers (headers alone, which those two builds compile against), OpenWakeWord, OpenCV, PaddleOCR ppocr-sdk, DocQuad SDK |

## At a glance

| Dependency | Module | Pristine reference | Local copy | Patched? | Built at build time? | Gradle task | Sync workflow |
|---|---|---|---|---|---|---|---|
| Vosk | `vox-commander` | — (Maven Central coordinate) | — | No | No | `autoCheckVosk` | `sync-vosk.yml` (Mon) |
| NewPipeExtractor | `vox-commander` | — (JitPack coordinate) | — | No | No | `autoCheckNewPipeExtractor` | `sync-newpipe-extractor.yml` (Tue) |
| onnxruntime-android | `vox-vision` (via `vendor/ppocr-sdk` and `vendor/docquad-sdk`), `core/wakeword` | — (Maven Central coordinate) | — | No | No | none | none — Dependabot ignores the coordinate, see its section below |
| sherpa-onnx | `vox-commander` | — (JitPack coordinate `com.github.k2-fsa:sherpa-onnx`, inline in `vox-commander/build.gradle.kts`) | — | No | No | none | none — Dependabot (weekly); `core/wakeword` has to move with it, see onnxruntime-android below |
| LiteRT-LM | `vox-commander` | — (Maven Central coordinate `com.google.ai.edge.litertlm:litertlm-android`) | — | No | No | none | none — Dependabot (weekly) |
| Whisper.cpp | `vox-commander/src/main/cpp/whisper.cpp` | *is* the submodule | *is* the submodule | No | Yes (CMake, every build if stale) | `autoCompileWhisper` | `sync-whisper.yml` (monthly) |
| llama.cpp | `vox-commander/src/main/cpp/llama.cpp` | *is* the submodule | *is* the submodule | No | Yes (CMake, every build if stale) | `autoCompileLlama` | `sync-llama.yml` (monthly) |
| OpenCL-Headers | both engine builds (`vox-commander`) | `vendor/OpenCL-Headers` (Khronos, pinned submodule) | — (compile-time headers only; the companion import stub is the in-repo `vox-commander/src/main/cpp/opencl-shim/`, a static dlopen shim cross-compiled once per build tree, never deployed) | No | No (headers) | none | none |
| OpenWakeWord | `core/wakeword` | `vendor/openwakeword-android-kt` (submodule) | `core/wakeword/src/...` | Yes — `core/wakeword/patches/` | No (plain Kotlin/ONNX Runtime) | `autoCheckOpenWakeWord` | `sync-openwakeword.yml` (Wed) |
| OpenCV | `vendor/ppocr-sdk/opencv/` (gitignored output) | `vendor/opencv` (submodule, pinned to a release tag) | — (build output only, not vendored as source) | No | Yes (CMake, skips while the stamp of the output matches and none of its files is missing — see below) | `autoCompileOpenCv` | `sync-opencv.yml` (Thu) |
| PaddleOCR ppocr-sdk | `vendor/ppocr-sdk` | `vendor/paddleocr-upstream` (submodule, sparse-checked-out) | `vendor/ppocr-sdk/src/...` | Yes — `vendor/ppocr-sdk/patches/` | No (plain Kotlin) | none | `sync-ppocr-sdk.yml` (Fri) |
| MakeACopy DocQuad SDK | `vendor/docquad-sdk` (used by `vox-vision`) | `vendor/makeacopy-upstream` (submodule, sparse-checked-out) | `vendor/docquad-sdk/src/...` | No — a from-scratch Kotlin port of 4 upstream Java files (see its `NOTICE`) | No (plain Kotlin) | none | none — `scripts/check_docquad_sdk_version.sh` via `./scripts/vox check docquad`, informational only: a textual patch cannot be dry-run across a language rewrite, so it reports whether the ported files moved upstream and a human decides on a re-port |

`autoCompileWhisper`, `autoCompileLlama` and the `autoCheck*` tasks are registered in
`vox-commander/build.gradle.kts`, `autoCompileOpenCv` in `vendor/ppocr-sdk/build.gradle.kts`. The
`preBuild` of `vendor/ppocr-sdk` and that of `vox-vision` depend on `autoCompileOpenCv`, so a build of
one of the two modules runs it, unless Gradle finds its output up to date.

### What actually runs at build time

These scripts are wired into a build, each through its `./scripts/vox` route:

| Task | Route and script | Module | Effect on your tree |
|---|---|---|---|
| `autoCompileWhisper` | `vox native whisper`, `check_whisper.sh` | `vox-commander` | Builds the `.so` files. Can check out a newer whisper tag, but only with `--upgrade` or a typed `y` at an interactive prompt — unreachable under Gradle, whose `Exec` stdin is not a TTY. |
| `autoCompileLlama` | `vox native llama`, `check_llama.sh` | `vox-commander` | Builds `libllama.so` (hybrid CPU+OpenCL, static ggml, stripped at deploy). Same upgrade discipline as whisper's. |
| `autoCompileOpenCv` | `vox native opencv`, `build_opencv_android.sh` | `vendor/ppocr-sdk` | Builds from the **pinned** submodule; never moves the pin. Early-exits while the stamp of the output names the same submodule commit, build script and NDK, and every file of that build is there. |

Tasks also read values from routes. `autoCompileOpenCv` takes the stamp among its inputs from
`vox native opencv-stamp`, and Commander's `recordWhisperDigests` and `recordLlamaDigests` take the
build pins from `vox native whisper-pin` and `vox native llama-pin`. Those two also read the digests
of the published release, with `gh release view`.

The three `autoCheck*` tasks are **deliberately not wired into `preBuild`**. "A newer Vosk exists" is
a maintenance fact, and its home is the weekly sync workflow that opens a PR. Wiring it into a build
would add network round-trips to every build and make builds behave differently offline. They are
runnable on demand:

```
./scripts/vox check              # every upstream, one table
./scripts/vox check vosk         # just one
./gradlew :vox-commander:checkUpstream
```

`-PvoxSkipNativePrep` drops exactly two things, `autoCompileWhisper` and `autoCompileLlama`, for a
verification build that only needs to know whether the Kotlin compiles. It is a command-line
property: `gradle.properties` holds the DLC mode, `voxDlc`, and no switch for the native prep.
`copyShippedSchemas` runs regardless: the schema tests read the assets it generates.

`autoCompileOpenCv` has no such flag and must not get one — `vendor/ppocr-sdk/opencv/java` is
generated by that build, and both `vendor/ppocr-sdk` and `vox-vision` import `org.opencv.*` from it.
Skipping it means those modules don't compile at all. CI caches the output instead, keyed on the
pinned `vendor/opencv` commit, `scripts/build_opencv_android.sh`, **and the NDK version** — native
output built by one NDK is not interchangeable with another's.

---

## Pattern A: Vosk (version-check only)

Vosk (`com.alphacephei:vosk-android`, resolved from Maven Central) is consumed as a plain binary
dependency — no source vendored, nothing compiled. Dependabot's Gradle updater doesn't reliably track
this coordinate, so:

- **`scripts/check_vosk_version.sh`** — reads the latest release from the artifact's Maven Central
  metadata, compares it against `gradle/libs.versions.toml`, and prints an update notice (no
  automatic change). With Maven Central unreachable it says that it could not determine the version.
- **`autoCheckVosk`** Gradle task — runnable on demand (`./scripts/vox check vosk`),
  deliberately *not* wired into `preBuild`.
- **`.github/workflows/sync-vosk.yml`** — same check weekly (Monday 06:00 UTC); bumps
  `libs.versions.toml`, runs `compileDebugKotlin` + `testDebugUnitTest`, and opens a PR for a
  person to merge. A green build cannot confirm wake-word model loading or recognition accuracy,
  only that Vosk's API surface still resolves — and no unit test loads a native model.

---

## Pattern A: NewPipeExtractor (version-check only)

`com.github.teamnewpipe:NewPipeExtractor` (resolved via JitPack) — YouTube search/extraction, used in
place of a cloud API. Same shape as Vosk: no source vendored, nothing compiled, Dependabot doesn't
reliably track this coordinate either.

- **`scripts/check_newpipe_extractor_version.sh`** — queries the JitPack API (with a GitHub-tags
  fallback, since unlike Vosk this isn't published on Maven Central at all) for the latest tag,
  compares it against `gradle/libs.versions.toml`, and prints an update notice (no automatic change).
- **`autoCheckNewPipeExtractor`** Gradle task — runnable on demand, not wired into `preBuild`.
- **`.github/workflows/sync-newpipe-extractor.yml`** — same check weekly (Tuesday 06:00 UTC); bumps
  `libs.versions.toml`, compiles, unit-tests, and opens a PR for a person to merge. NewPipeExtractor
  breaks when YouTube changes its page structure rather than when its API changes, so a green build
  cannot see the failure mode that actually happens.

---

## Pattern A: LiteRT-LM (prebuilt AAR, no local build)

`com.google.ai.edge.litertlm:litertlm-android` — Google's on-device LLM runtime, the second backend
behind Commander's intent step (`LiteRtLlmInterpreter`). No source vendored, nothing compiled
locally: the AAR carries a prebuilt `liblitertlm_jni.so` and its Kotlin API.

**It is a prebuilt Google binary, and it ships in every Commander APK.** Two consequences worth stating
plainly rather than discovering later:

- The from-source build includes it. Like the onnxruntime-android, Vosk and sherpa-onnx AARs, it is a
  Maven artifact rather than something this repo compiles — so a build from source still contains a
  binary nobody here built.
- It cannot be made a DLC library. The SDK's own loader calls
  `System.loadLibrary("litertlm_jni")`, which searches only the APK's native library directory; a
  copy downloaded to `filesDir` cannot satisfy it, unlike whisper's and llama's libraries which our
  own wrappers load by absolute path. So it is in the APK in `full` and `minimal` alike, the one
  technical exception of `minimal`, and both pay its size.

Nothing loads it until the user selects a LiteRT engine, which the *Google on-device support*
consent toggle gates. The version stands in `gradle/libs.versions.toml` (`litertLm`). There is no sync
workflow: Dependabot proposes a newer version in its weekly run, and a person merges it. This repo
calls the runtime's API directly, so the release notes are to be read before that.

## Pattern A: onnxruntime-android (pinned, no version check)

`com.microsoft.onnxruntime:onnxruntime-android` (resolved via Maven Central) — the ONNX inference
engine behind Vision's OCR (`vendor/ppocr-sdk`, `vendor/docquad-sdk`) and Commander's OpenWakeWord
wake-word detection (`core/wakeword`). No source vendored, nothing compiled locally.

**Two artifacts provide `libonnxruntime.so`, and the version is not free to choose.** `sherpa-onnx`
(Piper TTS) carries its own build of ONNX Runtime inside its AAR rather than declaring this
coordinate, so Commander receives the library twice at the same packaged path. AGP packs sherpa's
copy, so Commander's ONNX Runtime is the one sherpa-onnx bundles, and the `onnxruntime-android`
artifact is present for its Java API and its `libonnxruntime4j_jni.so` bridge. That bridge resolves its
symbols against whichever runtime is packaged, so:

> the version `core/wakeword` declares must equal the version sherpa-onnx bundles.

sherpa-onnx's version stands in `vox-commander/build.gradle.kts`, that of this artifact in
`core/wakeword/build.gradle.kts`.

The two are checked against each other by symbol version: the bridge records the version it requires
(`.gnu.version_r`), the runtime records what it exports (`.gnu.version_d`), and a mismatch means the
bridge cannot resolve `OrtGetApiBase` — `ai.onnxruntime` then fails to load and the wake word never
runs, while every other engine is unaffected. `vox check pairing` reads both out of a built APK, and
runs in CI and before every publish.

A newer release of this artifact is therefore wrong until sherpa-onnx itself moves, and
`.github/dependabot.yml` ignores it for that reason. sherpa's version number says nothing about what
it contains, and a patch release can bundle another ONNX Runtime, so the value comes from reading its
binary, not from its tag.

`gradle/libs.versions.toml`'s `onnxruntime` entry is what Vision resolves, where both the runtime and
the bridge come from the same artifact and no such constraint applies. The ignore goes by the name of
the artifact, so it freezes that entry too: a newer version for Vision is an edit by hand.

- No script checks for a newer version of this one, no workflow syncs it, and Dependabot proposes none.
- `NativeLibManagerInstrumentedTest` (`vox-vision/src/androidTest`, `vox-commander/src/androidTest`) —
  a real on-device instrumented test that calls `NativeLibManager.init()` and asserts `Status.READY`,
  exercising actual native `.so` loading (a JVM unit test can't — the linker only resolves the real
  files on a real device). Runs weekly in CI: `instrumented-tests.yml` (Wednesday 05:00 UTC) boots
  an x86_64 Android emulator on an ubuntu runner with KVM opened up, executing Commander's
  arm64-v8a libraries through the system image's ARM binary translation. Before the emulator step
  it sets up the SDK via `android-actions/setup-android`, installs NDK and CMake via `sdkmanager`,
  and checks out the `vendor/OpenCL-Headers` submodule — the hybrid CPU+OpenCL llama build takes
  its GPU inputs from repo-pinned sources and needs only python3 on the host for kernel
  embedding — then runs `./scripts/vox native llama`, so `libllama.so` is in
  the test APK and `LlamaBridgeSmokeTest` can answer whether it executes under translation. The
  emulator step also runs the tests of `:core:apppicker`. Commander is the one app tested there —
  translation has a fidelity ceiling, and Vision's OpenCV load crashes the translated process while
  passing on real arm64, so its connected test runs where real arm64 exists
  (`ANDROID_SERIAL=<arm64 avd> ./gradlew :vox-vision:connectedDebugAndroidTest`). For the same reason
  Vision's release has no smoke test; every other release launches its APK on an x86_64 emulator
  (`vox check smoke`) before anything publishes.
  Runnable on demand via
  `./gradlew :vox-vision:connectedDebugAndroidTest :vox-commander:connectedDebugAndroidTest` against
  a real device/emulator for extra confidence on a native/ABI-sensitive bump.

---

## Pattern B: Whisper.cpp (vendored unmodified, compiled at build time)

`vox-commander/src/main/cpp/whisper.cpp` is a **git submodule** pointing at `ggml-org/whisper.cpp`
directly — used unmodified (no local patch), compiled from source via CMake because it's a native
library with hardware-specific build flags (OpenCL GPU acceleration with Adreno-tuned kernels, NEON, etc.) that no prebuilt
artifact could cover well.

- **`scripts/check_whisper.sh`** — the most involved of these scripts, because it does real work, not
  just a check:
  1. Initializes the submodule if missing.
  2. Asks `check_whisper_version.sh` for upstream's newest release tag. When that is another commit than
     the one checked out, it offers the upgrade: an interactive prompt in a terminal, just a log line in
     CI/Android Studio's non-interactive Gradle invocation. `--upgrade` takes it without a prompt. The
     tag is fetched only for an upgrade that is taken.
  3. Snapshots the current `.so` libraries as a rollback point.
  4. Builds the OpenCL import shim once per build tree, then configures + builds via CMake (hybrid
     CPU/OpenCL), targeting the pinned NDK `vox_android_ndk` resolves — see
     [Where the toolchain comes from](#where-the-toolchain-comes-from).
  5. Verifies that the resulting `libwhisper.so` exports a `Java_com_whispercpp_whisper_*` function, the
     kind the app calls, before deploying it to `jniLibs/arm64-v8a/`.

  From step 2 on, a run that ends with an error **automatically rolls back** what it changed: it checks
  out the revision the submodule stood at and restores the `.so` files from the snapshot. When a part of
  that fails, it says so.
- **`scripts/publish_whisper_libs.sh`** (`./scripts/vox release publish-libs`) — publishes the `.so` files
  as a GitHub Release (DLC). A person runs it; no build does. Release builds exclude Whisper's native libs
  from the APK via AGP's `packaging.jniLibs.excludes`, and the app downloads them on demand.
- **`autoCompileWhisper`** Gradle task runs `check_whisper.sh`, as `./scripts/vox native whisper`, on
  every `preBuild` of `vox-commander`, unless `-PvoxSkipNativePrep` is given.
- **`.github/workflows/sync-whisper.yml`** — monthly scheduled: bumps the submodule pin to a newer
  stable tag, compiles it and opens a PR, with "build failed" in the title when it does not build —
  but deliberately **never** calls `publish_whisper_libs.sh` itself. Publishing the production DLC is a manual, human-reviewed step
  after the PR is merged, because CI can only verify "it compiles," never "it still transcribes
  correctly" — that needs an actual on-device sanity check.

### Two libraries, not six

`libwhisper.so` and `libomp.so` are the whole engine. The CMake build sets `BUILD_SHARED_LIBS OFF`,
so ggml is linked into `libwhisper.so`: it defines every ggml symbol it uses, requires none from
outside, and declares no `DT_NEEDED` on a ggml library. Its OpenCL backend is compiled in with the
Adreno-tuned kernels embedded in the binary; it declares no OpenCL `DT_NEEDED` — a static dlopen
shim resolves the device's vendor `libOpenCL.so` at first use (declared `uses-native-library` in
the manifest), and a device without a driver reports zero platforms and runs on the CPU.
`libomp.so` is its one non-platform dependency.

Both engine CMakeLists compile with `-ffile-prefix-map=<repo root>=.` and link with
`--build-id=none`, so no build-host path or per-build hash reaches the binary — ggml's
`GGML_ASSERT` bakes `__FILE__` into `.rodata`, which a strip does not remove. Both flags sit inside
the pinned CMakeLists, so changing them moves the release tag.

The list stands in `whisperLibs` (`vox-commander/build.gradle.kts`, for the packaging excludes and the
digests), in `WhisperEngineManager.WHISPER_LIBS` (for the download and the loader) and in `LIBS` of both
`publish_whisper_libs.sh` and `check_whisper_published.sh`. `scripts/tests/run.sh` holds these equal —
`LibWhisper` returns `false` when a named file is absent, so the loader and the published set have to
agree. `check_whisper.sh` names the same files for its rollback, outside that comparison.

### Addressing the runtime by its build pin

Exclusion is part of the build and always happens; publishing is a person running a script. An
address with no version in it therefore serves whatever was published last, rather than what the APK
was compiled against.

The release is named for the whisper build pin — `whisper-libs-<pin12>`, where the pin is
`scripts/whisper_build_pin.sh`: a git hash over the tree state of the whisper.cpp submodule
gitlink, `native-lib.cpp`, the whisper `CMakeLists.txt` and `opencl-shim/`, the inputs that
`scripts/lib/build_pin.sh` lists. The build records the pin into the APK, the app derives its download
address from it, and `publish_whisper_libs.sh` writes to the same name, so an install asks for the
build its APK expects. The pin can move without a release: an install then asks for one that does not
exist and gets nothing. `./scripts/vox check whisper-published` asks whether that release exists, and
every Commander release runs it before publishing, in `reusable-release.yml`.

Scoped to the build pin rather than to the app version so several app versions share one whisper
build. The publish script deletes no release, so the address an installed APK carries keeps resolving.
It does replace an asset whose digest differs from the local library, and an APK that recorded the
replaced digest refuses the new bytes.

A debug build that finds no compiled libraries on disk when Gradle configures it records no pin, and
asks for the shared `whisper-libs` tag. The library directory is shared across builds; a `.whisper-commit` marker records the
pin its contents came from, and the next download first deletes contents whose marker names another pin.
Libraries whose marker matches, or that have none, are adopted when they match the recorded digests
rather than downloaded again.

### Verifying what is downloaded

`recordWhisperDigests` writes an `assets/whisper-libs.sha256` asset recording what the published
`whisper-libs-<pin12>` release serves, read from GitHub's per-asset digest metadata — not a hash of
the locally compiled libraries, because whisper.cpp does not build reproducibly across toolchains and
what an install downloads is the published set, whichever machine built this APK. When no release
exists for the pin (a checkout mid-bump), the local build is hashed as a fallback and the release
workflow refuses to publish in that state; it also compares the APK's recorded digests against the
release's before publishing. The digests sit inside the APK where its signature covers them — a
digest served at runtime from the release the library came from would prove nothing. `WhisperEngineManager` downloads to `.tmp`, checks
the digest, and renames only on a match, which also stops an interrupted transfer leaving a truncated
`.so` that `areLibsDownloaded()` counts as present. A file with no recorded digest is logged and
accepted; a mismatch fails the download.

### Excluding onnxruntime/Vosk/sherpa-onnx (`minimal` mode only)

`libonnxruntime.so`, `libvosk.so` and `libsherpa-onnx-jni.so` leave the release APK
**only in `minimal` mode**, which is not the default — see `voxDlc` in
[BUILD_AND_RELEASE.md](BUILD_AND_RELEASE.md#how-much-ships-inside-the-apk-voxdlc), which also has the
sizes. The default, `full`, keeps all three (plus libllama.so) inside the APK, and the app downloads
none of them; `minimal` fetches the three on the splash, and libllama.so when a llama.cpp model
loads. A debug build leaves none of them out in either mode, and reports `full`.

Unlike Whisper, which a user turns on, these are mandatory libraries the app cannot function without:
in `minimal` the splash screen fetches them when they are missing, with no user involvement. Excluding them
defers nothing and turns one install into an install plus a mandatory download that can fail offline.
That asymmetry is why `full` is the default.

These are excluded by AGP's `packaging.jniLibs.excludes`, the same mechanism as Whisper, applied per
variant through `androidComponents.onVariants` in `vox-commander/build.gradle.kts`.

`libsherpa-onnx-c-api.so` and `libsherpa-onnx-cxx-api.so` are excluded from every release, in both modes,
and never uploaded/downloaded: `libsherpa-onnx-jni.so` is the one the Java bindings load, and it only
needs `libonnxruntime.so` externally, making the other two genuinely unused dead weight.

A `minimal` release leaves the libraries that `dlcLibs` lists in the app's build file out of the APK and
the bundle, so they are staged for upload by `collectDlcLibs`, a task that the plugin
`voxapps.dlc-libs` (`build-logic/`) gives Commander and
Vision. In a `minimal` release it runs before the APK is packed, puts the libraries into the app's
`build/dlc-libs/` and their digests into the APK. Commander's copies them out of the resolved
dependencies (an `android-jni` artifact view of `releaseRuntimeClasspath`). Two artifacts provide a
`libonnxruntime.so` — sherpa-onnx's own and onnxruntime-android's, different binaries rather than two
copies of one — so the task selects by artifact, not by file name, and fails if the choice is ever
ambiguous.

#### Where the packaging rules live

What a variant leaves out is configured through `androidComponents.onVariants`, never in a `buildTypes`
block. A `packaging {}` written inside a build type is not scoped to that build type — AGP applies it
to every variant, so a release-only exclusion also strips the library out of debug builds, and a
debug-only `pickFirst` reaches the release variant, where a `pickFirst` for a path overrides an
`exclude` for the same path. What holds for every variant stands in Commander's android-level
`packaging.jniLibs` block: `useLegacyPackaging`, and excludes for ABIs the app does not ship.

Both apps follow this. Commander's debug variant needs a `pickFirst` for `libonnxruntime.so`, since
two artifacts provide that path, and `full` release builds need the same; `minimal` release builds
exclude the path outright, which drops both copies and makes the `pickFirst` unnecessary.

Vision excludes onnxruntime + OpenCV (the same mandatory-not-user-facing category as Commander's,
above) the same way. Its `collectDlcLibs` stages them from `vox-vision/src/main/jniLibs/arm64-v8a/`,
where `scripts/build_opencv_android.sh` puts them.

Vision's debug build keeps every library; its release leaves out in `minimal` those that `dlcLibs` lists
in `vox-vision/build.gradle.kts`, and keeps them in `full`.

---

## Pattern B: llama.cpp (vendored unmodified, compiled at build time)

The on-device LLM runtime behind `LocalLlmInterpreter`. Same shape as Whisper.cpp in every
mechanism, differing only where the engine genuinely differs:

- **Submodule:** `vox-commander/src/main/cpp/llama.cpp` (ggml-org/llama.cpp, pinned by commit,
  vendored unmodified — no `patches/`).
- **Build:** `scripts/check_llama.sh` via `autoCompileLlama` (preBuild, skipped by
  `-PvoxSkipNativePrep`). A CMake project of its own at `src/main/cpp/llama-build/` — not an
  `add_subdirectory` in whisper's CMakeLists, because both submodules vendor ggml under identical
  target names and one configure holding both would collide. Flags: `GGML_OPENCL ON` with
  `GGML_OPENCL_USE_ADRENO_KERNELS ON` and `GGML_OPENCL_EMBED_KERNELS ON` (hybrid CPU+OpenCL in the
  one library, kernels embedded so there is nothing to stage beside it; the backend share is chosen
  per model load via `n_gpu_layers`), `GGML_VULKAN OFF`, `GGML_OPENMP OFF` (llama's own threadpool;
  no libomp dependency), `BUILD_SHARED_LIBS OFF` (static ggml), `LLAMA_BUILD_COMMON ON`
  (grammar/chat-template helpers). `CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER` lets kernel embedding
  find the host python3 while everything else cross-compiles. Two `-D` inputs arrive from
  `check_llama.sh`: `OpenCL_INCLUDE_DIR` (the `vendor/OpenCL-Headers` submodule) and
  `OpenCL_LIBRARY` (the static dlopen shim, built from `src/main/cpp/opencl-shim/` once per build
  tree — an import library only, never deployed).
- **One library.** `libllama.so` defines every ggml symbol it uses, exports only
  its `Java_com_voxapps_llamacpp_*` JNI surface (`--exclude-libs,ALL` plus hidden visibility), and
  declares no non-platform `DT_NEEDED` — its OpenCL backend resolves the vendor `libOpenCL.so` by
  dlopen at first use, and the library carries no OpenCL `DT_NEEDED` at all. The pairing gate fails a
  library that needs one which is neither among the libraries it checks nor in the platform set of
  `scripts/check_native_pairing.py`. `libOpenCL.so` stands in that set, so a `DT_NEEDED` on it does
  not fail the gate by itself. The OpenCL functions that such a library calls do, as symbols that
  nothing defines, but only where the gate finds an NDK.
- **Distribution:** packaged inside every `full` (default) release APK, whose app never downloads it:
  when the packed one does not load, the app logs that and llama.cpp stays off. A `minimal` release
  excludes it by `androidComponents.onVariants`, and `LlamaEngineManager` fetches it when a llama.cpp
  model loads, never over a metered connection. The release is `llama-libs-<pin12>`, published by hand
  (`scripts/publish_llama_libs.sh`, `./scripts/vox release publish-llama-libs`), and a download is
  verified against `assets/llama-libs.sha256`, which `recordLlamaDigests` records into a `minimal`
  release APK alone.
- **The address is a build fingerprint, not the submodule commit.** The pin is
  `scripts/llama_build_pin.sh`: a git hash over the tree state of the llama.cpp submodule gitlink,
  `vox-commander/src/main/cpp/llama_jni.cpp`, `vox-commander/src/main/cpp/llama-build/` and
  `vox-commander/src/main/cpp/opencl-shim/`, the tag taking its first 12 hex digits. `libllama.so`'s
  bytes come from the submodule *and* the JNI bridge *and* the CMake config, so the address must move
  when any of them does. The publish script replaces an asset whose digest differs, so under a pin over
  the submodule alone a changed bridge or build config would replace the library that the installed APKs
  of that tag expect. One script owns the computation; `publish_llama_libs.sh`,
  `check_llama_published.sh`, `recordLlamaDigests` (as `vox native llama-pin`) and
  `scripts/tests/run.sh` all consume it, so no two of them can derive different addresses for the same
  tree. Whisper's tag follows its own build fingerprint the same way
  (`scripts/whisper_build_pin.sh`: submodule + `native-lib.cpp` + `CMakeLists.txt` +
  `opencl-shim/`).
- **Gate:** `./scripts/vox check llama-published` — the release named by the pin must exist and
  hold `libllama.so`; it stands in `reusable-release.yml` beside the whisper gate and runs for a `minimal`
  release alone, negative-testable via `VOX_LLAMA_PIN`.
- **Sync:** `sync-llama.yml` (monthly) proposes upstream `b<number>` release-tag bumps as PRs, with
  "build failed" in the title when one does not build; it compiles and runs unit tests but never
  publishes — publishing follows a human checking intent parsing on a device.
- **The list exists in pinned copies** — `LlamaEngineManager.LLAMA_LIBS`, `llamaLibs` in
  build.gradle.kts, `LIBS` in the publish script, `LIBS` in the gate script — held equal by
  `scripts/tests/run.sh`, the same net whisper's list sits in. `LibLlama.LLAMA_LIBS`, which the loader
  walks, is a copy outside that net.

## Pattern B: OpenWakeWord (vendored + patched)

Full detail already lives in
[`docs/TECHNICAL_DOCUMENTATION.md` §2 "OpenWakeWord Fork & Sync"](TECHNICAL_DOCUMENTATION.md#openwakeword-fork--sync) —
summarized here for completeness alongside its siblings:

| Path | Role |
|---|---|
| `vendor/openwakeword-android-kt` | Git submodule — pristine upstream source at a pinned tag. Reference only, never compiled directly. |
| `core/wakeword/` | Local Gradle module — vendored + patched copy of upstream's `:wakeword` module, compiled into `vox-commander`. |
| `core/wakeword/src/main/kotlin/.../audio/AudioRecorder.kt` | Patched by `0001` — an RMS silence gate, layered with an adaptive noise-floor margin (`:core:audio`'s `AdaptiveNoiseGate`, also shared by the Vosk engine). |
| `core/wakeword/src/main/kotlin/.../WakeWordEngine.kt` | Patched by `0002` — forwards the gate params through to `AudioRecorder`. |
| `core/wakeword/src/main/kotlin/.../audio/AudioProcessor.kt` | Patched by `0003` — logs a prediction score only above 0.05 (near misses, not a line per inference) and formats it with `Locale.US`. |
| `core/wakeword/src/main/kotlin/.../ParallelWakeWordEngine.kt` | Patched by `0004` — two comments, on the worker limit and on the window step. Its code is upstream's. |
| `core/wakeword/patches/*.patch` | The patches as real unified diffs — regenerate them all with `./scripts/vox patches regen wakeword`. |
| `core/wakeword/NOTICE` / `LICENSE` | Apache-2.0 attribution chain. |

- **`scripts/check_openwakeword_version.sh`** — non-destructive dry-run: is a newer upstream tag
  available, and would each stored patch still apply to it? It merges the patches with the new
  version in a scratch repository, as a sync does, and says of each that it applies, would conflict,
  and in which files, or cannot be applied. Whether there is a newer tag it answers without the
  submodule too; the merge needs it.
- **`autoCheckOpenWakeWord`** Gradle task — runnable on demand, **not** wired into `preBuild`: the
  check goes to the network, and in `preBuild` it would make a build behave differently offline.
- **`.github/workflows/sync-openwakeword.yml`** — weekly: bumps the submodule, re-vendors the whole of
  `core/wakeword/src/main`, merges every stored patch in and, when all of them apply cleanly,
  regenerates them, compiles the module and Commander, and runs Commander's unit tests. It opens a PR
  in each case: ready to review when that passes, with "build failed" in the title when it does not,
  and for a manual merge when a patch does not apply cleanly. The PR names each file that upstream
  added or removed. When every patch applied cleanly it also names each one that upstream has taken
  over, which a person deletes before the merge. It never auto-merges.

---

## Pattern B: OpenCV (vendored unmodified, compiled at build time)

`vendor/opencv` is a **git submodule** pointing at `opencv/opencv` directly, pinned to a release tag,
used unmodified. It is built here because the prebuilt native library of the Maven artifact
`com.quickbirdstudios:opencv` fails to `dlopen` on modern Android (missing Bionic libc symbol
`__sfp_handle_exceptions`).

- **`scripts/build_opencv_android.sh`** — invokes CMake directly (not OpenCV's own
  `platforms/android/build_sdk.py` wrapper, which has build-list restrictions that conflict with the
  combined-module path `--shared` builds take). Mirrors the approach
  [MakeACopy](https://github.com/egdels/makeacopy) uses for the same PaddleOCR-on-Android problem:
  - Builds `core`, `imgproc` and `imgcodecs`, with `geometry` and `flann`, which `imgproc` needs.
    What OCR does not need — video, ML, DNN, highgui, stitching, etc. — is `OFF`. `features` and
    `stereo` are built too: the Java bindings link every enabled module that has a Java API, and no
    flag of the script disables those two.
  - Two-step build: `gen_opencv_java_source` first (JNI codegen), then the rest.
  - Tolerates OpenCV's own bundled internal Gradle sub-project failing (a Kotlin/JDK toolchain
    mismatch unrelated to what's actually needed) — the real native library and Java bindings are
    produced by plain Ninja targets *before* that sub-project even runs, and are verified explicitly
    afterward regardless of that sub-project's outcome.
  - Copies `libopencv_java5.so` (the `.so` name carries OpenCV's major version — this is what
    ppocr-sdk's patch `0004` loads) + the per-module shared libs it dynamically links against
    (required in `jniLibs` since `BUILD_SHARED_LIBS=ON` doesn't statically link them in) into
    `vendor/ppocr-sdk/opencv/libs/arm64-v8a/`, stripped via `llvm-strip`, and into
    `vox-vision/src/main/jniLibs/arm64-v8a/`, where `collectDlcLibs` takes them from. Each run also
    copies the pinned `libonnxruntime.so` there, out of Gradle's cache. With no AAR of that version in
    the cache it leaves none there and prints a warning: run a build that resolves the dependencies of
    `vendor/ppocr-sdk`, then the script again.
  - Copies the generated Java bindings source into `vendor/ppocr-sdk/opencv/java/` — including a
    second copy step for `org.opencv.android.{Utils,OpenCVLoader,StaticHelper,FpsMeter}` (generated
    into a separate `gen/android` tree, not `gen/java`), deliberately excluding
    `JavaCameraView`/`CameraBridgeViewBase`/`CameraActivity` (need an app module's `R`/`BuildConfig` for
    camera-preview UI Vision doesn't use — Vision captures via CameraX instead).
  - Idempotent **and version-aware**: a build stamps its output with the commit of `vendor/opencv`,
    the digest of this script and the NDK version (`vendor/ppocr-sdk/opencv/.built-commit`), and lists
    the files it left (`.built-files`). A rebuild is skipped only when the stamp equals the one that
    `./scripts/vox native opencv-stamp` prints and every listed file is there. Without the submodule
    checked out nothing can be rebuilt, so a whole output is used whatever its stamp says.
- **`autoCompileOpenCv`** Gradle task (`vendor/ppocr-sdk/build.gradle.kts`) runs this on `preBuild`.
- **`vendor/ppocr-sdk/opencv/`** is the build's output directory — **gitignored** (it's regenerated,
  not source this repo maintains).
- **`.github/workflows/sync-opencv.yml`** — weekly: bumps the submodule to the latest upstream tag and
  confirms it still builds (compiling `vendor/ppocr-sdk` for real runs `autoCompileOpenCv`, since
  ppocr-sdk's Kotlin source directly imports the generated `org.opencv.*` bindings), opening a PR —
  ready to review if it compiles, flagged if it doesn't. No patch involved (OpenCV is vendored
  unmodified), so there's no "conflict" outcome here, unlike OpenWakeWord/ppocr-sdk's sync workflows —
  just compiles or doesn't.

---

## Pattern B: PaddleOCR ppocr-sdk (vendored + patched)

`vendor/ppocr-sdk` vendors PaddleOCR's Android SDK (`deploy/ppocr-android/ppocr-sdk`) — the same
"pristine-submodule + vendored-patched-module" split as OpenWakeWord:

| Path | Role |
|---|---|
| `vendor/paddleocr-upstream` | Git submodule — pristine upstream source at the commit that the vendored copy is patched from; `sync-ppocr-sdk.yml` proposes a newer one weekly and re-vendors the copy with it. **Sparse-checked-out** to just `deploy/ppocr-android/ppocr-sdk`, since PaddleOCR itself is a large monorepo we otherwise have no use for: `git submodule update --init --depth 1 vendor/paddleocr-upstream`, then `git -C vendor/paddleocr-upstream sparse-checkout set deploy/ppocr-android/ppocr-sdk`. Reference only, never compiled directly. |
| `vendor/ppocr-sdk/src/...` | Local Gradle module — vendored + patched copy, compiled into `vox-vision`. |
| `vendor/ppocr-sdk/patches/*.patch` | The patches as real unified diffs — regenerate with `./scripts/vox patches regen ppocr-sdk`. |
| `vendor/ppocr-sdk/NOTICE` | Apache-2.0 attribution + provenance, and what each patch is for. |
| `vendor/ppocr-sdk/opencv/` | *Not* part of this vendoring — OpenCV's build output, see the section above. Gitignored separately. |

**The patches:**

| Patch | Files | Why |
|---|---|---|
| `0001-load-models-from-bytes` | `ORTSessionManager`, `ModelConfig`, `OCREngine`, `PaddleOCR` | Upstream only ever reads model/config files from `context.assets`. Vision downloads its OCR models at runtime into app-internal storage, so this adds purely-additive overloads (`loadModels(ByteArray, ByteArray)`, `ModelConfig.parse(String, sourceLabel)`, `OCREngine`'s `detModelBytes`/`recModelBytes`/`recConfigContent`, `PaddleOCR.create(..., detModelFile, recModelFile, recConfigFile)`). Every original asset-path method still works. |
| `0002-opencv5-geometry-api` | `DBPostProcessor`, `QuadTextCrop` | Upstream targets OpenCV 4.x, where `minAreaRect` and `getPerspectiveTransform` live on `Imgproc`. OpenCV 5.0 moved both to `org.opencv.geometry.Geometry`. |
| `0003-imageutils-manual-resize` | `ImageUtils` | `Imgproc.resize` of the `libopencv_imgproc.so` built here can read out of bounds and end the process. `ImageUtils` copies the nearest source pixel by hand instead, where upstream interpolates. |
| `0004-opencv5-library-name` | `OpenCVUtils` | `System.loadLibrary("opencv_java5")`, not `opencv_java4`. |

All but `0001` exist only because we build OpenCV ourselves. A build fails without `0001`, whose
`PaddleOCR.create` overload Vision calls, and without `0002`. It passes without `0003`, which would
ship as an intermittent native crash, and without `0004`, whose `OpenCVUtils.init` would then ask for
a library that is not there (Vision does not call it: its splash loads the library) — which is why
the invariant below is checked rather than assumed.

- **`./scripts/vox patches regen ppocr-sdk`** — regenerates every patch from the current state of
  `vendor/ppocr-sdk/` vs. the pinned `vendor/paddleocr-upstream` submodule; sanity-checks each by
  re-applying it to a copy of the pristine files and confirming it reproduces the current patched
  source byte-for-byte. Which files a patch covers is read out of the patch (`vox_patch_files` in
  `scripts/lib/patches.sh`), so adding a patch to the folder is the whole of adding a patch.
- **`scripts/check_ppocr_sdk_version.sh`** — non-destructive dry-run: has upstream's default branch
  moved past the pinned commit, and would each stored patch still apply to the newer tree? The patches
  are merged in a scratch repository, as OpenWakeWord's are. Reported per patch, so a conflict names
  the one that needs attention.

**Not upstream's tip.** This is the only sync that follows a default branch rather than a tag, so
nobody upstream ever decides a commit is ready — `scripts/check_ppocr_sdk_version.sh` imposes that wait
itself and takes the newest commit **at least `STALENESS_FLOOR_DAYS` (7) old**. A bad or hostile
commit is usually reverted upstream well inside a week, and being seven days behind an OCR SDK costs
nothing. The PR also names any file upstream **added or removed**, because a re-vendor is a wholesale
copy of someone else's tree reviewed by a human reading a diff, and an added file is what that reading
is least likely to catch.

- **`.github/workflows/sync-ppocr-sdk.yml`** — weekly (Friday): re-clones `vendor/paddleocr-upstream`
  sparse + shallow at that eligible commit, re-vendors the whole of `vendor/ppocr-sdk/src/main` from
  it, merges every patch in `patches/` in name order, and if they all apply cleanly, regenerates them
  and compiles the module and Vision. It opens a PR in each case: ready to review when that compiles,
  with "build failed" in the title when it does not, and for a manual merge when a patch does not
  apply cleanly. Any patch failing marks the whole step conflicted — a partly patched tree isn't
  something to hand to a build and call clean. When every patch applied cleanly, the PR names each one
  that upstream has taken over, which a person deletes before the merge. It never auto-merges. Unlike
  OpenWakeWord, whose sync
  follows upstream's `vX.Y.Z` tags, PaddleOCR has no relevant release tags for this path, so upstream
  is tracked by comparing raw commit SHAs on its default branch. The compile-check step also builds
  OpenCV from source first (via `autoCompileOpenCv`) since `vendor/ppocr-sdk`'s Kotlin source directly
  imports its generated `org.opencv.*` bindings — a heavier step than OpenWakeWord's self-contained
  module needs.

---

## Common conventions

Across Pattern B dependencies:

- **A patched fork's submodule = pristine reference only.** `vendor/openwakeword-android-kt` and
  `vendor/paddleocr-upstream` are never built from directly — they exist purely so a local patch can
  be a real, `git apply`-able diff instead of an "informational" text file with nothing to verify it
  against. `vendor/makeacopy-upstream` is a reference too, for a port that has no patch. The build
  compiles directly from the other submodules: whisper.cpp, llama.cpp and `vendor/opencv`, the first
  two against the headers of `vendor/OpenCL-Headers`.
- **The actual vendored module's source is committed to this repo**, already patched. This is
  intentional, not something to "clean up" — it's the buildable artifact. Only the *submodule*
  appears in `git status` as a single gitlink line; the vendored module's own files show up like any
  other tracked source (because they are).
- **Naming**: `scripts/check_<name>_version.sh` (dry-run, non-destructive, safe to run anytime),
  `scripts/regen_<name>_patch.sh` (regenerates the stored patches — run it when you've intentionally
  changed one; a sync runs it once every patch has applied cleanly),
  `.github/workflows/sync-<name>.yml` (the scheduled job that does the real work: re-vendor + re-apply +
  build/test + open a PR).

  **Nothing auto-merges.** A green build is a weak claim for these dependencies — no unit test loads
  a native model, so it says Vosk's API still resolves rather than that recognition still works, and
  NewPipeExtractor breaks when YouTube changes its page structure, which a compile cannot see at
  all.
- **NOTICE** file per vendored module: upstream attribution, the submodule that holds the pristine
  source, what the local patches do and why (for `vendor/docquad-sdk`, a port without patches, what
  was ported), and pointers to the check script and, for the forks, the regen script.
- **One patch per concern, never one combined patch.** A patch that git refuses is refused whole, so in
  a monolith one hunk that does not fit can drop *every* adaptation, including ones unrelated to it.
  Separate patches also let the check scripts name which one needs attention, and let a patch be
  deleted on its own when upstream absorbs it.

### Where the toolchain comes from

`scripts/lib/common.sh` resolves it rather than assuming a location, because these scripts run on a
developer's machine as much as on a runner — `vox-commander`'s `preBuild` calls `check_whisper.sh` in
every build that does not pass `-PvoxSkipNativePrep`:

| resolver | order |
|---|---|
| `vox_android_sdk` | `ANDROID_HOME`, `ANDROID_SDK_ROOT`, then the macOS, Linux and Windows defaults |
| `vox_android_ndk` | `VOX_NDK`, then the **pinned** version wherever it is found: `ANDROID_NDK_HOME`/`ANDROID_NDK_ROOT` when they point at it, then `$SDK/ndk/<pinned>` |
| `vox_ndk_version` | the `ndk` entry in `gradle/libs.versions.toml` — one place, read by the scripts and by the convention plugin `voxapps.android`, which sets it as the `ndkVersion` of every Android module. `./scripts/vox native ndk-pin` prints it for the workflows |
| `vox_sha256` | coreutils or macOS |

**One NDK builds every native library in this repo, named once.** The version is pinned in
`gradle/libs.versions.toml` and the pin outranks whatever the machine advertises: an ambient
`ANDROID_NDK_HOME` is accepted only when it happens to *be* the pinned one. Resolving to whichever NDK
sorts newest makes the same commit produce different binaries on a laptop and on a runner, and a
native library that changes without its source changing makes every comparison — a hash, a size, a
bisect — meaningless. `VOX_NDK` overrides everything, for a machine that keeps its toolchain
somewhere the resolver would not look.

With no pin set the resolver takes the first of these that is there: `ANDROID_NDK_HOME`,
`ANDROID_NDK_ROOT`, the newest NDK under the SDK, the SDK's `ndk-bundle`. A Gradle build needs the pin
all the same: `voxapps.android` fails without it.

`vox_android_ndk` follows symlinks: a runner's SDK can be assembled from them.

Build hosts: macOS and Linux directly, Windows through WSL — the scripts are bash.

### Sync schedule

One bot per day, not five at once. Sharing a slot would put five jobs on runners together —
`sync-opencv` building OpenCV from source, `sync-ppocr-sdk` building OpenCV *and* compiling Vision,
`sync-openwakeword` compiling Commander — and, since nothing auto-merges, produce up to five PRs in
one morning, each triggering its own CI run.

| Day (06:00 UTC) | Bot |
|---|---|
| Monday | `sync-vosk` |
| Tuesday | `sync-newpipe-extractor` |
| Wednesday | `sync-openwakeword` |
| Thursday | `sync-opencv` |
| Friday | `sync-ppocr-sdk` |
| 2nd of the month, 09:00 | `sync-whisper` |
| 3rd of the month, 09:00 | `sync-llama` |

Each has a `concurrency` group with `cancel-in-progress: false`, so a hung native build cannot be
lapped by the next run pushing the same branch, and an in-flight run is never killed mid-push.

**A closed PR stays closed.** Dedup asks for a PR on that branch in *any* state, not just open ones:
closing one without merging declines that upstream version, and a dedup on open PRs alone would
propose it again on every run. A dispatch with `force` proposes it again all the same: it replaces the
branch, which closes an open PR of it.

Not every dependency has a sync workflow; the last column of the [table](#at-a-glance) says which do.
`vendor/docquad-sdk` has the check alone (`./scripts/vox check docquad`), since a person has to port
what changed upstream. Dependabot proposes a newer LiteRT-LM and a newer sherpa-onnx, and ignores
onnxruntime-android. Nothing watches `vendor/OpenCL-Headers`.

### Applying: three-way, so a near miss is not a total loss

Patches are generated with `git diff --no-index` (`scripts/lib/patches.sh`), which records the `index`
lines a three-way merge needs, and applied with `git apply --3way` after writing each pristine file
into the object database so the merge base resolves. An upstream release that moves lines near an
adaptation then merges; a genuine collision arrives as conflict markers for a person to resolve in
the PR.

Conflicts are told from refusals by looking for unmerged paths, not by the exit code — `git apply
--3way` returns 1 when it leaves markers behind, as it does when it refuses the patch.

### The invariant: vendored source == upstream + patches

`./scripts/vox patches verify` (scripts/verify_vendored_patches.sh) rebuilds `src/main` of each fork from
its upstream, as the submodule has it checked out, plus every patch in `patches/`, and compares the
result with the working tree. Anything left over is a local edit no patch records. What lies beside
`src/main`, such as `build.gradle.kts` and `NOTICE`, is not compared. Run it after touching a vendored
source tree; the `scripts` job of `ci.yml` runs it through `./scripts/vox test`, on every push to main
and every pull request against main.

```
./scripts/vox patches verify              # both forks
./scripts/vox patches verify wakeword     # one of them
```

An edit recorded by no patch is discarded at the next re-vendor, and losing one need not fail a
build — some adaptations surface only at runtime, as an intermittent native crash — which is why the
invariant is checked rather than assumed.

If the check fails and the change was deliberate, capture it: `./scripts/vox patches regen <module>`
takes it into the patch that names the file, and with `--new <name>` the changes in files that no patch
names go into a new patch.

## Native libraries at runtime (`:core:nativelibs`)

Separate from the build-time dependencies above: these are libraries the apps *load*, from inside
the APK or from a GitHub release of this repository.

`:core:nativelibs` holds the one implementation both apps use: per-file retries, atomic `.tmp`
writes, version-scoped directories, and a hard failure on a missing library. Each app declares an
object over it:

```kotlin
object NativeLibManager : NativeLibs(
    tagPrefix = "vision",
    versionName = BuildConfig.VERSION_NAME,
    libs = listOf("libonnxruntime.so", ...),   // in load order — System.load() needs deps first
    bundled = BuildConfig.DLC_MODE == "full"
)
```

`bundled` comes from the build (see `voxDlc` in `BUILD_AND_RELEASE.md`) rather than from probing the
filesystem — probing would turn a packaging bug into a silent download. Commander's
`LlamaEngineManager`, which has a download of its own, takes the answer from there.

#### Loading: ask the linker, never the filesystem

`loadAll` calls `System.loadLibrary` first, and in a build that downloads it falls back to
`System.load` of the fetched copy. It must not decide "is this inside the APK?" by looking for the
file, because whether a bundled library exists *as a file* under `nativeLibraryDir` depends on how the
APK was packaged:

| App | `extractNativeLibs` | Bundled libs on disk? |
|---|---|---|
| Commander | `true` (`useLegacyPackaging = true`) | Yes, unpacked into `nativeLibraryDir` |
| Vision | `false` (AGP's default) | **No** — mapped straight out of the APK |

An `exists()` check therefore reports "missing" for a library that is present and perfectly loadable —
for Vision, every bundled library it has. Two further rules apply:

- **A load at startup is non-fatal.** `loadAll` throws on a missing library on purpose — a missing
  library otherwise resurfaces as an `UnsatisfiedLinkError` somewhere unrelated — and a throw out of
  `Application.onCreate` ends the app before any UI exists, so the splash that would download the
  libraries never runs. Commander calls it there inside a `runCatching`, for the libraries that are on
  the device already; Vision leaves it to the splash. The splash (`NativeLibs.init`) owns fetching,
  loading and reporting.
- **Downloaded libraries are dropped to read-only before loading.** Android warns on every load of a
  writable file — *"This will throw on a future Android version"* — because executable code the
  process can still rewrite is the pattern being closed off. The loaders of Whisper and llama.cpp do
  the same, and it matters most for Whisper: a release downloads its libraries in **both** DLC modes,
  so the default release is on that path whenever anyone uses Whisper STT.

#### What arrives is checked against what was built

In a `minimal` release `collectDlcLibs` of Commander and of Vision writes a `sha256` for each staged library
into the asset `dlc-libs.sha256`, which is packaged into the APK and therefore covered by its signature.
`NativeLibs` verifies a downloaded file against that record before the `.tmp` rename that publishes
it, so a library failing the check never becomes one the app loads. A mismatch counts as a failed
attempt rather than a hard stop — a truncated transfer fails the same way and is worth retrying.

The digest cannot come from the same release as the library: whoever can substitute one can
substitute the other. The trust anchor is the signed APK, the same reasoning that puts model hashes
inside a signed schema.

A `full` build records no `dlc-libs.sha256` and no digest of `libllama.so`: these libraries are in the
APK, and the app downloads none of them, not even when a packed one does not load. That is an error on
the splash, or for `libllama.so` an engine that stays off, with the linker's reason in the log. The app
does not fall back on a copy that a `minimal` build has downloaded on the same device either. It removes
the folders of these downloads: `native_libs*` once its own libraries are loaded, `llama_libs` when a
llama.cpp model loads.

In a build that downloads, a library with no recorded digest downloads unverified.

#### Where the downloads come from

The code builds each URL on this repository — of the DLC libraries, the Whisper and llama.cpp runtimes
and the schema repository — from `VoxRepo` in `:core:identity`. JSON writes the address out in full:
`remote-schemas/commander/models.json` and `remote-schemas/commander/search_definitions.json`, which
every build copies over the ones in Commander's assets, and Vision's
`vox-vision/src/main/assets/ocr_models.json`. In the apps, renaming the project, or pointing a fork
elsewhere, changes `VoxRepo` and those three; the two under `remote-schemas/` are then signed anew
(`./scripts/vox schemas sign`).

`VoxRepo.LEGACY_URL` carries the second URL this repository answers on, `…/VoxCommander`. It exists
solely so an install that persisted that URL counts as following this repository rather than a fork
(see `SchemaSignature.isDefaultRepo`); no URL is ever built from it.

Which libraries, and whether they are optional (their sizes, and what each mode leaves out of a release,
are in [`BUILD_AND_RELEASE.md`](BUILD_AND_RELEASE.md#how-much-ships-inside-the-apk-voxdlc)):

| App | Libraries | Optional? |
|---|---|---|
| Commander | onnxruntime, vosk, sherpa-onnx | **No.** onnxruntime backs OpenWakeWord, vosk the Vosk engines, sherpa Piper, and the splash goes on only when all three are loaded. |
| Commander | whisper (libwhisper.so + libomp.so, ggml and the OpenCL backend linked in with embedded Adreno kernels) | **Yes** — only with Whisper STT; GPU use is the per-engine opt-in toggle. A release leaves it out in both modes and fetches it on demand; a debug build packs it. |
| Commander | llama.cpp (libllama.so, same backend construction) | Inside the APK in `full`, and never downloaded; in `minimal`, fetched from its `llama-libs-<pin12>` release when a llama.cpp model loads — the pin a hash over the submodule, JNI bridge, CMake config and OpenCL shim (`scripts/lib/build_pin.sh`). |
| Vision | onnxruntime + the OpenCV set | **No.** Vision is an OCR app and these are what OCR needs. |

## Do the native libraries satisfy each other?

    ./scripts/vox check pairing <apk> [--with-libs <dir>]

Gradle resolves coordinates. It has nothing to say about a library that arrives as a *file* inside
another artifact, which is how `libonnxruntime.so` reaches Commander twice — so a consumer compiled
against one build can be packaged beside a different provider with no conflict to resolve. The result
builds, installs, passes every test, and fails at `dlopen` the first time that feature is used.

`scripts/check_native_pairing.py` reads the ELF structures of every `.so` in an APK and reports:

| finding | read from |
|---|---|
| a required symbol version the packaged provider does not export | `.gnu.version_r` vs `.gnu.version_d` |
| a needed library neither packaged nor provided by Android | `DT_NEEDED` |
| strongly-undefined symbols nothing resolves | `.dynsym` |

The third covers the libraries that carry no version records at all — the whole OpenCV set, where
mixing builds would otherwise be invisible. Weak undefined symbols are excluded: tcmalloc hooks, gcov
stubs and newer-API libc entry points are meant to go unresolved.

Android's own exports come from the NDK sysroot stubs. Without an NDK the check still compares
versions and reports which mode it ran in, rather than treating platform symbols as missing.

`--with-libs` adds libraries that are not in the APK but will be present at run time. A `minimal` release
excludes its DLC libraries and downloads them at first launch, so the APK alone shows a bridge with
no runtime; the release workflows pass the staged directory so what is checked is what the device
will have.

Where it runs:

- `ci.yml`, after `assembleDebug` — every push to main and every pull request against main, all six apps
- `reusable-release.yml`, which each app's `release-*.yml` calls, between the build and the publish, ahead
  of the attestation
- `scripts/build_opencv_android.sh`, over the OpenCV libraries it has just built

---

## One entry point

Everything under `scripts/` is reachable through a single dispatcher, so a caller names a command
rather than a file. `./scripts/vox` on its own prints the full command set:

```
Usage: ./scripts/vox <flow> [command] [args...]

  check [name...]              Has anything upstream moved? (all, or named ones)
                                 vosk newpipe-extractor openwakeword opencv
                                 ppocr-sdk whisper llama docquad
  check pairing <apk...>       Do an APK's native libraries satisfy each other?
  check whisper-published      Does the published Whisper runtime match the pin?
  check llama-published        Does the published llama runtime match the pin?
  check smoke <apk> <app-id>   Does the APK survive a cold launch on the adb device?

  patches verify [module]      Assert a vendored fork is exactly upstream + its patches/
  patches regen <module>       Regenerate a fork's patches from its current source
                                 --new <name>  also record the changes in files that no
                                               patch names, as one new patch
                                 --section <file>  name there, for a PR's body, the patches
                                                   that have nothing left in them, and pass
  patches revendor <module>    Put upstream's source, as its submodule has it checked out,
                               in the place of a fork's, without our patches
                                 --section <file>  also write there, for a PR's body, which
                                                   files upstream has added or removed
  patches apply <module>       Apply a fork's patches to its re-vendored source, with a report
                                 modules: ppocr-sdk wakeword
                                 --rejects <dir>  also write there what did not apply

  sync build <dir> <args...>   Run gradlew with the arguments and print status=pass or
                               status=fail; <dir> gets the log and, after a failure, the
                               part of a PR's body that quotes its end

  release package              Build Commander's APK as published (stripped + signed)
  release sbom <app>           CycloneDX SBOM, including the vendored native sources
  release publish-libs         Publish whisper .so files as the DLC release
  release publish-llama-libs   Publish libllama.so as the pinned llama-libs release
  release publish-dlc-libs <commander|vision>
                               Upload the staged DLC .so files that the app's release lacks
  release readme               Regenerate the README release table
  release fdroid               Regenerate the F-Droid metadata under metadata/
  release state <tag>          Print the state of a release: published, draft or none

  native opencv                Build OpenCV from the pinned submodule
  native opencv-stamp          Print what a build of OpenCV would be made from now
  native whisper               Build whisper.cpp from the pinned submodule
  native llama                 Build llama.cpp from the pinned submodule
  native ndk-pin               Print the pinned NDK version; in a GitHub job, also
                               set NDK_VERSION to it for the steps that follow
  native whisper-pin           Print the build pin that names the whisper-libs release
  native llama-pin             Print the build pin that names the llama-libs release

  schemas validate             Validate the shipped schema JSON
  schemas parity               Is every schema entry an app ships also published?
  schemas sign                 Sign the schemas (needs the private key)
  schemas verify               Check the manifest signature and every hash
  schemas keygen [out.pem]     Create a signing keypair (once, ever)
                                 --replace-public-key  replace the committed public key
  schemas hash-models [engine] Download each model once and record its sha256

  test                         Test this machinery: the report contract, the
                               dispatcher, and the vendored invariant
```

The workflows and Gradle call it too, so splitting or renaming a script changes none of their calls.
A rename has to follow where a workflow watches a script by its file name: the `paths` filters of
`validate-schemas.yml` and `verify-schemas.yml`, and the key of the OpenCV cache in `ci.yml`.
The routes they call:

| Caller | Routes |
|---|---|
| `sync-*.yml` | `check <name> --report`, `sync build`; for a native build `native ndk-pin`; for the forks `patches revendor`, `patches apply`, `patches regen` |
| `reusable-release.yml` | `native ndk-pin`, `native whisper-pin`, `release state`, `release sbom`, `check smoke`, `check whisper-published`, `check llama-published`, `check pairing` |
| `ci.yml` | `test`, `native ndk-pin`, `check pairing` |
| `instrumented-tests.yml` | `native ndk-pin`, `native llama` |
| `validate-schemas.yml`, `verify-schemas.yml` | `schemas validate` and `schemas parity`, `schemas verify` |
| `update-readme-releases.yml`, `deploy-fdroid.yml` | `release readme`, `release fdroid` |
| Gradle | `native whisper`, `native llama`, `native opencv`, `native opencv-stamp`, `native whisper-pin`, `native llama-pin`, `check` |

Each script still runs correctly on its own — the dispatcher routes and documents, it never
initialises anything a child depends on. `scripts/lib/` holds what would otherwise be copied into
every script: colours and logging (`common.sh`), the key-directory resolution, and the `--report`
contract that lets one check answer both a person and a workflow.

### The automation has tests

The scripts under `scripts/` and the workflows they feed gate every release, and the contracts between them break
silently: a script that stops emitting its report, a workflow that stops reading it, a vendored fork
that drifts from its patches. Nothing about that surfaces in an Android build.

`./scripts/vox test` asserts those contracts, and CI runs it in a job of its own beside the Android
build:

- every check run with `--report` emits `key=value` on stdout and nothing else — a stray banner goes into
  `$GITHUB_OUTPUT` and fails the step with `Invalid format`
- every check always states `has_update` as `true`, `false` or `unknown`, including offline or with a
  submodule missing — answering nothing is how a bot retires unnoticed
- the dispatcher routes, and rejects nonsense
- each vendored fork equals upstream + patches, **and the verifier fails when it does not** —
  asserted by planting an unrecorded edit and restoring it
- the schemas match their signed manifest, and verification fails on an edited schema
- both engine CMakeLists force the OpenCL backend with Adreno kernels and Vulkan off, libllama.so's
  APK exclusion lives only inside the minimal-mode branch, the llama tag follows the build pin, and
  every downloadable model URL in `remote-schemas` declares a `sha256`

`shellcheck -x` runs over every shell script in the same job.
