# Compile libcrypto (OpenSSL 1.1.1w) en bibliothèque statique pour Android.
# Appelé par build-openssl.sh : OSSL_SRC = sources OpenSSL, OSSL_CFG = dossier
# configuré (configdata.pm, en-têtes générés, srcs.txt).
cmake_minimum_required(VERSION 3.18)
project(openssl_crypto C)

file(STRINGS "${OSSL_CFG}/srcs.txt" OSSL_SOURCES)
list(TRANSFORM OSSL_SOURCES REPLACE "^\\.\\./openssl-1\\.1\\.1w" "${OSSL_SRC}")

add_library(crypto STATIC ${OSSL_SOURCES})
target_include_directories(crypto PRIVATE
  "${OSSL_CFG}" "${OSSL_CFG}/include" "${OSSL_CFG}/crypto"
  "${OSSL_SRC}" "${OSSL_SRC}/include" "${OSSL_SRC}/crypto"
  "${OSSL_SRC}/crypto/ec/curve448" "${OSSL_SRC}/crypto/ec/curve448/arch_32"
  "${OSSL_SRC}/crypto/modes")
target_compile_definitions(crypto PRIVATE
  NDEBUG OPENSSL_PIC OPENSSL_USE_NODELETE
  OPENSSLDIR="/system/etc/security" ENGINESDIR="/dev/null")
target_compile_options(crypto PRIVATE
  -O2 -fPIC -ffunction-sections -fdata-sections -fvisibility=hidden
  -Wno-everything)
