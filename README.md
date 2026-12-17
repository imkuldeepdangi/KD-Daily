# KD Daily

13 everyday tools in one Android app. Offline-first, no login, no ads.
Your data stays on your phone (the internet is used only to check GitHub for updates).

## Features

1. **Notes** — write or speak a note (voice input built in), stored locally
2. **Tasks & Habits** — to-dos with reminders, plus habit streaks, in one screen
3. **Expense Tracker** — income and expenses by category, monthly summary
4. **EMI / GST / Discount / Percentage Calculator**
5. **Timer / Stopwatch**
6. **Password Wallet** — Android Autofill service with auto-save and auto-fill,
   AES-256-GCM encrypted (Android KeyStore), unlocked with fingerprint/PIN
7. **Bill / Birthday Reminder** — monthly/yearly recurring notifications
8. **Level** — sensor bubble level
9. **Ruler** — on-screen cm/inch scale
10. **Speedometer** — GPS speed, max speed, distance
11. **Secure Notes** — encrypted notes behind fingerprint/PIN
12. **Voice Recording** — record, play back, delete
13. **Screen Recording** — MediaProjection based, with playback

Plus: Settings with in-app update check (GitHub releases), light/dark/system
theme, backup export/import (vault and secure notes stay encrypted in backups),
permissions guide, app lock, favourite-tool pinning and home-screen shortcuts.

## Build

With Gradle (Android Studio or CI):

```bash
./gradlew assembleDebug
```

Without Gradle (the app has zero external dependencies) — needs JDK 17,
Android SDK 34 and the Kotlin compiler:

```bash
./build-apk.sh
```

## CI note

The GitHub Actions workflow (`.github/workflows/android-build.yml`) and the
binary `gradle/wrapper/gradle-wrapper.jar` are not in this repository yet —
they could not be pushed through the connector used for the first upload.
The workflow file will be added later through the GitHub website, and the
wrapper jar can be regenerated with `gradle wrapper`. Until then, build with
`./build-apk.sh` or a local Gradle install.

## Signing

Test builds are debug-signed. A permanent signing key will be added before
public releases so updates install in place. No keystore or secret is kept
in this repository.
