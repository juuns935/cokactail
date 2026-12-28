# The NDK's own toolchain file, with the choices that tailrtc and Mbed TLS cannot pass themselves.
set(ANDROID_ABI arm64-v8a)
set(ANDROID_PLATFORM android-33)
# Mbed TLS is built into the source tree, outside the NDK.
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE BOTH)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY BOTH)
include("$ENV{ANDROID_NDK_LATEST_HOME}/build/cmake/android.toolchain.cmake")
