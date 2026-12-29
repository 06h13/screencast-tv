#!/usr/bin/env bash
# Recompile OpenSSL 1.1.1w (libcrypto statique) pour arm64-v8a et armeabi-v7a.
# Le paquet prefab de Google n'existe qu'en .so aligné sur 4 ko, refusé par
# Google Play (pages de 16 ko). Ici libcrypto est liée dans libscreencast_airplay.so.
# Usage : tools/openssl/build-openssl.sh <dossier de travail>
# Il faut : perl, le NDK 28.2 et le cmake 3.22.1 du SDK Android.
set -euo pipefail
WORK=${1:?dossier de travail}
HERE=$(cd "$(dirname "$0")" && pwd)
# cmake.exe (Windows) veut des chemins C:/... : cygpath sous Git Bash, sinon tels quels.
winpath() { command -v cygpath >/dev/null && cygpath -m "$1" || echo "$1"; }
OUT="$HERE/../../app/src/main/cpp/third_party/openssl"
SDK=${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}
NDK=$SDK/ndk/28.2.13676358
CMAKE=$SDK/cmake/3.22.1/bin
V=openssl-1.1.1w
SHA=cf3098950cb4d853ad95c0841f1f9c6d3dc102dccfcacd521d93925208b76ac8
mkdir -p "$WORK" && cd "$WORK" && WORK=$(pwd)
[ -f $V.tar.gz ] || curl -sSLO https://www.openssl.org/source/$V.tar.gz
echo "$SHA  $V.tar.gz" | sha256sum -c -
[ -d $V ] || tar xzf $V.tar.gz
# configdata.pm charge Pod::Usage, absent du perl de Git pour Windows.
mkdir -p perlstub/Pod
printf 'package Pod::Usage; sub import{} sub pod2usage{} 1;\n' > perlstub/Pod/Usage.pm
ST=$PWD/perlstub
for t in linux-aarch64:arm64-v8a linux-armv4:armeabi-v7a; do
  tgt=${t%%:*}; abi=${t##*:}
  rm -rf b-$abi && mkdir b-$abi && cd b-$abi
  PERL5LIB=$ST CC=clang perl ../$V/Configure $tgt no-shared no-asm no-tests \
    no-dso no-engine no-ui-console no-afalgeng no-comp no-async >cfg.log 2>&1 || true
  [ -f configdata.pm ] || { cat cfg.log; exit 1; }
  mkdir -p include/openssl include/crypto crypto
  for f in include/openssl/opensslconf.h include/crypto/bn_conf.h include/crypto/dso_conf.h; do
    perl -I$ST -I. -Mconfigdata ../$V/util/dofile.pl -oMakefile ../$V/$f.in > $f
  done
  perl ../$V/util/mkbuildinf.pl clang android > crypto/buildinf.h
  perl -I$ST -I. -Mconfigdata -e 'my @s; for my $o (@{$unified_info{sources}{"libcrypto"}}) { push @s, @{$unified_info{sources}{$o}} } print join("\n", sort @s),"\n"' > srcs.txt
  "$CMAKE/cmake" -S "$(winpath "$HERE")" -B build -G Ninja -DCMAKE_MAKE_PROGRAM="$(winpath "$CMAKE/ninja")" \
    -DCMAKE_TOOLCHAIN_FILE="$(winpath "$NDK/build/cmake/android.toolchain.cmake")" \
    -DANDROID_ABI=$abi -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release \
    -DOSSL_SRC="$(winpath "$WORK/$V")" -DOSSL_CFG="$(winpath "$WORK/b-$abi")" >/dev/null
  "$CMAKE/cmake" --build build | grep -v '] Building' || true
  [ -f build/libcrypto.a ] || { echo "échec $abi"; exit 1; }
  mkdir -p "$OUT/$abi/lib" "$OUT/$abi/include/openssl"
  cp build/libcrypto.a "$OUT/$abi/lib/"
  "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-debug "$OUT/$abi/lib/libcrypto.a"
  cp ../$V/include/openssl/*.h "$OUT/$abi/include/openssl/"
  cp include/openssl/opensslconf.h "$OUT/$abi/include/openssl/"
  cd ..
done
cp $V/LICENSE "$OUT/LICENSE"
echo "OK : $OUT"
