# -*- coding: utf-8 -*-
"""日语热词的构建期校验。

为什么需要它：sherpa-onnx 的 `EncodeBase`（csrc/utils.cc）遇到词表里没有的字
**只打一行 `Cannot find ID for token ...`，然后继续**，等于拿残缺序列去做上下文偏置；
而热词文件必须走 assets（运行时 OfflineRecognizer 带 assetManager，用绝对路径会读失败
并在 native 层退出），所以运行时改不了 assets，只能在这里把脏词挡在构建前。

判据：
  1. 文件存在且至少 10 条、至多 50 条（再多会摊薄每条的分，且拖慢 beam 的上下文图构建）；
  2. 每条 >= 3 字（两字词只加一次分就被命中，容易把近音词掰过来）；
  3. 每个字都在 tokens.txt 里（纯字符级词表，5224 行，0 个 ▁）；
  4. 没有重复行、没有行尾多余空格、没有 BOM；
  5. 不含拉丁字母/数字/标点（cjkchar 模式下这些可能不在词表，且会把整条污染）。

用法：python tools/verify_hotwords.py [--strict]
退出码 0 = OK，1 = 有硬错误（--strict 时警告也算错）。
"""
import io
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets", "asr")
HOT = os.path.join(ASSETS, "hotwords_ja.txt")
TOKENS = os.path.join(ASSETS, "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01", "tokens.txt")

MIN_LEN = 3
MIN_COUNT = 10
MAX_COUNT = 50

errors = []
warns = []


def read_text(path):
    with io.open(path, "rb") as f:
        raw = f.read()
    if raw.startswith(b"\xef\xbb\xbf"):
        errors.append("hotwords 带 BOM")
        raw = raw[3:]
    return raw.decode("utf-8")


def main():
    if not os.path.exists(TOKENS):
        print("FAIL tokens.txt 不存在: %s" % TOKENS)
        return 1
    vocab = set()
    for line in read_text(TOKENS).splitlines():
        tok = line.split(" ")[0].split("\t")[0].strip()
        if len(tok) == 1:
            vocab.add(tok)
    if not vocab:
        print("FAIL tokens.txt 解析出 0 个单字 token")
        return 1

    if not os.path.exists(HOT):
        print("FAIL hotwords 文件不存在: %s" % HOT)
        return 1
    text = read_text(HOT)
    lines = text.splitlines()

    seen = set()
    good = []
    for i, line in enumerate(lines, 1):
        if line != line.rstrip():
            errors.append("第 %d 行行尾有空白: %r" % (i, line))
        w = line.strip()
        if not w:
            continue
        if w.startswith("#"):
            continue
        if w in seen:
            errors.append("第 %d 行重复: %s" % (i, w))
            continue
        seen.add(w)
        if len(w) < MIN_LEN:
            errors.append("第 %d 行太短(%d字< %d): %s" % (i, len(w), MIN_LEN, w))
            continue
        bad = [c for c in w if c not in vocab]
        if bad:
            errors.append("第 %d 行有词表外字符 %s: %s" % (i, "".join(bad), w))
            continue
        odd = [c for c in w if c.isascii() or c.isdigit()]
        if odd:
            errors.append("第 %d 行含拉丁/数字 %s: %s" % (i, "".join(odd), w))
            continue
        good.append(w)

    n = len(good)
    if n < MIN_COUNT:
        errors.append("有效热词只有 %d 条，少于 %d" % (n, MIN_COUNT))
    if n > MAX_COUNT:
        warns.append("有效热词 %d 条，多于建议上限 %d" % (n, MAX_COUNT))

    print("hotwords_lines=%d 单字=%d" % (len(lines), len(vocab)))
    print("hotwords valid=%d: %s" % (n, " ".join(good)))
    for w in warns:
        print("WARN " + w)
    for e in errors:
        print("ERROR " + e)
    strict = "--strict" in sys.argv
    if errors or (strict and warns):
        print("FAIL hotwords check")
        return 1
    print("HOTWORDS_OK n=%d score_owner=JaHotwords.SCORE" % n)
    return 0


if __name__ == "__main__":
    sys.exit(main())
