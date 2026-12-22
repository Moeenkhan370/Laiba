# Laiba Assistant

Laiba is a native Android voice assistant written in Java. The project is actively developed on the `Laiba-Assistant` branch.

- **Repository:** https://github.com/Moeenkhan370/Laiba
- **Development branch:** `Laiba-Assistant`
- **Default repository branch:** `main`
- **Android application ID:** `com.laiba.assistant`

## Project ownership, license, and brand use

Copyright © 2026 Moeen. All rights reserved for the project's original materials.

This repository is publicly viewable, but its original source code and original project materials are not offered under an open-source license. You may not copy, reuse, modify, create derivative works from, publish, redistribute, sell, sublicense, or commercially exploit those materials without the owner's prior express permission.

**Permission is granted by email only.** The only valid way to grant permission is an explicit email sent by the owner from **moeenking91115432@gmail.com**. The email must be sent before the proposed use begins and must specify the material, purpose, scope, and conditions approved. A request is not approval; silence is not approval. Verbal permission, chat messages, messaging apps, social-media messages, letters, documents, and other communication methods do not grant permission under this project notice.

The Laiba name, Laiba Assistant name, logo, Laiba Orb artwork/design, and distinctive project branding may not be used to name, brand, promote, imitate, or suggest official approval or affiliation for another app, product, service, or business without that same prior email permission. This does not prevent truthful, non-misleading references to the project for identification, commentary, or criticism, or uses otherwise permitted by applicable law. This notice does not claim that a trademark is registered.

These restrictions apply only to original materials owned by Moeen. Third-party libraries, dependencies, tools, fonts, and assets retain their own licenses and terms. Public visibility or GitHub's platform features do not grant a separate reuse license from the owner.

See [LICENSE](LICENSE) for the complete terms. For permission requests: **moeenking91115432@gmail.com**.

## Current implementation

The current codebase is beyond the initial UI prototype. It includes the following implemented application modules:

- **Gemini Live conversation:** real-time assistant session integration with microphone input and audio playback.
- **Call experience:** Laiba Orb visual renderer, live conversation status, mute controls, and in-call chat/transcript UI.
- **Memory:** daily conversation memory, call recovery memory, persistent Favorites, Personal Memory, JSONL reading, memory scanning/retrieval, analysis, and context building.
- **Assistant modes:** mode management with separate mode definitions for comedy, friends, girlfriend-style conversation, nostalgia, serious, and Akaddu modes.
- **Reminders and schedules:** reminder notifications, alarm handling, schedule storage, voice service, and restoration after device restart or relevant system changes.
- **Live awareness:** awareness engine, scheduler, and user settings.
- **Web search:** web search integration and internet connectivity checks.
- **Location context:** device location acquisition and saved personal location context.
- **Welcome experience and branding:** animated Laiba Orb shader, application icon, and welcome audio.

Feature availability can depend on device permissions, network access, and the required API configuration. The source code is the authoritative reference for current behaviour.

## Project structure

| Path | Responsibility |
| --- | --- |
| `MainActivity.java` | Main Android UI, app lifecycle, and feature coordination |
| `GeminiLiveSession.java` | Gemini Live session and conversation integration |
| `AudioInputManager.java` / `AudioOutputManager.java` | Microphone capture and audio playback |
| `ConversationMemoryStore.java`, `CallMemoryStore.java` | Daily conversation and call memory persistence |
| `FavoritesMemoryStore.java`, `PersonalMemoryStore.java` | Favorites and personal memory |
| `MemoryScanner.java`, `MemoryRetriever.java`, `MemoryAnalyzer.java` | Memory discovery, retrieval, and analysis |
| `MemoryContextBuilder.java`, `JsonlMemoryReader.java` | Memory context preparation and JSONL reading |
| `ReminderNotificationSystem.java`, `ScheduleStore.java`, `UserReminderScheduler.java` | Reminder notifications and scheduling |
| `LiveAwarenessEngine.java`, `LiveAwarenessScheduler.java` | Live awareness processing and scheduling |
| `WebSearchManager.java`, `InternetConnectionManager.java` | Web search and connectivity |
| `ModeManager.java`, `modes/` | Assistant conversation modes |
| `LaibaOrbTextureView.java` | OpenGL ES Laiba Orb rendering |

## Android configuration

- Language: Java
- Android Gradle Plugin: 8.7.3
- Gradle used by CI: 8.9
- Compile SDK: 35
- Target SDK: 35
- Minimum SDK: 24
- Version name: 1.0.2
- Version code: 3
- Dependencies: OkHttp 4.12.0 and jsoup 1.18.3

## Build

The GitHub Actions workflow builds a signed release APK when code is pushed to `Laiba-Assistant` or `main`, and can also be started manually from the Actions tab.

The release workflow requires these repository Actions secrets:

- `LAIBA_KEYSTORE_BASE64`
- `LAIBA_STORE_PASSWORD`
- `LAIBA_KEY_PASSWORD`

The signing key is prepared in the runner's temporary directory. Do not commit keystores, passwords, API keys, or other credentials.

For a local build, use JDK 17, Android SDK Platform 35, Build Tools 35.0.0, and Gradle 8.9:

```bash
gradle assembleRelease
```

The release APK is generated at:

```
app/build/outputs/apk/release/app-release.apk
```

## Permissions and privacy

Depending on the features used, Android permissions include microphone, internet/network state, notifications, exact alarms, boot completed, foreground media playback, location, vibration, and wake lock. Grant only the permissions needed for the features you use. Review permission prompts and API data handling before distributing the app.

Daily, Favorites, Personal, and call memory are stored by the application. Review the relevant storage classes before changing memory formats or retention behaviour.

## Development workflow

- Make application changes on **`Laiba-Assistant`**.
- Keep **`main`** as the repository's default branch.
- GitHub Actions builds the APK for pushes to either branch.
- The workflow does not create development PRs or automatically merge branches. Merges are deliberate repository changes.
- Preserve working Gemini Live, audio, memory, reminder, and UI behaviour when making changes. Prefer small, reviewable patches and verify regressions before merging.
