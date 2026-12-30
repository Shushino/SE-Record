# SE Record

SE Record saves local audio on Windows and Android. It began after a lecture recording went silent halfway through a Bluetooth switch. The goal is simple. Record the audio you need, see when the signal drops, and keep a file you can play later.

[Download for Windows and Android](https://github.com/Shushino/SE-Record/releases/latest) | [Android setup, build and testing](android/standalone/README.md)

| Platform | Download | Capture and formats |
| --- | --- | --- |
| Windows x64 1.2.1 | SE_Record.exe | Default output, microphone or both. WAV and optional MP3 via FFmpeg. |
| Android 12+ (1.1.1) | SE-Record-Android-1.1.1.apk | Device, mic or mix. WAV, MP3 and M4A. Meeting support varies by device. |

## Android

Open **Recorder** for permitted media, games or microphone recording. Pick an input and format, then start. Tap the floating button to see controls. Pause and Stop require a separate tap. The minus collapses the menu without ending the recording. Library groups split parts and provides playback, export and sharing.

**Meetings** uses a separate helper derived from JemRec. Setup involves Android debugging and pairing, which grant substantial access. Only pair a build you trust. Ordinary device playback capture can be silent for calls. Remote only excludes SE Record's microphone. Both sides can record the room even with the meeting mic muted. Use recording with permission. Use Stop and save or end the meeting. Review the [setup notes](android/standalone/README.md) before enabling it.

Meeting capture was tested on a ZTE Blade A35 running Android 14 with Google Meet. Device support varies. Switching outputs may introduce a gap. The meter indicates signal strength, not speech clarity.

### Offline transcription and storage

In **Library > More > Transcribe**, select Fast or Standard and tap **Start transcription**. You can leave SE Record or lock the screen. Allow notifications to see progress, estimated time remaining and Cancel. Tap the completion notification to read, copy or export the text. English recognition runs locally using [Vosk](https://alphacephei.com/vosk/models). No microphone or internet connection is needed for transcription. Starting a new recording cancels transcription.

Use **Settings > Save location** to choose a folder on internal storage or an SD card. Keep free space on the phone for temporary audio. See [storage and transcription details](android/standalone/README.md#save-location).

**Upgrading from development builds**. Public Android releases use a dedicated release certificate. A debug installation needs an update signed with its original development key. Back up recordings and settings before any manual migration.

## Credits

Thank you to **[jemcik](https://github.com/jemcik)** for [JemRec](https://github.com/jemcik/JemRec). SE Record Android adapts substantial parts of JemRec 1.25, including meeting capture, setup, call monitoring, recovery and playback. SE Record adds its own recorder, interface, file management and export workflow. The Android sources retain the [Apache 2.0 license](android/standalone/LICENSE) and [third-party notices](android/standalone/NOTICE.md), including scrcpy, libadb-android and Jump3r. Windows uses a separate C++ implementation.

## Windows features

- Record the microphone, system playback, or both together.
- System capture uses WASAPI loopback, so it records audio Windows sends to the
  current speakers, wired headphones, Bluetooth speakers, or earbuds. It does
  not record the accessory microphone as system audio.
- Save 16-bit PCM WAV or MP3 at 192, 256, or 320 kbps. MP3 export uses
  `ffmpeg.exe`.
- Set recording level from -6 dB to +12 dB, including 0 dB as the default.
  The control can be changed while recording; peaks are softly limited before
  conversion to 16-bit PCM.
- Use separate **Record**, **Pause/Resume**, and **Stop** controls. The source
  and format choices are locked while recording or converting.
- See the local start time and elapsed recording time. The elapsed clock excludes
  paused time, and the app warns once with about five minutes of WAV capacity left.
- See a scrolling waveform based on the mixed audio being written.
- Continue recording through default playback-device changes. The app checks
  for endpoint changes and retries capture every 500 ms while recording.
- Record offline; only MP3 conversion requires FFmpeg.

## Build

Build with MSYS2 UCRT64 G++ from a UCRT64 terminal or PowerShell where that
toolchain is on `PATH`:

```powershell
windres -Isrc src/record.rc -O coff -o record-icon.o
g++ -std=c++17 -Wall -Wextra -Wpedantic -Werror -municode -mwindows -static -Isrc src/main.cpp record-icon.o -o SE_Record.exe -lole32 -luuid -lavrt -lwinmm -lcomdlg32 -lksuser
```

Alternatively, use CMake:

```powershell
cmake -S . -B build
cmake --build build --config Release
```

The CMake target enables strict warnings and adds MinGW's Unicode entry-point
and static MinGW runtime link options when using the MSYS2 toolchain. This keeps
the executable from requiring MSYS2's `libgcc`, `libstdc++`, or `libwinpthread`
DLLs on another computer.

For MP3 output, place `ffmpeg.exe` next to the recorder or make it available
through `PATH`. If conversion cannot run, the recorded audio is preserved as a
WAV at a non-colliding path beside the requested MP3.

## Audio pipeline

```text
WASAPI capture (one worker per selected source)
    -> convert packets to stereo and resample to 48 kHz
    -> timestamped microphone/system queues
    -> 20 ms wall-clock mixer (align sources and fill missing time with silence)
    -> stereo WAV writer
    -> optional background FFmpeg conversion after Stop
```

- Every source is resampled to 48 kHz before mixing. Mono input is duplicated
  into left and right; inputs with more channels use their first two channels.
- Capture accepts 32-bit float and 8-, 16-, 24-, or 32-bit PCM formats;
  unsupported formats and formats missing a sample rate or channel count are
  rejected.
- The mixer follows a wall clock instead of waiting for packets. That preserves
  microphone audio in **Both** mode while system playback is silent, and keeps
  silent time in the output. It holds back 100 ms to allow slightly late packets
  to arrive before writing them.
- Queues preserve samples in callback delivery order. Callback arrival time is
  used to anchor a new stretch and to detect gaps longer than 250 ms; shorter
  timing differences are treated as scheduling jitter instead of trimming
  samples or inserting tiny silence gaps. Queues are bounded to one second.
  Timing still uses callback arrival time, not WASAPI's precise device-position
  timestamps.
- The selected recording gain is applied to the mixed audio. A soft limiter
  compresses peaks above 0.8 full scale before PCM conversion, while the PCM
  clamp remains as a final safety guard. Raising gain also raises background
  noise; the limiter can reduce overload but cannot restore missing detail.
- Pause gives pending packets about 100 ms to arrive, flushes the audio, then
  freezes the output timeline. Capture workers remain alive; audio during the
  pause is discarded. Stop also allows a short drain before the final flush.
- WAV output is classic RIFF with 32-bit chunk sizes. The app gives a one-time
  warning when about five minutes of WAV capacity remain. At the approximately
  4 GB limit, or on a disk-write error, recording stops and reports the partial
  file path. It does not automatically split into another file.
- If WAV writing fails, MP3 conversion is skipped so the partial recording is
  retained. If FFmpeg fails, the temporary WAV is moved to a safe `.wav` path
  without overwriting an existing file.
- Device changes are detected by 500 ms polling. A short gap can occur while
  Windows switches endpoints. Microphone capture also retries after a stream
  failure.
- The waveform shows the peak of each 20 ms output block, uses a square-root
  display curve, and is double-buffered. Live behavior still needs testing with
  real audio devices.

## Verification status

- The source is built with strict warnings as errors using MSYS2 UCRT64 G++.
  MinGW runtime libraries are statically linked, so the executable does not
  need the MSYS2 C++ runtime DLLs on other PCs.
- The Windows build has no permanent automated test target. Earlier
  reviewers reported tests of extracted pipeline code, but those harnesses were
  not supplied here; treat those reports as separate from this build check.
- The user confirmed the previous recorder build works and that the loopback
  jitter fix removed the crackling. The new recording-level control and limiter
  need a listening check on Windows; they affect the output mix and were not
  verified with live devices in this build environment.

## Known limitations

- Linear interpolation has no anti-aliasing filter, and independent device
  clocks are not continuously drift-corrected. Long recordings can develop
  small gaps or skipped samples.
- Inputs with more than two channels are not downmixed; only the first two are
  used.
- There are no per-device selectors; Windows' current defaults are used.
- The app has one combined waveform in Both mode, not separate source tracks.
- Output switching uses polling rather than Windows device notifications.
- No RF64 or automatic file splitting: a single WAV stops near 4 GB.
- FFmpeg must be installed separately for MP3 output.

## Project files

- `src/main.cpp`: WASAPI capture, resampling, mixing, WAV/MP3 output, waveform,
  and Win32 UI.
- `CMakeLists.txt`: optional CMake build configuration.
- `src/record.rc` and `src/se-record.ico` provide the Windows application icon.
