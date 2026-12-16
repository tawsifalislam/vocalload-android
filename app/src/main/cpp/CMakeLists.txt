cmake_minimum_required(VERSION 3.22.1)
project(vocalload_separation)

add_library(vocalload_sep SHARED vocalload_sep.cpp)
find_library(log_lib log)
find_library(dl_lib dl)
target_link_libraries(vocalload_sep ${log_lib} ${dl_lib})

set(LAME_DIR "${CMAKE_CURRENT_SOURCE_DIR}/lame")
add_library(mp3lame SHARED
    ${LAME_DIR}/libmp3lame/VbrTag.c
    ${LAME_DIR}/libmp3lame/bitstream.c
    ${LAME_DIR}/libmp3lame/encoder.c
    ${LAME_DIR}/libmp3lame/fft.c
    ${LAME_DIR}/libmp3lame/gain_analysis.c
    ${LAME_DIR}/libmp3lame/id3tag.c
    ${LAME_DIR}/libmp3lame/lame.c
    ${LAME_DIR}/libmp3lame/newmdct.c
    ${LAME_DIR}/libmp3lame/presets.c
    ${LAME_DIR}/libmp3lame/psymodel.c
    ${LAME_DIR}/libmp3lame/quantize.c
    ${LAME_DIR}/libmp3lame/quantize_pvt.c
    ${LAME_DIR}/libmp3lame/reservoir.c
    ${LAME_DIR}/libmp3lame/set_get.c
    ${LAME_DIR}/libmp3lame/tables.c
    ${LAME_DIR}/libmp3lame/takehiro.c
    ${LAME_DIR}/libmp3lame/util.c
    ${LAME_DIR}/libmp3lame/vbrquantize.c
    ${LAME_DIR}/libmp3lame/version.c
    ${LAME_DIR}/libmp3lame/mpglib_interface.c
)
target_include_directories(mp3lame
    PUBLIC ${LAME_DIR}/include
    PRIVATE ${LAME_DIR} ${LAME_DIR}/libmp3lame
)
target_compile_definitions(mp3lame PRIVATE HAVE_CONFIG_H=1)
target_link_libraries(mp3lame m)

add_library(vocalload_mp3 SHARED lame_jni.cpp)
target_include_directories(vocalload_mp3 PRIVATE ${LAME_DIR}/include)
target_link_libraries(vocalload_mp3 mp3lame)
