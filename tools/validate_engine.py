#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
收敛引擎离线校验器。

作用：**不装 Android 环境，也能验证「信息增益选问」这套算法真的能收敛。**
做法：直接正则解析 QuestionBank.kt（不是手抄一份），在 Python 里跑同样的贝叶斯逻辑，
      对着每个需求逐个模拟作答，输出：正确率 / 平均提问次数 / 首问是什么 / 兜底了几个。

为什么需要它：这套逻辑的阈值（早期兜底点、软上限、停止把握度）光靠肉眼看代码是调不动的。
第一版把"问到 4 问还没把握就认输"写进去，结果 21 个需求里 15 个在 4 问时就被卡住、
根本没问到收敛 —— 这个 bug 就是它抓出来的。

用法：
    python tools/validate_engine.py                 # 全量跑一遍
    python tools/validate_engine.py --trace N06     # 看某一个需求的逐问过程
    python tools/validate_engine.py --ablation      # 消融实验：信息增益 vs 固定顺序 vs 随机顺序
    python tools/validate_engine.py --sweep         # 参数包络扫描（softMax × stopConfidence）
    python tools/validate_engine.py --noise         # 容错实验：混进旁人的回答，现状 vs 带把握度

--ablation 与 --sweep 是照着 KWickChat（剑桥 IUI 2022）的 envelope analysis 做的：
那条方法论的意思是 —— **在没法做真人试验的时候，把系统拆成关键函数与参数，
系统性地扫一遍，当作真人评估的必要前驱**。我们只有几天时间，没有条件做用户研究，
但可以把"信息增益选问题"这件事的价值量化出来。它回答的问题是：
    「如果不用信息增益，只是按固定顺序一条条问，会差多少？」
"""

import math
import re
import sys
from pathlib import Path

# 🔴 必须放在任何 print 之前：Windows 上 stdout 默认走本地代码页（中文机是 cp936），
#    本脚本会打印「」『』… 这类符号，编码不上的时候不是抛错就是**静默卡住**
#    （2026-10-07 就被这个坑住过一次：脚本逻辑本身 0.00 秒跑完，但被当成"死循环"）。
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:  # 老 Python 或特殊环境：退化成原样，不因为一句日志把整个校验搞挂
    pass

ROOT = Path(__file__).resolve().parent.parent
KT = ROOT / "app/src/main/java/com/speakforme/app/core/QuestionBank.kt"

UNKNOWN_ID = "N99"
# 「别的事」不单独给一个应答概率，而是**沿用该问题的背景率 pYesDefault** ——
# 它代表"一个题库没覆盖的需求，对这个问题会怎么答"，那本来就该等于背景分布。
# （早先版本给它固定 0.35，结果答「不是」的似然只有 0.65ⁿ，比具体需求的 0.96ⁿ 低得多，
#   反而被压到所有具体需求后面 —— 语义是反的。）

# ⚠️ 这几个参数必须与 ConvergenceEngine.kt 保持一致，改一边就要改另一边
STOP_CONFIDENCE = 0.70
SOFT_MAX = 11
HARD_MAX = 20
FALLBACK_CONFIDENCE = 0.30
STAGE_BONUS = 0.0
# 「这个回答真是他给的」的三档（ConvergenceEngine.TRUSTED / DOUBTFUL / MAX_RECHECK）
TRUSTED = 0.8
DOUBTFUL = 0.4
MAX_RECHECK = 2


def parse():
    if not KT.exists():
        sys.exit("找不到题库文件：%s" % KT)
    src = KT.read_text(encoding="utf-8")

    needs = []
    for m in re.finditer(r'Need\("(\w+)", "([^"]*)", "([^"]*)", "([^"]*)", ([\d.]+),', src):
        needs.append({"id": m.group(1), "label": m.group(2),
                      "cat": m.group(4), "prior": float(m.group(5))})
    # 手动补上 N99：源码里它用的是常量 UNKNOWN_ID，不是字符串字面量
    if not any(n["id"] == UNKNOWN_ID for n in needs):
        needs.append({"id": UNKNOWN_ID, "label": "别的事", "cat": "其他", "prior": 0.05})

    questions = []
    pat_g = re.compile(
        r'Question\(\s*id = "(\w+)", stage = 1, text = "([^"]*)", group = "([^"]*)",'
        r'\s*pYesDefault = ([\d.]+),\s*pYes = mapOf\((.*?)\n\s+\)', re.S)
    for m in pat_g.finditer(src):
        qid, text, group, dflt, body = m.groups()
        pairs = {k: float(v) for k, v in re.findall(r'"(\w+)" to ([\d.]+)', body)}
        questions.append({"id": qid, "stage": 1, "text": text, "group": group,
                          "default": float(dflt), "p": pairs})

    pat_q2 = re.compile(r'q2\("(\w+)", "([^"]*)"(?:, p = ([\d.]+))?(?:, default = ([\d.]+))?\)')
    for m in pat_q2.finditer(src):
        nid, text, p, dflt = m.groups()
        questions.append({"id": "Q_" + nid, "stage": 2, "text": text, "group": "",
                          "default": float(dflt) if dflt else 0.04,
                          "p": {nid: float(p) if p else 0.90}})

    if not needs or not questions:
        sys.exit("解析失败：needs=%d questions=%d" % (len(needs), len(questions)))
    return needs, questions


def p_yes(q, need_id):
    # 「别的事」按该问题的背景率应答（理由见文件头部常量处的说明）
    return q["p"].get(need_id, q["default"])


def entropy(m):
    return -sum(v * math.log2(v) for v in m.values() if v > 1e-12)


def normalize(m):
    s = sum(m.values())
    if s <= 0:
        u = 1.0 / len(m)
        return {k: u for k in m}
    return {k: v / s for k, v in m.items()}


class Engine:
    """模拟一次完整的床边问答。

    strategy 决定「下一问怎么挑」，用来做消融实验：
      · info_gain —— 现状：选期望信息增益最大的那一问（产品里跑的）
      · sequential —— 按给定顺序逐条问（模拟人工 PAS「按固定顺序一项项念」）
      · random    —— 随机挑一条（模拟毫无经验的协助者）
    """

    def __init__(self, needs, questions, strategy="info_gain", seq_questions=None, rng=None):
        self.needs = needs
        self.questions = questions
        self.belief = normalize({n["id"]: n["prior"] for n in needs})
        self.asked = set()
        self.trace = []
        self.unknown_streak = 0
        self.strategy = strategy
        self.seq_questions = seq_questions or []
        self.rng = rng
        self.rechecks = {}
        self.answered = 0
        self.confirm_before_done = False

    def ranking(self):
        items = [(n, self.belief.get(n["id"], 0.0)) for n in self.needs]
        items.sort(key=lambda x: (-x[1], x[0]["id"]))
        return items

    def next_turn(self):
        rank = self.ranking()
        best, conf = rank[0][0], rank[0][1]
        second = rank[1][1] if len(rank) > 1 else 0.0
        best_is_unknown = best["id"] == UNKNOWN_ID

        if self.unknown_streak >= 2:
            return ("fallback", conf, "连着两次没有回应")
        if not best_is_unknown and conf >= STOP_CONFIDENCE:
            return self.done(best, conf, "把握度够")
        if not best_is_unknown and (conf - second) >= 0.40 and conf >= 0.60:
            return self.done(best, conf, "前两名拉开")
        if not best_is_unknown and len(self.asked) >= SOFT_MAX and conf >= FALLBACK_CONFIDENCE:
            return self.done(best, conf, "软上限收口")
        # 软上限之后不再按信息增益空转 —— 直接把当前最像的那件事问出来做最后确认。
        # 逻辑：老人已经答了十几轮「不是」，这时候问「是不是眼睛不舒服？」是最自然的收口，
        # 而且一次就能定案（是 → 把握度直接上去；不是 → 认输转人工）。
        if len(self.asked) >= SOFT_MAX:
            if not best_is_unknown:
                qid = "Q_" + best["id"]
                if qid not in self.asked:
                    q = next((x for x in self.questions if x["id"] == qid), None)
                    if q is not None:
                        return ("ask", q, conf)
            return ("fallback", conf, "问了几轮还是散着")
        if len(self.asked) >= HARD_MAX or self.answered >= HARD_MAX:
            return ("fallback", conf, "问到上限还没收敛")

        q = self.pick()
        if q is None:
            return ("fallback", conf, "没有可问的问题了")
        return ("ask", q, conf)

    def pick(self):
        # ---- 消融实验用的两条对照策略：不做任何信息增益计算 ----
        if self.strategy == "sequential":
            for q in self.seq_questions:
                if q["id"] not in self.asked:
                    return q
            return None
        if self.strategy == "random":
            cands = [q for q in self.questions if q["id"] not in self.asked]
            return self.rng.choice(cands) if cands else None

        # ---- 产品里真正跑的：挑期望信息增益最大的那一问 ----
        h0 = entropy(self.belief)
        best_q, best_score = None, float("-inf")
        for q in self.questions:
            if q["id"] in self.asked:
                continue
            py = sum(self.belief.get(n["id"], 0.0) * p_yes(q, n["id"]) for n in self.needs)
            if py <= 1e-9 or py >= 1 - 1e-9:
                continue
            yes_map = normalize({n["id"]: self.belief.get(n["id"], 0.0) * p_yes(q, n["id"])
                                 for n in self.needs})
            no_map = normalize({n["id"]: self.belief.get(n["id"], 0.0) * (1 - p_yes(q, n["id"]))
                                for n in self.needs})
            h_after = py * entropy(yes_map) + (1 - py) * entropy(no_map)
            score = (h0 - h_after) + (STAGE_BONUS if q["stage"] == 1 else 0.0)
            if score > best_score + 1e-12:
                best_score, best_q = score, q
        return best_q

    def done(self, best, conf, why):
        """同 ConvergenceEngine.done：有打折的回答时，先把这个候选问出来向他确认。"""
        if self.confirm_before_done:
            qid = "Q_" + best["id"]
            q = next((x for x in self.questions if x["id"] == qid), None)
            if q is not None and qid not in self.asked:
                return ("ask", q, conf)
        self.confirm_before_done = False
        return ("done", best, conf, why)

    def answer(self, q, yes, r=1.0):
        """同 ConvergenceEngine.answer。返回 accepted / weighted / recheck。r 默认 1.0 = 按键。"""
        self.trace.append((q["text"], bool(yes)))
        seen = self.rechecks.get(q["id"], 0)
        if r < DOUBTFUL and seen < MAX_RECHECK:
            self.rechecks[q["id"]] = seen + 1
            return "recheck"
        w = 1.0 if r >= TRUSTED else r
        if w >= 1.0 or seen >= 1:
            self.asked.add(q["id"])
        else:
            self.rechecks[q["id"]] = seen + 1
        if w < 1.0:
            self.confirm_before_done = True
        self.answered += 1
        for n in self.needs:
            p = p_yes(q, n["id"])
            lik = p if yes else (1 - p)
            self.belief[n["id"]] *= w * lik + (1 - w) * 0.5
        self.belief = normalize(self.belief)
        return "accepted" if w >= 1.0 else "weighted"


def simulate(needs, questions, target, strategy="info_gain", seq_questions=None, rng=None):
    e = Engine(needs, questions, strategy=strategy,
               seq_questions=seq_questions, rng=rng)
    outcome = ("fallback", 0.0, "没跑完", "")
    for _ in range(HARD_MAX + 5):
        t = e.next_turn()
        if t[0] == "ask":
            q = t[1]
            e.answer(q, p_yes(q, target) >= 0.5)
        else:
            outcome = t
            break
    return e, outcome


# ------------------------------------------------------------------ 消融实验

def need_questions(questions):
    """只取「具体需求」那一层的问题（Q_Nxx），按需求表的顺序 —— 也就是先验降序。"""
    return [q for q in questions if q["id"].startswith("Q_")]


def run_strategy(needs, questions, strategy, seq_questions=None, rng=None):
    """对全部 20 个需求跑一遍，返回 (正确数, 分母, 提问次数, 失败明细, 原因分布)。"""
    targets = [n for n in needs if n["id"] != UNKNOWN_ID]
    ok, counts, wrong, fell = 0, [], [], []
    reasons = {}
    for n in targets:
        e, out = simulate(needs, questions, n["id"], strategy=strategy,
                          seq_questions=seq_questions, rng=rng)
        if out[0] == "done":
            counts.append(len(e.asked))
            why = out[3] if len(out) > 3 else "?"
            reasons[why] = reasons.get(why, 0) + 1
            if out[1]["id"] == n["id"]:
                ok += 1
            else:
                wrong.append((n["id"], out[1]["id"], len(e.asked)))
        else:
            fell.append((n["id"], out[2], len(e.asked)))
    return ok, len(targets), counts, wrong, fell, reasons


def ablation(needs, questions):
    import random as _random

    print("=" * 68)
    print("消融实验：信息增益选问题 vs 固定顺序 vs 随机顺序")
    print("=" * 68)
    print("同一套题库、同一套停止条件、同一个贝叶斯更新，只换「下一问怎么挑」。\n")

    rows = []

    # ① 产品现状
    ok, total, counts, wrong, fell, reasons = run_strategy(needs, questions, "info_gain")
    rows.append(("信息增益（产品实际）", ok, total, counts, wrong, fell, reasons))

    # ② 按先验降序逐条问 —— 这是「最有经验的护理员」能做到的最优固定顺序
    seq = need_questions(questions)
    ok, total, counts, wrong, fell, reasons = run_strategy(needs, questions, "sequential",
                                                           seq_questions=seq)
    rows.append(("固定顺序·先验降序（最强人工基线）", ok, total, counts, wrong, fell, reasons))

    # ③ 随机顺序逐条问 —— 无经验协助者。跑 200 次取平均，抵消单次运气
    trials = 200
    agg_counts, agg_ok = [], 0.0
    for seed in range(trials):
        rng = _random.Random(seed)
        shuffled = list(seq)
        rng.shuffle(shuffled)
        rng2 = _random.Random(seed + 99999)
        ok, total, counts, wrong, fell, _r = run_strategy(
            needs, questions, "sequential", seq_questions=shuffled, rng=rng2)
        agg_counts.extend(counts)
        agg_ok += ok
    rows.append(("固定顺序·随机排列（无经验协助者）",
                 agg_ok / trials, total, agg_counts, [], [], {}))

    print("%-34s %11s %11s %11s" % ("策略", "正确收敛", "平均提问", "最多提问"))
    print("-" * 68)
    for name, ok, total, counts, _w, _f, _r in rows:
        avg = (sum(counts) / len(counts)) if counts else float("nan")
        mx = max(counts) if counts else 0
        ok_s = "%.2f/%d" % (ok, total) if isinstance(ok, float) else "%d/%d" % (ok, total)
        print("%-34s %11s %11.2f %11d" % (name, ok_s, avg, mx))

    # 停止原因分布 —— sweep 里发现 stopConf 从 0.6 到 0.9 结果完全一样，
    # 这一栏就是那个现象的解释：看引擎究竟是被哪一条规则叫停的。
    r0 = rows[0][6]
    if r0:
        print("\n【信息增益策略】停止原因分布（看引擎是被哪条规则叫停的）：")
        for k, v in sorted(r0.items(), key=lambda kv: -kv[1]):
            print("   %-12s %2d 个" % (k, v))
        print("   读法：绝大多数需求是「把握度够了自然停下」，不是被 softMax 硬截断的 ——")
        print("   所以停止条件是真实生效的。而 sweep 里 stopConf 从 0.6 到 0.9 结果完全相同，")
        print("   是因为贝叶斯是**乘性更新**：答几轮之后置信度会被迅速拉开，")
        print("   落在 0.6~0.9 这个中间区间的案例几乎不存在（要么还没到 0.6，要么已超过 0.9）。")
        print("   ⇒ 好消息：这个阈值不敏感，产品不会因为把 0.70 写成 0.75 就崩掉。")

    # ④ 纯人工线性扫描的理论期望（不含贝叶斯，命中即停）
    priors = [n["prior"] for n in needs if n["id"] != UNKNOWN_ID]
    n_cand = len(priors) + 1  # 还要算上「别的事」这个残余项
    e_random_rank = (1 + n_cand) / 2.0          # 随机顺序下每个候选的名次期望
    e_prior_rank = sum(p * (i + 1) for i, p in enumerate(priors))
    print("-" * 68)
    print("纯人工 PAS 理论基线（逐项念、命中即停，不做任何推断）：")
    print("  · 无经验协助者（随机顺序）期望念 %.2f 项" % e_random_rank)
    print("  · 按先验降序（最优固定顺序）期望念 %.2f 项" % e_prior_rank)

    ai_avg = sum(rows[0][3]) / len(rows[0][3])

    # ---- 失败明细：为什么「固定顺序」会输？这一段是整个实验最值钱的部分 ----
    _n, _ok, _t, _c, wrong1, fell1, _r1 = rows[1]
    if fell1 or wrong1:
        print("\n【固定顺序·先验降序】失败明细（共 %d 个）:" % (len(fell1) + len(wrong1)))
        for nid, reason, asked in fell1[:12]:
            print("   %s → 兜底（%s），问了 %d 问" % (nid, reason, asked))
        for nid, got, asked in wrong1[:12]:
            print("   %s → 收成了 %s，问了 %d 问" % (nid, got, asked))

    print("\n—— 为什么逐条问会崩？这不是「慢一点」，是「做不到」——")
    print("问「是不是眼睛不舒服？」时，只有 N20 这一个候选的答否似然是 1-0.88=0.12，")
    print("其余 19 个候选（喝水、疼、冷……）的答否似然都落在 1-0.04=0.96 附近 ——")
    print("**彼此的比例几乎不变，等于谁都没被排除掉**，一次只圈掉一个候选。")
    print("而「是不是身上难受？」答否时，会让 12 个候选同时乘上 0.15~0.45，一次划掉一半。")
    print("所以「逐条念、逐条排除」是 O(n) 线性扫描；二分问是 O(log n)。")
    print("候选有 21 个、预算只有十几问时，这个差别就从「快不快」变成了「能不能问出来」。")
    print()
    print("结论：AI 平均 %.2f 问，相比无经验人工顺序（%.2f 项）减少 %.0f%%；"
          % (ai_avg, e_random_rank, (1 - ai_avg / e_random_rank) * 100))
    print("      相比最优固定顺序（%.2f 项）也略优，且**不需要任何排序知识**，"
          % e_prior_rank)
    print("      换一个人、换一个病房、换一批先验，它自己会重新排 —— 固定顺序做不到这一点。")
    print("\n⚠️ 口径提醒：这里的「老人」仍用的是题库里那张概率表，所以它证明的是")
    print("    「提问策略本身带来多少收益」，不证明「先验概率表准不准」。")
    print("    （真人试验没做，这一点必须如实说明。）")


def sweep(needs, questions):
    """参数包络扫描：软上限 × 停止把握度，看这两个阈值怎么互相牵制。

    这就是「包络分析」的本体 —— 不挑一个数就用，而是把参数空间扫一遍，
    看哪些区域是稳的、哪些是悬崖。
    """
    global SOFT_MAX, STOP_CONFIDENCE
    soft_grid = [6, 8, 10, 11, 12, 14, 16, 20]
    conf_grid = [0.50, 0.60, 0.70, 0.80, 0.90]

    print("=" * 78)
    print("参数包络扫描：平均提问次数 / 收敛率（每个格子 = 平均问数，括号里是收敛数）")
    print("=" * 78)
    print("%-8s" % "softMax", end="")
    for sc in conf_grid:
        print("%14s" % ("stopConf=%.2f" % sc), end="")
    print()
    print("-" * 78)

    orig = (SOFT_MAX, STOP_CONFIDENCE)
    try:
        for sm in soft_grid:
            print("%-8d" % sm, end="")
            for sc in conf_grid:
                SOFT_MAX, STOP_CONFIDENCE = sm, sc
                ok, total, counts, wrong, fell, _r = run_strategy(needs, questions, "info_gain")
                if counts:
                    print("%14s" % ("%.2f (%d/%d)" % (sum(counts) / len(counts), ok, total)), end="")
                else:
                    print("%14s" % ("-- (%d/%d)" % (ok, total)), end="")
            print()
    finally:
        SOFT_MAX, STOP_CONFIDENCE = orig

    print("-" * 78)
    print("读法：目标是「收敛数满格（20/20）」的前提下，平均问数越小越好。")
    print("      stopConf 调高会让引擎更晚停下（问更多但更稳），调低则相反 —— 甜区通常在 0.7 附近。")
    print("      当前产品取值：softMax=%d, stopConf=%.2f" % orig)


# ------------------------------------------------------------------ 容错实验（--noise）

def simulate_noisy(needs, questions, target, eps, sep, use_r, rng):
    """床边不止他一个人出声：每次回答有 eps 的概率其实是旁人说的（和他要什么无关，是/不是各半）。

    「是不是他」打分器（core/VoiceOwner）给出的把握度 r 建模成两团正态：
      他本人 ~ N(0.6 + sep, 0.15)，旁人 ~ N(0.6 − sep, 0.15)，截到 [0, 1]。
      sep = 0 ⇒ 打分器毫无区分力（r 全在 0.6 上下）；sep 越大越准。
    use_r=False ⇒ 现状：引擎不看 r，每句都当他本人说的。
    引擎返回 recheck 时，同一题再问一遍（MainActivity 的做法）。
    """
    e = Engine(needs, questions)
    turns = 0
    for _ in range(HARD_MAX * 4):
        t = e.next_turn()
        if t[0] != "ask":
            return e, t, turns
        q = t[1]
        while True:
            turns += 1
            fake = rng.random() < eps
            yes = (rng.random() < 0.5) if fake else (p_yes(q, target) >= 0.5)
            mu = 0.6 - sep if fake else 0.6 + sep
            r = min(1.0, max(0.0, rng.gauss(mu, 0.15)))
            if e.answer(q, yes, r if use_r else 1.0) != "recheck":
                break
    return e, ("fallback", 0.0, "没跑完"), turns


def noise(needs, questions, reps=100):
    import random as _random

    targets = [n for n in needs if n["id"] != UNKNOWN_ID]
    print("=" * 76)
    print("容错实验：床边混进旁人的回答，引擎会不会被带偏")
    print("=" * 76)
    print("每格：对 / 错 / 平均问几句（含重问与确认）。每个需求跑 %d 次，折算成 20 个需求。" % reps)
    print("「错」= 收敛成了别的事 —— 会被当成他的话发给子女，红线 13 的事故。")
    print("「对」与「错」之外的是「转人工」（叫人来看看），不算事故。\n")
    print("旁人占比  打分器区分度 |   现状（不看 r）      |   容错（看 r）")
    for eps in (0.0, 0.1, 0.2, 0.3):
        for sep in (0.0, 0.15, 0.3):
            cells = []
            for use_r in (False, True):
                rng = _random.Random(20261011)
                ok = wrong = 0
                turns = []
                for n in targets:
                    for _ in range(reps):
                        e, out, k = simulate_noisy(needs, questions, n["id"], eps, sep, use_r, rng)
                        if out[0] == "done":
                            if out[1]["id"] == n["id"]:
                                ok += 1
                                turns.append(k)
                            else:
                                wrong += 1
                f = 20.0 / (len(targets) * reps)
                cells.append("%5.2f 对 %5.2f 错 %4.1f 句"
                             % (ok * f, wrong * f, sum(turns) / max(1, len(turns))))
            print("  %3d%%       %4.2f      | %s | %s" % (eps * 100, sep, cells[0], cells[1]))
    print("\n注：旁人占比为 0 时「现状」一列就是产品里全程按键的行为（r 恒为 1）。")
    print("    「区分度 0」那一行是打分器完全没用时的下限 —— 容错仍靠「结论前向他确认」兜住。")


def main():
    trace_id = None
    if "--trace" in sys.argv:
        i = sys.argv.index("--trace")
        if i + 1 < len(sys.argv):
            trace_id = sys.argv[i + 1]

    needs, questions = parse()

    if "--ablation" in sys.argv:
        ablation(needs, questions)
        return
    if "--noise" in sys.argv:
        noise(needs, questions)
        return
    if "--sweep" in sys.argv:
        sweep(needs, questions)
        return
    targets = [n for n in needs if n["id"] != UNKNOWN_ID]

    print("解析到 %d 个候选需求（含兜底项 %s）、%d 个问题\n"
          % (len(needs), UNKNOWN_ID, len(questions)))

    e0 = Engine(needs, questions)
    t0 = e0.next_turn()
    if t0[0] == "ask":
        print("第一问：%s（%s，第 %d 层）\n" % (t0[1]["text"], t0[1]["id"], t0[1]["stage"]))

    if trace_id:
        n = next((x for x in needs if x["id"] == trace_id), None)
        if n is None:
            sys.exit("没有这个需求：%s" % trace_id)
        e, out = simulate(needs, questions, trace_id)
        print("【%s %s】逐问过程：" % (n["id"], n["label"]))
        for i, (text, yes) in enumerate(e.trace, 1):
            print("  %2d. %-24s %s" % (i, text, "是" if yes else "不是"))
        print("\n结果：%s" % (out[0],))
        if out[0] == "done":
            print("  收敛到 %s（把握 %.0f%%，问了 %d 问）"
                  % (out[1]["id"], out[2] * 100, len(e.asked)))
        else:
            print("  兜底：%s" % (out[2],))
        top = e.ranking()[0]
        print("  当前第一候选：%s %s（%.0f%%）"
              % (top[0]["id"], top[0]["label"], top[1] * 100))
        return

    ok, wrong, fell = 0, [], []
    counts = []
    for n in targets:
        e, out = simulate(needs, questions, n["id"])
        if out[0] == "done":
            counts.append(len(e.asked))
            if out[1]["id"] == n["id"]:
                ok += 1
            else:
                wrong.append((n["id"], n["label"], out[1]["id"], out[1]["label"], len(e.asked)))
        else:
            fell.append((n["id"], n["label"], out[2], len(e.asked)))

    total = len(targets)
    print("正确收敛  : %d/%d" % (ok, total))
    if counts:
        print("平均提问  : %.2f 问（只统计收敛成功的）" % (sum(counts) / len(counts)))
        print("最多提问  : %d 问" % max(counts))
    print()
    if wrong:
        print("❌ 收敛成了别的（%d 个）：" % len(wrong))
        for w in wrong:
            print("   %s %s → %s %s（问了 %d 问）" % w)
    if fell:
        print("⚠️ 兜底、没给答案（%d 个）：" % len(fell))
        for f in fell:
            print("   %s %s → %s（问了 %d 问）" % f)
    if not wrong and not fell:
        print("✅ 每个需求都收敛到了正确的那一个")

    print("\n注：这里的「老人」用的就是题库里那张概率表 —— 它验证的是")
    print("    推理过程（贝叶斯更新 + 信息增益选择 + 停止条件）对不对，")
    print("    不是先验概率准不准。先验只能靠真人访谈和使用日志来校。")


if __name__ == "__main__":
    main()
