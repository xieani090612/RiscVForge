#!/usr/bin/env bash
# 本地静态检查：不编译，只查结构性问题
set -uo pipefail
cd "$(dirname "$0")/.."
fail=0

say() { printf '\033[1;36m%s\033[0m\n' "$*"; }
bad() { printf '\033[1;31m✗ %s\033[0m\n' "$*"; fail=$((fail+1)); }
ok()  { printf '\033[1;32m✓ %s\033[0m\n' "$*"; }

say "1. 检查必需文件"
for f in README.md .github/workflows/build.yml engine/build-android.sh \
         app/build.gradle.kts app/src/main/AndroidManifest.xml; do
    [[ -f "$f" ]] && ok "$f" || bad "缺少 $f"
done

say "2. 检查 XML 语法"
while IFS= read -r f; do
    python3 -c "import xml.etree.ElementTree as ET; ET.parse('$f')" 2>/dev/null \
        && ok "$f" || bad "$f 语法错误"
done < <(find app/src/main -name '*.xml')

say "3. 检查 YAML 语法"
python3 -c "import yaml; yaml.safe_load(open('.github/workflows/build.yml'))" 2>/dev/null \
    && ok "build.yml" || bad "build.yml 语法错误"

say "4. 检查 Kotlin 包声明"
while IFS= read -r f; do
    if head -1 "$f" | grep -q '^package '; then ok "$(basename "$f")"
    else bad "$(basename "$f") 缺少 package"; fi
done < <(find app/src/main/java -name '*.kt')

say "5. 检查字符串引用"
grep -ohE '@string/[a-z_0-9]+' app/src/main/res/layout/*.xml app/src/main/AndroidManifest.xml 2>/dev/null \
  | sed 's|@string/||' | sort -u > /tmp/rvf_used.txt
grep -ohE 'name="[a-z_0-9]+"' app/src/main/res/values/strings.xml \
  | sed 's|name="||;s|"||' | sort -u > /tmp/rvf_def.txt
missing=$(comm -23 /tmp/rvf_used.txt /tmp/rvf_def.txt | grep -v 'appbar_scrolling_view_behavior' || true)
if [[ -z "$missing" ]]; then ok "字符串完整"; else bad "缺少: $missing"; fi

say "6. 检查 shell 脚本语法"
for s in engine/build-android.sh scripts/verify.sh; do
    bash -n "$s" && ok "$s" || bad "$s 语法错误"
done

echo
if [[ $fail -eq 0 ]]; then
    printf '\033[1;32m全部通过\033[0m\n'
else
    printf '\033[1;31m%d 项失败\033[0m\n' "$fail"
    exit 1
fi
