// Offline Audio Recorder
//
// A self-contained Win32 + WASAPI audio recorder written in C++17.
// It captures your microphone, the Windows playback mix (WASAPI loopback),
// or both at the same time, and saves stereo 16-bit WAV or MP3 (via ffmpeg).
//
// How audio flows from Windows to disk:
//
//   CaptureStream (one background thread per active source)
//       -> Recorder::OnAudio    converts to stereo and resamples to 48 kHz
//       -> StereoFifo           timestamped queue for each source
//       -> Recorder::PumpLocked runs every 20 ms on a timer thread, aligns
//                               both sources to a wall-clock timeline, pads
//                               silence during quiet gaps, and mixes them
//       -> WavWriter            writes 48 kHz stereo PCM (then ffmpeg for MP3)

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <commdlg.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <avrt.h>
#include <ksmedia.h>
#include <wrl/client.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <system_error>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;

// ============================================================================
// 1. Audio Constants, Shared Waveform State & Small Helpers
// ============================================================================

// Everything is resampled and written as 48 kHz stereo 16-bit PCM.
static constexpr DWORD kOutputSampleRate = 48000;
static constexpr uint64_t kRiffMaxDataBytes = 0xFFFFFFFFull - 64;
static constexpr uint64_t kWavLimitWarningSeconds = 5 * 60;
static constexpr uint64_t kWavBytesPerSecond = kOutputSampleRate * 2 * sizeof(int16_t);
static constexpr uint64_t kWavLimitWarningBytes = kWavLimitWarningSeconds * kWavBytesPerSecond;

// Hold back 100 ms behind real time so slightly late packets land at their
// real timestamp instead of causing a gap.
static constexpr uint64_t kLatencyFrames = kOutputSampleRate / 10;

// Cap each source queue at 1 second so a fast hardware clock cannot grow RAM
// without bound.
static constexpr size_t kMaxFifoFrames = kOutputSampleRate;

// Callback arrival times can jitter or bunch multiple packets together. Treat
// only gaps longer than 250 ms as real silence; append normal packets intact.
static constexpr uint64_t kRealGapFrames = kOutputSampleRate / 4;

// The pump pushes 1 bar every 20 ms (50 bars/sec); 64 bars ~ 1.28 s history.
static constexpr size_t kWaveformBars = 64;
static std::array<std::atomic<float>, kWaveformBars> g_waveform{};
static std::atomic<size_t> g_waveformWriteIndex{0};
static HWND g_visualizer = nullptr;

enum class RecordMode
{
    Microphone = 0,
    SystemAudio = 1,
    Both = 2
};

// Control and timer IDs used by the Win32 UI.
enum ControlId : WORD
{
    kCtrlRecord = 2,
    kCtrlPause = 3,
    kCtrlStop = 4,
    kCtrlGain = 5
};

static constexpr UINT_PTR kUiTimerId = 1;
static constexpr UINT kUiTimerIntervalMs = 33;
static constexpr ULONGLONG kDeviceCheckIntervalMs = 500;

// Monotonic high-resolution clock in seconds (never jumps backwards).
static double SecondsNow()
{
    static const LARGE_INTEGER frequency = []()
    {
        LARGE_INTEGER value{};
        QueryPerformanceFrequency(&value);
        return value;
    }();

    LARGE_INTEGER counter{};
    QueryPerformanceCounter(&counter);
    return static_cast<double>(counter.QuadPart) / static_cast<double>(frequency.QuadPart);
}

static int16_t ToPcm16(float sample)
{
    const float clamped = std::clamp(sample, -1.0f, 1.0f);
    return static_cast<int16_t>(std::lrintf(clamped * 32767.0f));
}

// Leave normal levels unchanged, then smoothly compress peaks below full scale.
// ToPcm16 still clamps as a final guard against rounding or unexpected values.
static float SoftLimit(float sample)
{
    constexpr float knee = 0.8f;
    constexpr float ceiling = 0.999f;
    const float magnitude = std::abs(sample);

    if (magnitude <= knee)
    {
        return sample;
    }

    const float compressed =
        knee + (ceiling - knee) * std::tanh((magnitude - knee) / (ceiling - knee));

    return sample < 0.0f ? -compressed : compressed;
}

// These presets are shown in the recording-level dropdown.
static constexpr std::array<int, 7> kRecordingGainDb = {-6, -3, 0, 3, 6, 9, 12};

static float GainFromDecibels(int decibels)
{
    // Audio gain uses 20 log10(amplitude), so the inverse is 10^(dB / 20).
    return std::pow(10.0f, static_cast<float>(decibels) / 20.0f);
}

// Converts interleaved audio with any channel count into interleaved stereo.
// Mono is copied to both L and R; >2 channels keep the first two (front L/R).
static void ToStereo(const float* samples, size_t frames, WORD channels, std::vector<float>& stereo)
{
    stereo.resize(frames * 2);

    if (channels == 0)
    {
        std::fill(stereo.begin(), stereo.end(), 0.0f);
        return;
    }

    for (size_t frame = 0; frame < frames; ++frame)
    {
        const float left = samples[frame * channels];
        const float right = channels > 1 ? samples[frame * channels + 1] : left;
        stereo[frame * 2] = left;
        stereo[frame * 2 + 1] = right;
    }
}

// ============================================================================
// 2. Resampling & Timestamped Audio Queue (pure logic, no Windows API calls)
// ============================================================================
// ---- BEGIN PIPELINE (pure logic, no Windows calls) ----

// Linear resampler from any source sample rate to kOutputSampleRate (48 kHz).
// Keeps fractional position and one overlap frame between packets so buffers
// join smoothly without clicks.
class LinearResampler
{
public:
    void Configure(DWORD inputRate)
    {
        if (inputRate == 0)
        {
            inputRate = kOutputSampleRate;
        }

        inputRate_ = inputRate;
        step_ = static_cast<double>(inputRate) / static_cast<double>(kOutputSampleRate);
        position_ = 0.0;
        input_.clear();
    }

    void Reset()
    {
        inputRate_ = 0;
        step_ = 1.0;
        position_ = 0.0;
        input_.clear();
    }

    DWORD Rate() const
    {
        return inputRate_;
    }

    void Process(const std::vector<float>& stereoInput, std::vector<float>& output)
    {
        if (stereoInput.empty())
        {
            return;
        }

        if (inputRate_ == 0)
        {
            Configure(kOutputSampleRate);
        }

        if (inputRate_ == kOutputSampleRate)
        {
            output.insert(output.end(), stereoInput.begin(), stereoInput.end());
            return;
        }

        input_.insert(input_.end(), stereoInput.begin(), stereoInput.end());
        const size_t inputFrames = input_.size() / 2;

        while (true)
        {
            const size_t index = static_cast<size_t>(position_);

            if (index + 1 >= inputFrames)
            {
                break;
            }

            const float fraction = static_cast<float>(position_ - static_cast<double>(index));

            for (size_t channel = 0; channel < 2; ++channel)
            {
                const float before = input_[index * 2 + channel];
                const float after = input_[(index + 1) * 2 + channel];
                output.push_back(before + (after - before) * fraction);
            }

            position_ += step_;
        }

        // Discard input frames that are strictly behind the current position.
        const size_t consumed = std::min(static_cast<size_t>(position_), inputFrames);
        input_.erase(input_.begin(), input_.begin() + static_cast<std::ptrdiff_t>(consumed * 2));
        position_ -= static_cast<double>(consumed);
    }

private:
    DWORD inputRate_{};
    double step_{1.0};
    double position_{};
    std::vector<float> input_;
};

// A stereo 48 kHz queue that tracks which output frame its next sample belongs
// to.  Because WASAPI loopback emits no packets during system silence, tracking
// startFrame_ ensures audio arriving after a quiet gap lands at its real time
// instead of sliding backwards into the silence.
class StereoFifo
{
public:
    void Clear()
    {
        samples_.clear();
        readIndex_ = 0;
        startFrame_ = 0;
    }

    bool Empty() const
    {
        return readIndex_ >= samples_.size();
    }

    // arrivalFrame is the estimated output frame at the end of this capture
    // packet. It is only reliable enough to place a new stretch or recognize
    // a long silent gap. Consecutive packets are appended in delivery order.
    void Push(const std::vector<float>& stereo, uint64_t arrivalFrame)
    {
        if (stereo.empty())
        {
            return;
        }

        const size_t packetFrames = stereo.size() / 2;
        const uint64_t packetStart = arrivalFrame > packetFrames
            ? arrivalFrame - packetFrames
            : 0;

        if (Empty())
        {
            // Anchor the first packet in a new stretch to the output timeline.
            samples_.clear();
            readIndex_ = 0;
            startFrame_ = packetStart;
        }
        else
        {
            const size_t queuedFrames = (samples_.size() - readIndex_) / 2;
            const uint64_t queueEnd = startFrame_ + queuedFrames;

            // Callback arrival times are not packet timestamps. If Windows
            // drains multiple queued packets in one wake-up, their arrival
            // frames can overlap even though their audio is consecutive.
            // Do not trim those samples or insert tiny timing-jitter gaps.
            if (packetStart > queueEnd + kRealGapFrames)
            {
                const uint64_t gapFrames = packetStart - queueEnd;

                if (gapFrames >= kMaxFifoFrames)
                {
                    // A very late packet should not allocate a huge silence
                    // block. Start a fresh bounded segment at its timestamp.
                    samples_.clear();
                    readIndex_ = 0;
                    startFrame_ = packetStart;
                }
                else
                {
                    samples_.insert(
                        samples_.end(),
                        static_cast<size_t>(gapFrames) * 2,
                        0.0f);
                }
            }
        }

        // Preserve packet order and every sample in the packet. Only the
        // explicit long-gap case above inserts silence.
        samples_.insert(samples_.end(), stereo.begin(), stereo.end());

        // Keep only the newest second if a device clock runs ahead.
        const size_t queuedFrames = (samples_.size() - readIndex_) / 2;

        if (queuedFrames > kMaxFifoFrames)
        {
            const size_t excessFrames = queuedFrames - kMaxFifoFrames;
            readIndex_ += excessFrames * 2;
            startFrame_ += excessFrames;
        }

        if (readIndex_ >= 65536)
        {
            samples_.erase(
                samples_.begin(),
                samples_.begin() + static_cast<std::ptrdiff_t>(readIndex_));
            readIndex_ = 0;
        }
    }

    // Reads the sample for `frame`, or outputs silence if none is due yet.
    void ReadFrame(uint64_t frame, float& left, float& right)
    {
        left = 0.0f;
        right = 0.0f;

        if (Empty() || frame < startFrame_)
        {
            return;
        }

        const size_t queuedFrames = (samples_.size() - readIndex_) / 2;
        const uint64_t framesToSkip = frame - startFrame_;

        if (framesToSkip >= queuedFrames)
        {
            // The mixer reached a timestamp beyond this packet. Drop the
            // stale samples rather than shifting them into a later time.
            readIndex_ = samples_.size();
            startFrame_ = frame;
            return;
        }

        readIndex_ += static_cast<size_t>(framesToSkip) * 2;
        startFrame_ += framesToSkip;

        left = samples_[readIndex_];
        right = samples_[readIndex_ + 1];
        readIndex_ += 2;
        startFrame_ = frame + 1;

        // Compact the vector occasionally so memory stays small.
        if (readIndex_ >= 65536)
        {
            samples_.erase(samples_.begin(), samples_.begin() + static_cast<std::ptrdiff_t>(readIndex_));
            readIndex_ = 0;
        }
    }

private:
    std::vector<float> samples_;
    size_t readIndex_{};
    uint64_t startFrame_{};
};

// ---- END PIPELINE ----

// ============================================================================
// 3. Minimal 16-bit PCM WAV File Writer
// ============================================================================

class WavWriter
{
public:
    bool Open(const std::wstring& path, WORD channels, DWORD sampleRate)
    {
        failed_ = false;
        dataBytes_ = 0;
        file_.clear();
        file_.open(std::filesystem::path(path), std::ios::binary | std::ios::trunc);

        if (!file_)
        {
            failed_ = true;
            return false;
        }

        channels_ = channels;
        sampleRate_ = sampleRate;
        dataBytes_ = 0;

        Write("RIFF", 4);
        WriteU32(0);
        Write("WAVEfmt ", 8);
        WriteU32(16);
        WriteU16(1);
        WriteU16(channels_);
        WriteU32(sampleRate_);
        WriteU32(sampleRate_ * channels_ * 2);
        WriteU16(channels_ * 2);
        WriteU16(16);
        Write("data", 4);
        WriteU32(0);

        if (!file_)
        {
            failed_ = true;
            file_.close();
            return false;
        }

        return true;
    }

    bool Ready() const
    {
        return file_.is_open();
    }

    uint32_t DataBytes() const
    {
        return dataBytes_;
    }

    uint64_t RemainingBytesBeforeLimit() const
    {
        return kRiffMaxDataBytes - dataBytes_;
    }

    bool WritePcm(const int16_t* samples, size_t count)
    {
        if (!Ready() || failed_)
        {
            return false;
        }

        if (count == 0)
        {
            return true;
        }

        const uint64_t bytes = static_cast<uint64_t>(count) * sizeof(int16_t);

        // Classic WAV uses 32-bit chunk sizes (~4 GB max).  Stop writing past
        // that limit instead of overflowing the header into a corrupt file.
        if (static_cast<uint64_t>(dataBytes_) + bytes > kRiffMaxDataBytes)
        {
            failed_ = true;
            return false;
        }

        file_.write(
            reinterpret_cast<const char*>(samples),
            static_cast<std::streamsize>(bytes));

        if (!file_)
        {
            failed_ = true;
            return false;
        }

        dataBytes_ += static_cast<uint32_t>(bytes);
        return true;
    }

    bool Failed() const
    {
        return failed_;
    }

    void Close()
    {
        if (!Ready())
        {
            return;
        }

        // Clear a prior disk-write failure so we can still finalize the WAV
        // header for the audio that successfully reached disk.
        file_.clear();
        file_.seekp(4);
        WriteU32(36 + dataBytes_);
        file_.seekp(40);
        WriteU32(dataBytes_);

        if (!file_)
        {
            failed_ = true;
        }

        file_.close();

        if (file_.fail())
        {
            failed_ = true;
        }
    }

private:
    void Write(const char* bytes, size_t count)
    {
        file_.write(bytes, static_cast<std::streamsize>(count));
    }

    void WriteU16(uint16_t value)
    {
        file_.write(reinterpret_cast<const char*>(&value), sizeof(value));
    }

    void WriteU32(uint32_t value)
    {
        file_.write(reinterpret_cast<const char*>(&value), sizeof(value));
    }

    std::ofstream file_;
    WORD channels_{};
    DWORD sampleRate_{};
    uint32_t dataBytes_{};
    bool failed_{};
};

// ============================================================================
// 4. WASAPI Capture Stream (one worker thread per endpoint)
// ============================================================================
// eCapture reads the default microphone; eRender + AUDCLNT_STREAMFLAGS_LOOPBACK
// reads the Windows playback mix (speakers, headphones, Bluetooth output).

class CaptureStream
{
public:
    // Arguments: interleaved float samples, frame count, channel count, rate.
    using AudioSink = std::function<void(const float*, size_t, WORD, DWORD)>;

    CaptureStream(EDataFlow flow, bool loopback, AudioSink sink)
        : flow_(flow),
          loopback_(loopback),
          sink_(std::move(sink))
    {
    }

    ~CaptureStream()
    {
        Stop();
    }

    bool Start()
    {
        if (running_)
        {
            return true;
        }

        HRESULT hr = CoCreateInstance(
            __uuidof(MMDeviceEnumerator),
            nullptr,
            CLSCTX_ALL,
            IID_PPV_ARGS(&enumerator_));

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        hr = enumerator_->GetDefaultAudioEndpoint(flow_, eConsole, &device_);

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        hr = device_->Activate(
            __uuidof(IAudioClient),
            CLSCTX_ALL,
            nullptr,
            &client_);

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        WAVEFORMATEX* mixFormat = nullptr;
        hr = client_->GetMixFormat(&mixFormat);

        if (FAILED(hr) || mixFormat == nullptr)
        {
            Stop();
            return false;
        }

        format_.Format = *mixFormat;

        if (mixFormat->cbSize >= sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX))
        {
            std::memcpy(&format_, mixFormat, sizeof(WAVEFORMATEXTENSIBLE));
        }

        CoTaskMemFree(mixFormat);

        isFloat_ = format_.Format.wFormatTag == WAVE_FORMAT_IEEE_FLOAT;
        isPcm_ = format_.Format.wFormatTag == WAVE_FORMAT_PCM;

        if (format_.Format.wFormatTag == WAVE_FORMAT_EXTENSIBLE)
        {
            isFloat_ = IsEqualGUID(format_.SubFormat, KSDATAFORMAT_SUBTYPE_IEEE_FLOAT);
            isPcm_ = IsEqualGUID(format_.SubFormat, KSDATAFORMAT_SUBTYPE_PCM);
        }

        const WORD bitsPerSample = format_.Format.wBitsPerSample;
        const bool supportedPcmDepth =
            bitsPerSample == 8 ||
            bitsPerSample == 16 ||
            bitsPerSample == 24 ||
            bitsPerSample == 32;

        if (format_.Format.nChannels == 0 ||
            format_.Format.nSamplesPerSec == 0 ||
            (!isFloat_ && !isPcm_) ||
            (isFloat_ && bitsPerSample != 32) ||
            (isPcm_ && !supportedPcmDepth))
        {
            Stop();
            return false;
        }

        DWORD flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK;

        if (loopback_)
        {
            flags |= AUDCLNT_STREAMFLAGS_LOOPBACK;
        }

        hr = client_->Initialize(
            AUDCLNT_SHAREMODE_SHARED,
            flags,
            0,
            0,
            &format_.Format,
            nullptr);

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        hr = client_->GetService(IID_PPV_ARGS(&capture_));

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        event_ = CreateEventW(nullptr, FALSE, FALSE, nullptr);

        if (event_ == nullptr)
        {
            Stop();
            return false;
        }

        hr = client_->SetEventHandle(event_);

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        hr = client_->Start();

        if (FAILED(hr))
        {
            Stop();
            return false;
        }

        failed_ = false;
        running_ = true;

        try
        {
            thread_ = std::thread(&CaptureStream::Run, this);
        }
        catch (const std::system_error&)
        {
            Stop();
            return false;
        }

        return true;
    }

    void Stop()
    {
        running_ = false;

        if (event_ != nullptr)
        {
            SetEvent(event_);
        }

        if (thread_.joinable())
        {
            thread_.join();
        }

        if (client_)
        {
            client_->Stop();
        }

        if (event_ != nullptr)
        {
            CloseHandle(event_);
            event_ = nullptr;
        }

        capture_.Reset();
        client_.Reset();
        device_.Reset();
        enumerator_.Reset();
    }

    // True if the worker thread stopped because Windows reported an endpoint error
    // (for example, the device was unplugged or switched).
    bool Failed() const
    {
        return failed_;
    }

private:
    void Run()
    {
        const HRESULT comResult = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        const bool uninitializeCom = SUCCEEDED(comResult);

        DWORD taskIndex = 0;
        HANDLE avrtHandle = AvSetMmThreadCharacteristicsW(L"Pro Audio", &taskIndex);

        while (running_ && !failed_)
        {
            // Poll on timeout as well as event wakeups so a silent unplugged
            // endpoint is still detected via GetNextPacketSize().
            const DWORD waitResult = WaitForSingleObject(event_, 500);

            if (waitResult != WAIT_OBJECT_0 && waitResult != WAIT_TIMEOUT)
            {
                failed_ = true;
                break;
            }

            UINT32 packetFrames = 0;

            if (FAILED(capture_->GetNextPacketSize(&packetFrames)))
            {
                failed_ = true;
                break;
            }

            while (packetFrames != 0 && running_)
            {
                BYTE* data = nullptr;
                UINT32 frames = 0;
                DWORD flags = 0;

                if (FAILED(capture_->GetBuffer(&data, &frames, &flags, nullptr, nullptr)))
                {
                    failed_ = true;
                    break;
                }

                const size_t count = static_cast<size_t>(frames) * format_.Format.nChannels;
                scratch_.resize(count);

                if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0 || data == nullptr)
                {
                    std::fill(scratch_.begin(), scratch_.end(), 0.0f);
                }
                else if (isFloat_)
                {
                    const float* source = reinterpret_cast<const float*>(data);
                    std::copy(source, source + count, scratch_.begin());
                }
                else
                {
                    ConvertPcmToFloat(data, count);
                }

                capture_->ReleaseBuffer(frames);

                if (frames > 0)
                {
                    sink_(scratch_.data(), frames, format_.Format.nChannels, format_.Format.nSamplesPerSec);
                }

                if (FAILED(capture_->GetNextPacketSize(&packetFrames)))
                {
                    failed_ = true;
                    break;
                }
            }
        }

        if (avrtHandle != nullptr)
        {
            AvRevertMmThreadCharacteristics(avrtHandle);
        }

        if (uninitializeCom)
        {
            CoUninitialize();
        }
    }

    void ConvertPcmToFloat(const BYTE* data, size_t sampleCount)
    {
        const WORD bitsPerSample = format_.Format.wBitsPerSample;

        for (size_t i = 0; i < sampleCount; ++i)
        {
            switch (bitsPerSample)
            {
                case 8:
                    scratch_[i] = (static_cast<int>(data[i]) - 128) / 128.0f;
                    break;

                case 16:
                {
                    const auto* samples = reinterpret_cast<const int16_t*>(data);
                    scratch_[i] = samples[i] / 32768.0f;
                    break;
                }

                case 24:
                {
                    const size_t offset = i * 3;
                    int32_t value = static_cast<int32_t>(data[offset]) |
                        (static_cast<int32_t>(data[offset + 1]) << 8) |
                        (static_cast<int32_t>(data[offset + 2]) << 16);

                    if ((value & 0x800000) != 0)
                    {
                        value |= ~0xFFFFFF;
                    }

                    scratch_[i] = value / 8388608.0f;
                    break;
                }

                case 32:
                {
                    const auto* samples = reinterpret_cast<const int32_t*>(data);
                    scratch_[i] = samples[i] / 2147483648.0f;
                    break;
                }

                default:
                    scratch_[i] = 0.0f;
                    break;
            }
        }
    }

    EDataFlow flow_;
    bool loopback_;
    AudioSink sink_;
    std::atomic<bool> running_{false};
    std::atomic<bool> failed_{false};
    std::thread thread_;
    HANDLE event_{};
    WAVEFORMATEXTENSIBLE format_{};
    bool isFloat_{};
    bool isPcm_{};
    ComPtr<IMMDeviceEnumerator> enumerator_;
    ComPtr<IMMDevice> device_;
    ComPtr<IAudioClient> client_;
    ComPtr<IAudioCaptureClient> capture_;
    std::vector<float> scratch_;
};

// ============================================================================
// 5. Background MP3 Conversion via ffmpeg.exe
// ============================================================================

// Finds a non-colliding .wav path when MP3 conversion fails so we never
// overwrite an unrelated pre-existing .wav file.
static std::wstring BuildSafeFallbackWavPath(const std::wstring& mp3Path)
{
    const std::filesystem::path base = std::filesystem::path(mp3Path);
    const std::filesystem::path parent = base.parent_path();
    const std::wstring stem = base.stem().wstring();

    std::filesystem::path candidate = parent / (stem + L".wav");

    if (GetFileAttributesW(candidate.c_str()) == INVALID_FILE_ATTRIBUTES)
    {
        return candidate.wstring();
    }

    candidate = parent / (stem + L"_recovered.wav");

    if (GetFileAttributesW(candidate.c_str()) == INVALID_FILE_ATTRIBUTES)
    {
        return candidate.wstring();
    }

    for (int index = 2; index < 1000; ++index)
    {
        candidate = parent / (stem + L"_recovered_" + std::to_wstring(index) + L".wav");

        if (GetFileAttributesW(candidate.c_str()) == INVALID_FILE_ATTRIBUTES)
        {
            return candidate.wstring();
        }
    }

    return L"";
}

// Runs ffmpeg.exe to convert the temporary WAV into an MP3.
// Only deletes the temporary WAV if ffmpeg launched, exited with 0, and
// actually created the target MP3 file.
static bool ConvertWavToMp3(
    const std::wstring& wavPath,
    const std::wstring& mp3Path,
    int bitrateKbps,
    std::wstring& message)
{
    std::wstring command =
        L"ffmpeg.exe -y -hide_banner -loglevel error -i \"" +
        wavPath +
        L"\" -codec:a libmp3lame -b:a " + std::to_wstring(bitrateKbps) + L"k \"" +
        mp3Path +
        L"\"";

    std::vector<wchar_t> commandLine(command.begin(), command.end());
    commandLine.push_back(L'\0');

    STARTUPINFOW startupInfo{};
    startupInfo.cb = sizeof(startupInfo);
    PROCESS_INFORMATION processInfo{};

    bool launched = false;
    DWORD launchError = 0;
    DWORD exitCode = 1;

    if (CreateProcessW(
            nullptr,
            commandLine.data(),
            nullptr,
            nullptr,
            FALSE,
            CREATE_NO_WINDOW,
            nullptr,
            nullptr,
            &startupInfo,
            &processInfo))
    {
        launched = true;
        const DWORD waitResult = WaitForSingleObject(processInfo.hProcess, INFINITE);
        const bool gotExitCode = GetExitCodeProcess(processInfo.hProcess, &exitCode) != FALSE;
        CloseHandle(processInfo.hThread);
        CloseHandle(processInfo.hProcess);

        if (waitResult != WAIT_OBJECT_0 || !gotExitCode)
        {
            exitCode = 1;
        }
    }
    else
    {
        launchError = GetLastError();
    }

    const bool mp3Exists = GetFileAttributesW(mp3Path.c_str()) != INVALID_FILE_ATTRIBUTES;

    if (launched && exitCode == 0 && mp3Exists)
    {
        if (!DeleteFileW(wavPath.c_str()))
        {
            message = L"MP3 was saved, but the temporary WAV could not be deleted:\n" + wavPath;
            return true;
        }

        message = L"Saved MP3: " + mp3Path;
        return true;
    }

    std::wstring reason;

    if (!launched && launchError == ERROR_FILE_NOT_FOUND)
    {
        reason = L"ffmpeg.exe was not found. Install ffmpeg or add it to PATH.";
    }
    else if (!launched)
    {
        reason = L"ffmpeg.exe could not be started.";
    }
    else
    {
        reason = L"ffmpeg reported an error while encoding.";
        // Remove any partial MP3 so it is not mistaken for a complete file.
        DeleteFileW(mp3Path.c_str());
    }

    // Preserve the recording as a WAV file whenever MP3 conversion fails.
    const std::wstring fallbackPath = BuildSafeFallbackWavPath(mp3Path);

    if (!fallbackPath.empty() &&
        MoveFileExW(wavPath.c_str(), fallbackPath.c_str(), MOVEFILE_COPY_ALLOWED))
    {
        message = L"MP3 conversion failed. " + reason + L"\n\nYour recording was saved as WAV instead:\n" + fallbackPath;
    }
    else
    {
        message = L"MP3 conversion failed. " + reason + L"\n\nYour recording is preserved here:\n" + wavPath;
    }

    return false;
}

// ============================================================================
// 6. Recorder Coordinator, Resampler, Mixer & Reconnection Manager
// ============================================================================

class Recorder
{
public:
    ~Recorder()
    {
        Stop();
        WaitForConversion();
    }

    bool Start(RecordMode mode, const std::wstring& path, bool mp3, int bitrate)
    {
        if (recording_ || converting_)
        {
            return false;
        }

        {
            std::lock_guard<std::mutex> lock(mutex_);

            followMicrophone_ = mode == RecordMode::Microphone || mode == RecordMode::Both;
            followSystemOutput_ = mode == RecordMode::SystemAudio || mode == RecordMode::Both;
            outputPath_ = path;
            mp3_ = mp3;
            bitrateKbps_ = bitrate;
            temporaryPath_ = mp3 ? path + L".wavtmp" : path;

            micFifo_.Clear();
            systemFifo_.Clear();
            micResampler_.Reset();
            systemResampler_.Reset();
            framesWritten_ = 0;
            activeSeconds_ = 0.0;
            lastTick_ = SecondsNow();
            GetLocalTime(&recordingStartLocalTime_);
            paused_ = false;
            outputReconnectPending_ = false;
            micReconnectPending_ = false;
            writeFailed_ = false;
            lastDeviceCheckMs_ = GetTickCount64();

            if (!writer_.Open(temporaryPath_, 2, kOutputSampleRate))
            {
                return false;
            }
        }

        ClearWaveform();
        recording_ = true;

        if (followMicrophone_)
        {
            microphone_ = MakeStream(eCapture, false, true);
        }

        if (followSystemOutput_)
        {
            systemAudio_ = MakeStream(eRender, true, false);
        }

        if ((microphone_ && !microphone_->Start()) ||
            (systemAudio_ && !systemAudio_->Start()))
        {
            // Clean up without triggering MP3 conversion on an aborted start.
            AbortStart();
            return false;
        }

        QueryDefaultOutputId(currentOutputId_);
        pumpRunning_ = true;
        try
        {
            pumpThread_ = std::thread(&Recorder::PumpLoop, this);
        }
        catch (const std::system_error&)
        {
            AbortStart();
            return false;
        }

        return true;
    }

    // Called periodically on the UI thread.
    // 1) If Windows changed the default render device (e.g., speakers <->
    //    Bluetooth) or the loopback stream died, reopen loopback on the new
    //    endpoint while keeping the output file open.
    // 2) If the microphone stream died (e.g., unplugged), try reopening it.
    void CheckForDeviceChanges()
    {
        if (!recording_ || paused_)
        {
            return;
        }

        const ULONGLONG nowMs = GetTickCount64();

        if (nowMs - lastDeviceCheckMs_ < kDeviceCheckIntervalMs)
        {
            return;
        }

        lastDeviceCheckMs_ = nowMs;

        if (followSystemOutput_)
        {
            CheckSystemOutput();
        }

        if (followMicrophone_)
        {
            CheckMicrophone();
        }
    }

    void Stop()
    {
        if (!recording_)
        {
            return;
        }

        if (!writeFailed_)
        {
            // Give the capture workers time to deliver their final packets
            // before stopping them and flushing the writer's latency buffer.
            Sleep(100);
        }

        const uint32_t capturedBytes = StopCapture();

        if (mp3_ && !WriteFailed())
        {
            if (capturedBytes > 0)
            {
                StartConversion();
            }
            else
            {
                DeleteFileW(temporaryPath_.c_str());
            }
        }
    }

    bool Paused() const
    {
        return paused_;
    }

    // Returns the local start clock and elapsed recording time.
    // Paused time is excluded so the duration matches the saved audio.
    void GetRecordingTiming(SYSTEMTIME& startTime, double& elapsedSeconds)
    {
        std::lock_guard<std::mutex> lock(mutex_);
        startTime = recordingStartLocalTime_;
        elapsedSeconds = activeSeconds_;

        if (recording_ && !paused_)
        {
            elapsedSeconds += SecondsNow() - lastTick_;
        }
    }

    // The active writer is a WAV file, including the temporary file for MP3.
    bool WavLimitApproaching()
    {
        std::lock_guard<std::mutex> lock(mutex_);
        return writer_.Ready() &&
            writer_.RemainingBytesBeforeLimit() <= kWavLimitWarningBytes;
    }

    void TogglePause()
    {
        if (!recording_)
        {
            return;
        }

        std::unique_lock<std::mutex> lock(mutex_);

        if (!paused_)
        {
            // Flush everything captured before the pause, then freeze the
            // timeline.  Keep the capture streams alive so Resume is seamless.
            lock.unlock();
            Sleep(100);
            lock.lock();

            if (!recording_)
            {
                return;
            }

            PumpLocked(true);
            paused_ = true;

            micFifo_.Clear();
            systemFifo_.Clear();
            micResampler_.Reset();
            systemResampler_.Reset();
        }
        else
        {
            // Re-anchor lastTick_ to "now" without counting the paused interval.
            AdvanceClockLocked();
            paused_ = false;
        }
    }

    bool Recording() const
    {
        return recording_;
    }

    bool WriteFailed() const
    {
        return writeFailed_;
    }

    std::wstring RecordingPath() const
    {
        return temporaryPath_;
    }

    bool Converting() const
    {
        return converting_;
    }

    bool Mp3Mode() const
    {
        return mp3_;
    }

    int BitrateKbps() const
    {
        return bitrateKbps_;
    }

    // The UI may change gain during recording; the pump reads it atomically.
    void SetRecordingGainDb(int decibels)
    {
        recordingGain_.store(GainFromDecibels(decibels), std::memory_order_relaxed);
    }

    // Returns true once when a background MP3 conversion finishes.
    bool PollConversion(bool& succeeded, std::wstring& message)
    {
        if (!conversionDone_)
        {
            return false;
        }

        if (conversionThread_.joinable())
        {
            conversionThread_.join();
        }

        {
            std::lock_guard<std::mutex> lock(conversionMutex_);
            succeeded = conversionSucceeded_;
            message = conversionMessage_;
        }

        conversionDone_ = false;
        converting_ = false;
        return true;
    }

    void WaitForConversion()
    {
        if (conversionThread_.joinable())
        {
            conversionThread_.join();
        }
    }

private:
    std::unique_ptr<CaptureStream> MakeStream(EDataFlow flow, bool loopback, bool microphone)
    {
        return std::make_unique<CaptureStream>(
            flow,
            loopback,
            [this, microphone](const float* samples, size_t frames, WORD channels, DWORD sampleRate)
            {
                OnAudio(samples, frames, channels, sampleRate, microphone);
            });
    }

    static bool QueryDefaultOutputId(std::wstring& id)
    {
        ComPtr<IMMDeviceEnumerator> enumerator;
        ComPtr<IMMDevice> device;
        LPWSTR rawId = nullptr;

        if (FAILED(CoCreateInstance(
                __uuidof(MMDeviceEnumerator),
                nullptr,
                CLSCTX_ALL,
                IID_PPV_ARGS(&enumerator))))
        {
            return false;
        }

        if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) ||
            FAILED(device->GetId(&rawId)))
        {
            return false;
        }

        id = rawId;
        CoTaskMemFree(rawId);
        return true;
    }

    void CheckSystemOutput()
    {
        std::wstring newId;
        const bool haveId = QueryDefaultOutputId(newId);
        const bool streamDied = systemAudio_ && systemAudio_->Failed();

        if (!haveId)
        {
            if (streamDied)
            {
                systemAudio_->Stop();
                systemAudio_.reset();
                outputReconnectPending_ = true;
            }
            return;
        }

        if (!outputReconnectPending_ && !streamDied && newId == currentOutputId_)
        {
            return;
        }

        if (systemAudio_)
        {
            systemAudio_->Stop();
            systemAudio_.reset();
        }

        std::unique_ptr<CaptureStream> stream = MakeStream(eRender, true, false);

        if (stream->Start())
        {
            systemAudio_ = std::move(stream);
            // Commit the new endpoint ID only after Start() actually succeeds.
            currentOutputId_ = newId;
            outputReconnectPending_ = false;
        }
        else
        {
            // Device may still be transitioning (e.g. Bluetooth); retry next tick.
            outputReconnectPending_ = true;
        }
    }

    void CheckMicrophone()
    {
        const bool streamDied = microphone_ && microphone_->Failed();

        if (!micReconnectPending_ && !streamDied)
        {
            return;
        }

        if (microphone_)
        {
            microphone_->Stop();
            microphone_.reset();
        }

        std::unique_ptr<CaptureStream> stream = MakeStream(eCapture, false, true);

        if (stream->Start())
        {
            microphone_ = std::move(stream);
            micReconnectPending_ = false;
        }
        else
        {
            micReconnectPending_ = true;
        }
    }

    void AbortStart()
    {
        recording_ = false;
        paused_ = false;
        pumpRunning_ = false;

        if (microphone_)
        {
            microphone_->Stop();
            microphone_.reset();
        }

        if (systemAudio_)
        {
            systemAudio_->Stop();
            systemAudio_.reset();
        }

        {
            std::lock_guard<std::mutex> lock(mutex_);
            writer_.Close();
        }

        DeleteFileW(temporaryPath_.c_str());
        ClearWaveform();
    }

    // Stops capture + pump threads, flushes remaining audio, and closes the WAV.
    uint32_t StopCapture()
    {
        if (microphone_)
        {
            microphone_->Stop();
        }

        if (systemAudio_)
        {
            systemAudio_->Stop();
        }

        pumpRunning_ = false;

        if (pumpThread_.joinable())
        {
            pumpThread_.join();
        }

        uint32_t writtenBytes = 0;

        {
            std::lock_guard<std::mutex> lock(mutex_);
            PumpLocked(true);
            writtenBytes = writer_.DataBytes();
            writer_.Close();

            if (writer_.Failed())
            {
                writeFailed_ = true;
            }
        }

        recording_ = false;
        paused_ = false;
        microphone_.reset();
        systemAudio_.reset();
        ClearWaveform();
        return writtenBytes;
    }

    void StartConversion()
    {
        converting_ = true;
        conversionDone_ = false;

        try
        {
            conversionThread_ = std::thread(
                [this, wavPath = temporaryPath_, mp3Path = outputPath_, kbps = bitrateKbps_]()
            {
                std::wstring message;
                const bool ok = ConvertWavToMp3(wavPath, mp3Path, kbps, message);

                {
                    std::lock_guard<std::mutex> lock(conversionMutex_);
                    conversionSucceeded_ = ok;
                    conversionMessage_ = message;
                }

                conversionDone_ = true;
            });
        }
        catch (const std::system_error&)
        {
            std::lock_guard<std::mutex> lock(conversionMutex_);
            conversionSucceeded_ = false;
            conversionMessage_ = L"Could not start MP3 conversion. The WAV recording is preserved here:\n" + temporaryPath_;
            conversionDone_ = true;
            converting_ = false;
        }
    }

    // Called from each capture worker thread when a packet arrives.
    void OnAudio(const float* samples, size_t frames, WORD inputChannels, DWORD sampleRate, bool microphone)
    {
        if (!recording_ || paused_ || frames == 0 || inputChannels == 0)
        {
            return;
        }

        std::lock_guard<std::mutex> lock(mutex_);

        if (!recording_ || paused_ || !writer_.Ready())
        {
            return;
        }

        ToStereo(samples, frames, inputChannels, stereoScratch_);

        LinearResampler& resampler = microphone ? micResampler_ : systemResampler_;

        // Reconfigure if this is the first packet or an endpoint switched rates.
        if (resampler.Rate() != sampleRate)
        {
            resampler.Configure(sampleRate);
        }

        resampledScratch_.clear();
        resampler.Process(stereoScratch_, resampledScratch_);

        StereoFifo& fifo = microphone ? micFifo_ : systemFifo_;
        fifo.Push(resampledScratch_, ActiveFramesNowLocked());
    }

    void PumpLoop()
    {
        while (pumpRunning_)
        {
            Sleep(20);

            std::lock_guard<std::mutex> lock(mutex_);
            PumpLocked(false);
        }
    }

    void AdvanceClockLocked()
    {
        const double now = SecondsNow();

        if (!paused_)
        {
            activeSeconds_ += now - lastTick_;
        }

        lastTick_ = now;
    }

    uint64_t ActiveFramesNowLocked() const
    {
        double seconds = activeSeconds_;

        if (!paused_)
        {
            seconds += SecondsNow() - lastTick_;
        }

        return static_cast<uint64_t>(seconds * kOutputSampleRate);
    }

    // Writes all due output frames up to (now - 100 ms), or up to now if flush.
    void PumpLocked(bool flush)
    {
        if (!writer_.Ready() || writeFailed_)
        {
            return;
        }

        AdvanceClockLocked();

        uint64_t target = static_cast<uint64_t>(activeSeconds_ * kOutputSampleRate);

        if (!flush)
        {
            target = target > kLatencyFrames ? target - kLatencyFrames : 0;
        }

        float peak = 0.0f;
        const float recordingGain = recordingGain_.load(std::memory_order_relaxed);

        while (framesWritten_ < target)
        {
            const size_t chunk = static_cast<size_t>(std::min<uint64_t>(target - framesWritten_, 4096));
            mix_.resize(chunk * 2);

            for (size_t i = 0; i < chunk; ++i)
            {
                const uint64_t frame = framesWritten_ + i;
                float micLeft = 0.0f;
                float micRight = 0.0f;
                float systemLeft = 0.0f;
                float systemRight = 0.0f;

                micFifo_.ReadFrame(frame, micLeft, micRight);
                systemFifo_.ReadFrame(frame, systemLeft, systemRight);

                // Apply user gain to the mix, then limit peaks before 16-bit PCM.
                const float left = SoftLimit((micLeft + systemLeft) * recordingGain);
                const float right = SoftLimit((micRight + systemRight) * recordingGain);

                peak = std::max(peak, std::max(std::abs(left), std::abs(right)));
                mix_[i * 2] = ToPcm16(left);
                mix_[i * 2 + 1] = ToPcm16(right);
            }

            if (!writer_.WritePcm(mix_.data(), mix_.size()))
            {
                writeFailed_ = true;
                return;
            }

            framesWritten_ += chunk;
        }

        // One bar per 20 ms tick.  Silence or Pause pushes 0 so bars scroll to flat.
        PushWaveformBar(std::min(peak, 1.0f));
    }

    static void PushWaveformBar(float amplitude)
    {
        const size_t slot = g_waveformWriteIndex.fetch_add(1) % g_waveform.size();
        g_waveform[slot].store(amplitude, std::memory_order_relaxed);
    }

    static void ClearWaveform()
    {
        for (auto& bar : g_waveform)
        {
            bar.store(0.0f, std::memory_order_relaxed);
        }

        g_waveformWriteIndex.store(0);
    }

    std::atomic<bool> recording_{false};
    std::atomic<bool> paused_{false};
    std::mutex mutex_;
    WavWriter writer_;
    std::unique_ptr<CaptureStream> microphone_;
    std::unique_ptr<CaptureStream> systemAudio_;

    // Mixing state (protected by mutex_).
    LinearResampler micResampler_;
    LinearResampler systemResampler_;
    StereoFifo micFifo_;
    StereoFifo systemFifo_;
    std::vector<float> stereoScratch_;
    std::vector<float> resampledScratch_;
    std::vector<int16_t> mix_;
    std::atomic<float> recordingGain_{1.0f};
    uint64_t framesWritten_{};
    double activeSeconds_{};
    double lastTick_{};
    SYSTEMTIME recordingStartLocalTime_{};

    std::atomic<bool> pumpRunning_{false};
    std::atomic<bool> writeFailed_{false};
    std::thread pumpThread_;

    // Output configuration.
    std::wstring outputPath_;
    std::wstring temporaryPath_;
    bool mp3_{};
    int bitrateKbps_{192};

    // Device-following state (UI thread only).
    bool followMicrophone_{};
    bool followSystemOutput_{};
    bool outputReconnectPending_{};
    bool micReconnectPending_{};
    ULONGLONG lastDeviceCheckMs_{};
    std::wstring currentOutputId_;

    // Background MP3 conversion state.
    std::thread conversionThread_;
    std::mutex conversionMutex_;
    std::atomic<bool> converting_{false};
    std::atomic<bool> conversionDone_{false};
    bool conversionSucceeded_{};
    std::wstring conversionMessage_;
};

// ============================================================================
// 7. Waveform Visualizer & Win32 UI
// ============================================================================

static Recorder g_recorder;
static HWND g_modeCombo = nullptr;
static HWND g_formatCombo = nullptr;
static HWND g_gainCombo = nullptr;
static HWND g_statusLabel = nullptr;
static HWND g_recordButton = nullptr;
static HWND g_pauseButton = nullptr;
static HWND g_stopButton = nullptr;
static uint64_t g_lastDisplayedElapsedSecond = static_cast<uint64_t>(-1);
static bool g_wavLimitWarningShown = false;

static void SetStatus(const std::wstring& text)
{
    SetWindowTextW(g_statusLabel, text.c_str());
}

static std::wstring TwoDigits(uint64_t value)
{
    std::wstring text = std::to_wstring(value);

    if (text.size() < 2)
    {
        text.insert(text.begin(), L'0');
    }

    return text;
}

static std::wstring FormatElapsedTime(double elapsedSeconds)
{
    const uint64_t totalSeconds = static_cast<uint64_t>(std::max(0.0, elapsedSeconds));
    const uint64_t hours = totalSeconds / 3600;
    const uint64_t minutes = (totalSeconds / 60) % 60;
    const uint64_t seconds = totalSeconds % 60;

    return TwoDigits(hours) + L":" + TwoDigits(minutes) + L":" + TwoDigits(seconds);
}

static std::wstring FormatStartTime(const SYSTEMTIME& startTime)
{
    return TwoDigits(startTime.wHour) + L":" +
        TwoDigits(startTime.wMinute) + L":" +
        TwoDigits(startTime.wSecond);
}

static std::wstring RecordingStatusText()
{
    SYSTEMTIME startTime{};
    double elapsedSeconds = 0.0;
    g_recorder.GetRecordingTiming(startTime, elapsedSeconds);

    std::wstring status;

    if (g_recorder.Paused())
    {
        status = L"Paused";
    }
    else if (g_recorder.Mp3Mode())
    {
        status = L"Recording MP3 at " + std::to_wstring(g_recorder.BitrateKbps()) + L" kbps";
    }
    else
    {
        status = L"Recording WAV";
    }

    if (g_wavLimitWarningShown)
    {
        status = L"WAV nearing 4 GB limit - stop soon";
    }

    return status + L" | Started " + FormatStartTime(startTime) +
        L" | Elapsed " + FormatElapsedTime(elapsedSeconds);
}

// Keeps button and combo-box enabled states aligned with the recorder state.
static void UpdateUiControls()
{
    const bool recording = g_recorder.Recording();
    const bool converting = g_recorder.Converting();
    const bool idle = !recording && !converting;

    EnableWindow(g_recordButton, idle ? TRUE : FALSE);
    EnableWindow(g_pauseButton, recording ? TRUE : FALSE);
    EnableWindow(g_stopButton, recording ? TRUE : FALSE);
    EnableWindow(g_modeCombo, idle ? TRUE : FALSE);
    EnableWindow(g_formatCombo, idle ? TRUE : FALSE);
    EnableWindow(g_gainCombo, converting ? FALSE : TRUE);

    if (!recording)
    {
        SetWindowTextW(g_pauseButton, L"Pause");
    }
}

// Reads the selected dB preset and applies it to the next audio pump interval.
static void UpdateRecordingGainFromUi()
{
    int choice = static_cast<int>(SendMessageW(g_gainCombo, CB_GETCURSEL, 0, 0));
    const int defaultChoice = 2;
    const int lastChoice = static_cast<int>(kRecordingGainDb.size()) - 1;
    choice = choice == CB_ERR ? defaultChoice : std::clamp(choice, 0, lastChoice);
    g_recorder.SetRecordingGainDb(kRecordingGainDb[static_cast<size_t>(choice)]);
}

// Paints a scrolling double-buffered bar waveform from g_waveform.
static LRESULT CALLBACK VisualizerWindowProc(HWND window, UINT message, WPARAM wParam, LPARAM lParam)
{
    if (message == WM_ERASEBKGND)
    {
        return 1;
    }

    if (message == WM_PAINT)
    {
        PAINTSTRUCT paint{};
        HDC windowDc = BeginPaint(window, &paint);
        RECT bounds{};
        GetClientRect(window, &bounds);

        const int width = bounds.right;
        const int height = bounds.bottom;

        if (width > 0 && height > 0)
        {
            HDC dc = CreateCompatibleDC(windowDc);
            HBITMAP bitmap = CreateCompatibleBitmap(windowDc, width, height);
            HGDIOBJ oldBitmap = SelectObject(dc, bitmap);

            HBRUSH background = CreateSolidBrush(RGB(18, 23, 31));
            FillRect(dc, &bounds, background);
            DeleteObject(background);

            const int centerY = height / 2;

            // Subtle baseline so silence renders cleanly as a flat line.
            RECT centerLine{0, centerY, width, centerY + 1};
            HBRUSH lineBrush = CreateSolidBrush(RGB(42, 52, 68));
            FillRect(dc, &centerLine, lineBrush);
            DeleteObject(lineBrush);

            HBRUSH barBrush = CreateSolidBrush(RGB(115, 190, 255));
            const int barCount = static_cast<int>(kWaveformBars);
            const int slotWidth = std::max(1, width / barCount);
            const int barWidth = std::max(1, slotWidth - 2);
            const int leftMargin = std::max(0, (width - slotWidth * barCount) / 2);
            const int maxHalfHeight = std::max(1, height / 2 - 6);

            // Oldest bar sits at the next write index.
            const size_t oldest = g_waveformWriteIndex.load();

            for (int i = 0; i < barCount; ++i)
            {
                const size_t slot = (oldest + static_cast<size_t>(i)) % kWaveformBars;
                const float amplitude = std::clamp(g_waveform[slot].load(std::memory_order_relaxed), 0.0f, 1.0f);

                if (amplitude <= 0.001f)
                {
                    continue;
                }

                // Square-root curve makes quiet speech clearly visible.
                const float shaped = std::sqrt(amplitude);
                const int halfHeight = std::max(2, static_cast<int>(shaped * static_cast<float>(maxHalfHeight)));
                const int x = leftMargin + i * slotWidth + (slotWidth - barWidth) / 2;

                RECT bar{x, centerY - halfHeight, x + barWidth, centerY + halfHeight};
                FillRect(dc, &bar, barBrush);
            }

            DeleteObject(barBrush);
            BitBlt(windowDc, 0, 0, width, height, dc, 0, 0, SRCCOPY);
            SelectObject(dc, oldBitmap);
            DeleteObject(bitmap);
            DeleteDC(dc);
        }

        EndPaint(window, &paint);
        return 0;
    }

    return DefWindowProcW(window, message, wParam, lParam);
}

static void StartRecordingFromUi(HWND window)
{
    if (g_recorder.Recording() || g_recorder.Converting())
    {
        return;
    }

    int formatChoice = static_cast<int>(SendMessageW(g_formatCombo, CB_GETCURSEL, 0, 0));
    int modeChoice = static_cast<int>(SendMessageW(g_modeCombo, CB_GETCURSEL, 0, 0));

    // CB_ERR (-1) means nothing is selected; fall back to defaults.
    formatChoice = formatChoice == CB_ERR ? 0 : std::clamp(formatChoice, 0, 3);
    modeChoice = modeChoice == CB_ERR ? 0 : std::clamp(modeChoice, 0, 2);

    const bool mp3 = formatChoice != 0;
    const int bitrates[] = {192, 256, 320};
    const int bitrate = mp3 ? bitrates[formatChoice - 1] : 192;

    wchar_t path[MAX_PATH] = L"recording";
    OPENFILENAMEW dialog{};
    dialog.lStructSize = sizeof(dialog);
    dialog.hwndOwner = window;
    dialog.lpstrFilter = mp3 ? L"MP3 audio\0*.mp3\0" : L"WAV audio\0*.wav\0";
    dialog.lpstrFile = path;
    dialog.nMaxFile = MAX_PATH;
    dialog.Flags = OFN_OVERWRITEPROMPT;
    dialog.lpstrDefExt = mp3 ? L"mp3" : L"wav";

    if (!GetSaveFileNameW(&dialog))
    {
        return;
    }

    const RecordMode mode = static_cast<RecordMode>(modeChoice);

    if (g_recorder.Start(mode, path, mp3, bitrate))
    {
        g_lastDisplayedElapsedSecond = static_cast<uint64_t>(-1);
        g_wavLimitWarningShown = false;
        UpdateUiControls();
        SetStatus(RecordingStatusText());
    }
    else
    {
        MessageBoxW(window, L"Could not open the selected audio device.", L"Recorder", MB_ICONERROR);
    }
}

static void StopRecordingFromUi()
{
    if (!g_recorder.Recording())
    {
        return;
    }

    g_recorder.Stop();
    UpdateUiControls();

    if (g_recorder.WriteFailed())
    {
        SetStatus(L"Recording stopped: file write failed");
        const std::wstring message = L"The recording could not be written completely. Any audio already saved remains here:\n" +
            g_recorder.RecordingPath();
        MessageBoxW(nullptr, message.c_str(), L"Recorder", MB_ICONERROR);
        return;
    }

    if (g_recorder.Converting())
    {
        SetStatus(L"Converting to MP3...");
    }
    else
    {
        SetStatus(L"Saved WAV");
    }
}

static LRESULT CALLBACK MainWindowProc(HWND window, UINT message, WPARAM wParam, LPARAM lParam)
{
    if (message == WM_TIMER && wParam == kUiTimerId)
    {
        g_recorder.CheckForDeviceChanges();

        if (g_recorder.Recording() && !g_recorder.WriteFailed())
        {
            if (!g_wavLimitWarningShown && g_recorder.WavLimitApproaching())
            {
                g_wavLimitWarningShown = true;
                g_lastDisplayedElapsedSecond = static_cast<uint64_t>(-1);
            }

            SYSTEMTIME startTime{};
            double elapsedSeconds = 0.0;
            g_recorder.GetRecordingTiming(startTime, elapsedSeconds);
            const uint64_t elapsedWholeSeconds = static_cast<uint64_t>(elapsedSeconds);

            if (elapsedWholeSeconds != g_lastDisplayedElapsedSecond)
            {
                SetStatus(RecordingStatusText());
                g_lastDisplayedElapsedSecond = elapsedWholeSeconds;
            }
        }

        if (g_recorder.Recording() && g_recorder.WriteFailed())
        {
            const std::wstring recordingPath = g_recorder.RecordingPath();
            g_recorder.Stop();
            UpdateUiControls();
            SetStatus(L"Recording stopped: file write failed");
            const std::wstring failureMessage =
                L"The recording could not be written completely. Any audio already saved remains here:\n" +
                recordingPath;
            MessageBoxW(window, failureMessage.c_str(), L"Recorder", MB_ICONERROR);
        }

        bool succeeded = false;
        std::wstring conversionMessage;

        if (g_recorder.PollConversion(succeeded, conversionMessage))
        {
            UpdateUiControls();
            SetStatus(succeeded ? L"Saved MP3" : L"MP3 conversion failed (WAV kept)");

            const bool cleanupWarning =
                succeeded && conversionMessage.rfind(L"MP3 was saved, but", 0) == 0;

            if (!succeeded || cleanupWarning)
            {
                MessageBoxW(
                    window,
                    conversionMessage.c_str(),
                    L"Recorder",
                    MB_ICONWARNING);
            }
        }

        if (g_visualizer != nullptr)
        {
            InvalidateRect(g_visualizer, nullptr, FALSE);
        }

        return 0;
    }

    if (message == WM_COMMAND)
    {
        if (LOWORD(wParam) == kCtrlGain && HIWORD(wParam) == CBN_SELCHANGE)
        {
            UpdateRecordingGainFromUi();
            return 0;
        }

        switch (LOWORD(wParam))
        {
            case kCtrlRecord:
                StartRecordingFromUi(window);
                return 0;

            case kCtrlPause:
                if (g_recorder.Recording())
                {
                    g_recorder.TogglePause();
                    const bool paused = g_recorder.Paused();
                    SetWindowTextW(g_pauseButton, paused ? L"Resume" : L"Pause");
                    SetStatus(RecordingStatusText());
                }
                return 0;

            case kCtrlStop:
                StopRecordingFromUi();
                return 0;

            default:
                break;
        }
    }

    if (message == WM_DESTROY)
    {
        KillTimer(window, kUiTimerId);
        g_recorder.Stop();
        g_recorder.WaitForConversion();
        PostQuitMessage(0);
        return 0;
    }

    return DefWindowProcW(window, message, wParam, lParam);
}

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int show)
{
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);

    WNDCLASSW mainClass{};
    mainClass.hInstance = instance;
    mainClass.hIcon = LoadIconW(instance, MAKEINTRESOURCEW(101));
    mainClass.lpfnWndProc = MainWindowProc;
    mainClass.lpszClassName = L"OfflineRecorder";
    mainClass.hCursor = LoadCursor(nullptr, IDC_ARROW);
    mainClass.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
    RegisterClassW(&mainClass);

    WNDCLASSW visualizerClass{};
    visualizerClass.hInstance = instance;
    visualizerClass.lpfnWndProc = VisualizerWindowProc;
    visualizerClass.lpszClassName = L"RecorderVisualizer";
    visualizerClass.hCursor = LoadCursor(nullptr, IDC_ARROW);
    RegisterClassW(&visualizerClass);

    HWND window = CreateWindowW(
        mainClass.lpszClassName,
        L"Offline Audio Recorder",
        WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX,
        CW_USEDEFAULT,
        CW_USEDEFAULT,
        560,
        390,
        nullptr,
        nullptr,
        instance,
        nullptr);

    CreateWindowW(L"STATIC", L"Record source:", WS_CHILD | WS_VISIBLE, 24, 26, 110, 24, window, nullptr, instance, nullptr);
    g_modeCombo = CreateWindowW(L"COMBOBOX", L"", WS_CHILD | WS_VISIBLE | CBS_DROPDOWNLIST, 140, 22, 260, 120, window, nullptr, instance, nullptr);
    SendMessageW(g_modeCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"Microphone only"));
    SendMessageW(g_modeCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"System audio only"));
    SendMessageW(g_modeCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"Microphone + system audio"));
    SendMessageW(g_modeCombo, CB_SETCURSEL, 0, 0);

    CreateWindowW(L"STATIC", L"Output:", WS_CHILD | WS_VISIBLE, 24, 68, 110, 24, window, nullptr, instance, nullptr);
    g_formatCombo = CreateWindowW(L"COMBOBOX", L"", WS_CHILD | WS_VISIBLE | CBS_DROPDOWNLIST, 140, 64, 260, 120, window, nullptr, instance, nullptr);
    SendMessageW(g_formatCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"WAV (lossless)"));
    SendMessageW(g_formatCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"MP3 (192 kbps)"));
    SendMessageW(g_formatCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"MP3 (256 kbps)"));
    SendMessageW(g_formatCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(L"MP3 (320 kbps)"));
    SendMessageW(g_formatCombo, CB_SETCURSEL, 0, 0);

    // Keep recording level separate from Windows playback volume.
    CreateWindowW(
        L"STATIC",
        L"Record level:",
        WS_CHILD | WS_VISIBLE,
        24,
        110,
        110,
        24,
        window,
        nullptr,
        instance,
        nullptr);
    g_gainCombo = CreateWindowW(
        L"COMBOBOX",
        L"",
        WS_CHILD | WS_VISIBLE | CBS_DROPDOWNLIST,
        140,
        106,
        260,
        160,
        window,
        reinterpret_cast<HMENU>(static_cast<UINT_PTR>(kCtrlGain)),
        instance,
        nullptr);

    for (const int decibels : kRecordingGainDb)
    {
        std::wstring label = decibels > 0 ? L"+" : L"";
        label += std::to_wstring(decibels) + L" dB";

        if (decibels == 0)
        {
            label += L" (default)";
        }

        SendMessageW(g_gainCombo, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(label.c_str()));
    }

    SendMessageW(g_gainCombo, CB_SETCURSEL, 2, 0);
    UpdateRecordingGainFromUi();

    g_recordButton = CreateWindowW(L"BUTTON", L"Record", WS_CHILD | WS_VISIBLE | BS_DEFPUSHBUTTON, 420, 18, 100, 30, window, reinterpret_cast<HMENU>(static_cast<UINT_PTR>(kCtrlRecord)), instance, nullptr);
    g_pauseButton = CreateWindowW(L"BUTTON", L"Pause", WS_CHILD | WS_VISIBLE, 420, 54, 100, 30, window, reinterpret_cast<HMENU>(static_cast<UINT_PTR>(kCtrlPause)), instance, nullptr);
    g_stopButton = CreateWindowW(L"BUTTON", L"Stop", WS_CHILD | WS_VISIBLE, 420, 90, 100, 30, window, reinterpret_cast<HMENU>(static_cast<UINT_PTR>(kCtrlStop)), instance, nullptr);

    g_visualizer = CreateWindowW(
        visualizerClass.lpszClassName,
        L"",
        WS_CHILD | WS_VISIBLE | WS_BORDER,
        24,
        148,
        496,
        150,
        window,
        nullptr,
        instance,
        nullptr);
    g_statusLabel = CreateWindowW(
        L"STATIC",
        L"Ready",
        WS_CHILD | WS_VISIBLE,
        24,
        310,
        496,
        24,
        window,
        nullptr,
        instance,
        nullptr);

    UpdateUiControls();
    SetTimer(window, kUiTimerId, kUiTimerIntervalMs, nullptr);
    ShowWindow(window, show);

    MSG message{};

    while (GetMessageW(&message, nullptr, 0, 0) > 0)
    {
        TranslateMessage(&message);
        DispatchMessageW(&message);
    }

    CoUninitialize();
    return 0;
}
