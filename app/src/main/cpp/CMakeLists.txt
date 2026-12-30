# SPDX-License-Identifier: GPL-3.0-only
cmake_minimum_required(VERSION 3.22.1)
project(origindroid LANGUAGES C CXX)
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "Only native ARM64 builds are supported")
endif()
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_compile_definitions(_FILE_OFFSET_BITS=64 VINE_HOST_ARM64=1)
add_link_options(-Wl,-z,max-page-size=16384 -Wl,--gc-sections)
add_compile_options(-ffunction-sections -fdata-sections -fstack-protector-strong)

get_filename_component(UP "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/wayondroid" ABSOLUTE)
set(V "${UP}/app/src/main/cpp")
if(NOT EXISTS "${V}/rootless/rootless_instance.cpp")
    message(FATAL_ERROR "Run bash scripts/prepare-engine.sh first")
endif()
include_directories("${V}" "${UP}/tawcroot/include")
add_library(probe SHARED probe.cpp)
add_library(origin_display SHARED screen.cpp
    ${V}/display/display_bridge.cpp ${V}/display/gpu_presenter.cpp
    ${V}/display/vinefb_reader.cpp ${V}/display/pixel_convert.cpp)
target_link_libraries(origin_display PRIVATE log android nativewindow dl)

# Deliberate source allowlist. No legacy helper server, namespace manager or CPU translator.
add_executable(origin_engine engine.cpp ${V}/utils/vine_utils.cpp
    ${V}/rootless/ext4_extract.c ${V}/rootless/rootless_instance.cpp ${V}/rootless/rootless_prep.cpp)
target_link_libraries(origin_engine PRIVATE log z)
add_executable(vine_wl ${V}/display/wayland/vine_wl_main.cpp
    ${V}/display/wayland/wl_server.cpp ${V}/display/wayland/vinefb_sink.cpp
    ${V}/display/wayland/input_lines.cpp)
target_include_directories(vine_wl PRIVATE ${UP}/rom/hwc)
add_executable(vine_lmkd ${V}/rootless/vine_lmkd.c)
target_link_options(vine_lmkd PRIVATE -static)
add_executable(vine_pulse ${V}/audio/pulse/vine_pulse_main.cpp
    ${V}/audio/pulse/pa_server.cpp ${V}/audio/pulse/pa_wire.cpp ${V}/audio/pulse/aaudio_backend.cpp)
target_link_libraries(vine_pulse PRIVATE aaudio)
add_library(vine_vold_shim SHARED ${V}/rootless/vold_fuse_shim.c)
target_compile_options(vine_vold_shim PRIVATE -fvisibility=hidden)
target_link_libraries(vine_vold_shim PRIVATE dl)
foreach(tool origin_engine vine_wl vine_pulse vine_lmkd)
    if(NOT tool STREQUAL "vine_lmkd")
        target_link_options(${tool} PRIVATE -pie -static-libstdc++)
    endif()
    set_target_properties(${tool} PROPERTIES PREFIX "lib" SUFFIX ".so"
        RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
endforeach()

# The pinned engine replaces gralloc.default even with software rendering.
add_library(vine_gralloc SHARED ${V}/rootless/gralloc_shim.c ${V}/rootless/gralloc_gpu.c)
target_compile_options(vine_gralloc PRIVATE -fvisibility=hidden)
target_link_libraries(vine_gralloc PRIVATE dl)

# Limit Zstandard use to the Android app, outside the guest.
get_filename_component(ZSTD "${UP}/../zstd/lib" ABSOLUTE)
file(GLOB DECODER "${ZSTD}/common/*.c" "${ZSTD}/decompress/*.c")
add_library(ota_zstd SHARED ota_zstd.c ${DECODER})
target_include_directories(ota_zstd PRIVATE "${ZSTD}")
target_compile_definitions(ota_zstd PRIVATE ZSTD_DISABLE_ASM=1 ZSTD_LEGACY_SUPPORT=0)
target_compile_options(ota_zstd PRIVATE -fvisibility=hidden)

# No mount helpers, image writers, device openers, or kernel interfaces.
get_filename_component(ERO "${UP}/../erofs" ABSOLUTE)
get_filename_component(LZ4 "${UP}/../lz4/lib" ABSOLUTE)
add_library(origin_erofs SHARED erofs/reader.c
    ${ERO}/lib/data.c ${ERO}/lib/namei.c ${ERO}/lib/zmap.c ${ERO}/lib/decompress.c
    ${LZ4}/lz4.c ${DECODER})
target_include_directories(origin_erofs BEFORE PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/erofs" "${ERO}/include" "${LZ4}" "${ZSTD}")
target_compile_definitions(origin_erofs PRIVATE NDEBUG _GNU_SOURCE HAVE_CONFIG_H
    ZSTD_DISABLE_ASM=1 ZSTD_LEGACY_SUPPORT=0)
target_compile_options(origin_erofs PRIVATE -fvisibility=hidden)
target_link_libraries(origin_erofs PRIVATE z)
