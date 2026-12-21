import sys
mb, gc = sys.argv[1], sys.argv[2]

src = open(mb, encoding="utf-8").read()
old = "else\n  libiconv = dependency('iconv')\nendif"
new = ("else\n"
       "  # RiscVForge-android-iconv: bionic iconv lives in libc, no .pc\n"
       "  libiconv = []\n"
       "endif")
if old in src:
    open(mb, "w", encoding="utf-8").write(src.replace(old, new, 1))
    print("patched meson.build")

src = open(gc, encoding="utf-8").read()
anchor = "#include <iconv.h>"
decl = """#include <iconv.h>
/* RiscVForge-android-iconv: bionic libc exports these symbols but the NDK
   <iconv.h> does not declare them at low API levels. Declare them here. */
#if defined(__ANDROID__)
extern iconv_t iconv_open (const char *__tocode, const char *__fromcode);
extern int iconv_close (iconv_t __cd);
extern size_t iconv (iconv_t __cd, char **__restrict __inbuf,
                     size_t *__restrict __inbytesleft,
                     char **__restrict __outbuf,
                     size_t *__restrict __outbytesleft);
#endif"""
if anchor in src and "RiscVForge-android-iconv" not in src:
    open(gc, "w", encoding="utf-8").write(src.replace(anchor, decl, 1))
    print("patched gconvert.c")
