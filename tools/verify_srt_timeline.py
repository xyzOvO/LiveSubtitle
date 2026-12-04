# -*- coding: utf-8 -*-
"""校验自动落盘 SRT 的时间轴。

背景：`SubtitleRecorder` 早期写的是**会话内相对毫秒**，一天一个文件追加写，于是当天第二次
开播开始，新块时间轴整体退回 00:00 —— 真机 `2026-12-04.srt` 301 块里 233 块倒退，播放器只认
第一段。改成墙钟折算之后再跑这个脚本应当 0 倒退。

用法：
  adb shell "run-as com.wo.livesub cat files/subtitles/2026-12-04.srt" > srt.txt   # 注意 ADB 输出是 UTF-16
  python tools/verify_srt_timeline.py srt.txt [--allow-overlap]
退出码 0 = 时间轴单调且每块 end > start；1 = 有问题。
"""
import io
import re
import sys

TS = re.compile(r"(\d\d):(\d\d):(\d\d),(\d\d\d) --> (\d\d):(\d\d):(\d\d),(\d\d\d)")


def load(path):
    raw = io.open(path, "rb").read()
    for enc in ("utf-16", "utf-16-le", "utf-8", "gbk"):
        try:
            text = raw.decode(enc)
        except Exception:
            continue
        if "-->" in text:
            return text.replace("\x00", "")
    return raw.decode("utf-8", errors="replace")


def main():
    if len(sys.argv) < 2:
        print("usage: verify_srt_timeline.py <srt-file> [--allow-overlap]")
        return 1
    allow_overlap = "--allow-overlap" in sys.argv
    text = load(sys.argv[1])
    blocks = []
    for line in text.split("\n"):
        m = TS.search(line)
        if not m:
            continue
        g = [int(x) for x in m.groups()]
        s = ((g[0] * 60 + g[1]) * 60 + g[2]) * 1000 + g[3]
        e = ((g[4] * 60 + g[5]) * 60 + g[6]) * 1000 + g[7]
        blocks.append((s, e))
    if not blocks:
        print("FAIL 没解析到任何时间轴行")
        return 1
    bad_end = [i for i, (s, e) in enumerate(blocks, 1) if e <= s]
    back = []
    prev_end = -1
    for i, (s, e) in enumerate(blocks, 1):
        if s < prev_end - 50:
            back.append((i, s, prev_end))
        prev_end = max(prev_end, e)
    print("blocks=%d first=%d..%d last=%d..%d" % (len(blocks), blocks[0][0], blocks[0][1],
                                                  blocks[-1][0], blocks[-1][1]))
    if bad_end:
        print("ERROR end<=start: %s" % bad_end[:10])
    if back:
        for i, s, pe in back[:10]:
            print("ERROR block %d 回退: start=%d < 上一块 end=%d" % (i, s, pe))
    if bad_end or (back and not allow_overlap):
        print("FAIL timeline")
        return 1
    print("TIMELINE_OK monotonic=%d" % len(blocks))
    return 0


if __name__ == "__main__":
    sys.exit(main())
