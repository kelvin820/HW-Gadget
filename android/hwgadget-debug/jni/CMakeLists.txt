# The board's audio codecs for the app: SBC (offline clips) and LC3 at 16 or 24 kHz, from ../../../xplat,
# the same C the PC tool (esp32/tools/mg_ble_client.py) builds.
cmake_minimum_required(VERSION 3.22)
project(mgcodec C)

set(XPLAT ${CMAKE_CURRENT_SOURCE_DIR}/../../../xplat)
set(LC3_SRCS attdet.c bits.c bwdet.c energy.c lc3.c ltpf.c mdct.c plc.c sns.c spec.c tables.c tns.c)
list(TRANSFORM LC3_SRCS PREPEND ${XPLAT}/liblc3/src/)

add_library(mgcodec SHARED mgcodec.c ${XPLAT}/libsbc/src/sbc.c ${XPLAT}/libsbc/src/bits.c ${LC3_SRCS})
target_include_directories(mgcodec PRIVATE
    ${XPLAT}/libsbc/include ${XPLAT}/libsbc/src ${XPLAT}/liblc3/include ${XPLAT}/liblc3/src)
target_compile_definitions(mgcodec PRIVATE LC3_ENC_LTPF=0 LC3_PLUS=0 LC3_PLUS_HR=0)
target_compile_options(mgcodec PRIVATE -O2 -w)
target_link_libraries(mgcodec m)
