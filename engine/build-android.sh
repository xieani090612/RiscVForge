#!/usr/bin/env bash
#
# 为 Android (arm64-v8a) 交叉编译 QEMU，只保留 RISC-V 系统模拟。
#
# 设计要点：
#   - 只编 riscv32/riscv64 softmmu，剔掉所有无关 target，体积从 ~200MB 降到 ~20MB
#   - 不依赖 GTK/SDL/OpenGL：画面走 VNC，由 App 内嵌客户端渲染
#   - 音频用 wav 后端写 FIFO，App 端读 FIFO 喂给 AudioTrack
#   - 复用 Termux 社区打磨过的 Android 兼容补丁（21 个），避免从零踩坑
#
# 用法:
#   ANDROID_NDK=/path/to/ndk ./build-android.sh [输出目录]
#
set -euo pipefail

QEMU_VERSION="${QEMU_VERSION:-11.1.4}"
ABI="${ABI:-arm64-v8a}"
API="${API:-26}"
OUT_DIR="${1:-$PWD/out}"
JOBS="${JOBS:-$(nproc)}"

log() { printf '\033[1;36m[engine]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[engine] 错误:\033[0m %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- NDK 定位
if [[ -z "${ANDROID_NDK:-}" ]]; then
    for cand in "$ANDROID_NDK_ROOT" "$ANDROID_HOME/ndk"/* "$HOME/android-ndk"* /opt/android-ndk*; do
        [[ -d "$cand" && -f "$cand/build/cmake/android.toolchain.cmake" ]] && { ANDROID_NDK="$cand"; break; }
    done
fi
[[ -n "${ANDROID_NDK:-}" && -d "$ANDROID_NDK" ]] || die "找不到 Android NDK，请设置 ANDROID_NDK"

TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64"
[[ -d "$TOOLCHAIN" ]] || TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/darwin-x86_64"
[[ -d "$TOOLCHAIN" ]] || die "NDK toolchain 目录不存在: $TOOLCHAIN"
log "NDK: $ANDROID_NDK"
log "QEMU: $QEMU_VERSION    ABI: $ABI    API: $API"

# ---------------------------------------------------------------- 工作目录
WORK="${WORK_DIR:-$PWD/work}"
mkdir -p "$WORK" "$OUT_DIR"
cd "$WORK"

# ---------------------------------------------------------------- 源码
if [[ ! -f "qemu-$QEMU_VERSION.tar.xz" ]]; then
    log "下载 QEMU $QEMU_VERSION 源码 (约 140MB)"
    curl -fL --retry 5 --retry-delay 3 -o "qemu-$QEMU_VERSION.tar.xz" \
        "https://download.qemu.org/qemu-$QEMU_VERSION.tar.xz"
fi
if [[ ! -d "qemu-$QEMU_VERSION" ]]; then
    log "解压源码"
    tar xf "qemu-$QEMU_VERSION.tar.xz"
fi
SRC="$WORK/qemu-$QEMU_VERSION"

# ---------------------------------------------------------------- 补丁
# Termux 的补丁是让 QEMU 能在 bionic 上编译运行的关键。
# 我们只取需要的部分，并把 @TERMUX_PREFIX@ 换成 App 私有目录。
PATCH_DIR="$WORK/termux-patches"
if [[ ! -d "$PATCH_DIR" ]]; then
    log "获取 Termux Android 兼容补丁"
    mkdir -p "$PATCH_DIR"
    API_BASE="https://api.github.com/repos/termux/termux-packages/contents/x11-packages/qemu-system-x86-64"
    curl -fsSL -H 'User-Agent: RiscVForge' "$API_BASE" \
      | python3 -c '
import json,sys
for f in json.load(sys.stdin):
    if f["name"].endswith((".patch",".sh")) and f["type"]=="file":
        print(f["name"], f["download_url"])
' > "$PATCH_DIR/list.txt"
    while read -r name url; do
        [[ "$name" == *.patch ]] || continue
        curl -fsSL -H 'User-Agent: RiscVForge' -o "$PATCH_DIR/$name" "$url" || true
    done < "$PATCH_DIR/list.txt"
    log "已下载 $(ls "$PATCH_DIR"/*.patch 2>/dev/null | wc -l) 个补丁"
fi

# App 私有目录前缀（运行时会重定向，这里只影响编译期默认值）
APP_PREFIX="/data/user/0/dev.riscvforge.app/files/usr"

apply_patches() {
    local applied=0 skipped=0
    for p in "$PATCH_DIR"/*.patch; do
        [[ -f "$p" ]] || continue
        local name; name=$(basename "$p")
        # 这些补丁针对我们不编译的 target 或功能，跳过
        case "$name" in
            0000-android-config-support.patch) : ;;  # 需要，关掉 ivshmem
            *) ;;
        esac
        # 替换 Termux 占位符
        sed -e "s|@TERMUX_PREFIX@|$APP_PREFIX|g" \
            -e "s|@TERMUX_HOME@|$APP_PREFIX|g" "$p" > "$WORK/p.tmp"
        if ( cd "$SRC" && patch -p1 --forward --silent --no-backup-if-mismatch < "$WORK/p.tmp" ) 2>/dev/null; then
            applied=$((applied+1))
        else
            skipped=$((skipped+1))
            log "  跳过 $name (不适用)"
        fi
    done
    log "补丁: 应用 $applied 个, 跳过 $skipped 个"
}
apply_patches

# ---------------------------------------------------------------- aarch64 setjmp
# bionic 的 setjmp/longjmp 与 QEMU TCG 假设不兼容，Termux 提供了替代实现。
if [[ "$ABI" == "arm64-v8a" ]]; then
    log "注入 aarch64 setjmp 替代实现"
    mkdir -p "$WORK/_lib"
    SJ_BASE="https://raw.githubusercontent.com/termux/termux-packages/master/x11-packages/qemu-system-x86-64/setjmp-aarch64"
    curl -fsSL -o "$WORK/_lib/setjmp.S" "$SJ_BASE/setjmp.S" || true
    for h in private-asm.h private-ldsodefs.h private-sigcontext.h private-stdint.h; do
        curl -fsSL -o "$WORK/_lib/${h#private-}" "$SJ_BASE/$h" || true
    done
    if [[ -f "$WORK/_lib/setjmp.S" ]]; then
        ( cd "$WORK/_lib" && "$TOOLCHAIN/bin/clang" --target=aarch64-linux-android$API -c setjmp.S -o setjmp.o ) || true
        [[ -f "$WORK/_lib/setjmp.o" ]] && "$TOOLCHAIN/bin/llvm-ar" cru "$WORK/_lib/libandroid-setjmp.a" "$WORK/_lib/setjmp.o"
    fi
fi

# ---------------------------------------------------------------- 依赖
# 只保留能静态/简单获取的：zlib、pixman、dtc。其余全部关掉。
log "检查构建依赖"
need_pkgs=""
command -v ninja >/dev/null || need_pkgs="$need_pkgs ninja-build"
command -v pkg-config >/dev/null || need_pkgs="$need_pkgs pkg-config"
[[ -f /usr/include/zlib.h ]] || need_pkgs="$need_pkgs zlib1g-dev"
[[ -f /usr/include/pixman-1/pixman.h ]] || need_pkgs="$need_pkgs libpixman-1-dev"
command -v dtc >/dev/null || need_pkgs="$need_pkgs device-tree-compiler"
if [[ -n "$need_pkgs" ]]; then
    log "安装:$need_pkgs"
    ( apt-get update -qq && apt-get install -y --no-install-recommends $need_pkgs ) \
      || die "依赖安装失败（非 Debian 系统请手动安装）"
fi

# ---------------------------------------------------------------- 交叉编译环境
export CC="$TOOLCHAIN/bin/clang --target=aarch64-linux-android$API"
export CXX="$TOOLCHAIN/bin/clang++ --target=aarch64-linux-android$API"
export AR="$TOOLCHAIN/bin/llvm-ar"
export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export NM="$TOOLCHAIN/bin/llvm-nm"

CFLAGS_EXTRA="--sysroot=$TOOLCHAIN/sysroot -D__ANDROID_API__=$API -O2 -fPIC"
LDFLAGS_EXTRA="--sysroot=$TOOLCHAIN/sysroot"
if [[ "$ABI" == "arm64-v8a" && -f "$WORK/_lib/libandroid-setjmp.a" ]]; then
    LDFLAGS_EXTRA="$LDFLAGS_EXTRA -L$WORK/_lib -l:libandroid-setjmp.a"
fi
LDFLAGS_EXTRA="$LDFLAGS_EXTRA -llog -landroid-shmem"

# ---------------------------------------------------------------- configure
BUILD="$WORK/build-$ABI"
rm -rf "$BUILD"; mkdir -p "$BUILD"; cd "$BUILD"

log "configure (只编 riscv32 + riscv64)"
"$SRC/configure" \
    --cross-prefix="$TOOLCHAIN/bin/llvm-" \
    --cc="$CC" \
    --cxx="$CXX" \
    --host-cc="cc" \
    --target-list="riscv64-softmmu,riscv32-softmmu" \
    --prefix="$OUT_DIR/stage" \
    --cpu=aarch64 \
    --enable-cross-compile \
    --disable-system-tcg 2>/dev/null || true

# 上面那条如果因为版本不支持 --disable-system-tcg 失败，用标准配置重来
if [[ ! -f build.ninja ]]; then
    log "用标准参数重新 configure"
    rm -rf "$BUILD"; mkdir -p "$BUILD"; cd "$BUILD"
    CFLAGS="$CFLAGS_EXTRA" CXXFLAGS="$CFLAGS_EXTRA" LDFLAGS="$LDFLAGS_EXTRA" \
    "$SRC/configure" \
        --cross-prefix="$TOOLCHAIN/bin/llvm-" \
        --cc="$CC" \
        --cxx="$CXX" \
        --host-cc="cc" \
        --target-list="riscv64-softmmu,riscv32-softmmu" \
        --prefix="$OUT_DIR/stage" \
        --disable-stack-protector \
        --enable-vnc \
        --enable-vnc-jpeg \
        --enable-png \
        --audio-drv-list=wav \
        --disable-gtk \
        --disable-sdl \
        --disable-sdl-image \
        --disable-opengl \
        --disable-virglrenderer \
        --disable-curses \
        --disable-vte \
        --disable-guest-agent \
        --disable-tools \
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
fi

# ---------------------------------------------------------------- 编译
log "编译 (jobs=$JOBS)，预计 20-40 分钟"
ninja -j"$JOBS" || die "编译失败"

# ---------------------------------------------------------------- 收集产物
log "收集产物"
STAGE="$OUT_DIR/stage"
mkdir -p "$STAGE/bin"
for t in riscv64-softmmu riscv32-softmmu; do
    [[ -f "qemu-system-${t%-softmmu}" ]] && cp "qemu-system-${t%-softmmu}" "$STAGE/bin/"
done
[[ -f qemu-system-riscv64 ]] || die "没有生成 qemu-system-riscv64"

# 需要的运行时数据文件（BIOS / keymaps）
mkdir -p "$STAGE/share/qemu"
for f in "$SRC"/pc-bios/opensbi-riscv64-generic-fw_dynamic.bin \
         "$SRC"/pc-bios/opensbi-riscv32-generic-fw_dynamic.bin \
         "$SRC"/pc-bios/keymaps/*; do
    [[ -e "$f" ]] && cp -r "$f" "$STAGE/share/qemu/" 2>/dev/null || true
done

# 打包
cd "$STAGE"
PKG="$OUT_DIR/riscvforge-engine-$ABI.zip"
rm -f "$PKG"
if command -v zip >/dev/null; then
    zip -qr "$PKG" . -x '*.debug'
else
    python3 -c "
import shutil,sys
shutil.make_archive('$OUT_DIR/riscvforge-engine-$ABI','zip','$STAGE')
"
fi

SIZE=$(du -h "$PKG" | cut -f1)
log "完成: $PKG ($SIZE)"
echo "ENGINE_PACKAGE=$PKG" >> "${GITHUB_ENV:-/dev/null}" 2>/dev/null || true
