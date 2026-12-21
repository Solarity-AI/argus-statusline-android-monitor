# Contributing

Thank you for your interest in StatusLine! Bug reports, feature requests and pull requests are all welcome.

## Code of Conduct

Please be respectful to others in all interactions related to this project. We expect contributors to follow the [code of conduct](./CODE_OF_CONDUCT.md).

## Creating issues

If you find a bug, have an idea or see unexpected behavior, please open an issue with the matching template. Opening an issue before a pull request lets us discuss the problem or feature first.

Issues are public. Leave out device serial numbers, IP addresses, account names and screenshots that show personal information.

## Submitting pull requests

1. Fork this repository and clone your fork.
2. Create a branch.
3. Make your change and keep it to 1 logical change.
4. Test it as described below.
5. Push the branch to your fork and open a pull request against `main`. Fill in the pull request template.

### Checks

You need Java 17 and the Android SDK with platform 36 and build tools 36.0.0, plus Node.js and [ShellCheck](https://www.shellcheck.net/) for the script checks. These are the checks CI runs:

```bash
shellcheck --severity=warning scripts/*.sh
node --test scripts/nightly-release.test.mjs
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
```

Add or update unit tests under `app/src/test` for any change in behavior.

### Emulator tests

The device tests run on a disposable emulator only. Start an emulator, then:

```bash
ANDROID_SERIAL=<emulator> scripts/test-emulator.sh
```

`<emulator>` is the emulator's name in `adb devices`. The script installs the debug app and its tests, grants them overlay and notification access on that emulator and runs the instrumentation.

`scripts/verify-device.sh` prints read-only display and counter details from a device that adb can reach (`ANDROID_SERIAL=<device> scripts/verify-device.sh`). Keep its output local.

The debug app has a test pattern under Calibration that cycles the readings through 100, 0, 9, 10, 99 and 100%. It is absent from release builds.

For visible changes, attach before and after screenshots from an emulator to the pull request.

### Commit messages

We follow [Conventional Commits](https://www.conventionalcommits.org/):

- `feat`: new features (e.g. `feat: add a network speed reading`).
- `fix`: bug fixes (e.g. `fix: keep readings clear of the camera hole`).
- `docs`: documentation changes.
- `chore`: tooling, tests or configuration (e.g. `chore: update CI`).

### Before you open a pull request

- The checks above pass. CI runs them on pull requests that change app, build or script files; a maintainer may need to approve the 1st run of a new contributor.
- You ran the change on an emulator or device and described how you verified it.
- Tests are added or updated where behavior changed.

## Releases (maintainers)

Pushing a tag such as `v1.2.3` on `main` runs [release.yml](.github/workflows/release.yml). It builds the release APK, signs it with the key stored in the repository secrets and attaches `StatusLine.apk` and `StatusLine.apk.sha256` to the GitHub Release for that tag. The tag must match `versionName` in `app/build.gradle.kts`. To rebuild an existing tag, run the workflow by hand with that tag.

## License

StatusLine is published under the [Solarity AI Use License](LICENSE). By contributing, you agree that Solarity AI LLC may use, modify and distribute your contribution as part of StatusLine under that license or any other terms. You also confirm that you have the right to submit the contribution and that it does not include code or content you are not permitted to share this way.
