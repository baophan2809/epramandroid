cmake_minimum_required(VERSION 3.22.1)
project(ramfill C)

set(CMAKE_C_STANDARD 11)

add_library(ramfill SHARED ramfill.c ramfill_jni.c)

# The fill loop is the hot path, so optimise it in every build type (debug builds default to -O0).
target_compile_options(ramfill PRIVATE -O2 -Wall -Wextra)

# 64-bit atomics on the 32-bit ABIs can fall back to libatomic.
target_link_libraries(ramfill PRIVATE atomic)

# Keep the library loadable on devices that use 16 KB pages.
target_link_options(ramfill PRIVATE "-Wl,-z,max-page-size=16384")
