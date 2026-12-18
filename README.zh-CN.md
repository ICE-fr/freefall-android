# Freehand

[English](README.md) · 中文

Freehand 是 [Freefall](https://github.com/walidboulanouar/freefall) 的 Android 版应用。Freefall 是仅支持 macOS 的语音 + 屏幕代理（Mac 版仍叫 Freefall）。这个 APK 同时打包了**两端**：

- **客户端**：屏幕与按住说话（PTT）/ 连续对话流式传输、通过 AccessibilityService 执行 `computer.commands`，以及配套悬浮层（状态胶囊、`say` 气泡、确认条、绘图）；
- **服务端（brain）**：上游原版 Python `freefall serve` 包（v0.3.0 + main 上到 6557f21 的修复，MIT）加上少量 Android 补丁，由 Chaquopy（Python 3.13）在应用内运行，监听 `127.0.0.1:8765`。不需要电脑。

```
┌─────────────────────────────── one APK ───────────────────────────────┐
│ FreefallService (Kotlin)              EmbeddedBrain (Python 3.13)      │
│ MediaProjection → JPEG ──┐            freefall.server (upstream)       │
│ 24 kHz PCM16 mic (PTT/连续)┼─ WebSocket ─▶ planner / decider / gate      │
│ AccessibilityService ◀───┘ ws://127.0.0.1:8765/v1/session             │
│ Overlay (chip/draw/confirm) ◀───── say / label / confirm / commands    │
└────────────────────────────────────────────────────────────────────────┘
```

## 构建

环境要求：JDK 17+、Android SDK 34 + NDK（`local.properties` 指向 `/usr/local/share/android-commandlinetools`）、构建机上有 Python 3.13（`/usr/local/bin/python3.13`），首次构建需要联网（Chaquopy 会下载 Python 3.13 运行时和 pip 包）。

```bash
cd freefall-android
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home \
  ./gradlew testDebugUnitTest assembleDebug
```

APK 输出：`app/build/outputs/apk/debug/app-debug.apk`（包名 `run.freefall.android`，minSdk 29，targetSdk 34，ABI 为 arm64-v8a + x86_64，约 45 MB）。

Release 构建（已签名）：在仓库根目录创建被 git 忽略的 `keystore.properties`（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`），运行 `./gradlew assembleRelease`，输出 `app/build/outputs/apk/release/app-release.apk`；没有该文件时 release APK 不签名。

Python 部分位于 `app/src/main/python/`：

- `freefall/` —— 上游 `freefall` 包源码（含 LICENSE；已同步 upstream main 至 6557f21，包含连续被拒 3 轮停止的保护 #1226），只做了一处小的 Android 补丁：接受 `platform: "android"`，planner 提示词按 Android 调整，并在语法和提示词里加入 Android 原生命令：
  - `alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...]`
  - `timer SECONDS ["label"]`
  - `sms NUMBER "text"` · `call NUMBER`（打开拨号盘）
  - `url URL` · `navigate "place"` · `share "text"`
  - `volume 0-100|up|down|mute` · `brightness 0-100|up|down` ·
    `flashlight on|off`
- `freefall_android.py` —— Kotlin ↔ Python 桥接脚本，负责启动/停止
  `freefall.server.serve` 并转发日志。

客户端用 Android 标准 Intent / 系统 API 直接执行原生命令，而不是去点击应用界面，因此 planner 不需要驱动时钟应用、拨号键盘或分享对话框：

| 命令 | Android API | 说明 / 权限 |
| --- | --- | --- |
| `alarm` / `timer` | `AlarmClock.ACTION_SET_ALARM` / `ACTION_SET_TIMER` | `SET_ALARM`（普通权限）；`EXTRA_SKIP_UI=true`；`tomorrow` 在今天该时间已过时表示“下一个 HH:MM”的一次性闹钟，否则是明天对应星期几的每周闹钟（Android 闹钟 Intent 没有未来日期的一次性 extra） |
| `sms` | `SmsManager.sendTextMessage`（长短信分片） | 运行时权限 `SEND_SMS`（在「权限」Tab 授权） |
| `call` | `Intent.ACTION_DIAL`（`tel:`） | 只填好拨号盘，由用户点拨出 |
| `url` | `Intent.ACTION_VIEW` | 打开浏览器 |
| `navigate` | `Intent.ACTION_VIEW`（`geo:0,0?q=`） | 打开地图应用 |
| `share` | `Intent.ACTION_SEND` + chooser | 打开系统分享面板 |
| `volume` | `AudioManager`（媒体音量） | 百分比或 up/down/mute |
| `brightness` | `Settings.System.SCREEN_BRIGHTNESS`（手动模式） | 特殊权限 `WRITE_SETTINGS`（在「权限」Tab 授权） |
| `flashlight` | `CameraManager.setTorchMode` | 无需权限 |
| `open "应用"` | launcher intent / `CATEGORY_APP_MESSAGING` 等别名 | 直接打开或切换应用（如 `open "短信"` → 信息） |

只打包了 `freefall serve` 运行时需要的依赖：`websockets==15.0.1`、`httpx==0.29.0`（以及 `anyio`、`httpcore`、`h11`、`idna`、`certifi`）、`pillow==11.0.0`（Chaquopy 的 Python 3.13 索引中可用的 Pillow Android wheel）。`mcp`/`pydantic`（MCP server 命令）、`cryptography`（更新器）、`onnxruntime`（本地 Parakeet/Whisper 语音识别）没有打包。

## 使用

应用分为四个底部 Tab：

- **运行** —— 实时状态、开始/停止、按住说话按钮、连续对话开关、语音唤醒开关、文字输入框；
- **设置** —— Brain 地址、内置 brain 开关、planner/decider/stt 与 API Key；
- **权限** —— 安全模式、Drive 同意开关、确认开关、TTS、**显示桌面悬浮胶囊**（默认关闭，桌面上不再出现状态/按住说/停止按钮；仍可用语音唤醒和音量下键 ×2 急停），以及权限清单（麦克风、悬浮窗、无障碍、短信、修改系统设置、通知、后台保活、自启动、Root/Shizuku）；
- **日志** —— 实时客户端/brain 日志。

1. 安装 APK，在 **权限** Tab 授权：麦克风、悬浮窗、Freehand 无障碍服务、通知（可选），如果要用 `sms` / `brightness` 命令再授权短信 / 修改系统设置。

2. 在 **设置** Tab 保持勾选 **在手机内运行 brain**（默认），并填写：

   - Planner `provider`（默认 `openrouter:anthropic/claude-haiku-5.5`）
   - decider（默认 `openai:gpt-6-luna`）
   - `stt`（默认 `openai:gpt-4o-mini-transcribe`；填 `off` 关闭按住说话转写）
   - `OPENROUTER_API_KEY`、`OPENAI_API_KEY`、`DEEPSEEK_API_KEY`，以及其它任意 `KEY=VALUE` 行（例如 `ANTHROPIC_API_KEY=…`）

   DeepSeek 示例：`provider` = `deepseek:deepseek-flash`（支持视觉；`deepseek-v4-pro` 是纯文本模型，不能看屏幕），`decider` = `local`（离线启发式，不需要 Key）或 `structured:deepseek:deepseek-flash`，`stt` = `deepseek:asr`，并填写 `DEEPSEEK_API_KEY`。

   Brain 地址保持 `ws://127.0.0.1:8765/v1/session`。回到 **运行** Tab，点击 **开始** 并同意录屏弹窗；服务会启动内置 brain，等待 `127.0.0.1:8765` 就绪后连接。Brain 的提示和错误会以 `[brain]` 前缀出现在应用日志里。

3. 可选远程 brain：取消勾选 **在手机内运行 brain**，把地址改为
   `ws://<电脑IP>:8765/v1/session`（或用 `adb reverse tcp:8765
   tcp:8765` 配合 `ws://127.0.0.1:8765/v1/session`），然后在电脑上照旧运行 brain：

   ```bash
   cd freefall-src
   freefall serve --host 0.0.0.0 --port 8765 \
     --provider openrouter:anthropic/claude-haiku-5.5 \
     --decider openai:gpt-6-luna \
     --stt openai:gpt-4o-mini-transcribe
   ```

4. **语音唤醒**（可选）：在「运行」Tab 点「语音唤醒：关」开启。首次会下载约 42 MB 的离线中文模型（Vosk `vosk-model-small-cn-0.22`，缓存到应用 files 目录，需联网下载一次）；就绪后直接说「小爱同学」（也支持「小爱小爱」「嗨小爱」）。唤醒后 TTS 说「在」并自动监听一句指令，交给 brain 处理并播报回复，然后自动回到唤醒待机。模型推理完全在手机本地完成，不发送唤醒音频；需要保持代理服务运行（前台服务持有麦克风和录屏），会持续占用麦克风并耗电。音量下键 ×2 急停也会关闭唤醒。

5. 回复和操作结果默认用系统 TTS 以中文语音播报（「权限」Tab 的 **语音播报** 开关可随时关闭）。Android 上的 brain 会保留最近 12 轮、1 小时内的对话历史；聊天/提问时直接用 `say` 中文回答并朗读，不会去点屏幕；brain 内置的英文错误/状态（如 `Task stopped`、`Stopped after N turns`）会先本地化成中文再朗读。按住 **按住说话**（应用内或悬浮胶囊上）说话，松开发送；也可以点 **连续对话** 进入免按键多轮对话：麦克风保持录音，本地语音活动检测在你停顿后自动发送这一句，等 brain 处理完（并等 TTS 读完，如开启）再自动继续听；再点按钮或点悬浮胶囊上的麦克风关闭。也可以直接打字输入。一秒内连按两次音量下键是急停开关（相当于 Android 版的连按两次 Esc）：它会丢弃待执行命令，并发送 scope 为 `escape` 的 `computer.input.nack`。

   连续对话使用本地 RMS 门限检测 40 ms PCM16 分片：前 5 片预录、连续 3 片超阈值才开始、连续 20 片（约 0.8 秒）静音结束，单句最长 30 秒。整句先缓存在手机上，结束时一次性发送；中途关闭不会发出任何音频。

## 安全模式

| 模式 | Android 上的行为 |
| --- | --- |
| `dry-run` | 只规划；ack 带 `observed.via = "dry-run"` 和 `planned` 列表，不执行任何操作。 |
| `background` | 只通过 AccessibilityService：按节点点击、`ACTION_SET_TEXT`、按可滚动节点翻页、全局操作、`open`。指针输入会以 `background_focus` 被拒绝。 |
| `drive` | Accessibility 手势（点击、长按代替右键/中键、滑动代替拖动/滚动）加上同样的 AX 操作。需要勾选同意（`drive_consent`）。 |
| `guide` | 绝不操作；操作类命令会以 `bad_command: guide mode never acts` 被拒绝。 |

确认请求（`confirm.request`）会以带倒计时的悬浮条显示；超时或没有悬浮窗权限都视为拒绝。**语音播报**默认开启（「权限」Tab 可关闭）：系统 TTS 会用小爱同学式语音朗读 `say` 回复、操作结果（brain 没有 `say` 时播报任务 outcome）以及用户可见的错误；朗读时状态胶囊显示 `Speaking`，连续对话会等 TTS 读完再恢复拾音，避免把自己的声音当成用户输入。TTS 在有中文语音包时设为 `zh-CN`，并使用助手的语音音频属性。

## 协议映射

- `session.create`：使用内置 brain 时 `platform: "android"`（打过补丁的 brain 接受它并追加 Android 提示词；远程上游 brain 不接受 `android`，因此连远程时发送 `"linux"`），`capabilities: ["ax.query"]`，有悬浮窗权限时再加 `["draw", "draw.visible"]`，只有悬浮层就绪时才带 `confirmations`。
- 屏幕：MediaProjection → RGBA → JPEG（长边 1280，质量 70），用 24×24 采样哈希做变化门控，另有 1 秒心跳；二进制媒体类型 1，带 13 字节 `>BdI` 头，随后是 `media.frame.meta`。
- 语音：24 kHz 单声道 PCM16，40 ms 分片，二进制媒体类型 2；松开（或连续对话一句结束）时发送 `input.audio.end` 和最后的指针位置。
- `computer.commands`：由 `core/Commands.kt` 解析（移植自 `clients/core/src/lines.rs`）；结果通过 `computer.command.results` 发送，`observed.via` 使用协议列表（`dry-run`、`ax-press`、`ax-insert`、`ax-value`、`hid-events`、`pid-events`、`noop`、`overlay`）。
- `ax.query` → `ax.result`，返回前台应用的无障碍树（密码框及其子节点永远不会列出）。
- 绘图行（`box`、`circle`、`arrow`、`label`、`card`、`pen`、`answer` 等）按规划时那一帧的坐标画在悬浮层上；支持 `clear` / `erase`。元素绘图（`#N`）会被拒绝，因为本客户端没有声明 `ax.elements`。

## 验证状态

- `./gradlew testDebugUnitTest`：20 个 JVM 测试全部通过 —— 命令语法（包含所有 Android 原生命令）、绘图语法、坐标映射/安全判定、内置 brain URL 解析、连续对话 `SpeechGate`（预录、短噪声不触发、静音结束、30 秒上限），以及 `BrainClient` 对测试内 RFC 6455 WebSocket 服务器的完整协议往返（session.create/created、命令、画面帧、音频、结果、确认、nack、client.state、ax.result）。
- 真机连续对话验证（荣耀 BSN-AN00）：打开连续对话后由电脑扬声器播放“你好，测试一下连续对话”，应用自动切成 3.8 秒语音发送、brain 转写并回复，任务结束后自动回到 Listening；第二轮无需任何点击再次自动拾音并发送，全程正常恢复监听与关闭。
- `./gradlew assembleDebug`（Chaquopy 17.2.0，Python 3.13）：成功构建上面的 APK；已确认 APK 的 `app.imy` 中包含 `freefall_android.pyc` 和 `freefall` 包、两个 ABI 的 Pillow 原生库，以及 requirements 包中的 websockets/httpx。
- 构建机上的内置 brain 冒烟测试（同一个 `freefall_android.py` 桥接 + 同样的精简依赖，Python 3.13）：`start()` → brain 监听 `127.0.0.1` → WebSocket `session.create`（dry-run，platform linux）→ `session.created` → `stop()` → 在同一端口重启。通过。
- 真机测试（荣耀 BSN-AN00，Android，arm64）：安装 APK 并通过 WebSocket 驱动真实的内置 brain（DeepSeek）。端到端验证通过（自然语言 → planner 行 → 客户端执行 → `done`）：
  `alarm 08:30 "Alarm" tomorrow`（荣耀时钟显示 `08:30 / Alarm | 只响一次`）、`timer 600 "tea"`（荣耀时钟显示 `00:10:00 / tea` 计时器）、`volume 30`、`volume up`、`flashlight on` / `flashlight off`、`brightness 60`（系统设置 153/255，手动模式）、`call 10086`（打开拨号盘）、`url https://example.com`、`navigate "Beijing West Railway Station"`、`share "hello world"`。在应用内「权限」Tab 授予了短信权限；授权前执行 `sms 10086 "hello"` 会明确失败并返回 `sms_failed: SEND_SMS permission is not granted…`；测试过程中没有真正发送短信。
- 未签名的 debug APK —— 日常使用请用自己的 keystore 签名。

## 已知限制

- API Key 明文保存在应用私有的 SharedPreferences 中（未加密）。
- 按住说话的语音转写需要托管 STT Key（`openai:…`、`deepseek:asr` 等）；本地模型（`parakeet`、`whisper-local`）需要 `onnxruntime`，未打包。
- 语音唤醒使用 Vosk 小号中文模型（~42 MB，首次下载；APK 因 native 库增大约 20 MB），识别准确率受环境噪音影响，没有低功耗 DSP，常开会增加耗电；服务停止/重启后需重新开启唤醒。模型只做本地关键词检测，后续指令仍走 brain STT。
- 语音播放使用 Android 系统 TextToSpeech 引擎（装了中文语音包时用中文）；如果手机没有中文 TTS 语音数据，可能用默认语言朗读或没有声音，不是云端神经网络音色。
- 应用内不提供 `freefall mcp` 命令和自动更新器。
- 内置 brain 是上游 v0.3.0 加上前面描述的 Android 补丁；如果从 `freefall-src/src/freefall` 重新拷贝源码到 `app/src/main/python/freefall`，需要重新应用补丁。
- 原生命令只在内置 brain 下可用；使用远程（电脑端）brain 时应用发送 `platform: "linux"`，没有 Android 命令。
- `sms` 把文本交给 `SmsManager`，没有送达回执；返回 `ok` 只代表已提交给短信栈，不代表已送达。短信内容上限 1000 字符，号码会校验格式（`[0-9+*#()\- ]`，至少两位数字）。
- `brightness` 先写亮度值再切手动模式，因为部分 ROM（荣耀/华为）在模式切换时会恢复自己的滑块值。
- `timer` / `alarm` 的系统界面行为取决于时钟应用；荣耀会静默保存（`EXTRA_SKIP_UI=true`）。
- Android 上会提示 planner 用 `open "应用"`（例如 `open "短信"`）直接打开应用，不要在主屏上找图标反复点击；如果连续 5 轮操作都没有让屏幕发生变化，任务会以 stuck 停止，而不是重复点到 max_turns。
- 后台保活（类似 GKD）：代理运行时保持常驻前台通知，应用从最近任务划掉后仍继续运行（`stopWithTask=false` + `onTaskRemoved`）；连续对话/语音唤醒开启期间持有 `PARTIAL_WAKE_LOCK` 让熄屏也能继续监听；「权限」Tab 新增 **后台保活（忽略电池优化）** 与 **自启动 / 后台活动** 入口（直接跳荣耀/华为应用启动管理），语音唤醒开关会记住，重新启动代理后自动恢复。荣耀/华为仍需在应用启动管理里把 Freehand 设为“手动管理”并允许自启动、关联启动、后台活动，否则系统清理后无法恢复。
- 通知栏操作分开：**暂停** 会停止当前连续对话/语音唤醒/朗读并丢弃待执行命令，但保留服务与 brain 会话，通知变为 **继续 / 停止**；点 **继续** 恢复暂停前的语音模式；点 **停止** 直接退出前台服务（同时关闭唤醒记忆）。
- 桌面悬浮胶囊默认隐藏：服务启动后只在通知栏保留前台通知；如需状态胶囊/按住说按钮，在「权限」Tab 勾选 **显示桌面悬浮胶囊** 即时显示。说话气泡、确认条和绘图仍通过悬浮窗权限工作；不需要这些也可关闭悬浮窗权限。
- 可选 Root / Shizuku 兜底：有 Root（`su`）或已安装并授权 Shizuku 时，在「权限」Tab 点 **Root / Shizuku（可选）** 的“检测/授权”；输入时会用 shell 执行 `uiautomator dump` 找输入框并 `input tap` + `input text`（仅 ASCII/数字），手势注入失败时也会用 `input tap/swipe` 兜底。屏幕树/原生命令仍然走无障碍服务。Shizuku 集成参照 [colonelpanic8/freefall](https://github.com/colonelpanic8/freefall) 的 Android 方案：使用 `dev.rikka.shizuku:api/provider:13.1.5`，通过 `bindUserService` + AIDL 用户服务（shell UID 2000）内反射创建 `UiAutomation`，用 `ACTION_SET_TEXT` / `KeyEvent` 注入文本、`injectInputEvent` 注入触摸手势，RPC 仅暴露固定原语（因此 `gradle.properties` 开启了 `android.useAndroidX=true`，只为传递依赖 `androidx.annotation`）。
- 输入法遮挡处理：若模型点击的坐标落在输入法窗口范围内（截图里通常看不到百度键盘），会优先通过无障碍节点点击被遮挡的 App 控件（如微信“发送”按钮），必要时用 Shizuku UiAutomation 节点点击，再不行先收起输入法后重点，避免误触百度输入法的语音键。
- 输入不再依赖模型给的坐标：`type` 会在所有可交互窗口里找可编辑节点/输入框候选并直接 `ACTION_FOCUS`/`ACTION_CLICK`/`ACTION_SET_TEXT`；找不到可编辑节点时，可用屏幕键盘的按键节点兜底（仅 ASCII/数字）。提示词也要求模型直接用 `type`，不必先猜输入框坐标。
- 帧映射环形缓冲保留最近 512 帧（最高采集速率约 50 秒），避免模型思考较久、屏幕又在变化时出现 `no_frame_mapping`；代理执行手势期间状态胶囊会临时变为触摸穿透，避免抢走点击或误触关闭连续对话。
- 连续对话的语音活动检测在本机用固定 RMS 下限（并对稳定背景噪声自适应）实现，没有回声消除：环境很吵时可能触发空句（brain 返回 `audio` “No speech heard”，应用自动继续监听），约 0.8 秒以上的停顿会把一句话拆成两轮。它不是上游的 realtime Live 模式：回复仍然是 `say` 文本（可选 TTS 朗读），不是流式音频。

## 目录结构

```
app/src/main/java/run/freefall/android/
  core/BrainClient.kt      WebSocket 协议客户端（OkHttp）
  core/Commands.kt         命令语法（移植自 lines.rs）
  core/Draw.kt             绘图行语法
  core/Mapping.kt          画面像素 ↔ 屏幕像素
  core/Media.kt            二进制媒体头
  core/Safety.kt           模式门控 + 急停开关
  core/Endpoint.kt         brain WebSocket URL → host/port（内置 brain 检查）
  Executor.kt              按模式执行命令
  EmbeddedBrain.kt         启动/停止打包的 Python brain（Chaquopy）
  FreefallService.kt       前台服务：会话、命令队列、录屏、PTT
  FreefallAccessibilityService.kt  无障碍树、手势、全局操作、open
  OverlayController.kt     胶囊 / 气泡 / 确认条 / 绘图层
  ScreenCapture.kt         MediaProjection → JPEG 帧
  VoiceRecorder.kt         24 kHz PCM16 按住说话
  core/SpeechGate.kt       连续对话的本地语音活动检测
  MainActivity.kt          四个 Tab：运行、设置、权限、日志
```
