# KD Daily

13 everyday tools in one Android app. Offline-first, no login, no ads.
Your data stays on your phone (the internet is used only to check GitHub for updates).

## Features

1. **Notes** — search, pin, archive, colours, labels, checklists, trash,
   templates and voice input (English/Hindi)
2. **Tasks & Habits** — priorities, repeats, subtasks, reminder actions,
   flexible/measurable habits, streak freeze and stats
3. **Expense Tracker** — Cash/Bank/UPI accounts, transfers, budgets,
   recurring entries, reports/charts, custom categories, CSV export/import
4. **EMI / GST / Discount / Percentage Calculator** — amortisation schedule,
   prepayment, GST split, double discount, history, loan compare, solve-for
5. **Timer / Stopwatch** — background alarm, presets, Pomodoro, laps
6. **Password Wallet** — Android Autofill auto-save/auto-fill, AES-256-GCM
   encrypted, auto-lock, screenshot block, generator, TOTP/2FA, vault health
7. **Bill / Birthday Reminder** — amounts, paid history, EMI installments,
   advance reminders, birthday age
8. **Level** — calibrated bubble level, flat/edge modes
9. **Ruler** — credit-card calibrated on-screen scale with caliper markers
10. **Speedometer** — GPS gauge, average/trip, overspeed alert, HUD mode
11. **Secure Notes** — encrypted notes with search, tags, trash, version history
12. **Voice Recording** — pause/resume, waveform, quality presets, bookmarks
13. **Screen Recording** — microphone + internal audio mixed, volume controls,
    quality presets, countdown, pause/resume

Plus: Clean Light design (pale background, white cards, blue Today card,
pastel tool tiles, pill bottom navigation), category colours, Material
You/preset accents, AMOLED theme, Today summary home, quick-add,
settings search and setup checklist, in-app update
check (GitHub releases), encrypted backups, app lock, favourite pinning and
home-screen widgets (Today, Quick Note, Expense, Timer).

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
