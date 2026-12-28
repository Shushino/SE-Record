# SE Record for Android

Open this directory as its own Gradle project. The Windows recorder builds separately.

## Android 1.1.0

The application ID is `com.shushino.serecord`, version code 10100. The standalone build currently requires Android 12 or later. Keep the existing installation and its data when upgrading.

* **Recorder** offers device playback, mono microphone or a stereo mix. Choose gain before starting. Pause, resume and stop from the app or notification. Pause discards input while the capture resources remain open. When Android ends playback sharing, both inputs stop. Reconnect asks for fresh consent. Only Mix offers an explicit microphone-only continuation.
* **Saving** defaults to WAV. MP3 and AAC in M4A default to WAV first. Direct encoding trades recoverability for storage. Direct M4A defaults to a provisional 15-minute split. Disabling timed rotation still leaves the one-hour part limit. Interrupted direct M4A files may be unreadable.
* **Recovery** uses private per-part files and a queued worker. Reopen the app after an interruption. Check Library for failed saves and retry after freeing space. Publication requires working room for a second copy. The worker checks the published size and WAV header or decoded frame count before removing private files.
* **Meetings** keeps its original capture format and existing remote-only and both-sides options. An optional extra copy after calls uses the original channel layout. General recordings and converted copies go to `Music/Recordings/SE Record/`. Meet channel exports remain under `Music/SE Record/Meet/`.
* **Library** groups parts, searches, plays, seeks, shares and exports. Rename changes a session's display title. Delete permanently removes the selected file after confirmation. Only files attributed to SE Record in its recording folders are listed.
* **Floating controls** require overlay access. The default shows a control during recording. Tap the bubble to show or collapse controls. Drag it to move. During recording, the three buttons are Pause/Resume, Stop and save, and Minimize. Pausing discards audio while inputs remain active. Minimize returns to the bubble. The optional idle shortcut may disappear under memory pressure.

### Verification

The Windows host passed 21 unit tests and both simulation scripts. Decoded mono and stereo MP3 fixtures preserved their expected frequencies. The debug APK signature matches Alpha 2. These checks do not establish on-device recording performance.

Use one integrated prototype session on the ZTE. Compare the recording inventory across the upgrade. Choose a compressed output, start recording permitted playback, switch apps, pause and resume, then stop. Reopen the library, play the result, rename the session and export a copy. Play all advances through the available parts. Missing indexed files are flagged while sibling parts remain. The index starts with newly saved parts in this build.

Keep longer reliability checks separate from the user walkthrough. Before release, measure memory, lock-screen behaviour, storage limits, interruption recovery, format compatibility and rotation gaps. Offline transcription remains optional after recorder stability.

## Meeting setup

Use the Meetings tab on trusted Wi-Fi. Follow Android's pairing prompts and keep pairing codes private. Meeting mode uses a paired helper with Android shell privileges. Disable meeting prompts and end any active session when finished. Turn off Wireless debugging and forget the pairing in Developer options when no longer needed. Switching debugging off by itself may leave an already running helper active.

## Provenance

Derived from Shushino/SE-Record-JemRec at 3440d40 plus the local Modes preview, originally JemRec 1.25 by jemcik. Retains upstream internal namespaces, setup, call prompt, playback and export components. The new Compose entry is `app/src/main/java/com/shushino/serecord/Studio.kt`. The original UI sources still exist for dependencies and reference. Some legacy text and code describe features unavailable here. No upstream Git history is embedded.

SE Record adaptations include new launcher art and navigation, per-call modes, meeting WAV export, separate app and helper identity, manual debugging policy, and device playback capture. See LICENSE, NOTICE.md, shellserver/LICENSE-scrcpy and app/src/main/assets/licenses. Review the retained upstream components and translations before release.

## Windows host checks

Use JDK 21, Android SDK with platform 37 and 36, build tools 36.0.0 and Python 3. Set JAVA_HOME and ANDROID_HOME in the build terminal.

```powershell
.\gradlew.bat --max-workers=2 :app:assembleDebug :app:testDebugUnitTest
python tools/check_modes.py
python tools/check_handover.py
```

The Python check runs the retry loop with simulated capture sources. It cannot establish microphone hardware use or timing. The Gradle build generates the capture JAR from the included sources. Keep build outputs and signing keys outside version control.

### Release build

Use Android SDK platform 37.1 for the app and 36 for the helper. Set JEMREC_KEYSTORE, JEMREC_KEYSTORE_PASSWORD, JEMREC_KEY_ALIAS and JEMREC_KEY_PASSWORD privately. Without a keystore the release is unsigned. This release uses the unshrunk variant to fit the build machine's memory budget. It still uses the release build type and certificate.

```powershell
.\gradlew.bat --max-workers=1 -PseUnshrunk=true :app:assembleRelease :app:checkLicenceNotices
```

The Windows executable and Android APK have independent versions. Check the SHA256SUMS.txt release asset before installing. A fresh install starts with permissions unset. Back up recordings before removing a development build.

## Device acceptance — ZTE Blade A35, Android 14

- **Upgrade passed.** Alpha 2 installed over Alpha 1 with the same signing certificate. The recording inventory was unchanged and the installed helper matched the APK.
- **Remote only passed on Alpha 2.** Google Meet produced a 48 kHz mono Opus recording with the recorder microphone disabled. The live meter, quiet warning and signal recovery worked. The earbuds to speaker and back transition completed. Both short reads occurred during startup. The test did not establish word-for-word continuity.
- **Both sides testing closed.** Accepted based on the earlier ZTE preview test. The project owner waived the Alpha 2 repeat. No further Both sides device test is scheduled or required to continue development. Microphone recovery during Alpha 2 route changes remains unverified.
