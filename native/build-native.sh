#!/bin/bash
# Cross-compiles the receiver core (UxPlay lib + libplist + ALAC + JNI glue) into
# app/libs/<abi>/libairplay.so for each ABI in $ABIS (default: armeabi-v7a arm64-v8a).
# Needs scripts/fetch-deps.sh and scripts/build-openssl.sh to have run.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/env.sh
API=26
T=third_party
UX=$T/UxPlay/lib
[ -d "$UX" ] || { echo "Run scripts/fetch-deps.sh first" >&2; exit 1; }

DEFS="-DSTANDALONE -DTARGET_POSIX -D_LINUX -DNOHOLD -DPLIST_210 -DPLIST_230 -DHAVE_CONFIG_H
      -DOPENSSL_API_COMPAT=0x10101000L -D_REENTRANT -D__STDC_CONSTANT_MACROS -D__STDC_LIMIT_MACROS"
SRCS=$(ls $UX/*.c $UX/playfair/*.c $UX/fairplay_v2/*.c $UX/llhttp/*.c $UX/mdnsd/*.c \
          $T/libplist/libcnary/*.c \
          $T/libplist/src/{base64,common,bplist,bytearray,hashtable,jplist,jsmn,oplist,plist,ptrarray,time64,xplist,out-default,out-plutil,out-limd}.c \
          $T/alac/codec/{ALACBitUtilities,EndianPortable,ag_dec,dp_dec,matrix_dec}.c native/*.c)
CXXSRCS="$T/alac/codec/ALACDecoder.cpp native/alac_glue.cpp"

for abi in $ABIS; do
  CC="$TC/$(triple $abi)$API-clang"
  CXX="$TC/$(triple $abi)$API-clang++"
  SSL=$T/out/$abi/openssl
  [ -f "$SSL/lib/libcrypto.a" ] || { echo "Run scripts/build-openssl.sh first ($abi)" >&2; exit 1; }
  INC="-I$UX -I$UX/playfair -I$UX/fairplay_v2 -I$UX/llhttp -I$UX/mdnsd -I$T/libplist/include -I$T/libplist/src
       -I$T/libplist/libcnary/include -Inative/plistcfg -I$SSL/include -I$T/alac/codec"
  CFLAGS="-O2 -fPIC -fvisibility=hidden -w $DEFS $INC"
  OBJ=build/native/$abi
  LIB=app/libs/$abi/libairplay.so
  mkdir -p "$OBJ" "app/libs/$abi"

  objs=()
  for f in $SRCS; do
    o=$OBJ/$(echo "$f" | tr '/' '_').o
    extra=""
    # Android's gethostname() is always "localhost": give mDNS a real, unique host name
    case "$f" in *dnssd_mdnsd.c) extra="-Dgethostname=airplay_gethostname";; esac
    if [ ! -f "$o" ] || [ "$f" -nt "$o" ] || [ "$0" -nt "$o" ]; then "$CC" $CFLAGS $extra -std=gnu11 -c "$f" -o "$o"; fi
    objs+=("$o")
  done
  for f in $CXXSRCS; do
    o=$OBJ/$(echo "$f" | tr '/' '_').o
    if [ ! -f "$o" ] || [ "$f" -nt "$o" ]; then "$CXX" $CFLAGS -std=c++17 -c "$f" -o "$o"; fi
    objs+=("$o")
  done
  "$CXX" -shared -o "$LIB" "${objs[@]}" "$SSL/lib/libcrypto.a" \
    -static-libstdc++ -llog -landroid -lmediandk -laaudio -Wl,--gc-sections -Wl,-z,max-page-size=16384
  "$TC/llvm-strip" --strip-unneeded "$LIB"
  echo "OK: $LIB ($(du -h "$LIB" | cut -f1))"
done
