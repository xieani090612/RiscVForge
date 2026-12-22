#!/usr/bin/env bash
#
# 为 Android (arm64-v8a) 交叉编译 QEMU，只保留 RISC-V 系统模拟。
#
# 设计要点：
#   - 只编 riscv32/riscv64 softmmu，剔掉所有无关 target
#   - 不依赖 GTK/SDL/OpenGL：画面走 VNC，由 App 内嵌客户端渲染
#   - 音频用 wav 后端（QEMU 无条件编译，运行时 -audiodev wav 即可用）
#   - 复用 Termux 社区打磨过的 23 个 Android 兼容补丁
#
# 用法:
#   ANDROID_NDK=/path/to/ndk ./build-android.sh [输出目录]
#
set -euo pipefail

# 脚本自身目录（后面会 cd 到别处，必须先固定成绝对路径）
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# 引擎分支：
#   upstream   → 官方 QEMU，机器 virt / sifive_* / spike ...（riscv32 + riscv64）
#   espressif  → Espressif QEMU 分支，机器 esp32 / esp32s3 / esp32c3 ...（riscv32 + xtensa）
QEMU_FLAVOR="${QEMU_FLAVOR:-upstream}"

if [[ "$QEMU_FLAVOR" == "espressif" ]]; then
    QEMU_VERSION="${QEMU_VERSION:-9.2.2}"
    ESP_TAG="${ESP_TAG:-esp-develop-9.2.2-20261109}"
    SRC_ARCHIVE_NAME="qemu-esp_develop_9.2.2_20261109-src.tar.xz"
    SRC_DIR_NAME="qemu-esp_develop_9.2.2_20261109-src"
    SRC_URL="https://github.com/espressif/qemu/releases/download/$ESP_TAG/$SRC_ARCHIVE_NAME"
    TARGETS="riscv32-softmmu,xtensa-softmmu"
    ENGINE_ID="esp"
    REQUIRED_BINARIES=(qemu-system-riscv32 qemu-system-xtensa)
else
    QEMU_VERSION="${QEMU_VERSION:-11.1.4}"
    SRC_ARCHIVE_NAME="qemu-$QEMU_VERSION.tar.xz"
    SRC_DIR_NAME="qemu-$QEMU_VERSION"
    SRC_URL="https://download.qemu.org/$SRC_ARCHIVE_NAME"
    TARGETS="riscv64-softmmu,riscv32-softmmu"
    ENGINE_ID=""
    REQUIRED_BINARIES=(qemu-system-riscv64)
fi

ABI="${ABI:-arm64-v8a}"
API="${API:-28}"
OUT_DIR="${1:-$PWD/out}"
JOBS="${JOBS:-$(nproc)}"

# Termux 补丁的真实位置（x11-packages 下是符号链接，不能用）
TERMUX_PATCH_REPO="termux/termux-packages"
TERMUX_PATCH_PATH="packages/qemu-system-x86-64-headless"
TERMUX_REF="master"

log() { printf '\033[1;36m[engine]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[engine]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[engine] 错误:\033[0m %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- NDK 定位
if [[ -z "${ANDROID_NDK:-}" ]]; then
    for cand in "${ANDROID_NDK_ROOT:-}" "${ANDROID_HOME:-}/ndk"/* "$HOME"/android-ndk* /opt/android-ndk*; do
        [[ -n "$cand" && -d "$cand" && -f "$cand/build/cmake/android.toolchain.cmake" ]] \
            && { ANDROID_NDK="$cand"; break; }
    done
fi
[[ -n "${ANDROID_NDK:-}" && -d "${ANDROID_NDK:-/nonexistent}" ]] || die "找不到 Android NDK，请设置 ANDROID_NDK"

TOOLCHAIN=""
for t in "$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64" \
         "$ANDROID_NDK/toolchains/llvm/prebuilt/darwin-x86_64"; do
    [[ -d "$t" ]] && { TOOLCHAIN="$t"; break; }
done
[[ -n "$TOOLCHAIN" ]] || die "NDK toolchain 目录不存在"

log "NDK: $ANDROID_NDK"
log "QEMU: $QEMU_VERSION ($QEMU_FLAVOR)    ABI: $ABI    API: $API"

# ---------------------------------------------------------------- 工作目录
WORK="${WORK_DIR:-$PWD/work}"
mkdir -p "$WORK" "$OUT_DIR"
cd "$WORK"

# ---------------------------------------------------------------- 源码
if [[ ! -f "$SRC_ARCHIVE_NAME" ]]; then
    log "下载 QEMU $QEMU_VERSION ($QEMU_FLAVOR) 源码"
    curl -fL --retry 5 --retry-delay 3 -o "$SRC_ARCHIVE_NAME" "$SRC_URL"
fi
if [[ ! -d "$SRC_DIR_NAME" ]]; then
    log "解压源码"
    tar xf "$SRC_ARCHIVE_NAME"
fi
SRC="$WORK/$SRC_DIR_NAME"

# ---------------------------------------------------------------- 补丁
# 注意：Termux 仓库里 x11-packages/qemu-system-x86-64/ 下的是符号链接（内容是相对路径），
# 真实补丁在 packages/qemu-system-x86-64-headless/。必须从后者下载。
PATCH_DIR="$WORK/termux-patches"
PATCH_BASE="https://raw.githubusercontent.com/$TERMUX_PATCH_REPO/$TERMUX_REF/$TERMUX_PATCH_PATH"

# 固定列表：不调 GitHub API（未认证请求 60 次/小时，CI 里经常被限流）
TERMUX_PATCHES=(
    0000-android-config-support.patch
    0001-fix-hardcoded-paths.patch
    0002-fix-soundcard.h-location.patch
    0003-fix-time_nsec-defs.patch
    0004-add-missing-telldir-seekdir.patch
    0005-add-missing-sigorset.patch
    0006-fix-sem.h-location.patch
    0007-fix-syscalls.patch
    0008-fix-struct-member-conflicts.patch
    0009-disable-glob.h-include.patch
    0010-add-missing-arch_prctl.patch
    0011-mmap_min_addr-fallback.patch
    0012-force-ucs2-little-endian.patch
    0013-9pfs-dont-chmod-mapfile.patch
    0014-disable-signalfd.patch
    0015-workaround-android-ndk-patch.patch
    0016-Add-workaround-for-tagged-pointers-on-Android-12.patch
    0017-shm_open.patch
    0018-libnfs-fix.patch
    0019-no-timespec_get.patch
    0020-mlock2-use-syscall.patch
    0021-no-statx-on-android.patch
    0022-android-no-setid-syscalls.patch
)

fetch_patch_list() {
    printf '%s\n' "${TERMUX_PATCHES[@]}"
}

if [[ ! -d "$PATCH_DIR" ]] || [[ $(ls "$PATCH_DIR"/*.patch 2>/dev/null | wc -l) -lt 10 ]]; then
    log "获取 Termux Android 兼容补丁"
    mkdir -p "$PATCH_DIR"
    mapfile -t PATCH_NAMES < <(fetch_patch_list)
    [[ ${#PATCH_NAMES[@]} -gt 0 ]] || die "拿不到补丁列表（GitHub API 可能限流）"
    for name in "${PATCH_NAMES[@]}"; do
        curl -fsSL --retry 3 -H 'User-Agent: RiscVForge' \
             -o "$PATCH_DIR/$name" "$PATCH_BASE/$name" || warn "下载失败: $name"
    done
    # 校验：真补丁以 --- a/ 开头，符号链接只有一行路径
    for f in "$PATCH_DIR"/*.patch; do
        # 真补丁含 @@ 或 ---/+++ 头；符号链接只有一行相对路径
        if ! grep -qE '^(--- |\+\+\+ |diff --git|@@ )' "$f"; then
            warn "$(basename "$f") 内容异常，删除"
            rm -f "$f"
        fi
    done
    log "已下载 $(ls "$PATCH_DIR"/*.patch 2>/dev/null | wc -l) 个有效补丁"
fi

APP_PREFIX="/data/user/0/dev.riscvforge.app/files/usr"

apply_patches() {
    local applied=0 skipped=0
    for p in "$PATCH_DIR"/*.patch; do
        [[ -f "$p" ]] || continue
        local name; name=$(basename "$p")
        sed -e "s|@TERMUX_PREFIX@|$APP_PREFIX|g" \
            -e "s|@TERMUX_HOME@|$APP_PREFIX|g" "$p" > "$WORK/p.tmp"
        if ( cd "$SRC" && patch -p1 --forward --silent --no-backup-if-mismatch < "$WORK/p.tmp" ) 2>/dev/null; then
            applied=$((applied+1))
        else
            skipped=$((skipped+1))
            warn "  跳过 $name"
        fi
    done
    log "补丁: 应用 $applied 个, 跳过 $skipped 个"
}
apply_patches

# ---------------------------------------------------------------- aarch64 setjmp
# bionic 的 setjmp/longjmp 与 QEMU TCG 的假设不兼容，Termux 提供了替代实现。
if [[ "$ABI" == "arm64-v8a" ]]; then
    log "注入 aarch64 setjmp 替代实现"
    mkdir -p "$WORK/_lib"
    SJ_BASE="https://raw.githubusercontent.com/$TERMUX_PATCH_REPO/$TERMUX_REF/$TERMUX_PATCH_PATH/setjmp-aarch64"
    # Termux 目录里实际是 private-bionic_asm.h / private-bionic_asm_arm64.h /
    # private-bionic_constants.h + setjmp.S。setjmp.S include 的是 "private/bionic_*.h"，
    # 所以放 private/ 子目录并去掉 private- 前缀。
    mkdir -p "$WORK/_lib/private"
    for f in private-bionic_asm.h private-bionic_asm_arm64.h private-bionic_constants.h; do
        local_out="$WORK/_lib/private/$(echo "$f" | sed 's/^private-//')"
        curl -fsSL -H 'User-Agent: RiscVForge' -o "$local_out" "$SJ_BASE/$f" || warn "缺 $f"
    done
    curl -fsSL -H 'User-Agent: RiscVForge' -o "$WORK/_lib/setjmp.S" "$SJ_BASE/setjmp.S" || true
    if [[ -f "$WORK/_lib/setjmp.S" ]]; then
        ( cd "$WORK/_lib" && \
          "$TOOLCHAIN/bin/clang" --target=aarch64-linux-android$API -I. -c setjmp.S -o setjmp.o ) \
          || warn "setjmp 编译失败，继续（可能导致运行时崩溃）"
        [[ -f "$WORK/_lib/setjmp.o" ]] && \
          "$TOOLCHAIN/bin/llvm-ar" cru "$WORK/_lib/libandroid-setjmp.a" "$WORK/_lib/setjmp.o"
    fi
fi

# ---------------------------------------------------------------- 依赖
log "检查构建依赖"
need_pkgs=""
command -v ninja >/dev/null || need_pkgs="$need_pkgs ninja-build"
command -v pkg-config >/dev/null || need_pkgs="$need_pkgs pkg-config"
command -v patch >/dev/null || need_pkgs="$need_pkgs patch"
command -v cmake >/dev/null || need_pkgs="$need_pkgs cmake"
command -v meson >/dev/null || need_pkgs="$need_pkgs meson"
command -v g++ >/dev/null || need_pkgs="$need_pkgs g++"
command -v unzip >/dev/null || need_pkgs="$need_pkgs unzip"
[[ -f /usr/include/zlib.h ]] || need_pkgs="$need_pkgs zlib1g-dev"
[[ -f /usr/include/pixman-1/pixman.h ]] || need_pkgs="$need_pkgs libpixman-1-dev"
[[ -f /usr/include/glib-2.0/glib.h ]] || need_pkgs="$need_pkgs libglib2.0-dev"
[[ -f /usr/include/jpeglib.h ]] || need_pkgs="$need_pkgs libjpeg-dev"
[[ -f /usr/include/png.h ]] || need_pkgs="$need_pkgs libpng-dev"
[[ -f /usr/include/libfdt.h ]] || need_pkgs="$need_pkgs libfdt-dev"
command -v dtc >/dev/null || need_pkgs="$need_pkgs device-tree-compiler"
# dtc 源码编译需要 lexer/parser 生成器
command -v flex >/dev/null || need_pkgs="$need_pkgs flex"
command -v bison >/dev/null || need_pkgs="$need_pkgs bison"
command -v autoreconf >/dev/null || need_pkgs="$need_pkgs autoconf automake libtool"
# glib 交叉编译需要 pkg-config 的 cross 支持
[[ -f /usr/share/aclocal/pkg.m4 ]] || need_pkgs="$need_pkgs pkg-config"
if [[ -n "$need_pkgs" ]]; then
    log "缺少构建工具:$need_pkgs"
    SUDO=""
    [[ $EUID -ne 0 ]] && command -v sudo >/dev/null && SUDO="sudo"
    if [[ -z "$SUDO" && $EUID -ne 0 ]]; then
        die "缺少依赖且无法提权:$need_pkgs"
    fi
    log "安装:$need_pkgs"
    $SUDO apt-get update -qq || warn "apt-get update 失败，继续尝试"
    $SUDO apt-get install -y --no-install-recommends $need_pkgs \
      || die "依赖安装失败:$need_pkgs"
fi

# ---------------------------------------------------------------- 依赖库
# QEMU 需要 glib / pixman / libpng / libjpeg / libfdt，这些在 Android NDK 里没有，
# 必须先交叉编译。产物装到 $WORK/deps，QEMU configure 时用 PKG_CONFIG_PATH 指过去。
DEPS_PREFIX="$WORK/deps"
if [[ ! -f "$DEPS_PREFIX/lib/libglib-2.0.a" ]] || \
   { [[ "$QEMU_FLAVOR" == "espressif" ]] && [[ ! -f "$DEPS_PREFIX/lib/libgcrypt.a" ]]; }; then
    log "交叉编译依赖库（glib / pixman / libpng / libjpeg / dtc）"
    log "这一步约 10-15 分钟"
    SRC_DIR="$WORK/dl" BUILD_DIR="$WORK/depsbuild" PREFIX="$DEPS_PREFIX" \
    ABI="$ABI" API="$API" JOBS="$JOBS" ANDROID_NDK="$ANDROID_NDK" QEMU_FLAVOR="$QEMU_FLAVOR" \
        "$SCRIPT_DIR/build-deps.sh" all \
        || die "依赖库编译失败"
else
    log "依赖库已存在，跳过"
fi

export PKG_CONFIG_PATH="$DEPS_PREFIX/lib/pkgconfig:$DEPS_PREFIX/share/pkgconfig"
export PKG_CONFIG_LIBDIR="$PKG_CONFIG_PATH"
# 防止 pkg-config 混入宿主库
export PKG_CONFIG_SYSROOT_DIR=""

# ---------------------------------------------------------------- 交叉编译环境
CC_BIN="$TOOLCHAIN/bin/clang"
CXX_BIN="$TOOLCHAIN/bin/clang++"
TARGET="aarch64-linux-android$API"
SYSROOT="$TOOLCHAIN/sysroot"

CFLAGS_EXTRA="-O2 -fPIC -I$DEPS_PREFIX/include"
LDFLAGS_EXTRA="-L$DEPS_PREFIX/lib"
# libgcrypt 是静态库，链接时需要它的依赖 libgpg-error（pkg-config 不会自动带出）
if [[ "$QEMU_FLAVOR" == "espressif" && -f "$DEPS_PREFIX/lib/libgpg-error.a" ]]; then
    LDFLAGS_EXTRA="$LDFLAGS_EXTRA -lgpg-error"
fi
if [[ "$ABI" == "arm64-v8a" && -f "$WORK/_lib/libandroid-setjmp.a" ]]; then
    LDFLAGS_EXTRA="$LDFLAGS_EXTRA -L$WORK/_lib -l:libandroid-setjmp.a"
fi

# ---------------------------------------------------------------- configure
# QEMU 会从 --cross-prefix 推导 pkg-config（找到 NDK 的 llvm-pkg-config，但它不存在），
# 必须用 PKG_CONFIG 环境变量显式指定。
PKGCONFIG_WRAP="$WORK/pkg-config-cross"
cat > "$PKGCONFIG_WRAP" <<EOF
#!/bin/sh
export PKG_CONFIG_PATH="$DEPS_PREFIX/lib/pkgconfig:$DEPS_PREFIX/share/pkgconfig"
export PKG_CONFIG_LIBDIR="$PKG_CONFIG_PATH"
unset PKG_CONFIG_SYSROOT_DIR
exec pkg-config "\$@"
EOF
chmod +x "$PKGCONFIG_WRAP"
export PKG_CONFIG="$PKGCONFIG_WRAP"

# Android bionic 没有独立的 librt（shm_open 在 libc 里），但 QEMU meson 会因为
# cc.has_function('shm_open') 失败去 find_library('rt')，找不到就报错。
# 这里给 meson.build 打个补丁，Android 下跳过 librt 查找。
python3 "$SCRIPT_DIR/patch-qemu-rt.py" "$SRC/meson.build" || warn "librt 补丁失败"
python3 "$SCRIPT_DIR/patch-qemu-android-extra.py" "$SRC" || warn "Android 额外补丁失败"

BUILD="$WORK/build-$ABI"
rm -rf "$BUILD"; mkdir -p "$BUILD"; cd "$BUILD"

log "configure (只编 riscv32 + riscv64)"

# 说明（都是实测踩过的坑）：
#   - --cross-prefix 必须传，QEMU configure 靠它判断是否交叉编译；
#     但它会顺带推导 pkg-config 路径，所以要用 PKG_CONFIG 环境变量覆盖
#   - audio-drv-list 只接受宿主后端（alsa/sdl/...）；wav 后端在 audio.c 里
#     是 CASE(WAV, wav, ) 无条件编译的，不在这里选也能用 -audiodev wav
#   - --disable-install-blobs 必须加，否则 meson 会找 bzip2 解 EDK2 固件
#   - --disable-tools 会连 qemu-system-* 一起关掉，不能用
#   - VNC 需要 pixman，JPEG 压缩需要 libjpeg，--enable-fdt=system 需要 libfdt
"$SRC/configure" \
    --cc="$CC_BIN --target=$TARGET --sysroot=$SYSROOT $CFLAGS_EXTRA" \
    --cxx="$CXX_BIN --target=$TARGET --sysroot=$SYSROOT $CFLAGS_EXTRA" \
    --host-cc="cc" \
    --cross-prefix="$TOOLCHAIN/bin/llvm-" \
    --extra-cflags="$CFLAGS_EXTRA" \
    --extra-ldflags="$LDFLAGS_EXTRA" \
    --target-list="$TARGETS" \
    --prefix="$OUT_DIR/stage" \
    --disable-stack-protector \
    --enable-vnc \
    --enable-vnc-jpeg \
    --disable-png \
    --disable-install-blobs \
    --disable-gtk \
    --disable-sdl \
    --disable-sdl-image \
    --disable-opengl \
    --disable-virglrenderer \
    --disable-curses \
    --disable-vte \
    --disable-guest-agent \
    --disable-docs \
    --disable-kvm \
    --disable-xen \
    --disable-xen-pci-passthrough \
    --disable-hvf \
    --disable-whpx \
    --disable-libnfs \
    --disable-snappy \
    --disable-lzfse \
    --disable-seccomp \
    --disable-vhost-user \
    --disable-vhost-user-blk-server \
    --disable-capstone \
    --disable-slirp \
    --disable-libusb \
    --disable-usb-redir \
    --disable-spice \
    --disable-curl \
    --disable-libssh \
    --disable-bzip2 \
    --disable-lzo \
    --enable-fdt=system \
    --enable-trace-backends=nop \
    --enable-coroutine-pool \
    --disable-werror \
  || die "configure 失败，见上方输出"

# ---------------------------------------------------------------- 编译
log "编译 (jobs=$JOBS)，预计 20-40 分钟"
ninja -j"$JOBS" -k 0 || die "编译失败"

# ---------------------------------------------------------------- 收集产物
log "收集产物"
STAGE="$OUT_DIR/stage"
rm -rf "$STAGE"; mkdir -p "$STAGE/bin" "$STAGE/share/qemu"

for t in riscv64 riscv32 xtensa; do
    [[ -f "qemu-system-$t" ]] && cp "qemu-system-$t" "$STAGE/bin/"
done
for b in "${REQUIRED_BINARIES[@]}"; do
    [[ -f "$STAGE/bin/$b" ]] || die "没有生成 $b"
done

# 运行时数据（OpenSBI 固件、按键映射）
for f in "$SRC"/pc-bios/opensbi-riscv64-generic-fw_dynamic.bin \
         "$SRC"/pc-bios/opensbi-riscv32-generic-fw_dynamic.bin; do
    [[ -f "$f" ]] && cp "$f" "$STAGE/share/qemu/" || warn "缺少 $(basename "$f")"
done
[[ -d "$SRC/pc-bios/keymaps" ]] && cp -r "$SRC/pc-bios/keymaps" "$STAGE/share/qemu/" 2>/dev/null || true

# strip 减小体积
"$TOOLCHAIN/bin/llvm-strip" --strip-all "$STAGE/bin/"* 2>/dev/null || true

# ---------------------------------------------------------------- 打包
cd "$STAGE"
PKG="$OUT_DIR/riscvforge${ENGINE_ID:+-$ENGINE_ID}-engine-$ABI.zip"
rm -f "$PKG"
if command -v zip >/dev/null; then
    zip -qr "$PKG" . -x '*.debug'
else
    python3 - "$STAGE" "$PKG" <<'PY'
import os, sys, zipfile
stage, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for root, _, files in os.walk(stage):
        for f in files:
            p = os.path.join(root, f)
            z.write(p, os.path.relpath(p, stage))
PY
fi

SIZE=$(du -h "$PKG" | cut -f1)
log "完成: $PKG ($SIZE)"
echo "ENGINE_PACKAGE=$PKG" >> "${GITHUB_ENV:-/dev/null}" 2>/dev/null || true
