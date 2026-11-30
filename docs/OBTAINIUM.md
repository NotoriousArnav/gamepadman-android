# Install and update with Obtainium

[Obtainium](https://github.com/ImranR98/Obtainium) installs APKs from a project's releases and checks for new versions in the background. GamepadMan publishes a universal release APK on its [GitHub Releases page](https://github.com/NotoriousArnav/gamepadman-android/releases), so Obtainium can track it without a store.

## Add GamepadMan

1. Install Obtainium from its [official releases](https://github.com/ImranR98/Obtainium/releases), [IzzyOnDroid](https://apt.izzysoft.de/fdroid/index/apk/dev.imranr.obtainium), or [F-Droid](https://f-droid.org/packages/dev.imranr.obtainium.fdroid/). Check the package ID and signing fingerprint listed in the [Obtainium wiki](https://wiki.obtainium.imranr.dev/) before you install it.
2. Open Obtainium and tap **Add app** (`+`).
3. Paste `https://github.com/NotoriousArnav/gamepadman-android` as the source URL. Obtainium detects the GitHub source.
4. Under the additional options, set **Filter APKs by Regular Expression** to:

   ```regex
   ^GamepadMan-.*-universal\.apk$
   ```

   Leave pre-releases and drafts disabled. The filter leaves one APK per release, which also allows silent background updates on Android 12+.
5. Tap **Add**, then install the APK. Android asks you to allow Obtainium to install unknown apps; allow it for Obtainium only.
6. Open GamepadMan and follow [First run](https://github.com/NotoriousArnav/gamepadman-android#first-run-one-time) to activate the controller helper.

You can also open [this link](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2FNotoriousArnav%2Fgamepadman-android) on the phone to pre-fill the source URL, then set the APK filter before adding.

## How updates appear

The build workflow publishes a release only when a `v*` tag is pushed. Pushes to `main`, pull requests, and manual runs upload a build artifact but do not change the Releases page, so Obtainium ignores them.

Use tags that match the app version, such as `v1.2.0` for `versionName = "1.2.0"`. Obtainium ignores the leading `v` when it compares the tag with the version Android reports. A suffix such as `v1.2.0-beta` stays in the version string and can prevent version detection, so reserve it for test builds.

Each release carries one `GamepadMan-<tag>-universal.apk` with native libraries for `arm64-v8a` and `armeabi-v7a`. It installs on Android 9 and newer.

To enable automatic updates, open **Settings → Updates** in Obtainium and enable background checks. Silent installs require Android 12+, an app originally installed by Obtainium, and the APK filter above. Disabling battery optimisation for Obtainium makes checks more reliable on some phones.

## Troubleshooting

- **No update found:** check the [Releases page](https://github.com/NotoriousArnav/gamepadman-android/releases). If there is no release for a newer `v*` tag, nothing was published for Obtainium to find.
- **Obtainium asks which APK to install:** set the regex filter above. Every release should contain exactly one matching APK.
- **Install fails with a signature conflict:** the previous APK was signed with a different key. Releases currently use Android's standard debug key so they can be sideloaded. If the project switches to a release keystore, uninstall the old build before installing the new one, or record the new signing certificate hash in Obtainium's app options.
- **Play Protect warns about the app:** the APK is sideloaded and debug-signed, not distributed through Play. Confirm that the source URL and asset name match this repository before installing.
