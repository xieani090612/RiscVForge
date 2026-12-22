#!/usr/bin/env bash
#
# 为 Android 交叉编译 QEMU 所需的依赖库。
#
# 只编 QEMU 必需且必须交叉编译的几个：
#   - glib      QEMU 核心依赖（必须）
#   - pixman    像素操作 + VNC（必须）
#   - libpng    VNC 无损压缩（跳过：NDK sysroot 的 zlib 版本与 libpng 期望不符）
#   - libjpeg   VNC JPEG 压缩（可选）
#   - dtc       device tree 编译器（--enable-fdt=system 需要）
#
# zlib 用 NDK 自带的。
#
# 产物统一装到 $PREFIX，QEMU configure 时用 PKG_CONFIG_PATH 指过去。
#
set -euo pipefail

PREFIX="${PREFIX:-$PWD/deps}"
API="${API:-28}"
ABI="${ABI:-arm64-v8a}"
JOBS="${JOBS:-$(nproc)}"
SRC_DIR="${SRC_DIR:-$PWD/dl}"
BUILD_DIR="${BUILD_DIR:-$PWD/build}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

log() { printf '\033[1;35m[deps]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[deps]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[deps] 错误:\033[0m %s\n' "$*" >&2; exit 1; }

[[ -n "${ANDROID_NDK:-}" ]] || die "请设置 ANDROID_NDK"
TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64"
[[ -d "$TOOLCHAIN" ]] || die "NDK toolchain 不存在: $TOOLCHAIN"

case "$ABI" in
    arm64-v8a)  TRIPLE=aarch64-linux-android ;;
    armeabi-v7a) TRIPLE=armv7a-linux-androideabi ;;
    x86_64)     TRIPLE=x86_64-linux-android ;;
    *) die "不支持的 ABI: $ABI" ;;
esac

export CC="$TOOLCHAIN/bin/clang"
export CXX="$TOOLCHAIN/bin/clang++"
export AR="$TOOLCHAIN/bin/llvm-ar"
export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export NM="$TOOLCHAIN/bin/llvm-nm"
export CFLAGS="--target=$TRIPLE$API --sysroot=$TOOLCHAIN/sysroot -O2 -fPIC"
export CXXFLAGS="$CFLAGS"
export LDFLAGS="--target=$TRIPLE$API --sysroot=$TOOLCHAIN/sysroot"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"

mkdir -p "$PREFIX" "$SRC_DIR" "$BUILD_DIR"
log "PREFIX=$PREFIX  API=$API  ABI=$ABI"

# 下载：支持多镜像回退。CI 上某些源（如 cairographics.org）会超时，
# 所以给每个包准备备用 URL，逐个尝试。
fetch() {
    local out="$1"; shift
    [[ -f "$SRC_DIR/$out" ]] && return 0
    log "下载 $out"
    for url in "$@"; do
        if curl -fL --connect-timeout 15 --max-time 300 --retry 2 --retry-delay 2 \
                -o "$SRC_DIR/$out" "$url" 2>/dev/null; then
            # 校验不是空文件/错误页
            if [[ -s "$SRC_DIR/$out" ]]; then
                log "  来自 $(echo "$url" | cut -d/ -f3)"
                return 0
            fi
        fi
        warn "  $(echo "$url" | cut -d/ -f3) 失败，试下一个"
        rm -f "$SRC_DIR/$out"
    done
    die "所有镜像都下载失败: $out"
}

# ---------------------------------------------------------------- dtc
build_dtc() {
    local ver=1.7.0
    local tarball="dtc-$ver.tar.xz"
    [[ -f "$PREFIX/lib/libfdt.a" ]] && { log "dtc 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://mirrors.edge.kernel.org/pub/software/utils/dtc/$tarball" \
        "https://www.kernel.org/pub/software/utils/dtc/$tarball"
    local b="$BUILD_DIR/dtc"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    # dtc 的 Makefile 用 `pkg-config --exists yaml-0.1` 自动判断要不要 YAML 支持。
    # 交叉编译时这个检测查的是**宿主**的 pkg-config：CI 镜像装了 libyaml-dev，
    # 于是 dtc 以为可以用 yaml，但 NDK 的 sysroot 里没有 yaml.h，编译就炸。
    # 解决办法：把 PKG_CONFIG 指到一个永远返回失败的空脚本，强制 NO_YAML=1。
    local fake_pc="$b/fake-pkg-config"
    printf '#!/bin/sh\nexit 1\n' > "$fake_pc"
    chmod +x "$fake_pc"
    # dtc 的 Makefile 里 CPPFLAGS / CFLAGS 都是 `=` 硬赋值（CPPFLAGS = -I libfdt -I .），
    # 命令行传 CPPFLAGS= 或 CFLAGS= 都会整个覆盖掉，导致：
    #   - 传 CPPFLAGS=  → 丢掉 -I libfdt -I .，找不到 libfdt_env.h
    #   - 传 CFLAGS=    → 丢掉 CFLAGS += -DNO_YAML，引用未定义的 dt_to_yaml
    # 正确做法：用 EXTRA_CFLAGS（dtc 的 Makefile 支持），它只追加不覆盖。
    local DTC_EXTRA="$CFLAGS -I$PREFIX/include"
    ( cd "$b"
      make -j"$JOBS" NO_PYTHON=1 PKG_CONFIG="$fake_pc" \
           CC="$CC" AR="$AR" \
           EXTRA_CFLAGS="$DTC_EXTRA" \
           LDFLAGS="$LDFLAGS -L$PREFIX/lib" \
           PREFIX="$PREFIX" install-lib install-includes \
        || { echo "--- dtc make 失败，完整日志 ---"; make NO_PYTHON=1 PKG_CONFIG="$fake_pc" \
             CC="$CC" AR="$AR" EXTRA_CFLAGS="$DTC_EXTRA" \
             LDFLAGS="$LDFLAGS -L$PREFIX/lib" PREFIX="$PREFIX" install-lib 2>&1 | tail -40; exit 1; }
    ) || die "dtc 编译失败"
    [[ -f "$PREFIX/lib/libfdt.a" ]] || die "dtc 编译后没有 libfdt.a"
    # 只保留静态库：Android 上没有 libfdt.so.1，QEMU 若动态链接它会在真机上
    # 加载失败（NEEDED libfdt.so.1 not found）。删掉 .so 后链接器只能静态链接。
    rm -f "$PREFIX/lib"/libfdt.so* "$PREFIX/lib"/libfdt-*.so* 2>/dev/null || true
    log "dtc 完成（仅静态库）"
}

# ---------------------------------------------------------------- pixman
build_pixman() {
    local ver=0.42.2
    local tarball="pixman-$ver.tar.gz"
    [[ -f "$PREFIX/lib/libpixman-1.a" ]] && { log "pixman 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://www.cairographics.org/releases/$tarball" \
        "https://cairographics.org/releases/$tarball" \
        "https://gitlab.freedesktop.org/pixman/pixman/-/archive/pixman-0.42.2/pixman-pixman-0.42.2.tar.gz"
    local b="$BUILD_DIR/pixman"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    # gitlab 的归档只有 configure.ac，没有预生成的 configure 脚本，
    # 需要 autoreconf 生成（cairographics 的 release tarball 才带 configure）。
    if [[ ! -x "$b/configure" ]]; then
        log "pixman: 生成 configure（autoreconf）"
        ( cd "$b" && autoreconf -fi > "$BUILD_DIR/pixman-autoreconf.log" 2>&1 ) \
            || { echo "--- pixman autoreconf 失败 ---"; tail -20 "$BUILD_DIR/pixman-autoreconf.log"; exit 1; }
    fi
    ( cd "$b"
      # ARM NEON 汇编用 GNU as 语法，NDK 的 clang 集成汇编器不认，
      # 必须禁用所有 ARM SIMD 快速路径（QEMU 只用 pixman 做像素搬运，纯 C 够用）。
      ./configure --host="$TRIPLE" --prefix="$PREFIX" \
        --disable-shared --enable-static \
        --disable-libpng --disable-gtk --disable-openmp \
        --disable-arm-simd --disable-arm-neon --disable-arm-a64-neon \
        --disable-arm-iwmmxt --disable-arm-iwmmxt2 \
        --disable-mmx --disable-sse2 --disable-ssse3 --disable-vmx \
        > "$BUILD_DIR/pixman-conf.log" 2>&1 \
        || { echo "--- pixman configure 失败 ---"; tail -30 "$BUILD_DIR/pixman-conf.log"; exit 1; }
      make -j"$JOBS" > "$BUILD_DIR/pixman-make.log" 2>&1 \
        || { echo "--- pixman make 失败 ---"; tail -30 "$BUILD_DIR/pixman-make.log"; exit 1; }
      make install >/dev/null
    ) || die "pixman 编译失败"
    log "pixman 完成"
}

# ---------------------------------------------------------------- libpng
build_libpng() {
    local ver=1.6.43
    local tarball="libpng-$ver.tar.gz"
    [[ -f "$PREFIX/lib/libpng16.a" ]] && { log "libpng 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://download.sourceforge.net/libpng/$tarball" \
        "https://ftp-osl.osuosl.org/pub/libpng/src/$tarball"
    local b="$BUILD_DIR/libpng"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    ( cd "$b"
      ./configure --host="$TRIPLE" --prefix="$PREFIX" \
        --disable-shared --enable-static --disable-tools \
        > "$BUILD_DIR/png-conf.log" 2>&1 \
        || { echo "--- libpng configure 失败 ---"; tail -30 "$BUILD_DIR/png-conf.log"; exit 1; }
      make -j"$JOBS" > "$BUILD_DIR/png-make.log" 2>&1 \
        || { echo "--- libpng make 失败 ---"; tail -30 "$BUILD_DIR/png-make.log"; exit 1; }
      make install >/dev/null
    ) || die "libpng 编译失败"
    log "libpng 完成"
}

# ---------------------------------------------------------------- libjpeg-turbo
build_jpeg() {
    local ver=3.0.4
    local tarball="libjpeg-turbo-$ver.tar.gz"
    [[ -f "$PREFIX/lib/libjpeg.a" ]] && { log "libjpeg 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/$ver/$tarball"
    local b="$BUILD_DIR/jpeg"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    ( cd "$b"
      cmake -B out -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API" \
        -DCMAKE_INSTALL_PREFIX="$PREFIX" \
        -DENABLE_SHARED=OFF -DENABLE_STATIC=ON \
        -DWITH_TURBOJPEG=OFF -DWITH_JAVA=OFF -DWITH_12BIT=OFF \
        > "$BUILD_DIR/jpeg-conf.log" 2>&1 \
        || { echo "--- libjpeg cmake 失败 ---"; tail -30 "$BUILD_DIR/jpeg-conf.log"; exit 1; }
      cmake --build out -j"$JOBS" > "$BUILD_DIR/jpeg-make.log" 2>&1 \
        || { echo "--- libjpeg build 失败 ---"; tail -30 "$BUILD_DIR/jpeg-make.log"; exit 1; }
      cmake --install out >/dev/null
    ) || die "libjpeg 编译失败"
    log "libjpeg 完成"
}

# ---------------------------------------------------------------- pcre2
# glib 硬依赖 pcre2（>=10.32），NDK 里没有，必须自己交叉编译。
build_pcre2() {
    local ver=10.44
    local tarball="pcre2-$ver.tar.gz"
    [[ -f "$PREFIX/lib/libpcre2-8.a" ]] && { log "pcre2 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://github.com/PCRE2Project/pcre2/releases/download/pcre2-$ver/$tarball"
    local b="$BUILD_DIR/pcre2"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    ( cd "$b"
      ./configure --host="$TRIPLE" --prefix="$PREFIX" \
        --disable-shared --enable-static \
        --disable-pcre2grep --disable-pcre2test --disable-pcre2posix \
        --enable-pcre2-8 --disable-pcre2-16 --disable-pcre2-32 \
        --disable-jit \
        > "$BUILD_DIR/pcre2-conf.log" 2>&1 \
        || { echo "--- pcre2 configure 失败 ---"; tail -30 "$BUILD_DIR/pcre2-conf.log"; exit 1; }
      make -j"$JOBS" > "$BUILD_DIR/pcre2-make.log" 2>&1 \
        || { echo "--- pcre2 make 失败 ---"; tail -30 "$BUILD_DIR/pcre2-make.log"; exit 1; }
      make install > /dev/null 2>&1
    ) || die "pcre2 编译失败"
    [[ -f "$PREFIX/lib/libpcre2-8.a" ]] || die "pcre2 编译后没有 libpcre2-8.a"
    log "pcre2 完成"
}

# ---------------------------------------------------------------- glib
# glib 最麻烦：需要先跑一次宿主编译生成 glib-genmarshal 等工具。
build_glib() {
    local ver=2.80.0
    local tarball="glib-$ver.tar.xz"
    [[ -f "$PREFIX/lib/libglib-2.0.a" ]] && { log "glib 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://ftp.gnome.org/pub/GNOME/sources/glib/2.80/$tarball" \
        "https://download.gnome.org/sources/glib/2.80/$tarball"
    local b="$BUILD_DIR/glib"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1

    # glib 需要先在宿主上跑一次，生成 glib-genmarshal / glib-mkenums 等代码生成器
    # （交叉编译时这些工具必须能在构建机上执行）
    local hostb="$BUILD_DIR/glib-host"
    rm -rf "$hostb"; mkdir -p "$hostb"
    log "glib: 构建宿主工具"
    # 关键：宿主构建必须用宿主编译器，不能继承 NDK 的 CC/CFLAGS 环境变量，
    # 否则 sanity check 会编出 ARM 二进制然后在 x86 runner 上 Exec format error。
    ( cd "$hostb"
      env -u CC -u CXX -u AR -u RANLIB -u STRIP -u NM -u CFLAGS -u CXXFLAGS -u LDFLAGS \
          -u PKG_CONFIG_PATH -u PKG_CONFIG_LIBDIR -u PKG_CONFIG_SYSROOT_DIR \
      meson setup . "$b" --prefix="$hostb/inst" \
            -Dtests=false -Dglib_debug=disabled \
            -Dselinux=disabled -Dlibmount=disabled -Dman=false \
            > "$BUILD_DIR/glib-host-conf.log" 2>&1 \
        || { echo "--- glib 宿主 meson 失败 ---"; tail -30 "$BUILD_DIR/glib-host-conf.log"; exit 1; }
      ninja -j"$JOBS" > "$BUILD_DIR/glib-host-build.log" 2>&1 \
        || { echo "--- glib 宿主 build 失败 ---"; tail -30 "$BUILD_DIR/glib-host-build.log"; exit 1; }
      ninja install > /dev/null 2>&1
    ) || die "glib 宿主工具构建失败"
    [[ -x "$hostb/inst/bin/glib-genmarshal" ]] || die "glib-genmarshal 未生成"
    log "glib: 宿主工具就绪"

    # 交叉编译用 meson cross file
    # Android bionic 自带 iconv，但没有 .pc 文件，glib 的 dependency('iconv') 找不到。
    # 造一个假的 iconv.pc 指向 libc（bionic 里 iconv 就在 libc 里）。
    # 同时造一个 pkg-config 包装脚本：meson 交叉编译时会用宿主 pkg-config，
    # 而宿主 pkg-config 会拒绝我们的 .pc（因为 libdir 指向 NDK sysroot）。
    # 包装脚本强制清空默认搜索路径，只看我们指定的。
    mkdir -p "$PREFIX/lib/pkgconfig"
    local pcwrap="$b/pkg-config-cross"
    cat > "$pcwrap" <<PCWRAP
#!/bin/sh
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
unset PKG_CONFIG_SYSROOT_DIR
exec pkg-config "\$@"
PCWRAP
    chmod +x "$pcwrap"
    cat > "$PREFIX/lib/pkgconfig/iconv.pc" <<PC
prefix=$PREFIX
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include

Name: iconv
Description: iconv implementation (provided by Android bionic libc)
Version: 1.0
Libs:
Cflags:
PC

    # Android 的 iconv：bionic libc 里有实现，但 NDK 的 <iconv.h> 在低 API
    # 级别下不声明 iconv_open/iconv_close，glib 直接调会报 undeclared function。
    # 解决：在 gconvert.c 补 extern 声明（bionic libc.so 确实导出这些符号）。
    if ! grep -q "RiscVForge-android-iconv" "$b/glib/gconvert.c"; then
        python3 "$SCRIPT_DIR/patch-glib-iconv.py" "$b/meson.build" "$b/glib/gconvert.c" \
            || warn "glib iconv 补丁失败"
    fi

    cat > "$b/android-cross.txt" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
pkgconfig = '$pcwrap'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'

[properties]
needs_exe_wrapper = true
# 关键：pkg_config_libdir 必须显式指定，否则 meson 会去搜宿主 /usr/lib/pkgconfig，
# 找不到我们为 bionic 伪造的 iconv.pc。
pkg_config_libdir = ['$PREFIX/lib/pkgconfig', '$PREFIX/share/pkgconfig']
sys_root = '$TOOLCHAIN/sysroot'

[built-in options]
c_args = ['--target=$TRIPLE$API', '--sysroot=$TOOLCHAIN/sysroot', '-O2', '-fPIC']
c_link_args = ['--target=$TRIPLE$API', '--sysroot=$TOOLCHAIN/sysroot']
EOF

    local ob="$BUILD_DIR/glib-out"
    rm -rf "$ob"; mkdir -p "$ob"
    log "glib: 交叉编译"
    ( cd "$ob"
      # 把宿主工具目录塞进 PATH，meson 才找得到 glib-genmarshal
      export PATH="$hostb/inst/bin:$PATH"
      export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
      meson setup . "$b" --cross-file="$b/android-cross.txt" \
            --prefix="$PREFIX" --default-library=static \
            -Dtests=false -Dglib_debug=disabled \
            -Dselinux=disabled -Dlibmount=disabled -Dman=false \
            > "$BUILD_DIR/glib-conf.log" 2>&1 \
        || { echo "--- glib meson 失败 ---"; tail -40 "$BUILD_DIR/glib-conf.log"; exit 1; }
      ninja -j"$JOBS" > "$BUILD_DIR/glib-build.log" 2>&1 \
        || { echo "--- glib build 失败 ---"; tail -40 "$BUILD_DIR/glib-build.log"; exit 1; }
      ninja install > /dev/null 2>&1
    ) || die "glib 交叉编译失败"
    [[ -f "$PREFIX/lib/libglib-2.0.a" ]] || die "glib 编译后没有 libglib-2.0.a"
    log "glib 完成"
}


# ---------------------------------------------------------------- libgpg-error / libgcrypt
# Espressif QEMU 的 ESP32 flash encryption 设备（hw/misc/esp32_flash_enc.c）依赖 libgcrypt；
# libgcrypt 又依赖 libgpg-error。只在 QEMU_FLAVOR=espressif 时需要。
build_gpg_error() {
    local ver=1.50
    local tarball="libgpg-error-$ver.tar.bz2"
    [[ -f "$PREFIX/lib/libgpg-error.a" ]] && { log "libgpg-error 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://gnupg.org/ftp/gcrypt/libgpg-error/$tarball" \
        "https://mirrors.dotsrc.org/gcrypt/libgpg-error/$tarball"
    local b="$BUILD_DIR/gpg-error"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    # 上游没有 aarch64 Android 的 lock object 定义；用 Termux 在真机上生成的版本。
    # configure 规范化后的 host_os 是 linux-android，mkheader 会找
    # src/syscfg/lock-obj-pub.linux-android.h；同时放一份 Termux 命名形式兜底。
    cat > "$b/src/syscfg/lock-obj-pub.linux-android.h" <<'LOCKHDR'
## lock-obj-pub.aarch64-unknown-linux-android.h (from termux-packages, generated on device)
typedef struct
{
  long _vers;
  union {
    volatile char _priv[40];
    long _x_align;
    long *_xp_align;
  } u;
} gpgrt_lock_t;

#define GPGRT_LOCK_INITIALIZER {1,{{0,0,0,0,0,0,0,0, \
                                    0,0,0,0,0,0,0,0, \
                                    0,0,0,0,0,0,0,0, \
                                    0,0,0,0,0,0,0,0, \
                                    0,0,0,0,0,0,0,0}}}
LOCKHDR
    cp "$b/src/syscfg/lock-obj-pub.linux-android.h" \
       "$b/src/syscfg/lock-obj-pub.aarch64-unknown-linux-android.h"
    # Termux 同样要禁用 USE_POSIX_THREADS_WEAK，否则 Android 上链接/运行会出问题
    sed -i 's/USE_POSIX_THREADS_WEAK/DONT_USE_POSIX_THREADS_WEAK/g' "$b/configure"
    ( cd "$b"
      ./configure --host="$TRIPLE" --prefix="$PREFIX" \
        --disable-shared --enable-static --disable-doc --disable-nls \
        --disable-languages --disable-tests \
        > "$BUILD_DIR/gpg-error-conf.log" 2>&1 \
        || { echo "--- libgpg-error configure 失败 ---"; tail -30 "$BUILD_DIR/gpg-error-conf.log"; exit 1; }
      make -j"$JOBS" > "$BUILD_DIR/gpg-error-make.log" 2>&1 \
        || { echo "--- libgpg-error make 失败 ---"; tail -30 "$BUILD_DIR/gpg-error-make.log"; exit 1; }
      make install >/dev/null
    ) || die "libgpg-error 编译失败"
    [[ -f "$PREFIX/lib/libgpg-error.a" ]] || die "libgpg-error 编译后没有 libgpg-error.a"
    log "libgpg-error 完成"
}

build_gcrypt() {
    local ver=1.11.0
    local tarball="libgcrypt-$ver.tar.bz2"
    [[ -f "$PREFIX/lib/libgcrypt.a" ]] && { log "libgcrypt 已存在，跳过"; return; }
    fetch "$tarball" \
        "https://gnupg.org/ftp/gcrypt/libgcrypt/$tarball" \
        "https://mirrors.dotsrc.org/gcrypt/libgcrypt/$tarball"
    local b="$BUILD_DIR/gcrypt"; rm -rf "$b"; mkdir -p "$b"
    tar xf "$SRC_DIR/$tarball" -C "$b" --strip-components=1
    ( cd "$b"
      ./configure --host="$TRIPLE" --prefix="$PREFIX" \
        --disable-shared --enable-static --disable-doc \
        --disable-tests --disable-asm --disable-jent-support \
        ac_cv_func_getrandom=no ac_cv_func_getentropy=no \
        --with-libgpg-error-prefix="$PREFIX" \
        > "$BUILD_DIR/gcrypt-conf.log" 2>&1 \
        || { echo "--- libgcrypt configure 失败 ---"; tail -30 "$BUILD_DIR/gcrypt-conf.log"; exit 1; }
      make -j"$JOBS" > "$BUILD_DIR/gcrypt-make.log" 2>&1 \
        || { echo "--- libgcrypt make 失败 ---"; tail -30 "$BUILD_DIR/gcrypt-make.log"; exit 1; }
      make install >/dev/null
    ) || die "libgcrypt 编译失败"
    [[ -f "$PREFIX/lib/libgcrypt.a" ]] || die "libgcrypt 编译后没有 libgcrypt.a"
    log "libgcrypt 完成"
}

# ---------------------------------------------------------------- 主流程
case "${1:-all}" in
    gpg-error) build_gpg_error ;;
    gcrypt)    build_gcrypt ;;
    dtc)    build_dtc ;;
    pixman) build_pixman ;;
    png)    build_libpng ;;
    jpeg)   build_jpeg ;;
    glib)   build_glib ;;
    all)
        build_dtc
        build_pixman
        # libpng 跳过：pngpriv.h 要求 ZLIB_VERNUM 与编译时一致，
        # NDK sysroot 自带 zlib 版本对不上，且 VNC 不用 PNG 也能工作。
        build_jpeg
        build_pcre2
        build_glib
        if [[ "${QEMU_FLAVOR:-upstream}" == "espressif" ]]; then
            build_gpg_error
            build_gcrypt
        fi
        ;;
    *) die "未知目标: $1" ;;
esac

log "依赖就绪，PREFIX=$PREFIX"
ls "$PREFIX/lib"/*.a 2>/dev/null | head -10 || true
