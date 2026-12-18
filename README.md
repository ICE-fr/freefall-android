# Freefall for Android

Android app for [Freefall](https://github.com/walidboulanouar/freefall) — the
voice + screen agent that is macOS-only upstream. The APK bundles **both**:

- the **client**: screen and push-to-talk streaming, AccessibilityService
  execution of `computer.commands`, and the companion overlay (status chip,
  `say` bubble, confirmation pill, drawings);
- the **server (brain)**: the unmodified upstream Python `freefall serve`
  package (v0.3.0, MIT), run inside the app by Chaquopy (Python 3.13) on
  `127.0.0.1:8765`. No computer is required.

```
┌─────────────────────────────── one APK ───────────────────────────────┐
│ FreefallService (Kotlin)              EmbeddedBrain (Python 3.13)      │
│ MediaProjection → JPEG ──┐            freefall.server (upstream)       │
│ 24 kHz PCM16 mic (PTT) ──┼─ WebSocket ─▶ planner / decider / gate      │
│ AccessibilityService ◀───┘ ws://127.0.0.1:8765/v1/session             │
│ Overlay (chip/draw/confirm) ◀───── say / label / confirm / commands    │
└────────────────────────────────────────────────────────────────────────┘
```

## Build

Requirements: JDK 17+, Android SDK 34 + NDK (`local.properties` points at
`/usr/local/share/android-commandlinetools`), Python 3.13 on the build machine
(`/usr/local/bin/python3.13`), and network access on the first build (Chaquopy
downloads the Python 3.13 runtime and the pip packages).

```bash
cd freefall-android
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home \
  ./gradlew testDebugUnitTest assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk` (package `run.freefall.android`,
minSdk 29, targetSdk 34, ABIs arm64-v8a + x86_64, about 45 MB).

The Python side is in `app/src/main/python/`:

- `freefall/` — upstream `freefall` package source (LICENSE included) with a
  small Android patch: `platform: "android"` is accepted, the planner prompt
  is Android-specific, and two Android native commands are added to the
  grammar and the prompt:
  - `alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...]`
  - `timer SECONDS ["label"]`
- `freefall_android.py` — the Kotlin↔Python bridge that starts/stops
  `freefall.server.serve` and forwards its logs.

The client executes `alarm` / `timer` with Android's standard
`AlarmClock.ACTION_SET_ALARM` / `ACTION_SET_TIMER` intents (`EXTRA_SKIP_UI`;
the manifest declares `com.android.alarm.permission.SET_ALARM`),
so the planner does not have to tap through the clock app. A weekly repeat is
passed as `EXTRA_DAYS`; `tomorrow` is a one-shot "next HH:MM" when that time
has already passed today, and otherwise becomes a weekly alarm on tomorrow's
weekday (Android's alarm intent has no one-shot future-date extra).

Only the dependencies `freefall serve` needs at runtime are bundled:
`websockets==15.0.1`, `httpx==0.29.0` (+ `anyio`, `httpcore`, `h11`, `idna`,
`certifi`), `pillow==11.0.0` (the Pillow Android wheel available in the
Chaquopy index for Python 3.13). `mcp`/`pydantic` (MCP server command),
`cryptography` (updater), and `onnxruntime` (local Parakeet/Whisper STT) are
not bundled.

## Run

1. Install the APK and grant, in the app's permission checklist:
   microphone, overlay (悬浮窗), the Freefall accessibility service, and
   notifications (optional).

2. In the **内置 brain** card keep **在手机内运行 brain** checked (default) and
   fill in:

   - Planner `provider` (default `openrouter:anthropic/claude-haiku-5.5`)
   - decider (default `openai:gpt-6-luna`)
   - `stt` (default `openai:gpt-4o-mini-transcribe`; use `off` to disable
     push-to-talk transcription)
   - `OPENROUTER_API_KEY`, `OPENAI_API_KEY`, `DEEPSEEK_API_KEY`, and any other
     keys as `KEY=VALUE` lines (e.g. `ANTHROPIC_API_KEY=…`)

   DeepSeek example: `provider` = `deepseek:deepseek-flash` (vision; the
   `deepseek-v4-pro` model is text-only and cannot read the screen),
   `decider` = `local` (offline heuristics, no key) or
   `structured:deepseek:deepseek-flash`, `stt` = `deepseek:asr`, and
   `DEEPSEEK_API_KEY` set.

   Keep the brain address `ws://127.0.0.1:8765/v1/session`. Tap **开始** and
   accept the screen-capture prompt; the service starts the embedded brain,
   waits for `127.0.0.1:8765`, then connects. Brain notes and errors appear in
   the app log prefixed `[brain]`.

3. Optional remote brain: uncheck **在手机内运行 brain**, set the address to
   `ws://<computer-ip>:8765/v1/session` (or use `adb reverse tcp:8765
   tcp:8765` with `ws://127.0.0.1:8765/v1/session`) and run the brain on the
   computer as before:

   ```bash
   cd freefall-src
   freefall serve --host 0.0.0.0 --port 8765 \
     --provider openrouter:anthropic/claude-haiku-5.5 \
     --decider openai:gpt-6-luna \
     --stt openai:gpt-4o-mini-transcribe
   ```

4. Hold **按住说话** (in the app or on the overlay chip) to talk; release to
   send. Typed requests work too. Volume Down twice within one second is the
   kill switch (the Android equivalent of Esc twice): it drops pending commands
   and sends `computer.input.nack` with scope `escape`.

## Safety modes

| Mode | Behaviour on Android |
| --- | --- |
| `dry-run` | Plans only; ack carries `observed.via = "dry-run"` and the `planned` list. Nothing is posted. |
| `background` | AccessibilityService only: node clicks, `ACTION_SET_TEXT`, scrollable-node page scroll, global actions, `open`. Pointer input is refused with `background_focus`. |
| `drive` | Accessibility gestures (tap, long press for right/middle, swipe for drag/scroll) plus the same AX actions. Requires the consent checkbox (`drive_consent`). |
| `guide` | Never acts; acting lines are refused with `bad_command: guide mode never acts`. |

Confirmations (`confirm.request`) are shown as an overlay pill with a countdown;
timeout or no overlay means deny. `say` is shown as a bubble and optionally
spoken with the system TTS.

## Protocol mapping

- `session.create`: `platform: "linux"` (the closest keyboard model),
  `capabilities: ["ax.query"]` plus `["draw", "draw.visible"]` when the overlay
  permission is granted, `confirmations` only when the overlay is attached.
- Screen: MediaProjection → RGBA → JPEG (long edge 1280, quality 70), change
  gated with a 24×24 sample hash and a 1 s heartbeat; binary media kind 1 with
  the 13-byte `>BdI` header, then `media.frame.meta`.
- Voice: 24 kHz mono PCM16, 40 ms chunks, binary media kind 2; release sends
  `input.audio.end` with the last pointer position.
- `computer.commands`: parsed by `core/Commands.kt` (ported from
  `clients/core/src/lines.rs`); results are `computer.command.results` with
  `observed.via` from the protocol list (`dry-run`, `ax-press`, `ax-insert`,
  `ax-value`, `hid-events`, `pid-events`, `noop`, `overlay`).
- `ax.query` → `ax.result` with the foreground app's accessibility tree
  (password fields and their children are never listed).
- Draw lines (`box`, `circle`, `arrow`, `label`, `card`, `pen`, `answer`, …)
  are rendered on the overlay in the coordinates of the frame they were planned
  on; `clear` / `erase` are supported. Element drawings (`#N`) are refused
  because this client does not advertise `ax.elements`.

## Verification status

- `./gradlew testDebugUnitTest`: 15 JVM tests pass — command grammar
  (including `alarm` / `timer`), draw grammar, mapping/safety, embedded-brain
  URL parsing, and a full `BrainClient`
  protocol round-trip against an in-test RFC 6455 WebSocket server
  (session.create/created, commands, frames, audio, results, confirmations,
  nack, client.state, ax.result).
- `./gradlew assembleDebug` (Chaquopy 17.2.0, Python 3.13): builds the APK
  above; verified the APK contains `freefall_android.pyc` + the `freefall`
  package in `app.imy`, Pillow native libs for both ABIs, and
  websockets/httpx in the requirements bundle.
- Embedded brain smoke test on the build machine (same `freefall_android.py`
  bridge + same slim dependency set, Python 3.13): `start()` → brain listening
  on `127.0.0.1` → WebSocket `session.create` (dry-run, platform linux) →
  `session.created` → `stop()` → restart on the same port. PASS.
- NOT RUN: installing and driving the APK on a real Android device or emulator
  (no Android device/emulator is available in this environment). Untested on
  device: Chaquopy `Python.start` on Android, the embedded `websockets` event
  loop, Pillow JPEG/resize, `~/.freefall` unix control socket on app storage,
  MediaProjection consent flow, overlay touch pass-through, and accessibility
  gestures. The first real-device run should check these.

## Known limitations

- API keys are stored in the app's private (unencrypted) SharedPreferences.
- Push-to-talk transcription needs a hosted STT key (`openai:…`, `deepseek:asr`,
  …); local models (`parakeet`, `whisper-local`) need `onnxruntime`, which is
  not bundled.
- The `freefall mcp` command and self-updater are not available in the app.
- The bundled brain is upstream v0.3.0 plus the Android patch described
  above; re-apply that patch if you re-copy `freefall-src/src/freefall` into
  `app/src/main/python/freefall`.
- Native commands are available in the bundled brain only; with the remote
  (computer) brain the app sends `platform: "linux"` and no Android commands.

## Layout

```
app/src/main/java/run/freefall/android/
  core/BrainClient.kt      WebSocket protocol client (OkHttp)
  core/Commands.kt         command grammar (ported from lines.rs)
  core/Draw.kt             draw-line grammar
  core/Mapping.kt          frame px ↔ screen px
  core/Media.kt            binary media header
  core/Safety.kt           mode gate + kill switch
  core/Endpoint.kt         brain WebSocket URL → host/port (embedded brain check)
  Executor.kt              command execution per mode
  EmbeddedBrain.kt         starts/stops the bundled Python brain (Chaquopy)
  FreefallService.kt       foreground service: session, queue, capture, PTT
  FreefallAccessibilityService.kt  AX tree, gestures, global actions, open
  OverlayController.kt     chip / bubble / confirm pill / drawing layer
  ScreenCapture.kt         MediaProjection → JPEG frames
  VoiceRecorder.kt         24 kHz PCM16 push-to-talk
  MainActivity.kt          settings, permissions, PTT, typed input, log
```
