cmake_minimum_required(VERSION 3.20)
project(OfflineAudioRecorder LANGUAGES CXX RC)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_executable(OfflineAudioRecorder WIN32 src/main.cpp src/record.rc)
target_include_directories(OfflineAudioRecorder PRIVATE src)
target_compile_definitions(OfflineAudioRecorder PRIVATE UNICODE _UNICODE)
target_link_libraries(OfflineAudioRecorder PRIVATE ole32 uuid avrt winmm comdlg32 ksuser)

if(MINGW)
    target_link_options(OfflineAudioRecorder PRIVATE -municode -static)
endif()

if(MSVC)
    target_compile_options(OfflineAudioRecorder PRIVATE /W4 /WX)
elseif(CMAKE_CXX_COMPILER_ID MATCHES "GNU|Clang")
    target_compile_options(OfflineAudioRecorder PRIVATE -Wall -Wextra -Wpedantic -Werror)
endif()
