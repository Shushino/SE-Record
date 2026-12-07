# Offline Audio Recorder

Native Windows MVP for recording:

- microphone only
- current Windows playback output only (WASAPI loopback)
- microphone plus playback output

The system source is the render endpoint, so audio sent to built-in speakers, wired headphones, Bluetooth speakers, or earbuds is captured without capturing the accessory microphone. The current MVP binds to the default playback endpoint when recording starts; endpoint-change notification and seamless reconnect are the next integration step.

## Build

Use a Visual Studio Developer PowerShell with CMake:

```powershell
cmake -S . -B build
cmake --build build --config Release
```

The executable is `build/Release/OfflineAudioRecorder.exe`.

With the installed MSYS2 UCRT64 G++ toolchain, you can also build directly:

```powershell
g++ -std=c++17 -municode -mwindows -Isrc src/main.cpp -o OfflineAudioRecorder.exe -lole32 -luuid -lavrt -lmfplat -lmfreadwrite -lmfuuid -lwinmm -lcomdlg32
```

The MVP writes WAV files. The UI includes an MP3 choice as a reserved output option; selecting it currently explains that the encoder integration is pending. WAV keeps the capture path lossless and dependency-free while the device and mixer behavior is validated.

