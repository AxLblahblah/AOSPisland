# AOSPIsland Zygisk module

Runs the island **inside the SystemUI process through Zygisk (Magisk)** — no LSPosed required.

## What it does

- The native module (`jni/main.cpp`, official Zygisk API v5) waits for `com.android.systemui` in
  `preAppSpecialize`, then after specialization loads the **installed AOSPIsland APK's dex** with a
  `PathClassLoader` and calls `ZygiskBridge.enter(app)` on the SystemUI Application.
- `ZygiskBridge` (plain Kotlin, **no Xposed APIs**) builds the island window with the same
  `IslandRuntime` the app uses and drives the **screen-recording live activity** straight from
  SystemUI's own `RecordingController` — via its public `addCallback` API and the
  `com.android.systemui.screenrecord.UPDATE_STATE` broadcast, so it needs **zero method hooking**.
  The island Stop button calls SystemUI's real `stopRecording()`, falling back to
  `RecordingService`'s STOP action.

Scope without LSPosed: island window + system screen recording (timer, Stop). Notification-backed
activities (calls, media, timers) still need the LSPosed hook or overlay mode, because reading
SystemUI's notification listener requires method hooks.

## Build

CI does this automatically (see `.github/workflows/android.yml`, "Build Zygisk module" step),
producing the `AOSPIsland-zygisk-module` artifact. Manually:

```bash
NDK="$ANDROID_HOME/ndk/<version>/toolchains/llvm/prebuilt/linux-x86_64/bin"
"$NDK/aarch64-linux-android26-clang++" -std=c++17 -O2 -shared -fPIC \
  -o zygisk/module/zygisk/arm64-v8a.so zygisk/jni/main.cpp -llog
"$NDK/armv7a-linux-androideabi26-clang++" -std=c++17 -O2 -shared -fPIC \
  -o zygisk/module/zygisk/armeabi-v7a.so zygisk/jni/main.cpp -llog
(cd zygisk/module && zip -qr ../../AOSPIsland-zygisk.zip .)
```

## Install & use

1. Install the `AOSPIsland-zygisk.zip` Magisk module (requires Magisk with Zygisk enabled) and reboot.
2. Install/update the AOSPIsland app.
3. In AOSPIsland settings enable **Island enabled** and **Zygisk mode (Magisk, no LSPosed)**.
4. Do **not** enable it together with LSPosed system mode — pick one host, otherwise you get two islands.

Check status in the app's status box (`AOSPIslandZygisk` tag in logcat) and the island itself.
