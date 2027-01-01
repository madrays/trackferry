#!/usr/bin/env bash
# Build the replaceable LGPL audio library. No protocols, file access, encoders or video.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
src=$root/native-core/decode
work=${TF_DECODE_BUILD:-$root/build/run/decode}
version=8.1.4
sha=8155bdaf6640bfcec206d543a152832d1737a225eb64edf7d9e4f912f0f04bac
target=${1:?host | android | windows}
out=${2:-$work/out}
mkdir -p "$work" "$out"
out=$(cd "$out" && pwd)
# The parent only dispatches. Each leaf holds the same cache lock through link,
# including first extraction and configure. The open descriptor survives the helper.
if [[ $target == android ]]; then
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
    ndk=${ANDROID_NDK_HOME:-$sdk/ndk/27.2.12479018}
    for abi in arm64-v8a armeabi-v7a; do
        ANDROID_NDK_HOME="$ndk" "$root/scripts/build-decode.sh" "$abi" "$out/$abi"
    done
    exit
fi
cd "$work"
exec 9>.build.lock
python3 -c 'import fcntl; fcntl.flock(9, fcntl.LOCK_EX)'
archive=ffmpeg-$version.tar.xz
if [[ ! -f $archive ]]; then
    curl -fLSs --retry 3 "https://ffmpeg.org/releases/$archive" -o "$archive.$$"
    mv "$archive.$$" "$archive"
fi
echo "$sha  $archive" | shasum -a 256 -c -
if [[ ! -f ffmpeg-$version/configure ]]; then tar -xJf "$archive"; fi
ffmpeg="$PWD/ffmpeg-$version"
case "$target" in
    arm64-v8a|armeabi-v7a)
        bin=$(cd "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin && pwd)
        arch=aarch64 triple=aarch64-linux-android
        if [[ $target == armeabi-v7a ]]; then arch=arm; triple=armv7a-linux-androideabi; fi
        cc="$bin/${triple}23-clang"
        flags=(--enable-pthreads --enable-cross-compile --target-os=android --arch="$arch" --ar="$bin/llvm-ar" --ranlib="$bin/llvm-ranlib" --nm="$bin/llvm-nm" --strip="$bin/llvm-strip")
        link=(-shared -Wl,-z,max-page-size=16384,-z,defs,--exclude-libs,ALL,--gc-sections,-soname,libtfdecode.so -s "$src/jni.c")
        name=libtfdecode.so ;;
    windows)
        zig=${ZIG:-zig}
        zig=$(command -v "$zig")
        for op in cc ar ranlib; do
            args=""
            if [[ $op == cc ]]; then args='-target x86_64-windows-gnu -Os'; fi
            # FFmpeg configure probes GNU ld's executable flags. Zig links DLLs with lld.
            cat >"$work/zig-$op" <<WRAPPER
#!/usr/bin/env bash
set -e
if [[ \$# == 1 && \$1 == -v ]]; then exec "$zig" cc --version; fi
args=()
for arg; do
    case "\$arg" in
        -Wl,--pic-executable,*|-Wl,--image-base,*) ;;
        *) args+=("\$arg");;
    esac
done
exec "$zig" $op $args "\${args[@]}"
WRAPPER
            chmod +x "$work/zig-$op"
        done
        cc="$work/zig-cc"
        flags=(--enable-cross-compile --arch=x86_64 --target-os=mingw32 --disable-x86asm --ar="$work/zig-ar" --ranlib="$work/zig-ranlib" --disable-pthreads --enable-w32threads)
        link=(-shared -s -lbcrypt)
        name=tfdecode.dll ;;
    host)
        cc=${CC:-cc}
        flags=(--disable-x86asm --enable-pthreads)
        name=libtfdecode.so
        link=(-shared)
        if [[ $(uname) == Darwin ]]; then name=libtfdecode.dylib; link=(-dynamiclib -Wl,-dead_strip); fi
        if [[ -n ${JAVA_HOME:-} ]]; then
            link+=(-I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$(uname | tr A-Z a-z)" "$src/jni.c")
        fi ;;
    *) exit 2 ;;
esac
mkdir -p "$version-$target"
cd "$version-$target"
stamp=$(shasum -a 256 "$root/scripts/build-decode.sh"; echo "$cc")
if [[ ! -f .configured || $(cat .configured) != "$stamp" ]]; then
    "$ffmpeg/configure" "${flags[@]}" --cc="$cc" --enable-pic --enable-small \
        --disable-gpl --disable-version3 --disable-nonfree --disable-autodetect --disable-debug \
        --disable-programs --disable-doc --disable-network --disable-avdevice --disable-avfilter \
        --disable-swscale --disable-everything --disable-iconv \
        --enable-demuxer=ape,wv,aiff,dsf,iff,tta,tak,mpc,mpc8,asf,dts,ogg \
        --enable-parser=dca,tak,opus \
        --enable-decoder=ape,wavpack,pcm_s8,pcm_s16be,pcm_s24be,pcm_s32be,pcm_f32be,pcm_f64be,pcm_s16le,dsd_lsbf_planar,dsd_msbf_planar,dsd_msbf,dst,tta,tak,mpc7,mpc8,wmav1,wmav2,wmapro,wmalossless,dca,opus \
        --extra-cflags="-ffunction-sections -fdata-sections"
    # Separate active and prepared sources may initialize the same codec simultaneously.
    grep -q '^#define HAVE_THREADS 1$' config.h
    grep -q '^#define FFMPEG_LICENSE "LGPL version 2.1 or later"$' config.h
    echo "$stamp" > .configured
fi
make -j"${TF_DECODE_JOBS:-6}" libavformat/libavformat.a libavcodec/libavcodec.a libswresample/libswresample.a libavutil/libavutil.a
"$cc" -Os -fPIC -I. -I"$ffmpeg" "${link[@]}" "$src/decode.c" \
    libavformat/libavformat.a libavcodec/libavcodec.a libswresample/libswresample.a libavutil/libavutil.a -lm -o "$out/$name"
ls -l "$out/$name"
