"""QEMU Android 额外补丁：处理 bionic 缺失的 POSIX shm_open。

QEMU 9.2.2 的 backends/hostmem-shm.c 直接调用 shm_open/shm_unlink，
Android API 28 的 bionic 头文件不声明这两个函数，编译失败。
App 不需要 memory-backend-shm，所以 Android 上把该后端从 meson 里去掉。
QEMU 11 的 hostmem-shm.c 已改用 qemu_shm_alloc，无需处理（补丁不匹配会跳过）。
"""
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
p = root / "backends" / "meson.build"
if not p.exists():
    print("backends/meson.build not found")
    sys.exit(0)

s = p.read_text(encoding="utf-8")
old = "  system_ss.add([files('hostmem-shm.c'), rt])"
if "hostmem-shm" not in s:
    print("hostmem-shm already removed")
elif "RiscVForge: skip hostmem-shm on Android" in s:
    print("hostmem-shm patch already applied")
else:
    new = (
        "  # RiscVForge: skip hostmem-shm on Android (bionic API 28 has no shm_open)\n"
        "  is_android_backend = cc.compiles('#ifndef __ANDROID__\\n#error not android\\n"
        "#endif\\nint main(void){return 0;}', name: 'is_android_backend')\n"
        "  if not is_android_backend\n"
        "    system_ss.add([files('hostmem-shm.c'), rt])\n"
        "  endif"
    )
    if old in s:
        s = s.replace(old, new, 1)
        p.write_text(s, encoding="utf-8")
        print("patched backends/meson.build (skip hostmem-shm on Android)")
    else:
        print("hostmem-shm pattern not found")

# Espressif QEMU 9.2.2 的 meson.build 在 --disable-slirp 时仍无条件
# declare_dependency，导致 net/slirp.c 被编译、缺 libslirp.h 报错。
top = root / "meson.build"
if top.exists():
    ts = top.read_text(encoding="utf-8")
    old_slirp = """  slirp = declare_dependency(dependencies: [slirp_dep],
                          compile_args: slirp_cflags,
                          version: slirp_dep.version())"""
    if "RiscVForge: slirp guard" in ts:
        print("slirp guard already applied")
    elif old_slirp in ts:
        new_slirp = """  # RiscVForge: slirp guard
  if slirp_dep.found()
    slirp = declare_dependency(dependencies: [slirp_dep],
                            compile_args: slirp_cflags,
                            version: slirp_dep.version())
  endif"""
        ts = ts.replace(old_slirp, new_slirp, 1)
        top.write_text(ts, encoding="utf-8")
        print("patched meson.build (slirp guard)")
    else:
        print("slirp pattern not found")
