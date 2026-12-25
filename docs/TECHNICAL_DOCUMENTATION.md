# VoxCommander — Technical Documentation

> Part of the **VoxApps** monorepo (module `:vox-commander`, `com.voxapps.commander`, source under `vox-commander/`). Sibling apps (e.g. `:vox-notes`) are fully independent products — the only cross-app link is the optional **Vox contract** (`:core:ipc`, a contracts-only library): a satellite app self-registers voice capabilities and Commander routes commands to it over a local JSON bus. See [§19 Vox Apps Ecosystem](#19-vox-apps-ecosystem-cross-app-contract). Sections 1 to 18 are about `:vox-commander`; the later ones take in the other apps, the `:core:*` modules they share and the release process.

## Table of Contents

1. [System Architecture](#1-system-architecture)
2. [Wake Word Detection](#2-wake-word-detection)
3. [Speech-to-Text (STT)](#3-speech-to-text-stt)
4. [Natural Language Understanding (NLU)](#4-natural-language-understanding-nlu)
5. [Intent Routing Pipeline](#5-intent-routing-pipeline)
6. [Intent Handlers](#6-intent-handlers)
7. [App Resolution & Aliases](#7-app-resolution--aliases)
8. [Media & Audio Integration](#8-media--audio-integration)
9. [Text-to-Speech (TTS)](#9-text-to-speech-tts)
10. [Search Providers](#10-search-providers)
11. [Settings & Preferences](#11-settings--preferences)
12. [UI Architecture](#12-ui-architecture)
13. [Model Management](#13-model-management)
14. [Memory Management](#14-memory-management)
15. [Return-to-Previous-App](#15-return-to-previous-app)
16. [External Voice Trigger](#16-external-voice-trigger)
17. [Dynamic JSON Configuration](#17-dynamic-json-configuration)
18. [Dependency Graph](#18-dependency-graph)
19. [Vox Apps Ecosystem (Cross-App Contract)](#19-vox-apps-ecosystem-cross-app-contract)
20. [Shared UI Modules (`:core:calendar`, `:core:apppicker`, `:core:design` color picker)](#20-shared-ui-modules-corecalendar-coreapppicker-coredesign-color-picker)
21. [Data Hygiene (`:core:datahygiene`)](#21-data-hygiene-coredatahygiene)
22. [Project Structure](#22-project-structure)
23. [Release Process & CI Automation](#23-release-process--ci-automation)
24. [Record Creation (`:core:recordflow`, `:core:suggestions`)](#24-record-creation-corerecordflow-coresuggestions)
25. [Document Reading (`:core:docread`)](#25-document-reading-coredocread)
26. [Where a Record Happened (`:core:location`)](#26-where-a-record-happened-corelocation)
27. [Backup (`:core:backup`), Sync Between Two Phones, and the Bridge to a PC (`:core:voxconnect`)](#27-backup-corebackup-sync-between-two-phones-and-the-bridge-to-a-pc-corevoxconnect)
28. [Home-Screen Widgets (`:core:widget`)](#28-home-screen-widgets-corewidget)

---

## 1. System Architecture

### Overview

VoxCommander is an on-device voice assistant for Android that follows a pipeline architecture:

```
Audio → Wake Word → STT → NLU → Intent Router → App Launch
```

### Process Model

- **`WakeWordService`** — Android foreground service (`FOREGROUND_SERVICE_TYPE_MICROPHONE`). Runs persistently, hosts the wake word engine and orchestrates the entire voice pipeline.
- **`VoxApplication`** — Application subclass. Initializes the registries at startup and releases the heavy native models on `TRIM_MEMORY` events (see [§14](#14-memory-management)).
- **`AppContainer`** — Dependency injection container. Builds the settings repository, the managers, the intent engines and the view models, and wires up the `IntentRouter` and `IntentDecisionMap`.

### Startup Flow

```
VoxApplication.onCreate()            (the :gpuprobe process gets a logger and nothing else)
  → AppContainer
    → SettingsRepository (DataStore + EncryptedPrefs) and its one-time migrations
    → AppRegistry.initFromCache() (cached JSON; without one the splash screen scans PackageManager)
    → SpotifyRemoteManager (set client ID; App Remote SDK, separate from the API integration below)
    → NewPipeExtractorHelper.warmUp() (if newpipe engine selected)
    → PipedSearchHelper.useNewPipe flag set
    → VoxSatelliteRegistry.refresh() (installed Vox apps)
  → RemoteModelRegistry (parse models.json and virtual_models.json)
  → NativeLibManager.loadAll() (what is on the device; the splash screen fetches the rest)
  → SearchProviderRegistry (parse search_definitions.json)
  → MediaServiceRegistry (parse media_services.json)
  → IntentCatalog (parse intents.json — before the splash screen's app scan, which probes against it)
  → ApiIntegrationRegistry (parse api_integrations.json — declarative per-service API defs)
  → OAuth2Manager (init + load Spotify's persisted tokens)
  → in the background:
    → reconcileDownloadedModels() (clear stale on-device flags vs disk)
    → warm-up of the selected on-device LLM (if its model is on disk)
    → SchemaCatalog.refreshAll() (if useRemoteSchemas)
```

`WakeWordService` is no part of it: the user starts it on the Service page, or an external trigger does
(see [§16](#16-external-voice-trigger)).

### Key Classes

| Class | File | Role |
|-------|------|------|
| `AppContainer` | `di/AppContainer.kt` | DI container, startup wiring |
| `WakeWordService` | `service/WakeWordService.kt` | Foreground service, pipeline orchestration |
| `VoiceManager` | `domain/voice/VoiceManager.kt` | STT recording + engine lifecycle |
| `IntentDecisionMap` | `domain/intent/IntentDecisionMap.kt` | Triple AI Brain orchestrator |
| `IntentRouter` | `domain/intent/router/IntentRouter.kt` | Intent dispatcher |
| `AppResolver` | `domain/intent/resolver/AppResolver.kt` | App resolution with aliases |
| `AppRegistry` | `domain/intent/registry/AppRegistry.kt` | Installed app catalog |
| `SettingsRepository` | `data/preferences/SettingsRepository.kt` | Settings interface |
| `SettingsRepositoryImpl` | `data/preferences/SettingsRepositoryImpl.kt` | DataStore + EncryptedPrefs impl |
| `AppStateManager` | `state/AppStateManager.kt` | Global state flow |

---

## 2. Wake Word Detection

### Engine Abstraction

All wake word engines implement `IWakeWordEngine`:

```kotlin
interface IWakeWordEngine : VoxEngine {
    fun startListening(): Boolean
    fun stopListening()
    fun stopService()
}
```

Identity and lifecycle come from `VoxEngine`/`BaseVoxEngine` (engine key, `load`/`unload`/`release`,
observable `EngineState`, the shared load mutex); the interface adds only what listening itself needs.
The model and the wake phrase arrive together as a `ModelSpec.WakeWordModel` (`modelId`,
`entryPoint` — null for a keyword built into the engine, and for a catalogue model of openWakeWord,
which that engine locates by its id — `keyword`, `language`), so all three engines
get both at load time and "the user changed the wake word" is expressed as `load(newSpec)`.

The openWakeWord path goes through the `WakeWordEngine` of `:core:wakeword`: the mel spectrogram, the
embedding model and the classifier run as a pipeline over the audio stream. Commander hands it one model,
the selected wake word, in `DetectionMode.SINGLE_BEST`. The library itself takes several models, each with
a pipeline of its own, and gives a `WakeWordScore` per model. Its `ParallelWakeWordEngine` has no caller
here.

### Available Engines

All three wake engines are defined in `models.json` (`wake_vosk`, `wake_openwakeword`, `wake_porcupine`). What sets them apart is declared there as **capabilities**. Relevant ones:

| Capability | Meaning |
|------------|---------|
| `wake_word_text` | User types the wake word (Vosk) |
| `calibration` | Supports a calibrated voice profile (Vosk) |
| `builtin_models` | The selected model IS the wake word — no free-text (OpenWakeWord, Porcupine) |
| `builtin_keywords` | Ships fixed built-in keywords (Porcupine) |
| `requires_api_key` | Blocks Start until a key is set (Porcupine → Picovoice AccessKey) |

`WakeWordService.startWakeWordDetection()` takes the engine class from the table `WakeWordEngines`, by engine key. Which models exist, whether an API key is required and whether the model or a typed word is the trigger are read from the schema, via `RemoteModelRegistry.getModels(...)` and `hasCapability(...)`.

#### Vosk (`WakeWordEngine.kt`)

- **Template Mode** — with a calibrated voice profile, DTW (Dynamic Time Warping) matches each stretch of speech against the acoustic template of the user's wake word recording. Vosk's recognizer is not asked.
- **Text match** — without a template, Vosk decodes the speech against a small grammar that holds the typed wake word.
- **Voice Print Verification** — a text match under a profile with a voice print counts only when the spectral features of the speech resemble that print (threshold: 0.65 similarity). A template match is not checked against it.
- **Calibration** — `WakeWordCalibrator` measures ambient noise floor and sets a calibrated detection threshold.
- **Adaptive noise gate** — shares `:core:audio`'s `AdaptiveNoiseGate` with OpenWakeWord's patched
  `AudioRecorder.kt` (see [OpenWakeWord Fork & Sync](#openwakeword-fork--sync)) rather than each engine
  maintaining its own noise-floor math; margin is derived from the same Wake Word Sensitivity setting.
- **AEC** — Optional Acoustic Echo Cancellation for wake word detection during media/TTS playback (`wakeWordAecEnabled`).

#### Picovoice Porcupine (`PorcupineWakeWordEngine.kt`)

- Uses Picovoice's Porcupine SDK. The 13 built-in keywords (alexa, jarvis, computer, …) are defined as **non-remote models in `models.json`** (`wake_porcupine` engine). Selecting one sets it as the wake word.
- Requires a Picovoice Access Key, kept in the encrypted store under the engine key; the Service page disables **Start** and shows a warning until the key is entered (driven by the `requires_api_key` capability).
- Takes no custom `.ppn` file: one is licence-locked to the account that generated it, and no code reads it.

#### OpenWakeWord (`OpenWakeWordEngine.kt`)

- Fully open-source, ONNX-based wake word detection. Models are `wake_openwakeword` entries in `models.json` (bundled in `assets/openwakeword/`).
- **Startup warmup** — Detections in the first 1.0 s after each `start()` are ignored. Right after `start()` the mel/embedding feature buffers aren't primed and emit spurious high scores; without this guard the detect → command → re-arm cycle self-triggers into a loop.
- **Vendored + patched fork (`:core:wakeword`)** — vendored as source rather than consumed as the
  `xyz.rementia:openwakeword` JitPack artifact. Upstream runs full ONNX inference (mel-spectrogram → embedding → classifier) on
  *every* ~80 ms audio buffer, including silence — the dominant CPU/battery cost of always-on wake word
  detection, and the library exposes no VAD/gating hook (`internal` visibility, no `feed()` API), so a
  wrapper couldn't fix it — only a source fork could. See [OpenWakeWord Fork & Sync](#openwakeword-fork--sync) below.

### Sensitivity (`WakeWordSensitivity.kt`)

The low/medium/high **Wake Word Sensitivity** setting maps to a per-engine threshold in one shared, unit-tested helper. Note the engines disagree on direction:

| Setting | OpenWakeWord (score > threshold) | Porcupine (`setSensitivities`) | Vosk template DTW |
|---------|------|------|------|
| high | 0.25 (easier) | 0.7 (more sensitive) | 0.35 |
| medium | 0.5 | 0.5 | 0.45 |
| low | 0.7 (stricter) | 0.3 (less sensitive) | 0.55 |

Vosk takes the lower of its value and the threshold in the voice profile. Calibration stores 0.45 there, so `low` gives the threshold of `medium`; the margin of its noise gate follows the setting at every level.

OpenWakeWord and Porcupine take the sensitivity when the model loads (`load()`), so changing it requires an engine reload; Vosk reads it each time it starts to listen. The Service page shows a **confirmation dialog** on change and then persists the value (awaiting the write and the reactive-state propagation). If the service is running and not paused, the page then hot-reloads the engine so the new threshold applies immediately. After a change made during a pause, OpenWakeWord and Porcupine keep the old threshold until the engine loads again.

### Debounce & Notification

- **App-level debounce** — `WakeWordService.onWakeWordDetected()` drops triggers arriving within 2.5 s of the last accepted one (a full wake→command cycle always exceeds this).
- **Foreground notification** shows what actually triggers the wake, capability-driven: Vosk manual word → `Listening for '<word>'...`; Vosk voice profile → `Vox is listening... <profileName>`; `builtin_models` engines → `Listening for '<label>'...`, with the label of the selected model cut ahead of its first digit, `.`, `-` or `(`.

### Wake Word Profile

`WakeWordProfile` stores:
- The wake word template: a sequence of spectral features (for Vosk DTW)
- Voice print features (for speaker verification)
- Calibration data (noise floor, threshold)

Serialized as JSON in `wakeWordProfileJson` setting.

### OpenWakeWord Fork & Sync

**Why it is a fork:** upstream (`Re-MENTIA/openwakeword-android-kt`) runs its full ONNX pipeline on every
buffer regardless of silence, with no exposed gating hook — a battery cost for an always-on service. The
gate has to sit inside the library, and that takes its source. The other two engines need no fork: the
Vosk loop gates on bandpass+RMS in this app's own code, and Porcupine is closed-source.

**Structure:**

| Path | Role |
|------|------|
| `vendor/openwakeword-android-kt` | Git submodule — pristine upstream source at a pinned tag. Reference only, never compiled directly. |
| `core/wakeword/` | Local Gradle module (`android-library`) — vendored + patched copy of the upstream `:wakeword` module, compiled into `vox-commander`. |
| `core/wakeword/src/main/kotlin/.../audio/AudioRecorder.kt` | Patched. An RMS silence gate holds back buffers below an energy floor, *before* the short→float conversion. In the tail after speech and at the start of a session it emits zeros in their place, which go through the inference; after that it emits nothing, so `WakeWordEngine`'s ONNX inference does not run on lasting silence. Layered with an *adaptive* margin above the live ambient noise floor (`:core:audio`'s `AdaptiveNoiseGate`, also shared by the Vosk engine), so the gate keeps closing in a sustained noisy room where a fixed floor alone does not help. Both the fixed floor (`rmsGate`) and the adaptive margin (`noiseGateMargin`) are derived from the user's Wake Word Sensitivity setting via `WakeWordSensitivity.openWakeWordRmsGate()`/`.noiseGateMargin()`; an `rmsGate` of `0f`, the default, switches the gate off. The audio source is a parameter too, for the AEC setting. |
| `core/wakeword/src/main/kotlin/.../WakeWordEngine.kt` | Patched (the vendored library's own engine class — not to be confused with `vox-commander`'s separate Vosk `WakeWordEngine.kt`). Just forwards `rmsGate`, `noiseGateMargin` and `audioSource` through its public constructor to `AudioRecorder`, which is the only place that actually acts on them. |
| `core/wakeword/patches/*.patch` | The patches, one per patched file: the two files above, `AudioProcessor.kt` (a prediction score is logged above 0.05 only, so "near misses" show up in logs without flooding them) and `ParallelWakeWordEngine.kt` (two comments). Each is maintained as a real unified diff (not just "the current file"); regenerate all of them together with `./scripts/vox patches regen wakeword`. |
| `core/wakeword/NOTICE` / `LICENSE` | Attribution chain: OpenWakeWord, Google Speech Embedding Model and Apache Commons Math under Apache 2.0, ONNX Runtime under MIT. |

**Keeping it in sync with upstream releases:**

- `scripts/check_openwakeword_version.sh` — local, non-destructive dry-run: checks for a newer upstream
  tag and whether the stored patches would still apply to it. It merges them with the new version in a
  scratch repository and says of each that it applies, would conflict or cannot be applied. For the update
  by hand, check out the new tag in the submodule and stage it. Then run `./scripts/vox patches revendor wakeword`,
  which copies what the submodule has checked out, and `patches apply` and `patches regen` of the same
  module. The script prints these steps when it finds an update. Runnable on demand as the `autoCheckOpenWakeWord` Gradle task —
  deliberately **not** a `preBuild` dependency: "a newer upstream exists" is a maintenance fact, not a
  build fact, and it is delivered by the scheduled sync workflows. `./gradlew :vox-commander:checkUpstream`
  runs every check that `scripts/check_upstream.sh` lists, in one command.
- `.github/workflows/sync-openwakeword.yml` — weekly scheduled (+ manual dispatch) workflow: on a new
  upstream tag, bumps the submodule, fully re-vendors `core/wakeword`'s sources, merges every stored patch
  in and, when all of them apply cleanly, regenerates them, so that the PR carries the patches too. Then
  it compiles the module and Commander and runs Commander's unit tests. It opens a PR in each case: ready
  to review when that passes, with "build failed" in the title when it does not, and for a manual merge,
  with the reject output attached, when a patch does not apply cleanly. Never auto-merges.
- The same pattern (scheduled sync workflow, PR-per-update, never auto-merged) covers Whisper.cpp
  (`sync-whisper.yml`, monthly) and llama.cpp (`sync-llama.yml`, monthly), which build the library but
  deliberately never publish the production `.so` DLC; Vosk (`sync-vosk.yml`, weekly) and NewPipe
  Extractor (`sync-newpipe-extractor.yml`, weekly) —
  both plain binary dependencies, so their PRs bump `gradle/libs.versions.toml` rather than apply a
  patch — plus OpenCV (`sync-opencv.yml`, weekly) and the PaddleOCR fork (`sync-ppocr-sdk.yml`, weekly)
  for the vendored native SDKs. `vendor/docquad-sdk` has no sync workflow — a language port cannot be
  patch-tracked, so `./scripts/vox check docquad` reports drift for a human to judge. The days, and what
  watches the dependencies without a workflow, stand in
  [BUILD_TIME_DEPENDENCIES.md](BUILD_TIME_DEPENDENCIES.md#sync-schedule).

---

## 3. Speech-to-Text (STT)

### Whisper.cpp Integration

- **Native libraries**: `libwhisper.so` (ggml linked in statically, OpenCL backend included with embedded Adreno kernels —
  compiled via CMake with `BUILD_SHARED_LIBS OFF`) plus `libomp.so`, its one shared dependency
- **Engine**: `WhisperCppSttEngine` in `domain/engine/whisper/`
- **Models**: Downloaded on-demand (`ggml-tiny.bin`, `ggml-base.bin`, `ggml-small.bin`) from the
  addresses in `models.json`, a release of this repository
- **Release builds**: the two whisper libs are excluded from the APK in both `voxDlc` modes, via
  variant-scoped `jniLibs.excludes` (`androidComponents.onVariants`), and downloaded as real, user-facing
  DLC (fetched by `WhisperEngineManager` when the user enables Whisper, verified against
  digests recorded in the APK as `assets/whisper-libs.sha256`) — the model download above is the
  user-visible part of the same mechanism. The llama.cpp runtime is packaged by `voxDlc` mode: in `full` (the
  default) `libllama.so` (no `libomp.so` — OpenMP is compiled out and the library has no
  non-platform `DT_NEEDED`) ships inside the APK and is never downloaded; in `minimal` it is excluded
  and fetched by `LlamaEngineManager` from the `llama-libs-<pin12>` release of its build pin when a llama.cpp model
  loads — see [§13](#13-model-management). LiteRT-LM's `liblitertlm_jni.so`
  is the one technical exception of `minimal`: it ships inside the APK in both modes, because the
  vendor SDK loads it by name and only the APK's own library directory is searched. onnxruntime, Vosk, and sherpa-onnx-jni
  aren't DLC in that sense: they're libraries the app needs from the start. In `full`
  they ship inside the APK; in `minimal` they're excluded the same way and the splash screen fetches them
  (`:core:nativelibs`, see `docs/BUILD_TIME_DEPENDENCIES.md`). A debug build packs all of them in either
  mode. The sizes stand in
  [BUILD_AND_RELEASE.md](BUILD_AND_RELEASE.md#how-much-ships-inside-the-apk-voxdlc)
- **OpenCL**: opt-in GPU acceleration via the ggml OpenCL backend inside `libwhisper.so` — a
  per-engine toggle, off by default, proven per device by a sandboxed compatibility probe (see
  [§4 GPU Acceleration](#gpu-acceleration-opencl))

### STT Flow

```
VoiceManager.startListening()
  → AudioRecord (16kHz, 16-bit PCM, mono)
  → Record until 2 s pass without a sound above the silence threshold
  → SttEngine.transcribe(audio, langCode) of the selected engine
    → Whisper: JNI call to whisper.cpp
    → No usable transcript: the configured voice fallback, on the same audio
  → Text passed to IntentDecisionMap
```

With Google's recognizer selected, Android's `SpeechRecognizer` records and transcribes instead.

### Sensitivity

`sttSensitivity` setting controls the silence detection threshold:
- **low** — Only louder audio counts as speech
- **medium** — Balanced
- **high** — Quiet speech counts too

The silence timeout moves with it for Google's recognizer alone, shorter at `low` and longer at `high`.

### Multilingual Support

Whisper models are multilingual. `voiceLanguage` and `voiceLanguageAutoDetect` settings control:
- **Auto-detect** — Whisper detects language from first 30 seconds
- **Fixed language** — Forces Whisper to decode in specified language

---

## 4. Natural Language Understanding (NLU)

### Triple AI Brain (`IntentDecisionMap`)

The NLU pipeline uses a three-level redundant attempt mechanism:

```
L1: FastMap (Regex rules) — Instant, non-ML matching
  ↓ miss
L2: Primary AI Attempt — User's chosen primary engine (Cloud or Local)
  ↓ failure (timeout, network error, or model crash)
L3: Offline Fallback Attempt — User's configured secondary engine (usually Local)
```

#### L1: FastMap (`FastMapEngine.kt`)
- Regex-based pattern matching against user-defined rules.
- Confidence: always 1.0 (exact match).
- Stored in Room (`FastMapRule`).
- Editable via UI (the rules panel, opened from the main screen).

#### L2: Primary Engine
The first AI attempt. User selects via `aiProcessor` setting:

| Processor | Engine | Description |
|-----------|--------|-------------|
| `OPENAI` | `OpenAiInterpreter` | OpenAI Chat Completions API (Cloud) |
| any `local_llm` key with `backend: "llamacpp"` | `LocalLlmInterpreter` | On-device LLM (llama.cpp, GGUF, grammar-constrained) |
| any `local_llm` key with `backend: "litertlm"` | `LiteRtLlmInterpreter` | On-device LLM (LiteRT-LM, `.task`/`.litertlm`, constrained decoding) — offered while `googleServicesEnabled` is on |

Both on-device interpreters implement `LocalLlmEngine` (`backendId`, `lastErrorReason`, `preload`),
and `AiEngineResolver` maps a key to the one whose `backendId` matches the engine's declared
`backend`. A key that declares none, or one that neither of them has, resolves to the first, so a
remote schema that names no backend keeps working. Before loading a model an
interpreter asks its peers to release theirs, so that two gigabyte-class models are not resident at once.
A peer that is serving a request declines, and the second model then loads beside the first.

All interpreters implement `AssistantEngine`:

```kotlin
interface AssistantEngine : MemoryManagedComponent {
    suspend fun processCommand(spokenText: String, modelFilterLang: String? = null): NluIntent?
    suspend fun rawPrompt(promptText: String, imageUri: String? = null): String?
}
```

#### L3: Offline Fallback Mechanism
If L2 fails (e.g., no internet for Cloud engines, or a Local engine crash), the system automatically retries using the engine configured in `defaultIntentFallbackProcessor`. This ensures the assistant remains functional in challenging environments. It skips the retry if the fallback is the same engine on the same model as the primary one.

### NluIntent Data Model

```kotlin
data class NluIntent(
    val actionVerb: String,           // "play", "search", "say" (original language)
    val logicalSubject: String?,      // "Scorpions", "Japan" (the entity)
    val modifiers: List<String>,      // ["quickly"], ["slowly"] (how)
    val contextWords: List<String>,   // ["pe", "spotify"] (where/app)
    val domain: String,               // "audio", "maps", "messaging", etc.
    val action: String,               // "play", "navigate", "send", etc.
    val targetApp: String?,           // "spotify", "youtube" (user-specified)
    val category: String?,            // search category: "general", "news", "weather"
    val confidence: Float,            // 0.0–1.0
    val extras: Map<String, String>,  // additional params (e.g. message_body)
    val intentAction: String?,        // Android intent action (FastMap)
    val uriTemplate: String?,         // URI template (FastMap or probe)
    val mediaControlType: String?,    // "active_session", "default_app", "audio_button"
    val mediaType: String?            // "track" (default)/"album"/"artist" — audio+play only, LLM-set
)
```

### Intent Taxonomy (`IntentTaxonomy`)

The domains and actions of the NLU vocabulary. The lists come from `intents.json` (see [§17](#17-dynamic-json-configuration)), and the satellites add theirs:

| Domain | Actions |
|--------|---------|
| `audio` | play, pause, stop, next, prev |
| `settings` | volume_up, volume_down, wifi_toggle, bluetooth_toggle, gps_toggle, flashlight_on, flashlight_off, flashlight_toggle, airplane_mode_toggle, dnd_on, dnd_off, dnd_toggle, nfc_toggle, auto_rotate_on, auto_rotate_off, auto_rotate_toggle, silent_mode_on, silent_mode_off, silent_mode_toggle |
| `maps` | navigate |
| `messaging` | send |
| `search` | query |
| `system` | toggle, status |
| `home` | toggle, status |

### Prompt System (`PromptProvider.kt`)

The NLU prompt is defined in `models.json` under `prompts.standard_nlu`. It instructs the LLM to:
1. Dissect the sentence into grammatical roles (action_verb, logical_subject, modifiers, context_words)
2. Classify into domain + action from the taxonomy
3. Extract targetApp if explicitly mentioned
4. Return JSON matching `NluIntent` fields

The prompt is multilingual — it works in any language and always returns domain/action in English.

**`stripToRules()` and rule placement — a load-bearing detail.** `getNluSystemPrompt()` sends the LLM
only the *rules* portion of the template, not the few-shot examples: `stripToRules()` cuts the raw
`standard_nlu` string at the **first occurrence of `"Examples:"`** and discards everything after it
(the examples are for readability/authoring, not for the LLM — the numbered rules are meant to be
self-describing). This means **any rule — including `SATELLITE OVERRIDE` — must be written before the
`Examples:` marker in `models.json`, or the LLM silently never sees it.** An override placed after
`Examples:` is cut before the model ever reads it, and every satellite `create` command then loses its
category/content extraction with no error anywhere — see the tests in `PromptProviderTest.kt` (`a rule appended after Examples never reaches the model`,
`the real models json prompt keeps SATELLITE OVERRIDE before the Examples cut`), of which the second reads the actual
`remote-schemas/commander/models.json` and asserts the rule survives the cut.

**Shared rule vs. per-satellite hint.** `SATELLITE OVERRIDE` (in `models.json`) holds the create/read
stripping semantics for companion-app domains, and names `notes` and `expenses` in its text. Anything
domain-*specific* (e.g. Vox Notes' spoken
`category`) instead belongs in that satellite's own `nluHint` manifest declaration, surfaced via
`buildSatelliteHints()` — see [§19 Domain-specific NLU hints](#domain-specific-nlu-hints-nluhint).

### Local LLM Engines

Two runtimes serve the on-device LLM, chosen per engine key by the schema's `backend` field.

#### llama.cpp

`LocalLlmInterpreter` runs GGUF models through llama.cpp, vendored as a git submodule at
`vox-commander/src/main/cpp/llama.cpp` with its Android CMake build config in
`vox-commander/src/main/cpp/llama-build/` (compiled to `libllama.so` by the `autoCompileLlama`
Gradle task — see [§18](#18-dependency-graph)). The Kotlin side talks to it through the
`com.voxapps.llamacpp.LlamaBridge` interface (`LlamaBridgeImpl` binds the JNI in
`vox-commander/src/main/cpp/llama_jni.cpp`); the runtime download of a `minimal` release is
`LlamaEngineManager`'s job ([§13](#13-model-management)).

- **Two KV sequences (slots).** `LlamaBridge.complete` takes a `slot` parameter: `SLOT_NLU` (0) for
  grammar-constrained NLU completions and `SLOT_RAW` (1) for free-text raw-prompt completions (the
  satellite LLM hook — [§19](#19-vox-apps-ecosystem-cross-app-contract)). Each slot keeps its own
  cached prompt prefix in the KV, so the two kinds of call do not evict each other's resident
  prompt: their prompts share no prefix, and in one sequence each would evict the other's and repay
  its whole prefill. The slots share one KV pool of `n_ctx` cells
  (4096 — every model in the lineup is served with at least a 4096-token context); when a call plus
  every cell the *other* slot holds (its prompt, the tokens it generated and what a cancelled call
  left) cannot coexist, the other slot is evicted and repays its prefill on its own next call.
- **Longest-common-prefix KV reuse.** Per slot, the bridge compares the incoming prompt's tokens
  against the cached ones, keeps the longest common prefix resident, and decodes only from the
  divergence point. There is no per-call teardown; the next call trims the context back to the
  shared prefix.
- **Stable, unscoped system prompt.** For the local engine the NLU system prompt is deliberately
  *not* scoped to the utterance (`PromptProvider.getNluSystemPrompt` is called with an empty
  `spokenText`): per-utterance domain/app scoping saves prompt tokens, but a prompt that varies with
  the spoken text diverges early and repays most of the prefill per command, while a stable prompt is
  prefilled once and a command that finds it resident pays only its own `Input:` tail. The prompt still changes — and
  the cache rebuilds from the divergence point — when its real inputs change (installed apps, custom
  domains, search providers, the language hint, the schema-served template).
- **Preload prefill.** `LocalLlmInterpreter.preload()` warms the engine up front — runtime load,
  model mmap, and one dummy decode that leaves the system prompt's KV prefix resident — so the first
  real command doesn't pay the full prefill.
- **Action-first GBNF grammar.** Every NLU completion is constrained by a GBNF grammar built in
  Kotlin (`buildNluGrammar`): the `action`/`domain` pair is emitted as a single combined rule —
  action first, with each action's alternative constrained to the domains that actually declare it
  (per `IntentTaxonomy.getActionsForDomain`, plus `launch` over every domain) — so the sampler
  cannot produce an action/domain combination outside the taxonomy, and the remaining `NluIntent`
  fields are optional keys in a fixed order.

#### LiteRT-LM

`LiteRtLlmInterpreter` runs `.task` and `.litertlm` models through Google's `litertlm-android` AAR
(the SDK sniffs the container, so both formats load through one `EngineConfig`). It is Google-built
software, so both its engine keys declare the `google_service` capability: the picker offers them only
while *Google on-device support* is on, and turning it off clears a selected one. The gate stands at the
selection alone, so an imported settings file that selects one runs it whatever the switch says. In the
shipped schema neither is the derived default.

- **No rewind API.** LiteRT-LM exposes no reset/clone/checkpoint, and a `Conversation`'s KV
  cache only grows. The system prompt takes a large part of the model's context, so a conversation
  reused across unrelated commands would soon reach the cap. Every call
  therefore closes the conversation it used, and the next one builds its own from a new prompt. That repays
  the prompt's prefill each time but never the one-time XNNPACK weight-cache compile.
- **Constrained decoding.** `ResponseFormat.json(schema)` with `enableResponseFormat = true`, the
  `domain`/`action` fields enum-constrained to the taxonomy, each on its own: unlike llama.cpp's grammar,
  the schema does not tie the two together.
- **Raw prompts run unconstrained.** A satellite hook's prompt carries its own framing, so
  `rawPrompt` opens a fresh conversation with no system instruction, no sampler config and no output
  cap: the reply budget is whatever `maxNumTokens` (4096) leaves after the prompt.
- **Packaging.** `liblitertlm_jni.so` ships inside the APK in both `voxDlc` modes. The SDK loads it with
  `System.loadLibrary("litertlm_jni")`, which
  searches only the APK's own native library directory — a copy downloaded into `filesDir` cannot
  satisfy it, because we do not control the load call the way our own whisper/llama wrappers do.

### GPU Acceleration (OpenCL)

Covers Whisper and llama.cpp; LiteRT-LM runs on the CPU. `libwhisper.so` and `libllama.so` are hybrid CPU+OpenCL builds
(ggml's OpenCL backend with Adreno-tuned kernels embedded at build time) — one library carries
both backends, and the backend is chosen per model load, so the CPU path is always available as
the fallback. GPU use is a **per-engine boolean**, not an engine of its own: two
"GPU acceleration (Experimental)" switches in Settings → Advanced → the Engine & Model Management
card (`whisperGpuEnabled`, `llamaGpuEnabled`), both off by default. No engine picker contains a
GPU entry.

- **OpenCL driver resolution.** Both libraries link against an in-repo import shim
  (`vox-commander/src/main/cpp/opencl-shim/opencl_shim.c`) that forwards every CL entry point
  through `dlopen` of the vendor driver at first call; the manifest declares
  `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` so the driver is
  visible to the app's namespace. A device with no OpenCL driver runs on the CPU — the library
  still loads. The build's headers come from the pinned `vendor/OpenCL-Headers` submodule, so the
  GPU inputs are repo-pinned with no host packages involved.
- **Backend selection (llama).** `LlamaBridge.loadModel` takes `nGpuLayers` — `0` runs entirely
  on the CPU, `-1` offloads every layer to the GPU — passed through to
  `llama_model_params.n_gpu_layers` in `llama_jni.cpp`. `LocalLlmInterpreter.setupLlm` computes
  the wish as `llamaGpuEnabled && !llamaGpuIncompatible` and folds a `loadedGpu` flag into its
  reload invalidation, so a toggle flip reloads the model on the other backend through exactly
  the path a model change takes. `LlamaBridge.lastTimings` (`nativeLastTimings`, backed by
  `llama_perf_context`) reports prompt-eval and decode timings separately. Whisper's half is
  `WhisperCppSttEngine`, which resolves `whisperGpuEnabled && !whisperGpuIncompatible` at context
  load.
- **Compatibility is proven per device, not assumed.** Enabling a toggle arms a one-shot probe:
  `GpuProbe` binds `GpuProbeService`, which runs in a separate `:gpuprobe` process and performs a
  real GPU inference — whisper transcribes one second of silence with the active voice model;
  llama decodes under a `root ::= "XOK"` sentinel grammar on a tiny quantized fixture bundled as
  an APK asset (`gpu_probe_model.gguf`) — no network involved, and the multi-GB active model is
  never duplicated into a second process. The switch shows a progress/verdict modal while the
  probe runs (`GpuTestModal`). Verdicts are `COMPATIBLE`, `INCOMPATIBLE` (which also snaps the
  toggle back off), `NO_GPU_BACKEND` (from the llama probe alone: the build carries no GPU backend, or the
  backend finds no device; the toggle goes back off and no verdict is stored), and `UNDECIDED`. When the
  selected voice model is not on disk there is nothing to test Whisper with, and the test is put off.
- **A probe-process death is attributed, not assumed.** The probe process is an ordinary LMK
  target, so a death without a reply is classified through
  `ActivityManager.getHistoricalProcessExitReasons` (API 30+): a crash reads as `INCOMPATIBLE`,
  a kill (LMK, user, dependency death) as `UNDECIDED`. On API 29, or with no exit record, the
  death is treated as `INCOMPATIBLE` — in a process whose only work is the inference under test,
  that is the overwhelmingly likely cause.
- **`UNDECIDED` persists an attempt count and never auto-refires.** Re-enabling the toggle re-arms
  the probe until `MAX_GPU_PROBE_ATTEMPTS` (3); past the cap, enabling skips the probe and real use
  gives the verdict, with the runtime crash cookie as the guard.
- **Capacity check.** Before offloading, `LocalLlmInterpreter` compares the model's size against
  the GPU's reported memory budget; a model larger than the budget stays on the CPU with a
  recorded skip reason.
- **Runtime crash cookie.** A native GPU crash mid-inference cannot be caught in-process, so on an
  *unverified* device the calls that carry real work journal a per-engine cookie to disk synchronously
  before they start (`setGpuRuntimeAttemptSync`) and clear it after: `transcribe` for Whisper,
  `processCommand`, `rawPrompt` and the model load for llama. The warm-up and the benchmark decode of
  llama and the GPU load of Whisper run without one. An inference that succeeds sets `*GpuRuntimeVerified`
  and ends the bookkeeping. `AppContainer` checks for a surviving cookie at construction and
  attributes the previous main-process death through the OS exit record — only an attributed
  `REASON_CRASH_NATIVE` counts a strike (`*GpuCrashStrikes`), and at `GPU_CRASH_STRIKE_LIMIT` (2)
  the verdict latches `*GpuIncompatible` and the toggle turns off.
- **"Test again."** Each switch shows a verdict line (incompatible / verified / probe passed) and,
  once a verdict exists, a "Test again" action (`AppStateManager.clearGpuVerdict`) that forgets
  this device's verdict so the next enable re-probes from scratch.
- **Diagnostics.** The Native Library Inventory carries two capability rows, "Whisper GPU" and
  "LLM GPU", answered by the stored incompatible verdict rather than by looking for a file — the
  OpenCL backend lives inside each engine's library, and the vendor driver is resolved by dlopen
  at first use.
- **Benchmark.** The benchmark runs paired "Local LLM (CPU)" and "Local LLM (GPU)" rows (a
  "Skipped (Hardware Incompatible)" row when the verdict is latched), each with an NLU case and a
  ~1500-token receipt-scale raw-prompt case; the detailed report carries prompt-eval and decode
  tok/s separately. Both backends drive the one shared interpreter singleton under its mutex,
  with `benchmarkGpuOverride` forcing the backend — never a second instance loading the same
  multi-GB model.
- **`WHISPER_VULKAN` engine-key rewrite.** `SettingsRepositoryImpl.migrateWhisperVulkanRetirement`
  (one-shot, guarded by `gpuStateMigrated`, called from `AppContainer`) rewrites a stored
  `voiceProcessor` of `WHISPER_VULKAN` into `stt_whisper` plus `whisperGpuEnabled`;
  `normalizeEngineKey` maps the key alone, without the GPU wish, on a backup import.

### NluIntentParser (`NluIntentParser.kt`)

Turns the text of an LLM into an `NluIntent`:
- Strips a markdown fence and takes the first `{ … }` block
- Maps synonyms of a domain or an action to the taxonomy's words (e.g. `music` → `audio`, `vol_up` → `volume_up`). Any other value passes lower-cased: nothing here checks it against `IntentTaxonomy`
- Takes a reply with neither a domain nor an action, or one that does not parse, as no intent
- Reads two other reply shapes besides the one the prompt asks for: `{domain, action, targetApp, parameters, …}` and `{category, actionType, …}`. The second goes through `IntentTaxonomy.LegacyMapper` in place of the two steps above: a value that the mapper does not know passes as it is, and blank values still give an intent

---

## 5. Intent Routing Pipeline

### IntentRouter (`IntentRouter.kt`)

Central dispatcher that:

1. Gets `AppSettings` snapshot
2. Calls `AppResolver.resolve(intent, settings)` to get the target `AppEntry`
3. Iterates registered `IntentHandler` implementations
4. First handler where `canHandle(intent) == true` executes the intent
5. If `returnAfterActionApps` contains the resolved package and Commander itself is on screen, opens Commander again 1.5s after the handler is done (see [§15](#15-return-to-previous-app))

### Handler Registration Order

```kotlin
val handlers = listOf(
    SatelliteHandler(),                       // domain=<any advertised by a Vox satellite> — see §19
    SearchIntentHandler(settingsRepository),  // domain=search
    AudioIntentHandler(),                     // domain=audio
    NavigationIntentHandler(),                // domain=maps
    SystemIntentHandler(),                    // domain=settings, system, home
    MessagingIntentHandler(),                 // domain=messaging
    GenericLaunchHandler()                    // fallback: launch app by name
)
```

`SatelliteHandler` is first so that domains contributed by companion apps (e.g. `notes`) are routed
over the Vox contract before the built-in handlers. It only `canHandle()` a domain that a discovered
satellite advertises, so it's inert when no satellite is installed.

### IntentHandler Interface

```kotlin
interface IntentHandler {
    fun canHandle(intent: NluIntent): Boolean
    fun execute(context: Context, intent: NluIntent, resolvedApp: AppEntry?): Boolean
}
```

---

## 6. Intent Handlers

### AudioIntentHandler (`AudioIntentHandler.kt`)

Handles `domain=audio` with actions: play, pause, stop, next, prev.

**Play search fallback chain:**

1. **Declarative API integration** (`AudioPlaybackHelpers.tryApiIntegrationPlaySearch`) — If the resolved
   app has a loaded, authorized `ApiIntegration` (§8) declaring a `play_${mediaType ?: "track"}`
   capability, the app is brought to the foreground and search + play run via that service's own API,
   falling back to `play_track` if the
   service has no dedicated slot for the requested media type. Spotify is the integration that ships.
2. **MEDIA_PLAY_FROM_SEARCH** — Android standard media search intent
3. **YouTube search** (NewPipe or Piped) — Resolves query to videoId, launches `youtu.be/{id}` in target app
4. **URI template** — Uses app's `uriTemplate` with query substitution
5. **Launch app directly** — just open the app
6. **Market search** — the last resort: `market://search` for the query

**Media controls** (pause, stop, next, prev, and play without a query) go where `mediaControlType` says:
- `active_session` (default) — the transport controls of the top active media session; without one, a media button broadcast to the explicitly named app, else `AudioManager.dispatchMediaKeyEvent()`
- `default_app` — the session of the explicitly named app, else a broadcast to it; without a named app, as `active_session`
- `audio_button` — `AudioManager.dispatchMediaKeyEvent()` at once

Play without a query also launches the resolved app when no media session is active.

### NavigationIntentHandler (`NavigationIntentHandler.kt`)

Handles `domain=maps` with action: navigate.

- Needs location switched on: when it is off, opens the location settings and stops
- Fills the destination into a URI template, the rule's own or else the resolved app's (`waze://`, `google.navigation:`, `geo:`)
- Falls back to `geo:0,0?q={destination}` in the resolved app, then as an implicit intent

### SystemIntentHandler (`SystemIntentHandler.kt`)

Handles `domain=settings`, `domain=system`, `domain=home`.

- **Volume** — `AudioManager.adjustStreamVolume()` with `STREAM_MUSIC`
- **WiFi, Bluetooth, GPS, airplane mode, NFC** — Opens the matching system settings screen; the app toggles none of them itself
- **Flashlight** — `CameraManager.setTorchMode()`; `flashlight_toggle` flips the state that the handler set last
- **Do Not Disturb, silent mode** — Set directly; without notification policy access, opens the screen that grants it
- **Auto-rotate** — Written to `Settings.System`; without the permission to modify system settings, opens the screen that grants it
- `toggle` and `status`, the actions of `system` and `home`, have no implementation

### MessagingIntentHandler (`MessagingIntentHandler.kt`)

Handles `domain=messaging` with action: send.

- Fills the digits of the contact into a URI template, the rule's own or else the resolved app's (WhatsApp's `https://api.whatsapp.com/send?phone={contact}`), with `EXTRA_TEXT` = message body
- Falls back to `ACTION_SEND` in the resolved app, then without a target app

### SearchIntentHandler (`SearchIntentHandler.kt`)

Handles `domain=search` with action: query.

- Routes to `SearchProviderRegistry` based on `intent.category`
- Categories: general, news, knowledge, weather
- Resolves a location first for a provider that needs one
- Keeps the results in `SearchResultsHolder` and speaks them through TTS

### GenericLaunchHandler (`GenericLaunchHandler.kt`)

Fallback handler — takes every intent that no handler above claims.

- Target: `intent.targetApp`, else the app that `AppResolver` found
- Without an `intentAction`: hands the query to an app that declares `com.voxapps.action.HANDLE`, else launches with `packageManager.getLaunchIntentForPackage()`
- With one, as a FastMap rule can set it: play from search, view, search and web search have steps of their own, URI templates for deep linking among them; any other action is fired with the query as an extra. For all but the web search, a Piped search for the query comes first

---

## 7. App Resolution & Aliases

### AppRegistry (`AppRegistry.kt`)

- **Dynamic scan** — `PackageManager` scan on the splash screen while there is no cache, and on request in the App Manager; caches results as JSON (`appCacheJson`)
- **Capability probing** — For each installed app, `KnownIntents.probeSupported()` fires each catalog entry against `queryIntentActivities` (by probe URI / MIME type / bare action) to discover which intents that app actually supports, plus a "launch" fallback.
- **Domain mapping** — Deduced from each supported entry's `templateAction` via `template_action_domains` (navigate→maps, search→audio, send→messaging).
- **URI templates** — Taken from the matched catalog entries (e.g., a browser `VIEW`/`https` → `https://www.youtube.com/watch?v={query}`).

**The probe catalog is data-driven** — see `IntentCatalog` (`domain/intent/registry/IntentCatalog.kt`), which loads `intents.json` (`remote-schemas/commander/` → assets → filesDir → remote, hot-reloadable like `models.json`; see §17). A compact hardcoded seed is used only if the asset read fails. The behavioral handlers (§6) stay in code; the catalog only feeds them.

`AppSelectorDropdown.kt` (the app picker UI used by the App Manager and Rules Manager screens) is a thin wrapper around the shared `:core:apppicker` card component — it keeps Commander-specific concerns (satellite/domain-aware candidate filtering, Spotify OAuth interception) and delegates all rendering (search, all/user/system filter, checkbox+star list) to the shared module. See [§20 Shared UI Modules](#20-shared-ui-modules-corecalendar-coreapppicker-coredesign-color-picker).

### AppResolver (`AppResolver.kt`)

Resolution order:

1. **Explicit targetApp** — If user said "on Spotify", resolve to `com.spotify.music`: by package name, then by display name
2. **Alias rules** — When no installed app answers to that name, check `appAliasRules` for user-defined name mappings (e.g., "youtube" → `com.github.libretube`)
3. **Domain default** — Use `defaultAppPackages[domain]` (user's preferred default per domain)
4. **Domain apps** — Pick first from `domainAppPackages[domain]`
5. **First installed app of the domain** — As the scan's probes found them
6. **System default** — Implicit intent (let Android choose)

### App Aliases

Users can define alias rules:

```kotlin
data class AppAliasRule(
    val id: String,
    val displayName: String,
    val packageName: String,
    val aliases: List<String>,   // e.g., ["youtube", "yt"]
    val enabled: Boolean
)
```

When user says "play Scorpions on YouTube", no installed app is called that, and alias rule maps "youtube" → `com.github.libretube`, the resolver returns LibreTube's `AppEntry`. The handler then uses LibreTube's package name for the intent. With the YouTube app installed, its own name is found first.

---

## 8. Media & Audio Integration

### Declarative API Integration Engine

Controlling an external app's own service API (search a catalog, start playback via that service's
*backend*, not just a local intent) is defined in `api_integrations.json`
(`remote-schemas/commander/`, copied into `assets/schemas/` by `copyShippedSchemas` — same convention
as `intents.json`/`models.json`, see §17) and executed by two generic engines.
A new OAuth-based service (Deezer, Tidal, ...) is a new entry in the JSON, as long as it fits the
capability-slot model below, and two lines of Kotlin: `AudioPlaybackHelpers.clientIdFor()` says where its
client ID comes from, and `VoxApplication` loads its persisted tokens at startup
(`OAuth2Manager.loadPersisted()`).

#### Capability slots (`ApiIntegrationRegistry.kt`)

Every service definition fills in only the slots it actually supports out of a fixed set:
`search_track`, `search_album`, `search_artist`, `play_track`, `play_album`, `play_artist`, `pause`,
`next`, `prev`, `stop`. An **absent** slot isn't an error — it means "no override, fall back to the
existing generic mechanism" (the `AudioIntentHandler` fallback chain in §6). This mirrors `ITtsEngine`'s
"fixed interface, silent no-op for unsupported parts"
pattern already used elsewhere in this codebase.

A voice command runs the `play_*` slots, and through them the `search_*` ones. No code runs a transport
slot: pause, next, prev and stop take the way of the media controls in [§6](#6-intent-handlers), whatever
an entry declares.

A slot's value is one of:
- `api_call` — one authenticated HTTP request (`method`/`path`/`body`/`response_path`, plus an
  optional `extract` map for pulling extra named values out of the same response — e.g. `search_track`
  also extracts the track's `artist_id` alongside its primary URI result, without a second HTTP call).
- `api_sequence` — an ordered list of steps for slots needing more than one request (Spotify's
  `play_track`: search → list devices → pick one → transfer → play → queue a few more of the artist's
  top tracks). Step modifiers (`optional`, `group`, `retry`, `delay_before_ms`) let a purely
  declarative sequence reproduce real retry/fallback behavior — e.g. Spotify's device-transfer call is
  fire-and-forget (`optional: true`); the device-targeted play call and the device-less fallback play
  call share `group: "play"` so the first to succeed satisfies the whole group and the sequence
  continues on to the queueing steps afterward, rather than the whole sequence returning early.
- `device_select` (step type only) — declarative device preference:
  `prefer: [{field, equals}, ...]` predicates tried in order, first match wins, else first item.
- `queue_array` (step type only) — best-effort, never fails the sequence: queues up to `limit` items
  from a prior step's stored array (skipping one matching value, e.g. the track just played) via
  `queue_path`. Used by `play_track` to queue a few of the played track's artist's other top tracks:
  Spotify's Recommendations endpoint is not available to new apps.
- `deep_link` — a URI template (reuses `intents.json`'s placeholder syntax). The executor returns the
  filled-in URI and does not open it. No entry that ships has one, and the one caller,
  `AudioPlaybackHelpers`, does not open it either.

```json
"play_track": {
  "type": "api_sequence",
  "steps": [
    { "capability": "search_track" },
    { "type": "api_call", "method": "GET", "path": "/me/player/devices", "response_path": "devices", "as": "devices", "optional": true },
    { "type": "device_select", "from": "devices", "prefer": [{"field": "type", "equals": "Smartphone"}, {"field": "is_active", "equals": true}, {"field": "type", "equals": "Computer"}], "id_field": "id", "as": "device_id", "optional": true },
    { "type": "api_call", "method": "PUT", "path": "/me/player", "body": "{\"device_ids\":[\"{device_id}\"],\"play\":false}", "optional": true },
    { "type": "api_call", "group": "play", "method": "PUT", "path": "/me/player/play?device_id={device_id}", "body": "{\"uris\":[\"{search_track.result}\"]}", "delay_before_ms": 500, "retry": {"times": 1, "delay_ms": 2000} },
    { "type": "api_call", "group": "play", "method": "PUT", "path": "/me/player/play", "body": "{\"uris\":[\"{search_track.result}\"]}" },
    { "type": "api_call", "method": "GET", "path": "/artists/{search_track.artist_id}/top-tracks", "response_path": "tracks", "as": "top_tracks", "optional": true },
    { "type": "queue_array", "from": "top_tracks", "uri_field": "uri", "limit": 4, "skip": "{search_track.result}", "queue_path": "/me/player/queue?uri={item}", "method": "POST", "optional": true }
  ]
}
```

Placeholders (`{query}`, `{token}`, `{device_id}`, `{search_track.result}`) are substituted before each
request — URL-encoded in `path`, JSON-escaped in `body`. Response values are extracted via a small
dot/bracket JSON-path walker (`tracks.items[0].uri`, `devices`).

#### `DeclarativeApiExecutor.kt`

Runs one named capability: dispatches `api_call`/`api_sequence`/`deep_link`, walks JSON response paths,
and reuses plain `HttpURLConnection` helpers (no external HTTP library). `search_album`/`search_artist`/
`play_album`/`play_artist` are defined for Spotify (`play_album`/`play_artist` use `context_uri` instead
of `uris`, per Spotify's real API) and **are reachable from voice**: `NluIntent.mediaType` (§4) carries
the LLM-detected "track"/"album"/"artist" signal, and `AudioPlaybackHelpers.tryApiIntegrationPlaySearch`
dispatches to the matching `play_${mediaType}` capability (falling back to `play_track` if a service has
no dedicated slot for the requested type) — so "play the album Nevermind" correctly resolves to
`play_album`, not `play_track`.

#### `OAuth2Manager.kt`

Generic OAuth2 Authorization-Code(+PKCE) client, parameterized per service (`auth.flow` in JSON:
`pkce` — no client secret, e.g. Spotify; `authorization_code` — for a service that wants a client secret,
e.g. Deezer's confidential-client flow, though no declaration can supply one). Tokens are stored in
`EncryptedSharedPreferences`, keyed by service id (`"${serviceId}_access_token"` etc).

**Shared OAuth redirect URI**: every service's `redirect_uri` can be the same literal string
(`voxcommander://oauth/callback`, one manifest `<intent-filter>`) because service
identity travels through the standard OAuth2 `state` parameter (`state=<serviceId>:<nonce>`, the nonce
doubling as CSRF protection) instead of the URI itself. `MainActivity.handleOAuthRedirect()` hands the
redirect to `OAuth2Manager.handleRedirect()`, which resolves
the target service from `state` regardless of which host actually caught it. Spotify has a
redirect URI of its own, `voxcommander://spotify/callback`, with its own manifest entry, and goes through
the same `state` mechanism.

#### Spotify (`api_integrations.json`, id `"spotify"`)

The integration that ships. Search and play go through the generic engine described
above (`AudioPlaybackHelpers.tryApiIntegrationPlaySearch()`): search → device discovery →
transfer → play, with the retry and the device-less fallback that the JSON declares. The client ID comes
from `SpotifyRemoteManager.getClientId()`.

#### Spotify App Remote SDK (`SpotifyRemoteManager.kt`)

Separate from the API integration above — a persistent, stateful SDK connection with push-based
callbacks, which can't be expressed as a declarative REST endpoint regardless of schema design. Out of
scope for the declarative engine; used for `AppSelectorDropdown`'s OAuth-nudge dialog.

- Uses Spotify's App Remote SDK (`spotify-app-remote.aar`)
- Connection requires Spotify app installed on device
- `connect()` — blocking, 30s timeout; the dialog calls it on `Dispatchers.IO`
- `connectAsync()` (non-blocking, 60s timeout), `playSearch()`, `playUri()`, `resume()`, `pause()`, `skipNext()` and `skipPrevious()` have no caller

### YouTube / LibreTube

#### Piped API (`PipedSearchHelper.kt`)

- Cloud-based YouTube search via Piped instances
- The instances and regions are declared in `remote-schemas/commander/media_services.json` and parsed
  by `MediaServiceRegistry` (`domain/media/MediaServiceRegistry.kt`) — no compiled-in instance list.
  Public Piped instances go down and get replaced regularly; swapping one is a schema edit, not an
  app release (see [§17 media_services.json](#media_servicesjson)).
- `PipedSearchHelper` reads `MediaServiceRegistry.endpoints(...)` and falls back across them
- User selects instance + region in settings
- `searchAndPlay()` — searches Piped, gets videoId, launches `youtu.be/{id}` in target app

#### NewPipe Extractor (`NewPipeExtractorHelper.kt`)

- On-device YouTube parsing (no external API) — a device-local library, so it stays compiled in
  rather than schema-declared: it has no endpoint a schema could usefully carry
- Uses `com.github.teamnewpipe:NewPipeExtractor`, its version pinned in `gradle/libs.versions.toml`
- `OkHttpDownloader` — custom `Downloader` implementation using OkHttp
- `warmUp()` — pre-fetches `base.js` (YouTube's player JavaScript) to cache Rhino JS engine output, which the first query otherwise waits for
- `searchAndPlay()` — searches YouTube, gets first video result, launches `youtu.be/{id}`
- `testConnection()` — runs a test search, validates results contain video URLs

#### Engine Selection

User selects via `youtubeUrlEngine` setting:
- `"piped"` — Use Piped API (cloud)
- `"newpipe"` — Use NewPipe Extractor (on-device)

`PipedSearchHelper.useNewPipe` — static volatile flag checked by `AudioIntentHandler` to decide which engine to use. Set at startup in `AppContainer` and on selection change in `PipedSettingsSection`.

### Media Session Control (`MediaSessionListenerService.kt`)

- Uses `MediaSessionManager` to monitor active media sessions
- Requires the notification listener permission
- Enables pause/resume/next/prev on any active media app

---

## 9. Text-to-Speech (TTS)

### Engine Abstraction (`ITtsEngine.kt`)

```kotlin
interface ITtsEngine : VoxEngine {
    fun speak(text: String, utteranceId: String? = null, onDone: (() -> Unit)? = null)
    fun stop()
    fun isSpeaking(): Boolean
    fun setSpeechRate(rate: Float)
    fun setPitch(pitch: Float)
}
```

### Android TTS (`AndroidTtsEngine.kt`)

- Uses Android's `TextToSpeech` engine
- Supports speech rate and pitch adjustment
- Language set when the engine loads

### Piper TTS (`PiperTtsEngine.kt`)

- On-device neural TTS via `sherpa-onnx`
- Voice models downloaded on-demand, each an archive with the `.onnx` weights, `tokens.txt` and `espeak-ng-data/`
- Higher quality than Android TTS
- Models stored in app files directory
- **Voice selection (`piperVoiceModelId`)** — the user's explicit pick from the Piper voice picker in
  Settings, persisted like the STT/wake-word active-model settings. `TtsManager` resolves it to a file
  (`EngineSpecs`) and hands that to the engine, which looks for nothing itself; when the setting changes, the
  engine loads the new voice in place of the old one. If nothing was ever explicitly selected, `TtsManager`
  takes the first voice of the catalogue that is downloaded, whatever its language.

### Audio Focus (`ttsAudioFocusMode`)

- **none** — TTS plays over media
- **duck** — Lowers media volume during TTS (default)
- **pause** — Pauses media during TTS, resumes after

### TtsManager (`TtsManager.kt`)

- Manages TTS engine lifecycle: an engine that cannot load gives way to Android TTS, and one that memory pressure released is loaded again ahead of the next utterance
- Handles language switching: a new voice language loads the engine anew
- Normalizes each text (`TextNormalizer`, [§17](#normalizationjson)) and hands it to the engine at once, without a queue
- Publishes what is being spoken for the overlay (`isSpeakingFlow`, `currentTextFlow`); `stop()` serves the barge-in

---

## 10. Search Providers

### SearchProviderRegistry (`domain/search/SearchProviderRegistry.kt`)

- Parses `search_definitions.json` (shipped in assets, updated from remote GitHub)
- Categories: `general`, `news`, `knowledge`, `weather`
- Each provider has: name, API endpoint, API key requirement, response parser

### Providers

| Category | Providers |
|----------|-----------|
| General | DuckDuckGo (Instant Answer), Wikipedia, OpenAI |
| News | Google News, GNews, Currents API, NewsAPI |
| Knowledge | Wikipedia, OpenAI |
| Weather | WeatherAPI, Open-Meteo |

API keys stored encrypted in `EncryptedSharedPreferences`, one entry per provider name. A provider that declares a `shared_key_engine` uses the key of that engine instead.

---

## 11. Settings & Preferences

### DataStore + EncryptedPrefs (`SettingsRepositoryImpl.kt`)

- **Jetpack DataStore** — Most settings (preferences, JSON-serialized maps/lists)
- **EncryptedSharedPreferences** — Sensitive data (API keys, Spotify tokens)
- **Room** — FastMap rules (`FastMapRule`)

### AppSettings (`AppSettings.kt`)

Immutable data class containing all persisted settings but the credentials, which are read through `credentialsFlow` and `getCredentialsSnapshot()`. Emitted as a `Flow` via `settingsFlow`. Key groups:

| Group | Fields |
|-------|--------|
| API/Cloud | `apiKey`, `engineApiKeys` (per-engine key map) — filled in a backup alone, empty in what `settingsFlow` emits |
| Language | `language`, `voiceLanguage`, `voiceLanguageAutoDetect`, `modelFilterLang` |
| Voice Engine | `voiceProcessor`, `activeVoiceModelId`, `isWhisperSystemEnabled` |
| Intent Engine | `aiProcessor`, `activeIntentModelId` |
| Engine gating | `cloudIntelligenceEnabled` (gates every engine whose schema declares `runtime: "cloud"`), `googleServicesEnabled` (gates every engine declaring the `google_service` capability) — both default off. Switching either off also clears the stored selections it gated, but for the wake-word engine, back to schema defaults: `AppStateManager.setCloudIntelligenceEnabled()`/`setGoogleServicesEnabled()` compute the gated engine keys from the schema and call `SettingsRepository.clearEngineSelections`. Which engines a gate covers is the schema's call, never a key list in code. |
| Wake Word | `wakeWord`, `wakeWordEnabled`, `wakeWordModelPath`, `wakeWordEngineType`, `wakeWordSensitivity`, `wakeWordAecEnabled` |
| Offline Fallback | `offlineFallbackTimeout`, `defaultOfflineModel`, fallback processors/models |
| Default Apps | `defaultAppPackages`, `domainAppPackages`, `customDomains`, `domainAppFilters` |
| Downloads | `downloadedModelIds`, `customModelPaths`, `downloadPreference` (`wifi_only` / `wifi_and_metered`) |
| Media | `spotifyClientId`, `pipedApiUrl`, `pipedRegion`, `youtubeUrlEngine`, `returnAfterActionApps` |
| TTS | `ttsEnabled`, `ttsEngineType`, `ttsSpeechRate`, `ttsPitch`, `ttsAudioFocusMode`, `piperVoiceModelId` |
| Aliases | `appAliasRules` |
| Location | `locationHomeTownLat`, `locationHomeTownLon`, `locationCacheTtl`, `locationAlwaysUseHomeTown` |
| GPU acceleration | `whisperGpuEnabled`, `llamaGpuEnabled` — the user's choice, and the only GPU fields that ride a backup. The rest is this device's verdict, excluded from export: per engine, `*GpuIncompatible`, `*GpuProbeDone`, `*GpuProbeAttempts`, `*GpuRuntimeAttempt` (the crash cookie), `*GpuRuntimeVerified`, `*GpuCrashStrikes` (see [§4 GPU Acceleration](#gpu-acceleration-opencl)). `gpuStateMigrated` guards the one-shot `WHISPER_VULKAN` rewrite and rides exports like the other migration flags. |
| Logging | `debugLoggingEnabled`, `debugToastsEnabled` |

### Sync vs Async

- **Sync reads** — `getSettingsSnapshot()` answers from a cache that `settingsFlow` keeps warm, and blocks in `runBlocking` until it is. It also blocks when the cached snapshot names no intent engine although the model registry can name one by then. Of the `getXxxSync()` getters some read that snapshot, some the encrypted store, and the rest use `runBlocking { dataStore.data.first() }`. They serve code that cannot suspend; suspending code reads the snapshot too.
- **Async setters** (`suspend fun setXxx()`) — Use `dataStore.edit { }`, or the encrypted store for a credential. Called from coroutines.
- **Store dispatcher** — `VoxDataStore` (`:core:preferences`) builds the store of every app and runs the read path of its `data` flow, and the transform of an `edit`, on `Dispatchers.IO`. A collector receives the values, and the caller of an edit its result, in its own context. The store's locks are held only by coroutines of that dispatcher, so a `runBlocking` read or edit on the main thread never waits behind a collector or an edit of the main dispatcher.

---

## 12. UI Architecture

### Compose + Material 3

- Single-activity architecture (`MainActivity`)
- `SettingsContent` — a settings menu with per-topic subpages (see below)
- `ListeningScreen` — Main voice interaction screen with overlay
- Navigation via Compose Navigation

### Settings Menu & Pages

`SettingsContent` (`SettingsScreen.kt`) holds a private `SettingsPage` enum (`MENU`, `GENERAL`,
`MODELS`, `SERVICE`, `APP_MANAGER`, `INTEGRATIONS`, `INTEGRATIONS_APPS`, `INTEGRATIONS_MEDIA`,
`INTEGRATIONS_SEARCH`, `PERMISSIONS`, `ADVANCED`, `LOGS`, `DIAGNOSTICS`, `BACKUP`). Integrations is
itself a submenu rather than three unrelated composables stacked behind one entry, so `backTarget(page)`
— not a hardcoded `MENU` — is what the back arrow and `BackHandler` both use.

**Two shapes, and which one a page gets follows from where it sits.** A *menu* page is a scrollable
column of plain `ListItem` entries separated by full-bleed `SettingsSectionHeader` bands from
`:core:design`, each entry opening one subpage. A *final* page — one that holds settings rather than
routes to them — has no bands, no dividers and no bare headings: every section is a
`SettingsSectionCard`, an elevated card carrying its own title and the same padding as every other,
so a group is delimited by the logic it contains rather than by a rule drawn across the screen. A
section that already arrives as its own card from `:core:design` (notifications, backup, the log
viewer, the location picker, permission items) is left alone rather than double-wrapped. The
convention holds across all six apps; `ThemeSettingsBody` and
`LogsSettingsTab` card themselves in `:core:design` so no caller has to, while `SchemaUpdatesSection` is
wrapped by its caller.

| Menu section | Entry (page) | File | Content |
|---|---|---|---|
| General | General | `GeneralSettingsTab.kt` | Schema updates, language, voice language and its auto-detect; theme settings render at the end of the page via the shared `ThemeSettingsBody` (`:core:design`) |
| Engines & Models | AI & Models | `ModelsSettingsTab.kt` | Voice/intent engine selection, model downloads, imports, fallbacks |
| Engines & Models | Service | `ServiceSettingsTab.kt` | Wake word engine/model config, sensitivity, service start/stop; the TTS settings on a second tab |
| Apps & Integrations | App Manager | `AppManagerTab.kt` | Default apps per domain, app aliases, media session permission, return-to-previous-app, external trigger |
| Apps & Integrations | Integrations | `SettingsScreen.kt` (submenu) | Routes to the three below |
| ↳ | Connected apps | `IntegrationsTab.kt` | Spotify OAuth, Vox Apps discovery/refresh |
| ↳ | Media services | `PipedSettingsSection.kt` | YouTube URL backend, Piped instance/region |
| ↳ | Search providers | `SearchSettingsSection.kt` | Provider categories, location field |
| System | Permissions | `PermissionsSettingsTab.kt` | Runtime permissions management |
| System | Advanced | `AdvancedSettingsTab.kt` | Download preference, offline fallback (the timeout, the fallback models in force and the button that clears those models), the Engine & Model Management card — the cloud/Google consent toggles (the Google one labeled "Google on-device support", key `google_services_title`), the two per-engine "GPU acceleration (Experimental)" switches with their verdict line and "Test again" action ([§4](#gpu-acceleration-opencl)) — maintenance, and the tutorial |
| System | Logs | shared `LogsSettingsTab` (`:core:design`) | The debug-logging and debug-toast switches plus `LogViewerCard`, a page of its own in every app |
| Data | Backup | `BackupSettingsSection.kt` | `VoxBackupSettingsCard` alone |
| Data | Diagnostics | `BenchmarkSettingsTab.kt` | Engine benchmark, native library inventory, runtime diagnostics |

### Reusable Components

| Component | File | Usage |
|-----------|------|-------|
| `AppSelectorDropdown` | `ui/components/AppSelectorDropdown.kt` | Single + multi-select app picker with search |
| `ConnectionTestIndicator` | `:core:design/ConnectionTestIndicator.kt` | ✅/❌/⚠️/spinner status for API tests |

### The picklist family (`:core:design/picklist/`)

Choosing one of N things is three shared components, in `:core:design` so every app gets them —
one anchor, one menu, and one place for a related API-key field or connection test:

| Component | What it is |
|---|---|
| `Picklist` | The flat one-of-N picker. Slots for the anchor (`PicklistButtonAnchor`, `PicklistCompactAnchor`, `PicklistFieldAnchor`), an optional "none" entry, a per-item note and leading icon, an action row, and a `below` slot for anything that belongs under the selection. |
| `GroupedPicklist` | The picker for an engine's models: a row shows whether its model is on the device, and carries the download/delete/progress UI. The rows open in `GroupedPicklistSheet`. |
| `ServicePicklist` | `Picklist` plus everything a *declared service* says about itself. |

`ServicePicklist` renders, in a fixed order and only when the selected entry declares each part:
notes → credential field (`requiresCredential`) → `ConnectionTestCard` (`probeSpec()` non-null) →
a `models` slot (`hasDownloadableModels`). An entry declaring none of the last three gets its notes and
nothing else beneath the button, and no request is made for it — the platform TTS, say. The component
fixes the parts and their order, so the screens that use it show them alike, and what gets tested is the
credential stored for the entry on screen, not a copy that a registry was last handed.

The model list is a *slot* rather than something the component draws: per-row download state is
something only an app knows how to produce. Where a credential is stored is likewise the caller's
(`credentialFor` / `onCredentialCommit`), because a search provider can borrow the credential of the
engine it is built on rather than own one.

### `ServiceEntry` (`:core:services`)

The same idea arrives in three shapes — an engine key to look up in the model registry, a provider
name to look up in the search registry, and an object parsed straight out of a schema. `ServiceEntry`
is the one vocabulary they all answer in: `id`, `labelKey`/`fallbackLabel`, `runtime`,
`requiresCredential`, `credentialOwnerId`, `apiKeyUrl`, `hasDownloadableModels`, and
`probeSpec(credential)`. `DeclaredService` is the data-class implementation for registries whose own
type is a key or a name; a schema-parsed class implements the interface directly.

**Declarations only.** What a service *is* belongs there; what is currently true about it does not —
the stored credential, whether a model is on disk, whether this device can run it, all stay live
lookups at the call site. A snapshot of those inside an entry goes stale, and a test would then use
another credential than the one on screen.

### State Management

- `AppStateManager` — Holds `StateFlow<AppState>` combining settings + runtime state
- `collectAsStateWithLifecycle()` — Compose state collection tied to lifecycle
- `ServiceLoadingState` — Tracks wake word engine loading progress

---

## 13. Model Management

### RemoteModelRegistry (`data/remote/RemoteModelRegistry.kt`)

- Parses `models.json` (shipped in assets, updated from remote GitHub raw URL)
- Defines available engines and their models:

```json
{
  "engines": {
    "stt_whisper": {
      "is_multilingual": true,
      "models": [
        { "id": "tiny", "label": "Whisper Tiny", "path": "https://...", "size_mb": 75 }
      ]
    },
    "wake_vosk": { ... },
    "piper_tts": { ... }
  }
}
```

### Model Download & Extraction (`ModelDownloader.kt`)

- Models downloaded to app's files directory
- `downloadedModelIds` — Set of downloaded model IDs in settings
- `customModelPaths` — Map of custom local model paths (user-provided)
- Download preference: `wifi_only` or `wifi_and_metered`
- **Archive extraction** — `.zip` (Vosk) / `.tar.bz2` (Piper) are unpacked, then `flattenNestedDir()` collapses a single wrapper directory (`model/model/…` → `model/…`) using a `renameTo` move with a `copyRecursively` fallback. (A plain `File.copyTo` is non-recursive for directories: it would leave a Vosk model's `am/ conf/ graph/` empty → "Failed to create a model".)
- **Validation** — `validateModel()` looks in the model's directory, subfolders included, for the entry point that the schema declares for the engine (the `am` directory for Vosk, the `.onnx` file for Piper), the same resolution that the engine loads through. If it is not there, or the marker of an interrupted extraction still is, it deletes the corrupt dir and returns false. An engine that declares no entry point passes when the directory exists.

### Imported models are models (`domain/model/ImportedModel.kt`)

A model the user imports from storage is a row in the same list as a downloaded one, with the same
weight: selected the same way, deleted by the same trash icon, and loaded **because it is selected**
rather than because it exists.

That last part is worth stating plainly: what is selected is what loads. `EngineSpecs.localSpec`
resolves the selection for speech-to-text and speech synthesis, and `LocalLlmInterpreter` does for the
llama.cpp engines, so an imported model runs when the imported id is selected and a registry
model runs when a registry id is. The wake word has two exceptions. `WakeWordService` asks for an import
without its id, so one with a slugged id is not found and no engine starts. And where the selected Vosk
model is not usable on disk, it loads the first downloaded model of the language instead.

- **Id scheme** — `ImportedModelId`: every new import gets the slugged form
  `custom:<engineKey>:<lang-or-empty>:<slug>` — always four segments, so an empty language keeps its
  position and a slug can never be misread as a language. The slug is the filename stem sanitized to
  `[a-z0-9._-]` (which also keeps `:` out of it). The legacy one-slot forms `custom:<engineKey>` /
  `custom:<engineKey>:<langCode>` are parsed and selectable too: the one-shot migration
  (`MULTI_IMPORT_MIGRATED`) rewrites those of an engine's own slot and leaves the ones stored for a
  language. A slugged id is also the key the model's path is stored under in
  `CUSTOM_MODEL_PATHS_JSON`, so the two can never disagree — a stored selection is recognised as an
  import without consulting anything and the engine is read back out of the id.
- **Offered per declaration** — the import button appears only for engines whose schema declares the
  `custom_model_import` capability. An imported row carries an
  `" — imported"` suffix (translation key `model_imported_suffix`) and its measured on-disk size. The
  voice and wake word lists call it "Imported model", with its language if it has one, unless the model lies
  in a folder of its own inside the import: then they show the name of that folder. The intent list
  shows the name of the copied file.
- **Selection decides loading** — a selected imported id whose file has gone yields *null* rather
  than silently loading the registry model instead.
- **Import validation** (`ModelDownloader.importCustomModel`) returns an `ImportOutcome`:
  `Accepted(file, fromArchive, importId)`, `WrongKind(picked, expected)`, `Empty` or `Failed(message)`. The
  file picker is filtered for the archive formats alone, whose MIME types are registered; the picked name is
  checked against the extension the schema declares for that engine either way. Vendor archives are
  accepted and unzipped; the user is told why a rejection happened and offered the deletion of the
  source archive; for per-language engines the language is asked with the same shared picklist.
- **Archive safety** — extraction confines every entry to the target directory (`confine()`), so a
  crafted archive cannot write outside the model folder. Whether the bytes are the published ones is
  another check, the `sha256` in [§17](#model-integrity-sha256-beside-the-url).

### Startup Reconciliation (`VoxApplication.reconcileDownloadedModels()`)

The green "on-device" indicator is a persisted `downloadedModelIds` flag, not recomputed from disk, so it can drift (files deleted externally, a hollow extraction). At startup a background pass validates every downloaded model against disk (archive models via `validateModel`, file models via a presence check — only registry-known ids) and clears the flag for anything missing/corrupt, so it turns re-downloadable. Runs decoupled from the network fetch, on the copy of the registry in force.

### Whisper Native Libraries

- Debug builds: `libwhisper.so` and `libomp.so` bundled in APK
- Release builds: Excluded from APK, downloaded as DLC at runtime and digest-checked against
  `assets/whisper-libs.sha256` (size: [BUILD_AND_RELEASE.md](BUILD_AND_RELEASE.md#how-much-ships-inside-the-apk-voxdlc))
- GPU (OpenCL) use is a per-engine opt-in toggle, proven per device by a sandboxed compatibility
  probe — see [§4 GPU Acceleration](#gpu-acceleration-opencl)

### Llama Runtime Library (`LlamaEngineManager`)

`libllama.so` is packaged by `voxDlc` mode: bundled inside the APK in `full` (the default), left out
of a `minimal` release, where the app downloads it when a llama.cpp model loads, though not on a
metered connection, and replaces it once when it does not load. A `full` build never downloads it: a
packed library that does not load is logged and llama.cpp stays off, and the folder that a `minimal`
build has downloaded to, `llama_libs`, is removed when a model loads. The answer whether the library
is packed comes from the build (`BuildConfig.DLC_MODE`).

The library's release is addressed by a **build fingerprint**, not the submodule commit.
`libllama.so`'s bytes come from four inputs — the llama.cpp submodule pin, the JNI bridge
(`llama_jni.cpp`), the CMake build config (`llama-build/`), and the OpenCL import shim
(`opencl-shim/`) — and the published tag must move when any of them does, so
`scripts/llama_build_pin.sh` hashes the tree state of all four (the submodule gitlink plus the
build-input paths) into one 40-hex pin; the release tag is `llama-libs-<pin12>`. The publish script,
the release-workflow gate, and the Gradle digest-recording task all consume that one script, so they
can never derive different addresses for the same tree. The release is published by hand, so the pin
can move without it; an install then asks for a release that does not exist and gets nothing. A
`minimal` release APK records the pin and the library's digest as generated assets
(`assets/llama-libs.commit`, `assets/llama-libs.sha256`): the digest of the published release, when
`gh` finds one, else that of the file in `src/main/jniLibs`. No other APK records them.
`LlamaEngineManager` downloads from the recorded tag's release and verifies each library against the
recorded digest.

---

## 14. Memory Management

### VoxApplication

Implements `ComponentCallbacks2.onTrimMemory()`. Any trim signal — `TRIM_MEMORY_BACKGROUND`,
`TRIM_MEMORY_MODERATE`, `TRIM_MEMORY_RUNNING_LOW`, `TRIM_MEMORY_RUNNING_CRITICAL`, or
`TRIM_MEMORY_UI_HIDDEN` — triggers the same response: release the heavy native holders via
`releaseForMemoryPressure()`:

- `VoiceManager` (Whisper/Vosk STT contexts)
- `TtsManager` (Piper's sherpa-onnx model, or the service connection of Android TTS)
- Every on-device LLM engine (the loaded llama.cpp or LiteRT-LM model)

`WakeWordService` passes the same signals to the wake word engine. Vosk gives its model back unless it is
listening or a command is in progress; OpenWakeWord and Porcupine decline, since their models are small.

### MemoryManagedComponent

The contract for components that may hold heavy native resources:

```kotlin
interface MemoryManagedComponent {
    fun releaseForMemoryPressure() { /* no-op by default */ }
}
```

One method, default no-op — an interpreter without a model on the device needs to override
nothing. `VoxEngine` and `AssistantEngine` both extend it, so every engine and interpreter is one;
`BaseVoxEngine` implements it for the speech, TTS and wake word engines. A release is skipped while Whisper
or Vosk transcribes, Piper speaks or an interpreter answers a request, so a trim signal does not free the
model under that call.

Who loads a released resource again depends on the engine. An on-device LLM interpreter does so on its next
request, the Vosk wake word engine when it is told to listen, and `TtsManager` ahead of the next utterance.
A speech-to-text engine waits for the next `load()`, which `VoiceManager` calls when the activity is created
and when the processor, the model or the language changes; until then its transcriptions fail.

---

## 15. Return-to-Previous-App

### Concept

After a command whose target app is on the list below, the router opens the app that was in front again. The one app it can find is Commander itself, since Android tells an app about its own processes alone. So a command given on Commander's own screen (e.g., "play Scorpions on Spotify") comes back to Commander, and the launched app continues in background (for media). After a command given over another app, by the wake word for example, the launched app stays in front, and the user switches back manually.

### Configuration

- Setting: `returnAfterActionApps: List<String>` — list of package names
- UI: Multi-select app picker in the App Manager page → "Return to previous app"
- Stored as JSON in DataStore (`return_after_action_apps_json`)

### Implementation (`IntentRouter.kt`)

```kotlin
fun route(intent: NluIntent): Boolean {
    val settings = settingsRepository.getSettingsSnapshot()
    val resolvedApp = AppResolver.resolve(intent, settings)

    for (handler in handlers) {
        if (handler.canHandle(intent)) {
            val targetPkg = resolvedApp?.packageName
            val shouldReturnAfter = targetPkg != null && targetPkg in settings.returnAfterActionApps
            val previousApp = if (shouldReturnAfter) getForegroundPackage() else null

            val success = handler.execute(context, intent, resolvedApp)

            if (shouldReturnAfter && previousApp != null && previousApp != targetPkg) {
                AppScope.main.launch {
                    delay(1500)  // wait for target app to initialize
                    returnToApp(previousApp)
                }
            }
            return success
        }
    }
    return false
}
```

- `getForegroundPackage()` — Takes the process with foreground importance from `ActivityManager.runningAppProcesses`. Android lists the processes of other apps only to a holder of the system permission `REAL_GET_TASKS`, which Commander does not have: the result is Commander's own process while Commander is on screen, else `null`
- `returnToApp()` — Uses `PackageManager.getLaunchIntentForPackage()` with `FLAG_ACTIVITY_NEW_TASK` and `FLAG_ACTIVITY_SINGLE_TOP`
- 1.5s delay gives the target app time to start before switching back
- Alias-safe: checks `resolvedApp.packageName` (already resolved through alias rules)

---

## 16. External Voice Trigger

### Concept

External automation apps (MacroDroid, Tasker, Automate, etc.) can trigger the voice assistant without a wake word by sending a broadcast intent, if they hold the permission that the receiver asks for (see [Security](#security)). This enables integration with hardware buttons, NFC tags, schedules, or any automation trigger.

### Implementation

#### VoiceTriggerReceiver (`service/VoiceTriggerReceiver.kt`)

A `BroadcastReceiver` registered in `AndroidManifest.xml` that listens for the action `com.voxapps.commander.TRIGGER_VOICE`.

```kotlin
class VoiceTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TRIGGER_VOICE) return

        val repo = SettingsRepositoryImpl(context)
        if (!repo.getExternalTriggerEnabledSync()) return  // disabled in settings

        val appStateManager = AppStateManager.getInstance(repo, context.applicationContext)
        val isServiceRunning = appStateManager.uiState.value.isWakeWordServiceListening

        if (isServiceRunning) {
            // Service active — emit wake word event (same as real detection)
            appStateManager.onWakeWordDetected()
        } else {
            // Service not running — start with ACTION_EXTERNAL_TRIGGER
            val serviceIntent = Intent(context, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_EXTERNAL_TRIGGER
            }
            context.startForegroundService(serviceIntent)
        }
    }
}
```

#### WakeWordService Handling

When `ACTION_EXTERNAL_TRIGGER` is received by `WakeWordService.onStartCommand()`:
1. Calls `startForeground()` with notification (required for foreground service)
2. If `wakeWordEngine` is null (service wasn't initialized), starts wake word detection first
3. Calls `onWakeWordDetected()` — same path as real wake word detection

This triggers the normal pipeline:
```
onWakeWordDetected() → stopListening() → appStateManager.onWakeWordDetected()
  → wakeWordEvents.emit(Unit) → VoiceManager.startListening() → STT → NLU → IntentRouter
```

### Security

- **Custom permission**: `com.voxapps.commander.permission.TRIGGER_VOICE` (protectionLevel: `normal`)
- Receiver is `exported=true` but requires the custom permission: the sending app has to request it with `<uses-permission>`, and Android refuses the broadcast of a sender that does not hold it
- **Setting toggle**: `externalTriggerEnabled` (default: true) — user can disable in Settings → App Manager

### Manifest Registration

```xml
<permission
    android:name="com.voxapps.commander.permission.TRIGGER_VOICE"
    android:protectionLevel="normal"
    android:label="Trigger VoxCommander Voice Assistant" />

<receiver
    android:name=".service.VoiceTriggerReceiver"
    android:enabled="true"
    android:exported="true"
    android:permission="com.voxapps.commander.permission.TRIGGER_VOICE">
    <intent-filter>
        <action android:name="com.voxapps.commander.TRIGGER_VOICE" />
    </intent-filter>
</receiver>
```

### Usage

#### ADB
The shell does not hold the permission, so `adb shell am broadcast -a com.voxapps.commander.TRIGGER_VOICE`
is refused.

#### MacroDroid
Works only if MacroDroid holds the permission (see [Security](#security)).

1. Create macro → add trigger (button, NFC, schedule, etc.)
2. Add action → **Intent Action**
3. Action: `com.voxapps.commander.TRIGGER_VOICE`
4. Target: Broadcast
5. Target package: `com.voxapps.commander`

#### Tasker
Works only if Tasker holds the permission (see [Security](#security)).

1. Create task → add action → **System** → **Send Intent**
2. Action: `com.voxapps.commander.TRIGGER_VOICE`
3. Type: Broadcast
4. Target package: `com.voxapps.commander`

### Settings

| Setting | Type | Default | Description |
|---------|------|---------|-------------|
| `externalTriggerEnabled` | Boolean | `true` | Enable/disable external broadcast trigger |

UI: Settings → App Manager → External voice trigger toggle

---

## 17. Dynamic JSON Configuration

VoxCommander uses external JSON files for extensible, hot-reloadable configuration. They ship in the
APK's assets **and** are served from a repository at runtime, so the same file is both what the app
ships with and what it can be corrected by — no app update required. `normalization.json` is the exception:
it is read from the assets alone.

### Where schemas live (`remote-schemas/`, `:core:services`)

Every schema in the family lives in one folder at the repo root:

```
remote-schemas/commander/   read by vox-commander
remote-schemas/expenses/    read by vox-expenses
remote-schemas/shared/      for a schema that more than one app reads; holds none
```

**The folder is the list.** An app's `copyShippedSchemas` Gradle task is a `Sync` that runs in every build:
it copies `<its own>/*.json` and the signed `manifest.json` into `src/main/assets/schemas/`, and removes
what has left the folder. Nothing names individual files — dropping a JSON
into a folder ships it, and moving it between folders changes which apps read it. A file in `shared/` is in
no APK: it would reach an app by a fetch alone.

`SchemaRepo` in `:core:services` holds the arrangement in one place: `DEFAULT_BASE_URL` (the
repository serving the schemas when nothing else is configured), `FOLDER`, `ASSET_FOLDER`, `SHARED`,
and `appFolder` — set once by each `Application` before any registry starts, so one app cannot fetch
another's files. **Each app can follow its own schema repository**, which is what makes a fork usable
without touching the apps.

### Signing: schemas are dynamic, but not substitutable

These files are fetched and adopted **unattended at every launch** (`useRemoteSchemas` defaults to
`true`), and they declare engine endpoints — where the app sends speech and the user's own API keys —
and 109 model download URLs. Whoever can serve that path could redirect all of it at the next launch,
with no app update and nothing for a user to accept. The SHA-256 in `RemoteSchema`
compares a download with the copy in force and the saved one: it answers "did this change?", never "is
this genuine?".

The apps embed an ECDSA P-256 public key (`SchemaSignature`) and the repository publishes
`remote-schemas/manifest.json` — every schema path and its hash — with `manifest.json.sig` over it.
One signature covers the whole manifest, so adding or removing a file is as detectable as editing one.

| Situation | Result |
|---|---|
| Official repo, signed | adopted, `Source.ACCEPTED` |
| Official repo, unsigned or tampered | **refused**, `Refreshed.Unsigned`; the current copy stays |
| Official repo, replayed older manifest | **refused** — the manifest's `serial` is lower than the last accepted (an equal one passes) |
| A fork the user configured | adopted, `Source.UNVERIFIED`; an empty `<file>.unverified` beside the saved copy keeps it so after a restart |
| An exact mirror serving the original manifest | adopted as **signed** — the signature travels with the files, not the host |

The point is provenance, not content: a schema may say anything, which is the feature — what the
signature establishes is that a third party cannot say it. A fork is accepted precisely because the
user chose that URL, and marked so the distinction is visible.

Two details that make it hold:

- **A fresh install has a rollback floor.** The signed manifest ships inside the APK, and `init`
  takes `max(remembered, shipped)` — otherwise a first launch would start at serial 0 and accept any
  old validly-signed manifest, which is the launch an attacker would target.
- **Signing is local, never CI.** The release keystore has to be a repository secret; putting the
  schema key beside it would mean one account compromise yields both a malicious APK and malicious
  schemas. `verify-schemas.yml` only checks the committed result — see `BUILD_AND_RELEASE.md`.

### Model integrity: `sha256` beside the URL

A signed schema vouches for a URL, not for the bytes at it. So a model entry may declare a `sha256`,
which — because the schema itself is signed — inherits that signature's authority:

```json
{ "id": "base", "path": "https://…/ggml-base.bin", "sha256": "60ed5bc3…" }
```

`ModelDownloader` checks it at the one choke point every download passes through, before the artefact
reaches a native parser, and deletes what does not match. **Absent means unverified and stays
supported** — a download that worked yesterday must work today — though all 109 model URLs carry the
field. `./scripts/vox schemas hash-models [engine]` fills it in by fetching each model once.

For an address on the host `github.com` `RemoteSchema` fetches each file from
`<repo>/main/remote-schemas/<folder>/<file>` (another branch when the configured URL ends in `@<branch>`).
Any other address is taken as it stands, an `@` in it included: `<repo>/remote-schemas/<folder>/<file>`.
Whether it is the official repository goes by the owner and the name, in any case, on `github.com` and on
`raw.githubusercontent.com` alike, so no other spelling of its address passes for a fork.
A server that stays silent for 10 seconds counts as unreachable. The file is compared by hash with the copy
in force and with the one that the app saved. A copy that differs from either, *still parses*, is not empty, is not refused for want of a signature
and that its registry can take is written to the app's `filesDir` and becomes the source of truth; one that
the registry throws on is refused, whether it was just fetched or is the saved one. Whether the repository is asked is the user's choice: turning it off
deletes the saved copies, and the bundled schemas apply again (`SchemaUpdatesSection` in
`:core:design`). `validate-schemas.yml` validates the folder on any push that touches it.

### models.json

**Location**: `remote-schemas/commander/models.json` → copied to assets by `copyShippedSchemas`
(a `preBuild` dependency, and the one prep task `-PvoxSkipNativePrep` does *not* skip, because the
schema tests read the generated assets)

**Parsed by**: `RemoteModelRegistry` (`data/remote/RemoteModelRegistry.kt`)

**Contents**:
- `schema_version` — Integer marking the file format generation (adoption itself is decided by content hash — see `RemoteSchema`)
- `prompts.standard_nlu` — The NLU system prompt sent to LLM interpreters (OpenAI, Local LLM). Contains sentence anatomy rules, domain/action taxonomy, and JSON output format
- `engines` — Map of engine key → engine definition. Each engine has `type`, `is_multilingual`, `extension`, a `capabilities` list, and a `models` array:
  - `stt_whisper` — Whisper.cpp models (tiny, base, small) with download URLs and sizes
  - `wake_vosk` — Vosk models (`voice` + `wake_word`); capabilities include `calibration`, `wake_word_text`, `model_download`
  - `wake_openwakeword` — OpenWakeWord ONNX models (bundled); capabilities `builtin_models`, `custom_model_import`
  - `wake_porcupine` — Porcupine built-in keywords (virtual, no file); capabilities `builtin_keywords`, `builtin_models`, `requires_api_key`
  - `nlu_llm` — Local LLM (GGUF) models
  - `nlu_llm_litertlm` / `nlu_llm_task` — the opt-in second local engine (LiteRT-LM, behind the
    Google-services consent toggle), in its two file formats: `.litertlm` bundles and `.task`
    bundles. Each engine's `backend` field is what routes its keys to that interpreter
  - `piper_tts` — Piper TTS voice models (language, speaker, download URL)

  Every model entry carries the same key set (`id, label, path, size_mb, size_label, lang_code, engine_type, is_remote`) — `null` where unused — for a uniform structure. A model with a download URL also carries `sha256`.

**Hot-reload**: At startup, `RemoteModelRegistry` fetches `models.json` from `modelRepoBaseUrl` through `RemoteSchema` — adoption is by content hash against the copy saved from the repository, gated on the signed manifest and its anti-rollback serial, exactly as for every other schema.

### search_definitions.json

**Location**: `remote-schemas/commander/search_definitions.json` → copied to assets by `copyShippedSchemas`

**Parsed by**: `SearchProviderRegistry` (`domain/search/SearchProviderRegistry.kt`)

**Contents**:
- `schema_version` — Integer marking the file format generation (adoption is by content hash)
- `categories` — Array of category definitions:
  - `category` — "general", "news", "knowledge", "weather"
  - `defaultProvider` — The provider that answers until the user picks one. While the key that a provider needs is missing, one of the category that needs none answers in its place
  - `providers` — Array of provider definitions:
    - `name` — Provider display name
    - `endpoint`, `queryTemplate` — API URL and the template of the query behind it
    - `requiresApiKey`, `requiresLocation` — Boolean
    - `responseType` — Response type ("json", "xml", "html")
    - What to read out of the response: `resultPath` with `jsonFields`, or `fieldMappings`, for JSON; `resultPattern`, a regular expression, for XML and HTML
    - `providerType` — `openai_chat` for a chat model that answers a `promptTemplate` instead

**Hot-reload**: through `RemoteSchema`, as for `models.json`. The copy from the repository is stored in `filesDir/search_definitions.json`; without a usable one the assets copy applies.

**Adding a new search provider**: Just add a new entry to `search_definitions.json` — no code changes needed. `DynamicSearchProvider` (`domain/search/DynamicSearchProvider.kt`) creates providers from JSON definitions at runtime.

### intents.json

**Location**: `remote-schemas/commander/intents.json` → copied to assets by `copyShippedSchemas`

**Parsed by**: `IntentCatalog` (`domain/intent/registry/IntentCatalog.kt`) — loads through `RemoteSchema`, like `SearchProviderRegistry`.

**Purpose**: The catalog of standard Android intents probed per installed app. See §7 — `AppRegistry.KnownIntents.probeSupported()`/`probeMetadata()` iterate this catalog.

**Contents**:
- `schema_version` — Integer marking the file format generation (adoption is by content hash)
- `template_action_domains` — Map of `templateAction` → domain (`navigate`→`maps`, `search`→`audio`, `send`→`messaging`)
- `taxonomy` — The NLU vocabulary: `domains` (list), `actions` (flat list), and `actions_by_domain` (map). This is the domain/action list fed to the NLU prompt and the Rules UI. `IntentTaxonomy` keeps the domain/action *constants* (handlers dispatch on them) but reads these *lists* from here via `IntentCatalog`, with a single seed fallback in `IntentCatalog`. Adding a vertical to the LLM's vocabulary is a JSON edit (a satellite registers its own domain without one); it routes via `GenericLaunchHandler` unless it needs a bespoke handler.
- `intents` — Array of intent definitions: `action` (the literal Android action string, e.g. `android.intent.action.VIEW`), `probe_uri`, `uri_template` (with `{query}`/`{destination}`/`{contact}` placeholders), `label`, `template_action`, `requires_query`, `mime_type`

`intents.json` is thus the **capability manifest**: what verticals exist (taxonomy) + what any app can be asked to do (intents).

**Hot-reload**: fetched from the remote repo at startup and by *Check now* under Settings → General → Schema updates, same mechanism as `models.json`/`search_definitions.json`. If the JSON is missing/unparseable, a compact hardcoded seed (core routing intents) keeps the app functional.

**Adding a probeable intent**: add an entry to `intents.json` — no code change. `IntentCatalogTest` is a golden test asserting each SDK action constant is transcribed byte-exact (a mistyped literal would silently never match).

### normalization.json

**Location**: `remote-schemas/commander/normalization.json` → copied to assets by `copyShippedSchemas`

**Parsed by**: `TextNormalizer` (`domain/voice/TextNormalizer.kt`) — reads the asset copy (`schemas/normalization.json`) alone, so a change to the file reaches an install with an app update

**Purpose**: Prepares a text for speech. `TtsManager` passes every text through it on the way to the TTS engine, so that symbols and number formats are spoken as words: "rock & roll" as "rock and roll", "5-10" as "5 to 10".

**Contents** — 3-layer priority-based rule pipeline per language:

```json
{
  "schema_version": 1,
  "en": {
    "layer_1_replacements": {
      "rules": {
        "&": "and",
        "%": "percent"
      }
    },
    "layer_2_regex": {
      "rules": [
        { "pattern": "(?<!\\d)(\\d+)-(\\d+)\\b", "replacement": "$1 to $2" }
      ]
    },
    "layer_3_cleanup": {
      "rules": {
        "\\s{2,}": " "
      }
    }
  },
  "ro": { ... }
}
```

- **Layer 1 — Static replacements**: Substitutions of symbols and abbreviations. Applied first.
- **Layer 2 — Ordered regex**: Interceptors and sweepers with word boundary locking. Applied in order (array order matters).
- **Layer 3 — Cleanup**: Final regex pass for whitespace normalization and residual fixes.

**Loading**: `TextNormalizer.load(context)` reads from assets when `TtsManager` starts. Supports `reload()` for testing. Rules are compiled into `Pattern` objects and cached per language.

### virtual_models.json

**Location**: `remote-schemas/commander/virtual_models.json` → copied to assets by `copyShippedSchemas`

**Parsed by**: `RemoteModelRegistry` — merged under the same engine catalogue as `models.json`, so
one lookup answers for every engine regardless of which file declared it. `models.json` describes
what can be downloaded and run; `virtual_models.json` describes services that need no file.

**Contents** — the engines with no downloadable model:

| Engine key | Declaration |
|---|---|
| `GOOGLE` | Android's on-device speech recognition — `runtime: "android_local"`, capability `google_service` |
| `WHISPER_API` | OpenAI's hosted Whisper STT — `runtime: "cloud"`, capability `requires_api_key` |
| `OPENAI` | OpenAI GPT chat completions — `runtime: "cloud"`, capabilities `requires_api_key`, `multimodal`, `long_prompt` |
| `android` | The platform TTS — `runtime: "android_local"` |

The consent toggles (§11) gate these **by declaration, not by name**: `cloudIntelligenceEnabled`
covers whatever declares `runtime: "cloud"`, `googleServicesEnabled` whatever declares the
`google_service` capability — so an engine added to this file is gated correctly with no code change.

### media_services.json

**Location**: `remote-schemas/commander/media_services.json` → copied to assets by `copyShippedSchemas`

**Parsed by**: `MediaServiceRegistry` (`domain/media/MediaServiceRegistry.kt`)

**Contents** — the backends that can answer "play this video": `piped`, with its
interchangeable `endpoints` (one service, several public hosts, any of which can answer — and any of
which can go away; replacing one is a schema edit, not an app release), a `probe_url` for connection
tests, and the region list the settings picker offers; and `newpipe`, declared
`runtime: "device_builtin"` — a compiled-in library parsing YouTube on-device, with no endpoint a
schema could carry. `PipedSearchHelper` reads `MediaServiceRegistry.endpoints(...)` (§8).

### Build Integration

`copyShippedSchemas` ships every schema. It is a `Sync` that runs in every build: it copies `remote-schemas/commander/*.json`
and the signed `manifest.json`, so a fresh install has its
rollback floor, into `vox-commander/src/main/assets/schemas/`, and removes from there what has left the
folder. The folder is the list: nothing
names individual files, so adding a schema means dropping a JSON into the folder.

`preBuild` depends on `autoCompileWhisper` and `autoCompileLlama` (both skipped
by `-PvoxSkipNativePrep`, for verification builds that only need the Kotlin to compile) and on
`copyShippedSchemas` (never skipped — the schema tests read the generated asset copies).

---

## 18. Dependency Graph

### Core Dependencies

| Dependency | Version | Purpose |
|------------|---------|---------|
| Jetpack Compose BOM | (via libs.versions) | UI framework |
| Material 3 | (via BOM) | Design system |
| Vosk Android | (via libs.versions) | Wake word + STT |
| Whisper.cpp | (submodule, CMake) | On-device STT |
| sherpa-onnx | (JitPack, `vox-commander/build.gradle.kts`) | Piper TTS |
| llama.cpp | (submodule, CMake) | On-device LLM inference (GGUF, GBNF grammar sampling) |
| LiteRT-LM | (via libs.versions) | On-device LLM inference (`.task`, `.litertlm`) |
| Picovoice Porcupine | (`vox-commander/build.gradle.kts`) | Wake word engine |
| OpenWakeWord | (submodule, vendored fork — `:core:wakeword`) | Wake word engine, RMS silence-gate patched |
| ONNX Runtime | (`core/wakeword/build.gradle.kts`; the version sherpa-onnx bundles, whose copy ships — see BUILD_TIME_DEPENDENCIES.md) | ML inference for OpenWakeWord |
| Spotify App Remote | (local AAR) | Spotify media control |
| NewPipe Extractor | (JitPack, via libs.versions) | YouTube search/parsing |
| OkHttp | (via libs.versions) | HTTP client |
| Retrofit | (via libs.versions) | API client |
| Gson | (via libs.versions) | JSON serialization |
| DataStore Preferences | (via libs.versions) | Settings storage |
| Security Crypto | (via libs.versions) | Encrypted preferences |
| Room | (via libs.versions) | FastMap rules database |
| Apache Commons Compress | (`vox-commander/build.gradle.kts`) | Piper model extraction (.tar.bz2) |
| ProcessPhoenix | (`vox-commander/build.gradle.kts`) | App restart |
| Browser | (`vox-commander/build.gradle.kts`) | Chrome Custom Tabs (Spotify OAuth) |

### Build Tasks

| Task | Description |
|------|-------------|
| `autoCompileWhisper` | Checks whisper.cpp upstream and recompiles via CMake when stale |
| `autoCompileLlama` | Checks llama.cpp upstream and recompiles via CMake when stale |
| `autoCheckVosk` | Checks for a newer Vosk version on Maven Central |
| `autoCheckNewPipeExtractor` | Checks for a newer NewPipeExtractor on JitPack |
| `autoCheckOpenWakeWord` | Checks for a newer OpenWakeWord upstream tag and whether the patches would still apply (see [§2 OpenWakeWord Fork & Sync](#openwakeword-fork--sync)) |
| `copyShippedSchemas` | Syncs `remote-schemas/commander/*.json` and the signed `manifest.json` into `src/main/assets/schemas/` |
| `checkUpstream` | Runs every upstream check that `scripts/check_upstream.sh` lists, at once |

Only the two compile tasks (skipped by `-PvoxSkipNativePrep`) and `copyShippedSchemas`
(unconditional) are `preBuild` dependencies. The `autoCheck*` tasks and `checkUpstream` are
on-demand only — upstream movement is a maintenance fact delivered by the scheduled sync workflows
(§2), not a build fact.

### Repositories

- **Google Maven** — AndroidX, Compose
- **Maven Central** — OkHttp, Retrofit, Gson, Apache Commons, ONNX Runtime, Vosk
- **JitPack** — sherpa-onnx, NewPipe Extractor
- **Maven Central** — Porcupine (`ai.picovoice:porcupine-android`)

OpenWakeWord is vendored as source (`:core:wakeword`, patched) rather than resolved from JitPack, with
its pristine upstream tracked via a git submodule. See [§2 OpenWakeWord Fork & Sync](#openwakeword-fork--sync).

---

## 19. Vox Apps Ecosystem (Cross-App Contract)

VoxCommander doubles as a **local plugin hub** ("micro-OS for offline plugins"): companion
*satellite* apps declare voice capabilities and Commander routes commands to them. There is **no
runtime coupling** — each app is an independent product; what joins them is a wire contract, which
the apps here share as one library.

> This section covers the architecture from Commander's (the consumer's) side. For a hands-on,
> copy-pasteable "build a new satellite from scratch" tutorial — Gradle setup, manifest snippets,
> a complete `VoxCommandReceiver` example, and a debugging checklist — see
> [`docs/SATELLITE_APP_GUIDE.md`](SATELLITE_APP_GUIDE.md).

### The contract module (`:core:ipc`)

A small Android library (`com.voxapps.ipc`), compiled into each app (like `:core:design` for
theming). At its centre is the wire protocol, DTOs and constants. A third-party developer can
integrate by mirroring these strings locally; nothing forces a dependency. Beside it stands what the
apps would otherwise each write for themselves: the discovery (`VoxAppsDiscovery`), the clients of
the request-response ops (`VoxDataTransferClient`, `VoxCapabilityClient`), and `VoxLlmRequestQueue`
with the durable pending-request Room entity/DAO — see
[Durable delivery: the pending-request queue](#durable-delivery-the-pending-request-queue-voxllmrequestqueue).

| Type | Purpose |
|------|---------|
| `VoxIpc` | Constants: actions (`ACTION_COMMAND`, `ACTION_SPEAK`, `ACTION_LLM_PROCESS`, `ACTION_LLM_RESULT`, `ACTION_OCR_RESULT`, `ACTION_SCHEMA_CHANGED`, `ACTION_CAPABILITY_QUERY`), extras, ops (`OP_CREATE`, `OP_READ`, `OP_PING`, `OP_GET_SCHEMA`, `OP_GET_FIELD_SCHEMA`, `OP_EXPORT`, `OP_IMPORT`, `OP_SYNC_EXPORT`, `OP_SYNC_MERGE`, `OP_MEDIA_CONTROL`, `OP_LIST_SYNC_PEERS`, `OP_ENQUEUE_PUSH`), capability meta-data keys (`META_DOMAIN`, `META_ACTIONS`, `META_LABEL`, `META_NLU_HINT`, `META_OCR_TASK`), the six shared `com.voxapps.vox.permission.*` constants |
| `VoxCommand` | Command envelope, from Commander and from every other app that sends an op, with `toJson()`/`fromJson()` (org.json): the `op` and optional fields. `text`/`title`/`category` carry what a create says, and `text` also the payload of an import or a merge; VoxConnect routes a command by its `domain`; `exportScope`, `includeSecrets`, `includePhotos` and `acceptsTextUri` belong to an export, `importMode` and `textUri` to an import, `mediaAction` to a media control. `dateFrom`/`dateTo` narrow an `OP_READ` to the day that Vox Calendar asks about (see below). `since`, `scopeNames`, `uids`, `cursor` and `limit` belong to `OP_SYNC_EXPORT`, `sourceDeviceId`/`sourceDeviceName` to `OP_SYNC_MERGE` (see [Peer-to-peer device sync](#peer-to-peer-device-sync-op_sync_export--op_sync_merge) below) and `peerId`/`sourcePackage`/`uids` to `OP_ENQUEUE_PUSH`. A field that the receiver of an op does not read changes nothing |
| `VoxResult` | The reply to a `VoxCommand` or a capability query (`ok`, `text`; an export adds `attachmentUri`/`secondaryAttachmentUri`, and `textUri` in the place of a `text` that is too large; an import adds `textUriRead`) — for a read the notes payload, or a spoken "locked" message; for `OP_GET_SCHEMA` a `VoxSatelliteSchema` JSON in `text` (see [Collapsed satellite extraction flow](#collapsed-satellite-extraction-flow-voxsatelliteschema) below) |
| `VoxSatelliteSchema` | A satellite's extraction contract: `needsExtractionPass`, `promptTemplate` (with an `{{INPUT}}` placeholder), `fieldSchemaVersion`, `taskId` — see below |

### Capability advertising & discovery (the handshake)

A satellite declares an **exported** `BroadcastReceiver` for `ACTION_COMMAND`, guarded by a
`signature`-level custom permission (`com.voxapps.vox.permission.COMMAND` — shared across every Vox
app, declared once in `:core:ipc`'s own manifest and folded in via manifest merger, not a per-app
name), with `<meta-data>` describing what it handles:

```xml
<receiver android:name=".receiver.VoxCommandReceiver" android:exported="true"
          android:permission="com.voxapps.vox.permission.COMMAND">
    <intent-filter><action android:name="com.voxapps.action.VOX_COMMAND"/></intent-filter>
    <meta-data android:name="com.voxapps.vox.domain"   android:value="notes"/>
    <meta-data android:name="com.voxapps.vox.actions"  android:value="create,read"/>
    <meta-data android:name="com.voxapps.vox.label"    android:value="Notes"/>
    <meta-data android:name="com.voxapps.vox.nluHint"
               android:value="If the user names a target list/category, put that category name in the category field; otherwise category=null."/>
</receiver>
```

`nluHint` is optional — see [Domain-specific NLU hints](#domain-specific-nlu-hints-nluhint) below.

On the Commander side:

- **`VoxAppsDiscovery.discover()`** — `queryBroadcastReceivers(ACTION_COMMAND, GET_META_DATA)`, reads
  each app's advertised `domain`/`actions`/`label`, and computes **`isFirstParty`** via
  `PackageManager.checkSignatures(self, target) == SIGNATURE_MATCH` (same developer key = native app).
- **`VoxSatelliteRegistry`** — a `StateFlow<List<VoxAppInfo>>` rebuilt by `refresh(context)`, called at
  **warmup** (`AppContainer.init`) and from the Integrations screen. It's the single dynamic source of
  truth for "which app owns which domain".
- **Dynamic NLU taxonomy** — `IntentCatalog.taxonomyDomains()/taxonomyActions()/taxonomyActionsForDomain()`
  merge the registry's domains/actions on top of the JSON/seed vocabulary, so the LLM can emit a
  satellite domain only when a satellite for it is installed. **Satellite verticals are NOT defined in
  `intents.json`.**
- **`OP_PING`** — a live handshake (ordered broadcast, expects `VoxResult.ok`) used by the Integrations
  UI to show a "Contract verified" status.

### Command bus (transport)

Ordered broadcasts over Binder — no Activity, no ContentProvider, no NLU on the satellite side:

- **create** — `sendBroadcast(ACTION_COMMAND, setPackage(pkg), EXTRA_PAYLOAD=VoxCommand.toJson())`,
  fire-and-forget (append; never wakes the UI).
- **read** — `sendOrderedBroadcast(..., resultReceiver)`; the satellite `goAsync()`s, reads its DB,
  and returns `VoxResult` in `setResultData`; Commander speaks it via `TtsManager.speak`, which
  already carries the user's rate/pitch/voice/language. The **TTS hook** (`TtsHookReceiver` →
  `TtsHookService` → `TtsManager.speak`) opens the same voice to other apps as `ACTION_SPEAK`; its
  permission `com.voxapps.commander.permission.SPEAK` is signature-level, so only an app signed with
  Commander's key can ask Commander to speak.

Payloads are **plaintext over Binder** by design: Binder IPC is kernel-mediated and invisible to other
apps; encryption *at rest* stays the satellite's concern (e.g. Vox Notes uses SQLCipher). Encrypting the
payload would require sharing keys across apps and break their independence.

### Domain-specific NLU hints (`nluHint`)

`models.json`'s `SATELLITE OVERRIDE` prompt rule (see [§4 Prompt System](#prompt-system-promptproviderkt))
only covers behavior that's universal to *any* companion-app domain (create/read stripping semantics).
Anything domain-*specific* — e.g. Vox Notes' spoken `category` field — is instead declared by the
satellite itself, via the optional `com.voxapps.vox.nluHint` meta-data key, so that Commander's shared
prompt never needs a per-app edit:

- **`VoxAppsDiscovery`** reads `META_NLU_HINT` alongside domain/actions/label during discovery and stores
  it on `VoxAppInfo.nluHint`.
- **`PromptProvider.buildSatelliteHints()`** filters `VoxSatelliteRegistry.apps` down to installed
  satellites with a non-blank hint, and appends one line per app under a `Domain-specific extraction:`
  section, after the rules — e.g. `- notes: If the user names a target list/category, put that category
  name in the category field; otherwise category=null.`
- This scales to any number of satellites at negligible prompt-size cost (one short line each) and,
  more importantly, means that a new satellite never requires touching `models.json` — it declares
  its own hint, as Vox Notes, Vox Expenses and Vox Calendar do.

### Routing hierarchy (`SatelliteHandler` + `SatelliteRouting`)

When several apps advertise the same domain (e.g. Vox Notes **and** a third-party OpenNotes both handle
`notes`), `SatelliteRouting.pick(candidates, starredPkg, explicitPkg)` — a **pure, unit-tested** function
— decides, in order:

1. **Explicit** — an app named in the utterance ("save in OpenNotes"), if it's a candidate.
2. **User star** — the default the user set in **Settings → Default Apps** (`AppResolver` reads
   `defaultAppPackages[domain]`; satellite domains are listed there). `IntentRouter` resolves this
   into `resolvedApp` before the handler runs, so it's honored automatically.
3. **First-party** — a candidate with `isFirstParty == true` (same signing key as Commander). Vox Notes
   beats a third-party alternative **silently** — signature-based, so it can't be spoofed by app name.
   Requires every first-party app to actually share one release signing certificate (see
   [Satellite App Guide §8.1](SATELLITE_APP_GUIDE.md#81-signature-level-permissions-are-the-entire-trust-mechanism))
   — every app must sign with the **same** alias (`vox-apps`) in the shared keystore, because two
   aliases in one keystore file are unrelated key pairs and this check then returns `false` between
   apps in release builds, silently.
4. **Single third-party** — exactly one candidate → route to it.
5. **2+ third-party, no star** — route to the first discovered and flag `ambiguous`, which is
   logged; nothing asks the user which app was meant.

The **Integrations → Vox Apps** section lists discovered apps with their `domain • actions`, a
**First-party / Third-party** badge, and the live ping status.

### Generic LLM hook (`ACTION_LLM_PROCESS` / `ACTION_LLM_RESULT`)

The create/read command bus above only covers a satellite's own domain data. Several satellite
features (Vox Notes' category/note-duplicate cleanup, the cleanup of a scan's OCR text in Notes,
Expenses and Calendar) need something different: *ask Commander's LLM to process an arbitrary
prompt*, without Commander needing to understand what the feature is. That's the generic LLM hook —
a second, parallel bus, symmetric to the command bus but carrying opaque prompt/result payloads
instead of structured notes data:

- **Request** — a satellite broadcasts `VoxIpc.ACTION_LLM_PROCESS` with a
  `VoxLlmRequest{sourcePackage, task, promptText, data, attachmentUri?}` JSON in
  `EXTRA_LLM_PAYLOAD`, guarded by the signature-level, shared
  `com.voxapps.vox.permission.LLM_PROCESS` permission. `task` and `promptText` are entirely owned by
  the caller — Commander never parses or validates them.
- **`LlmHookReceiver`** does only fast parse/validate work — the request payload is staged to a
  cache file (WorkManager `Data` has a hard 10 KB cap that a large prompt exceeds), deleted only on
  a terminal outcome so an OS-stopped worker's reschedule can re-read it — then hands off to a
  one-time **`LlmHookWorker`** (`WorkManager`, not a plain `Service`, which Android can refuse to
  start while Commander has no visible UI). The job is expedited, so that an OEM's background
  management is less likely to block it in that state; beyond the quota for expedited work it runs as
  ordinary work.
- **`LlmHookEngineSelector.run(promptText)`** routes the raw prompt to whichever engine is currently
  configured as the user's primary AI processor (`aiProcessor` setting — the same selection
  [`IntentDecisionMap`](#4-natural-language-understanding-nlu) uses for its L2 step), calling
  `AssistantEngine.rawPrompt()` directly with **no L1/L3 fallback cascade** (this hook always targets a
  single, currently-selected engine, not the triple-brain pipeline). A cloud engine choice is
  refused when cloud intelligence consent is off. On an OpenAI failure the reply carries
  `OpenAiInterpreter.lastErrorReason`: a missing key, a bad/revoked key, a rate limit, a transient
  5xx, any other HTTP code by its number, a timeout or a network error.
- **`LocalLlmInterpreter` serializes every call** (`processCommand`/`rawPrompt`) through a `Mutex` —
  the interactive `processCommand` under a 90s timeout, `rawPrompt` under a 300s budget that covers
  both the mutex wait *and* the run (a hook call queued behind a long voice command would otherwise
  time out before its own work started; a burst of queued hooks fails fast as busy instead of
  stacking up forever). The `Mutex` is the interpreter's only synchronization: it's a process-wide
  singleton with a check-then-act `setupLlm()`, and without serialization a burst of concurrent
  callers (e.g. Expenses' "Force-check notifications now" forwarding several matched notifications
  at once) means N concurrent, memory-heavy model loads. A failed `rawPrompt` records
  `lastErrorReason` — engine busy (did not finish within the budget), model not available (not
  downloaded or failed to load), generation failed, or no local model selected — which
  `LlmHookEngineSelector` reports as `Local engine: <reason>`, symmetric to the OpenAI error path
  above.
- **The raw-reply budget is measured, not flat.** A raw-prompt completion reserves a
  2048-token output ceiling; when the prompt plus that reservation does not fit the per-sequence
  capacity, the native rejection carries the measured token counts and the call retries once with
  the exact remainder — below a minimum remainder the prompt has swallowed the context and the
  call fails honestly. Every number involved is a measured token count, never a character-based
  estimate.
- **Reply** — `LlmHookWorker` applies only generic cleanup (`NluIntentParser.cleanGenericOutput`,
  stripping markdown/prose fences) to the LLM's raw text, wraps it in a `VoxLlmResult{task, status,
  rawJson}`, and delivers it as an **explicit-intent** broadcast (`ACTION_LLM_RESULT`, targeted at
  `sourcePackage`) — only after re-checking `checkSignatures(..) == SIGNATURE_MATCH` against the
  requester, so a reply is never sent to an unrelated package. The satellite's own `LLM_RESULT`
  signature permission guards receipt on its end.
- Because Commander never interprets `task`/`promptText`/`rawJson`, a satellite can add a brand-new
  LLM-backed feature (prompt design, result parsing, and applying the result) with **zero Commander
  changes** — it just picks a new `task` string.

```
satellite ──VoxLlmRequest{sourcePackage,task,promptText}──▶ LlmHookReceiver ──▶ LlmHookWorker
                                                                                      │
                                                                    LlmHookEngineSelector.run(promptText)
                                                                                      │
satellite  ◀───────── VoxLlmResult{task,status,rawJson} ── explicit intent, signature-checked ┘
```

### Durable delivery: the pending-request queue (`VoxLlmRequestQueue`)

The generic LLM hook above is fire-and-forget: a plain `sendBroadcast` with no delivery
confirmation. A request can get lost in two ways, and the queue answers both:

- **Android's stopped-app broadcast gate.** An app the OS considers "stopped" (force-stopped, never
  opened, or put into that state by an OEM's background management) receives a broadcast only if the
  sender set `Intent.FLAG_INCLUDE_STOPPED_PACKAGES` — `setPackage()` targeting alone does not bypass
  this. `voxBroadcast(action, packageName)` in `:core:ipc` builds every intent of the bus and sets the
  flag, which tells the OS to wake the target and deliver anyway: the queue's `ACTION_LLM_PROCESS`, the
  `ACTION_LLM_RESULT` of Commander, the `ACTION_OCR_RESULT` of Vision, and each command and query.
- **No delivery confirmation.** Even with the flag, Commander might not be installed yet, or could
  be killed mid-processing. `VoxLlmRequestQueue` (`core/ipc/src/main/java/com/voxapps/ipc/`) adds
  durability: `enqueueAndSend()` persists a `PendingLlmRequestEntity` row (Room) **before**
  attempting delivery, so a dropped broadcast is recoverable instead of silently lost.
- **One pending row per request identity.** `enqueueAndSend()` dedupes on (source package, target
  package, base task, `data`): every capture path that can rediscover the same work — a listener
  reconnect, a manual force-check, a periodic sweep — funnels through here, and a re-enqueue of a
  request that already has a pending row re-sends the stored row and returns its existing `requestId`
  instead of minting a fresh one (each rediscovery would otherwise hold its own live row,
  independently processed and independently answered). `data` is the text that the prompt was built
  from, and it is what tells two requests apart under a task that names only their kind, as that of a
  spoken note does. A job over a whole list, a search for duplicates or a merge of all categories, is sent
  as `VoxRequestKind.WHOLE_LIST` and takes the place of its own earlier rows, since the list changes and
  the later job sees all of it. A merge of the categories that a person ticked is not one. Rows past the retry cap dedupe too — an explicit re-enqueue
  is exactly the manual retry that should reach a dormant row.

```
satellite: queue.enqueueAndSend(task, promptText, ...)
   │
   ├─▶ INSERT pending_llm_requests (requestId, payloadJson, attemptCount=1, ...)   [durable]
   │
   └─▶ sendBroadcast(ACTION_LLM_PROCESS, FLAG_INCLUDE_STOPPED_PACKAGES, task="...:<requestId>")
                                                                                          │
                                                              (Commander processes, replies)
                                                                                          │
satellite's LlmResultReceiver ◀── VoxLlmResult{task="...:<requestId>", status, rawJson} ──┘
   │
   ├─▶ VoxLlmRequestQueue.splitRequestId(result.task) → (originalTask, requestId)
   ├─▶ queue.markFulfilled(requestId)   — DELETE the pending row (an error reply settles the request
   │                                      too, but for Expenses' notification capture, which takes
   │                                      it for an outage and leaves the row to the retry below)
   └─▶ per-task-type handling, keyed on originalTask

PendingLlmRequestRetryWorker (WorkManager, every 15 min — the platform's minimum periodic interval):
   for each row with lastAttemptAt older than 5 min and attemptCount < 50:
      increment attemptCount, re-dispatch with the same requestId
   (without a network it does so only where Commander's engine runs on the device: a remote one could
   not answer, and the attempts would be spent for nothing)
   (a row that exhausts 50 attempts — ~12.5h at this cadence — is left in place, not deleted, so
   it stays inspectable rather than silently vanishing)
```

**The `requestId` tagging convention** is what keeps Commander out of all this: `enqueueAndSend()`
appends a fresh UUID as the trailing `:`-delimited segment of `task` (the encoding that senders also
use for other metadata, e.g. the notification-key/bank segments in Vox Expenses'
`PaymentNotificationListenerService`). Since `VoxLlmResult.task` round-trips its input verbatim —
Commander never interprets `task`, only echoes it back — the requestId comes back for free.
`VoxLlmRequestQueue.splitRequestId()` peels that trailing segment off (recognizing it by UUID shape;
a task with no such segment is returned unchanged), and a per-app `LlmResultReceiver` calls it
first, ahead of its `when` over the task types.

**Not gated on Commander being installed.** `enqueueAndSend()` durably inserts and attempts dispatch
regardless of `VoxAppsDiscovery.isCommanderInstalled()` — a send to a genuinely uninstalled package is
a harmless no-op. This means "Commander installed later" self-heals for free via the next scheduled
retry pass, with no `PACKAGE_ADDED` listener needed.

**Per-app wiring** — each app's own `@Database` includes `PendingLlmRequestEntity::class` in its
`entities` list and exposes `abstract fun pendingLlmRequestDao(): PendingLlmRequestDao` (the entity/DAO
interface live once in `:core:ipc`; Room generates the DAO implementation wherever the concrete
`@Database` is compiled — a standard supported pattern for library-module entities, not a
cross-process shared table). Each app also registers `PendingLlmRequestScheduler.ensureScheduled(this)`
in its `Application.onCreate()`, alongside its other `WorkManager` schedules.

**Auto-accept is gated on identifiability** — on the notification-capture path,
`NotificationExpenseFlow.commit()` files an answered capture (`autoAcceptNotificationExpenses`) only
when its record has a title or a vendor. A title that the answer leaves out becomes the name of the
default category, so an answer that names neither is filed under that name, and the gate holds one
back only where the app has no category at all. A record with neither identifies nothing — filing it
would create an anonymous record the user can only puzzle over — so it goes to the pending-review
list instead, where approving it is a human call.

### Collapsed satellite extraction flow (`VoxSatelliteSchema`)

Voice commands to a satellite with a real structured schema (Expenses, Calendar) need **two** LLM
calls: Commander's own classification call (produces the anatomy-based `NluIntent` — see
[§4](#4-natural-language-understanding-nlu)), then a domain-specific *extraction* pass that resolves
things the classification call can't (e.g. Expenses' distributive-vs-cumulative price
disambiguation, which needs the satellite's own category list and reasoning rules loaded to resolve
correctly). The level chosen for a satellite's voice flow decides whether it takes the second pass.
Expenses and Calendar ask a model by default. Notes does not, since the text that the classification
call yields already is the note; it takes the pass where the user chose the level that asks.

With the satellite's contract in its cache, Commander runs both calls in its own process and builds
the second from that contract:

- **The satellite declares its own contract.** `VoxIpc.OP_GET_SCHEMA` (same request-response channel
  as `OP_PING`/`OP_EXPORT`/`OP_IMPORT`) returns a `VoxSatelliteSchema`: `needsExtractionPass` (required,
  never defaulted — a missing value is a malformed-contract error state, not silently treated as
  `false`), `promptTemplate` (the satellite's full, self-owned prompt text — reasoning rules + field
  list + current dynamic context all pre-interpolated, with exactly one `{{INPUT}}` placeholder),
  `fieldSchemaVersion` (see KSP-generated schema below), and `taskId` (the satellite's own
  `LlmTasks` constant, so Commander can stamp the right value on the eventual `VoxLlmResult` without
  knowing anything about the satellite's task-naming scheme).
- **Fetched proactively, cached, never per-command.** Integrations → Vox Apps has a **Refresh**
  button (beside the Test/ping button) for each app that advertises `get_schema`. It calls
  `VoxSatelliteRegistry.refreshSchema()` — a Hub-style flash-retry (launch the satellite's own
  activity via `FLAG_ACTIVITY_NEW_TASK` to clear Android's "stopped" state, then retry) if the
  satellite isn't immediately reachable. The result is cached in `VoxSatelliteRegistry`
  (DataStore-backed, survives process death) and used for **every** subsequent voice command — no
  TTL, no automatic re-fetch, manual-refresh-only by design. The reason this is worth doing
  proactively rather than per-command isn't raw IPC latency (usually fine) — it's that these
  satellites are background companion apps normally launched *by* voice command rather than kept
  open, so the common case for a cold command is the satellite process being dead; without a cache,
  every such command would pay the flash-retry cost **on the voice-command hot path**.
- **Warm-cache dispatch.** `SatelliteHandler.create()` reads the cached schema. If
  `needsExtractionPass` is `false`, or no schema is cached yet, it sends the
  `VOX_COMMAND`/`OP_CREATE`, and the satellite's own flow takes it from there. If `true`, Commander
  substitutes `NluIntent.toDecompositionText()` (the *full* anatomy —
  action/subject/modifiers/context/target — not just `logicalSubject`) into `schema.promptTemplate`,
  runs the extraction call itself via `LlmHookEngineSelector`, and delivers the result via the
  **same** `ACTION_LLM_RESULT`/`VoxLlmResult` wire shape as the generic LLM hook — so a satellite's
  `LlmResultReceiver` consumes both alike. A warm-cache command costs zero live IPC for the
  extraction step itself and one fire-and-forget delivery broadcast at the end (no flash-retry
  there: that is only for the Refresh button's synchronous fetch). It starts a satellite that was
  force-stopped, but no queue row stands behind it, so nothing sends a result again that is lost for
  another reason.
- **The reply carries the question back.** On this path — and only on this path — Commander is the
  only side that saw what the model was asked about: the satellite handed over a template and
  Commander filled it. `VoxLlmResult.input` is that text, echoed on success and on error alike (a
  failed answer is still an answer to something, and a satellite that only learned its own question
  on success would have to handle two shapes of one event). Without it, anything a rule on the device
  could have settled from those words is unreachable by the time there is an answer to check it
  against, so every field has to be taken from the model whether or not a rule could have answered
  it. It is deliberately **not** echoed on the generic hook (§19's `LlmHookWorker` path): there the
  satellite composed the request and its own durable queue still holds the input under the request id
  (`VoxLlmRequestQueue.originalInput`, read before `markFulfilled` deletes the row) — echoing would
  be sending a satellite its own words back, and on a scan those words are a whole page crossing a
  broadcast. Absence therefore means the same thing on both paths: "I did not compose this."
- **Satellite-initiated cache correction.** The one exception to manual-only refresh: the cached
  schema goes wrong when something it was built from changes (e.g. Expenses auto-creating a category
  from a voice command, a user editing categories in Expenses' own UI, or choosing another level for
  the voice flow). Rather than Commander guessing at the new state, the satellite pushes a corrected
  `VoxSatelliteSchema` via `VoxIpc.ACTION_SCHEMA_CHANGED` (fire-and-forget, the one broadcast of the
  schema contract that the satellite starts) the instant the mutation commits;
  `SchemaChangedReceiver` auto-applies it to the cache immediately. A precise, verified-event push,
  not a poll or timer. It watches the names of the categories or calendars and the voice level
  alone. A change of the language, of Expenses' default currency or of the titles of Calendar's to-do
  lists, all of them part of a template, reaches the cache with the next push or Refresh. Calendar's
  template also holds the day on which it was composed, and until then "tomorrow" counts from that
  day.
- **KSP-generated field schema.** A `@VoxExtractionSchema(version)` annotation
  (`:core:schema-annotations`) plus a KSP `SymbolProcessor` (`:core:schema-processor`) generates a
  `Generated<ClassName>Schema` object — `VERSION`/`FIELD_SCHEMA_JSON` — from the annotated class's
  *primary constructor parameters only* (deliberately not `getAllProperties()`, which would also
  pick up computed fields like `Parsed.itemsSumMismatch`), recursing into nested data classes and
  `List<T>` element types. `VERSION` is what the code reads: Expenses and Calendar send it as
  `fieldSchemaVersion`, which mirrors `models.json`'s `schema_version` bump convention —
  informational only, shown in Integrations for debugging, never drives invalidation. No code reads
  `FIELD_SCHEMA_JSON`. The field list in the prompts of
  `ExpenseParsePromptBuilder`/`CalendarEventParsePromptBuilder` is written by hand, so a new
  field of a parser (`ExpenseParseResultParser.Parsed`, etc) has to be added there too. The annotation
  stands on `ExpenseParseResultParser.Parsed`, `CalendarEventParseResultParser.Parsed` and Notes'
  `Note`; nothing uses the object generated for `Note`.

```
Warm cache:
Commander (call #1: classification, in-process)
   │ needsExtractionPass? (from cached VoxSatelliteSchema)
   ├─ false (Notes by default) ───────────────────────▶ VOX_COMMAND/OP_CREATE
   └─ true (Expenses/Calendar by default)
        │ schema.buildPrompt(intent.toDecompositionText())
        ▼
      Commander (call #2: extraction, in-process, via LlmHookEngineSelector)
        │
        ▼
      ACTION_LLM_RESULT{task,status,rawJson,input} ──▶ satellite's LlmResultReceiver

Refresh (Integrations button, not per-command):
Commander ──OP_GET_SCHEMA (request-response, flash-retry if unreachable)──▶ satellite
   ◀── VoxSatelliteSchema{needsExtractionPass,promptTemplate,fieldSchemaVersion,taskId} ──┘
   (cached in VoxSatelliteRegistry, DataStore-backed)

Satellite-initiated correction (the one push in this contract):
satellite ──ACTION_SCHEMA_CHANGED{VoxSatelliteSchema}──▶ SchemaChangedReceiver (auto-applies)
```

### Multimodal photo attachment (receipt/document scans)

Independent of the voice-command flow above: the *scan* flows of Expenses, Notes and Calendar
(Vision OCR → generic LLM hook cleanup) can attach the actual photo alongside the OCR text when the
configured engine supports images. The photo is an addition and does not take the place of the OCR:
a raw photo is strictly more data leaving the device (and more cloud vision tokens — OpenAI prices
images by pixel-dimension tiling, not JPEG quality or color depth) than OCR-extracted text. So OCR
always runs; the photo, when enabled, is one more input on the same single LLM call — never a second
call.

- **Capability declaration.** `RemoteModelRegistry.isMultimodal(processor)` answers from the
  engine's declared capabilities — OpenAI is the one processor declaring `multimodal`, and
  `hasCapability(engineKey, "multimodal")` covers JSON-defined local engines (none declare it).
  `VoxIpc.ACTION_CAPABILITY_QUERY` (ordered broadcast, `CapabilityQueryReceiver` on Commander's
  side, `VoxCapabilityClient.isMultimodal()` client-side) exposes this to any first-party app —
  deliberately separate from `VoxSatelliteSchema`/`OP_GET_SCHEMA`, since this is global Commander
  engine state, not per-satellite data.
- **Local-vs-remote declaration.** The same query also reports
  `RemoteModelRegistry.isLocalEngine(processor)` — answered from the engine's **declared schema
  `runtime`** (`local_file`/`android_local`/`device_builtin` → local; `cloud` → not; an unknown key
  reports false, because "I don't know what this engine is" must not read to the caller as "safe, it
  stays on the device"). The hardcoded cloud set (`Strings.AiProcessors.CLOUD_PROCESSORS`) is only
  `runtimeOf`'s inference fallback for a schema without the `runtime` field. Both answers, and
  `long_prompt` (whether the engine takes a task prompt whole), come in one round-trip
  (`VoxCapabilityClient.EngineCapabilities`). Callers use it to tune a prompt to the active engine's
  capability tier rather than assuming one: `VoxCapabilityClient.isLocalEngine()` fails safe to
  `true` on an inconclusive probe (the opposite direction from `isMultimodal()`'s
  fail-safe-`false`), since picking the more defensive, small-model-tuned prompt is the safer
  default when the probe can't tell. `NotificationExpenseParsePromptBuilder` (vox-expenses) is the
  worked example: a small local model needs few-shot examples and can leak their literal content
  into real output, so the examples and the clause against copying them are only included for a
  local engine; a cloud model doesn't share that failure mode and gets a shorter, example-free
  prompt instead of a padded-out copy of the local one.
- **Resolution, not quality, is what controls token cost.** Vision's Settings has two preferences:
  **"Send photo to AI"** (off by default — real token cost on top of free local OCR) and **"Photo
  detail for AI"** (Low/Medium/High → 768/1024/1536px long edge). Only resolution changes LLM token
  cost for an attached image; JPEG compression quality and color depth don't factor into OpenAI's
  tiling-based image tokenization, so neither is exposed as a cost-relevant setting. When "Send
  photo to AI" is on, a single capture produces a **second**, separately downscaled JPEG
  (`downscaleToLongEdge`) alongside the full-resolution one, and both are handed back: the small one
  as `VoxOcrResult.aiImageUri`, kept distinct from `imageUris`, which stay full-resolution for the
  receipt/record display a human might view later. A batch or a stitch reply carries no
  `aiImageUri`.
- **Per-satellite opt-in.** Expenses has two independent toggles — "Process photo with AI on scan"
  and "Process photo with AI on retry" (the requests about an expense that is already stored: the
  retry of a failed scan and the readings of its attachments; a separate toggle since it's a
  distinct, less frequent code path) — both off by default. Notes and Calendar have one each, for
  the scan: neither has a retry that would read a failed scan again. The satellite fills in
  `VoxLlmRequest.attachmentUri` only when its own toggle is on *and* the configured engine is
  multimodal. Notes and Calendar send Vision's downscaled copy, so they need "Send photo to AI" on
  as well; Expenses sends its own stored photo, the first one of several pages, whatever Vision's
  setting says. The retry of a stub that has a receipt image and no attachment sends the text alone:
  it looks for a downscaled `_ai.jpg` beside the image, and no code writes one. `LlmHookWorker`
  forwards the URI to `LlmHookEngineSelector.run(promptText, imageUri)`, which threads it to whichever
  engine is selected — `OpenAiInterpreter` attaches it (base64 data URI in the chat-completions
  format), every other engine implementation ignores the parameter.
- **Cross-app URI grants require a local copy, not a re-grant.** A plain read grant on someone
  else's FileProvider URI (e.g. what Vision grants Notes for `aiImageUri`) can't be re-granted
  onward to a third app (Commander) — only the URI's actual owner can grant it to an arbitrary
  package. So a satellite copies the granted image into its own storage and re-shares that copy via
  its own FileProvider, which each of the three declares for this: Expenses the photo that it keeps
  as an attachment of the record (`filesDir/attachments/`) or, for a new reading of a receipt image,
  that image (`filesDir/receipts/`), Notes and Calendar a copy in `cacheDir/ai_scans/` that belongs
  to no record.

### Vox Vision (OCR satellite)

`vox-vision` (`com.voxapps.vision`) is the second satellite in this repo — unlike Vox Notes, it
never receives voice commands (its `VisionCommandReceiver` only answers the discovery `ping`); it's
purely a **producer** of scans for the other satellites. It opens from its own launcher icons or on
another app's request:

- **Direct explicit-intent launch, not a broadcast** — a satellite wanting a scan (e.g. Vox Notes) calls
  `context.startActivity(Intent().setClassName(VoxIpc.VISION_PACKAGE, VoxIpc.VISION_ACTIVITY_CLASS))`
  with a `VoxOcrRequest{sourcePackage, task, hint, …}` JSON in `EXTRA_OCR_PAYLOAD`. This is deliberate:
  camera capture needs a live foreground window, and Android's background-activity-launch (BAL)
  restriction is evaluated against the **calling** app's foreground state, not the callee's — so a
  foreground-to-foreground `startActivity` (button tap → `VisionActivity`) hits no restriction at all.
  Routing it through a `BroadcastReceiver` that self-launches an Activity with no visible caller UI
  behind it is what BAL silently blocks, so no receiver sits in this path.
- **`VisionActivity`** is `android:launchMode="singleTask"` with an `onNewIntent` override, so a second
  scan request while it's already running redelivers into the same instance instead of losing the
  pending-request extras (both the launch mode *and* the override are required together — either alone
  is insufficient).
- Vision's OCR pipeline: camera capture → auto-capture → crop → on-device PaddleOCR. The crop quad
  comes from `DocumentCropper`'s priority chain — (1) the DocQuad ML corner detector
  (`vendor/docquad-sdk`, a port of MakeACopy's DocQuadNet-256), (2) the strict classical quad
  detector, (3) the looser blob heuristic — with OpenCV doing the warp/crop. Results are delivered
  to the requesting/selected app as `ACTION_OCR_RESULT`/`VoxOcrResult` by `OcrResultSender`, which
  refuses an app of another signer; targets (Notes/Expenses/Calendar) are discovered by
  `ScanTargetDiscovery` via `queryBroadcastReceivers(ACTION_OCR_RESULT)` + `META_OCR_TASK` — Vision
  itself runs no LLM hook and does no forwarding-side cleanup. A single shot goes out as the reply
  at once, whether auto-capture or the button took it; a batch or a stitch session replies once,
  when the user taps Done.
- **Zone-based OCR models download at runtime**: `OcrModelRegistry` (`assets/ocr_models.json` — one
  universal detection model, per-zone recognition models and char-dict configs, each
  `{url, sha256}`) plus `VisionModelDownloader`; adding a zone is a JSON edit.
- **Table mode**: when `VoxOcrRequest.tableMode` is set, `TableReconstructor` appends a
  `--- [table reconstruction] ---` section (`OcrEngine.TABLE_SECTION_MARKER`) after the plain OCR
  text, and the plain text is line-broken at printed-row boundaries; OCR output always leaves in
  reading order, not detector order.
- **Stitch capture**: multi-shot stitching joins accepted shots' text with
  `ContinuityMatcher.STITCH_SEAM_MARKER` (`--- [photo stitch seam …] ---`) at each join.
- **Vox LiveView** — a second launcher entry on the same activity. The manifest declares an
  `activity-alias` (`.LiveView`, its own `MAIN`/`LAUNCHER` filter, label `Vox LiveView`);
  `VisionActivity` reads `intent.component.className` in `onCreate`/`onNewIntent` and shows
  `LiveViewScreen` instead of the scan flow — an alias can add no extras, so the component name *is*
  the mode. A pending OCR request always wins: satellites launch `.VisionActivity` by name and the
  payload check runs first, so the scan contract is unreachable from — and untouched by — LiveView.
  The two screens share only the camera floor (`ui/CameraFrames.kt`: analysis-interval floors,
  stability tolerances, the FIT_CENTER `remapForPreviewCrop`, frame conversions, the fixed sensor
  orientation, and the single `nativeCvLock` that serializes every native OpenCV entry point in the
  process). LiveView runs **stable-frame reads**: the document-bounds detector is the stability
  gate; once the framing holds, the upright color analysis frame goes through
  `OcrEngine.read(bitmap)` — the geometry-preserving sibling of `recognize()`, returning
  `RowClusterer`'s printed rows with their boxes — under `nativeCvLock`, while the analysis thread
  waits.
  Rows are classified by `:core:textmatch`'s `LineEntities` (custom regex categories first, then
  checksum-gated account, email, URL, phone by evidence rungs, labeled street address; per-kind
  opt-in fuzzy tiers; generic otherwise), a generic line under an address folds in via
  `looksLikeAddressContinuation`, and national phone numbers are completed by `CountryDialing`
  (ccTLD → E.164 prefix, trunk-zero rules; site's domain first, email's second; stated
  international numbers never rewritten). Each row renders a float of chips anchored to its box:
  the kind's baked-in action through the system default, then the user's added apps (full
  installed-app list via `QUERY_ALL_PACKAGES`, same declaration and reason as Expenses/Commander),
  fired by `:core:design`'s `EntityActions` — `dial`/`composeEmail`/`openUrl`/`openMaps`/
  `searchWeb` plus the `*ToApp` family that tries an app's most specific carrier before falling
  back to shared text. Between reads the chips ride the document rectangle's affine map (pan
  translates, zoom scales); a finished reading is cleared on sustained evidence — a miss-grace of
  detection-less ticks or a streak of foreign rectangles, and for a reading made without a rectangle
  one that appears, or plain age — at a user-chosen rescan eagerness.
  Three result styles (live chips / recognized text painted into filled boxes / a frozen frame with
  the fields as a table, specific kinds first), detector pace, per-kind exact-fuzzy strictness,
  float apps and custom categories are all settings; LiveView state lives in
  `VisionSettingsRepository` keys prefixed `liveview_`.
- **Multimodal photo attachment** (Settings → "Send photo to AI" + "Photo detail for AI") — off by
  default. When on, a single capture also produces a downscaled JPEG (`downscaleToLongEdge`,
  768/1024/1536px by detail level) alongside the full-resolution one, handed back to the caller as
  `VoxOcrResult.aiImageUri` in addition to `imageUris` — see
  [Multimodal photo attachment](#multimodal-photo-attachment-receiptdocument-scans) above for the
  full flow and why resolution (not JPEG quality) is the only setting that actually affects LLM
  token cost.

### Vox Calendar (day-linking extension)

`vox-calendar` (`com.voxapps.calendar`, Kotlin/AGP namespace `com.voxapps.calendarapp`) is the fourth
satellite (domain `calendar`) and the one that stretches the command bus beyond create/read: its
day-summary sheet needs to show *another* app's data inline, not just its own.

- **Outbound (Calendar → Notes/Expenses)** — tapping a note or an expense in the day summary sends a
  plain **explicit intent** (not a broadcast) carrying its id (`VoxIpc.EXTRA_EDIT_NOTE_ID` or
  `VoxIpc.EXTRA_EXPENSE_ID`), mirroring how a satellite launches Vision for a scan; the target
  Activity opens its editor on that record. Both Activities also take `VoxIpc.EXTRA_SELECTED_DATE`
  and set their date filter to that day, but nothing calls the functions that send it
  (`DayLinkIntentSender.openNotesOnDay()`/`openExpensesOnDay()`). This direction needs no IPC surface
  of its own — it reuses each app's UI code.
- **Inbound (Calendar reads Notes/Expenses for a day)** — this is what the
  `VoxCommand.dateFrom`/`dateTo` fields exist for: when both are present,
  `NotesReadResponder`/`ExpensesReadResponder` read the records of that window
  (`notesForDateRange`/`expensesForDateRange`) and return a compact
  `{"count": N, "items": [{"title","timeMillis","id","colorArgb"}]}` JSON in `VoxResult.text`
  instead of the normal human-readable TTS string. Unless both are set, `OP_READ` answers with that
  string.
- **ICS import/export** is a separate, non-IPC feature living entirely inside `vox-calendar` (Settings →
  ICS import/export), via the `net.sf.biweekly:biweekly` library — spec-correct `VEVENT`/`VTODO`/
  `RRULE` handling without hand-rolling RFC 5545. It shares no code with the Hub JSON export/import path
  below; the two are deliberately independent formats for independent purposes (interop vs. backup).
- Voice-created events/tasks ("dentist in a week") go through the same steps as a spoken expense
  (`CalendarVoiceFlow` with its prompt builder → request sender → result parser →
  `LlmResultReceiver`), with layer-name resolution via exact match → `:core:textmatch` fuzzy match →
  configurable default layer.

### Vox Hub (backup/restore client, not a satellite)

`vox-hub` (`com.voxapps.hub`) is the odd one out: it advertises no domain and no action, so it adds
nothing to Commander's taxonomy. Its `HubCommandReceiver` answers `OP_LIST_SYNC_PEERS` and
`OP_ENQUEUE_PUSH`, which a satellite's "sync with device" action sends (see
[Peer-to-peer device sync](#peer-to-peer-device-sync-op_sync_export--op_sync_merge)), and leaves a
`ping` unanswered, so Commander's Integrations screen lists it as not responding. For the rest it's
a **consumer** of the `export`/`import` actions that Commander, Notes, Expenses and Calendar expose:

- **`VoxAppsDiscovery.discover()`** (the same discovery call Commander itself uses) finds every
  installed app advertising `export` and/or `import` — Hub has zero hardcoded app list, so a new
  satellite shows up automatically the moment its manifest meta-data declares those actions.
- **`VoxDataTransferClient.requestExport(context, pkg, scope, includeSecrets, includePhotos)`** and
  **`requestImport(context, pkg, json, importMode)`** send the same `OP_EXPORT`/`OP_IMPORT` ordered
  broadcasts a satellite's own `VoxCommandReceiver` already answers — Hub adds no new wire protocol,
  just a client-side helper. A text of more than 100,000 characters goes as a file, since a broadcast
  has to fit into one binder transaction: the sender writes it to its cache and passes the content URI
  with the right to read it (`VoxTextFile`, `VoxCommand.textUri`, `VoxResult.textUri`). A satellite
  answers an export that way only where the command says `acceptsTextUri`. One that does not know
  `textUri` refuses such an import with its data as it was, and Hub then sends it once more as text
  where a transaction can hold that, up to 500,000 bytes; `VoxResult.textUriRead` marks a refusal by a satellite that did
  read the file, which stands. The file is a backup in plain text, so it does not stay: Hub deletes that
  of an import, and takes back the right to read it, once the satellite has answered or its time is up.
  A satellite deletes that of an export, once it is a minute old, at the next export or import that it
  answers or the next start of its process. What Hub knows of an app's own format is little:
  `ExportImportUtil.summarize()` has a hardcoded list of JSON keys (for the cosmetic "3 notes, 2
  categories"-style import preview), the backup code has the name of Expenses' receipts zip, and
  `SyncScopeScreen` reads the container names out of an export.
- Hub holds no Room database. Its own settings (theme preference, backup schedule, per-app backup
  config below) live in DataStore; the paired phones and desktops, whose keys are secrets, live in
  EncryptedSharedPreferences (`SyncPeerStore`, `PairedDeviceStore`).
- **Import modes.** A restore carries a `VoxCommand.importMode`, resolved by
  `VoxSnapshotReplaceImporter`'s `VoxImportMode`: `FULL_OVERRIDE` deletes every pre-existing item,
  `MERGE` deletes only pre-existing items with `createdAt <= exportedAt` (the default; null on the
  wire resolves to it), `ADDITIVE` deletes nothing. Commander's FastMap rules have no creation time,
  so a file with Commander's list of rules replaces all of them under `MERGE` too, those made after
  the export included, and where that list is empty no rule is left. In every mode a note, an
  expense or a calendar entry whose `uid` the file holds is updated in place and not deleted. Every
  restore surface — Hub's and each app's own — describes the selected mode right where it is chosen,
  with three exceptions: the text for `MERGE`, that whatever was created after the export is kept,
  does not hold for the FastMap rules; the text for `ADDITIVE`, that a second restore duplicates the
  records, does not hold for those matched by `uid`; and an app that Hub has to open before it can
  import gets the mode of Hub's settings screen, not the one picked in the import dialog. Calendar
  reconciles its events and its to-do items, dateless ones included, each among themselves.

**Per-app backup configuration (`AppBackupConfig`)** — the main Export screen and `BackupWorker`
(the scheduled path) obey one persisted, per-package
`AppBackupConfig(includeSettings, includeData, includeApiKeys, includeAttachments)` (`vox-hub/.../domain/backup/AppBackupConfig.kt`), stored as a hand-rolled
`org.json`-encoded map in `HubSettings.appBackupConfigs` (matches Hub's existing `ExportImportUtil.kt`
convention — Hub has no Gson dependency). Both `includeSettings=false` and `includeData=false` for an
app means "skip it entirely," so there is no separate master toggle. An app not yet in the map (newly
installed) falls back to `AppBackupConfig.DEFAULT` via the `configFor(packageName)` extension
(scope BOTH, secrets off, photos off, every app
included).

This single config drives **both** the manual Export button and `BackupWorker` identically, via one
shared `requestExportFor(context, app, config): VoxResult?`
(`vox-hub/.../domain/backup/BackupExportRequest.kt`): `includeSettings`+`includeData` both true →
`EXPORT_SCOPE_BOTH`, only one → that scope, neither → the app is skipped entirely (not called at
all). `includeApiKeys` maps to `includeSecrets` (for a satellite only meaningful with Settings on —
secrets live inside the settings blob); `includeAttachments` maps to `includePhotos` (only
meaningful with Data on) and also scales the request timeout from 10s to 30s, since bundling
attachment files is heavier than a plain JSON export. Commander does not read the scope: its export
holds its settings with either of the two on. The Hub main screen shows one card per discovered app
with the four toggles (Data/Attachments only shown for apps whose manifest advertises the `create`
action, i.e. Commander is Settings+API keys only) plus an **All** toggle that sets every toggle for
every exportable app at once; the Export button and the Scheduled Backups frequency/retention
controls are both disabled when nothing is selected. `HubSettingsScreen`'s Scheduled Backups section
has no data-selection controls of its own — it points back at the main screen's config ("This
selection is also what scheduled backups use").

**Multi-domain attachment zip bundling** — `BackupZipWriter.write()` takes
`attachmentZipEntries: Map<String, String>` (zip-entry name → content URI) end to end, built by the
shared `zipEntriesFor(domain, result): Map<String, String>` (`BackupExportRequest.kt`), so the
attachment URIs of every domain are carried. The Expenses receipts zip keeps the exact entry name
`"expenses-receipts.zip"` (from `VoxResult.attachmentUri`) so already-created backup files stay
restorable; each `:core:attachments` bundle is named `"$domain-attachments.zip"`
(from `attachmentUri` for the other domains, or from **`VoxResult.secondaryAttachmentUri`** for
Expenses specifically, since its primary `attachmentUri` field is already spoken for by receipts).
`BackupZipWriter` writes one entry per map entry, best-effort (a failed
`contentResolver.openInputStream()` for one entry logs a warning and skips just that entry, never fails
the whole export). Restore-side `HubScreen.readExportDocument()` mirrors this: it recognizes both the
exact `"expenses-receipts.zip"` name (→ domain `expenses`, import field `receiptsZipUri`) and the
`"$domain-attachments.zip"` pattern for any domain (→
import field `attachmentsZipUri`, a separate field name so it never collides with Expenses' existing
receipts field across independently-released app versions).

### Shared record attachments (`:core:attachments`)

A small Android library (`com.voxapps.attachments`) letting a user attach extra photos to an
already-created note/expense/calendar entry (beyond whatever photo, if any, created the record in the
first place) — consumed by `vox-notes`, `vox-expenses`, and `vox-calendar`.

- **No `@Database` of its own** — `AttachmentEntity`/`AttachmentDao` mirror `:core:ipc`'s
  `PendingLlmRequestEntity` pattern: each app's own encrypted Room database gets its own physical
  `attachments` table (via `@Database(entities = [..., AttachmentEntity::class])` in that app's own
  `AppDatabase`), rather than this module owning a shared database.
  `AttachmentEntity(id, recordType, recordId, fileName, source, createdAt, groupId, groupOrder)` —
  `recordType` is a per-app constant (`NotesAttachments.RECORD_TYPE`, etc.) rather than a foreign
  key, since attachments are looked up per-(app, record) pair, never joined across apps.
  `AttachmentFileStore` is plain file I/O (`filesDir/attachments/`), no Room involvement.
- **Reference-counted file delete** — `AttachmentDao.countByFileName(recordType, fileName)` exists
  specifically because Hub's "replace snapshot" import re-inserts an attachment row under a *freshly
  created* record id while **reusing the original on-disk fileName** (see attachments export/import
  below), ahead of deleting the *old* record it was originally attached to (the import's usual
  createdAt-filtered cleanup). Deleting a record's attachment files on every delete would take that
  shared file out from under the just-inserted row the moment the old record's cleanup runs — so
  each app's `deleteAttachmentsFor(id)` checks `countByFileName` and only deletes the physical file
  when no other row still references it.
- **`AttachmentsSection` (Compose UI)** — a collapsible card (thumbnail `LazyRow` + an "add" tile),
  shared byte-for-byte across all three apps. Starts collapsed only when there's nothing attached yet;
  this default is keyed on `items.isNotEmpty()` rather than an unkeyed `remember`, since the caller's
  list commonly starts empty for one frame before its DB flow's first emission — an unkeyed `remember`
  would lock in "collapsed" from that empty first frame and never reopen once the real, non-empty list
  arrives. Thumbnails use Telephoto's `ZoomableAsyncImage` with `ZoomSpec(maxZoomFactor = 1f)` (no
  pan/zoom — a thumbnail this small has nothing to zoom into) and tapping one opens a full-screen
  `Dialog` with default (zoomable) state and an X-close button. **Gotcha**: `Modifier.zoomable()`
  (used internally by `ZoomableAsyncImage`) consumes all gestures, so an *outer* `Modifier.clickable`
  around the thumbnail never receives the tap — the composable's own `onClick` parameter is the
  library's documented alternative and is what actually wires up the tap-to-zoom. The zoomed dialog
  sizes itself to the photo's real aspect ratio (a cheap `BitmapFactory.Options.inJustDecodeBounds`
  decode, not a full bitmap load, run once per opened URI) rather than a fixed square, and is capped to
  90% of both the available width *and* height via `BoxWithConstraints` — capping only width would let
  an extreme portrait/landscape photo push the corner close button outside the visible/touchable area.
- **Export/import** — each app's `*ExportImportHandler` takes the `AttachmentDao`; export nests an
  `"attachments"` JSON array *inside* each record's own JSON object (mirrors how Expenses nests each
  expense's line `items`), and separately zips the referenced files (see the Hub subsection above
  for how that zip is bundled into the overall backup). On import, right after inserting a record
  and capturing its freshly-generated local id, the handler hands that record's nested `attachments`
  array to `restoreFromBackup()`, which inserts an `AttachmentEntity` row per entry — no separate
  id-remapping table needed, since it runs inside the import's own per-record insert loop.
  **Each app's `res/xml/file_paths.xml` must declare a `<cache-path name="exports" path="exports/"/>`
  entry** (or reuse an existing one covering `cacheDir/exports/`) — `VoxAttachmentZipUtil.build()` stages the
  zip there before handing Hub a `FileProvider` URI, and a missing path-config entry fails with
  `FileProvider`'s `IllegalArgumentException: Failed to find configured root` at export time, silently
  (best-effort catch) producing a backup with no attachments zip and no visible error unless
  logcat is inspected. Every app that answers an export needs the entry, since a text that is
  too large for a broadcast goes through the same folder; Vox Expenses' serves its receipts zip as well.
  `VoxStagedFile` in `:core:ipc` writes the file and grants the right to read it for both.

### Peer-to-peer device sync (`OP_SYNC_EXPORT` / `OP_SYNC_MERGE`)

A second, genuinely bidirectional path alongside export/import's one-directional "replace" restore —
syncs Notes/Calendar/Expenses between two phones over NFC + Bluetooth Classic, no cloud, entirely
orchestrated from Hub. Export/import and sync are deliberately separate wire ops rather than a mode
flag on the existing ones, since their semantics differ at every layer (snapshot-then-replace vs.
delta-then-merge).

- **Schema prerequisite** — every synced entity (`Expense`, `Note`, `CalendarEntry`) carries a stable
  `uid` (survives across devices, unlike the local Room auto-increment `id`) and an `updatedAt`
  timestamp bumped on every field-level edit, plus a small per-app tombstone table
  (`expense_tombstones`, `note_tombstones`, `calendar_entry_tombstones`) written on every delete —
  necessary because deletions need to propagate too, and a missing row is indistinguishable from a
  never-synced one without an explicit record of it.
- **`OP_SYNC_EXPORT`**(`since`, `scopeNames?`, `uids?`, `cursor?`, `limit?`) — returns, a page at a
  time, entries with `updatedAt > since` plus tombstones with `deletedAt > since`. How much it
  volunteers is the app's own sync level (`SyncLevel`, a setting of Expenses and Notes): nothing at
  `MANUAL`, the default; the entries inside `scopeNames` at `SHARED` (bank accounts for Expenses,
  categories for Notes, by name rather than id since a local Room sequence has no cross-device
  meaning); every entry at `ALL`. Calendar has no level and goes by `scopeNames`, its calendars. The
  records in `uids`, which the user pushed by hand, travel in any case.
- **`OP_SYNC_MERGE`**(`deltaJson`) — applies a peer's delta via `:core:datahygiene`'s shared
  `SyncIdentity`/`planMerge()`: insert-if-new, last-write-wins by `updatedAt` on a uid collision,
  delete-on-tombstone. Each satellite's `*SyncHandler.kt` (`ExpensesSyncHandler`, `NotesSyncHandler`,
  `CalendarSyncHandler`) wraps this with its own category/layer name resolution (auto-creating an
  unknown one, same convention as import).
- **NFC pairing** (`vox-hub/.../domain/sync/`) — `PairingHceService` (a `HostApduService`, the passive
  "card" side of a tap — Android wakes it automatically via AID routing, no foreground UI needed on
  that phone) and `NfcPairingReader` (`NfcAdapter.enableReaderMode`, the active side) exchange a
  `peerId`, a device name and a freshly generated AES-256 key over a tiny custom APDU protocol
  (`NfcPairingProtocol`). Deliberately **not** the Bluetooth MAC — Android forbids an app from reading
  its own adapter's address (a privacy restriction since API 23), so the client side instead resolves
  the server's MAC once via `BluetoothPeerResolver`: the server briefly requests discoverability and
  sets a temporary recognizable device name, the client runs a classic-Bluetooth discovery scan
  matching that name (reading a *remote* device's address from a scan result has no such
  restriction), then caches the resolved MAC — no repeat discovery, no OS-level bonding/PIN dialog,
  for any later sync with that peer.
- **Transport** (`BluetoothSyncTransport`, `SecureSyncChannel`, `SyncCrypto`) — an insecure RFCOMM
  socket (fixed app UUID, role fixed at pairing time: the HCE side always listens, the reader side
  always connects) carrying length-prefixed, AES-256-GCM-encrypted messages — the NFC-exchanged key is
  what actually secures the payload, standing in for the OS pairing this design skips.
- **`SyncOrchestrator`** drives one full session: a handshake checks the protocol version and agrees
  on which installed, syncable apps to cover, then for each one both sides stream the pages of their
  own `OP_SYNC_EXPORT` over the socket, and both apply the peer's via `OP_SYNC_MERGE` and
  acknowledge them — genuinely bidirectional, not push or pull. A side moves its per-app watermark
  only once the peer has acknowledged the delta. Callable identically from a manual "Sync now" tap,
  from `ImmediateSyncWorker` (a satellite queued a push) or from `AlignedSyncWorker` (automatic
  sync).
- **Automatic sync** — a session needs both phones at the same moment, so it runs in wall-clock
  slots rather than on two independent timers: `SyncAlarmScheduler` sets an alarm at the next
  multiple of a peer's interval, which two phones with the same interval compute alike. The server
  side then listens through most of the slot's window, while the client side tries to connect
  several times within it. `ScheduledSyncWorker` (a 15-minute `WorkManager` periodic tick) runs no
  sync itself; it re-arms the alarm, which does not survive a reboot. A background worker can't
  prompt for anything, so it silently skips a slot in which Bluetooth isn't on or the runtime
  permission isn't granted.
- **Scope selection** — `SyncScopeScreen` reuses the `OP_EXPORT` (scope=`data`) call purely to read
  each app's bank-account/category/calendar *names* for a per-peer checklist, rather than adding a
  dedicated lightweight IPC op for it (this screen is opened rarely, unlike the orchestrator's own
  watermark-bounded `OP_SYNC_EXPORT` calls). At the level `SHARED`, and in Calendar, sharing is
  opt-in: selections are stored per peer (`PairedPeer.scopeNamesByApp`), and for an app absent from
  that map the orchestrator sends an empty `scopeNames`, which shares no entry. The level `ALL` of
  Expenses and Notes ignores the list and shares every entry, whatever is ticked. A null
  `scopeNames` means "everything" on the wire; Hub does not send it.

### Key classes

| Class | Path |
|-------|------|
| `VoxIpc` / `VoxCommand` / `VoxResult` | `core/ipc/src/main/java/com/voxapps/ipc/` |
| `VoxLlmRequest` / `VoxLlmResult` | `core/ipc/src/main/java/com/voxapps/ipc/` |
| `VoxOcrRequest` / `VoxOcrResult` | `core/ipc/src/main/java/com/voxapps/ipc/` |
| `VoxSatelliteSchema` | `core/ipc/src/main/java/com/voxapps/ipc/VoxSatelliteSchema.kt` |
| `VoxCapabilityClient` (multimodal + local-vs-remote engine capability query) | `core/ipc/src/main/java/com/voxapps/ipc/VoxCapabilityClient.kt` |
| `VoxAppsDiscovery` / `VoxAppInfo` | `core/ipc/src/main/java/com/voxapps/ipc/VoxAppsDiscovery.kt` |
| `VoxSatelliteRegistry` (satellites, schema cache) | `domain/integration/` |
| `SchemaChangedReceiver` (satellite push) / `CapabilityQueryReceiver` | `domain/integration/`, `service/` |
| `SatelliteRouting` (pure decision) | `domain/integration/SatelliteRouting.kt` |
| `SatelliteHandler` (dispatch, collapsed extraction call) | `domain/intent/handler/SatelliteHandler.kt` |
| `NluIntent.toDecompositionText()` (full anatomy, not just `logicalSubject`) | `domain/intent/model/NluIntent.kt` |
| `PromptProvider.buildSatelliteHints()` (nluHint → prompt) | `domain/intent/interpreter/PromptProvider.kt` |
| `TtsHookReceiver` / `TtsHookService` | `service/` |
| `LlmHookReceiver` / `LlmHookWorker` / `LlmHookEngineSelector` | `service/`, `domain/intent/` |
| `ImageAttachmentUtil` (reads/base64-encodes an attached image) | `domain/intent/interpreter/ImageAttachmentUtil.kt` |
| `@VoxExtractionSchema` / KSP `SymbolProcessor` (generated field schema) | `core/schema-annotations/`, `core/schema-processor/` |
| Satellite receiver (Notes) | `vox-notes/.../receiver/VoxCommandReceiver.kt` |
| Vision's result delivery + target discovery | `vox-vision/.../domain/OcrResultSender.kt`, `.../domain/ScanTargetDiscovery.kt` |
| Vision's table/stitch machinery | `vox-vision/.../ocr/TableReconstructor.kt`, `.../ocr/ContinuityMatcher.kt` |
| Vision's runtime OCR models | `vox-vision/.../OcrModelRegistry`, `.../VisionModelDownloader` |
| `VisionActivity` (`singleTask` + `onNewIntent`) | `vox-vision/src/main/java/com/voxapps/vision/VisionActivity.kt` |
| `DocumentCropper` (DocQuad ML corner detector first, then strict-quad, then blob heuristic) | `vox-vision/.../ocr/DocumentCropper.kt`, `vendor/docquad-sdk` |
| `downscaleToLongEdge` (AI-attachment photo resize) | `vox-vision/.../ui/VisionScreen.kt` |
| `MultimodalAttachmentResolver` (Expenses' scan/retry photo-attach gate) | `vox-expenses/.../domain/llm/MultimodalAttachmentResolver.kt` |
| Day-scoped read + ICS export/import | `vox-calendar/.../receiver/VoxCommandReceiver.kt`, `vox-calendar/.../domain/ics/` |
| Hub's export/import client | `core/ipc/.../VoxDataTransferClient.kt`, `vox-hub/.../ui/HubScreen.kt` |
| `AppBackupConfig` / `requestExportFor` / `zipEntriesFor` (per-app backup config, shared export call) | `vox-hub/.../domain/backup/AppBackupConfig.kt`, `BackupExportRequest.kt` |
| `BackupZipWriter` / `BackupWorker` (multi-domain zip bundling, scheduled backups) | `vox-hub/.../domain/backup/` |
| `AttachmentEntity` / `AttachmentDao` / `AttachmentFileStore` / `AttachmentsSection` (shared record attachments) | `core/attachments/src/main/java/com/voxapps/attachments/` |
| `SyncIdentity` / `planMerge()` (shared merge algorithm) | `core/datahygiene/.../SyncMerge.kt` |
| `RuleBasedDuplicateChecker` / `RuleField` / `DuplicateRule` (generic duplicate-rule engine) | `core/datahygiene/.../RuleBasedDuplicateChecker.kt` |
| `RecordProvenance` / `recordScore()` (generic merge-quality scoring) | `core/datahygiene/.../RecordScore.kt` |
| `ExpenseSource` / `Expense.dataScore()` (vox-expenses' wiring) | `vox-expenses/.../data/ExpenseDataScore.kt` |
| Per-app sync handlers | `vox-expenses/.../receiver/ExpensesSyncHandler.kt`, `vox-notes/.../receiver/NotesSyncHandler.kt`, `vox-calendar/.../receiver/CalendarSyncHandler.kt` |
| `PairedPeer` / `SyncPeerStore` (persisted per-peer identity + key) | `vox-hub/.../domain/sync/` |
| `PairingHceService` / `NfcPairingReader` / `NfcPairingProtocol` (NFC pairing) | `vox-hub/.../domain/sync/` |
| `BluetoothPeerResolver` / `BluetoothSyncTransport` / `SecureSyncChannel` / `SyncCrypto` | `vox-hub/.../domain/sync/` |
| `SyncOrchestrator` / `SyncAlarmScheduler` / `AlignedSyncWorker` / `ImmediateSyncWorker` / `ScheduledSyncWorker` / `ScheduledSyncScheduler` | `vox-hub/.../domain/sync/` |
| `SyncScreen` / `SyncScopeScreen` | `vox-hub/.../ui/` |

---

## 20. Shared UI Modules (`:core:calendar`, `:core:apppicker`, `:core:design` color picker)

Code-reuse-only Gradle modules (no shared runtime state, just library code compiled into whichever
apps need it): a calendar/agenda view, a searchable app picker, and the design module with its
shared components and color picker — each consumed by more than one app.

### `:core:design` shared components

Beyond the picker below, the module hosts the pieces more than one app needs to say the same thing the
same way:

- **`VoxSemanticColors`** — the colours that mean something rather than match something, deliberately
  kept out of the theme: done stays green and important stays amber whatever palette is chosen,
  because their job is to be recognised at a glance rather than to belong. `offered` and `asked` split
  the two kinds of proposal — green for a value the app believes, amber for one it is asking about —
  and must not look alike, since accepting an amber one teaches something that changes how later
  captures are read. `doneFill`/`doneOutline` are flat grey and flat black: a *tint* of an item's own
  colour says "still that item, quieter", so a list of finished items reads as a list of dimmed ones.
  What a border weighs is set by importance, never by doneness, so done changes colour and never
  weight.
- **`VoxFilterButton` / `VoxFilterSummary`** — one control for a narrowed list: it names what is in
  force, opens the filters, and clears them from a trailing ✕ shown only when there is something to
  clear. A filtered list otherwise looks exactly like a short one. `VoxFilterSummary.of(parts,
  whenNothingActive)` joins the active parts in the caller's fixed order, dropping nulls and blanks so
  a filter switched off does not move the ones beside it — a summary that reorders itself has to be
  re-read every time.
- **`VoxRangeBuckets`** — a few spans covering what the data actually holds, read from its smallest and
  largest values. Fixed brackets cannot work: the same list is somebody's weekly shopping and somebody
  else's rent, so 0–50 is every record for one and none for the other. Boundaries are rounded to the
  1/2/5/10-times-a-power-of-ten steps an axis is drawn with, and computed by index rather than
  accumulated — adding a step repeatedly drifts, and a boundary at 149.99999999 can leave a record in
  no bracket at all. Nothing to divide (one value, or several identical) yields no brackets, since one
  bracket holding everything is not a filter.
- **`VoxIcons` / `VoxIconPickerDialog`** — a short piece of text standing for a category or an account,
  offered as a grid and as a free-text field, because a fixed set can only ever be someone else's idea
  of what people record. Text rather than a drawable reference, so it survives into a widget that
  renders no vectors and into a backup restored on another device.
- **`VoxCategoryFields`** — name, colour and icon as one body two containers hold: the settings card
  that manages categories and the dialog reached while filing a record that has none yet. A copy in
  each would drift — a slot added to one goes missing from the other, and which screen you happened
  to use then decides what your category can carry.

### `:core:design` color picker

The category/layer color picker of Vox Notes, Vox Expenses, and Vox Calendar, in
`core/design/src/main/java/com/voxapps/design/color/`:

- **`VoxColorPalette`** — `presets: List<Long>` generated at evenly-spaced hues
  (`360° / presetCount`) rather than hand-picked hex values, so every pair is guaranteed a minimum
  hue separation instead of relying on named colors that can drift close together despite looking
  distinct by name. Colors go in and out as packed ARGB `Long`s, so an app's data layer can pick one
  without a Compose type in hand; `paletteColors`, `toStored` and `fromStored` are where a Compose
  `Color` comes in. `unusedOrRandomColor(existingColors, precedingColor?)` — the first unused preset
  (preferring whichever is farthest in hue from an optional `precedingColor`, e.g. the
  most-recently-added sibling category), or once presets are exhausted, a freshly generated hue
  biased to stay far from both the aggregate of existing colors and `precedingColor` specifically.
- **`VoxColorSwatchPicker`** (Compose) — a `LazyRow` (or, on its side, a `LazyColumn`) of preset
  swatches with a genuinely clear selection indicator (an outer ring with visible padding around an
  inset solid circle, not a border drawn on the swatch's own edge) plus a trailing pencil entry for
  a custom color. By default it starts collapsed to the selected swatch and opens on a tap.
- **`VoxCustomColorDialog`** (Compose) — a modal bottom sheet opened from the pencil entry: a live
  preview, the same preset row for a quick-pick shortcut (tapping one seeds the sliders from that
  color), then Hue/Saturation/Value sliders. Every label defaults to English but accepts
  caller-supplied strings (mirrors `rememberRequirementGate`'s `requiredMessage` param convention)
  so each app can localize via its own `LocalLanguageManager` — no shared translations file exists.

Each app's own `*Colors.kt` (`CategoryColors` in Notes/Expenses, `LayerColors` in Calendar) names
the palette for its category or calendar: `palette`, `toStored` and `fromStored` all delegate to
`VoxColorPalette`.

### `:core:calendar`

A month-paged, per-day agenda view (`CalendarView.kt`) built on Compose's `HorizontalPager` — no custom
paging/fling physics needed, the pager provides deceleration for free. Consumed by `vox-notes` and
`vox-expenses` as an opt-in "Calendar view" setting (off by default), replacing their chronological
`LazyColumn` list, and by `vox-calendar` itself. The pager is anchored on the **selected** month —
`CalendarView` seeds it from the selected date, not today, and its month-swipe sync skips its first
run — so a recomposition or an editor round-trip keeps the user's month. Beyond the agenda view the
module also hosts the month-grid and hybrid display modes (`MonthGridView`, `HybridMonthView`,
`CalendarPagerState`, `NowClock`).

- **`CalendarItem`** — the only thing the module knows about a caller's data: `id: Any` +
  `dateTimeMillis: Long`. Each app wraps its own Room-backed model in a `@JvmInline value class`
  (`NoteCalendarItem`, `ExpenseCalendarItem`) implementing this interface — the module never depends on
  either app's data classes.
- **`CalendarDateUtils.dayToLandOn(month)`** — the day a month answers with when it becomes the one on
  screen: its first day, except the month containing today, which answers with today. Arriving in a
  month has to land somewhere, and the day-of-month carried over from the month just left is a date
  nobody chose — an artefact of where the last month happened to be standing, and it decides what the
  agenda below shows. Both display modes read this one function. In `HybridMonthView` the grid and the
  pager move each other, so the month on screen can change with nothing having touched the selection;
  the effect that corrects this is guarded on the selection already being in the displayed month,
  which is what keeps it from fighting the opposite sync — choosing a day outside the visible month
  builds the grid anew at that month, and by the time the guard runs the two already agree.
- **`CalendarDateUtils.bucketByDay()`** — buckets items by day for the *whole* month, including
  empty days (so scroll position is never ambiguous).
  `lastItemsOfPreviousMonth()`/`firstItemsOfNextMonth()` give a small peek window (default 3 items)
  into the tail of the previous month / head of the next — rendered at reduced alpha
  (`CalendarMonthView`'s `GrayedPeekSection`) and tappable to jump straight to that month+day
  (`CalendarView.navigateToItem`, via `PagerState.animateScrollToPage` +
  `LazyListState.animateScrollToItem`).
- **`MonthYearHeader`** — a fixed, non-scrolling "July 2026"-style label above the day list (month/year
  is *not* repeated on every day row, unlike a typical calendar list) plus a "Today" `IconButton`
  (`Icons.Filled.Today`) that jumps back to the current month/day. Both live inside a `Box` (not a
  `Row`) so the button floats at `Alignment.CenterEnd` without pushing the centered header text off-axis.
- **`MonthTransitionIndicator`** — a fading center popup naming the month being swiped toward, driven
  directly by `PagerState.currentPageOffsetFraction` (no separate animation) so it always tracks the
  live gesture rather than a fixed-duration transition.
- **Locale**: `CalendarView`/`CalendarMonthView`/`DayHeader`/`MonthYearHeader` all take an explicit
  `locale: Locale` parameter (default `Locale.getDefault()`) rather than reading
  `Locale.getDefault()` internally, so a caller can pass its own in-app language setting — matters
  because the device's system locale and the app's own language setting (each app has its own
  translations, so this module can't own localized strings itself) can differ.
- **Known limitation** — `CalendarOverscrollPaging.kt` (a `NestedScrollConnection` meant to trigger
  a month change when overscrolling past the top/bottom of a month, with its own vertical
  transition) is implemented but **not wired into `CalendarView`**; no code calls it. In the agenda
  view a month changes via the pager's own left/right swipe gesture, a peek-item tap or the "Today"
  button.

`vox-expenses` additionally layers bank/vendor filters and an amount-ascending/descending sort
(`ExpenseFilter.kt`, `ExpenseFilterSortSheet.kt`) on top of its list — sorting by amount isn't
chronological, so it doesn't fit the per-day calendar layout; selecting an amount sort disables the
calendar view for as long as the sort is active (a dismissible chip lets the user clear it and return).

### `:core:apppicker`

An app-picker card (`AppPickerCard.kt`) — a header summarizing the current selection, tap to open a
full-screen sheet with a search box + all/user/system filter + scrollable list and a Cancel/Done
bar. `vox-commander`, `vox-expenses` and `vox-vision` depend on the module.

- **`AppPickerOrder`** — the order the list is offered in: starred first, then chosen, then the rest,
  each group case-insensitively alphabetical with the package name as a tie-break so the order is
  total and never depends on how the list arrived. Installed alphabetical order is the order of a list
  nobody has an opinion about, and these lists are long; a star outranks a tick because it says more.
  The order is computed when the list opens rather than as it is used — a row that leaps to the top the
  moment it is ticked takes the row underneath it, the one you were about to tick, along with it.
- **`AppPickerEntry`** — minimal app-agnostic model (`packageName`, `displayName`, `isSystemApp`).
  Callers map their own richer type into this: `vox-commander` maps its domain/intent-aware
  `AppRegistry.AppEntry` (dropping `domains`/`uriTemplates`, which the picker UI doesn't need);
  `vox-expenses` maps the plain `PackageManager` list of installed apps.
- **`AppPickerStrings`** — every UI string the card needs, supplied by the caller from its own
  `LanguageManager` (each app has its own translations — the shared module stays free of any app's
  localization by taking pre-resolved strings instead of a language code).
- Two overloads: single-select (`selectedPackage: String?`) for `AppManagerTab`'s alias rules and
  `RulesManagerScreen`, and multi-select (`selectedPackages: List<String>`) for `AppManagerTab`'s
  app lists, `vox-expenses`' notification-source picker and LiveView's app lists. The second has
  an optional star in one of two forms: a single default app (`onApplyDefault`), or any number of
  starred ones (`onApplyStarred`, with which `vox-expenses` marks the banks among its sources).
  Leaving both null omits the star column entirely — the right choice for a selection that has no
  meaningful "starred" concept.
- `vox-commander`'s `AppSelectorDropdown.kt` is a thin wrapper: it keeps satellite/domain-aware
  candidate filtering (`VoxSatelliteRegistry`) and Spotify-OAuth interception locally, maps its
  richer `AppRegistry.AppEntry` down to `AppPickerEntry`, and delegates all rendering to
  `AppPickerCard`.

**`vox-expenses`' launcher-apps cache** (`domain/apps/LauncherAppsCache.kt`) — mirrors
`vox-commander`'s `AppRegistry` cache pattern (§7: scan once, persist as JSON, reload on next
launch) but is deliberately a much simpler plain object: `vox-expenses`' picker only ever needs a
flat list of the installed apps (`getInstalledApplications`, since an OEM's package-visibility layer
can hide apps from a launcher-intent query), not `AppRegistry`'s per-app intent-capability probing,
so the scan is cheap enough to run synchronously in `ExpensesContainer`'s `init` block (before any
UI composes) rather than needing a dedicated splash/progress screen. The persisted cache
(`ExpensesSettings.appCacheJson`, DataStore-backed) means only the *first-ever* launch
pays the scan cost; every launch after that just deserializes the cached JSON. A manual "Rescan Apps"
button in the notification-capture settings screen re-scans on demand (e.g. after installing a new
banking app) and re-persists the result.

---

## 21. Data Hygiene (`:core:datahygiene`)

A small contracts-and-logic Gradle module (`com.voxapps.datahygiene`, Android-library — needs
`org.json.JSONObject` at runtime, mirroring `:core:ipc`'s exact reasoning for that module shape) that
gives every satellite one shared way to stop garbage strings from reaching the database, and one
shared policy for *when* to clean silently vs. ask the user first.

**The fault this guards against**: `org.json.JSONObject.optString(key)` (no fallback arg) silently
turns a genuine JSON `null` into the literal string `"null"` — `JSONObject` stores JSON null as the
`JSONObject.NULL` sentinel, and that sentinel's `toString()` returns `"null"`; `optString`
stringifies whatever `opt()` returns. A well-formed LLM reply (`"vendor": null`) and a malformed one
(`"vendor": "null"`) both corrupt identically, with no exception to catch it, and the record then
shows the word as its vendor. One shared guard, because separate copies drift: the same string would
count as garbage in one app and as a value in the next.

**`FieldCleaner`** — the one shared predicate: `clean(value, fieldName?, recordLabel?)` trims and
discards to `null` if the value is blank, **exactly** the literal string `"null"` (case-insensitive,
whole-string match — a sentence merely containing the word "null", e.g. "Null Island", is left alone),
or pure punctuation/whitespace with no letters or digits; `cleanRequired(value, fallback, ...)` is the
same predicate for a non-nullable field, coercing to `fallback` instead of `null`; `isDirty(value)` is
true only when a field has real garbage content that `clean` would discard — not just because it's
blank — so a manual-UI confirm dialog (below) never fires on a routine empty field. `dirtyValue(value)`
returns the actual offending trimmed text (or `null` if the field is fine) — this is what lets a
confirm dialog show the specific value that's wrong instead of a generic message.

**`optCleanString`** — a `JSONObject` extension (`optCleanString(key, fieldName, recordLabel)`)
delegating to `FieldCleaner.clean`: the null-string guard that every satellite's LLM-reply parser
uses at the JSON-parsing boundary for its nullable string fields.

**`RecordSanitizer<T>`** — the per-entity contract (`sanitize(record): T`,
`dirtyFields(record): List<DirtyField>`) each satellite implements once per data class it wants
covered (`ExpenseSanitizer`, `CalendarEntrySanitizer`, `NoteSanitizer`). `DirtyField(fieldKey, value)`
pairs a field identifier with its actual offending text. **`RecordSource`** (`LLM` / `HUB_IMPORT` /
`MANUAL_UI`) and the shared **`decideForSave(record, source)`** extension function encode the actual
policy so it's never reimplemented per app:

| `RecordSource` | Behavior |
|---|---|
| `LLM` | Always sanitized, always proceeds — no human in the loop to ask. |
| `HUB_IMPORT` | Always proceeds untouched — another install's already-validated data; rewriting it on import would be its own bug. |
| `MANUAL_UI` | Proceeds untouched if clean; if `dirtyFields` is non-empty, returns `SaveDecision.ConfirmCleanup` (carrying that list) instead of saving, so the calling screen can show "auto-clean or cancel and fix it yourself" before committing. |

Gating always happens in the **caller** — the edit screen's Save handler through `decideForSave`,
the LLM-reply parsers and receivers field by field through `FieldCleaner` — never inside the shared
repository's `add*`/`update*` methods: those are called by both manual saves and Hub import with no
way to distinguish the two internally, so sanitizing there would incorrectly rewrite imported data
too. The inline `?.trim()?.takeIf { it.isNotEmpty() }` cleanup inside each app's repository is a
plain trim, unrelated to this stricter guard.

Each app's manual-UI confirm dialog renders the `ConfirmCleanup.dirtyFields` list directly — one line
per dirty field, the field's localized label followed by the actual offending raw text (e.g. `null`
or `.`) highlighted in red via a Compose `AnnotatedString`/`SpanStyle`, rather than a single generic
"some fields need cleanup" message — so the user sees exactly what's wrong before deciding.

See the [Satellite App Guide §6.6](SATELLITE_APP_GUIDE.md#66-data-hygiene-cleaning-records-before-insert)
for the wiring pattern with code examples.

### Re-map rules engine (`RemapEngine`)

`core/datahygiene/.../RemapEngine.kt` — user-taught WHEN/THEN re-map rules: WHEN every condition of
one group of the rule's trigger holds (OR between the groups, AND inside one), THEN its set fields
are written; a rule can also carry an alert, with set fields or alone. The app injects
`RemapMatchField`/`RemapSetField` descriptors (same convention as `RuleField`); equality is
trim+case-normalized exact unless a condition carries a fuzz level resolved by an injected matcher,
and a numeric field also takes `>`, `>=`, `<` and `<=`; a setter may decline (null). Precedence is a
total order — the rule whose smallest group has the most conditions first, then user `sortOrder`,
then id — winning per set-field (the first matching rule to set a field owns it), and rules never
chain: every rule matches the pre-remap snapshot. `vox-expenses` wires it through
`data/ExpenseRemapFields.kt`, with rule proposals generated from repeated user edits and confirmed
before they apply.

### Field-correction memory (`:core:fieldmemory`)

`FieldCorrectionMemory` + `LearnedFieldCorrection` (Room) learn one-word spelling fixes from
old→new manual-edit pairs via `:core:textmatch`'s `FieldCorrections.diff`. Identity is
`VocabularyClassifier.termKey` (case/punctuation variants collapse; the first-seen spelling is
kept); a genuinely different second fix quarantines the garbled word permanently; corrections
activate at a consecutive-count threshold (`activeCorrections(threshold)`).

### Deterministic extraction (`:core:textmatch`)

Beyond `FuzzyNameMatcher`, the module hosts a deterministic-extraction package (`extract/`):
`TemplateSkeleton` (a notification's byte-shape identity), `DateTimeExtractor`,
`LabelledAmountExtractor`, `VocabularyClassifier`, `TwoFieldPreParse`, `AccountIdentifiers`,
`FieldCorrections`, `AmountText`, `Findings`.
Extraction is shared and deterministic; policy — what to do with a finding — stays per satellite.

`CurrencyMarkedAmounts` is why a two-line payment message yields an amount at all: it reports each
figure with a currency marker beside it, in the order of the text, and `TwoFieldPreParse` decides
among them. One distinct figure is the amount. Two are read as a payment and the balance it leaves:
the first is the amount, and the second is handed on beside it. Choosing among three or more is not
a regex's call — so it declines and the question goes to a model, or to a person.

`AccountIdentifiers` is the one extractor that needs no vocabulary at all, which is what separates it
from `VocabularyClassifier`: a bank's *name* is a fact about the world and has to be learned, while a
bank's *account number* is a fact about the string. It reads an IBAN (ISO 7064 mod-97), a full card
number (Luhn) and a masked tail (`••7046`, `**00`, `xxxx1234`, `...1234`), returning `AccountRef(kind,
digits)` most-specific-first with weaker readings absorbed by stronger ones that account for them. Two
refs are the same card when one's digits end with the other's — which is what lets two digits from a
notification meet sixteen from a receipt — while IBANs must match exactly and never match a card.
Both checksums are enforced rather than trusting length: a receipt is full of digit runs that are
sixteen long by coincidence, and the check digit is what separates an account from one of them. Two
format details earn their comments in the source — the IBAN pattern treats spaced-in-fours and
unspaced as *alternatives* rather than one lenient pattern (a lenient one reads the prose after the
number as more of the number, and the checksum then fails on a good IBAN), and a masked tail needs two
or more dots where every other mask character counts on its own, since a single dot is a decimal
separator and `12.34` would otherwise read as a card ending 34 on every receipt line.

### One payment announced twice (`SecondNotice`)

A duplicate check asks whether a record is already present. This asks something narrower and
earlier: whether a capture is a *second announcement* of a payment already filed — a card scheme and
the wallet that carries the card both notify, and so do a bank and its wallet, moments apart about
one purchase. `foldSecondNotice` folds it into the record that exists instead of inserting, so the
pair never reaches the duplicate engine as two rows to be reconciled afterwards.

The conditions are deliberately narrow, because folding is not reversible: both sides with the
source `NOTIFICATION`, the same currency, an amount equal to the cent, inside a three-minute window,
and the existing record not hand-edited — a record somebody has touched is one whose shape they
chose, and merging into it would overwrite that choice. A notification filed without review is
stamped `VOICE` (see [the scoring](#data-quality-scoring-for-merges-recordscore--expensedatascore)
below), so what a second notice can fold into is a record approved from the review list.

### Generic duplicate-rule engine

The same module also ships `RuleBasedDuplicateChecker<T>` — a `DuplicateChecker<T>` implementation
modeled on email-client filters rather than a hardcoded field list: an app registers a `RuleField<T>`
per comparable field (`id`, localization key, a `(candidate, existing) -> Boolean` matcher), the user
builds named `DuplicateRule`s (a set of field ids combined with their own `RuleCombinator.AND`/`OR`),
and however many rules exist combine via one global `AND`/`OR`. Evaluation: within each rule, its
selected fields combine via that rule's own combinator; the rules combine via the global one; a rule
whose fields don't resolve (an empty selection, or ids not present in the registered field list) never
matches rather than throwing — the UI is responsible for blocking an empty-field rule from being saved.
Three reusable field builders cover the common comparator shapes so a new entity's registry is mostly
one-line declarations: `stringField` (`FieldCleaner`-normalized, null-on-either-side never matches,
optional pluggable `FuzzyMatcher`), `exactField` (`==`, null-on-either-side never matches), `timeWindowField`
(`abs(delta) <= windowMillis`).

`TemplateVerdictMemory` is the second of `:core:fieldmemory`'s two memories, and the one with the
strictest rule: a verdict about a message *shape* rather than a field value. Two unanimous human
confirmations before it answers on its own, quarantine on the first disagreement, which only a
person's own re-teach or forget lifts — because a shape that means one thing today and another
tomorrow is a shape nothing should be filed on. The verdict is an opaque string, so the app that
owns the meaning maps it; this module only counts.

`:core:datahygiene` has no Room/entity knowledge of its own — the field registry, where rules
persist, and the rule-editing UI are each app's own responsibility. **vox-expenses** is the only
current consumer: `ExpenseRuleFields` (the field registry — title/vendor/bank/location/comments as
fuzzy-eligible string fields, totalAmount/currencyCode/categoryId/direction as exact fields,
dateTime as a time-window field), `DuplicateRuleEntity`/`DuplicateRuleDao` (Room storage,
`fieldIds: List<String>` via a comma-joined `TypeConverter`; every install starts with two
AND-rules, both of them amount+currency+direction+time, one plus title and one plus vendor), and
`ui/settings/DuplicateRulesSection.kt` (rule list + edit sheet: field `FilterChip`s, per-rule
AND/OR, per-rule fuzzy-vs-exact toggle, per-rule "applies automatically at save vs. review-only"
toggle).

vox-expenses' `ExpensesRepository.buildDuplicateChecker(config, automaticOnly)` fetches the enabled
rules (optionally filtered to `appliesAutomatically` ones only), builds the field registry once, and
evaluates each rule against its own fuzzy setting via a single-rule checker per rule, then ORs/ANDs all
rule results per the stored global combinator. Exact and near duplicates are one pass — see the [Vox Expenses feature list](APPS_OVERVIEW.md#vox-expenses) for the user-facing
behavior, including the automatic-protection Off/Local/Local+AI/AI modes and the "Review at save" toggle
that stages an insert-time local-rule match into the same pending-review list `findLocalDuplicateGroups`
already uses for the on-demand/scheduled check, instead of merging it silently. A capture approved
from the notification review list does not ask that toggle: a match by the rules that apply at save
merges at once there, in every mode but AI, Off included.

**`ruleBasedCandidateClusters(config, automaticOnly, scopedToId)`** — `MODE_LOCAL_AND_AI`'s recall
pass (both automatic and manual/scheduled). Clusters expenses using the same `buildDuplicateChecker`
engine `MODE_LOCAL` uses, so the AI-scoped confirmation check only ever fires for candidates the
configured rules actually flagged, respecting the field choices and, where a rule includes the time,
the time window. Pure `MODE_AI` has no local component and recalls through
`duplicateCandidateClusters` (fixed amount/currency/direction grouping, no rule consultation at all)
— this asymmetry is intentional, not a gap: `MODE_AI` is meant to bypass the rule engine entirely.

**Direction is an unconditional guard, not an opt-in rule field.** `buildDuplicateChecker` rejects a
candidate/existing pair outright whenever `direction` differs, before even consulting the configured
rules: a rule that only checks amount+currency would otherwise merge an incoming top-up with an
outgoing payment of the same amount, though neither is a duplicate of the other regardless of what
fields a rule happens to select. The same guard exists in two more places for the AI path:
`ExpenseSummary` (the record sent to the LLM) carries `direction`, and the prompt
(`ExpenseDeduplicationPromptBuilder`) explicitly tags each entry `(incoming)`/`(outgoing)` and
instructs the model to never cross-group them; `LlmResultReceiver.validateDuplicateGroups` (the
anti-hallucination re-check on the AI's proposed groups) verifies that `direction` matches as well
as amount/currency.

### Data-quality scoring for merges (`recordScore` / `Expense.dataScore`)

Both the silent insert-time merge (`enrichWithNearDuplicate`) and the review-approved merge
(`ExpensesRepository.applyExpenseDeduplication`) keep the *best* field content rather than whichever
arrived first. `:core:datahygiene` ships the generic building block for this, mirroring how
contact-merge tools (Google/Apple Contacts) and CRM dedup actually rank duplicate
records:

- **`RecordProvenance`** (`core/datahygiene/.../RecordScore.kt`) — an interface with one member,
  `trustTier: Int`. Distinct from `:core:datahygiene`'s existing `RecordSource` (`LLM`/`HUB_IMPORT`/
  `MANUAL_UI`, used by `decideForSave` to route a save through the sanitize-or-confirm policy) — a
  different concept (data trustworthiness vs. save routing) that happens to share the "where did this
  come from" framing, deliberately named differently to avoid confusion.
- **`recordScore(manuallyEdited, provenance, completenessFields)`** — `10_000` if `manuallyEdited`
  (an unconditional pin — a human touching a record always outranks everything else), plus
  `provenance.trustTier`, plus a count of non-null entries in `completenessFields` (the caller decides
  which fields count, mirroring `RuleField`'s "app hand-writes its own field list" convention — this
  module has no reflection-based field enumeration anywhere).

**vox-expenses' wiring** (`data/ExpenseDataScore.kt`): `ExpenseSource` (`MANUAL(400)`, `SCAN(300)`,
`NOTIFICATION(200)`, `VOICE(100)`) implements `RecordProvenance`; `Expense.dataScore()` calls
`recordScore(manuallyEdited, source, listOf(title, vendor, bankAccountId, location, comments, categoryId))`.
Both `source` and `manuallyEdited` are columns of `Expense`. `source` is set at every creation path:
`MANUAL` for the manual edit screen; `SCAN` or `VOICE` in
`LlmResultReceiver.createExpenseFromParsed`, which knows a scan by
`imageName != null || treatAsScan` and stamps everything else `VOICE`, a notification filed without
review included; `SCAN` for the stub of a scan whose reply can't be used, `VOICE` for that of a
spoken expense, which the level that asks no model leaves as well; `NOTIFICATION` for a capture
approved from the review list; and on Hub import or a device sync the one in the other device's
JSON. An import and a sync take `manuallyEdited` from that JSON too. On the device itself only
`ExpensesStateManager.updateExpense` (the genuine manual-edit-screen Save path) turns it on, via
`ExpensesRepository.updateExpense`'s `markManuallyEdited` param — never an LLM-driven rewrite (e.g.
the scan "retry cleanup" path), and there it's sticky (`||`'d with the existing value, never reset
back to `false`).

**`enrichWithNearDuplicate(existing, candidate)`** compares `dataScore()` and lets the higher
scorer's non-null field values win (falling back to the lower scorer's); `existing` wins a tie. Row
identity (`id`/`uid`/`createdAt`) always stays `existing`'s regardless of which side's *content*
wins — `.copy()` is always called on `existing`, never `candidate` — which is what makes it safe to
`fold` across more than two records.

**`applyExpenseDeduplication`** folds `enrichWithNearDuplicate` across every discarded group member
before deleting them, so approving a review group keeps the best title, vendor, account, location,
comments, category and receipt of the group; anything else that only a discarded row had, such as
its line items, goes with it. A receipt image adopted into the surviving row this way keeps its
file: `AttachmentDao.reassignRecordId` moves the donor's attachment row onto the kept one before the
attachments of the deleted rows are cleaned up.

**Review UI** (`ExpenseCleanupSettingsTab.kt`): the keep-picker defaults to whichever group member
has the highest `dataScore()`, rather than the detector/AI's anchor id, and stays overridable via
the per-member radio buttons. `expensePreview()` shows each candidate's capture-source tag alongside
title/total/vendor/date-time, so the default is explainable rather than a black box. The page gives
each section a Card of its own on the plain background: time window, duplicate rules, automatic
protection (trigger), manual check (manual trigger), schedule, and the pending groups while there
are any.

---

## 22. Project Structure

```
vox-commander/src/main/java/com/voxapps/commander/
├── MainActivity.kt              # Entry point, permission handling
├── VoxApplication.kt            # Application class, memory management
├── data/
│   ├── preferences/             # AppSettings, SettingsRepository, DataStore
│   ├── remote/                  # RemoteModelRegistry (models.json, engine defs)
│   └── local/                   # Room database, DAOs
├── di/
│   └── AppContainer.kt          # Dependency injection, startup wiring
├── domain/
│   ├── engine/                  # STT/TTS engines (Whisper, Vosk, Piper, Android TTS)
│   ├── intent/
│   │   ├── IntentDecisionMap.kt # Triple AI Brain orchestrator
│   │   ├── interpreter/         # OpenAI, local LLM (llama.cpp, LiteRT-LM), FastMap
│   │   ├── model/NluIntent.kt   # Universal intent data class
│   │   ├── taxonomy/            # IntentTaxonomy (domains, actions)
│   │   ├── registry/AppRegistry # App scanning, URI templates
│   │   ├── registry/ApiIntegrationRegistry # Declarative per-service API defs (api_integrations.json)
│   │   ├── resolver/AppResolver # App resolution with aliases + defaults
│   │   ├── router/IntentRouter  # Central dispatcher
│   │   └── handler/             # Audio, Navigation, System, Messaging, Search
│   ├── voice/                   # VoiceManager, WakeWordCalibrator, TtsManager
│   ├── search/                  # Search providers (web, news, weather, knowledge)
│   └── localization/            # LanguageManager (i18n)
├── service/
│   ├── WakeWordService.kt       # Foreground service, always-on listening
│   ├── WakeWordEngine.kt        # Vosk wake word with template + voice print
│   ├── SpotifyRemoteManager.kt  # Spotify App Remote SDK wrapper (out-of-band, separate from below)
│   ├── OAuth2Manager.kt         # Generic per-service OAuth2 (PKCE/auth-code) client
│   ├── DeclarativeApiExecutor.kt # Generic declarative-REST executor (api_call/api_sequence/deep_link)
│   └── MediaSessionListenerService.kt
├── state/
│   ├── AppState.kt              # Global UI state
│   └── AppStateManager.kt       # State flow management
├── ui/
│   ├── components/              # Reusable Compose components
│   ├── screens/
│   │   ├── main/                # Listening screen, voice overlay
│   │   ├── settings/            # settings menu + its subpages (§12)
│   │   ├── splash/               # Splash screen
│   │   └── rules/               # FastMap rule editor
│   └── theme/                   # Material 3 theme
└── utils/                       # Logger, NetworkMonitor, IntentUtils, etc.
```

Satellite apps (`vox-notes`, `vox-vision`, `vox-expenses`, `vox-calendar`, `vox-hub`) each follow
the same rough shape (`data/`, `di/`, `domain/`, `receiver/` for the `:core:ipc` contract, `ui/`,
and in all but Vision and Hub `state/`) at a smaller scale — see
[`SATELLITE_APP_GUIDE.md`](SATELLITE_APP_GUIDE.md) for the full convention a new satellite app is
expected to follow.

### Shared modules

The `:core:*` modules, and the vendored modules compiled in-tree, of which `:core:wakeword` is one:

```
:core:applock        :core:apppicker     :core:attachments   :core:audio
:core:backup         :core:calendar      :core:datahygiene   :core:design
:core:docread        :core:fieldmemory   :core:i18n          :core:identity
:core:ipc            :core:location      :core:logging       :core:nativelibs
:core:onboarding     :core:preferences   :core:recordflow    :core:schema-annotations
:core:schema-processor  :core:services   :core:suggestions   :core:testing
:core:textmatch      :core:voxconnect    :core:wakeword      :core:widget

vendor/ppocr-sdk     PaddleOCR fork (upstream + patches/), compiled into vox-vision
vendor/docquad-sdk   DocQuadNet-256 corner detector (from-scratch port of MakeACopy files, see its
                     NOTICE — not a patch-tracked fork), compiled into vox-vision
core/wakeword        OpenWakeWord fork (upstream + patches/), compiled into vox-commander
```

The ones this documentation leans on most: `:core:design` (theme, the picklist family, the colour
picker, shared settings sections), `:core:services` (`ServiceEntry`, `ProbeSpec`/`ServiceProbe`,
`SchemaRepo`/`RemoteSchema`), `:core:ipc` (the cross-app plugin bus — §19), `:core:backup`
(export/import, biometric gate, snapshot replace), and `:core:datahygiene` (§21).

A vendored fork is upstream **plus** the diffs in its `patches/` folder, and that is checked rather
than assumed: `./scripts/vox patches verify` (scripts/verify_vendored_patches.sh) compares
`src/main` of both forks with the pinned upstream plus `patches/`, and the `scripts` job of `ci.yml`
runs it through `./scripts/vox test`. See
[`BUILD_TIME_DEPENDENCIES.md`](BUILD_TIME_DEPENDENCIES.md#the-invariant-vendored-source--upstream--patches)
for why.

---

## 23. Release Process & CI Automation

Each of the six apps has its own release workflow, a `.github/workflows/release-<app>.yml` per app
(`release-commander.yml`, `release-calendar.yml`, `release-expenses.yml`, `release-notes.yml`,
`release-vision.yml`, `release-hub.yml`). Each holds the triggers and the inputs of its app, and its
one job calls `.github/workflows/reusable-release.yml`, where the steps stand once for all of them.

### Verification on every push (`ci.yml`)

Before any of this: every push to `main` and every pull request against `main` runs
`.github/workflows/ci.yml`. Its `scripts` job runs shellcheck over the shell scripts in `scripts/`
and `./scripts/vox test`. Beside it, the `verify` job runs `./gradlew test` across all modules, the
DLC tests again in `minimal`, `assembleDebug` for all six apps, and `./scripts/vox check pairing` over
the six APKs. A release workflow starts when its app's own `build.gradle.kts` changes on `main`, on
a version tag of that app, or by hand. A commit touching shared `core/` code and no app's build file
starts none of them, so `ci.yml` is what compiles and tests it.

CI runs with `-PvoxSkipNativePrep`, which drops Commander's whisper.cpp and llama.cpp compiles and
nothing else (see §18), and asks for 6 GB of heap, since one run dexes all six apps;
`gradle.properties` asks for 4 GB, for one app at a time. The OpenCV build is cached, keyed on the
pinned `vendor/opencv` commit, its build script and the NDK version; that one cannot be skipped,
since `org.opencv.*` comes from it and two modules import it. After `assembleDebug`, `ci.yml` also
compiles the instrumented-test sources (`compileDebugAndroidTestSources`) — those tests only *run*
on a device, but compiling them on every push is what catches ordinary drift between pushes.

Two narrower checks run on matching paths: `validate-schemas.yml` on pushes and pull requests, and
`verify-schemas.yml` on pushes to `main` (see [§17](#17-dynamic-json-configuration) and
[`BUILD_AND_RELEASE.md`](BUILD_AND_RELEASE.md#what-runs-on-every-push)).

### Weekly device run (`instrumented-tests.yml`)

The tests that load Commander's native libraries need a device, whose linker resolves each library
they load; `.github/workflows/instrumented-tests.yml` runs Commander's instrumented suite weekly
(plus manual dispatch) — weekly rather than per-push because the native surface changes rarely and
`ci.yml` already compiles these sources on every push. It runs on Ubuntu with KVM enabled (GitHub's
hosted arm64 macOS runners cannot nest a VM, so an arm64 AVD never boots there): an x86_64 Android
11 `google_apis` image executes the arm64-v8a libraries through the system image's ARM binary
translation. The job builds `libllama.so` first (`./scripts/vox native llama` — the llama build is
hybrid CPU+OpenCL; its GPU inputs are repo-pinned, the `vendor/OpenCL-Headers` submodule plus the
in-repo dlopen import shim, so the job checks out that submodule and installs no host shader
packages beyond NDK+CMake), because `LlamaBridgeSmokeTest` is what answers whether the compiled
runtime actually executes. Of the apps, Commander only: translation has a fidelity ceiling (vision's
OpenCV load crashes the translated process while passing on real arm64). The UI tests of
`:core:apppicker` run beside it. `NativeCrashReproductionTest` is excluded — some of its tests
provoke a native crash, which takes the process of the whole run down, so they are run one at a time
by hand.

### Commander's release gates (`release-commander.yml`)

Beyond the shared release shape above, Commander's workflow refuses to publish an APK whose DLC
story cannot hold. `release-commander.yml` asks for these checks with `published-runtimes: true`,
and their steps stand in `reusable-release.yml`:

- **In-APK digest assets** — the built release APK must contain the digests and the build pin of each
  runtime it leaves out (`assets/whisper-libs.sha256`/`.commit`, and in a `minimal` release
  `assets/llama-libs.sha256`/`.commit`), and the recorded whisper digests must byte-match what the
  `whisper-libs-<pin12>` release actually serves. Present is not enough: whisper.cpp does not build
  reproducibly across toolchains, so digests hashed from the runner's own compile would describe
  binaries no install is ever served — a download would verify-fail on a user's phone and Whisper could
  never be enabled.
- **Published-runtime gates** — `./scripts/vox check whisper-published` in every Commander release,
  and `./scripts/vox check llama-published` in a `minimal` one alone, verify that the runtime release
  each pin addresses is actually published (each release is named for a build pin, a hash over the
  inputs that `scripts/lib/build_pin.sh` lists — see §13). The runtime releases are published by
  hand, so a pin can move without them; an install then asks for a release that does not exist and
  gets nothing.

### Triggering a release

- **Push to `main` that touches that app's `build.gradle.kts`** — the normal path. A "Detect
  versionCode bump" step asks GitHub whether a Release already exists for the computed tag. If a
  published one does, every later step that builds, checks or publishes is skipped
  (`if: steps.check_bump.outputs.changed != 'false'`); a draft stops the run with an error. So an
  edit of that file under a `versionName` that is already published releases nothing.

  It asks GitHub rather than diffing `HEAD~1`, because in a push of more than one commit `HEAD~1`
  can lie *inside* the same push and already show the bumped value: a diff would then skip a version
  that has no release.
- **`workflow_dispatch`** — a manual run builds, and publishes only if its `publish` input is ticked
  (`gh workflow run release-<app>.yml -f publish=true`). The default is off so that an
  exploratory dispatch cannot cut a GitHub Release. `check_bump` doesn't run on a dispatch at all,
  so a deliberate dispatched publish can release a version whose tag already exists — which is how a
  build that succeeded but failed to publish gets recovered. A version that is already published
  goes through from the commit of its tag alone; from any other commit the run is refused.

  Dispatch a release from `main` alone. The shared workflow refuses to publish from another ref, but
  GitHub runs the workflow file of the ref that is picked, and older tags and branches hold files
  without that refusal.
- **A direct tag push** (e.g. `git push origin calendar-v0.5`) also triggers the workflow (its
  `on.push.tags` pattern, `<app>-v[0-9]*`) and publishes under that exact tag.

The runs of one app are serialised by `concurrency: release-<app>`: the next run waits for the one
in progress, and GitHub cancels a waiting run when a third arrives. Two runs of one version that
overlap in their last steps would otherwise both force-move the same tag and both delete the same
release. A run that reaches "Refuse to move a published tag" after another has published the version
from a different commit is refused.

### Tag naming (`.github/actions/compute-release-tag`)

A shared composite action gives a release its tag, `<app-prefix>-v<versionName>` (e.g.
`calendar-v0.5`, `commander-v0.7-beta`), so no `release-*.yml` computes it. A run on a branch, by a
push to `main` or a `workflow_dispatch`, reads `versionName` straight out of that app's
`build.gradle.kts`; a run on a tag, pushed or dispatched, takes that tag as it is instead of
recomputing it. The action also derives `is_prerelease` from whether the version name contains
`-beta`/`-rc`/`-alpha` (used to mark a GitHub Release as a pre-release).

### Build → sign → publish

1. Unit tests (`./gradlew :vox-<app>:testDebugUnitTest`).
2. Decode the shared release keystore from a base64-encoded repo secret (`RELEASE_KEYSTORE_BASE64`)
   into a temp file, then `./gradlew :vox-<app>:assembleRelease` and `:vox-<app>:bundleRelease` with
   `RELEASE_KEYSTORE_PATH`/`RELEASE_KEYSTORE_PASSWORD` pointed at it. The plugin `voxapps.android`
   (`build-logic/`) signs with them. **All six apps are signed with the same certificate** (one
   `vox-apps` keystore alias, not one per app) — this is load-bearing for the cross-app `:core:ipc`
   contract's signature-level permissions and first-party routing check, not just a release
   convenience; see [Satellite App Guide
   §8.1](SATELLITE_APP_GUIDE.md#81-signature-level-permissions-are-the-entire-trust-mechanism) for
   exactly why, and what breaks silently when an app is signed with another key.
3. The checks that
   [`BUILD_AND_RELEASE.md`](BUILD_AND_RELEASE.md#what-a-release-does-before-it-publishes) lists,
   first of all that the APK is signed with the certificate whose digest `reusable-release.yml`
   holds. One that fails stops the run before anything is attested, tagged or released.
4. The APK, renamed to `Vox<App>-<tag>.apk` (e.g. `VoxCalendar-calendar-v0.5.apk`), is published via
   `softprops/action-gh-release`, which creates the GitHub Release and uploads the APK, the bundle,
   the SBOM and `CHANGELOG.md` as assets, and for a `minimal` release of Commander or Vision the
   DLC libraries too. The release notes are the app's own `CHANGELOG.md`, which the run writes from the
   newest earlier tag of the app.

Publishing force-moves the app's tag onto the built commit with `git tag -f` + `git push --force`.
That step can be refused for a reason worth knowing before it bites: `GITHUB_TOKEN` can never hold
the `workflows` scope, and that scope gates making a ref point at a tree whose `.github/workflows`
content differs from the repository's own. So the push is refused when a workflow edit lands on
`main` while a release is building, because the tag then moves onto a commit whose workflow files
are already stale — `refusing to allow a GitHub App to create or update workflow …`. Routing the
same operation through the `git/refs` REST API is subject to the identical rule and only replaces
that message with a bare `403`. **Don't edit workflow files while a release is building**; a PAT
with `workflow` scope is exempt from the rule, and the release jobs have none.

### Keeping README.md's release table in sync

The top-level `README.md` has one "Build Status" table (one row per app with a published release:
build badge, latest tag, build time, APK size, direct download link) regenerated by
`scripts/update_release_readme_links.sh` — it queries this repo's actual GitHub Releases via
`gh api`, groups them by tag prefix, picks the newest version per app, reads the size and the upload
time of its published APK directly from the API response rather than a hand-maintained number, which
cannot track what R8 actually produces, and rewrites the content between two
`<!-- LATEST_RELEASES:START/END -->` HTML-comment markers in place. Never hand-edit that table; the
next regeneration overwrites it.

`.github/workflows/update-readme-releases.yml` runs that script automatically after a release run
that succeeded, and commits the result. It's triggered by `workflow_run` (listening for each of the
six `release-*.yml` workflows to complete), **not** the more obvious `on: release: published` —
because every `release-*.yml` creates its GitHub Release using the default `GITHUB_TOKEN`, and
GitHub explicitly does not let an event triggered by `GITHUB_TOKEN` cascade into starting *another*
workflow run (an anti-recursion safeguard). A plain `release: published` trigger here would simply
never fire; `workflow_run` is GitHub's documented workaround for chaining a follow-up workflow onto
one that creates its own releases/PRs with the default token.

---

## 24. Record Creation (`:core:recordflow`, `:core:suggestions`)

`RecordFlow` turns a capture — a spoken command, a scanned page, a captured payment notification —
into a record. The capture enters through `RecordFlow.dispatch`, and a model's reply to it through
`RecordFlow.deliver`. Expenses handles two kinds of reply itself: one to a scan or a spoken command
that it cannot read, and one to the retry of a stub that has a receipt image and no attachment row,
which updates that expense in place. A spoken command that Commander has put into the app's own
prompt template already ([§19](#19-vox-apps-ecosystem-cross-app-contract)) reaches the app as the
reply, and enters at `deliver`. The order of the steps and the rule that chooses between them stand
here once; what counts as proved, what to ask and how to read the answer are each app's own.

### Two halves, because the flow has two

Asking a model crosses a process boundary and comes back later through a broadcast
([§19](#19-vox-apps-ecosystem-cross-app-contract)), so no single call can carry a capture from input
to record. `dispatch` ends in `Committed(id)`, `Queued`, `Asked` or `Discarded`; `deliver` resumes
when the reply lands. A reply that says there is no record ends in `Discarded` (`RecordFlowSpec.declines`),
as when the model finds that a notification is no payment; one that cannot be read keeps the capture for
review, and so does any answer about a notification whose body the system had withheld. Collapsing the two into one suspending call would hide the only part of the
flow that can fail silently — the answer that never comes — which is the reason the durable queue
exists in the first place.

`send` is a parameter of `dispatch` rather than something the module reaches for: delivery is
durable, retryable, and owned by the app that has the queue. `:core:recordflow` never composes a
prompt and never inspects one.

### The ladder

`LlmLevel` is eight rungs over two independent questions — how much is sent to a model, and how much
of the answer lands on the record without being accepted first:

| | asks nothing | asks what is missing | asks all head fields | asks everything |
|---|---|---|---|---|
| **applies nothing** | `NONE` | `ASSIST_SUGGEST` | `HEAD_SUGGEST` | `ALL_SUGGEST` |
| **applies head** | — | `ASSIST_AUTO` | `HEAD_AUTO` | `BODY_SUGGEST` |
| **applies all** | — | — | — | `FULL` |

`AskScope` (`NOTHING`, `MISSING_HEAD`, `ALL_HEAD`, `EVERYTHING`) is what is sent; `applies(weight)` is
what is written. `FieldWeight` splits a record into `HEAD` — the fields that identify it — and `BODY`,
the fine detail, because they fail differently: a wrong vendor is visible at a glance, a list of
plausible line items with invented amounts reads as data. The enum's `init` block refuses the
combinations that would be incoherent (applying a weight the level never asked about, applying body
without head), so an impossible rung cannot be constructed.

`RecordFlowPolicy.decide` switches on `level.asks` alone. That is what makes the offline path not a
second implementation: it is the same call with a level that asks nothing, so a flow needs no
model-free creator beside it.

**The level governs the reply as well as the reading.** A rung promising "send everything, write
nothing" while the delivery half wrote everything anyway would be the exact failure the contract
exists to prevent — so `deliver` passes `effectiveLevel::applies` into `commit`, and what a rung
declines to write is offered on the record instead.

### What a satellite declares

`FlowSupport(source, supported, default, suggestsAnswers, weights)` states what a flow can honour.
A satellite with nowhere to hold a proposal cannot offer the rungs that make one; a flow whose record
has no fine detail declares `weights = setOf(FieldWeight.HEAD)` and its settings card draws one
checkbox rather than two. A stored level outside `supported` falls back to `default` with a loud log
— the only way to arrive there is a rung withdrawn from under a saved setting, which is a mismatch
somebody should see rather than a state to accommodate quietly.

`ui/RecordFlowLevelCard` renders the two questions rather than eight compound labels, drawing only
what the passed `FlowSupport` admits.

### Proposals (`:core:suggestions`)

A rung that asks but does not apply has to put the answer somewhere. `SuggestionStore` is a key/value
`FieldSuggestion` table keyed by record: `offer`, `offered(recordId)`, `accept`, `dismiss`, `clear`,
`sourceOf`, `disposeIfSpent`. Each app declares its own `SuggestableField(key, label, weight)` set —
which fields of its record may be proposed at all is the app's decision, not the module's.

`OfferedSuggestion` is what a screen reads back — the field key, the proposed value, and which
capture produced it, so dismissing the last one from a scan can dispose of that scan's photographs
too (`disposeIfSpent`). A proposal nobody will ever be shown is a photograph nobody will ever delete.

A target also declares what accepting is allowed to *do*: `AcceptMode.WRITES` puts the value on the
record, `AcceptMode.STAGES` puts it in the draft the screen is holding and lets that screen's Save
reach the database. The distinction is declared rather than assumed because getting it wrong is
invisible from the outside — a proposal written straight through looks identical to one staged, right
up to the moment somebody cancels an edit and finds part of it kept. `SuggestionStore.accept` refuses
outright on a `STAGES` target rather than leaving the refusal to an `applyValue` that returns false
and hopes. `WRITES` is the default only because it is the behaviour needing no cooperation from a
screen; a screen holding a draft must say so.

Note the ordering constraint in `deliver`: the record is written from what the device proved either
way, even at a level that writes none of the answer. A proposal has to be attached to something.

### Reference

`core/recordflow/src/main/java/com/voxapps/recordflow/` (`RecordFlow.kt`, `RecordFlowSpec.kt`,
`RecordFlowPolicy.kt`, `LlmLevel.kt`, `ui/RecordFlowLevelCard.kt`),
`core/suggestions/src/main/java/com/voxapps/suggestions/`. The seven implementations live under each
app's `domain/llm/`. The satellite-facing tutorial is
[`SATELLITE_APP_GUIDE.md` §12](SATELLITE_APP_GUIDE.md#12-record-creation-the-shape-every-path-ends-in-corerecordflow).

---

## 25. Document Reading (`:core:docread`)

What a scanned document yields before any model is asked, read by one implementation rather than one
per app; no Android dependency except `ReceiptTemplates`, which needs a `Context` for
`RemoteSchema`.

### Rows and totals prove each other

The two are read as **combinations**, not in sequence. A footer pattern proposes what the document's
totals are, an items pattern proposes what its rows are, and the pair is accepted only when the rows
sum to one of those totals, or to another amount that the document prints in its foot or on a totals
row of its table, **give or take the rounding of the printed cents**. Where Vision marked no
sections in the text, all of the plain text counts as the foot, so other amounts of the page can
close a pair too. Neither half can be checked alone — a set of totals with nothing summing to it is
a guess, and a set of rows with nothing to compare against is a guess — so the unit of acceptance is
the pair, and `ScanReading.of` searches until one closes.

The slack is that rounding and never a percentage: with a list of candidates, a loose threshold
eventually crowns a wrong reading by luck.

**Where nothing closes, no items are emitted.** An empty list is a record a person completes; an
invented one is a record they must first notice is wrong.

### The shapes are data

`ReceiptTemplates` serves header/items/footer patterns from signed schema
([§17](#17-dynamic-json-configuration)), so a format nobody anticipated is a repository edit rather
than an app release. The three regions are independent lists and any header may combine with any
items pattern and any footer pattern, because they vary independently in the wild.

Published patterns are tried **before** the compiled-in battery, and the battery follows them rather
than being replaced by them: a shape the library itself learns to read then reaches every install,
also one that has fetched a file. Appending costs little by the battery's own rule — a template that
fails to reconcile emits nothing. A published pattern restating a built-in by id replaces it rather
than stacking on top, so a correction is not shadowed by the version it corrects.

### The parts

- `ScanItemsReader` — the one deterministic entry for a scan's line items: each reading in turn
  (geometric reconstruction, then the pattern battery), all held to the same bar — rows whose sum is
  a figure the document prints, and whose own arithmetic holds where they print it. Items or
  nothing, never a guess.
- `ScanReading.of` — the entry point; iterates footer candidates × item patterns.
- `LineItemBattery` — the patterns, strictest first, and the arithmetic that accepts one. Order is the
  whole priority mechanism.
- `ReceiptSections` — splits the OCR text into header/items/footer, and keeps the geometric
  reconstruction apart from the reading-order text. Counting both would let one row be read twice, and
  then no sum can reconcile.
- `TableItemsPreParse` / `ColumnRoleInference` — the columnar path, which resolves which column is
  which by arithmetic rather than by declared order. `ColumnHeaderDetector` reads that order out of
  a table's heading row, but no reading calls it.
- `CursorScanner` — two cursors over the whole text, for pages that arrived with no usable structure.
- `InvoiceTotalsReconciler` — the verdicts (`RECONCILED`, `UNTESTABLE`, …), the repair of shifted
  captions, and the rule that a candidate which is a tax component of another is not the total.
- `ReceiptTotalRegexParser` — the compiled-in fallback: the largest labelled total, with the
  runners-up offered afterwards as further candidates so the arithmetic can settle which was real.
  A document may print several honest totals — a restaurant bill labels every suggested-tip column
  "Total", each above what was charged.
- `HeaderReader` / `FooterReader` / `TaxBreakdown` — the letterhead, the totals block, and the
  net/VAT/gross reconciliation that derives only from read figures and never from a rate.

### Fixtures

`core/docread/src/test/resources/` holds OCR text of documents, misread characters, stray markers and
layout kept, the names, addresses and numbers of persons invented: a text made up for a test can be
shaped, unconsciously, to fit the code it exercises. `scan-bank-slip.txt` alone is made up whole.

---

### Schema catalogue (`:core:services`)

`SchemaCatalog` holds every schema that the app has initialised, and refreshes or resets them all at
once: the bundled copy shipped in assets, or the remote one fetched per app from its own repo URL.
Checks run one after the other, and a reset ends the one that runs and those that wait. A
fetched schema changes an install's behaviour, so one from the default repository must carry a valid
signature before it is allowed to; a fork cannot sign with that key, so its schemas are taken as
unverified. See `SchemaSignature`. A manifest whose serial is lower than the last accepted one is
refused; an equal one passes. That stops an old, validly-signed manifest being replayed over a newer
one.

---

## 26. Where a Record Happened (`:core:location`)

A city name on a record, resolved without a map SDK and without a Google dependency.

**`VoxLocationResolver`** answers one question — where you are, and with a geocoder what to call it
— from three sources in order: a live fix (the phone's last-known one, else a fresh one), a cached
one, or a home town somebody typed. The cache answers when the phone gives no live fix, for as long
as **`LocationCacheTtl`** lets it. `ResolvedLocation` carries which source answered, so a caller can
tell a real fix from a fallback rather than treating them alike.

**`VoxNominatimGeocoder`** turns coordinates into a name against OpenStreetMap's Nominatim — an open
service rather than a bundled SDK, consistent with the rest of the suite — and searches places by
name. Queries are diacritic-folded before they leave the device, so a place typed without them still
finds itself. `LocationPart` lets a caller ask for the pieces it wants (city, subdivision, country);
`VoxPlace` is one hit of a search, with a short name, the full one and the coordinates.

**`VoxLocationField` / `VoxLocationSettingsCard`** are the shared UI: a field with a picker for a
place, and one settings card for the cache TTL, the home town and the "always use this location"
switch that skips GPS entirely. The expense editor, Calendar's entry editor and to-do card, and the
settings card itself use the field, which is the reason it is here rather than in any one of them.

`EphemeralLocationStore` remembers nothing: every read answers empty and every write is dropped, so
a resolver built on it has its live step alone. Calendar uses it, since it keeps no cache and no
home town.

---

## 27. Backup (`:core:backup`), Sync Between Two Phones, and the Bridge to a PC (`:core:voxconnect`)

**`:core:backup`** is the shape every app's export/import takes, so that Vox Hub can drive each of
them without knowing what any of them stores. `VoxBackupDocument` is the envelope; each app fills
its own section. `VoxSettingsRoundTrip` is what keeps a settings backup honest — a field added to an
app's settings travels without anybody remembering to add it to a hand-written allowlist, which is
the failure that loses a setting silently. `VoxBiometricGate` refuses an export or import of Notes,
Expenses and Calendar while the app is locked, so a lock is not merely a UI state.
`VoxSnapshotReplaceImporter` implements the three restore modes (merge, additive, full override)
once rather than once per app, and `mergeByName` is the shared "land on the row this device already
has" rule that keeps a restore from duplicating what it finds.

The sync between two phones has no cloud in the middle. It lives in `vox-hub`'s `domain/sync/`: the
phones exchange a key over NFC — a tap is a proof of proximity no network can forge — and the
transfer itself runs over Bluetooth, since NFC carries a key comfortably and a database not at all
(see [Peer-to-peer device sync](#peer-to-peer-device-sync-op_sync_export--op_sync_merge)).
`:core:voxconnect`'s `AesGcmCipher` encrypts the payload with that key.

**`:core:voxconnect`** is, beyond that cipher, the bridge from Vox Hub to a VoxConnect client on a
PC in the same local network. `VoxConnectServer` is an HTTP and WebSocket server inside Hub that
passes a paired client's commands on to the apps the user allowed. The PC shows a QR code,
`VoxConnectQrScanner` reads it with the phone's camera, `VoxConnectPairing` pushes a fresh session
key to the PC, and `PairedDeviceStore` remembers which devices are trusted. The body of a command
and each response to a paired client are encrypted with the session key.

Merging what a sync brings is `:core:datahygiene`'s job, not the transport's: what arrives is a
delta, and which side of a conflict wins is a data question rather than a transport one — see §21.

---

## 28. Home-Screen Widgets (`:core:widget`)

Jetpack Glance widgets in Notes, Expenses and Calendar, sharing the parts that would otherwise be
written in each: `VoxWidgetScaffold` (the frame), `WidgetDayFormats` and `DaySeparatorStyle` (how a
day is headed and divided), `WidgetDayChrome` (the border, and how today is marked), and
`WidgetScanRow` (the capture row a widget offers). Commander's `SpeakWidget` is a single button and
shares none of them.

The constraint that shapes all of it: a Glance widget renders no vectors of its own, and what it
reads outside its composition stays as it was for as long as its session lives. That is why a
category's icon is stored as text (§ the `:core:design` shared components) — text survives into a
widget where a drawable reference would not — and why every widget with data collects it inside the
composition, as flows of its app's repository and state manager, rather than caching its own, since
a widget woken by the system has no idea how long it has been asleep.
