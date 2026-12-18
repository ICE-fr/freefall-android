# Freehand

English · [Archived Chinese documentation](README.zh-CN.md)

Android app (Freehand) for [Freefall](https://github.com/walidboulanouar/freefall) — the upstream voice + screen agent that is macOS-first. One APK bundles **both sides**:

- **client (Kotlin)**: screen capture, push-to-talk / continuous conversation / offline wake word, English Android text-to-speech, `computer.commands` execution through AccessibilityService or Shizuku, a four-tab UI and an optional overlay;
- **brain (Python 3.13 / Chaquopy)**: upstream `freefall serve` (v0.3.0 plus upstream main fixes through `6557f21`, MIT) with Android patches, running in-app on `127.0.0.1:8765`. No computer is required.

```
┌──────────────────────────────── one APK ────────────────────────────────┐
│ FreefallService (Kotlin)                EmbeddedBrain (Python 3.13)      │
│ MediaProjection / Shizuku capture → JPEG┐  freefall.server (upstream)     │
│ 24 kHz PCM16 mic / Vosk wake word ──────┼─ WebSocket ─▶ planner/gate/TTS  │
│ AccessibilityService + Shizuku UserSvc ─┘ ws://127.0.0.1:8765/v1/session │
│ Overlay (optional chip/bubble/confirm/draw) ◀── say/label/commands       │
└──────────────────────────────────────────────────────────────────────────┘
```

## Build

Requirements: JDK 17+, Android SDK 34 + NDK (`local.properties` points at `/usr/local/share/android-commandlinetools`), Python 3.13 (`/usr/local/bin/python3.13`), and network access on first build (Chaquopy runtime/wheels, Gradle resolves Shizuku/Vosk).

```bash
cd freefall-android
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home \
  ./gradlew testDebugUnitTest assembleDebug
```

- Output: `app/build/outputs/apk/debug/app-debug.apk` (package `run.freefall.android`, minSdk 29, targetSdk 34, ABIs arm64-v8a + x86_64, about 67 MB including ~20 MB Vosk native libs).
- Kotlin deps: OkHttp 4.12, `dev.rikka.shizuku:api/provider:13.1.5`, `com.alphacephei:vosk-android:0.3.75`; `buildFeatures.aidl = true`; `gradle.properties` sets `android.useAndroidX=true` solely for Shizuku's `androidx.annotation` transitive.
- Python deps: `websockets==15.0.1`, `httpx==0.29.0`, `pillow==11.0.0` (no `mcp`/`pydantic`/`cryptography`/`onnxruntime`).
- Signed release: create a git-ignored `keystore.properties` in the repo root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) and run `./gradlew assembleRelease`; output `app/build/outputs/apk/release/app-release.apk`. Without it the release APK is unsigned.

## Bundled brain and Android patches

Source in `app/src/main/python/freefall/` (LICENSE included), synced to upstream main `6557f21` (including the 3-refused-turn stuck guard #1226) with these Android patches:

- accepts `platform: "android"`; Android planner prompt and `GLOBAL_COMBOS["android"]`;
- Android native commands emitted by the planner and executed by Kotlin via intents/system APIs (no UI tapping):
  - `alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...]`
  - `timer SECONDS ["label"]`
  - `sms NUMBER "text"` · `call NUMBER` (dialer) · `url URL` · `navigate "place"` · `share "text"`
  - `volume 0-100|up|down|mute` · `brightness 0-100|up|down` · `flashlight on|off`
  - `open "App"` (launcher / `CATEGORY_APP_MESSAGING` aliases, e.g. `open "Messages"`);
- English speech and chat. Questions can receive a spoken reply without operating the screen. The Android planner writes English summaries, labels, and replies.
- conversation memory: Android keeps the last 12 turns / 1 hour (including the assistant's `say` replies);
- loop guards: exact-repeat guard plus Android 5-turn no-screen-change → `stuck` (warning after 3 turns).

## Run

Four bottom tabs: **Run** (setup check card, status, one state-machine primary button Start/Pause/Resume + Stop service, PTT, continuous conversation, wake word default on, typed input), **Settings** (brain URL, embedded brain, provider/decider/stt, API keys/env), **Permissions** (safety mode, Drive consent, confirmations, voice playback, desktop chip toggle, permission/keep-alive list, Quick Settings tile, sensitive-app blocklist, Root/Shizuku), **Logs** (live log, also `files/freefall.log`).

1. Install the APK. Grant in **Permissions**: microphone, Freehand accessibility (can stay enabled together with GKD; on Android 13+ sideloaded installs first allow restricted settings in App info → ⋮ → Allow restricted settings), notifications (optional), overlay (only needed for bubbles/confirmations/drawings); SMS and WRITE_SETTINGS only for `sms`/`brightness`.
2. Fill models in **Settings**, e.g. DeepSeek: `provider=deepseek:deepseek-flash` (vision), `decider=local`, `stt=deepseek:asr`, `DEEPSEEK_API_KEY=…`. Keep the brain URL `ws://127.0.0.1:8765/v1/session`.
3. On **Run** tap **Start**:
   - with the accessibility service connected the app captures screens through `AccessibilityService.takeScreenshot` (Android 11+, borrowed from MuseDive) and skips the MediaProjection prompt;
   - otherwise with Shizuku authorized it uses Shizuku UiAutomation screenshots;
   - otherwise accept the MediaProjection prompt; the foreground service and embedded brain start.
   - Enable wake word and wait for the first-run English Vosk model download (~40 MB). Say **Hey Freehand** or **Okay Freehand**. The app records one request, sends it to the selected brain, and returns to standby once the reply finishes. You can also use push-to-talk, continuous conversation, or typed input.
4. Enable spoken replies in **Permissions** to read replies, results, and errors with an installed offline English Android voice. Continuous capture stops processing audio while TTS is speaking.
5. **Pause** pauses wake detection, continuous conversation, push-to-talk, and TTS. **Resume** restores the previous voice mode. **Stop** exits the service and clears the saved wake setting. Pressing Volume Down twice pauses the agent when the accessibility service is active.
6. Floating controls are hidden by default. Enable them in **Permissions**. Overlay access is needed for reply bubbles, drawings, and confirmations. Without it, requests that require confirmation are denied.
7. Screen understanding: JPEG frames (long edge 1280, quality 70; MediaProjection change-gated up to ~10 fps with 1 s heartbeat, or Shizuku UiAutomation ~450 ms/frame) go to the multimodal planner, which can `inspect X Y W H` a region, show `answer` cards and speak `say`. Ask “what is on screen / read this” (requires a vision model + network; `FLAG_SECURE` windows capture blank).
8. Typing/sending: `type` searches all interactive windows for editable nodes (`ACTION_FOCUS`/`ACTION_SET_TEXT`, Unicode); falls back to the accessibility IME connection `inputMethod.currentInputConnection.commitText` (Android 13+, Unicode/emoji, borrowed from MuseDive), then paste, on-screen keyboard key nodes, Shizuku UserService (UiAutomation `ACTION_SET_TEXT`/`KeyEvent`, Unicode-capable) or Root `input text` (ASCII/digits). `imeEnter` can also send Enter through the input connection. Taps landing inside the IME window click the underlying app control (e.g. WeChat's Send) via accessibility/Shizuku or hide the IME first, avoiding Baidu IME's voice key.
8.5. MuseDive-inspired interaction touches: single state-machine primary button (Start → Pause → Resume, plus Stop service); when a task finishes/stops while the app is in background a result notification is posted and a short tone plays if voice playback is off; a **Quick Settings tile** ("Freehand Voice") pauses/resumes wake or continuous voice from the notification shade; a **sensitive-app blocklist** in Permissions stops sending screen frames and rejects any command while a blocked app is in front (logged as Privacy blocklist).
9. Background keep-alive (GKD-style): sticky foreground notification, `stopWithTask=false`, `onTaskRemoved`, `PARTIAL_WAKE_LOCK` while continuous/wake word is armed; Permissions has **Keep running (ignore battery optimization)** and **Auto-launch and background activity** (Honor/Huawei startup manager); wake toggle is remembered and resumes on next start; `WakeBootReceiver` tries to restore wake standby after boot/unlock/update using Shizuku capture (Android 14+ may block background microphone FGS start — check the log).
10. Optional remote brain: uncheck **Run the brain on this phone**, use `ws://<pc-ip>:8765/v1/session` (or `adb reverse tcp:8765 tcp:8765`) and run `freefall serve --host 0.0.0.0 --port 8765 …` on the computer. Remote brains get `platform: "linux"` and no Android native commands.

## Root / Shizuku

- **Root**: detected via `su -c id`; uses `input tap/swipe`, `input text` (ASCII/digits only), and `uiautomator dump` to find and tap EditText.
- **Shizuku**: install/start Shizuku, then tap **Root / Shizuku (optional) → Check access** in Permissions. Based on [colonelpanic8/freefall](https://github.com/colonelpanic8/freefall): `bindUserService` + AIDL `IDeviceControl` user service (shell UID 2000) reflectively creates `UiAutomation` and exposes only fixed primitives (`tap`, `swipe`, `key`, `inputText`, `hasFocusedText`, `clickAt`, `clickText`, `screenshot`) — never arbitrary shell commands. When available it also provides screenshot fallback, input/click fallback when accessibility misses nodes, and gesture fallback.
- AccessibilityService still supplies the screen tree, AX queries and most actions.

## Safety modes

| Mode | Behaviour on Android |
| --- | --- |
| `dry-run` | Plans only; ack carries `observed.via="dry-run"` and `planned`. |
| `background` | Accessibility only: node clicks, `ACTION_SET_TEXT`, scroll, global actions, `open`; pointer input refused (`background_focus`). |
| `drive` | Accessibility gestures (tap/long press/swipe) + AX actions, with Shizuku/root fallback; requires Drive consent. |
| `guide` | Never acts; explains/speaks/draws only. |

Confirmations (`confirm.request`) appear as a countdown overlay pill; timeout or no overlay permission = deny. `say` is shown as a bubble (if overlay is on) and optionally spoken by system TTS.

## Protocol mapping

- `session.create`: embedded brain gets `platform: "android"` (remote brain gets `"linux"`); `capabilities` includes `ax.query`, plus `draw`/`draw.visible` when overlay permission is granted; `confirmations` only when overlay is attached.
- Screen: MediaProjection or Shizuku `UiAutomation.takeScreenshot` → JPEG (long edge 1280, quality 70); binary media kind 1 with 13-byte `>BdI` header, then `media.frame.meta`.
- Voice: 24 kHz mono PCM16, 40 ms chunks (kind 2); `input.audio.end` on release or at the end of a continuous utterance. Local RMS VAD: 5 pre-roll chunks, 3 loud chunks to start, 20 quiet chunks (~0.8 s) to end, 30 s cap.
- Wake word: Vosk small English model on 16 kHz PCM. Say “Hey Freehand” or “Okay Freehand”; wake audio stays on-device.
- `computer.commands`: parsed by `core/Commands.kt` (ported from `clients/core/src/lines.rs`); `observed.via` uses protocol values; `ax.query → ax.result` returns the foreground app's accessibility tree (password fields and children omitted); draw lines render on the planned frame mapping; element drawings are refused (no `ax.elements`).
- Frame mapping ring keeps the last 512 frames; overlay chip becomes touch-through during agent gestures.

## Downloads and tests

Download the English preview from [GitHub Releases](https://github.com/ICE-fr/freefall-android/releases).
The APK includes ARM64 and x86_64 libraries and requires Android 10 or later.
The preview uses a CI debug signature. An existing install signed with another
key cannot be upgraded in place. Back up your Freehand settings before removing it.

CI runs the JVM tests and Python voice tests, verifies the APK signature and
ARM64 Python and Vosk libraries, and publishes an SHA-256 checksum. No physical
device was tested for this English preview.

To run the same build with JDK 17, Android SDK 34, and CPython 3.13:

~~~sh
python3.13 -m pip install -r app/requirements.txt
PYTHONPATH=app/src/main/python python3.13 -m unittest discover -s tests -v
FREEHAND_BUILD_PYTHON="$(command -v python3.13)" ./gradlew :app:assembleDebug :app:testDebugUnitTest
~~~

## Known limitations

- API keys are stored in plain private SharedPreferences.
- Screen understanding relies on a cloud multimodal model (vision + network); `FLAG_SECURE` screens capture blank; no offline OCR.
- Speech recognition defaults to English for the embedded brain. It normally needs a hosted key (`openai:…`, `deepseek:asr`, …); local `parakeet`/`whisper-local` would need unbundled `onnxruntime`.
- Wake word uses the small Vosk English model (~42 MB first download), accuracy depends on noise, no low-power DSP, continuous arming costs battery; re-arm after a service restart (auto-restore depends on Android background rules); commands after waking still use brain STT.
- System TTS needs an installed offline English voice. The app leaves spoken feedback off if Android cannot supply one.
- Keep-alive: Honor/Huawei need manual auto-start/background permissions and ignored battery optimizations; after reboot/process kill MediaProjection consent is lost and the agent must be started again; Android 14+ background microphone FGS restrictions may block boot auto-restore.
- Continuous mode has no echo cancellation; noisy rooms can trigger empty utterances; a ~0.8 s pause splits a sentence in two.
- If another app such as GKD takes over accessibility and disables Freehand's service, Volume Down shortcuts and AX actions stop working; keep both enabled. Notification pause/stop works without accessibility.
- Root `input text` is ASCII/digits only; Unicode needs Shizuku UiAutomation or accessibility/paste.
- No `freefall mcp` command or self-updater; remote brain lacks Android native commands.
- Updating `app/src/main/python/freefall` from `freefall-src/src/freefall` requires re-applying Android patches to `brain/loop.py`, `brain/prompt.py`, `commands.py`, `platforms.py`, `safety/gate.py`, `server/session.py`.
- `sms` has no delivery receipt (1000-char limit); `brightness` writes value before manual mode; `timer`/`alarm` UI depends on the clock app; `open` aliases cover common system apps only.
- Fixed issues worth knowing: 512-frame mapping ring avoids `no_frame_mapping`; planner told to use `open "App"` instead of launcher clicks; 5 no-change turns stop as `stuck`; IME-covered taps click the underlying control; desktop chip hidden by default with a Permissions toggle.

## Layout

```
app/src/main/aidl/run/freefall/android/IDeviceControl.aidl  Shizuku user-service primitives
app/src/main/java/run/freefall/android/
  core/BrainClient.kt      WebSocket protocol client (OkHttp)
  core/Commands.kt         command grammar (port of lines.rs)
  core/Draw.kt             draw-line grammar
  core/Mapping.kt          frame px ↔ screen px + 512-frame ring
  core/Media.kt            binary media header
  core/Safety.kt           mode gate
  core/Endpoint.kt         brain URL parsing
  core/SpeechGate.kt       on-device VAD for continuous conversation
  Executor.kt              command execution per mode
  EmbeddedBrain.kt         starts/stops bundled Python brain (Chaquopy)
  FreefallService.kt       foreground service: session, queue, capture, voice, TTS, pause/resume/stop
  FreefallAccessibilityService.kt  AX tree, gestures, input, IME overlay guard, `open`
  DeviceControlService.kt  Shizuku user service (shell UID 2000, UiAutomation input/screenshot)
  ShizukuUserService.kt    Shizuku AIDL binding/helpers
  PrivilegedShell.kt       Root/Shizuku facade and status
  WakeWordEngine.kt        offline Vosk wake word (download/unzip/listen)
  WakeBootReceiver.kt      boot/unlock/update wake restore attempt
  OverlayController.kt     optional chip / bubble / confirm pill / drawing layer
  ScreenCapture.kt         MediaProjection → JPEG frames
  VoiceRecorder.kt         24 kHz PCM16 recorder
  MainActivity.kt          four tabs + permissions/keep-alive/chip toggle
app/src/main/python/freefall/  upstream package + Android patches
app/src/main/python/freefall_android.py  Kotlin↔Python bridge
```
