#!/usr/bin/env bash
# 构建 Android 版 libmpv。
#
# 许可：FFmpeg / mpv 走 GPL 构建。mpv 的 DVD 导航组件（stream_dvdnav /
#       stream_dvda）在 meson 里受 GPL 开关门控，FFmpeg 的 dvdvideo demuxer
#       依赖 libdvdnav / libdvdread；不链 libsmbclient。
#
# 形态：所有依赖编成静态库，只产出一个共享 libmpv.so（不出现 libavcodec.so.62
#       这种 Android 装不进 APK 的版本化 soname）。FFmpeg 的静态库带 -fPIC。
#
# 依赖：FFmpeg n9.0.2 / libplacebo v7.387.0 / libass 0.17.4 / freetype 2.15.0 /
#       fribidi 1.0.18 / harfbuzz 15.2.0 / libunibreak 8.0.1 / fontconfig 2.18.4 /
#       libxml2 2.15.4 / libbluray 1.5.0 / libudfread 1.2.0 / libdvdread 7.1.1 /
#       libdvdnav 7.0.0（DVD 导航，mpv stream_dvdnav 与 FFmpeg dvdvideo 依赖）/
#       libdovi 3.4.0（Dolby Vision RPU 解析，libplacebo 的 DOVI 依赖）/
#       lcms2 2.20（LittleCMS，libplacebo 的 ICC 分支依赖，静态）/
#       mbedTLS 3.6.4（FFmpeg 的 https / TLS 后端，静态）
#
# 用法：
#   scripts/android/build-mpv.sh                  # arm64
#   ARCHES="arm64 x86_64" scripts/android/build-mpv.sh   # x86_64 只给模拟器调试
#   scripts/android/build-mpv.sh --clean          # 清掉两个 arch 的 build/prefix
#   scripts/android/build-mpv.sh --stage          # 顺带拷进 core/src/main/jniLibs
#
# 产物：build/android-mpv/<arch>/prefix/lib/libmpv.so
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=env.sh
source "$ROOT/scripts/android/env.sh"

# 构建树跨工作区共享：仓库内 build/android-mpv 通常是指向共享树的软链。WORK
# 解析成物理路径：安装 prefix 会写进 .pc 等构建产物并随产物分发，必须是跨
# 工作区稳定的路径，否则某个工作区的逻辑路径会被烧进产物，其他工作区复用
# 共享树时路径就混了（曾发生：已删除工作区的路径被写进 .pc）。
# mkdir -p 先行，保证全新 clone / CI（无软链）也能解析。
WORK=${WORK:-$ROOT/build/android-mpv}
mkdir -p "$WORK" 2>/dev/null || { echo "!! 无法创建 WORK：$WORK" >&2; exit 1; }
WORK=$(cd "$WORK" && pwd -P) || { echo "!! 无法解析 WORK：$WORK" >&2; exit 1; }
SRC=$WORK/src
DL=$WORK/dl
# 平台 21 ≤ TV 装机底线（23）：.so 链的符号不能比底线新即可，不必同步改。
API=${API:-21}
ARCHES=${ARCHES:-arm64}
JOBS=${JOBS:-$( (sysctl -n hw.ncpu 2>/dev/null || nproc 2>/dev/null || echo 4) )}
# NDK 的 prebuilt 目录按宿主分：开发机是 darwin-x86_64，CI 是 linux-x86_64。
case "$(uname -s)" in
    Darwin) HOST_TAG=darwin-x86_64 ;;
    Linux) HOST_TAG=linux-x86_64 ;;
    *) echo "!! 不支持的宿主系统：$(uname -s)" >&2; exit 1 ;;
esac
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
SYSROOT="$TOOLCHAIN/sysroot"
CLANG_VERSION=$(ls "$TOOLCHAIN/lib/clang" | sort -V | tail -1)

log() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }
die() { echo "!! $*" >&2; exit 1; }

# 取文件 mtime（可移植）：先试 BSD 的 stat -f '%m'，失败或输出非数字
# （GNU stat 的 -f 是文件系统模式，%m 不是 mtime）再回退 GNU 的 stat -c '%Y'。
file_mtime() { # path
    local m
    m=$(stat -f '%m' "$1" 2>/dev/null) || m=''
    case $m in
        '' | *[!0-9]*)
            m=$(stat -c '%Y' "$1" 2>/dev/null) || return $?
            ;;
    esac
    printf '%s' "$m"
}

clean=0
stage=0
while [ $# -gt 0 ]; do
    case "$1" in
        --clean) clean=1 ;;
        --stage) stage=1 ;;
        --arch)
            shift
            ARCHES=$1
            ;;
        -h | --help)
            sed -n '2,20p' "$0"
            exit 0
            ;;
        *)
            die "未知参数：$1"
            ;;
    esac
    shift
done

if [ "$clean" -eq 1 ]; then
    for a in $ARCHES; do rm -rf "${WORK:?}/$a"; done
fi

mkdir -p "$SRC" "$DL"

# ---------------------------------------------------------------- 源码准备
download() { # url dest
    local url=$1 dest=$2
    [ -f "$dest" ] && return 0
    case "$url" in
        https://github.com/*)
            if [ -n "${DVPLAYER_GH_PROXY:-}" ]; then
                url="${DVPLAYER_GH_PROXY%/}/$url"
            fi
            ;;
    esac
    log "下载 $(basename "$dest")"
    curl -L --fail -C - --retry 5 --retry-delay 2 --retry-all-errors \
        -sS -o "$dest" "$url"
}

ensure_tar() { # name tarball url
    local name=$1 tarball=$2 url=$3
    if [ -d "$SRC/$name" ]; then
        # 目录里记着当初解出来的包名。换了包（比如 MPV_COMMIT 钉了新版本）
        # 就重解，否则会拿旧源码编出新标记，看不出问题。
        [ "$(cat "$SRC/$name/.tarball" 2>/dev/null)" = "$tarball" ] && return 0
        log "源码包变了（${tarball}），重新解压 $name"
        rm -rf "$SRC/$name"
    fi
    download "$url" "$DL/$tarball"
    mkdir -p "$SRC/$name"
    tar -xf "$DL/$tarball" -C "$SRC/$name" --strip-components=1
    printf '%s' "$tarball" >"$SRC/$name/.tarball"
}

ensure_tar libxml2 libxml2-2.15.4.tar.xz \
    https://download.gnome.org/sources/libxml2/2.15/libxml2-2.15.4.tar.xz
ensure_tar freetype freetype-2.15.0.tar.xz \
    https://download.savannah.gnu.org/releases/freetype/freetype-2.15.0.tar.xz
ensure_tar fribidi fribidi-1.0.18.tar.xz \
    https://github.com/fribidi/fribidi/releases/download/v1.0.18/fribidi-1.0.18.tar.xz
ensure_tar harfbuzz harfbuzz-15.2.0.tar.xz \
    https://github.com/harfbuzz/harfbuzz/releases/download/15.2.0/harfbuzz-15.2.0.tar.xz
ensure_tar libunibreak libunibreak-8.0.1.tar.gz \
    https://github.com/adah1972/libunibreak/releases/download/libunibreak_8_0_1/libunibreak-8.0.1.tar.gz
ensure_tar fontconfig fontconfig-2.18.4.tar.gz \
    https://gitlab.freedesktop.org/fontconfig/fontconfig/-/archive/2.18.4/fontconfig-2.18.4.tar.gz
ensure_tar libudfread libudfread-1.2.0.tar.xz \
    https://download.videolan.org/pub/videolan/libudfread/libudfread-1.2.0.tar.xz
ensure_tar libbluray libbluray-1.5.0.tar.xz \
    https://download.videolan.org/pub/videolan/libbluray/1.5.0/libbluray-1.5.0.tar.xz
# DVD 导航：libdvdread（ISO 镜像 / 物理盘读取）+ libdvdnav（HDMV 式按钮导航）。
# mpv 的 stream_dvdnav / stream_dvda 与 FFmpeg 的 dvdvideo demuxer 都靠它们；
# meson 里 dvdnav/dvda 特征受 GPL 开关门控（见 build_mpv）。
ensure_tar libdvdread libdvdread-7.1.1.tar.xz \
    https://download.videolan.org/pub/videolan/libdvdread/7.1.1/libdvdread-7.1.1.tar.xz
ensure_tar libdvdnav libdvdnav-7.0.0.tar.xz \
    https://download.videolan.org/pub/videolan/libdvdnav/7.0.0/libdvdnav-7.0.0.tar.xz

# lcms2（LittleCMS 2）：libplacebo 的 ICC 分支。没有它 libplacebo 编出
# PL_HAVE_LCMS 未定义，运行期任何 pl_icc_update 调用都打一条 ERROR「libplacebo
# compiled without LittleCMS 2 support!」——mpv 的 gpu-next 每次播放都会经
# update_icc_opts 调一次（即使没配 ICC），应用侧的错误原因捕获就会把它当成
# 播放失败的理由；视频内嵌的 ICC（MP4/MOV colr、HEIF、动图 WebP）也会被静默忽略。
# 上游 tag 是 `lcms` + 版本号（2.20 → `lcms2.20`，拼成 `lcms2.2.20` 会 404），
# 与桌面端 build-deps-macos.sh 同版。
LCMS2_VER=${LCMS2_VER:-2.20}
# URL 的 tag 跟着 $LCMS2_VER 拼：覆盖版本时拿对应源码包，不拿旧 tag 充数
# （tarball 名 / .tarball 记录本来就带版本，会同步重下重解）。
ensure_tar lcms2 "lcms2-$LCMS2_VER.tar.gz" \
    "https://github.com/mm2/Little-CMS/archive/refs/tags/lcms${LCMS2_VER}.tar.gz"

# 大件一律用干净 tarball。桌面端的 build/src/* 是 in-tree 配置过的，
# autotools 会拒绝在「已经配置过的源码目录」外面再 configure
# （libass / FFmpeg 都踩这个），所以不走复用。
ensure_tar ffmpeg n9.0.2.tar.gz \
    https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n9.0.2.tar.gz
ensure_tar libass libass-0.17.4.tar.gz \
    https://github.com/libass/libass/releases/download/0.17.4/libass-0.17.4.tar.gz
# GitHub 的 archive 包不带 mbedtls-framework 子模块，CMake 会直接报错；
# 必须用 release 页面的官方打包（含 framework/）。
ensure_tar mbedtls mbedtls-3.6.4.tar.bz2 \
    https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.4/mbedtls-3.6.4.tar.bz2
# mpv 必须 >= ad9d850（"libmpv: add a gpu-next render backend"）：v0.42.0 的
# vo_libmpv.c 只挂了老 gpu / sw 两个后端，`vo=libmpv` 走老 gpu 渲染器，而老
# gpu 在 `video/out/gpu/video.c` 里直接 `mp_image_params_restore_dovi_mapping()`
# 把 DV 映射剥掉——P5 因此渲染成绿紫，HDR10+ 动态元数据也拿不到。
# 这里钉在桌面端同一个 commit（scripts/build-deps-macos.sh 的 MPV_COMMIT），
# 保证两端渲染路径一致。
MPV_COMMIT=${MPV_COMMIT:-1eb941f}
ensure_tar mpv "mpv-$MPV_COMMIT.tar.gz" \
    "https://github.com/mpv-player/mpv/archive/$MPV_COMMIT.tar.gz"

FFMPEG_SRC=${FFMPEG_SRC:-$SRC/ffmpeg}
LIBASS_SRC=${LIBASS_SRC:-$SRC/libass}
MBEDTLS_SRC=${MBEDTLS_SRC:-$SRC/mbedtls}
MPV_SRC=${MPV_SRC:-$SRC/mpv}
# 对 mpv 源码树应用仓库内补丁（约定见 patches/mpv/README.md）。幂等：
# 反向 --check 通过说明已应用，跳过；正向 --check 通过才应用；两个都
# 不过说明补丁集与 MPV_COMMIT 不再匹配（补丁跟着 commit 走），直接报错。
apply_mpv_patches() {
    shopt -s nullglob
    local patches=("$ROOT"/patches/mpv/*.patch)
    shopt -u nullglob
    if [ ${#patches[@]} -eq 0 ]; then
        return 0
    fi
    local patch name
    for patch in "${patches[@]}"; do
        name="$(basename "$patch")"
        if git -C "$MPV_SRC" apply --reverse --check "$patch" 2>/dev/null; then
            log "补丁 $name 已应用，跳过"
        elif git -C "$MPV_SRC" apply --check "$patch" 2>/dev/null; then
            log "应用补丁 $name"
            git -C "$MPV_SRC" apply "$patch"
        else
            die "补丁 $name 与 mpv 源码树（MPV_COMMIT=${MPV_COMMIT}）不匹配，且非已应用状态"
        fi
    done
}
apply_mpv_patches
# libplacebo 需要 submodule（glad / fast_float / jinja），GitHub 源码包不带，
# 只能 git clone --recursive；桌面端已经拉过就直接用。
if [ -z "${LIBPLACEBO_SRC:-}" ]; then
    if [ -d "$ROOT/build/src/libplacebo/3rdparty/glad" ]; then
        LIBPLACEBO_SRC="$ROOT/build/src/libplacebo"
    else
        LIBPLACEBO_SRC="$SRC/libplacebo"
        if [ ! -d "$LIBPLACEBO_SRC" ]; then
            log "clone libplacebo（含 submodule）"
            git clone --recursive --depth 1 -b v7.387.0 \
                https://github.com/haasn/libplacebo "$LIBPLACEBO_SRC"
        fi
    fi
fi

# libdovi 是 Rust crate（MIT），crates.io 的 .crate 就是完整源码；GitHub Release
# 只提供 Windows 预编译包。
LIBDOVI_VERSION=${LIBDOVI_VERSION:-3.4.0}
LIBDOVI_SRC=${LIBDOVI_SRC:-$SRC/dolby_vision}
if [ ! -f "$LIBDOVI_SRC/Cargo.toml" ]; then
    download "https://crates.io/api/v1/crates/dolby_vision/$LIBDOVI_VERSION/download" \
        "$DL/dolby_vision-$LIBDOVI_VERSION.crate"
    mkdir -p "$LIBDOVI_SRC"
    tar -xf "$DL/dolby_vision-$LIBDOVI_VERSION.crate" -C "$LIBDOVI_SRC" --strip-components=1
fi

for d in "$FFMPEG_SRC" "$LIBASS_SRC" "$MPV_SRC" "$LIBPLACEBO_SRC" "$LIBDOVI_SRC"; do
    [ -d "$d" ] || die "缺少源码目录：$d"
done

# ---------------------------------------------------------------- 工具函数
ARCH=
ARCH_TRIPLE=
CLANG_TRIPLE=
RUST_TRIPLE=
PREFIX=
BUILD=
CROSS=
CC=
CXX=
AR=
RANLIB=
NM=
STRIP=
FFMPEG_ARCH=
FFMPEG_CPU=

arch_setup() {
    ARCH=$1
    case "$ARCH" in
        arm64)
            ARCH_TRIPLE=aarch64-linux-android
            CLANG_TRIPLE=aarch64-linux-android
            RUST_TRIPLE=aarch64-linux-android
            ARCH_FAMILY=aarch64
            ARCH_CPU=aarch64
            CLANG_RT_ARCH=aarch64
            FFMPEG_ARCH=aarch64
            FFMPEG_CPU=armv8-a
            ;;
        armeabi-v7a)
            # 32 位 ARM 老盒子：armeabi-v7a 基线带 NEON，FFmpeg cpu 钉 cortex-a9。
            # 三套命名并存：clang wrapper 叫 armv7a-…（NDK r23+），sysroot 的 lib
            # 目录和 Rust target 各用各的（arm-… / armv7-…），分开记别混用。
            ARCH_TRIPLE=arm-linux-androideabi
            CLANG_TRIPLE=armv7a-linux-androideabi
            RUST_TRIPLE=armv7-linux-androideabi
            ARCH_FAMILY=arm
            ARCH_CPU=armv7a
            CLANG_RT_ARCH=arm
            FFMPEG_ARCH=arm
            FFMPEG_CPU=cortex-a9
            ;;
        x86_64)
            ARCH_TRIPLE=x86_64-linux-android
            CLANG_TRIPLE=x86_64-linux-android
            RUST_TRIPLE=x86_64-linux-android
            ARCH_FAMILY=x86_64
            ARCH_CPU=x86_64
            CLANG_RT_ARCH=x86_64
            FFMPEG_ARCH=x86_64
            FFMPEG_CPU=generic
            ;;
        *)
            die "不支持的 arch：${ARCH}（只做 arm64 / armeabi-v7a / x86_64）"
            ;;
    esac

    PREFIX=$WORK/$ARCH/prefix
    BUILD=$WORK/$ARCH/build
    CROSS=$WORK/$ARCH/crossfile.txt
    CROSS_MPV=$WORK/$ARCH/crossfile-mpv.txt
    mkdir -p "$PREFIX" "$BUILD"

    CC="$TOOLCHAIN/bin/${CLANG_TRIPLE}${API}-clang"
    CXX="$TOOLCHAIN/bin/${CLANG_TRIPLE}${API}-clang++"
    AR="$TOOLCHAIN/bin/llvm-ar"
    RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
    NM="$TOOLCHAIN/bin/llvm-nm"
    STRIP="$TOOLCHAIN/bin/llvm-strip"
    [ -x "$CC" ] || die "找不到 clang：$CC"

    cat >"$CROSS" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
pkg-config = 'pkg-config'

[host_machine]
system = 'android'
cpu_family = '$ARCH_FAMILY'
cpu = '$ARCH_CPU'
endian = 'little'

[properties]
needs_exe_wrapper = true
EOF

    export CC CXX AR RANLIB NM STRIP
    # harfbuzz 是 C++ 静态库，mpv 用 C 链接器链接，必须把 libc++ 静态塞进去。
    # 不能用 -l 形式：meson 的 prefer_static 会把 -lxxx 当依赖再解析一遍，
    # 然后卡在「libandroid.a 不存在」上，所以这里给绝对路径。
    CXX_STATIC_ARCHIVES="$SYSROOT/usr/lib/$ARCH_TRIPLE/libc++_static.a"
    CXX_STATIC_ARCHIVES="$CXX_STATIC_ARCHIVES,$SYSROOT/usr/lib/$ARCH_TRIPLE/libc++abi.a"
    CXX_STATIC_ARCHIVES="$CXX_STATIC_ARCHIVES,$TOOLCHAIN/lib/clang/$CLANG_VERSION/lib/linux/$CLANG_RT_ARCH/libunwind.a"
    local archive
    for archive in ${CXX_STATIC_ARCHIVES//,/ }; do
        [ -f "$archive" ] || die "缺少 C++ 静态库：$archive"
    done
    export CFLAGS="-O2 -fPIC -I$PREFIX/include"
    export CXXFLAGS="-O2 -fPIC -I$PREFIX/include"
    # Rust 静态库（libdovi）里带着 std，--gc-sections 才会把没用到的裁掉。
    export LDFLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384 -Wl,--gc-sections"
    export PKG_CONFIG_PATH=
    # 只认我们自己的 prefix，防止把 /usr/local 的 host 库链进来。
    export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
    unset PKG_CONFIG_SYSROOT_DIR
    export PATH="$TOOLCHAIN/bin:$PATH"
}

# 标记文件里记「配方」（源码 + configure/meson 参数），参数变了就重建。
# 只 touch 空文件的老做法会把改了参数的旧产物当成已完成：libplacebo 从
# `-Ddovi=disabled` 改成 `enabled` 后，x86_64 那份一直没重建，mpv 编出来
# PL_HAVE_DOVI 是 undef（mp_image.c 的 DV 映射被整段编掉），P5 于是又按
# BT.2020 解 → 发紫。老的空标记没有配方，仍按「已存在即完成」处理。
# FORCE=libplacebo,mpv 可跳过校验强制重建。
is_done() { # name [recipe...]
    local name=$1 m=$PREFIX/.done/$1
    case ",${FORCE:-}," in *",$name,"*) return 1 ;; esac
    shift
    [ -f "$m" ] || return 1
    # 配方带 API：平台底线变了旧标记必须失效重建。无配方的组件（mbedtls /
    # ffmpeg / libdovi）标记里只有 API，同样要比——别留「标记在就算完成」的
    # 短路，否则平台换了旧产物照旧复用（x86_64 的 https 缺失就是这么漏的）。
    [ "$(cat "$m")" = "$API $*" ]
}
mark_done() { # name [recipe...]
    local m=$PREFIX/.done/$1
    shift
    mkdir -p "$PREFIX/.done"
    printf '%s' "$API $*" >"$m"
}

meson_dep() { # name src extra...
    local name=$1 src=$2
    shift 2
    if is_done "$name" "$name $src $*"; then
        log "[$ARCH] $name 已构建"
        return 0
    fi
    log "[$ARCH] 构建 $name"
    rm -rf "$BUILD/$name"
    meson setup "$BUILD/$name" "$src" \
        --prefix="$PREFIX" \
        --cross-file="$CROSS" \
        --buildtype=release \
        --default-library=static \
        --prefer-static \
        --wrap-mode=nodownload \
        "$@"
    ninja -C "$BUILD/$name" -j"$JOBS"
    ninja -C "$BUILD/$name" install
    mark_done "$name" "$name $src $*"
}

autotools_dep() { # name src extra...
    local name=$1 src=$2
    shift 2
    if is_done "$name" "$name $src $*"; then
        log "[$ARCH] $name 已构建"
        return 0
    fi
    log "[$ARCH] 构建 $name"
    rm -rf "$BUILD/$name"
    mkdir -p "$BUILD/$name"
    (
        cd "$BUILD/$name"
        "$src/configure" --prefix="$PREFIX" --host="$ARCH_TRIPLE" "$@"
        make -j"$JOBS"
        make install
    )
    mark_done "$name" "$name $src $*"
}

build_libdovi() {
    if is_done libdovi; then
        log "[$ARCH] libdovi 已构建"
        return 0
    fi
    log "[$ARCH] 构建 libdovi ${LIBDOVI_VERSION}（Rust，capi）"
    command -v cargo >/dev/null 2>&1 || die "缺少 cargo（rustup）"
    command -v cbindgen >/dev/null 2>&1 || die "缺少 cbindgen（cargo install cbindgen）"

    local manifest=$LIBDOVI_SRC/Cargo.toml
    # 默认 crate-type 只有 rlib；C API 要 staticlib。cargo-c 太重，直接改清单。
    if ! grep -q '^crate-type' "$manifest"; then
        python3 - "$manifest" <<'PYEOF'
import pathlib, sys
p = pathlib.Path(sys.argv[1])
lines = p.read_text().splitlines()
out, in_lib = [], False
for line in lines:
    if line.strip() == "[lib]":
        in_lib = True
        out.append(line)
        continue
    if in_lib and line.startswith("[") and line.strip() != "[lib]":
        in_lib = False
    if in_lib and line.startswith("crate-type"):
        continue
    out.append(line)
text = "\n".join(out)
if "crate-type" not in text:
    idx = text.index("[lib]")
    end = text.find("\n", idx) + 1
    text = text[:end] + 'crate-type = ["staticlib"]\n' + text[end:]
p.write_text(text.rstrip("\n") + "\n")
PYEOF
    fi

    ( cd "$LIBDOVI_SRC" && mkdir -p include/libdovi &&
      cbindgen --config cbindgen.toml --crate dolby_vision --lang c \
          --output include/libdovi/rpu_parser.h >/dev/null 2>&1 ) ||
        die "cbindgen 生成 libdovi 头文件失败"

    # Rust 的 target 名和 clang/sysroot 的 triple 不是一套（v7a：armv7- vs arm-），
    # CC_/AR_/CARGO_TARGET_ 环境变量和 --target 都跟 Rust 名走。
    local env_triple=${RUST_TRIPLE//-/_}
    local env_upper
    env_upper=$(printf '%s' "$env_triple" | tr 'a-z' 'A-Z')
    (
        cd "$LIBDOVI_SRC"
        export "CC_$env_triple=$CC"
        export "AR_$env_triple=$AR"
        export "CARGO_TARGET_${env_upper}_LINKER=$CC"
        cargo build --release --target "$RUST_TRIPLE" --features capi
    )

    mkdir -p "$PREFIX/lib/pkgconfig" "$PREFIX/include/libdovi"
    cp "$LIBDOVI_SRC/target/$RUST_TRIPLE/release/libdolby_vision.a" "$PREFIX/lib/libdovi.a"
    cp "$LIBDOVI_SRC/include/libdovi/rpu_parser.h" "$PREFIX/include/libdovi/rpu_parser.h"
    cat >"$PREFIX/lib/pkgconfig/dovi.pc" <<EOF
prefix=$PREFIX
includedir=\${prefix}/include
libdir=\${prefix}/lib

Name: dovi
Description: Dolby Vision metadata parsing and writing
Version: $LIBDOVI_VERSION
Libs: -L\${libdir} -ldovi
Libs.private: -ldl -lm
Cflags: -I\${includedir}
EOF
    mark_done libdovi
}

# lcms2 用 CMake 编（autotools 的 SUBDIRS 会连 utils/testbed 一起编，白慢一截；
# CMake 能关干净，且和 macOS 端 build-deps-macos.sh 同一套构建方式）。
# 只装静态库 + lcms2.pc 给 libplacebo 的 meson 找；工具 / 测试全关。
build_lcms2() {
    # is_done 必须带版本号：mark_done 写的是「API + 版本」，不带的话永远对不上，
    # 每次跑都白重编一遍 lcms2。
    if is_done lcms2 "$LCMS2_VER"; then
        log "[$ARCH] lcms2 已构建"
        return 0
    fi
    command -v cmake >/dev/null || die "找不到 cmake（lcms2 用 CMake 构建）"
    [ -f "$SRC/lcms2/CMakeLists.txt" ] || die "缺少 lcms2 源码：$SRC/lcms2"
    log "[$ARCH] 构建 lcms2 ${LCMS2_VER}（静态，给 libplacebo 的 ICC）"
    local abi
    case "$ARCH" in
        arm64) abi=arm64-v8a ;;
        armeabi-v7a) abi=armeabi-v7a ;;
        x86_64) abi=x86_64 ;;
        *) die "不支持的 arch：$ARCH" ;;
    esac
    rm -rf "$BUILD/lcms2"
    cmake -S "$SRC/lcms2" -B "$BUILD/lcms2" \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" \
        -DANDROID_PLATFORM="android-$API" \
        -DCMAKE_C_COMPILER="$CC" \
        -DCMAKE_INSTALL_PREFIX="$PREFIX" \
        -DCMAKE_INSTALL_LIBDIR=lib \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
        -DLCMS2_BUILD_SHARED=OFF \
        -DLCMS2_BUILD_STATIC=ON \
        -DLCMS2_BUILD_TOOLS=OFF \
        -DLCMS2_BUILD_TESTS=OFF
    cmake --build "$BUILD/lcms2" -j"$JOBS"
    cmake --install "$BUILD/lcms2"
    [ -f "$PREFIX/lib/liblcms2.a" ] || die "[$ARCH] lcms2 没装出 liblcms2.a"
    [ -f "$PREFIX/lib/pkgconfig/lcms2.pc" ] || die "[$ARCH] lcms2 没装出 lcms2.pc"
    # 标记带版本：换了 LCMS2_VER 旧标记必须失效（ensure_tar 会重解源码，
    # 但 is_done 不比对配方时会把旧 .a 当已完成）。
    mark_done lcms2 "$LCMS2_VER"
}

# FFmpeg 的 https 需要 TLS 后端。NDK 不导出 OpenSSL / BoringSSL 的头和库，
# 所以单独编一份静态 mbedTLS（FFmpeg 自带 `libavformat/tls_mbedtls.c`）。
# 证书校验策略见 docs/M2-ANDROID.md：局域网 NAS 多为自签，播放器侧先不强制。
build_mbedtls() {
    if is_done mbedtls; then
        log "[$ARCH] mbedtls 已构建"
        return 0
    fi
    command -v cmake >/dev/null || die "找不到 cmake（mbedTLS 用 CMake 构建）"
    log "[$ARCH] 构建 mbedtls（静态，给 FFmpeg 的 https）"
    local abi
    case "$ARCH" in
        arm64) abi=arm64-v8a ;;
        armeabi-v7a) abi=armeabi-v7a ;;
        x86_64) abi=x86_64 ;;
        *) die "不支持的 arch：$ARCH" ;;
    esac
    rm -rf "$BUILD/mbedtls"
    cmake -S "$MBEDTLS_SRC" -B "$BUILD/mbedtls" \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" \
        -DANDROID_PLATFORM="android-$API" \
        -DCMAKE_C_COMPILER="$CC" \
        -DCMAKE_INSTALL_PREFIX="$PREFIX" \
        -DCMAKE_INSTALL_LIBDIR=lib \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
        -DENABLE_PROGRAMS=OFF \
        -DENABLE_TESTING=OFF \
        -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
        -DUSE_STATIC_MBEDTLS_LIBRARY=ON \
        -DMBEDTLS_FATAL_WARNINGS=OFF
    cmake --build "$BUILD/mbedtls" -j"$JOBS"
    cmake --install "$BUILD/mbedtls"
    mark_done mbedtls
}

build_ffmpeg() {
    # 配方进标记：GPL / DVD 参数变了旧产物必须失效（老标记只记 API 会短路复用）。
    local recipe="ffmpeg n9.0.2 gpl dvdnav pkgstatic"
    if is_done ffmpeg "$recipe"; then
        log "[$ARCH] ffmpeg 已构建"
        return 0
    fi
    log "[$ARCH] 构建 ffmpeg（GPL，静态）"
    rm -rf "$BUILD/ffmpeg"
    mkdir -p "$BUILD/ffmpeg"
    (
        cd "$BUILD/ffmpeg"
        # macOS 自带 bash 3.2：空数组展开会撞 set -u，用普通字符串。
        x86asm_flag=
        if [ "$ARCH" = "x86_64" ]; then x86asm_flag=--disable-x86asm; fi
        # Android 的 https 依赖 mbedTLS（Apache-2.0，归 version3）。
        # GPL 构建解锁 dvdvideo demuxer（依赖 libdvdnav / libdvdread，
        # DVD ISO 的导航播放路径）。
        #
        # 不要加 --enable-small：包体从 28.0 降到 22.8 MiB，但 -Os 让 4K HEVC
        # 软解跑不动——P5 必须软解，实测 17.5 秒掉 314 帧（-O3 是 1 帧）。
        #
        # 交叉模式下 configure 默认找 <cross_prefix>pkg-config（目标平台
        # wrapper），找不到就把整套 pkg-config 检测置 false；.pc 都在目标
        # prefix（PKG_CONFIG_LIBDIR 已指），宿主 pkg-config 读目标 .pc 是
        # 交叉惯例，显式指定。
        # 静态链接必须给 pkg-config 传 --static：否则 Requires.private 被忽略，
        # mbedtls 只链到 tls 层（libmbedtls.a），crypto / x509 两个静态库缺失，
        # libmpv 链接后留 mbedtls_ctr_drbg_random 等未定义符号，运行期 dlopen
        # 直接失败（configure 的 static 构建提示就是这条）。
        "$FFMPEG_SRC/configure" \
            --prefix="$PREFIX" \
            --target-os=android \
            --enable-cross-compile \
            --cross-prefix="$ARCH_TRIPLE-" \
            --cc="$CC" \
            --cxx="$CXX" \
            --ar="$AR" \
            --ranlib="$RANLIB" \
            --nm="$NM" \
            --strip="$STRIP" \
            --arch="$FFMPEG_ARCH" \
            --cpu="$FFMPEG_CPU" \
            --sysroot="$SYSROOT" \
            --enable-static \
            --disable-shared \
            --enable-pic \
            --disable-autodetect \
            --pkg-config=pkg-config \
            --pkg-config-flags=--static \
            --enable-zlib \
            --enable-mbedtls \
            --enable-libdvdnav \
            --enable-libdvdread \
            --enable-jni \
            --enable-mediacodec \
            --disable-vulkan \
            --enable-gpl \
            --enable-version3 \
            --disable-nonfree \
            --disable-doc \
            --disable-programs \
            --disable-stripping \
            --disable-debug \
            --disable-muxers \
            --disable-encoders \
            --disable-devices \
            --enable-encoder=mjpeg,png \
            --enable-muxer=mov,matroska,mpegts \
            --extra-cflags="-I$PREFIX/include -fPIC" \
            --extra-ldflags="-L$PREFIX/lib -Wl,-z,max-page-size=16384" \
            $x86asm_flag
        make -j"$JOBS"
        make install
    )
    mark_done ffmpeg "$recipe"
}

build_mpv() {
    local -a opts=(
        -Dcplayer=false
        -Dlibmpv=true
        # GPL 构建：meson 里 dvdnav / dvda 特征受 GPL 开关门控
        # （require(get_option('gpl'))），关掉就没有 DVD 导航路径。
        -Dgpl=true
        -Ddvdnav=enabled
        -Ddvda=enabled
        -Dlibbluray=enabled
        -Dlibcurl=disabled
        -Dlua=disabled
        -Diconv=disabled
        -Degl-android=enabled
        -Dgl=enabled
        -Dvulkan=disabled
        -Dmanpage-build=disabled
        -Dbuild-date=false
        -Dtests=false
        # mpv 自己的 lcms2 也开：和 macOS 端对齐。DVPlayer 走 gpu-next render
        # API，ICC 实际由 libplacebo 做；mpv 自带的 lcms2 只服务老 gpu VO 的
        # ICC 路径，开着对播放行为无影响（静态库反正已随 libplacebo 链进来，
        # 体积增加很小）。必须显式写：lcms2 特征默认 auto，不写死的话 prefix
        # 里有没有 lcms2.pc 会悄悄改变链接结果，配方就不确定了。
        -Dlcms2=enabled
        # Android 视频硬解直通：ffmpeg 把解码帧直接渲染进 AImageReader 的
        # EGLImage（GL_TEXTURE_EXTERNAL_OES），不需要 vo=gpu / --gpu-context=android，
        # vo=libmpv 下也能用（文档里此前以为必须 vo=gpu 才支持 mediacodec 硬解）。
        # 默认 auto，显式打开以免 NDK 头检测差异；缺 NdkImageReader.h 时 meson 会报错。
        -Dandroid-media-ndk=enabled
    )
    # 配方里带上 commit：换了 MPV_COMMIT 会重建（ensure_tar 同名包也会重解）。
    # 还要带 ffmpeg / libplacebo 产物 stamp：libmpv 静态链 libavformat.a 和
    # libplacebo，ffmpeg / libplacebo 重建后 mpv 不重链就会把旧产物冻进
    # libmpv.so——x86_64 的 https 缺失就是 ffmpeg 这条漏的，libplacebo 从
    # lcms=disabled 改 enabled 同理（不重链的话 lcms 白开）。
    # 还要带仓库补丁指纹：patches/mpv/*.patch 变了源码树就变了，不带的话
    # 旧标记会让打补丁后的首次构建被「已构建」短路跳过。
    local ff_stamp
    ff_stamp="$(cat "$PREFIX/.done/ffmpeg" 2>/dev/null) $(file_mtime "$PREFIX/lib/libavformat.a")"
    local lp_stamp
    lp_stamp="$(cat "$PREFIX/.done/libplacebo" 2>/dev/null)"
    local patch_stamp="" p
    for p in "$ROOT"/patches/mpv/*.patch; do
        [ -e "$p" ] || continue
        patch_stamp="$patch_stamp$(cksum <"$p" | awk '{print $1}')"
    done
    local recipe="mpv $MPV_COMMIT $patch_stamp $ff_stamp $lp_stamp ${opts[*]}"
    if is_done mpv "$recipe"; then
        log "[$ARCH] mpv 已构建"
        return 0
    fi
    log "[$ARCH] 构建 mpv（libmpv.so，GPL）"
    rm -rf "$BUILD/mpv"
    # 只在 mpv 这一个工程上挂 libc++ 静态库，避免给 freetype/XML 那些小工具也塞进去。
    # 用 cross file 是因为 meson 的 -D 参数不会把逗号拆成数组。
    cp "$CROSS" "$CROSS_MPV"
    {
        echo
        echo '[built-in options]'
        printf 'c_link_args = ['
        sep=
        for archive in ${CXX_STATIC_ARCHIVES//,/ }; do
            printf "%s'%s'" "$sep" "$archive"
            sep=', '
        done
        echo ']'
    } >>"$CROSS_MPV"
    # DOVI RPU 侧通道（video/decode/dovi_rpu.c）需要 FFmpeg 内部头
    # （dovi_rpu.h / h2645_parse.h / hevc/hevc.h），它们不随 prefix 安装，
    # 以钉版源码树为权威。build_mpv 是最后一步构建，此 export 不泄漏。
    export CFLAGS="${CFLAGS:-} -I$FFMPEG_SRC"
    # 内部头 include 链（h2645_parse.h → get_bits.h）依赖 ffmpeg config.h 的
    # HAVE_FAST_64BIT 宏；config.h 不随 prefix 安装，且 mpv 自己的 config.h
    # 在 -I 序里更靠前（同名遮蔽），include 不进来，只能显式传宏。该宏纯按
    # 架构决定（configure 的 fast_64bit_if_any 名单），与 ffmpeg 检测结果一致。
    case "$ARCH" in
        arm64|x86_64) export CFLAGS="$CFLAGS -DHAVE_FAST_64BIT=1" ;;
        armeabi-v7a)  export CFLAGS="$CFLAGS -DHAVE_FAST_64BIT=0" ;;
        *)            die "未知 ARCH：$ARCH" ;;
    esac
    meson setup "$BUILD/mpv" "$MPV_SRC" \
        --prefix="$PREFIX" \
        --cross-file="$CROSS_MPV" \
        --buildtype=release \
        --default-library=shared \
        --prefer-static \
        --wrap-mode=nodownload \
        "${opts[@]}"
    ninja -C "$BUILD/mpv" -j"$JOBS"
    ninja -C "$BUILD/mpv" install
    mark_done mpv "$recipe"
}

verify() {
    local so=$PREFIX/lib/libmpv.so
    [ -f "$so" ] || die "[$ARCH] 没生成 libmpv.so"
    # P5 的 DV 整形靠 libplacebo 的 DOVI：mpv 的 mp_image.c 用 PL_HAVE_DOVI
    # 门控整段 DV 元数据映射，配置漂了不会报错，只是 P5 静默发紫。这里硬查。
    grep -q '^#define PL_HAVE_DOVI 1' "$PREFIX/include/libplacebo/config.h" ||
        die "[$ARCH] libplacebo 没开 DOVI（DV 映射会被编掉，P5 发紫）"
    printf '  libplacebo DOVI 已开启\n'
    # lcms 同理：编掉了运行期每次播放都打 ERROR「compiled without LittleCMS 2
    # support!」，应用侧会把它当播放失败原因弹出来。
    grep -q '^#define PL_HAVE_LCMS 1' "$PREFIX/include/libplacebo/config.h" ||
        die "[$ARCH] libplacebo 没开 lcms2（ICC 分支被编掉，运行期刷 LittleCMS 报错）"
    printf '  libplacebo lcms2 已开启\n'
    # DVD 导航硬查：libmpv.so 里必须有 libdvdnav 的符号（dvdnav_open2），
    # 配置漂了不会报错，只是 DVD ISO 静默走不了导航路径。符号硬查仅在 .so
    # 未 strip 时执行：本函数末尾会 strip，复跑且全组件 is_done 短路时 .so
    # 已没有 .symtab，nm 找不到符号会误判——此时 .done 指纹已记录「按同一
    # 配方构建过」，跳过并打一行说明即可。不用 grep -q 管道：set -o pipefail
    # 下 grep 命中提前关管道会让 readelf / nm 吃 SIGPIPE 误判。
    # 「已 strip」与「工具异常」要分开：readelf 对不可读文件（空文件 / 非
    # ELF / 不存在）返回非零且输出为空，而可读 ELF 必有节表——所以空输出
    # 只能是工具 / 文件异常，必须显式失败，不能混进「已 strip」的正常跳过。
    local rc=0
    elf_sections=$("$TOOLCHAIN/bin/llvm-readelf" -S "$so" 2>/dev/null) || rc=$?
    if [ "$rc" -ne 0 ] || [ -z "$elf_sections" ]; then
        die "[$ARCH] llvm-readelf 读取 $so 节表失败（退出码 ${rc}，输出为空）：可能是工具异常或文件不可读"
    fi
    case "$elf_sections" in
        *.symtab*)
            nm_symbols=$("$TOOLCHAIN/bin/llvm-nm" --defined-only "$so" 2>/dev/null)
            case "$nm_symbols" in
                *dvdnav_open2*) ;;
                *) die "[$ARCH] libmpv.so 里没有 dvdnav 符号（DVD 导航被编掉）" ;;
            esac
            printf '  dvdnav 符号已链入\n'
            ;;
        *)
            printf '  （.so 已 strip，无符号表，跳过 dvdnav 符号硬查；.done 指纹已记录按此配方构建过）\n'
            ;;
    esac
    # FFmpeg 默认带 -g，静态链进来后 .so 有 29MB 调试信息；先剥掉再校验。
    "$STRIP" --strip-unneeded "$so"
    log "[$ARCH] 校验 $so"
    "$TOOLCHAIN/bin/llvm-readelf" -d "$so" | awk '/NEEDED/ { print "  NEEDED " $NF }'
    # LOAD 段对齐检查。readelf 空输出必须显式失败：旧实现 min_align 初始化为
    # 大数，readelf 输出为空（工具异常 / 文件不可读）时循环零次、检查静默通过，
    # 失去把关意义。strip 只移除符号表与调试段、不动 program headers，合法 .so
    # 必有 LOAD 段，不存在「文件正常但无 LOAD 段可查」的场景，空输出一律报错。
    local aligns
    rc=0
    aligns=$("$TOOLCHAIN/bin/llvm-readelf" -lW "$so" | awk '$1 == "LOAD" { print $NF }') || rc=$?
    if [ "$rc" -ne 0 ]; then
        die "[$ARCH] llvm-readelf 读取 $so 程序头失败（退出码 ${rc}）：可能是工具异常或文件不可读"
    fi
    if [ -z "$aligns" ]; then
        die "[$ARCH] llvm-readelf 执行成功但 $so 没有解析出任何 LOAD 段：文件不是合法共享库或工具异常"
    fi
    local min_align= a v
    while IFS= read -r a; do
        [ -n "$a" ] || continue
        v=$((16#${a#0x}))
        if [ -z "$min_align" ] || [ "$v" -lt "$min_align" ]; then
            min_align=$v
        fi
    done <<<"$aligns"
    [ -n "$min_align" ] || die "[$ARCH] 未能从 llvm-readelf 输出解析出 LOAD 对齐值（工具异常）"
    # 16KB 页只出现在 64 位 API 35+ 设备；32 位 ARM 永远 4KB 页，v7a 只校 4KB。
    local want=16384
    [ "$ARCH" = "armeabi-v7a" ] && want=4096
    [ "$min_align" -ge "$want" ] ||
        die "[$ARCH] LOAD 对齐 $(printf 0x%x "$min_align") < $(printf 0x%x "$want")"
    printf '  LOAD align >= 0x%x\n' "$want"
    ls -lh "$so"
}

# ---------------------------------------------------------------- 主流程
for arch in $ARCHES; do
    arch_setup "$arch"

    meson_dep freetype "$SRC/freetype" \
        -Dbrotli=disabled -Dbzip2=disabled -Dpng=disabled \
        -Dharfbuzz=disabled -Dzlib=disabled -Dtests=disabled

    # minimum 会关掉 push parser，而 fontconfig 的 fcxml.c 要用
    # xmlCreatePushParserCtxt / xmlParseChunk，必须把 push 单独打开。
    meson_dep libxml2 "$SRC/libxml2" \
        -Dminimum=true \
        -Dpush=enabled -Dreader=enabled -Dsax1=enabled \
        -Diso8859x=enabled -Dpattern=enabled

    meson_dep fribidi "$SRC/fribidi" -Dtests=false -Ddocs=false

    meson_dep harfbuzz "$SRC/harfbuzz" \
        -Dtests=disabled -Ddocs=disabled -Dutilities=disabled \
        -Dglib=disabled -Dgobject=disabled -Dcairo=disabled -Dicu=disabled \
        -Dfreetype=disabled -Dgraphite=disabled -Dgraphite2=disabled \
        -Draster=disabled -Dvector=disabled -Dgpu=disabled -Dsubset=disabled

    # libunibreak 只有 autotools（没有 meson.build）。
    autotools_dep libunibreak "$SRC/libunibreak" \
        --with-pic --enable-static --disable-shared

    meson_dep fontconfig "$SRC/fontconfig" \
        -Ddoc=disabled -Dtests=disabled -Dtools=disabled -Dnls=disabled \
        -Dxml-backend=libxml2 -Dcache-build=disabled

    autotools_dep libass "$LIBASS_SRC" \
        --with-pic --enable-static --disable-shared \
        --enable-fontconfig --enable-libunibreak --disable-asm

    meson_dep libudfread "$SRC/libudfread"

    meson_dep libbluray "$SRC/libbluray" \
        -Denable_tools=false -Denable_examples=false -Denable_docs=false \
        -Dbdj_jar=disabled \
        -Dfreetype=enabled -Dfontconfig=enabled -Dlibxml2=enabled

    build_libdovi

    # lcms2 必须在 libplacebo 之前：libplacebo 的 meson 按 -Dlcms=enabled
    # 硬依赖 lcms2.pc，缺了直接配置失败（不会静默降级）。
    build_lcms2

    # DOVI 必须开：P5 是 IPTPQc2，关掉会直接渲染成绿紫（A5 实测踩过）。
    # lcms 必须开：关了 libplacebo 的 ICC 分支整段编掉，运行期每次播放都会
    # 打 ERROR「libplacebo compiled without LittleCMS 2 support!」（mpv 的
    # gpu-next 经 update_icc_opts 必调 pl_icc_update 一次），应用侧会把它
    # 当成播放失败原因弹出来；内嵌 ICC 的视频也拿不到正确色域。
    meson_dep libplacebo "$LIBPLACEBO_SRC" \
        -Dvulkan=disabled -Ddemos=false -Dtests=false -Dbench=false \
        -Dfuzz=false -Dlcms=enabled -Ddovi=enabled -Dlibdovi=enabled

    build_mbedtls

    # DVD 导航栈：libdvdread 先装（libdvdnav 按 pkg-config 找它）。
    # libdvdcss 关掉：ISO 镜像不走 CSS 解密。
    meson_dep libdvdread "$SRC/libdvdread" \
        -Dlibdvdcss=disabled -Denable_docs=false
    meson_dep libdvdnav "$SRC/libdvdnav" \
        -Denable_docs=false -Denable_examples=false

    build_ffmpeg
    build_mpv
    verify
    if [ "$stage" -eq 1 ]; then
        case "$ARCH" in
            arm64) ABI=arm64-v8a ;;
            armeabi-v7a) ABI=armeabi-v7a ;;
            x86_64) ABI=x86_64 ;;
        esac
        DEST=$ROOT/apps/android/core/src/main/jniLibs/$ABI
        mkdir -p "$DEST"
        cp "$PREFIX/lib/libmpv.so" "$DEST/libmpv.so"
        echo "  -> $DEST/libmpv.so"
        # 头文件也一起同步：upstream 改过 render API 的枚举（比如
        # MPV_RENDER_PARAM_RENDERER），陈旧的 vendored 头会编不过或者悄悄用错值。
        INCDEST=$ROOT/apps/android/player-mpv/src/main/cpp/include/mpv
        mkdir -p "$INCDEST"
        cp "$PREFIX"/include/mpv/client.h "$PREFIX"/include/mpv/render.h \
            "$PREFIX"/include/mpv/render_gl.h "$INCDEST"/
        echo "  -> $INCDEST/*.h"
    fi
done

log "完成"
for arch in $ARCHES; do
    echo "  $WORK/$arch/prefix/lib/libmpv.so"
done
