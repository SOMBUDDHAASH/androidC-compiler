# TinyC IDE (Android C Compiler)

Minimal, ultra-low-RAM (< 50 MB target) native C IDE for Android tablets (`arm64-v8a`), powered by cross-compiled **TinyCC** (`libtcc.so`) and a compact bundled Bionic C sysroot.

## Download on Android Tablet

Download the prebuilt debug APK directly from the latest GitHub Release:

- **[Download `app-debug.apk`](https://github.com/SOMBUDDHAASH/androidC-compiler/releases/latest/download/app-debug.apk)**
- All releases: [Releases page](https://github.com/SOMBUDDHAASH/androidC-compiler/releases)

*(Enable **Install unknown apps** for your browser on the tablet when installing `app-debug.apk`.)*

## Features

- **Native Kotlin + XML ViewBinding** — zero Compose, WebView, LSP, or background database overhead.
- **Built-in `arm64-v8a` TinyCC Compiler (`-run`)** — compiles and runs standard C programs locally with a bundled `< 6.5 MB` C sysroot (`stdio.h`, `stdlib.h`, `math.h`, `unistd.h`, `sys/*`, `asm/*`, `linux/*`, etc.).
- **Interactive Console & `stdin`** — live streaming output capped at 32 KB rolling buffer, `Stop` termination, and bottom `stdin` input + `Send` for `scanf()` / `fgets()`.
- **Tablet & Split-Screen Ergonomics:**
  - Compact `44dp` toolbar with collapsible **Console** toggle (auto-opens on **Run**).
  - Responsive layout: horizontal 65%/35% split on widths `>= 600dp`, vertical 60%/40% split on `< 600dp`.
  - Custom `CCodeEditText` with line-number gutter, 4-space auto-indent, debounced regex syntax highlighting, 20-step `ArrayDeque` **Undo/Redo**, and persistent `A-`/`A+` font sizing (`11sp`–`22sp`).
  - Quick-Symbol bar docked above the soft keyboard with `◀` / `▶` cursor-nudge keys, `Tab`, and common C punctuation.
  - Storage Access Framework (**New**, **Open**, **Save**, **Save As**).

## Building from Source

1. Set `sdk.dir` in `local.properties` (or `ANDROID_HOME`) with Android SDK Platform 34 (`compileSdk 34`, `minSdk 24`, `targetSdk 34`).
2. Ensure JDK 17 is active (`JAVA_HOME`).
3. Build the debug APK:
   ```bash
   ./gradlew assembleDebug
   ```
   Output APK: `app/build/outputs/apk/debug/app-debug.apk`
