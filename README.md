# Freehand

English · [中文](README.zh-CN.md)

Android app (Freehand) for [Freefall](https://github.com/walidboulanouar/freefall) — the
voice + screen agent that is macOS-only upstream. The APK bundles **both**:

- the **client**: screen and push-to-talk/continuous-voice streaming, AccessibilityService
  execution of `computer.commands`, and the companion overlay (status chip,
  `say` bubble, confirmation pill, drawings);
- the **server (brain)**: the upstream Python `freefall serve`
  package (v0.3.0 plus upstream main fixes up to 6557f21, MIT), run inside the app by Chaquopy (Python 3.13) on
  `127.0.0.1:8765`. No computer is required.

```
┌─────────────────────────────── one APK ───────────────────────────────┐
│ FreefallService (Kotlin)              EmbeddedBrain (Python 3.13)      │
│ MediaProjection → JPEG ──┐            freefall.server (upstream)       │
│ 24 kHz PCM16 mic (PTT/连续)┼─ WebSocket ─▶ planner / decider / gate      │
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

Release build (signed): create a git-ignored `keystore.properties` in the repo
root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) and run
`./gradlew assembleRelease`; the APK is
`app/build/outputs/apk/release/app-release.apk`. Without that file the release
APK is unsigned.

The Python side is in `app/src/main/python/`:

- `freefall/` — upstream `freefall` package source (LICENSE included) with a
  small Android patch: `platform: "android"` is accepted, the planner prompt
  is Android-specific, and Android native commands are added to the grammar
  and the prompt:
  - `alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...]`
  - `timer SECONDS ["label"]`
  - `sms NUMBER "text"` · `call NUMBER` (opens the dialer)
  - `url URL` · `navigate "place"` · `share "text"`
  - `volume 0-100|up|down|mute` · `brightness 0-100|up|down` ·
    `flashlight on|off`
- `freefall_android.py` — the Kotlin↔Python bridge that starts/stops
  `freefall.server.serve` and forwards its logs.

The client executes native commands with Android's standard intents / system
APIs instead of tapping apps, so the planner does not have to drive the clock
app, dialer keypad or share dialog:

| Command | Android API | Notes / permission |
| --- | --- | --- |
| `alarm` / `timer` | `AlarmClock.ACTION_SET_ALARM` / `ACTION_SET_TIMER` | `SET_ALARM` (normal); `EXTRA_SKIP_UI=true`; `tomorrow` is one-shot "next HH:MM" when that time passed today, otherwise a weekly alarm on tomorrow's weekday (Android's alarm intent has no one-shot future-date extra) |
| `sms` | `SmsManager.sendTextMessage` (multipart for long texts) | runtime `SEND_SMS` (授权 in 权限 tab) |
| `call` | `Intent.ACTION_DIAL` (`tel:`) | fills the dialer; the user taps call |
| `url` | `Intent.ACTION_VIEW` | opens the browser |
| `navigate` | `Intent.ACTION_VIEW` (`geo:0,0?q=`) | opens the maps app |
| `share` | `Intent.ACTION_SEND` + chooser | opens the share sheet |
| `volume` | `AudioManager` (media stream) | percentage or up/down/mute |
| `brightness` | `Settings.System.SCREEN_BRIGHTNESS` (manual mode) | special access `WRITE_SETTINGS` (授权 in 权限 tab) |
| `flashlight` | `CameraManager.setTorchMode` | no permission |

Only the dependencies `freefall serve` needs at runtime are bundled:
`websockets==15.0.1`, `httpx==0.29.0` (+ `anyio`, `httpcore`, `h11`, `idna`,
`certifi`), `pillow==11.0.0` (the Pillow Android wheel available in the
Chaquopy index for Python 3.13). `mcp`/`pydantic` (MCP server command),
`cryptography` (updater), and `onnxruntime` (local Parakeet/Whisper STT) are
not bundled.

## Run

The app has four bottom tabs:

- **运行** — live status, 开始/停止, hold-to-talk button, typed request box;
- **设置** — Brain address, embedded brain toggle, planner/decider/stt and API
  keys;
- **权限** — safety mode, Drive consent, confirmation toggle, TTS, and the
  permission checklist (microphone, overlay, accessibility, SMS, modify system
  settings, notifications);
- **日志** — the live client/brain log.

1. Install the APK and in the **权限** tab grant: microphone, overlay (悬浮窗),
   the Freehand accessibility service, notifications (optional), and SMS /
   modify system settings if you use the `sms` / `brightness` commands.

2. In the **设置** tab keep **在手机内运行 brain** checked (default) and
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

   Keep the brain address `ws://127.0.0.1:8765/v1/session`. Go to **运行**, tap
   **开始** and accept the screen-capture prompt; the service starts the embedded brain,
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

4. Optional **语音唤醒** (wake word) on the 运行 tab: the first enable downloads
   a ~42 MB offline Chinese Vosk model (`vosk-model-small-cn-0.22`) into app
   files; say 「小爱同学」 (or 「小爱小爱」/「嗨小爱」) to wake. It speaks
   "在", listens to one utterance, runs it through the brain, speaks the reply
   and returns to wake standby. Detection is fully on-device; the foreground
   service (mic + capture) must stay running, which costs battery. The kill
   switch also turns wake word off.

5. Voice replies are spoken in Chinese by default (like a phone assistant):
   the **语音播报** checkbox in **权限** turns system TTS on/off for replies,
   operation results and errors. On Android the brain also keeps a rolling
   conversation history (last 12 turns, one hour) and answers chat/questions
   with spoken `say` text without touching the phone; built-in brain status
   messages are localized to Chinese before they are spoken. Hold **按住说话** (in the app or on the overlay chip) to talk; release to
   send. Or tap **连续对话** for hands-free multi-turn voice: the mic stays
   open, local voice-activity detection sends each utterance when you stop
   speaking, waits for the brain's turn, then listens again (paused while the
   brain is working or TTS is speaking; tap the button again, or tap the
   overlay mic, to turn it off). Typed requests work too. Volume Down twice
   within one second is the kill switch (the Android equivalent of Esc twice):
   it drops pending commands and sends `computer.input.nack` with scope
   `escape`.

   Continuous mode uses a local RMS gate on 40 ms PCM16 chunks: 5 chunks of
   pre-roll, 3 loud chunks to start, 20 quiet chunks (~0.8 s) to end, and a
   30 s cap per utterance. Each utterance is buffered on the phone and sent
   as one audio stream when it ends, so stopping mid-sentence sends nothing.

## Safety modes

| Mode | Behaviour on Android |
| --- | --- |
| `dry-run` | Plans only; ack carries `observed.via = "dry-run"` and the `planned` list. Nothing is posted. |
| `background` | AccessibilityService only: node clicks, `ACTION_SET_TEXT`, scrollable-node page scroll, global actions, `open`. Pointer input is refused with `background_focus`. |
| `drive` | Accessibility gestures (tap, long press for right/middle, swipe for drag/scroll) plus the same AX actions. Requires the consent checkbox (`drive_consent`). |
| `guide` | Never acts; acting lines are refused with `bad_command: guide mode never acts`. |

Confirmations (`confirm.request`) are shown as an overlay pill with a countdown;
timeout or no overlay means deny. With **语音播报** on (default), the system TTS
speaks `say` replies, task outcomes (when the brain did not already `say` the
result), and user-facing errors in assistant style; the status pill shows
`Speaking` and continuous mode waits for TTS to finish before listening again
(so it does not transcribe its own voice). The TTS engine is configured for
`zh-CN` when available with assistant speech audio attributes.

## Protocol mapping

- `session.create`: `platform: "android"` when using the embedded brain (the
  patched brain accepts it and appends the Android prompt; a remote upstream
  brain rejects `android`, so the app sends `"linux"` there),
  `capabilities: ["ax.query"]` plus `["draw", "draw.visible"]` when the overlay
  permission is granted, `confirmations` only when the overlay is attached.
- Screen: MediaProjection → RGBA → JPEG (long edge 1280, quality 70), change
  gated with a 24×24 sample hash and a 1 s heartbeat; binary media kind 1 with
  the 13-byte `>BdI` header, then `media.frame.meta`.
- Voice: 24 kHz mono PCM16, 40 ms chunks, binary media kind 2; release (or
  the end of a continuous-mode utterance) sends `input.audio.end` with the
  last pointer position.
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

- `./gradlew testDebugUnitTest`: 20 JVM tests pass — command grammar
  (including all Android native commands), draw grammar, mapping/safety, embedded-brain
  URL parsing, continuous-voice `SpeechGate` (pre-roll, click rejection,
  silence end, 30 s cap), and a full `BrainClient`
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
- Device test on an Honor BSN-AN00 (Android, arm64): installed the APK and
  drove the live embedded brain (DeepSeek) over WebSocket. Verified end to end
  — natural language → planner line → client execution → `done`:
  `alarm 08:30 "Alarm" tomorrow` (Honor clock showed `08:30 / Alarm | 只响一次`),
  `timer 600 "tea"` (Honor clock showed the `00:10:00 / tea` timer),
  `volume 30`, `volume up`, `flashlight on` / `flashlight off`,
  `brightness 60` (system setting 153/255, manual mode), `call 10086` (dialer
  opened), `url https://example.com`, `navigate "Beijing West Railway
  Station"`, `share "hello world"`. The SMS permission row was granted from
  the app and `sms 10086 "hello"` failed cleanly before the grant with
  `sms_failed: SEND_SMS permission is not granted…`; an actual SMS was NOT sent
  during testing.
- Unsigned debug APK — sign it with your own keystore for daily use.
## Known limitations

- API keys are stored in the app's private (unencrypted) SharedPreferences.
- Push-to-talk transcription needs a hosted STT key (`openai:…`, `deepseek:asr`,
  …); local models (`parakeet`, `whisper-local`) need `onnxruntime`, which is
  not bundled.
- Wake word uses the small Vosk Chinese model (~42 MB first-use download; adds
  ~20 MB of native libs to the APK), has no low-power DSP and runs continuously
  while armed, so expect battery use; accuracy depends on noise. Re-arm after a
  service restart. Wake audio stays on-device; the command after waking still
  goes to the brain's STT.
- Voice playback uses Android's system TextToSpeech engine (Chinese voice when
  installed). If the phone has no Chinese TTS voice/data, replies may be read
  with the default locale or be silent; this is not a cloud neural voice.
- The `freefall mcp` command and self-updater are not available in the app.
- The bundled brain is upstream v0.3.0 plus the Android patch described
  above; re-apply that patch if you re-copy `freefall-src/src/freefall` into
  `app/src/main/python/freefall`.
- Native commands are available in the bundled brain only; with the remote
  (computer) brain the app sends `platform: "linux"` and no Android commands.
- `sms` hands the text to `SmsManager` without a delivery report; the `ok`
  result means the SMS was submitted, not delivered. Messages are limited to
  1000 characters and phone numbers are validated (`[0-9+*#()\- ]`, at least
  two digits).
- Continuous mode runs voice-activity detection on-device with a fixed RMS floor
  (adapting to steady background noise); it has no echo cancellation, so a very
  noisy room can trigger empty utterances (the brain answers "No speech heard"
  and listening resumes), and a ~0.8 s pause splits one sentence into two turns.
  It is not the upstream realtime Live mode: replies arrive as `say` text (with
  optional TTS), not streaming audio.
- `brightness` is written before switching to manual mode because some ROMs
  (Honor/Huawei) restore their own slider value when the mode changes.
- Notification actions are separate: **暂停** stops continuous voice/wake word/TTS and drops pending commands but keeps the service and brain session alive (notification switches to **继续 / 停止**); **继续** restores the previous voice mode; **停止** exits the foreground service (and disables the saved wake toggle).
- The desktop floating capsule is hidden by default: after starting there is no on-screen status/mic/stop button, only the required foreground notification. Enable **显示桌面悬浮胶囊** in the 权限 tab to show it live. Speech bubbles, confirmations and drawings still use the overlay permission; voice wake word and Volume Down ×2 work without the chip.
- Background keep-alive (GKD-style): the agent runs as a sticky foreground
  notification, survives swiping the task away (`stopWithTask=false` +
  `onTaskRemoved`), and holds a `PARTIAL_WAKE_LOCK` while continuous voice or
  wake word is armed so screen-off listening works. The 权限 tab has **后台保活
  （忽略电池优化）** (ignore battery optimizations) and **自启动 / 后台活动**
  (opens Honor/Huawei app-launch manager) rows; the wake-word toggle is
  remembered and resumes on the next agent start. On Honor/Huawei set Freehand
  to manual management with auto-start/background activity allowed.
  MediaProjection consent still cannot be restored after a reboot or process
  kill without reopening the app once (unlike GKD, which needs no capture token).
- Optional Root / Shizuku fallback: on a rooted phone (`su`) or with Shizuku
  installed and permission granted (tap **检测/授权** on the **Root / Shizuku**
  row in the 权限 tab), text input falls back to `uiautomator dump` + `input
  tap` + `input text` (printable ASCII/digits only) and failed accessibility
  gestures fall back to `input tap/swipe`. The accessibility service is still
  used for screen frames/AX/native commands. Shizuku follows
  colonelpanic8/freefall's Android design: `dev.rikka.shizuku:api/provider:13.1.5`
  with `bindUserService` + an AIDL user service (shell UID 2000) that creates
  `UiAutomation` reflectively and exposes fixed text/key/tap/swipe primitives
  (`ACTION_SET_TEXT` / `KeyEvent` / `injectInputEvent`). `gradle.properties`
  sets `android.useAndroidX=true` for the `androidx.annotation` transitive.
- Keyboard-overlay guard: when a tap falls inside the IME window (the model cannot see the Baidu keyboard in the frame), the client clicks the underlying app node via accessibility/UiAutomation (e.g. WeChat's 发送 button) or hides the IME and retries, instead of hitting the keyboard's voice key.
- Typing no longer needs the model's input-box coordinates: `type` locates the focused/editable node (or an input-like candidate by hint/description) across all interactive windows and uses `ACTION_FOCUS`/`ACTION_CLICK`/`ACTION_SET_TEXT`; if no editable node is exposed, it falls back to clicking on-screen keyboard keys through accessibility (ASCII/digits only).
- On Android the planner is told to use `open "App"` (e.g. `open "短信"`) instead
  of hunting for Home-screen icons; if 5 turns in a row change nothing on screen
  the run stops as stuck instead of repeating the same clicks until max_turns.
- The frame mapping ring keeps the last 512 frames (about 50 s at max capture
  rate) so a model's planning frame is still resolvable after slow model calls;
  the status chip becomes touch-through while the agent dispatches a gesture
  so it cannot steal the tap or toggle continuous mode.
- The `timer` / `alarm` system UI behaviour depends on the clock app; Honor
  saves them silently (`EXTRA_SKIP_UI=true`).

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
  core/SpeechGate.kt       on-device VAD for continuous conversation
  MainActivity.kt          settings, permissions, PTT, typed input, log
```
