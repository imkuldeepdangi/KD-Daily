# KD Daily

15 everyday tools in one Android app. Offline-first, no login, no ads.
Your data stays on your phone (the internet is used only to check GitHub for updates).

## Features

1. **Notes** — write, edit and delete notes, stored locally
2. **To-do + Reminder** — tasks with date/time reminder notifications
3. **Expense Tracker** — income and expenses by category, monthly summary
4. **EMI / GST / Discount / Percentage Calculator**
5. **Timer / Stopwatch**
6. **Password Wallet** — Android Autofill service with auto-save and auto-fill,
   AES-256-GCM encrypted (Android KeyStore), unlocked with fingerprint/PIN
7. **Habit Tracker** — daily tick, streaks, optional daily reminder
8. **Bill / Birthday Reminder** — monthly/yearly recurring notifications
9. **Voice Notes** — speak and it becomes a note (speech-to-text)
10. **Level** — sensor bubble level
11. **Ruler** — on-screen cm/inch scale
12. **Speedometer** — GPS speed, max speed, distance
13. **Secure Notes** — encrypted notes behind fingerprint/PIN
14. **Voice Recording** — record, play back, delete
15. **Screen Recording** — MediaProjection based, with playback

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
