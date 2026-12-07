#!/bin/bash
# Downloads the third-party sources into third_party/, at the versions this project is tested with.
set -euo pipefail
cd "$(dirname "$0")/../third_party"
get() {  # name url commit
  if [ -d "$1/.git" ]; then echo "$1: already there"; return; fi
  git init -q "$1" && git -C "$1" remote add origin "$2"
  git -C "$1" fetch -q --depth 1 origin "$3" && git -C "$1" checkout -q FETCH_HEAD
  echo "$1: $3"
}
get UxPlay   https://github.com/FDH2/UxPlay.git               dcbeb072d537521037d9a3f99e9ce00cf0a93b71  # 1.74
get libplist https://github.com/libimobiledevice/libplist.git 678b1a34693b86ae1787fa470dcb7203ffd0ef3f  # 2.8.1
get alac     https://github.com/macosforge/alac.git           c38887c5c5e64a4b31108733bd79ca9b2496d987
get openssl  https://github.com/openssl/openssl.git           c8bd5a57108599ac650bbae77fcabe3109dab2e8  # 3.6.5
