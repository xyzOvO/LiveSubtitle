# -*- coding: utf-8 -*-
"""TranslationSanitizer 规则的 Python 镜像，跑 tests/translation_cases.json。

规则从 app/src/main/java/com/wo/livesub/core/TranslationSanitizer.kt 逐条抄过来，
抄错就红：这里绿了不代表 Kotlin 也绿（正则风格一致，但边界行为仍以编译+真机为准）。
"""
import io
import json
import re
import sys

ROOT = r"D:\AI库\一次归档\LiveSubtitleAndroid"
CASES = ROOT + r"\tests\translation_cases.json"
KT = ROOT + r"\app\src\main\java\com\wo\livesub\core\TranslationSanitizer.kt"

THINK_BLOCK = re.compile(r"<think[^>]*>.*?</think\s*>", re.S | re.I)
THINK_LEAK = re.compile(r"^(reasoning|thinking|思考过程)\s*[:：]", re.I)
REASONING_LINE = re.compile(r"^\s*(<|\[)?\s*(think|thinking|reasoning|analysis|思考过程)\s*(>|\])?\s*[:：]?", re.I)
PREFIX = re.compile(
    r"^(?:译文|翻译|中文|字幕|译作|Translated text|Translation|Chinese)\s*[:：]\s*|"
    r"^以下是(?:本句的)?(?:中文)?(?:翻译|译文)[：:,，]?\s*",
    re.I,
)
ZERO_WIDTH = re.compile("[\u200B-\u200D\u2060\uFEFF]")
HALF_PUNCT = re.compile(r"(?<![A-Za-z0-9])[.,?!;:](?![A-Za-z0-9])")
MD_BOLD = re.compile(r"\*\*(.+?)\*\*")
MD_ITALIC = re.compile(r"(?<![\w*])\*([^*\n]+?)\*(?![\w*])")
MD_CODE = re.compile(r"`([^`\n]+?)`")
MD_HEAD = re.compile(r"(?m)^\s{0,3}#{1,6}\s+")
MD_QUOTE = re.compile(r"(?m)^\s{0,3}>\s?")
DUP_PUNCT = re.compile(r"([。！？，、；：])\1+")
MULTI_SPACE = re.compile(r"[ \t]{2,}")
EDGE_NULL = re.compile(r"(?i)^(null\s*)+|(\s*null)+$")
QUOTE_PAIRS = [('"', '"'), ("'", "'"), ("\u201C", "\u201D"), ("\u300C", "\u300D"), ("\u300E", "\u300F")]
PUNCT_ONLY = set("。，,、…·-— \t\u3000")

HALF_MAP = {".": "。", ",": "，", "?": "？", "!": "！", ";": "；", ":": "："}


def strip_literal_null(s: str) -> str:
    if not s:
        return s
    if s.lower() == "null":
        return ""
    return EDGE_NULL.sub("", s).strip()


def tidy(raw: str) -> str:
    t = raw.strip()
    t = ZERO_WIDTH.sub("", t)
    t = t.replace("\u3000", " ")
    t = HALF_PUNCT.sub(lambda m: HALF_MAP.get(m.group(0), m.group(0)), t)
    t = MD_BOLD.sub(r"\1", t)
    t = MD_CODE.sub(r"\1", t)
    t = MD_ITALIC.sub(r"\1", t)
    t = MD_HEAD.sub("", t)
    t = MD_QUOTE.sub("", t)
    t = DUP_PUNCT.sub(r"\1", t)
    t = MULTI_SPACE.sub(" ", t)
    for o, c in QUOTE_PAIRS:
        if len(t) >= 2 and t[0] == o and t[-1] == c:
            inner = t[1:-1].strip()
            if inner:
                t = inner
            break
    return t.strip()


def sanitize(raw, source: str):
    if raw is None:
        return None
    t = raw.strip().lstrip("\ufeff").strip()
    if not t:
        return None
    t = strip_literal_null(t)
    if not t:
        return None
    t = THINK_BLOCK.sub("", t).strip()
    if not t:
        return None
    if "\n" in t:
        had_reasoning = any(REASONING_LINE.match(x) for x in t.split("\n"))
        lines = []
        for line in t.split("\n"):
            line = line.strip()
            if not line or REASONING_LINE.match(line):
                continue
            line = PREFIX.sub("", THINK_LEAK.sub("", line)).strip()
            if line:
                lines.append(line)
        if not lines:
            return None
        picked = lines[-1] if had_reasoning else min(lines, key=lambda x: abs(len(x) - len(source)))
    else:
        t = THINK_LEAK.sub("", t).strip()
        picked = PREFIX.sub("", t).strip()
    if not picked:
        return None
    body = strip_literal_null(picked)
    if not body:
        return None
    if len(body) > len(source) * 5 + 20:
        return None
    if all(ch in PUNCT_ONLY for ch in body):
        return None
    out = tidy(body)
    return out or None


def check_static():
    src = io.open(KT, encoding="utf-8").read()
    rules = [
        ("P0 空结果返回 null", "return null" in src),
        ("P1 零宽剥离", "ZERO_WIDTH" in src),
        ("P4 半角转全角", "HALF_PUNCT" in src),
        ("P5 前缀含 中文： 分支", "中文|字幕" in src),
        ("Markdown 剥离", "MD_BOLD" in src),
        ("成对引号剥离", "QUOTE_PAIRS" in src),
        ("重复标点折叠", "DUP_PUNCT" in src),
        ("字面量 null 兜底", "EDGE_NULL" in src),
    ]
    bad = [name for name, ok in rules if not ok]
    for name, ok in rules:
        print(("  OK   " if ok else "  MISS ") + name)
    return bad


def main():
    print("[静态] TranslationSanitizer.kt")
    missing = check_static()
    cases = json.load(io.open(CASES, encoding="utf-8"))["cases"]
    print("\n[用例] %d 条" % len(cases))
    bad = 0
    for c in cases:
        got = sanitize(c["raw"], c.get("source", "hello world"))
        if got != c["expect"]:
            bad += 1
            print("  FAIL %-18s raw=%r expect=%r got=%r  (%s)" % (c["id"], c["raw"], c["expect"], got, c["why"]))
    print("\n一致 %d/%d" % (len(cases) - bad, len(cases)))
    return 1 if bad or missing else 0


if __name__ == "__main__":
    sys.exit(main())
