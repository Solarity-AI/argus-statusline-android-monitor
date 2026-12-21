# Agent guide

StatusLine is an Android app (Kotlin, Android Views, no Compose, Android 12 or newer) that shows CPU, GPU, RAM and network use in the status bar and keeps 30 days of local history. [README.md](README.md) explains what it does for users; [DESIGN.md](DESIGN.md) holds the screen layout, type sizes and colors.

## Check a change

[CONTRIBUTING.md § Checks](CONTRIBUTING.md#checks) lists the tools and every check CI runs (`.github/workflows/check.yml`). Run the smallest one that covers your change:

| Change | Command |
| --- | --- |
| 1 Kotlin unit test class | `./gradlew :app:testDebugUnitTest --tests 'ai.solarity.statusline.CounterTest'` |
| Kotlin code | `./gradlew :app:testDebugUnitTest :app:lintDebug` |
| `scripts/nightly-release.mjs` | `node --test scripts/nightly-release.test.mjs` |
| `scripts/*.sh` | `shellcheck --severity=warning scripts/*.sh` |

- The Gradle checks need Java 17 and the Android SDK (platform 36, build tools 36.0.0). Without them, say so in the pull request and let CI's `verify` job run them.
- Unit tests live in `app/src/test` and run on the JVM. Keep logic that needs tests free of Android types, as `CounterMath.kt`, `HistoryMath.kt` and `StripLayout.kt` are.
- `app/src/androidTest` runs only on a disposable emulator through `scripts/test-emulator.sh`.
- CI runs only for pull requests that touch `app/`, `gradle/`, `scripts/`, the Gradle files or `check.yml` (the `paths` list in `check.yml`); a docs-only pull request gets no checks.

## Where things live

All app code is in `app/src/main/java/ai/solarity/statusline/`:

| Area | Files |
| --- | --- |
| Sampling loop and service | `Monitor.kt`, `Counters.kt`, `Recorder.kt` |
| Counter sources | `CpuSysfs.kt` (no shell access), `Helper.kt` and `HelperLink.kt` (shell helper started over adb), `Bridge.kt`, `CounterAccess.kt` and `CounterService.kt` (Shizuku) |
| Pure logic, unit-tested | `CounterMath.kt`, `HistoryMath.kt`, `StripLayout.kt`, `Alerts.kt` |
| Status bar overlay | `Strip.kt`, `StripLayout.kt` |
| Screens | `MainActivity.kt` (settings), `HistoryActivity.kt` and `HistoryChart.kt` (alerts and charts), `Trials.kt` (diagnostics) |
| Storage | `Store.kt` (local SQLite and export), `Preferences.kt` |
| Optional heartbeat | `Olympus.kt` |
| Wireless debugging restore | `WirelessDebugging.kt` |

- `app/src/main/aidl/` holds the helper's read-only interface; `app/src/debug/` holds the debug-only test pattern, never shipped in a release.
- `scripts/` holds the adb helper scripts (each explains itself in its top comment) and the nightly release rule.
- `.github/workflows/`: `check.yml` (pull request checks), `release.yml` (signed APK on a `v*` tag), `nightly-release.yml` (00:00 Dallas release when `main` changed).

## Rules no tool enforces

- An unreadable value shows `--` and is stored as `null`, never 0.
- The app works offline. Its only network use is the optional Olympus heartbeat, off by default. Never log its token; log an error's type only.
- No pink or magenta in any screen (DESIGN.md lists the palette).
- `LICENSE`, `TRADEMARKS.md` and the README logo and footer are copied verbatim from the Solarity brand kit; change them only from there.
- Don't edit `gradle/wrapper/gradle-wrapper.jar` by hand or `app/src/main/assets/shizuku-LICENSE.txt` (Shizuku's own license).
- Scripts that reboot, install on or change a device (`test-emulator.sh`, `test-wireless-restart.sh`) run only on a disposable emulator, never on a real phone.
- Signing keys (`*.jks`, `*.keystore`, `*.p12`, `*.pem`) and `local.properties` stay out of git (`.gitignore`) and out of agent reads (`.claude/settings.json` denies them).

## Ship a change

1. Open or reuse an issue with a template from `.github/ISSUE_TEMPLATE/`.
2. Branch `<type>/<issue>-<slug>` (for example `fix/36-quick-wins`); commit messages follow [CONTRIBUTING.md § Commit messages](CONTRIBUTING.md#commit-messages).
3. Open the pull request against `main` with `.github/PULL_REQUEST_TEMPLATE.md`; start it with `Fixes #<n>`.
4. Releases follow [CONTRIBUTING.md § Releases](CONTRIBUTING.md#releases-maintainers) and `nightly-release.yml`; don't change `versionCode` or `versionName` in `app/build.gradle.kts` unless the task is a release.
