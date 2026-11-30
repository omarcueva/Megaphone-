# Megaphone

Real-time, low-latency Android megaphone app that streams your phone's built-in microphone to a Bluetooth speaker with a connection toggle, speaker volume slider, mute button, input gain setting (`0 dB` to `+18 dB`), dark mode studio UI, and background foreground-service support.

## Download APK from GitHub

Every push to `main`/`master` (or manual run) automatically builds `Megaphone-debug.apk` via GitHub Actions:

1. Push this project to GitHub using the **GitHub** option in AI Studio's Settings/Export menu.
2. Open your repository on GitHub and go to the **Actions** tab.
3. Click the latest **Build Megaphone APK** workflow run.
4. Under **Artifacts**, click **Megaphone-APK** to download `Megaphone-debug.apk` for side-loading onto your Android phone.

### Publish to GitHub Releases (Direct APK Download Link)
- Push a version tag (for example `git tag v1.0.0 && git push origin v1.0.0`) or run **Build Megaphone APK** manually in the **Actions** tab with **Also publish a GitHub Release** checked.
- Download `Megaphone-debug.apk` directly from your repository's **Releases** page.

## Local Build Instructions

If you have Android Studio or Gradle 9.3.1+ installed locally:

```bash
base64 -d debug.keystore.base64 > debug.keystore
gradle assembleDebug
```

The generated APK will be located at `app/build/outputs/apk/debug/app-debug.apk`.
