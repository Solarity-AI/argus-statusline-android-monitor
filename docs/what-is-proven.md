# What is proven

Each claim of the [README](https://github.com/Solarity-AI/argus-statusline-android-monitor#readme), the repository description and the [demo page](https://solarity-ai.github.io/argus-statusline-android-monitor/), with its proof. The tests named here are in `app/src/test` and run with the start command of the README. [GitHub Actions](https://github.com/Solarity-AI/argus-statusline-android-monitor/actions/workflows/check.yml) runs them for each pull request that changes the app.

| Claim | Proof | State |
| --- | --- | --- |
| 1 command tests and builds the app on a fresh clone, without a phone | `./gradlew :app:testDebugUnitTest :app:assembleDebug`: exit code 0, "BUILD SUCCESSFUL", 100 tests, 0 failed (2026-12-22) | proven |
| C, G and R stand right of the camera hole, with ↓ and ↑ below when they fit | `StripLayoutTest`: `allReadingsSitTogetherRightOfACenteredCamera`, `the2LineBlockIsOneSlotRightOfTheCamera`; the 2 emulator pictures show C, G and R | proven |
| Without enough room the row hides and never covers the camera hole | `StripLayoutTest`: `noPlanCanOverlapTheCutoutSplitTheGroupOrLeaveTheRightHalf`, `rejectsInvisibleBarClippedInkAndShiftedWindows` | proven |
| A value that cannot be read shows `--`, never 0 | `CounterTest`: `gpuLoadIsUnavailableNeverZeroWhenTheReadFails`; `CpuSourceTest`: `everySourceBlockedShowsDashesWithTheReason` | proven |
| C uses `/proc/stat` when it can, then the idle time, then the clock speeds | `CpuSourceTest`: `procStatWinsWhenReadable`, `blockedProcStatFallsToIdleTime`, `unreadableIdleTimeFallsToClockEstimate` | proven |
| The estimate from idle time is within about 1 to 3.5 points on the 2 phones tested | Measured on a Galaxy A15 and a Pixel 10, idle and busy, 55 to 60 windows of 1 second each: 0.6 to 3.4 points ([pull request 6](https://github.com/Solarity-AI/argus-statusline-android-monitor/pull/6)) | proven |
| The readings refresh every 1, 2, 3 or 5 seconds | `CounterTest`: `normalizesEverySupportedRefreshInterval` | proven |
| 1 sample every 30 seconds, kept for 30 days | `PERIOD_MS = 30_000L` in `Recorder.kt`, `KEEP_MS` in `Store.kt` | proven |
| It never wakes a sleeping phone to take a sample | The app has no wake lock, no wake-up alarm and no permission for them (`app/src/main/AndroidManifest.xml`) | proven |
| 90% or more for 2 minutes raises 1 warning, 95% makes it critical, and a short spike raises nothing | `HistoryTest`: `aHeldValueOpensOneEpisodeThatTurnsCriticalAndCloses`, `aValueHeldAboveCriticalOpensCritical`, `aShortSpikeRaisesNoAlert` | proven |
| Low-memory kills are listed, and only a process in use is announced | `HistoryTest`: `killsAreNamedAndCountedOncePerProcess`, `onlyAKillOfAProcessInUseIsAnnounced` | proven |
| History has search, filters, pages and charts without invented zeros | `HistoryTest`: `historySearchFindsWildcardCharactersAsTyped`; `HistoryMathTest`: `countLineNamesFilteredMatches`, `pagingAlwaysHasAtLeast1Page`, `nullsAndLongGapsBreakTheLineAndNeverBecomeZero` | proven |
| An unknown value is empty in an export, never 0 | `HistoryTest`: `exportsKeepUnknownValuesEmptyNotZero` | proven |
| Its only network use is the optional heartbeat, off until you set it up | `Olympus.kt` is the only file that opens a connection; `OlympusTest`: `thePushHasOnlyFieldsTheMachinesCollectorSends`, `theTokenOnlyGoesOverHttpsOrToThisDevice` | proven |
| No analytics, ads, accessibility service, screen capture or root access | The app has 2 libraries, both for Shizuku (`app/build.gradle.kts`), and the manifest names every permission of the README's table | proven |
| Wireless debugging is only touched when you switched it on and granted it | `WirelessDebuggingTest`: `disabledNeverTouchesPermissionNetworkOrSetting`, `missingGrantDoesNotTouchNetworkOrSetting`, `offlineNeverReadsOrWritesTheSetting` | proven |
| The helper only reads | `app/src/main/aidl/ai/solarity/statusline/ICounterRead.aidl` has no call that writes | proven |
| Free to download and use | [LICENSE](../LICENSE) | proven |

## Not proven yet

| Claim | What is missing | State |
| --- | --- | --- |
| It works on every phone with Android 12 or newer | The app asks for Android 12 (`minSdk = 31`); no list of tested phones is published | not proven |
| The readings look the same in version 1.2.2 as in the pictures | The pictures show version 1.0.1, before the speeds were added | not proven |
| The tests on a device pass | `app/src/androidTest` runs on an emulator with `scripts/test-emulator.sh`; no run is published | not proven |
| An update keeps your settings | A recorded update from one release to the next | not proven |
| How much battery it uses | Not measured | not proven |
