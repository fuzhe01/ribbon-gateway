#!/usr/bin/env python3
"""项目静态自检。

不替代编译器，只查**编译器会报错但容易被忽略**的几类问题。
每次提交前跑一遍，比等 CI 红了几分钟再回头找便宜。

用法：
    python3 tools/check.py

退出码：0 = 全过，1 = 有问题。
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java"


def kt_files():
    return sorted(SRC.rglob("*.kt"))


# ── 检查 1：data class 主构造里不能写 get() ─────────────────────────
#
# 这个坑犯过 3 次（ChannelCapabilities / RequestRecord / Account）。
# 后果很重：一个类的语法错误会让它的**全部成员**失效，
# 下游所有引用连锁报 Unresolved，错误数能翻几倍。
def check_ctor_get():
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"(?:data\s+)?class\s+(\w+)\s*\(", t):
            name = m.group(1)
            start = m.end() - 1
            depth = 0
            i = start
            while i < len(t):
                if t[i] == "(":
                    depth += 1
                elif t[i] == ")":
                    depth -= 1
                    if depth == 0:
                        break
                i += 1
            ctor = t[start:i]
            if re.search(r"\bval\s+\w+\s*:[^,\n]*\bget\s*\(\s*\)\s*=", ctor):
                bad.append(f"{f.name}: class {name}")
    return bad


# ── 检查 2：双引号转义错误 ""Xxx"" ─────────────────────────────────
#
# 犯过 1 次（AutoClaw 的 RLog 标签）。Kotlin 会解析成
# 空串 + 裸标识符 + 空串，报「在 String 上找不到 Xxx」，
# 错误信息完全指不到真正的位置。
def check_double_quote():
    bad = []
    for f in kt_files():
        for i, line in enumerate(f.read_text().split("\n"), 1):
            if '"""' in line:
                continue  # 原始字符串，合法
            if re.search(r'""[A-Za-z_]', line):
                bad.append(f"{f.name}:{i}")
    return bad


# ── 检查 3：import 的包名与实际定义不符 ────────────────────────────
#
# 犯过 1 次（AccountStore 在 store 包，UI import 了 data 包）。
# 一个 import 错配能引发几十个 Cannot infer 连锁错误。
def build_type_index():
    idx = {}
    for f in kt_files():
        t = f.read_text()
        pkg = re.search(r"^package\s+([\w.]+)", t, re.M)
        if not pkg:
            continue
        for m in re.finditer(
            r"^(?:internal\s+|private\s+)?(?:data\s+|sealed\s+|abstract\s+|open\s+)?"
            r"(?:class|object|interface|enum\s+class)\s+(\w+)",
            t,
            re.M,
        ):
            idx[m.group(1)] = pkg.group(1)
    return idx


def check_imports():
    idx = build_type_index()
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"^import\s+(com\.ribbon\.gateway\.[\w.]+)\.(\w+)$", t, re.M):
            pkg, name = m.group(1), m.group(2)
            actual = idx.get(name)
            if actual is not None and actual != pkg:
                bad.append(f"{f.name}: import {pkg}.{name} 实际在 {actual}")
    return bad


# ── 检查 4：中文文案里的括号补充 ───────────────────────────────────
#
# 用户明确要求过：禁止「（某某某）」这种括号补充。
def check_cn_parens():
    bad = []
    for f in kt_files():
        for i, line in enumerate(f.read_text().split("\n"), 1):
            s = line.lstrip()
            if s.startswith("//") or s.startswith("*") or s.startswith("/*"):
                continue
            if "appendDiag" in line or "RLog." in line:
                continue  # 诊断日志不算用户文案
            for m in re.finditer(r'"(?:[^"\\]|\\.)*"', line):
                if re.search(r"（[^（）]{1,20}）", m.group(0)):
                    bad.append(f"{f.name}:{i}")
                    break
    return bad


# ── 检查 5：跨包全限定名里的类型是否真的在那个包 ──────────────────
#
# 犯过 1 次（RenewalLogPage 里 List<com.ribbon.gateway.data.Account>）。
# 修 import 对这种写法没用，必须查全限定名本身。
def check_fq_names():
    idx = build_type_index()
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"com\.ribbon\.gateway\.((?:\w+\.)+)([A-Z]\w*)", t):
            pkg = "com.ribbon.gateway." + m.group(1).rstrip(".")
            name = m.group(2)
            actual = idx.get(name)
            if actual is not None and actual != pkg:
                bad.append(f"{f.name}: {pkg}.{name} 实际在 {actual}")
    # 去重（同一行可能多次出现）
    return sorted(set(bad))


# ── 检查 6：object 内不能有 private companion object ────────────────
#
# 犯过 1 次（ClineChannel / GeminiChannel）。Kotlin 里 object 的成员访问
# 会经过 Companion，companion 私有化后**外部访问该 object 本身也连带失败**。
#
# 后果极重：ChannelRegistry 注册这两个渠道失败 →
# ChannelRegistry.of() 全部 Unresolved → 下游 100 多个连锁错误。
def check_private_companion():
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"^object\s+(\w+)", t, re.M):
            tail = t[m.end():m.end() + 8000]
            if re.search(r"\n\s*private companion object", tail):
                bad.append(f"{f.name}: object {m.group(1)}")
    return bad


def main():
    checks = [
        ("data class 主构造内 get()", check_ctor_get),
        ('双引号转义 ""Xxx""', check_double_quote),
        ("import 包名错配", check_imports),
        ("跨包全限定名错配", check_fq_names),
        ("中文文案括号", check_cn_parens),
        ("object 内 private companion", check_private_companion),
    ]
    failed = False
    for title, fn in checks:
        r = fn()
        if r:
            failed = True
            print(f"❌ {title}: {len(r)} 处")
            for x in r[:12]:
                print(f"     {x}")
            if len(r) > 12:
                print(f"     ... 还有 {len(r) - 12} 处")
        else:
            print(f"✅ {title}")
    if failed:
        print("\n有问题，修完再提交。")
    else:
        print("\n全部通过。")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
