# Shared by the build scripts: finds the Android SDK, build-tools, platform and NDK.
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${ANDROID_SDK:-}}}
[ -d "$SDK" ] || { echo "Set ANDROID_HOME to your Android SDK" >&2; exit 1; }
NDK_VERSION=${NDK_VERSION:-28.2.13676358}
if [ -z "${ANDROID_NDK_ROOT:-}" ]; then
  if [ -d "$SDK/ndk/$NDK_VERSION" ]; then ANDROID_NDK_ROOT=$SDK/ndk/$NDK_VERSION
  else ANDROID_NDK_ROOT=$SDK/ndk/$(ls "$SDK/ndk" 2>/dev/null | sort -V | tail -1); fi
fi
export ANDROID_NDK_ROOT
case "$(uname -s)" in Darwin) HOST_TAG=darwin-x86_64 ;; *) HOST_TAG=linux-x86_64 ;; esac
TC=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG/bin
ABIS=${ABIS:-armeabi-v7a arm64-v8a}
# clang target triple and OpenSSL target for an Android ABI
triple() { case "$1" in armeabi-v7a) echo armv7a-linux-androideabi ;; arm64-v8a) echo aarch64-linux-android ;; *) echo "unknown ABI $1" >&2; exit 1 ;; esac; }
ossl_target() { case "$1" in armeabi-v7a) echo android-arm ;; arm64-v8a) echo android-arm64 ;; esac; }
jobs() { getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4; }
