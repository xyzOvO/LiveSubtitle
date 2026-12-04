# -*- coding: utf-8 -*-
"""PhraseBook 规则的 Python 镜像：气音短路 / 人名前缀剥离 / 口头禅替换。"""
import io
import re
import sys

KT = r"D:\AI库\一次归档\LiveSubtitleAndroid\app\src\main\java\com\wo\livesub\core\PhraseBook.kt"

SPEAKER = re.compile("^([\u3040-\u9fff]{1,10})[：:]\\s*")
BREATH_SRC = re.compile("^[あぃぅぇぉんはひふへほぁぃぅぇぉっー…、。\\s]{1,6}$")
RULES = [
    ("えーっと", "那个"), ("えっと", "那个"), ("あのー", "那个"), ("あのう", "那个"),
    ("なんか", "怎么说呢"), ("っていうか", "或者说"), ("ですけど", "不过"), ("みたいな", "之类的"),
    ("ご視聴ありがとうございました", ""), ("ご清聴ありがとうございました", ""),
    ("チャンネル登録よろしくお願いします", ""), ("チャンネル登録をお願いします", ""),
]


def pure_breath(src):
    t = src.strip()
    if not t or len(t) > 6 or not BREATH_SRC.match(t):
        return None
    if not any("\u3041" <= ch <= "\u3096" for ch in t):
        return None
    if "ん" in t:
        return "嗯…"
    if "ふ" in t or "は" in t:
        return "呼…"
    return "啊…"


def apply(text):
    t = text.strip()
    if not t:
        return t
    t = SPEAKER.sub("", t).strip()
    if not t:
        return ""
    for a, b in RULES:
        if a in t:
            t = t.replace(a, b)
    return re.sub(r"[ \t]{2,}", " ", t).strip()


CASES = [
    ("ん…", "嗯…"), ("はぁ", "呼…"), ("あっ", "啊…"),
    ("はは", "呼…"),        # 短促笑声也归气音，宁可给"呼…"也不要每次换说法
    ("これは何", None),     # 正常句子必须放行
    ("はい", None),         # 应答词不归气音：它是真词，必须走正常翻译
    ("イヤ", None),         # 片假名不在集合内 → 放行
]
APPLY = [
    ("田中：こんにちは", "こんにちは"),
    ("えーっと、そうですね", "那个、そうですね"),
    ("チャンネル登録をお願いします", ""),
    ("普通の文です", "普通の文です"),
]


def main_bad():
    bad = 0
    print("[气音短路]")
    for src, want in CASES:
        got = pure_breath(src)
        ok = got == want
        bad += 0 if ok else 1
        print(("  OK   " if ok else "  FAIL ") + repr(src) + " -> " + repr(got) + (" == " + repr(want) if ok else " != " + repr(want)))
    print("[译后清洗]")
    for src, want in APPLY:
        got = apply(src)
        ok = got == want
        bad += 0 if ok else 1
        print(("  OK   " if ok else "  FAIL ") + repr(src) + " -> " + repr(got) + ("" if ok else " != " + repr(want)))
    print("[静态] PhraseBook.kt 存在 pureBreath/apply/SPEAKER_PREFIX")
    kt = io.open(KT, encoding="utf-8").read()
    for name in ("fun pureBreath", "fun apply", "SPEAKER_PREFIX", "BREATH_SRC"):
        ok = name in kt
        bad += 0 if ok else 1
        print(("  OK   " if ok else "  MISS ") + name)
    return bad


if __name__ == "__main__":
    sys.exit(1 if main_bad() else 0)
