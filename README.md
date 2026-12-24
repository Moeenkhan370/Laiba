# Laiba Assistant

Laiba is a native Android voice-assistant project written in Java. The repository contains the Android application source, resources, and GitHub Actions build workflow.

- **Repository:** https://github.com/Moeenkhan370/Laiba
- **Development branch:** `Laiba-Assistant`
- **Default branch:** `main`
- **Android application ID:** `com.laiba.assistant`
- **Current app version in source:** `1.0.2` (version code `3`)

## License and reuse

The original project code is released under the **0BSD License**. You may use, copy, modify, rename, publish, and redistribute it for any purpose, including commercial use, without asking the author for permission, paying a fee, or providing attribution.

You may create your own modified version and give it a different project name and identity. The 0BSD license does not grant rights to third-party services, models, libraries, or assets; those remain subject to their own terms and licenses. See [LICENSE](LICENSE).

## Implemented application areas

The following areas are represented by source files in this repository. Actual feature availability depends on configuration, Android permissions, device support, and network/API access.

### Live voice conversation and call UI

- **Gemini Live session:** `GeminiLiveSession.java` manages the live assistant session and its conversation/tool integration.
- **Audio input and output:** `AudioInputManager.java` captures microphone audio; `AudioOutputManager.java` handles assistant audio playback.
- **Main app and call experience:** `MainActivity.java` coordinates the existing Android UI and application features.
- **Laiba Orb:** `LaibaOrbTextureView.java` renders the animated OpenGL ES orb.
- The app also includes the Laiba welcome audio resource.

### Local memory

- **Daily conversation memory:** `ConversationMemoryStore.java` writes conversation records and prunes older daily files according to its retention logic.
- **Call memory:** `CallMemoryStore.java` stores call records and transcript/topic information.
- **Favorites:** `FavoritesMemoryStore.java` stores user-selected persistent favorites.
- **Personal memory:** `PersonalMemoryStore.java` stores personal context, including location context.
- **Memory record and reading:** `MemoryRecord.java` represents retrieved records; `JsonlMemoryReader.java` reads JSONL memory data.
- **Memory discovery and analysis:** `MemoryScanner.java`, `MemoryAnalyzer.java`, and `MemoryContextBuilder.java` scan, analyze, and prepare selected memory context.
- **Memory retrieval and search:** `MemoryRetriever.java` and `MemorySearchEngine.java` retrieve and rank relevant local memory results.
- **Pagination:** `MemoryPaginationCache.java` supports continuation through paginated memory search results.

Memory is stored locally by the app. The memory classes are the source of truth for data format, retention, and retrieval behaviour.

### Assistant modes and language

- `ModeManager.java` manages the available conversation modes.
- Mode implementations are in `modes/`: Akaddu, Comedy, Friends, GenZ Girlfriend, Nostalgia, and Serious.
- `LanguageManager.java` handles language-related app settings.

### Reminders and awareness

- `ReminderNotificationSystem.java` handles reminder notifications.
- `ScheduleStore.java` stores scheduled items.
- `UserReminderScheduler.java` manages reminder scheduling.
- `LiveAwarenessEngine.java`, `LiveAwarenessScheduler.java`, and `LiveAwarenessSettings.java` implement awareness processing, scheduling, and user settings.

### Network and location support

- `WebSearchManager.java` provides web-search integration.
- `InternetConnectionManager.java` checks network connectivity.
- Location permissions and location-related context are part of the Android application; access depends on the user granting the relevant Android permission.

## Android configuration

- **Language:** Java
- **Android Gradle Plugin:** 8.7.3
- **Gradle used by CI:** 8.9
- **Compile SDK / Target SDK:** 35
- **Minimum SDK:** 24
- **Version name / code:** 1.0.2 / 3
- **Declared dependencies:** OkHttp 4.12.0 and jsoup 1.18.3

The project uses the Android Gradle Plugin and Android SDK. The repository currently does not include a Gradle Wrapper, so a local build requires a compatible Gradle 8.9 installation, JDK 17, Android SDK Platform 35, and Build Tools 35.0.0.

Example local release build command:

```bash
gradle assembleRelease
```

Expected release APK path:

```
app/build/outputs/apk/release/app-release.apk
```

## GitHub Actions build

The workflow is defined in `.github/workflows/android.yml`.

- Pushes to `Laiba-Assistant`, `main`, and the legacy `laiba-self-development` branch trigger the workflow.
- A manual run is also available through GitHub Actions (`workflow_dispatch`).
- The build job checks selected Android source/manifest conditions, builds a signed release APK, and uploads it as the `Laiba-signed-release-apk` artifact.
- Signing uses the repository Actions secrets `LAIBA_KEYSTORE_BASE64`, `LAIBA_STORE_PASSWORD`, and `LAIBA_KEY_PASSWORD`. The keystore is decoded into the runner's temporary directory; credentials and keystore files must not be committed.
- The legacy `laiba-self-development` path also contains automated PR creation and an auto-merge job. Its current script checks for **2** successful build artifacts, although some log/comment text still says **15**. This is a workflow inconsistency, not a guarantee of 15 builds.

The workflow does not run a full device/emulator test suite in the build job shown here. A successful APK build should not be described as proof that every runtime feature has been tested on every device.

## Android permissions

The manifest declares permissions for internet and network state, microphone/audio settings, notifications, exact alarms, boot completion, foreground media playback, coarse/fine location, vibration, and wake lock. Android may require runtime permission grants or additional user settings for particular features. Grant only the permissions needed and review API/service terms before use.

## Development notes

- Make normal application changes on `Laiba-Assistant`.
- `main` is the default branch and receives deliberate merges.
- Preserve the existing UI, Gemini Live session, audio flow, and local memory behaviour when extending the app.
- Review third-party dependency, model, voice, and asset terms separately before redistributing a build.
- Do not commit API keys, passwords, signing keys, or other private credentials.
