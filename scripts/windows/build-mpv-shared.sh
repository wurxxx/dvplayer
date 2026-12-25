#!/usr/bin/env bash
# 自建 Windows 版 mpv：共享链接的 FFmpeg + libplacebo + libass + libbluray + mpv。
#
# 为什么自建：官方 shinchiro 构建把全部解码器 / 滤镜静态塞进一个 116 MB 的
# mpv.exe。共享链接后 mpv.exe 只有几 MB，FFmpeg 按需加载，整个 mpv\ 目录明显
# 变小（数据见 docs/adr/0012-windows-libmpv-backend.md）。
#
# 版本和 scripts/build-deps-macos.sh 对齐：
#   FFmpeg n9.0.2 / libplacebo v7.387.0 / libass 0.17.4 / libbluray 1.5.0 /
#   libudfread 1.2.0 / mpv 1eb941f（gpu-next render API）。
# Windows 额外要：
#   libdvdcss 1.6.0  —— DVD CSS 解密（libdvdread 依赖；MSYS2 mingw64 仓库没有，自建）
#   libdvdnav 7.0.0  —— 盘内 DVD 菜单（dvdnav://，GPL）
#   libdovi          —— libplacebo 的 DV 元数据（MSYS2 包）
#   Lua 5.2.4        —— mpv 的 --script（原盘章节探测用），静态链接
#
# 用法（MSYS2 MINGW64，路径是 MSYS 风格）：
#   /d/msys64/usr/bin/bash -lc "/d/dvplayer/scripts/windows/build-mpv-shared.sh"
#
# 环境变量：ROOT / PREFIX / SRC / DL / OUT / JOBS。
set -euo pipefail
export LC_ALL=C

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
PREFIX=${PREFIX:-$ROOT/prefix-win}
SRC=${SRC:-$ROOT/build/src-win}
DL=${DL:-$ROOT/build/dl}
OUT=${OUT:-$ROOT/out/mpv-shared}
JOBS=${JOBS:-$(nproc)}

# MSYS2 的 mingw64 工具链固定在 PATH 最前面；/usr/bin 给 make / tar / awk。
export PATH="/mingw64/bin:/usr/bin:/bin:${PATH:-}"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
unset PKG_CONFIG_LIBDIR 2>/dev/null || true

FFMPEG_TAG=n9.0.2
PLACEBO_TAG=v7.387.0
LIBASS_VER=0.17.4
UDFREAD_VER=1.2.0
BLURAY_VER=1.5.0
DVDCSS_VER=1.6.0
DVDREAD_VER=7.0.0
DVDNAV_VER=7.0.0
LUA_VER=5.2.4
MPV_COMMIT=1eb941f

step() { printf '\n===== %s\n' "$*"; }

mkdir -p "$PREFIX" "$SRC" "$DL" "$OUT"

# 同一个 prefix 上只允许一个构建在跑（configure / ninja 并发会互相踩）。
LOCK="$SRC/.mpv-shared.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "另一个构建正在跑（$LOCK）。确认没有之后删掉这个目录再重试。" >&2
  exit 1
fi
trap 'rmdir "$LOCK" 2>/dev/null || true' EXIT

# ------------------------------------------------------------ 源码包
ensure_tar() { # dir tarball url
  local dir=$1 tar=$2 url=$3
  if [ -d "$SRC/$dir" ] && [ -n "$(ls -A "$SRC/$dir" 2>/dev/null)" ]; then
    return 0
  fi
  mkdir -p "$SRC/$dir" "$DL"
  if [ ! -f "$DL/$tar" ]; then
    step "下载 $tar"
    curl -L --fail --retry 3 --retry-delay 3 --max-time 900 -o "$DL/$tar" "$url"
  fi
  tar -xf "$DL/$tar" -C "$SRC/$dir" --strip-components=1
}

ensure_git() { # dir repo tag submodule...
  local dir=$1 repo=$2 tag=$3
  shift 3
  if [ -d "$SRC/$dir/.git" ]; then
    return 0
  fi
  step "clone $repo $tag"
  rm -rf "${SRC:?}/$dir"
  git clone --depth 1 --branch "$tag" "$repo" "$SRC/$dir"
  local sm
  for sm in "$@"; do
    git -C "$SRC/$dir" submodule update --init --depth 1 "$sm"
  done
}

# 与 macOS 相同的三份源码。打包机 / CI 可以先上传 src-win.tar.gz（解在这里），
# 没有就按固定版本从上游拉。
if [ ! -d "$SRC/ffmpeg" ]; then
  if [ -f "$ROOT/src-win.tar.gz" ]; then
    step "解压 src-win.tar.gz"
    tar -xzf "$ROOT/src-win.tar.gz" -C "$SRC"
  fi
fi

[ -d "$SRC/ffmpeg" ] || ensure_tar ffmpeg "ffmpeg-${FFMPEG_TAG#n}.tar.xz" \
  "https://ffmpeg.org/releases/ffmpeg-${FFMPEG_TAG#n}.tar.xz"
[ -d "$SRC/mpv" ] || ensure_tar mpv "mpv-${MPV_COMMIT}.tar.gz" \
  "https://github.com/mpv-player/mpv/archive/${MPV_COMMIT}.tar.gz"
[ -d "$SRC/libplacebo" ] || ensure_git libplacebo \
  https://code.videolan.org/videolan/libplacebo.git "$PLACEBO_TAG" \
  3rdparty/fast_float 3rdparty/jinja 3rdparty/markupsafe 3rdparty/glad \
  3rdparty/Vulkan-Headers
[ -d "$SRC/libass-${LIBASS_VER}" ] || ensure_tar "libass-${LIBASS_VER}" \
  "libass-${LIBASS_VER}.tar.xz" \
  "https://github.com/libass/libass/releases/download/${LIBASS_VER}/libass-${LIBASS_VER}.tar.xz"

ensure_tar libudfread "libudfread-${UDFREAD_VER}.tar.xz" \
  "https://download.videolan.org/pub/videolan/libudfread/libudfread-${UDFREAD_VER}.tar.xz"
ensure_tar libbluray "libbluray-${BLURAY_VER}.tar.xz" \
  "https://download.videolan.org/pub/videolan/libbluray/${BLURAY_VER}/libbluray-${BLURAY_VER}.tar.xz"
ensure_tar libdvdcss "libdvdcss-${DVDCSS_VER}.tar.xz" \
  "https://download.videolan.org/pub/videolan/libdvdcss/${DVDCSS_VER}/libdvdcss-${DVDCSS_VER}.tar.xz"
ensure_tar libdvdread "libdvdread-${DVDREAD_VER}.tar.xz" \
  "https://download.videolan.org/pub/videolan/libdvdread/${DVDREAD_VER}/libdvdread-${DVDREAD_VER}.tar.xz"
ensure_tar libdvdnav "libdvdnav-${DVDNAV_VER}.tar.xz" \
  "https://download.videolan.org/pub/videolan/libdvdnav/${DVDNAV_VER}/libdvdnav-${DVDNAV_VER}.tar.xz"
ensure_tar lua-${LUA_VER} "lua-${LUA_VER}.tar.gz" \
  "https://www.lua.org/ftp/lua-${LUA_VER}.tar.gz"

# 源码包没有 git 元数据，mpv 的 MPV_VERSION 会是 0.42.0-UNKNOWN；换成固定串，
# 日志和「关于」页里能看出是哪次构建。
if [ -f "$SRC/mpv/MPV_VERSION" ] && grep -q UNKNOWN "$SRC/mpv/MPV_VERSION"; then
  printf '0.42.0-%s' "$MPV_COMMIT" > "$SRC/mpv/MPV_VERSION"
fi

# ---------------------------------------------------------------- FFmpeg
# 和 macOS 一样只留解码 / 封装 / 基础滤镜，不编程序、不链接外部编解码库；
# Windows 额外开 D3D11VA / DXVA2 硬解和 SChannel（HTTPS 流），
# dav1d 走 MSYS2 的共享库（AV1 软解性能）。
if [ -f "$PREFIX/lib/pkgconfig/libavcodec.pc" ]; then
  step "FFmpeg 已安装，跳过"
else
  step "FFmpeg $FFMPEG_TAG"
  cd "$SRC/ffmpeg"
  if [ ! -f config.h ]; then
    ./configure \
      --prefix="$PREFIX" \
      --target-os=mingw32 \
      --arch=x86_64 \
      --disable-autodetect \
      --disable-doc \
      --disable-debug \
      --disable-programs \
      --enable-shared \
      --disable-static \
      --enable-d3d11va \
      --enable-dxva2 \
      --enable-schannel \
      --enable-zlib \
      --enable-libdav1d \
      --enable-encoder=png \
      --enable-decoder=png
  fi
  make -j"$JOBS"
  make install
fi

# ------------------------------------------------------------- libplacebo
# 只留 D3D11：Windows 的 gpu-next 走 d3d11，不需要 Vulkan / OpenGL。
# shaderc 必须开：libplacebo 的 D3D11 后端要它把内置 GLSL 编成 SPIR-V，
# 关掉的话运行时会报「Failed initializing any SPIR-V compiler」、拿不到
# D3D11 上下文（gpu-next 直接失败）。libdovi 和 mpv 一样解析 DV 元数据。
# lcms 必须开：编掉了 libplacebo 的 ICC 分支，运行期每次播放都打 ERROR
# 「libplacebo compiled without LittleCMS 2 support!」（mpv gpu-next 经
# update_icc_opts 必调一次 pl_icc_update）。lcms2 由 MSYS2 的
# mingw-w64-x86_64-lcms2 提供（见 .github/workflows/windows.yml 的安装清单），
# libplacebo.dll 链上后，下面 collect 的 ldd 扫描会自动把 lcms2.dll 收进产物。
# 守卫不能只看 .pc 在不在：老 prefix 是 -Dlcms=disabled 编的，.pc 也在，照旧
# 跳过就让新的 -Dlcms=enabled 不生效，运行期每次播放照旧刷 LittleCMS ERROR。
# 对齐 Android 端（stamp 带开关 + verify() 查 PL_HAVE_LCMS）：再核 config.h
# 里的 PL_HAVE_LCMS，不满足就当没装、走重编。
if [ -f "$PREFIX/lib/pkgconfig/libplacebo.pc" ] \
  && grep -q '^#define PL_HAVE_LCMS 1' "$PREFIX/include/libplacebo/config.h" 2>/dev/null; then
  step "libplacebo 已安装（lcms 已开），跳过"
else
  step "libplacebo $PLACEBO_TAG"
  cd "$SRC/libplacebo"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    -Ddefault_library=shared \
    -Dvulkan=disabled \
    -Dopengl=disabled \
    -Dd3d11=enabled \
    -Dglslang=disabled \
    -Dshaderc=enabled \
    -Dlcms=enabled \
    -Dlibdovi=enabled \
    -Ddovi=enabled \
    -Ddemos=false \
    -Dtests=false
  meson compile -C _build
  meson install -C _build
fi

# ----------------------------------------------------------------- libass
# 字体交给 DirectWrite（Windows 原生），不链 fontconfig：
# 少了 glib / pcre / intl 一串 DLL，也不用管 fonts.conf 的编译期路径。
if [ -f "$PREFIX/lib/pkgconfig/libass.pc" ]; then
  step "libass 已安装，跳过"
else
  step "libass $LIBASS_VER"
  cd "$SRC/libass-${LIBASS_VER}"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    -Ddefault_library=shared \
    -Dfontconfig=disabled \
    -Ddirectwrite=enabled \
    -Dcoretext=disabled \
    -Dtest=disabled \
    -Dcompare=disabled \
    -Dprofile=disabled \
    -Dfuzz=disabled
  meson compile -C _build
  meson install -C _build
fi

# ------------------------------------------------- libudfread / libbluray
if [ -f "$PREFIX/lib/pkgconfig/libbluray.pc" ]; then
  step "libbluray 已安装，跳过"
else
  step "libudfread $UDFREAD_VER"
  cd "$SRC/libudfread"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared
  meson compile -C _build
  meson install -C _build

  # BD-J 要 JVM + jar，关掉；元数据 / 字体也关，只留 ISO 读取和 HDMV 导航。
  step "libbluray $BLURAY_VER"
  cd "$SRC/libbluray"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Dbdj_jar=disabled \
    -Dlibxml2=disabled \
    -Dfreetype=disabled \
    -Dfontconfig=disabled \
    -Denable_tools=false \
    -Denable_examples=false \
    -Denable_docs=false
  meson compile -C _build
  meson install -C _build
fi

# ------------------------------------------------------------- libdvdcss
# MSYS2 的 mingw64 仓库没有 libdvdcss（1.6.0 起只剩 ucrt64 / clang64 /
# clangarm64 变体），和下面的 libdvdread / libdvdnav 一样自己编。装出来的
# libdvdcss.pc 在 $PREFIX 里，供 libdvdread 的 -Dlibdvdcss=enabled 经
# pkg-config 找到。
if [ -f "$PREFIX/lib/pkgconfig/libdvdcss.pc" ]; then
  step "libdvdcss 已安装，跳过"
else
  step "libdvdcss $DVDCSS_VER"
  cd "$SRC/libdvdcss"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Denable_docs=false \
    -Denable_examples=false
  meson compile -C _build
  meson install -C _build
fi

# ------------------------------------------------- libdvdread / libdvdnav
# MSYS2 的 mingw64 仓库里没有这两个包（只有 clang64 / ucrt64），自己编。
# DVD 的盘内菜单走 dvdnav（mpv 的 dvdnav://），需要 GPL 构建。
if [ -f "$PREFIX/lib/pkgconfig/dvdnav.pc" ]; then
  step "libdvdnav 已安装，跳过"
else
  # 7.0.0 起两个库都改成 meson 了（不再是 autotools）。
  step "libdvdread $DVDREAD_VER"
  cd "$SRC/libdvdread"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Dlibdvdcss=enabled
  meson compile -C _build
  meson install -C _build

  step "libdvdnav $DVDNAV_VER"
  cd "$SRC/libdvdnav"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Denable_docs=false \
    -Denable_examples=false
  meson compile -C _build
  meson install -C _build
fi

# ------------------------------------------------------------------- Lua
# mpv 只认 5.1 / 5.2 / LuaJIT；MSYS2 的 mingw64 只有 5.4。静态链进 mpv.exe，
# 不额外带 lua52.dll。
if [ -f "$PREFIX/lib/liblua52.a" ]; then
  step "Lua 已安装，跳过"
else
  step "Lua $LUA_VER"
  cd "$SRC/lua-${LUA_VER}/src"
  rm -f ./*.o liblua52.a
  # 注意 linit（luaL_openlibs 在里面）：漏了它 mpv 链接会因为找不到这个符号失败。
  for f in lapi lcode lctype ldebug ldo ldump lfunc lgc linit llex lmem lobject \
           lopcodes lparser lstate lstring ltable ltm lundump lvm lzio \
           lauxlib lbaselib lbitlib lcorolib ldblib liolib lmathlib loadlib \
           loslib lstrlib ltablib; do
    gcc -O2 -DLUA_USE_WINDOWS -I. -c "$f.c"
  done
  ar rcs liblua52.a ./*.o
  mkdir -p "$PREFIX/lib/pkgconfig" "$PREFIX/include"
  cp liblua52.a "$PREFIX/lib/"
  cp lua.h luaconf.h lualib.h lauxlib.h "$PREFIX/include/"
  cat > "$PREFIX/lib/pkgconfig/lua52.pc" <<EOF
prefix=$PREFIX
libdir=\${prefix}/lib
includedir=\${prefix}/include

Name: Lua
Description: Lua language engine
Version: $LUA_VER
Libs: -L\${libdir} -llua52
Libs.private: -lm
Cflags: -I\${includedir}
EOF
fi

# ------------------------------------------------------------------- mpv
# gpu-next + d3d11（DV P7 FEL 合成走这条路），GPL 打开才有 dvdnav。
# 其余能关的都关：不编 Vulkan / OpenGL / Wayland / X11 / 各种音频后端，
# 音频用 WASAPI（Windows 自带）。
# lcms2 例外——开着：libplacebo 的 ICC 已依赖 lcms2（MSYS2 包），mpv 自己的
# lcms2 与 macOS 端对齐；mpv.exe 会链上 lcms2.dll，下面 collect 的 ldd
# 扫描自动收进产物目录。
MPV_STAMP="$PREFIX/lib/pkgconfig/mpv.pc"
if [ -f "$PREFIX/bin/mpv.exe" ] \
  && [ "$(cat "$PREFIX/.mpv-commit" 2>/dev/null)" = "$MPV_COMMIT" ] \
  && [ "$(cat "$PREFIX/.mpv-shared" 2>/dev/null)" = "1" ]; then
  step "mpv 已安装（${MPV_COMMIT}），跳过"
else
  step "mpv $MPV_COMMIT"
  cd "$SRC/mpv"
  rm -rf _build
  meson setup _build . \
    --prefix="$PREFIX" \
    --buildtype=release \
    -Dgpl=true \
    -Dcplayer=true \
    -Dlibmpv=true \
    -Dbuild-date=false \
    -Dd3d11=enabled \
    -Dshaderc=enabled \
    -Dspirv-cross=enabled \
    -Ddirect3d=disabled \
    -Dgl=disabled \
    -Dplain-gl=disabled \
    -Dgl-win32=disabled \
    -Dgl-dxinterop=disabled \
    -Degl-angle=disabled \
    -Degl-angle-lib=disabled \
    -Degl-angle-win32=disabled \
    -Dvulkan=disabled \
    -Dwayland=disabled \
    -Dx11=disabled \
    -Dxv=disabled \
    -Dcocoa=disabled \
    -Dcoreaudio=disabled \
    -Dlibarchive=disabled \
    -Djavascript=disabled \
    -Dcplugins=disabled \
    -Dlua=enabled \
    -Ddvdnav=enabled \
    -Dcdda=disabled \
    -Ddvbin=disabled \
    -Djpeg=enabled \
    -Dzlib=enabled \
    -Dalsa=disabled \
    -Dpulse=disabled \
    -Djack=disabled \
    -Dpipewire=disabled \
    -Dsdl2-audio=disabled \
    -Dsdl2-video=disabled \
    -Dopenal=disabled \
    -Dsndio=disabled \
    -Doss-audio=disabled \
    -Dvaapi=disabled \
    -Dvaapi-win32=disabled \
    -Dvdpau=disabled \
    -Dcaca=disabled \
    -Dgbm=disabled \
    -Ddrm=disabled \
    -Dsixel=disabled \
    -Dvapoursynth=disabled \
    -Drubberband=disabled \
    -Dzimg=disabled \
    -Duchardet=disabled \
    -Dlcms2=enabled \
    -Dlibcurl=disabled \
    -Dsubrandr=disabled
  meson compile -C _build
  meson install -C _build
  echo "$MPV_COMMIT" > "$PREFIX/.mpv-commit"
  echo 1 > "$PREFIX/.mpv-shared"
fi

# ------------------------------------------------------------ 收集运行时
# 把 mpv.exe 依赖的 mingw64 DLL 递归拷到一个目录，运行时和 mpv.exe 在一起，
# 不需要用户装 MSYS2。系统 DLL（kernel32 / d3d11 / dxgi…）不拷。
step "收集运行时到 $OUT"
rm -rf "$OUT"
mkdir -p "$OUT"
cp "$PREFIX/bin/mpv.exe" "$OUT/"
# mpv.com 是控制台包装（盘内标题探测要读 stdout），几十 KB，一起带上。
[ -f "$PREFIX/bin/mpv.com" ] && cp "$PREFIX/bin/mpv.com" "$OUT/"
# 进程内后端的 dll 也一起带上（很小，-Backend libmpv 打包时要用）。
[ -f "$PREFIX/bin/libmpv-2.dll" ] && cp "$PREFIX/bin/libmpv-2.dll" "$OUT/"

collect() {
  local queue=() seen=" " bin dll base
  for f in "$OUT"/*.exe "$OUT"/*.dll; do queue+=("$f"); done
  while [ ${#queue[@]} -gt 0 ]; do
    bin=${queue[0]}
    queue=("${queue[@]:1}")
    while read -r dll; do
      [ -n "$dll" ] || continue
      base=$(basename "$dll")
      case "$seen" in *" $base "*) continue ;; esac
      seen="$seen$base "
      [ "$dll" = "$OUT/$base" ] || cp -f "$dll" "$OUT/$base"
      queue+=("$OUT/$base")
    done < <(PATH="$OUT:$PREFIX/bin:/mingw64/bin:/usr/bin:/bin" \
             ldd "$bin" 2>/dev/null | awk '$3 ~ /\.dll$/ && $3 !~ /^\/c\// {print $3}')
  done
}
collect

# 去掉符号表：这些 DLL 不参与调试，体积能再小一截。
step "strip"
for f in "$OUT"/mpv.exe "$OUT"/*.dll; do
  strip --strip-unneeded "$f" 2>/dev/null || true
done

cat > "$OUT/build-info.txt" <<EOF
DVPlayer 的 mpv（共享链接自建）
================================

FFmpeg $FFMPEG_TAG（shared，只用解码 / 封装，D3D11VA + DXVA2 + SChannel + dav1d）
libplacebo $PLACEBO_TAG（仅 D3D11，libdovi + lcms2 ICC）
libass $LIBASS_VER（DirectWrite 字体，不用 fontconfig）
libbluray $BLURAY_VER + libudfread $UDFREAD_VER（无 BD-J）
libdvdcss $DVDCSS_VER + libdvdnav $DVDNAV_VER（GPL，CSS 解密 + 盘内菜单）
Lua $LUA_VER（静态链接，--script 支持）
mpv $MPV_COMMIT（gpu-next + d3d11，GPL）

构建：scripts/windows/build-mpv-shared.sh
EOF

step "done"
ls -l "$OUT" | awk '{printf "%10s  %s\n", $5, $9}'
echo
du -sh "$OUT"
echo
PATH="/usr/bin:/bin" "$OUT/mpv.exe" --version | head -4
