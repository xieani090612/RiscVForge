import sys
path = sys.argv[1]
src = open(path, encoding="utf-8").read()
old = """rt = not_found
if host_os != 'windows'
  have_shm_open = cc.has_function('shm_open')
  if not have_shm_open
    rt = cc.find_library('rt', required: true)
  endif
endif"""
new = """rt = not_found
if host_os != 'windows'
  have_shm_open = cc.has_function('shm_open')
  # RiscVForge: Android bionic 没有独立的 librt（shm_open 在 libc 里）。
  # 编译器定义了 __ANDROID__，用它判断，不要用 host_os（Android 的 host_os 是 linux）。
  is_android = cc.compiles('#ifndef __ANDROID__\\n#error not android\\n#endif\\nint main(void){return 0;}', name: 'is_android')
  if not have_shm_open and not is_android
    rt = cc.find_library('rt', required: true)
  endif
endif"""
if old in src:
    open(path, "w", encoding="utf-8").write(src.replace(old, new, 1))
    print("patched meson.build (librt)")
else:
    print("pattern not found")
