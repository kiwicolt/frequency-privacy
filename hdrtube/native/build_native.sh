#!/usr/bin/env bash
# Builds static dav1d and a minimal FFmpeg (VP9 decoder only) for one target.
#
#   native/build_native.sh <target> [out_dir]
#
# target: arm64-v8a | armeabi-v7a | x86_64 (Android, needs ANDROID_NDK_HOME)
#         host                              (Linux host build, for tests)
#
# Output: <out_dir>/<target>/{include,lib} (default out_dir: native/out)
#
# patches/ffmpeg-*.patch are applied to the FFmpeg source (see each patch).
set -euo pipefail

TARGET="${1:?target}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT_ROOT="${2:-$HERE/out}"
SRC="${NATIVE_SRC_DIR:-$HERE/src}"
DAV1D_TAG="1.5.5"
FFMPEG_TAG="n9.1"
JOBS="$(nproc 2>/dev/null || echo 4)"

PATCHES=("$HERE"/patches/ffmpeg-*.patch)
PATCH_SUM="$(cat "${PATCHES[@]}" | cksum | cut -d' ' -f1)"

PREFIX="$OUT_ROOT/$TARGET"
STAMP="$PREFIX/.stamp-$DAV1D_TAG-$FFMPEG_TAG-$PATCH_SUM"
if [[ -f "$STAMP" ]]; then
  echo "native libs for $TARGET are up to date"
  exit 0
fi

mkdir -p "$SRC"
[[ -d "$SRC/dav1d" ]] || git clone -q --depth 1 --branch "$DAV1D_TAG" \
  https://github.com/videolan/dav1d.git "$SRC/dav1d"
[[ -d "$SRC/ffmpeg" ]] || git clone -q --depth 1 --branch "$FFMPEG_TAG" \
  https://github.com/FFmpeg/FFmpeg.git "$SRC/ffmpeg"
for p in "${PATCHES[@]}"; do
  if git -C "$SRC/ffmpeg" apply --reverse --check "$p" 2>/dev/null; then
    continue  # already applied
  fi
  git -C "$SRC/ffmpeg" apply "$p"
  echo "applied $(basename "$p")"
done

rm -rf "$PREFIX"
mkdir -p "$PREFIX"
BUILD="$(mktemp -d)"
trap 'rm -rf "$BUILD"' EXIT

API=24
if [[ "$TARGET" != host ]]; then
  NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
  [[ -d "$NDK" ]] || { echo "Set ANDROID_NDK_HOME"; exit 1; }
  HOST_TAG="$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)"
  TC="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
  case "$TARGET" in
    arm64-v8a)   TRIPLE=aarch64-linux-android;   CLANG_T=aarch64-linux-android$API;  FF_ARCH=aarch64; CPU_FAMILY=aarch64; CPU=armv8;  EXTRA_CFLAGS="" ;;
    armeabi-v7a) TRIPLE=arm-linux-androideabi;   CLANG_T=armv7a-linux-androideabi$API; FF_ARCH=arm;   CPU_FAMILY=arm;     CPU=armv7;  EXTRA_CFLAGS="-mfpu=neon -mfloat-abi=softfp" ;;
    x86_64)      TRIPLE=x86_64-linux-android;    CLANG_T=x86_64-linux-android$API;   FF_ARCH=x86_64;  CPU_FAMILY=x86_64;  CPU=x86_64; EXTRA_CFLAGS="" ;;
    *) echo "unknown target $TARGET"; exit 1 ;;
  esac
  CC="$TC/$CLANG_T-clang"
  CXX="$TC/$CLANG_T-clang++"
  CROSS="$BUILD/cross.meson"
  cat > "$CROSS" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$TC/llvm-ar'
strip = '$TC/llvm-strip'
nm = '$TC/llvm-nm'

[built-in options]
c_args = ['-fPIC', '-O3'$( [[ -n "$EXTRA_CFLAGS" ]] && printf ", '%s'" $EXTRA_CFLAGS )]

[host_machine]
system = 'android'
cpu_family = '$CPU_FAMILY'
cpu = '$CPU'
endian = 'little'
EOF
  MESON_CROSS=(--cross-file "$CROSS")
else
  CC=cc
  MESON_CROSS=()
fi

echo "=== dav1d ($TARGET) ==="
meson setup "$BUILD/dav1d" "$SRC/dav1d" "${MESON_CROSS[@]}" \
  --prefix "$PREFIX" --libdir lib --buildtype release --default-library static \
  -Denable_tools=false -Denable_tests=false -Denable_examples=false \
  -Db_pie=true >/dev/null
ninja -C "$BUILD/dav1d" install >/dev/null

echo "=== ffmpeg ($TARGET) ==="
FF_COMMON=(
  --prefix="$PREFIX" --enable-static --disable-shared --enable-pic
  --disable-everything --disable-programs --disable-doc --disable-network
  --disable-avdevice --disable-avformat --disable-avfilter --disable-swscale
  --disable-swresample --disable-autodetect --disable-debug
  --enable-decoder=vp9 --enable-parser=vp9 --enable-bsf=vp9_superframe_split
  --enable-pthreads
)
mkdir -p "$BUILD/ffmpeg"
pushd "$BUILD/ffmpeg" >/dev/null
if [[ "$TARGET" == host ]]; then
  "$SRC/ffmpeg/configure" "${FF_COMMON[@]}" --disable-x86asm >/dev/null
else
  FF_ASM=()
  [[ "$FF_ARCH" == x86_64 ]] && FF_ASM=(--disable-x86asm)
  "$SRC/ffmpeg/configure" "${FF_COMMON[@]}" "${FF_ASM[@]}" \
    --enable-cross-compile --target-os=android --arch="$FF_ARCH" \
    --cc="$CC" --cxx="$CXX" --ar="$TC/llvm-ar" --ranlib="$TC/llvm-ranlib" \
    --nm="$TC/llvm-nm" --strip="$TC/llvm-strip" \
    --extra-cflags="-O3 $EXTRA_CFLAGS" >/dev/null
fi
make -j"$JOBS" >/dev/null
make install >/dev/null
popd >/dev/null

rm -rf "$PREFIX/lib/pkgconfig" "$PREFIX/share"
touch "$STAMP"
echo "done: $PREFIX"
