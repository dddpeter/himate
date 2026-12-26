#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 index.scss 反向生成 frontend/src/theme/palettes.ts，保证两边不漂移。

同时把三角/补色色度降到 0.13（docs/DESIGN.md §1.4：三角配色只作语义补色，不做装饰）。
"""
import io
import re

SCSS = r"D:\code\himate\frontend\src\index.scss"
OUT = r"D:\code\himate\frontend\src\theme\palettes.ts"

with io.open(SCSS, encoding="utf-8") as f:
    s = f.read()

# 1) 三角/补色/用户气泡色度降到 0.13
TRIAD_RE = re.compile(
    r"--color-(triad-a|triad-b|complement):\s*oklch\(([0-9.]+)\s+([0-9.]+)\s+([0-9.]+)\);")


def triad_fix(m):
    name, L, C, H = m.group(1), m.group(2), m.group(3), m.group(4)
    return "--color-%s: oklch(%s 0.13 %s);" % (name, L, H)


s, n = TRIAD_RE.subn(triad_fix, s)
print("triad desaturated:", n)

# user-bubble 用 oklch(L C H / a)，色度同步降到 0.13
UB_RE = re.compile(r"--color-user-bubble:\s*oklch\(([0-9.]+)\s+([0-9.]+)\s+([0-9.]+)(/ [0-9.]+)?\);")


def ub_fix(m):
    return "--color-user-bubble: oklch(%s 0.13 %s%s);" % (m.group(1), m.group(3), m.group(4) or "")


s, n = UB_RE.subn(ub_fix, s)
print("user-bubble desaturated:", n)

with io.open(SCSS, "w", encoding="utf-8", newline="") as f:
    f.write(s)

# 2) 解析每个主题块
THEME_ORDER = [
    ("dark-klein", "暗色 · 克莱因蓝", True, 262),
    ("dark-warm", "暗色 · 暖橙", True, 45),
    ("dark-green", "暗色 · 翠绿", True, 162),
    ("dark-pink", "暗色 · 樱粉", True, 355),
    ("dark-purple", "暗色 · 紫罗兰", True, 300),
    ("light-klein", "亮色 · 克莱因蓝", False, 262),
    ("light-warm", "亮色 · 暖橙", False, 45),
    ("light-green", "亮色 · 翠绿", False, 162),
    ("light-pink", "亮色 · 樱粉", False, 355),
    ("light-purple", "亮色 · 紫罗兰", False, 300),
]

TOKEN_RE = re.compile(r"--([a-z0-9-]+):\s*([^;]+);")

blocks = {}
# :root = dark-klein
i = s.index(":root {")
j = s.index("\n}", i)
blocks["dark-klein"] = TOKEN_RE.findall(s[i:j])
for tid, _, _, _ in THEME_ORDER:
    if tid == "dark-klein":
        continue
    i = s.index("[data-theme='%s']" % tid)
    j = s.index("\n}", i)
    blocks[tid] = TOKEN_RE.findall(s[i:j])

LABEL = {
    "dark-klein": "暗色 · 克莱因蓝", "dark-warm": "暗色 · 暖橙", "dark-green": "暗色 · 翠绿",
    "dark-pink": "暗色 · 樱粉", "dark-purple": "暗色 · 紫罗兰", "light-klein": "亮色 · 克莱因蓝",
    "light-warm": "亮色 · 暖橙", "light-green": "亮色 · 翠绿", "light-pink": "亮色 · 樱粉",
    "light-purple": "亮色 · 紫罗兰",
}
DARK = {"dark-klein", "dark-warm", "dark-green", "dark-pink", "dark-purple"}

SLOT_MAP = [
    ("primary", "color-primary"), ("primaryHover", "color-primary-hover"),
    ("primaryDark", "color-primary-dark"), ("icon", "color-icon"),
    ("iconHover", "color-icon-hover"), ("roleUser", "color-role-user"),
    ("cyan", "color-cyan"), ("triadA", "color-triad-a"), ("triadB", "color-triad-b"),
    ("complement", "color-complement"), ("roleAi", "color-role-ai"),
    ("roleTool", "color-role-tool"), ("primaryLight", "color-primary-light"),
    ("primaryLighter", "color-primary-lighter"), ("cyanSoft", "color-cyan-soft"),
    ("userBubble", "color-user-bubble"),
]


def val(tid, name):
    for k, v in blocks[tid]:
        if k == name:
            return v.strip()
    raise SystemExit("missing token %s in %s" % (name, tid))


out = []
out.append("""/**
 * HiMate 内置主题的调色板数据。
 *
 * 与 index.scss 的 [data-theme] 块一一对应——这里只收「重染会改动」的槽位，
 * 中性色（bg/surface/text/border）留在 SCSS 里：它们读起来是应用的表面，
 * 不是品牌，跟着 accent 旋转会让每套主题变成单色水洗。
 *
 * surface 是对比度校正的基准面（该主题的 --color-bg）。accent 要在它上面
 * 可读，所以换种子时先按它算 AA 下限。
 *
 * 改这些值时注意：index.scss 才是渲染真源，本文件是它的镜像。两边不一致时
 * 以 SCSS 为准，跑 retint.test.ts 里的『原种子重染是 no-op』用例能发现漂移。
 *
 * 【2026-12-26】本文件由 scripts/sync-palettes.py 从 index.scss 反向生成，
 * 不要手改——改样式请改 index.scss 后重跑该脚本。
 */
""")
out.append("import type { Theme, ThemeId } from './types'\n")
out.append("export const THEMES: readonly Theme[] = [")
for tid, label, dark, hue in THEME_ORDER:
    out.append("  {")
    out.append("    id: '%s'," % tid)
    out.append("    label: '%s'," % label)
    out.append("    dark: %s," % ("true" if tid in DARK else "false"))
    out.append("    surface: '%s'," % val(tid, "color-bg"))
    out.append("    colors: {")
    for slot, token in SLOT_MAP:
        v = val(tid, token)
        if v.startswith("oklch(") and " / " not in v and slot in ("primaryLight", "primaryLighter", "cyanSoft", "userBubble"):
            # 半透明槽位必须有 alpha
            v = v.rstrip(")") + " / 0.12)"
        out.append("      %s: '%s'," % (slot, v))
    out.append("    },")
    out.append("  },")
out.append("] as const\n")
out.append("const BY_ID = new Map<string, Theme>(THEMES.map((t) => [t.id, t]))\n")
out.append("export const getTheme = (id: ThemeId): Theme | undefined => BY_ID.get(id)\n")

with io.open(OUT, "w", encoding="utf-8", newline="") as f:
    f.write("\n".join(out))
print("palettes.ts regenerated")
