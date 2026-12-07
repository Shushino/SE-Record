cmake_minimum_required(VERSION 3.20)
project(OfflineAudioRecorder LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_executable(OfflineAudioRecorder WIN32 src/main.cpp)
target_compile_definitions(OfflineAudioRecorder PRIVATE UNICODE _UNICODE NOMINMAX)
target_link_libraries(OfflineAudioRecorder PRIVATE ole32 uuid avrt mfplat mfreadwrite mfuuid winmm comdlg32)

