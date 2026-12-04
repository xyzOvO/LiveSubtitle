#!/usr/bin/env python3
"""日语 轻语模式 判定集回归（纯静态，不加载 ONNX、不需要设备）。

做什么：
1. 从 AsrQualityGate.kt 抓真实常量与词表（densityLimit、HALLUCINATION_PHRASES、最短字数），
   用 Python 复刻当前判定规则，跑 tests/ja_light_mode_cases.json；
2. 把「判定集期望」与「当前代码判定」不一致的条目报成 GAP，并分两类：
   MISS = 应该上屏却被丢（体验损失：漏译 / 断档）
   LEAK = 应该丢掉却上屏（体验损失：幻觉台词）
3. 静态检查 轻语参数档是否已落地（VAD 阈值按语种、ja 最短字数、ja 是否短路 fastCut）。
   尚未落地时输出 PENDING，不算 FAIL —— 这份集子在改代码前后都能跑，用于对比。

退出码：0 = 无 GAP 且无 FAIL；1 = 有 GAP（--strict 时）或静态契约被破坏。

用法：
    python tools/verify_light_mode_cases.py
    python tools/verify_light_mode_cases.py --strict     # 有 GAP 也返回 1
    python tools/verify_light_mode_cases.py -v           # 逐条打印判定
"""
from __future__ import annotations

import argparse
import json
import pathlib
import re
import sys
import unicodedata

ROOT = pathlib.Path(__file__).resolve().parents[1]
GATE_REL = "app/src/main/java/com/wo/livesub/core/AsrQualityGate.kt"
ASR_REL = "app/src/main/java/com/wo/livesub/core/AsrEngine.kt"
CASES_REL = "tests/ja_light_mode_cases.json"

NON_WORD = re.compile(r"[^\w]+", re.UNICODE)
NON_TOKEN = re.compile(r"[^\w']+", re.UNICODE)


def read(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


def kotlin_string_set(text: str, name: str) -> list[str]:
    m = re.search(re.escape(name) + r"\s*=\s*setOf\((.*?)\)", text, re.S)
    if not m:
        raise SystemExit(f"SET_MISSING {name}")
    return re.findall(r'"([^"]*)"', m.group(1))


def ja_density_limit(text: str) -> float:
    m = re.search(r'densityLimit\s*=\s*if\s*\(\s*lang\s*==\s*"ja"\s*\)\s*([\d.]+)f', text)
    if not m:
        raise SystemExit("JA_DENSITY_MISSING")
    return float(m.group(1))


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--strict", action="store_true", help="有 GAP 也返回 1")
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args()

    gate_src = read(GATE_REL)
    asr_src = read(ASR_REL)
    cases = json.loads(read(CASES_REL))["cases"]

    halluc = kotlin_string_set(gate_src, "HALLUCINATION_PHRASES")
    ja_limit = ja_density_limit(gate_src)

    # ---------- 复刻当前判定 ----------
    light_exempt = {"おやすみなさい"}
    breath = kotlin_string_set(gate_src, "BREATH_ONLY")

    def half_of(s: str) -> str:
        n = len(s)
        if n < 8 or n % 2 != 0:
            return s
        h = n // 2
        return s[:h] if s[:h] == s[h:] else s

    def gate(text: str, seg_sec: float, lang: str, light: bool) -> tuple[str, str | None]:
        t = text.strip()
        if not t:
            return "", "empty"
        # 单字气音一律不收：用户明确要求「气音（哇/嗯/啊）不要上字幕」。
        if len(t) < 2:
            return t, "too_short"
        normalized = NON_WORD.sub(" ", t.lower()).strip()
        if NON_WORD.sub("", t.lower()) in breath:
            return t, "breath"
        if not normalized:
            return t, "punct_only"
        if t.startswith(("(", "[", "（")):
            return t, "bracket_annotation"
        if len(normalized.split(" ")) <= 4 and (
            normalized in halluc or half_of(normalized) in halluc
        ):
            light_line = light and lang == "ja" and normalized in light_exempt
            if not light_line:
                return t, "hallucination_phrase"
        effective = max(seg_sec, 0.3)
        density = len(t) / effective
        limit = ja_limit if lang == "ja" else 26.0
        if density > limit:
            return t, f"density={density:.1f}"
        if lang in ("ja", "zh"):
            return t, None
        words = [w for w in re.split(r"\s+", t) if w.strip()]
        if len(words) < 3:
            return t, None
        return t, None

    misses: list[dict] = []
    leaks: list[dict] = []
    ok = 0

    for c in cases:
        text_out, reason = gate(
            c["text"], float(c["segSec"]), c.get("lang", "ja"), c.get("scene") == "light"
        )
        actual = "pass" if reason is None else "drop"
        if actual == c["expect"]:
            ok += 1
            if args.verbose:
                print(f"  OK   {c['id']:<28} {actual}")
            continue
        row = {
            "id": c["id"],
            "scene": c.get("scene", "?"),
            "text": c["text"],
            "segSec": c["segSec"],
            "expect": c["expect"],
            "actual": actual,
            "reason": reason,
            "note": c.get("note", ""),
        }
        if c["expect"] == "pass":
            misses.append(row)
        else:
            leaks.append(row)
        if args.verbose:
            tag = "MISS" if c["expect"] == "pass" else "LEAK"
            print(f"  {tag} {c['id']:<28} expect={c['expect']} actual={actual} ({reason})")

    n_pass = sum(1 for c in cases if c["expect"] == "pass")
    n_drop = len(cases) - n_pass
    miss_rate = (len(misses) / n_pass * 100) if n_pass else 0.0
    leak_rate = (len(leaks) / n_drop * 100) if n_drop else 0.0

    print()
    print(f"判定集：{len(cases)} 条（应上屏 {n_pass} / 应丢弃 {n_drop}）  一致 {ok}  不一致 {len(misses) + len(leaks)}")
    print(f"漏译率（应上屏却被丢）：{len(misses)}/{n_pass} = {miss_rate:.1f}%")
    print(f"幻觉漏网率（应丢却上屏）：{len(leaks)}/{n_drop} = {leak_rate:.1f}%")

    if misses:
        print("\n[GAP-MISS] 应该上屏却被丢弃（轻语断档的主因）：")
        for r in misses:
            print(f"  - {r['id']:<26} {r['text']!r:<22} reason={r['reason']:<12} segSec={r['segSec']}")
    if leaks:
        print("\n[GAP-LEAK] 应该丢弃却上屏（幻觉会直接显示给用户）：")
        for r in leaks:
            print(f"  - {r['id']:<26} {r['text']!r:<22} reason=None         segSec={r['segSec']}")

    # ---------- 轻语参数档落地检查（PENDING 不算失败） ----------
    print("\n[静态检查] 轻语参数档：")
    pending = 0

    def check(name: str, ok_: bool) -> None:
        nonlocal pending
        print(f"  {'OK  ' if ok_ else 'PEND'}  {name}")
        if not ok_:
            pending += 1

    check(
        "MIN_SILENCE_DURATION_JA 已抬到 >=0.9s（整句为界）",
        bool(re.search(r"MIN_SILENCE_DURATION_JA\s*=\s*(0\.9|1\.0|1\.1|1\.2)f", asr_src)),
    )
    check(
        "VAD threshold 按语种取值（不再全局 0.5f）",
        not re.search(r"threshold\s*=\s*0\.5f", asr_src),
    )
    check(
        "ja 短路 fastCut（fastCut 只对非日语生效）",
        bool(re.search(r"fastCut\s*&&\s*language\s*!=\s*\"ja\"", asr_src)),
    )
    check(
        "MAX_SEGMENT_MS_JA >= 10_000（长句不被 6s 硬切）",
        bool(re.search(r"MAX_SEGMENT_MS_JA\s*=\s*(1\d)_000", asr_src)),
    )
    check(
        "单字气音一律屏蔽（minChars=2 且存在 BREATH_ONLY 词表）",
        bool(re.search(r"minChars\s*=\s*2", gate_src))
        and bool(re.search(r"BREATH_ONLY\s*=\s*setOf\(", gate_src)),
    )

    print(f"\nPENDING {pending} 项（改代码后应逐项转 OK）")

    if args.strict and (misses or leaks):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
