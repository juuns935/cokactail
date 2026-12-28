cmake_minimum_required(VERSION 3.22)
project(cokachost C CXX)

set(REPO "${CMAKE_CURRENT_SOURCE_DIR}/../../../../..")
option(TAILRTC_BUILD_TESTS "Build the C tests, to run on a device" OFF)

# Mbed TLS for this ABI, with the script the other hosts use. It works in one folder of the
# source tree, and Gradle may configure several ABIs at once.
set(MBEDTLS_FOR_ABI "${CMAKE_CURRENT_BINARY_DIR}/mbedtls")
set(MBEDTLS_TOOLCHAIN "${CMAKE_CURRENT_BINARY_DIR}/mbedtls-toolchain.cmake")
file(WRITE "${MBEDTLS_TOOLCHAIN}"
    "set(ANDROID_ABI ${ANDROID_ABI})\nset(ANDROID_PLATFORM ${ANDROID_PLATFORM})\ninclude(\"${CMAKE_TOOLCHAIN_FILE}\")\n")
get_filename_component(CMAKE_FOLDER "${CMAKE_COMMAND}" DIRECTORY)
file(MAKE_DIRECTORY "${REPO}/tailrtc/.deps")
file(LOCK "${REPO}/tailrtc/.deps/lock" GUARD FILE TIMEOUT 600)
execute_process(
    COMMAND "${CMAKE_COMMAND}" -E env
        "PATH=${CMAKE_FOLDER}:$ENV{PATH}"
        "CMAKE_GENERATOR=${CMAKE_GENERATOR}"
        "CMAKE_TOOLCHAIN_FILE=${MBEDTLS_TOOLCHAIN}"
        "ARCH=${ANDROID_ABI}"
        TAILRTC_TARGET_SYSTEM=Android
        "TAILRTC_MBEDTLS_PREFIX=${MBEDTLS_FOR_ABI}"
        bash "${REPO}/tailrtc/scripts/build_mbedtls_min.sh"
    RESULT_VARIABLE MBEDTLS_RESULT
    OUTPUT_VARIABLE MBEDTLS_OUTPUT
    ERROR_VARIABLE MBEDTLS_OUTPUT
)
if(NOT MBEDTLS_RESULT EQUAL 0)
    message(FATAL_ERROR "Mbed TLS was not built:\n${MBEDTLS_OUTPUT}")
endif()
file(LOCK "${REPO}/tailrtc/.deps/lock" RELEASE)

# It lies outside the NDK, where the toolchain does not look by itself.
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE BOTH)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY BOTH)
set(ENV{TAILRTC_MBEDTLS_PREFIX} "${MBEDTLS_FOR_ABI}")
add_subdirectory("${REPO}/tailrtc" tailrtc)
add_subdirectory("${REPO}/shared/auth" auth)

add_library(cokachost SHARED jni.cpp "${REPO}/shared/TailOpus.c")
set_target_properties(cokachost PROPERTIES CXX_STANDARD 20 CXX_STANDARD_REQUIRED ON CXX_EXTENSIONS OFF C_STANDARD 11)
target_compile_options(cokachost PRIVATE $<$<COMPILE_LANGUAGE:CXX>:-Wall -Wextra -Werror>)
# CaptureFit.h: how large a picture the viewer's decoder takes.
target_include_directories(cokachost PRIVATE "${REPO}/shared" "${REPO}/windows/host/media")
target_link_libraries(cokachost PRIVATE tailrtc password_auth)

if(TAILRTC_BUILD_TESTS)
    add_executable(test_password_auth "${REPO}/tests/password_auth.c")
    target_link_libraries(test_password_auth PRIVATE password_auth)
endif()
