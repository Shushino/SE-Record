#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <commdlg.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <functiondiscoverykeys_devpkey.h>
#include <ksmedia.h>
#include <avrt.h>
#include <mfapi.h>
#include <mmreg.h>
#include <wrl/client.h>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include <algorithm>
#include <filesystem>
#include <array>

using Microsoft::WRL::ComPtr;

static std::array<float, 256> g_wave{};
static std::atomic<size_t> g_waveIndex{0};
static HWND g_visual = nullptr;

enum class RecordMode { Mic, System, Both };

static void SafeRelease(IUnknown* p) { if (p) p->Release(); }

class WavWriter {
public:
    bool Open(const std::wstring& path, WORD channels, DWORD rate) {
        file_.open(std::filesystem::path(path), std::ios::binary | std::ios::trunc);
        if (!file_) return false;
        channels_ = channels; rate_ = rate; dataBytes_ = 0;
        Write("RIFF", 4); WriteU32(0); Write("WAVEfmt ", 8); WriteU32(16);
        WriteU16(1); WriteU16(channels_); WriteU32(rate_);
        WriteU32(rate_ * channels_ * 2); WriteU16(channels_ * 2); WriteU16(16);
        Write("data", 4); WriteU32(0); return true;
    }
    void WritePcm(const int16_t* data, size_t samples) {
        if (!file_ || samples == 0) return;
        file_.write(reinterpret_cast<const char*>(data), samples * sizeof(int16_t));
        dataBytes_ += static_cast<uint32_t>(samples * sizeof(int16_t));
    }
    void Close() {
        if (!file_) return;
        file_.seekp(4); WriteU32(36 + dataBytes_);
        file_.seekp(40); WriteU32(dataBytes_); file_.close();
    }
    bool Ready() const { return file_.is_open(); }
private:
    void Write(const char* p, size_t n) { file_.write(p, n); }
    void WriteU16(uint16_t v) { file_.write(reinterpret_cast<const char*>(&v), 2); }
    void WriteU32(uint32_t v) { file_.write(reinterpret_cast<const char*>(&v), 4); }
    std::ofstream file_; WORD channels_{}; DWORD rate_{}; uint32_t dataBytes_{};
};

class CaptureStream {
public:
    CaptureStream(EDataFlow flow, bool loopback, std::function<void(const float*, size_t, DWORD)> sink)
        : flow_(flow), loopback_(loopback), sink_(std::move(sink)) {}
    ~CaptureStream() { Stop(); }

    bool Start() {
        if (running_) return true;
        if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                    IID_PPV_ARGS(&enumerator_)))) return false;
        auto hr = enumerator_->GetDefaultAudioEndpoint(flow_, eConsole, &device_);
        if (FAILED(hr)) return false;
        if (FAILED(device_->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, &client_))) return false;
        WAVEFORMATEX* mix = nullptr;
        if (FAILED(client_->GetMixFormat(&mix))) return false;
        format_ = *mix; CoTaskMemFree(mix);
        DWORD flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK;
        if (loopback_) flags |= AUDCLNT_STREAMFLAGS_LOOPBACK;
        if (FAILED(client_->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, 0, 0, &format_, nullptr))) return false;
        if (FAILED(client_->GetService(IID_PPV_ARGS(&capture_)))) return false;
        event_ = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!event_ || FAILED(client_->SetEventHandle(event_))) return false;
        if (FAILED(client_->Start())) return false;
        running_ = true; thread_ = std::thread(&CaptureStream::Run, this); return true;
    }
    void Stop() {
        running_ = false; if (event_) SetEvent(event_);
        if (thread_.joinable()) thread_.join();
        if (client_) client_->Stop();
        if (event_) { CloseHandle(event_); event_ = nullptr; }
        capture_.Reset(); client_.Reset(); device_.Reset(); enumerator_.Reset();
    }
    DWORD Rate() const { return format_.nSamplesPerSec; }
    WORD Channels() const { return format_.nChannels; }
private:
    void Run() {
        DWORD task = 0; HANDLE avrt = AvSetMmThreadCharacteristicsW(L"Pro Audio", &task);
        while (running_) {
            if (WaitForSingleObject(event_, 500) != WAIT_OBJECT_0) continue;
            UINT32 packet = 0;
            if (FAILED(capture_->GetNextPacketSize(&packet))) break;
            while (packet && running_) {
                BYTE* data = nullptr; UINT32 frames = 0; DWORD flags = 0;
                if (FAILED(capture_->GetBuffer(&data, &frames, &flags, nullptr, nullptr))) break;
                const size_t count = static_cast<size_t>(frames) * format_.nChannels;
                scratch_.resize(count);
                if (flags & AUDCLNT_BUFFERFLAGS_SILENT) std::fill(scratch_.begin(), scratch_.end(), 0.0f);
                else if (format_.wFormatTag == WAVE_FORMAT_IEEE_FLOAT) {
                    const float* f = reinterpret_cast<const float*>(data); std::copy(f, f + count, scratch_.begin());
                } else {
                    const int16_t* s = reinterpret_cast<const int16_t*>(data);
                    for (size_t i = 0; i < count; ++i) scratch_[i] = s[i] / 32768.0f;
                }
                capture_->ReleaseBuffer(frames); sink_(scratch_.data(), frames, format_.nSamplesPerSec);
                if (FAILED(capture_->GetNextPacketSize(&packet))) break;
            }
        }
        if (avrt) AvRevertMmThreadCharacteristics(avrt);
    }
    EDataFlow flow_; bool loopback_; std::function<void(const float*, size_t, DWORD)> sink_;
    std::atomic<bool> running_{false}; std::thread thread_; HANDLE event_{}; WAVEFORMATEX format_{};
    ComPtr<IMMDeviceEnumerator> enumerator_; ComPtr<IMMDevice> device_; ComPtr<IAudioClient> client_; ComPtr<IAudioCaptureClient> capture_;
    std::vector<float> scratch_;
};

class Recorder {
public:
    bool Start(RecordMode mode, const std::wstring& path) {
        std::lock_guard lock(mu_); if (recording_) return false; mode_ = mode;
        pendingMic_.clear(); pendingSys_.clear();
        sourceCount_ = mode == RecordMode::Both ? 2 : 1;
        writer_.Open(path, 2, 48000);
        if (mode == RecordMode::Mic || mode == RecordMode::Both) mic_ = std::make_unique<CaptureStream>(eCapture, false, [this](auto* d, auto n, auto r){ OnMic(d,n,r); });
        if (mode == RecordMode::System || mode == RecordMode::Both) sys_ = std::make_unique<CaptureStream>(eRender, true, [this](auto* d, auto n, auto r){ OnSystem(d,n,r); });
        if (mic_ && !mic_->Start()) { StopLocked(); return false; }
        if (sys_ && !sys_->Start()) { StopLocked(); return false; }
        recording_ = true; return true;
    }
    void Stop() { StopLocked(); }
    bool Recording() const { return recording_; }
private:
    void StopLocked() { recording_ = false; if (mic_) mic_->Stop(); if (sys_) sys_->Stop(); mic_.reset(); sys_.reset(); writer_.Close(); }
    void OnMic(const float* d, size_t frames, DWORD rate) { MixInto(d, frames, rate, true); }
    void OnSystem(const float* d, size_t frames, DWORD rate) { MixInto(d, frames, rate, false); }
    void MixInto(const float* d, size_t frames, DWORD rate, bool mic) {
        if (!recording_) return;
        std::lock_guard lock(mu_); if (!writer_.Ready()) return;
        const size_t inCh = mic_ && mic_->Channels() ? mic_->Channels() : 2;
        std::vector<float> stereo(frames * 2);
        for (size_t i = 0; i < frames; ++i) {
            float sample = d[i * inCh]; if (inCh > 1) sample = (sample + d[i * inCh + 1]) * 0.5f;
            g_wave[g_waveIndex.fetch_add(1) % g_wave.size()] = sample;
            stereo[i*2] = sample; stereo[i*2+1] = sample;
        }
        if (mode_ != RecordMode::Both) {
            mix_.resize(stereo.size());
            for (size_t i = 0; i < stereo.size(); ++i) mix_[i] = static_cast<int16_t>(std::clamp(stereo[i], -1.0f, 1.0f) * 32767.0f);
            writer_.WritePcm(mix_.data(), mix_.size());
            return;
        }
        auto& pending = mic ? pendingMic_ : pendingSys_;
        pending.insert(pending.end(), stereo.begin(), stereo.end());
        const size_t framesReady = std::min(pendingMic_.size(), pendingSys_.size()) / 2;
        if (!framesReady) return;
        mix_.resize(framesReady * 2);
        for (size_t i = 0; i < framesReady * 2; ++i) {
            const float v = (pendingMic_[i] + pendingSys_[i]) * 0.5f;
            mix_[i] = static_cast<int16_t>(std::clamp(v, -1.0f, 1.0f) * 32767.0f);
        }
        writer_.WritePcm(mix_.data(), mix_.size());
        pendingMic_.erase(pendingMic_.begin(), pendingMic_.begin() + framesReady * 2);
        pendingSys_.erase(pendingSys_.begin(), pendingSys_.begin() + framesReady * 2);
    }
    RecordMode mode_{}; int sourceCount_{}; mutable std::mutex mu_; std::atomic<bool> recording_{false};
    WavWriter writer_; std::unique_ptr<CaptureStream> mic_, sys_; std::vector<int16_t> mix_;
    std::vector<float> pendingMic_, pendingSys_;
};

static Recorder g_recorder; static HWND g_mode, g_format, g_status, g_recordButton;
static void SetStatus(const std::wstring& s) { SetWindowTextW(g_status, s.c_str()); }
static LRESULT CALLBACK VisualProc(HWND h, UINT m, WPARAM, LPARAM) {
    if (m == WM_PAINT) {
        PAINTSTRUCT ps{}; HDC dc = BeginPaint(h, &ps); RECT r{}; GetClientRect(h, &r);
        HBRUSH bg = CreateSolidBrush(RGB(18, 23, 31)); FillRect(dc, &r, bg); DeleteObject(bg);
        HPEN pen = CreatePen(PS_SOLID, 2, RGB(60, 210, 160)); HGDIOBJ old = SelectObject(dc, pen);
        POINT pts[256]; size_t end = g_waveIndex.load();
        for (int i = 0; i < 256; ++i) { float v = g_wave[(end + i) % 256]; pts[i] = {i * r.right / 255, r.bottom / 2 - (LONG)(v * (r.bottom / 2 - 8))}; }
        Polyline(dc, pts, 256); SelectObject(dc, old); DeleteObject(pen); EndPaint(h, &ps); return 0;
    }
    return DefWindowProcW(h, m, 0, 0);
}
static LRESULT CALLBACK WndProc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (m == WM_TIMER) { if (g_visual) InvalidateRect(g_visual, nullptr, FALSE); return 0; }
    if (m == WM_COMMAND && LOWORD(w) == 2) {
        if (!g_recorder.Recording()) {
            if (SendMessageW(g_format, CB_GETCURSEL, 0, 0) == 1) { MessageBoxW(h, L"MP3 export is the next encoder integration. WAV is the working format in this build.", L"Output format", MB_ICONINFORMATION); return 0; }
            wchar_t path[MAX_PATH] = L"recording.wav";
            OPENFILENAMEW ofn{sizeof(ofn)}; ofn.hwndOwner=h; ofn.lpstrFilter=L"WAV audio\0*.wav\0"; ofn.lpstrFile=path; ofn.nMaxFile=MAX_PATH; ofn.Flags=OFN_OVERWRITEPROMPT;
            if (!GetSaveFileNameW(&ofn)) return 0;
            RecordMode mode = static_cast<RecordMode>(SendMessageW(g_mode, CB_GETCURSEL, 0, 0));
            if (g_recorder.Start(mode, path)) { SetWindowTextW((HWND)l, L"Stop"); SetStatus(L"Recording"); }
            else MessageBoxW(h, L"Could not open the selected audio device.", L"Recorder", MB_ICONERROR);
        } else { g_recorder.Stop(); SetWindowTextW((HWND)l, L"Record"); SetStatus(L"Ready"); }
        return 0;
    }
    if (m == WM_DESTROY) { KillTimer(h, 1); g_recorder.Stop(); PostQuitMessage(0); return 0; }
    return DefWindowProcW(h,m,w,l);
}

int WINAPI wWinMain(HINSTANCE inst, HINSTANCE, PWSTR, int show) {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED); MFStartup(MF_VERSION);
    WNDCLASSW wc{}; wc.hInstance=inst; wc.lpfnWndProc=WndProc; wc.lpszClassName=L"OfflineRecorder"; wc.hCursor=LoadCursor(nullptr, IDC_ARROW); RegisterClassW(&wc);
    WNDCLASSW vc{}; vc.hInstance=inst; vc.lpfnWndProc=VisualProc; vc.lpszClassName=L"RecorderVisual"; vc.hCursor=LoadCursor(nullptr, IDC_ARROW); RegisterClassW(&vc);
    HWND h=CreateWindowW(wc.lpszClassName,L"Offline Audio Recorder",WS_OVERLAPPED|WS_CAPTION|WS_SYSMENU|WS_MINIMIZEBOX,CW_USEDEFAULT,CW_USEDEFAULT,560,360,nullptr,nullptr,inst,nullptr);
    CreateWindowW(L"STATIC",L"Record source:",WS_CHILD|WS_VISIBLE,24,24,110,24,h,nullptr,inst,nullptr);
    g_mode=CreateWindowW(L"COMBOBOX",L"",WS_CHILD|WS_VISIBLE|CBS_DROPDOWNLIST,140,20,260,120,h,nullptr,inst,nullptr);
    SendMessageW(g_mode,CB_ADDSTRING,0,(LPARAM)L"Microphone only"); SendMessageW(g_mode,CB_ADDSTRING,0,(LPARAM)L"System audio only"); SendMessageW(g_mode,CB_ADDSTRING,0,(LPARAM)L"Microphone + system audio"); SendMessageW(g_mode,CB_SETCURSEL,0,0);
    CreateWindowW(L"STATIC",L"Output:",WS_CHILD|WS_VISIBLE,24,70,110,24,h,nullptr,inst,nullptr);
    g_format=CreateWindowW(L"COMBOBOX",L"",WS_CHILD|WS_VISIBLE|CBS_DROPDOWNLIST,140,66,260,120,h,nullptr,inst,nullptr);
    SendMessageW(g_format,CB_ADDSTRING,0,(LPARAM)L"WAV (lossless)"); SendMessageW(g_format,CB_ADDSTRING,0,(LPARAM)L"MP3 (coming soon)"); SendMessageW(g_format,CB_SETCURSEL,0,0);
    g_recordButton=CreateWindowW(L"BUTTON",L"Record",WS_CHILD|WS_VISIBLE|BS_DEFPUSHBUTTON,420,20,100,34,h,(HMENU)2,inst,nullptr);
    g_visual=CreateWindowW(vc.lpszClassName,L"",WS_CHILD|WS_VISIBLE|WS_BORDER,24,115,496,150,h,nullptr,inst,nullptr);
    g_status=CreateWindowW(L"STATIC",L"Ready",WS_CHILD|WS_VISIBLE,24,285,496,24,h,nullptr,inst,nullptr);
    SetTimer(h, 1, 33, nullptr); ShowWindow(h,show); MSG msg; while(GetMessageW(&msg,nullptr,0,0)>0){TranslateMessage(&msg);DispatchMessageW(&msg);} MFShutdown(); CoUninitialize(); return 0;
}
