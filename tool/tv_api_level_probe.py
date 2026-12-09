#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
TV 端 API 级别闸门（minSdk = 23）

背景（v2.9.22 闪退事故）：
    FastStreamProxy.kt 里写了 `conn.contentLengthLong`。
    该方法属于 java.net.URLConnection#getContentLengthLong()，API 24 才加入。
    TV 包 minSdk=23，小米电视 4（MiTV4-ANSM0 / 32 位 / SDK 23）、海信 VIDAA 老机型全部命中。
    运行时 ART 解析 `invokevirtual java/net/URLConnection.getContentLengthLong()J` 失败，
    抛 NoSuchMethodError；它的继承链是 LinkageError -> Error，不是 Exception，
    代理层十几处 catch (_: Exception) 一个都抓不住 —— 异常冒到线程顶层，进程直接被带走。
    用户看到的现象：播三方源、代理刚开始拉第一个切片，6 秒左右闪退。

    lint 的 NewApi 本可以发现它，但 CI 只跑 assemble + 单元测试，没有跑 lint。

本脚本做的事：
    把 tv/app/src/main/java 下所有 .kt/.java 的注释与字符串常量剥掉（保留行号），
    再用一张"确定存在、零误报"的黑名单逐个正则比对。命中即退出码 1，卡住构建。

    分两级：
      FAIL —— 方法/类确定 API >= 24，且本仓确实在用，必须改；
      WARN —— 可能是 Java 集合 default method，也可能是同名业务方法，人工确认。

运行：
    python3 tool/tv_api_level_probe.py
    python3 tool/tv_api_level_probe.py --verbose
"""

from __future__ import annotations

import argparse
import os
import re
import sys

# 仓根目录（本文件在 <repo>/tool/ 下）
REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCAN_ROOT = os.path.join(REPO_ROOT, "tv", "app", "src", "main", "java")

# ---------------------------------------------------------------------------
# 规则表
# ---------------------------------------------------------------------------
# (正则, 最低 API, 说明, 处置)
RULES = [
    # ---- URLConnection / HttpURLConnection：API 24 的 Java 7 方法 ----
    (r"\.contentLengthLong\b", 24, "URLConnection#getContentLengthLong()", "FAIL"),
    (r"\.getContentLengthLong\s*\(", 24, "URLConnection#getContentLengthLong()", "FAIL"),
    (r"\.getHeaderFieldLong\s*\(", 24, "URLConnection#getHeaderFieldLong(String,long)", "FAIL"),

    # ---- Java 8 集合 / 工具类 ----
    (r"\bjava\.util\.Base64\b", 26, "java.util.Base64（本仓应使用 android.util.Base64）", "FAIL"),
    (r"\bjava\.time\.", 26, "java.time.*（本仓应使用 Calendar / SimpleDateFormat）", "FAIL"),
    (r"\bjava\.nio\.file\.", 26, "java.nio.file.*", "FAIL"),
    (r"\bList\.of\s*\(", 30, "List.of（Java 9，Android API 30）", "FAIL"),
    (r"\bSet\.of\s*\(", 30, "Set.of（Java 9，Android API 30）", "FAIL"),
    (r"\bMap\.of\s*\(", 30, "Map.of（Java 9，Android API 30）", "FAIL"),
    (r"\bComparator\.comparing", 24, "Comparator.comparing", "FAIL"),
    (r"\bMath\.floorDiv\s*\(", 24, "Math.floorDiv(long,int)", "FAIL"),
    (r"\bMath\.floorMod\s*\(", 24, "Math.floorMod(long,int)", "FAIL"),
    (r"\bThread\.onSpinWait\s*\(", 33, "Thread.onSpinWait（API 33）", "FAIL"),
    (r"\bImageDecoder\b", 28, "android.graphics.ImageDecoder（API 28）", "FAIL"),
    (r"\bstartForegroundService\s*\(", 26, "Context#startForegroundService（API 26）", "FAIL"),
    (r"\bNotificationChannel\b", 26, "NotificationChannel（API 26）", "FAIL"),

    # ---- 可能是 Java 集合 default method，也可能是同名业务方法：人工确认 ----
    (r"\.removeIf\s*\(", 24, "Collection#removeIf", "WARN"),
    (r"\.computeIfAbsent\s*\(", 24, "Map#computeIfAbsent", "WARN"),
    (r"\.computeIfPresent\s*\(", 24, "Map#computeIfPresent", "WARN"),
    (r"\.merge\s*\(", 24, "Map#merge（ConcurrentHashMap.merge 在 API 24 才有）", "WARN"),
    (r"\.stream\s*\(\s*\)", 24, "Collection#stream（需 coreLibraryDesugaring）", "WARN"),
    (r"\bOptional\s*<", 24, "java.util.Optional", "WARN"),
]

# 显式放行：文件相对路径 -> 允许命中的正则（用于将来确实要做版本分支时）
ALLOWLIST = {}

COMPILED = [(re.compile(p), api, desc, level) for p, api, desc, level in RULES]


def match_line(line: str):
    """对单行代码（已剥注释/字符串）套用全部规则。"""
    hits = []
    for rx, api, desc, level in COMPILED:
        if rx.search(line):
            hits.append((api, desc, level))
    return hits


def self_test() -> int:
    """规则表自证：确保闸门本身没被改坏（正例必中、反例不中）。"""
    cases = [
        # (源码片段, 期望命中的处置或 None)
        ("val n = conn.contentLengthLong", "FAIL"),
        ('val s = "conn.contentLengthLong"', None),
        ("// val n = conn.contentLengthLong", None),
        ("/* val n = conn.contentLengthLong */", None),
        ("fails.merge(key, 1) { a, b -> a + b }", "WARN"),
        ("val b = java.util.Base64.decode(s, 0)", "FAIL"),
        ("val b = android.util.Base64.decode(s, 0)", None),
        ("val l = listOf(1, 2)", None),
        ("val l = List.of(1, 2)", "FAIL"),
        ("val q = Math.floorDiv(7L, 2)", "FAIL"),
        ("val v = conn.getHeaderField(\"Content-Length\")", None),
        ("val d = ImageDecoder.createSource(res, uri)", "FAIL"),
    ]
    bad = 0
    for snippet, expect in cases:
        code = strip_comments_and_strings(snippet)
        got_levels = [lv for _api, _desc, lv in match_line(code)]
        if expect is None:
            ok = len(got_levels) == 0
        else:
            ok = expect in got_levels
        if not ok:
            bad += 1
            print(f"  [self-test] 失败: {snippet!r} 期望={expect} 实际={got_levels}")
    if bad:
        print(f"[tv-api] self-test：{bad}/{len(cases)} 条失败 —— 规则表被改坏了")
        return 1
    print(f"[tv-api] self-test：{len(cases)}/{len(cases)} 条通过")
    return 0



def strip_comments_and_strings(src: str) -> str:
    """剥掉 // 行注释、/* */ 块注释、字符串/字符字面量，保留换行以维持行号。"""
    out = []
    i = 0
    n = len(src)
    state = "code"
    while i < n:
        c = src[i]
        if state == "code":
            if c == "/" and i + 1 < n and src[i + 1] == "/":
                state = "line"
                i += 2
                continue
            if c == "/" and i + 1 < n and src[i + 1] == "*":
                state = "block"
                i += 2
                continue
            if c == '"':
                # Kotlin 的 """ 三引号原始字符串
                if i + 2 < n and src[i + 1] == '"' and src[i + 2] == '"':
                    state = "raw"
                    i += 3
                    continue
                state = "str"
                i += 1
                continue
            if c == "'":
                state = "char"
                i += 1
                continue
            out.append(c)
            i += 1
            continue

        if state == "line":
            if c == "\n":
                state = "code"
                out.append("\n")
            i += 1
            continue

        if state == "block":
            if c == "*" and i + 1 < n and src[i + 1] == "/":
                state = "code"
                i += 2
                continue
            if c == "\n":
                out.append("\n")
            i += 1
            continue

        if state == "str":
            if c == "\\":
                i += 2
                continue
            if c == '"':
                state = "code"
            i += 1
            continue

        if state == "raw":
            if c == '"' and i + 2 < n and src[i + 1] == '"' and src[i + 2] == '"':
                state = "code"
                i += 3
                continue
            if c == "\n":
                out.append("\n")
            i += 1
            continue

        if state == "char":
            if c == "\\":
                i += 2
                continue
            if c == "'":
                state = "code"
            i += 1
            continue

    return "".join(out)


def iter_sources(root: str):
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            if name.endswith((".kt", ".java")):
                yield os.path.join(dirpath, name)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--verbose", action="store_true", help="打印 WARN 明细")
    ap.add_argument("--self-test", action="store_true", help="只跑规则表自证，不扫仓库")
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    if not os.path.isdir(SCAN_ROOT):
        print(f"[tv-api] 扫描目录不存在: {SCAN_ROOT}")
        return 2

    fails = []
    warns = []
    scanned = 0

    for path in iter_sources(SCAN_ROOT):
        scanned += 1
        rel = os.path.relpath(path, REPO_ROOT)
        try:
            with open(path, "r", encoding="utf-8", errors="replace") as fh:
                src = fh.read()
        except OSError as exc:
            print(f"[tv-api] 读取失败 {rel}: {exc}")
            continue

        code = strip_comments_and_strings(src)
        lines = code.split("\n")

        allowed = ALLOWLIST.get(rel, set())

        for lineno, line in enumerate(lines, 1):
            if not line.strip():
                continue
            for api, desc, level in match_line(line):
                if desc in allowed:
                    continue
                item = (rel, lineno, api, desc, line.strip())
                if level == "FAIL":
                    fails.append(item)
                else:
                    warns.append(item)

    print(f"[tv-api] minSdk=23 闸门 —— 扫描 {scanned} 个 Kotlin/Java 源文件")

    if fails:
        print(f"\n[tv-api] FAIL：{len(fails)} 处调用需要 API >= 24，本包 minSdk=23，运行时会抛 NoSuchMethodError/NoClassDefFoundError（Error 而非 Exception，catch 不住 → 进程闪退）\n")
        for rel, lineno, api, desc, text in fails:
            print(f"  {rel}:{lineno}")
            print(f"    API {api}+  {desc}")
            print(f"    {text}")
            print()
    else:
        print("[tv-api] FAIL：0 处")

    if args.verbose and warns:
        print(f"\n[tv-api] WARN：{len(warns)} 处需人工确认\n")
        for rel, lineno, api, desc, text in warns:
            print(f"  {rel}:{lineno}  API {api}+  {desc}")
            print(f"    {text}")

    if fails:
        print("[tv-api] 结论：不通过。请把这些调用改成 API 23 可用的等价写法。")
        return 1

    print("[tv-api] 结论：通过（API 23 设备不会因缺方法而闪退）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
