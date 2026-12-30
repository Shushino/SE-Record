# SE Record for Android

Open this directory as its own Gradle project. The Windows recorder builds separately.

## Android 1.1.1

The application ID is `com.shushino.serecord`, version code 10103. The standalone build currently requires Android 12 or later. Keep the existing installation and its data when upgrading.

### Save location

In **Settings > Save location > Choose folder**, select phone storage or a mounted SD card in the picker, open or create a subfolder and grant access. Android restricts some folders, including storage roots. Changing or resetting this setting leaves existing files in place.

New recordings and audio exports finish on the phone first, so leave room for the full recording. SE Record copies the file to the selected folder and checks its size and SHA-256 before removing the phone copy. If the card is missing or copying fails, check Library for the phone copy. Library tracks files it saved in custom folders, and uninstalling clears those links. Transcript exports use a separate picker.

## Optional offline transcription

Open **Library > More > Transcribe > Start transcription**. The bundled [Vosk US English model](https://alphacephei.com/vosk/models) processes the selected recording locally. It works without a keyboard, network, speech service or microphone access. No device settings need to change. Tap **Run in background** or leave the app. Allow notifications to see progress and cancel without opening the app. Results can vary with accents, overlapping voices and noise.

**Fast mode** is on by default. It narrows the recognition search. On phones with at least four available processors and enough free RAM, two recognizers share one model. After at least eight seconds of audio, a sustained quiet interval can start a new section. The app keeps every sample and combines text in recording order. Without a quiet interval, processing stays sequential. Fast mode may miss or insert words. For difficult speech, switch Fast mode off before starting to use the original search and continuous context.

Both modes batch PCM into up to 200 ms per call, join compatible Opus packets during decoding, and estimate time remaining from processed audio. You can switch apps, dismiss SE Record from Recents or lock your phone. The notification displays processed percent and an estimated time remaining once enough audio has been processed. If duration is unknown, it shows processed time. Tap the notification or the active Library banner to return. Cancel stops processing without deleting the source. Starting a new recording takes priority and cancels transcription.

One file runs at a time. A completed transcript is saved privately in app storage and excluded from Android backups. Use the same recording's **Transcribe** action to reopen, copy, export TXT, delete or replace it. Deleting a recording from SE Record also removes its private transcript. Exported copies remain separate. Moving a file outside the app can break its transcript link.

This user-started foreground service uses a temporary partial wake lock and Android's local file processing type on Android 12-14 or media processing on Android 15+. A force-stop, reboot, memory pressure or a manufacturer battery restriction can interrupt a job. Restart interrupted jobs manually. Android 15+ limits [media processing time](https://developer.android.com/develop/background-work/services/fgs/service-types#media-processing) to about six background hours per 24 hours.

On first use, allow 96 MB free on the phone to unpack the model into private storage. Audio stays in its original location. The decoder mixes stereo channels equally and converts 48 kHz audio to 16 kHz mono PCM16 in blocks. The engine releases the model after each job. On low-memory phones, close other heavy apps before starting a long transcript.

The build fetches vosk-model-small-en-us-0.15.zip from Alpha Cephei once and validates SHA-256. For offline builds, cache the archive in GRADLE_USER_HOME/caches/se-record/ before building. The model is bundled inside the APK. Copyright 2020 Alpha Cephei Inc, Apache 2.0.

### Recording options

* **Recorder** offers device playback, mono microphone or a stereo mix. Choose gain before starting. Pause, resume and stop from the app or notification. Pause discards input while the capture resources remain open. When Android ends playback sharing, both inputs stop. Reconnect asks for fresh consent. Only Mix offers an explicit microphone-only continuation.
* **Saving** defaults to WAV. MP3 and AAC in M4A default to WAV first. Direct encoding trades recoverability for storage. Direct M4A defaults to a provisional 15-minute split. Disabling timed rotation still leaves the one-hour part limit. Interrupted direct M4A files may be unreadable.
* **Recovery** uses private per-part files and a queued worker. Reopen the app after an interruption. Check Library for failed saves and retry after freeing space. Publication requires working room for a second copy. The worker checks the published size and WAV header or decoded frame count before removing private files.
* **Meetings** keeps its original capture format and existing remote-only and both-sides options. An optional extra copy after calls uses the original channel layout. By default, general recordings and converted copies go to `Music/Recordings/SE Record/`. The default for Meet channel exports is `Music/SE Record/Meet/`.
* **Library** groups parts, searches, plays, seeks, shares and exports. Rename changes a session's display title. Delete permanently removes the selected file after confirmation. Only files attributed to SE Record in its recording folders are listed.
* **Floating controls** require overlay access. The default shows a control during recording. Tap the bubble to show or collapse controls. Drag it to move. During recording, the three buttons are Pause/Resume, Stop and save, and Minimize. Pausing discards audio while inputs remain active. Minimize returns to the bubble. The optional idle shortcut may disappear under memory pressure.

### Verification

All 39 host tests passed. These include progress and ETA checks, PCM conversion, model extraction, cancellation and retry. A simulated Android 13 service test checks that task removal leaves the job active, that its notification offers cancellation, and that cancelling keeps an existing transcript. This does not establish screen-off performance on every phone. Test with notifications enabled, lock the screen, and confirm the completed text is available in Library. A standalone engine check on the ZTE Blade A35 used the Android Vosk and JNA libraries with synthetic English speech decoded from Ogg/Opus to 16 kHz mono on the host. Both sentences matched and five seconds of zeros produced no text. This check did not exercise the app UI or Android decoder. A one-hour synthetic PCM stream exercises bounded conversion on the host. The folder tests cover storage labels. Folder selection and file transfers still need a device check. End-to-end transcription, cancellation and error handling in the app still need validation. Earlier recording checks covered the two simulation scripts and the expected frequencies in decoded mono and stereo MP3 fixtures.

Use one integrated prototype session on the ZTE. Compare the recording inventory across the upgrade. Choose a compressed output, start recording permitted playback, switch apps, pause and resume, then stop. Reopen the library, play the result, rename the session and export a copy. Play all advances through the available parts. Missing indexed files are flagged while sibling parts remain. The index starts with newly saved parts in this build.

Keep longer reliability checks separate from the user walkthrough. Before release, measure memory, lock-screen behaviour, storage limits, interruption recovery, format compatibility and rotation gaps. For offline recognition, verify a known phrase from a saved Opus file in airplane mode with Wi-Fi off. Compare short and long files, cancel midstream, check the notification and reopen the result after dismissing the app and verify the source file hash and metadata are unchanged.

### Offline performance on ZTE Z2453

Using synthetic English speech in stereo 48 kHz Opus and an already extracted model, the original 33.59 s run took 27.44 s (21.21 s recognition, 3.08 s decoder and overhead, 2.64 s model setup, 0.52 s conversion). The updated Standard run took 22.91 s and Fast took 16.42 s. A repeated 302 s sample took 108 s with two workers and Fast search. These are individual measurements of the decoder and recognition code in an isolated device harness, without UI startup. Noisy audio, lack of pauses, accent and thermal limits can change performance and accuracy. The 5-minute sample repeats a short clip and does not measure lecture accuracy.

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
