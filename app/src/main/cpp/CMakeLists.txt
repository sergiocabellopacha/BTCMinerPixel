cmake_minimum_required(VERSION 3.22.1)
project(miner C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(miner SHARED
    sha256_portable.c
    sha256_arm.c
    miner.cpp
    jni_bridge.cpp)

# target_compile_options va despues de CMAKE_*_FLAGS_<CONFIG>, asi -O3 gana tambien en debug.
target_compile_options(miner PRIVATE -O3 -DNDEBUG -Wall)

# Solo este fichero usa las instrucciones SHA2 de ARMv8; el resto debe poder ejecutarse en cualquier CPU.
# En otras ABIs sha256_arm.c compila a stubs que delegan en la version portable.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set_source_files_properties(sha256_arm.c PROPERTIES COMPILE_FLAGS "-march=armv8-a+crypto")
endif()

# Paginas de 16 KB (Android 15+).
target_link_options(miner PRIVATE -Wl,-z,max-page-size=16384)

find_library(log-lib log)
target_link_libraries(miner ${log-lib})
