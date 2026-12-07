#!/bin/bash
# Builds OpenSSL's libcrypto.a for each Android ABI into third_party/out/<abi>/openssl.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/env.sh
SRC=$PWD/third_party/openssl
for abi in $ABIS; do
  out=$PWD/third_party/out/$abi/openssl
  [ -f "$out/lib/libcrypto.a" ] && { echo "$abi: OpenSSL already built"; continue; }
  b=$PWD/build/openssl-$abi && rm -rf "$b" && mkdir -p "$b"
  (cd "$b" && PATH=$TC:$PATH "$SRC/Configure" "$(ossl_target $abi)" -D__ANDROID_API__=24 \
      no-shared no-tests no-apps no-docs no-ui-console no-engine no-dso --prefix="$out" >/dev/null \
    && PATH=$TC:$PATH make -j"$(jobs)" build_libs >/dev/null && make install_dev >/dev/null 2>&1)
  echo "$abi: OK $out/lib/libcrypto.a"
done
