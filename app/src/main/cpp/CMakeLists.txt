# ScreenCast — moteur AirPlay libre (cœur d'UxPlay, GPLv3) compilé pour Android.
#
#   uxplay/    cœur AirPlay d'UxPlay (lib/), sans GStreamer ni Avahi
#   libplist/  lecture / écriture des plist Apple (LGPL 2.1)
#   android/   annonces via NsdManager + pont JNI vers Kotlin
#   third_party/openssl/  libcrypto 1.1.1w statique, alignée 16 ko une fois liée
#                         (refaite par tools/openssl/build-openssl.sh)
cmake_minimum_required(VERSION 3.22.1)
project(screencast_airplay C)

set(CMAKE_C_STANDARD 11)
set(OPENSSL_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/openssl/${ANDROID_ABI})
add_library(openssl_crypto STATIC IMPORTED)
set_target_properties(openssl_crypto PROPERTIES
    IMPORTED_LOCATION ${OPENSSL_DIR}/lib/libcrypto.a
    INTERFACE_INCLUDE_DIRECTORIES ${OPENSSL_DIR}/include)

# ---------------------------------------------------------------- libplist
file(GLOB PLIST_SRC ${CMAKE_CURRENT_SOURCE_DIR}/libplist/src/*.c)
add_library(plist STATIC ${PLIST_SRC}
    libplist/libcnary/node.c
    libplist/libcnary/node_list.c)
target_include_directories(plist
    PUBLIC libplist/include
    PRIVATE libplist/src libplist/libcnary/include)
target_compile_definitions(plist PRIVATE
    PACKAGE_VERSION="2.6.0"
    HAVE_STRNDUP HAVE_GMTIME_R HAVE_LOCALTIME_R HAVE_MEMMEM HAVE_STRPTIME
    HAVE_TM_TM_GMTOFF HAVE_TM_TM_ZONE HAVE_ATTRIBUTE_CONSTRUCTOR)
target_compile_options(plist PRIVATE -O2 -w)

# ---------------------------------------------------------------- cœur UxPlay
file(GLOB UXPLAY_SRC ${CMAKE_CURRENT_SOURCE_DIR}/uxplay/*.c)
file(GLOB PLAYFAIR_SRC ${CMAKE_CURRENT_SOURCE_DIR}/uxplay/playfair/*.c)
file(GLOB FAIRPLAY2_SRC ${CMAKE_CURRENT_SOURCE_DIR}/uxplay/fairplay_v2/*.c)
file(GLOB LLHTTP_SRC ${CMAKE_CURRENT_SOURCE_DIR}/uxplay/llhttp/*.c)

add_library(screencast_airplay SHARED
    ${UXPLAY_SRC}
    ${PLAYFAIR_SRC}
    ${FAIRPLAY2_SRC}
    ${LLHTTP_SRC}
    uxplay/mdnsd/dnssd_mdnsd.c      # prépare les annonces (TXT)
    android/mdnsd_android.c         # … que Kotlin publie avec NsdManager
    android/screencast_jni.c)

target_include_directories(screencast_airplay PRIVATE
    uxplay uxplay/playfair uxplay/fairplay_v2 uxplay/llhttp uxplay/mdnsd android)
target_compile_definitions(screencast_airplay PRIVATE
    STANDALONE __STDC_CONSTANT_MACROS __STDC_LIMIT_MACROS TARGET_POSIX _LINUX _REENTRANT
    NOHOLD PLIST_210 PLIST_230 OPENSSL_API_COMPAT=0x10101000L)
target_compile_options(screencast_airplay PRIVATE -O2 -Wall -Wno-unused-function -Wno-unused-variable)
target_link_libraries(screencast_airplay PRIVATE plist openssl_crypto log)
target_link_options(screencast_airplay PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
