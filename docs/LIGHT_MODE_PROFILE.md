# 日语轻语模式判定集与参数档

## 为什么单独做一份

轻语场景和「新闻、纪录片、动画」不是同一类负载，用同一套阈值会两头不讨好：

- **气声**：高频能量低，Silero 概率常年 0.3–0.5 → 默认 `threshold = 0.5f`（`AsrEngine.kt:222`）判成非语音，
  段都不产生，日志里连 DROP 都没有。
- **台词本来就短**：`え` / `ん` / `ね` / `夢` 是完整台词，不是噪声。而闸门 `AsrQualityGate.kt:92`
  `text.length < 2` 一律丢。
- **句与句之间安静**：轻语 靠耳语、气口、停顿做气氛，0.45s 的 `MIN_SILENCE_DURATION_JA` 会把它切成 2–4 字碎片。
- **收尾话术与 YouTube 幻觉撞车**：`おやすみなさい` 同时在 `HALLUCINATION_PHRASES`（`AsrQualityGate.kt:47`）里，
  轻语节目每期结尾都会说，现在必被丢掉。

所以「判定集」不是给人看的清单，是**回归靶子**：每次调阈值都跑一遍，数字说话。

## 文件

| 文件 | 作用 |
|---|---|
| `tests/ja_light_mode_cases.json` | 30 条判定集。真机 logcat 原文 + 轻声朗读类台本典型句 + 幻觉陷阱，每条标注 `expect` = pass / drop |
| `tools/verify_light_mode_cases.py` | 从 `AsrQualityGate.kt` 抓真实常量与词表，复刻当前规则跑判定集，输出漏译率 / 幻觉漏网率 / GAP 明细，并静态检查 轻语参数档是否落地 |

```bash
python tools/verify_light_mode_cases.py            # 看基线
python tools/verify_light_mode_cases.py -v         # 逐条
python tools/verify_light_mode_cases.py --strict   # CI 用：有 GAP 就失败
```

退出码约定：`0` 无 GAP（或未开 `--strict`）；`1` 开 `--strict` 且有 GAP / 静态契约被破坏。
参数档尚未实现时静态检查输出 `PEND`，不算失败——它在改代码前后都能跑，用来对比。

## 当前基线（2026-12-04，改代码之前）

```
判定集：30 条（应上屏 22 / 应丢弃 8）  一致 21  不一致 9
漏译率（应上屏却被丢）：7/22 = 31.8%
幻觉漏网率（应丢却上屏）：2/8 = 25.0%
```

**7 条漏译**：`え` `ん` `あ` `ね` `夢` `姫`（全被 `too_short` 丢）+ `おやすみなさい`（被幻觉词表误杀）。
**2 条漏网**：`ご清聴ありがとうございました`（词表只有「ご視聴」变体）、
说两遍的 `ご視聴ありがとうございました×2`（整句匹配失效、4 词限制放行、密度也没超）。

## 目标参数档（与 `docs/ISSUE_LOG_2026-12-04.md` 问题 5/6 一致）

| 参数 | 现值 | 轻语 档 | 位置 |
|---|---|---|---|
| VAD `threshold` | 0.5f（全局） | 0.35f（仅 ja） | `AsrEngine.kt:222` |
| `MIN_SILENCE_DURATION_JA` | 0.45f | 1.0f | `AsrEngine.kt:110` |
| ja 是否走 fastCut | 跟随界面开关 | 短路，恒不走 | `AsrEngine.kt:388/394` |
| `MAX_SEGMENT_MS_JA` | 6_000 | 10_000 | `AsrEngine.kt:87` |
| 闸门最短字数（ja） | `< 2` 即丢 | 允许 1 字 | `AsrQualityGate.kt:92` |
| 幻觉词表 | 全局 | `おやすみなさい` 按场景豁免 | `AsrQualityGate.kt:33-48` |

验收线（全部满足才算过）：

- 漏译率 ≤ 5%（当前 31.8%）
- 幻觉漏网率 = 0%（当前 25%）
- `python tools/verify_runtime_rules.py` 与 `tools/check_project.py` 仍全绿

## 扩充判定集的流程

1. 真机跑一场目标内容（轻语 / 直播 / 动画各一场），`adb logcat -d | findstr "final chars="` 导出段文本；
2. 人工标注：这句该不该上屏（不是「识别对不对」，是「该不该出现」）；
3. 追加到 `tests/ja_light_mode_cases.json`，`source` 填 `logcat`，`note` 写清楚判据；
4. 跑 `--strict`，确认没有把老条目弄坏。

判定集只判「上不上屏」，**不判翻译质量**。译文的 CER/人工评分另建一套（需要真值，当前没有）。

## 已知边界

- 判定集里 `expect` 是人标的，不是金标准；有争议的条目（如 `フフフ` 该不该上屏）在 `note` 里写明理由，改动时一并讨论。
- 密度规则用的是 `segSec`（含 VAD 尾部静音，只会偏大），所以密度偏保守——气声场景下调阈值后，
  噪声段更容易起段，密度线是主要防线，不要为了「多出字」把它放宽。
- 参数档落地后，`おやすみなさい` 的豁免需要**场景开关**承载，不能靠语种判断（日语里既可能是 轻语 台词也可能是视频结尾幻觉）。
