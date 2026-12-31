<p align="center"><a href="https://solarityai.com"><img src="docs/assets/solarity-ai-logo.png" alt="Solarity AI" height="44"></a></p>

# StatusLine

**Live demo:** https://solarity-ai.github.io/argus-statusline-android-monitor/ (pictures from an emulator and a recorded run)

StatusLine shows how busy your Android phone is, right in the status bar. It works offline: its only network use is an optional heartbeat to a machines dashboard, off until you set it up. Each claim and its proof: [What is proven](docs/what-is-proven.md).

## Start with 1 command

```bash
git clone https://github.com/Solarity-AI/argus-statusline-android-monitor.git
cd argus-statusline-android-monitor
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The last command runs the unit tests and builds the debug app, without a phone. It needs Java 17 and the Android SDK with platform 36 and build tools 36.0.0 (set `ANDROID_HOME` to its folder). A good run ends with `BUILD SUCCESSFUL`, and the app is `app/build/outputs/apk/debug/app-debug.apk`; it installs next to the release app as `ai.solarity.statusline.debug`. To use StatusLine, install the [release](#install).

## What it shows

5 short readings sit right of the camera hole in the status bar, in 2 small lines when they fit (C, G and R on top, ↓ and ↑ below). When the 2-line block does not fit, ↓ and ↑ leave the bar and C, G and R stay, in 1 line or stacked:

| Reading | Meaning |
| --- | --- |
| C | Whole-device CPU in use, in % |
| G | GPU busy time, in % |
| R | RAM in use, in % |
| ↓ | Download speed of all apps together, per second (K = 1000 bytes, M = 1000 K) |
| ↑ | Upload speed of all apps together, per second |

![C, G and R right of the camera hole in a portrait status bar](docs/assets/statusbar-app.png)

![The same readings on 1 line in landscape](docs/assets/statusbar-landscape.png)

These shots come from an Android emulator, which has no GPU counter, so G shows `--`. They show version 1.0.1, before the speeds were added.

A value StatusLine cannot read shows `--`, never 0. Any Android app may read RAM, so R needs no extra access. Where the phone allows it, StatusLine also reads the GPU counter itself. Android blocks ordinary apps from the whole-device CPU counter (`/proc/stat`). With shell-level access, described below, C reads it exactly. Without it, C is estimated from each core's idle time (cpuidle), within about 1 to 3.5 percentage points of `/proc/stat` on the 2 phones tested (Galaxy A15 and Pixel 10); if that is unreadable too, from the core clock speeds, a rough figure. Counter diagnostics names the source in use. G on phones that hide the GPU counter still needs shell-level access.

The readings refresh every second by default (2, 3 or 5 seconds are options). Android and full-screen apps can hide them. If there is not enough room next to the camera hole, StatusLine hides the row instead of covering system icons.

StatusLine needs Android 12 or newer.

## Alerts and History

While monitoring is on, StatusLine stores 1 sample every 30 seconds on the phone and keeps 30 days. It never wakes a sleeping phone to take one.

- **Alerts.** CPU, GPU or RAM at 90% or more for 2 minutes raises 1 warning; 95% or more for 2 minutes makes it critical. Each episode alerts once and ends when the value falls below 90%. Short spikes never alert.
- **Low-memory kills.** With the shell-level helper running, StatusLine also notes each app Android closed for low memory. Cached apps in the background are closed often, so they are only listed in History; a process in use gets a notification, at most 1 every 15 minutes.
- **History.** Open StatusLine, then History: every alert with search, filters, sorting and pages, plus charts of the last 24 hours and 7 days with the 90% and 95% lines.
- **Export.** From a computer with adb, run `scripts/fetch-export.sh`. It saves `statusline-export.json`, `samples.csv` and `alerts.csv`; an unknown value is empty (CSV) or `null` (JSON), never 0.

Each sample can also store the package name of the app in front, so an alert shows what was running. It needs usage access, which you grant in Settings (Usage access, StatusLine) or with `adb shell appops set ai.solarity.statusline GET_USAGE_STATS allow`, and you can switch it off under Monitor behavior, "Record the app in front".

## Install

1. Open the latest [release](https://github.com/Solarity-AI/argus-statusline-android-monitor/releases/latest) and download `StatusLine.apk` and `StatusLine.apk.sha256`.
2. Check the download. In the folder with both files, run:

   ```bash
   shasum -a 256 -c StatusLine.apk.sha256
   ```

   It must print `StatusLine.apk: OK`. On Windows, run `certutil -hashfile StatusLine.apk SHA256` and compare the result with the checksum in `StatusLine.apk.sha256`.
3. Open `StatusLine.apk` on the phone and allow the install, or run `adb install -r StatusLine.apk` from a computer.
4. Open StatusLine and turn monitoring on.

To update, install the newer `StatusLine.apk` over the old one. Your settings are kept.

## Permissions

| Permission | Why |
| --- | --- |
| Display over other apps | Draws the readings in the status bar. |
| Notifications | Shows a quiet ongoing notification with a Stop button. |
| Foreground service | Keeps monitoring running while you have it switched on. |
| Run at startup | Restores the monitor and Wireless debugging independently, only when each option is on. |
| Network state | Checks for connected Wi-Fi during optional Wireless debugging recovery. |
| Write secure settings | Optional, powerful permission granted through adb. StatusLine uses it only to request Wireless debugging. |
| Internet | Only for the optional Olympus heartbeat; unused until you set it up. |
| Usage access | Optional: stores the package name of the app in front with each sample. Off until you grant it. |

## Keep Wireless debugging on

This option is off by default. If you rely on a paired computer, turn it on under **Monitor behavior**. Grant secure settings access from an already authorized computer. The 2nd command below switches the option on without opening the screen.

```bash
adb shell pm grant ai.solarity.statusline android.permission.WRITE_SECURE_SETTINGS
adb shell content call --uri content://ai.solarity.statusline.helper --method wireless_debugging --arg on
```

Use `--arg status` to read the option and grant. Use `--arg off` to stop recovery before switching Wireless debugging off in Android. Disabling recovery leaves the Android setting as it is. To remove the grant, run `adb shell pm revoke ai.solarity.statusline android.permission.WRITE_SECURE_SETTINGS`.

With this permission, StatusLine requests Wireless debugging only while connected to Wi-Fi. It checks at launch, after boot or an app update, when Wi-Fi connects and about every 15 minutes. Android can delay background work or require network approval. A trusted network and a valid pairing are still required for automatic reconnection. See [Android's Wireless debugging guide](https://developer.android.com/tools/adb#connect-to-a-device-over-wi-fi).

## Give StatusLine shell-level access (C)

Without shell-level access, C shows `--` (and G too on phones that hide the GPU counter). Pick 1 option.

### Option A: from a computer with adb

You need [adb](https://developer.android.com/tools/releases/platform-tools) on a computer and either USB debugging or wireless debugging turned on in the phone's Developer options.

With a copy of this repository:

```bash
ANDROID_SERIAL=<device> scripts/start-helper.sh
```

`<device>` is the phone's name in `adb devices`; you can leave out `ANDROID_SERIAL=<device>` when only 1 device is connected. `scripts/start-helper.sh --check` prints whether the helper is running and what it can read.

Without the repository, run this 1 command:

```bash
adb shell 'CLASSPATH=$(pm path ai.solarity.statusline | cut -d: -f2) app_process /system/bin --nice-name=statusline_helper ai.solarity.statusline.Helper </dev/null >/dev/null 2>&1 &'
```

The helper is StatusLine's own code from the installed app, started with the same rights as `adb shell`. It only reads: the CPU and GPU counters and Android's list of apps closed for low memory, which it passes to StatusLine. Nothing else is installed. Android stops the helper when the phone restarts or StatusLine is updated: run the command again after every restart and every update.

To bring the helper back by itself, keep the computer connected and run:

```bash
scripts/keep-helper.sh
```

Every 60 seconds it checks each connected phone and starts the helper again after a restart, an app update or a dropped wireless debugging link. `scripts/keep-helper.sh --once` makes 1 check, for a scheduler that runs it every minute. It never starts an adb server of its own.

When the optional heartbeat below is on, the same script also asks StatusLine for 1 report whenever the last one is older than 5 minutes, for example because Android ended the app. It leaves a phone alone when its heartbeat is off, and it never starts monitoring that you stopped. It writes 1 alarm line to `~/.local/state/statusline/keep-helper.log` when no phone is connected or when a phone has had no accepted report for 30 minutes. Each time it asks, it writes 1 line with the time and the answer to `~/.local/state/statusline/keep-helper.log`.

### Option B: Shizuku

If [Shizuku](https://shizuku.rikka.app/guide/setup/) is installed and running, open StatusLine and request counter access. Shizuku itself must be started again after every restart.

## Privacy

Nothing leaves the phone unless you set up the optional dashboard heartbeat below. It has no analytics, ads, accessibility service, screen capture or root access. Settings, History and diagnostic reports stay on the phone, and nothing is shared unless you copy it yourself. Only the adb shell can read an export.

## Optional: send a heartbeat to an Olympus machines dashboard

StatusLine can appear as 1 more machine on a self-hosted Olympus command center. It is off until you set it up from a computer with adb:

```bash
scripts/olympus-connect.sh https://olympus.example.com <collector-id> "My phone"
```

The script asks for the collector token without showing it and sends it to the phone on a pipe, so it never appears in a command line or a log. StatusLine keeps it encrypted with an Android Keystore key. While monitoring is on, the phone then sends 1 heartbeat every 5 minutes over https: CPU and memory in use, storage, battery, uptime and the Android version, the same fields a computer's machines collector sends. A sleeping phone sends nothing. `scripts/olympus-connect.sh --off` stops it and deletes the token.

## Build from source

The [start command](#start-with-1-command) builds the debug app. See [CONTRIBUTING.md](CONTRIBUTING.md) for the full checks and emulator tests.

StatusLine uses the [Shizuku API](https://github.com/RikkaApps/Shizuku-API) under the [MIT License](app/src/main/assets/shizuku-LICENSE.txt).

## License

Free to download and use, personally or inside your organization, under the [Solarity AI Use License](LICENSE). Selling, redistributing or publishing modified versions needs written permission from Solarity AI LLC.

---
Made by [Solarity AI](https://solarityai.com) · Always Better.
© 2026 Solarity AI LLC. Solarity AI™ and the Solarity AI logo are trademarks of Solarity AI LLC. Free to use under the [Solarity AI Use License](LICENSE); see [TRADEMARKS.md](TRADEMARKS.md).
