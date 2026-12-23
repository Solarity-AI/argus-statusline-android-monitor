# StatusLine: pictures and a recorded run

StatusLine shows how busy an Android phone is, right in the status bar: CPU (C), GPU (G) and RAM (R) in use, and the download and upload speed. It works offline.

## In the status bar

![C, G and R right of the camera hole in a portrait status bar](assets/statusbar-app.png)

![The same readings on 1 line in landscape](assets/statusbar-landscape.png)

These pictures come from an Android emulator, which has no GPU counter, so G shows `--`. They show version 1.0.1, before the speeds were added.

## A recorded run without a phone

```bash
git clone https://github.com/Solarity-AI/argus-statusline-android-monitor.git
cd argus-statusline-android-monitor
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

This runs the unit tests and builds the debug app on a computer. It needs Java 17 and the Android SDK with platform 36 and build tools 36.0.0. On 2026-12-22 a fresh clone ended like this:

```text
> Task :app:assembleDebug
> Task :app:compileDebugUnitTestKotlin
> Task :app:compileDebugUnitTestJavaWithJavac NO-SOURCE
> Task :app:processDebugUnitTestJavaRes
> Task :app:testDebugUnitTest

BUILD SUCCESSFUL in 2m 18s
43 actionable tasks: 43 executed
```

100 unit tests in 7 classes ran and 0 failed. The debug app is a file of 3.0 MB.

## Get the app

Download `StatusLine.apk` from the [latest release](https://github.com/Solarity-AI/argus-statusline-android-monitor/releases/latest) and follow the [installation steps](https://github.com/Solarity-AI/argus-statusline-android-monitor#install). It needs Android 12 or newer.

[What is proven, and what is not](what-is-proven.md) · [Source](https://github.com/Solarity-AI/argus-statusline-android-monitor)

© 2026 Solarity AI LLC. All rights reserved.
