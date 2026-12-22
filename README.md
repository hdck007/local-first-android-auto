# 🪡 Needle Launcher

> 🎙️ Talk to your phone. 📱 It taps, types and scrolls for you. 🔒 100% on-device.

An on-device voice assistant for Android that drives any app the way you would:
you say what to do, step by step, and it taps, types, scrolls and searches for you.
Everything runs on the phone — speech, decisions and vision. ☁️🚫 No cloud, 🔑🚫 no API key.

🧒 It is deliberately **not** a smart agent. It does not plan. You guide it like a
child — "open chrome", "search for weather in london", "tap the first link",
"scroll down", "again" — and it does exactly one simple thing for each. The only
shortcut it takes is opening an app by name.

## 🎬 Demo

https://github.com/user-attachments/assets/209d4f17-7fad-42bc-a2b8-d212d2248169

[▶️ Watch the demo (52 s)](docs/demo.mp4): open Chrome → search for cute cats →
tap the first link → scroll down → "again again" (scrolls twice) → go back →
"is there a search bar" → "open settings and tap display" (two steps) → go home.
Recorded on the Android emulator at 1.5× speed. For a clean recording the commands
were sent as text through the debug receiver; everything after hearing (Needle's
decision, finding the target, the tap) is the same as when spoken. The green
panel lists each command, and the dark one shows the live trace.

## ✨ What it does

- 👂 **Always listening** (on-device streaming speech recognition). A floating bar shows
  your words live as you speak; drag it anywhere.
- 📋 **Queue**: speak while it's busy and commands wait their turn; the actions bar shows
  what's done, running and queued. "stop" clears the queue.
- 🔗 **Compound commands** become steps: "open chrome and search for youtube",
  "open calendar click on the arrow on the bottom right".
- 🔁 **Repeats**: "again", "more", "keep going", and runs of them — "again again again" = 3.
- ❓ **Questions answered on screen**: "is there a login button?" → *Yes — "Log in" at the
  bottom right*. "what's on the screen?" → a short summary.
- 📍 **Positions**: "the arrow in the bottom right", "the first link", "top left corner".
- 🏷️ **Show names**: say "show names" and every button gets a tag with the name to say.
  Unnamed icons get a number — "tap 7". Numbers never clash with real number buttons.
- 🔢 **Numbers**: "tap 5" presses the 5 key; "type twenty five" types `25`.
- 🐞 **Debug bar**: what it heard, what Needle decided and why.

### 🧰 Tools

Needle (the decision model) picks exactly one of these per step:

`open_app` · `click` · `type_text` · `clear_text` · `submit` · `search` · `scroll` ·
`swipe` · `long_press` · `double_tap` · `zoom` · `go_back` · `go_home` · `close_app` ·
`system` · `repeat_last` · `is_on_screen` · `describe_screen`

## ⚙️ How a command runs

```
mic ──► Kroko streaming ASR (sherpa-onnx) ──► live words on the bar
                                         └──► Needle decides early, while you speak
final words ──► split into steps ──► Needle 3 picks a tool ──► harness acts
                                                               │
            target on screen? accessibility tree ──► Mirage (vision) ──► zoomed Mirage
                                                               │
                                              act ──► verify the screen changed
```

- 🧠 **Needle 3** (Cactus, ~35 MB) picks the tool and its argument from your words.
  Its instructions and tool list are pinned once at start and never change, so each
  decision only reads your words.
- 🤖 **The harness** turns that into touches: it finds the target in the accessibility
  tree first and falls back to **Mirage** (Cactus vision model, ~22 MB, loaded on first
  use) on screens the tree can't describe. It never opens menus or scrolls on its own.
- 🗣️ **Kroko** (streaming Zipformer via sherpa-onnx) does speech recognition, English only.

## ⚡ Performance

Measured end to end (speech recognised → action done):

| | Emulator (Apple Silicon host) | Realme 3 Pro (Snapdragon 710, 3.7 GB, Android 11) |
|---|---|---|
| Needle decision | 0–20 ms (early) · ~110 ms | ~0.9–1.3 s |
| go back / go home | 67–78 ms | — |
| scroll down | ~170 ms | — |
| Memory (idle) | ~330 MB | ~313 MB |

⏱️ Speech end → words recognised is ~0.2–0.45 s.

## 🛠️ Build

📦 Requirements: JDK 17, Android SDK (API 36), Android NDK r27+, an arm64 device or emulator
running Android 11+.

The models and third-party binaries are **not** in this repo (size and licences).
Get them first:

| File | Where it goes | Source |
|---|---|---|
| `needle3.cact`, `mirage.cact` | `app/src/main/assets/needle/model/` | [Cactus](https://cactuscompute.com) |
| `libcactus.a`, `cactus.h` | `native/cactus/` | `cactus download android-arm64` |
| `sherpa-onnx-2.0.4.aar` | `app/libs/` | [sherpa-onnx releases](https://github.com/k2-fsa/sherpa-onnx/releases) (Apache-2.0) |
| Kroko streaming English model: `encoder.onnx`, `decoder.onnx`, `joiner.onnx`, `tokens.txt` | `app/src/main/assets/sherpa/kroko/` | [Banafo Kroko](https://huggingface.co/Banafo) (non-commercial licence) |

Then:

```bash
# native bridge to the Cactus engine
ANDROID_NDK_HOME=/path/to/android-ndk-r27d native/build.sh

# app, tests, lint
./gradlew clean assembleDebug testDebugUnitTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 📲 Set up on the phone

Open **Needle** and follow the three steps:

1. ♿ **Accessibility → Needle → On** — lets it read the screen and tap.
2. 🎤 **Microphone → Allow**.
3. 🔋 **Keep running** — so closing the app doesn't stop it.

⚠️ On ColorOS / Realme / OPPO phones also lock Needle in Recents and allow auto launch and
background activity, or the system's memory cleaner will close it.

## 🐛 Debugging

A broadcast receiver (guarded by `android.permission.DUMP`, so only `adb` can use it)
drives the agent without speaking:

```bash
R="-n com.needle.launcher/.DebugReceiver"
adb shell "am broadcast $R -a com.needle.launcher.SAY --es text 'open chrome and search for cats'"
adb shell "am broadcast $R -a com.needle.launcher.ROUTE --es mode needle --esa texts 'go back,scroll down'"
adb logcat -s NeedleTrace NeedleTiming
```

`build-bench/bench.sh` speaks commands at the emulator's microphone (macOS `say`) and
prints heard → decided → done times.

## 🚧 Known limits

- 🇬🇧 English only.
- 🙈 Needle decides from your words alone (it doesn't see the screen), so a vague
  "tap it" needs the thing to be named.
- 🐢 On slow phones each decision takes about a second.
- 📢 Background speech that sounds like a command is acted on.

## 📄 Licence

The code in this repository is MIT-licensed (see `LICENSE`). The models and libraries
listed under **Build** keep their own licences; Kroko's does not allow commercial use.
