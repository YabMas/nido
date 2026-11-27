#!/usr/bin/env python3
"""Stage 3 of the token survey: the reporter.

Derives every figure from the attributor's tables (attributed.jsonl,
wstypes.jsonl) and the collector's events and failures, and writes the
markdown report. Nothing in the report is typed in by hand: prose that states a
number is a template filled from the tables. Tokens only; no cost figure.

usage: report.py --data DIR --until ISO --out REPORT.md
"""
import argparse
import collections
import json
import re
import statistics
from datetime import datetime, timedelta, timezone

CHARS_PER_TOKEN = 4.0   # the printed rate for estimating tokens from recorded text

PHASES = [  # (intent phase, roles in it)
    ("intake/triage", ["intake/triage"]),
    ("baseline rounds", ["baseline authoring", "baseline rounds: judge", "baseline rounds: amend"]),
    ("design rounds", ["design authoring", "design rounds: judge", "design rounds: amend"]),
    ("review-loop amend/judge", ["review loop: judge", "review loop: fix", "review loop: warden",
                                 "review loop: verdict"]),
    ("implementation seats", ["implementation seats"]),
    ("local CI/fix", ["local CI/fix"]),
    ("landing", ["landing"]),
    ("conductor turns", ["conductor turns"]),
    ("operator chat", ["operator chat"]),
    ("other nido runs", ["review-loop analysis", "improvement sweep", "review-queue grooming",
                         "other triggered runs", "review: unrecognised"]),
    ("title sweep", ["title sweep"]),
    ("unattributed", ["unattributed"]),
]
ROLES = [r for _, rs in PHASES for r in rs]
LOOP_ROLES = {"baseline rounds: judge", "baseline rounds: amend", "design rounds: judge",
              "design rounds: amend", "review loop: judge", "review loop: fix",
              "review loop: warden", "review loop: verdict"}
STORE = {"transcript": "~/.claude/projects (transcripts)",
         "turn-stream": "~/.nido/core/turns (turn streams)",
         "run-stream": "~/.nido/runs (review-loop stream logs)",
         "codex-rollout": "~/.codex/sessions (codex rollouts)",
         "codex-log-footer": "~/.nido/runs (codex log footers, estimates)"}


def instant_us(s):
    """The instant ISO-8601 string `s` names, in whole microseconds since the
    epoch: timestamps are ordered by these, never as strings, which sort wrong
    across fractional precisions and UTC offsets."""
    dt = datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", s).replace("Z", "+00:00"))
    if dt.tzinfo is None:
        dt = dt.astimezone()
    return (dt - datetime(1970, 1, 1, tzinfo=timezone.utc)) // timedelta(microseconds=1)


def load(p):
    with open(p) as f:
        return [json.loads(l) for l in f if l.strip()]


def M(n):
    if n is None:
        return "—"
    if abs(n) >= 1e9:
        return f"{n / 1e9:,.2f}B"
    if abs(n) >= 1e6:
        return f"{n / 1e6:,.1f}M"
    if abs(n) >= 1e3:
        return f"{n / 1e3:,.1f}k"
    return f"{n:,.0f}"


def loop_role(r):
    """The review-loop role a row's log names, attributed or not: drivers count
    a review round whatever workstream claimed it."""
    return r.get("review_role") or r["role"]


def pct(a, b):
    return f"{100 * a / b:.1f}%" if b else "—"


def ctx(r):
    return (r["inp"] or 0) + (r["cr"] or 0) + (r["cw"] or 0)


class Acc:
    """Per-category sums. Aggregate rows count only in 'agg' and the total."""
    def __init__(self):
        self.inp = self.cr = self.cw5 = self.cw1h = self.cwx = self.out = self.agg = 0
        self.n = 0       # model responses, measured per response
        self.n_agg = 0   # aggregate observations, which are not responses
        self.unknown = collections.Counter()

    def add(self, r):
        if not r["measured"]:
            self.n_agg += 1
            self.agg += r["total"]
            return
        self.n += 1
        self.inp += r["inp"] or 0
        self.cr += r["cr"] or 0
        self.out += r["out"] or 0
        if r["cw"] is not None:
            if r["cw5"] is not None or r["cw1h"] is not None:
                c5, c1 = r["cw5"] or 0, r["cw1h"] or 0
                if c5 + c1 > r["cw"]:
                    # The split can exceed the total it splits; keep the total exact.
                    c5 = r["cw"] * c5 // (c5 + c1)
                    c1 = r["cw"] - c5
                self.cw5 += c5
                self.cw1h += c1
                self.cwx += r["cw"] - c5 - c1
            else:
                self.cwx += r["cw"]
        for c in ("inp", "cr", "cw", "out"):
            if r[c] is None:
                self.unknown[c] += 1

    @property
    def total(self):
        return self.inp + self.cr + self.cw5 + self.cw1h + self.cwx + self.out + self.agg


CAT_HEAD = "| input | cache-read | cache-write 5m | cache-write 1h | cache-write (no split) | output | aggregate-only (est.) | total |"
CAT_SEP = "|---:|---:|---:|---:|---:|---:|---:|---:|"


def cat_cells(a):
    return (f"| {M(a.inp)} | {M(a.cr)} | {M(a.cw5)} | {M(a.cw1h)} | {M(a.cwx)} | {M(a.out)} "
            f"| {M(a.agg)} | {M(a.total)} |")


def table(lines, first_cols, rows, grand):
    """rows: list of (label cells list, Acc)."""
    lines.append("| " + " | ".join(first_cols) + " " + CAT_HEAD + " share |")
    lines.append("|" + "---|" * len(first_cols) + CAT_SEP[1:] + "---:|")
    for cells, a in rows:
        lines.append("| " + " | ".join(cells) + " " + cat_cells(a) + f" {pct(a.total, grand)} |")


def median(xs):
    return statistics.median(xs) if xs else 0


def p90(xs):
    if not xs:
        return 0
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(0.9 * len(xs)))]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--until", required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    D = a.data
    rows = load(f"{D}/attributed.jsonl")
    wst = {w["ws"]: w for w in load(f"{D}/wstypes.jsonl")}
    rules = json.load(open(f"{D}/typerules.json"))
    failures = load(f"{D}/failures.jsonl")
    grand = sum(r["total"] for r in rows)
    measured = [r for r in rows if r["measured"]]
    L = []
    w = L.append

    # ---------------------------------------------------------------- launches
    by_launch = collections.defaultdict(list)
    for r in measured:
        by_launch[r["launch_key"]].append(r)
    pos = {}
    # A tool result stays in the context it entered until the context is
    # compacted: a call whose context is under half the previous call's.
    carry_until = {}
    for k, rs in by_launch.items():
        # The launch's own order, timestamp or not: the stream's ordinal, with a
        # response only the transcript holds placed after the one it follows.
        rs.sort(key=lambda r: r["launch_ord"])
        cuts = [i for i in range(1, len(rs)) if ctx(rs[i]) < 0.5 * ctx(rs[i - 1])]
        for i, r in enumerate(rs):
            pos[r["mid"]] = (k, i, len(rs))
            nxt = next((c for c in cuts if c > i), len(rs))
            carry_until[r["mid"]] = nxt - i - 1
    mid_row = {r["mid"]: r for r in measured}

    # ---------------------------------------------------------------- events
    calls, results = {}, {}
    with open(f"{D}/events.jsonl") as f:
        for l in f:
            e = json.loads(l)
            if e["kind"] == "tool_call" and e.get("tool_use_id"):
                calls.setdefault(e["tool_use_id"], e)
            elif e["kind"] == "tool_result" and e.get("tool_use_id"):
                prev = results.get(e["tool_use_id"])
                if prev is None or e["chars"] > prev:
                    results[e["tool_use_id"]] = e["chars"]

    # Tool calls joined to the response that made them. A result is sent on
    # every call after that response, up to the next compaction: 'sends' counts
    # those calls, the first of which receives it and the rest re-read it.
    tool_rows = []   # (call, row, chars, sends)
    for tid, c in calls.items():
        r = mid_row.get(c.get("mid"))
        if r is None:
            continue
        tool_rows.append((c, r, results.get(tid, 0), carry_until[r["mid"]]))

    def first_of(sends):
        return min(1, sends)

    def rest_of(sends):
        return max(0, sends - 1)

    def receivers(r, sends):
        """The calls of r's launch that carry a result r's call returned."""
        k, i, _ = pos[r["mid"]]
        return by_launch[k][i + 1:i + 1 + sends]

    def alloc(acc, r, t):
        """Add t tokens saved on call r to the categories r recorded, in their shares
        of its context; a category r did not record is counted unknown."""
        parts = {c: r[c] for c in ("inp", "cr", "cw")}
        for c, v in parts.items():
            if v is None:
                acc.unknown[c] += 1
        whole = sum(v for v in parts.values() if v)
        if not whole:
            acc.unknown["context"] += 1
            return False
        acc.inp += t * (parts["inp"] or 0) / whole
        acc.cr += t * (parts["cr"] or 0) / whole
        cw = t * (parts["cw"] or 0) / whole
        c5, c1 = r["cw5"] or 0, r["cw1h"] or 0
        if cw and c5 + c1:
            acc.cw5 += cw * c5 / (c5 + c1)
            acc.cw1h += cw * c1 / (c5 + c1)
        else:
            acc.cwx += cw
        return True

    dates = sorted((r["ts"] for r in rows if r.get("ts")), key=instant_us)
    first_by_store = collections.defaultdict(lambda: "9999")
    last_by_store = collections.defaultdict(str)
    acc_store = collections.defaultdict(Acc)
    unattr_store = collections.defaultdict(int)
    for r in rows:
        s = r["src"]
        acc_store[s].add(r)
        if r.get("ts"):
            first_by_store[s] = min(first_by_store[s], r["ts"], key=lambda t: instant_us(t) if t != "9999" else float("inf"))
            last_by_store[s] = max(last_by_store[s], r["ts"], key=lambda t: instant_us(t) if t else float("-inf"))
        if r["role"] == "unattributed":
            unattr_store[s] += r["total"]
    unattributed = sum(r["total"] for r in rows if r["role"] == "unattributed")
    agg_total = sum(r["total"] for r in rows if not r["measured"])

    # ================================================================ header
    w("# Where nido's tokens go — a survey of the recorded history")
    w("")
    w(f"*Generated by `docs/investigations/token-survey/run.sh` (UNTIL={a.until}). Every figure below is printed by "
      f"`report.py` from the tables `collect.py` and `attribute.py` write; re-run the script over unchanged stores "
      f"to reproduce it. Tokens only — no cost figure appears anywhere.*")
    w("")
    w(f"**Window covered:** {dates[0][:10]} to {dates[-1][:10]} (the newest response before the cutoff). "
      f"**Total:** {M(grand)} tokens over {len(measured):,} model responses counted once each, plus "
      f"{len(rows) - len(measured):,} codex launches known only by a rounded total.")
    w("")

    # ================================================================ headline
    role_acc = collections.defaultdict(Acc)
    for r in rows:
        role_acc[r["role"]].add(r)
    phase_acc = {}
    for ph, rs in PHASES:
        acc = Acc()
        for r in rows:
            if r["role"] in rs:
                acc.add(r)
        phase_acc[ph] = acc
    tot = Acc()
    for r in rows:
        tot.add(r)
    loop_tokens = sum(r["total"] for r in rows if loop_role(r) in LOOP_ROLES)
    top_phases = sorted(phase_acc.items(), key=lambda kv: -kv[1].total)[:3]
    w("## Summary")
    w("")
    w(f"- The review loops (baseline, design and code-review judges, amenders, fixers, wardens, verdicts) use "
      f"**{pct(loop_tokens, grand)}** of all tokens. The three largest phases are "
      + ", ".join(f"{ph} ({pct(acc.total, grand)})" for ph, acc in top_phases) + ".")
    w(f"- **Cache-read is {pct(tot.cr, grand)} of every token**, cache-write {pct(tot.cw5 + tot.cw1h + tot.cwx, grand)}, "
      f"uncached input {pct(tot.inp, grand)} and output {pct(tot.out, grand)}. Token volume is dominated by context "
      f"re-read on every call, not by what the models write.")
    w(f"- Unattributed: **{pct(unattributed, grand)}** of tokens. Counted only from labelled codex aggregate "
      f"totals: **{pct(agg_total, grand)}**.")
    w("")

    # ================================================================ by phase / role
    w("## 1. Totals by lifecycle phase and role")
    w("")
    w("Every response is in exactly one row. Categories a source does not record are left out of that "
      "category, never counted as zero (see caveats); aggregate-only rows count only in their own column and "
      "the total.")
    w("")
    table(L, ["phase"], [([ph], acc) for ph, acc in phase_acc.items()] + [(["**all**"], tot)], grand)
    w("")
    w("By role within each phase:")
    w("")
    table(L, ["phase", "role", "responses", "aggregate observations"],
          [([ph, r, f"{role_acc[r].n:,}", f"{role_acc[r].n_agg:,}"], role_acc[r])
           for ph, rs in PHASES for r in rs], grand)
    w("")
    check = sum(role_acc[r].total for r in ROLES)
    w(f"Check: the role rows sum to {M(check)}; the collected total is {M(grand)}"
      + (" — equal." if check == grand else f" — off by {check - grand:,}."))
    w("")

    # ================================================================ by model
    w("## 2. Totals per model")
    w("")
    model_acc = collections.defaultdict(Acc)
    for r in rows:
        model_acc[r.get("model") or "unknown"].add(r)
    table(L, ["model", "responses", "aggregate observations"], [([m, f"{acc.n:,}", f"{acc.n_agg:,}"], acc)
                                       for m, acc in sorted(model_acc.items(), key=lambda kv: -kv[1].total)], grand)
    w("")
    w("Model by phase (total tokens):")
    w("")
    models = [m for m, _ in sorted(model_acc.items(), key=lambda kv: -kv[1].total)]
    pm = collections.defaultdict(int)
    for r in rows:
        ph = next(p for p, rs in PHASES if r["role"] in rs)
        pm[(ph, r.get("model") or "unknown")] += r["total"]
    w("| phase | " + " | ".join(models) + " |")
    w("|---|" + "---:|" * len(models))
    for ph, _ in PHASES:
        w(f"| {ph} | " + " | ".join(M(pm[(ph, m)]) for m in models) + " |")
    w("")

    # ================================================================ work types
    w("## 3. Totals by inferred work type")
    w("")
    w("A response is typed by the workstream it is attributed to; responses with no workstream (runs that "
      "name none, the title sweep, unattributed rows) are one row of their own. The rules:")
    w("")
    for name, rule in rules:
        w(f"- **{name}** — {rule}.")
    w("- **unclassified** — none of the rules above matched.")
    w("- The rules are tried in that order; the first that matches wins.")
    w("- **Diff size** — lines added plus removed across the commits of the workstream's `:merged` entries, "
      "read with `git show --numstat` from the project's local repository.")
    w("- **Review rounds** — the sum of `rounds` over the `report.json` of every review-loop run attributed to "
      "the workstream.")
    w("")
    ws_rows = collections.defaultdict(list)
    for r in rows:
        ws_rows[r.get("ws")].append(r)

    def axis(title, keyf):
        accs = collections.defaultdict(Acc)
        nws = collections.defaultdict(set)
        for wsid, rs in ws_rows.items():
            k = keyf(wsid)
            for r in rs:
                accs[k].add(r)
            nws[k].add(wsid)
        w(f"**By {title}:**")
        w("")
        table(L, [title, "workstreams"],
              [([k, f"{len(nws[k]):,}" if k != "(no workstream)" else "—"], acc)
               for k, acc in sorted(accs.items(), key=lambda kv: -kv[1].total)], grand)
        w("")

    def ty(wsid, field):
        if wsid is None:
            return "(no workstream)"
        return (wst.get(wsid) or {}).get(field) or "(workstream not in the store)"

    axis("work type", lambda x: ty(x, "type"))
    axis("project", lambda x: ty(x, "project"))
    axis("diff size", lambda x: ty(x, "diff"))
    axis("review rounds", lambda x: ty(x, "rounds_bucket"))

    # ================================================================ drivers
    w("## 4. Drivers of token use")
    w("")
    drivers = {}

    # Rounds.
    loop_rows = [r for r in rows if loop_role(r) in LOOP_ROLES and r.get("round")]
    by_round = collections.defaultdict(int)
    for r in loop_rows:
        n = r["round"]
        b = "1" if n == 1 else "2" if n == 2 else "3" if n == 3 else "4–5" if n <= 5 else "6–10" if n <= 10 else ">10"
        by_round[b] += r["total"]
    loop_sum = sum(by_round.values())
    late = sum(v for k, v in by_round.items() if k not in ("1", "2", "3"))
    runs_rounds = collections.defaultdict(set)
    for r in loop_rows:
        runs_rounds[r["run_id"]].add(r["round"])
    nr = [len(v) for v in runs_rounds.values()]
    w("### Rounds")
    w("")
    w(f"Review-loop tokens by the round they were spent in ({len(runs_rounds):,} runs; median {median(nr):.0f} "
      f"rounds per run, 90th percentile {p90(nr):.0f}). **{pct(late, loop_sum)} of round-numbered review-loop "
      f"tokens are spent in round 4 or later.**")
    w("")
    w("| round | tokens | share of round-numbered loop tokens |")
    w("|---|---:|---:|")
    for b in ("1", "2", "3", "4–5", "6–10", ">10"):
        w(f"| {b} | {M(by_round[b])} | {pct(by_round[b], loop_sum)} |")
    w("")
    drivers["rounds"] = late

    # Context size per call.
    w("### Context size per call")
    w("")
    w("The context a call sends is its input + cache-read + cache-write tokens. Per role, over responses "
      "measured per call:")
    w("")
    w("| role | responses | median context | p90 context | median responses per launch | cache-read share of the role's tokens |")
    w("|---|---:|---:|---:|---:|---:|")
    per_role_ctx = collections.defaultdict(list)
    per_role_launch = collections.defaultdict(set)
    for r in measured:
        per_role_ctx[r["role"]].append(ctx(r))
        per_role_launch[r["role"]].add(r["launch_key"])
    for role in ROLES:
        xs = per_role_ctx.get(role)
        if not xs:
            continue
        lens = [len(by_launch[k]) for k in per_role_launch[role]]
        w(f"| {role} | {len(xs):,} | {M(median(xs))} | {M(p90(xs))} | {median(lens):.0f} | "
          f"{pct(role_acc[role].cr, role_acc[role].total)} |")
    big = [r for r in measured if ctx(r) > 200_000]
    big_tok = sum(r["total"] for r in big)
    w("")
    w(f"Calls whose context exceeds 200k tokens: {len(big):,} ({pct(len(big), len(measured))} of calls), "
      f"carrying **{pct(big_tok, grand)}** of all tokens.")
    w("")
    drivers["context"] = big_tok

    # Repeated reads.
    seen = collections.defaultdict(int)
    rep_n = rep_tok = rep_carry = 0
    read_n = 0
    for c, r, chars, sends in sorted(tool_rows, key=lambda t: (t[1]["launch_key"], pos[t[1]["mid"]][1])):
        if c.get("name") != "Read" or not c.get("path"):
            continue
        read_n += 1
        k = (r["launch_key"], c["path"])
        seen[k] += 1
        if seen[k] > 1:
            rep_n += 1
            t = chars / CHARS_PER_TOKEN
            rep_tok += t * first_of(sends)
            rep_carry += t * rest_of(sends)
    codex_tools = [(ch, sends) for _, r, ch, sends in tool_rows if r["src"] == "codex-rollout"]
    codex_tool_tok = sum(ch / CHARS_PER_TOKEN * sends for ch, sends in codex_tools)
    all_tool_tok = sum(ch / CHARS_PER_TOKEN * sends for _, _, ch, sends in tool_rows)
    w("### Repeated reads")
    w("")
    w(f"Of {read_n:,} `Read` calls, **{rep_n:,} ({pct(rep_n, read_n)}) re-read a path already read in the same "
      f"launch**. Their results come to an estimated {M(rep_tok)} tokens on the call that first receives them, and "
      f"{M(rep_carry)} more re-sent, because every later call in the launch re-sends them until the "
      f"context is compacted "
      f"(estimated at {CHARS_PER_TOKEN:g} characters per token). Codex reads files through scripts that run "
      f"several commands and name no path, so which of its results are repeated reads is unknown: its "
      f"{len(codex_tools):,} tool calls returned an estimated {M(codex_tool_tok)} tokens over every call that "
      f"carried them ({pct(codex_tool_tok, all_tool_tok)} of all tool-result tokens), an unknown part of which "
      f"belongs in this figure.")
    w("")
    drivers["repeated reads"] = rep_tok + rep_carry

    # Subagent fan-out.
    side = [r for r in rows if r.get("sidechain")]
    side_tok = sum(r["total"] for r in side)
    spawns = [c for c, r, _, _ in tool_rows if c.get("name") in ("Agent", "Task")]
    side_launches = {r["launch_key"] for r in side}
    side_by_role = collections.defaultdict(int)
    for r in side:
        side_by_role[r["role"]] += r["total"]
    w("### Subagent fan-out")
    w("")
    w(f"Responses made inside subagents: **{M(side_tok)} tokens ({pct(side_tok, grand)})** over "
      f"{len(side_launches):,} subagent launches; {len(spawns):,} `Agent`/`Task` calls were recorded. "
      f"By role:")
    w("")
    w("| role | subagent tokens | share of the role |")
    w("|---|---:|---:|")
    for role, v in sorted(side_by_role.items(), key=lambda kv: -kv[1])[:10]:
        w(f"| {role} | {M(v)} | {pct(v, role_acc[role].total)} |")
    w("")
    drivers["fan-out"] = side_tok

    # System-prompt size.
    # Every launch, a codex one known only by its footer included; only the
    # fresh ones, all measured per response, are measured below.
    firsts = [r for r in rows if r.get("first_in_launch")]
    fresh = [r for r in firsts if r.get("fresh") is True]
    carried = [r for r in firsts if r.get("fresh") is False]
    unknown = [r for r in firsts if r.get("fresh") is None]
    w("### System-prompt size")
    w("")
    w(f"Read only from launches whose own record shows a fresh start: the first launch of its session in a core "
      f"turn's run-1 or in a review run, or a transcript whose first record has no parent. A later launch of a "
      f"conversation already launched there resumes it, and launches of one log that its rollout cannot separate, "
      f"like codex launches known only by a footer total, show neither. Of {len(firsts):,} launches, "
      f"{len(fresh):,} ({pct(len(fresh), len(firsts))}) are fresh, {len(carried):,} ({pct(len(carried), len(firsts))}) "
      f"resume a carried conversation and {len(unknown):,} ({pct(len(unknown), len(firsts))}) show neither "
      f"(freshness unknown); only the fresh ones are measured here. A fresh launch's starting context (its first "
      f"call's input + cache-write + cache-read) holds the system prompt, the tool definitions and the first "
      f"prompt; the first prompt is estimated from its recorded text at {CHARS_PER_TOKEN:g} characters per token, "
      f"and the remainder is reported as the harness's system prompt and tools (an estimate).")
    w("")
    w("| role | fresh launches | median starting context (measured) | median first prompt (est.) | median harness system prompt + tools (est.) |")
    w("|---|---:|---:|---:|---:|")
    harness = {}
    fr_by_role = collections.defaultdict(list)
    no_prompt = [r for r in fresh if r.get("first_prompt_chars") is None]
    for r in fresh:
        if r.get("first_prompt_chars") is not None:
            fr_by_role[r["role"]].append(r)
    for role in ROLES:
        rs = fr_by_role.get(role)
        if not rs:
            continue
        sc = [ctx(r) for r in rs]
        fp = [(r.get("first_prompt_chars") or 0) / CHARS_PER_TOKEN for r in rs]
        hs = [max(ctx(r) - (r.get("first_prompt_chars") or 0) / CHARS_PER_TOKEN, 0) for r in rs]
        for r, h in zip(rs, hs):
            harness[r["mid"]] = h
        w(f"| {role} | {len(rs):,} | {M(median(sc))} | {M(median(fp))} | {M(median(hs))} |")
    by_model_h = collections.defaultdict(list)
    for r in fresh:
        if r["mid"] in harness:
            by_model_h[r.get("model")].append(harness[r["mid"]])
    w("")
    w(f"{len(no_prompt):,} fresh launches have no recorded first prompt (its text is in neither a prompt file nor "
      f"the transcript), so their first prompt cannot be separated from the harness; they are left out of the "
      f"estimate above.")
    w("")
    w("Median harness estimate per model: " + "; ".join(f"{m}: {M(median(v))} ({len(v):,} launches)"
                                                       for m, v in sorted(by_model_h.items(), key=lambda kv: -len(kv[1]))) + ".")
    carry_h = sum(h * (pos[m][2]) for m, h in harness.items())
    h_acc = Acc()
    for m, h in harness.items():
        k, i, _ = pos[m]
        for rr in by_launch[k][i:]:
            alloc(h_acc, rr, h)
    w("")
    w(f"Because the prefix is re-sent on every call of the launch, the harness estimate summed over every call "
      f"of the fresh launches comes to **{M(carry_h)} tokens ({pct(carry_h, grand)})**, "
      f"{pct(h_acc.cr, h_acc.total)} of it in cache-read by those calls' recorded categories.")
    w("")
    drivers["system prompt"] = carry_h

    # Tool output volume.
    by_tool = collections.defaultdict(lambda: [0, 0, 0])
    for c, r, chars, sends in tool_rows:
        t = chars / CHARS_PER_TOKEN
        b = by_tool[c.get("name") or "?"]
        b[0] += 1
        b[1] += t * first_of(sends)
        b[2] += t * rest_of(sends)
    tool_first = sum(v[1] for v in by_tool.values())
    tool_carry = sum(v[2] for v in by_tool.values())
    w("### Tool output volume")
    w("")
    w(f"Tool results add an estimated {M(tool_first)} tokens on the call that first receives them and {M(tool_carry)} "
      f"re-sent on the calls after that one in the same launch, up to the next compaction (a call whose context is "
      f"under half the previous call's; {CHARS_PER_TOKEN:g} characters per token). "
      f"Largest tools:")
    w("")
    w("| tool | calls | result tokens when returned (est.) | re-sent on later calls (est.) |")
    w("|---|---:|---:|---:|")
    for name, v in sorted(by_tool.items(), key=lambda kv: -(kv[1][1] + kv[1][2]))[:12]:
        w(f"| {name} | {v[0]:,} | {M(v[1])} | {M(v[2])} |")
    big_results = [(c, r, ch, sends) for c, r, ch, sends in tool_rows if ch > 20_000]
    excess = sum((ch - 20_000) / CHARS_PER_TOKEN * sends for _, _, ch, sends in big_results)
    w("")
    w(f"{len(big_results):,} results exceed 20,000 characters; the part above that line accounts for an estimated "
      f"{M(excess)} tokens including re-sends.")
    w("")
    drivers["tool output"] = tool_first + tool_carry

    # Retries.
    retry = [r for r in rows if (r.get("attempt") or 1) > 1]
    retry_tok = sum(r["total"] for r in retry)
    # Launches of one log sharing a codex rollout that nothing separates.
    unknown_attempt_tok = sum(r["total"] for r in rows if "attempt" in r and r["attempt"] is None)
    failed = [r for r in rows if r.get("turn_status") in ("failed", "cancelled")]
    failed_tok = sum(r["total"] for r in failed)
    retry_by_role = collections.defaultdict(int)
    for r in retry:
        retry_by_role[r["role"]] += r["total"]
    w("### Retries")
    w("")
    w(f"Launches whose provenance marks them as a retry (a `-reask-N` file, a warden relaunch, a "
      f"launch after the first in one review log) used "
      f"**{M(retry_tok)} tokens ({pct(retry_tok, grand)})**. Core turns that ended failed or cancelled used "
      f"{M(failed_tok)} ({pct(failed_tok, grand)}). Retries by role: "
      + "; ".join(f"{k} {M(v)}" for k, v in sorted(retry_by_role.items(), key=lambda kv: -kv[1])) + ". "
      f"A further {M(unknown_attempt_tok)} came from codex launches of one log that share a rollout with nothing "
      f"separating them, so their attempt is unknown and they are not counted as retries.")
    w("")
    drivers["retries"] = retry_tok

    # ================================================================ top ten
    w("## 5. The ten workstreams and runs that used the most tokens")
    w("")
    w("An entity is a workstream, or a run that names no workstream. Its reason is the driver by which it most "
      "exceeds the median entity (over entities where that driver is non-zero), each driver measured so that size "
      "alone does not count: review rounds; mean context per call; and the share of the entity's tokens that is "
      "subagent work, harness prompt re-sent, tool output re-sent, repeated reads, or retries.")
    w("")
    ent = collections.defaultdict(lambda: {"rows": []})
    for r in rows:
        k = r.get("ws") or (f"run {r['run_id']}" if r.get("run_id") else None)
        if k:
            ent[k]["rows"].append(r)
    tool_by_ent = collections.defaultdict(lambda: collections.Counter())
    for c, r, chars, sends in tool_rows:
        k = r.get("ws") or (f"run {r['run_id']}" if r.get("run_id") else None)
        if k:
            tool_by_ent[k]["tool output"] += chars / CHARS_PER_TOKEN * sends
    rep_seen = collections.defaultdict(int)
    for c, r, chars, sends in sorted(tool_rows, key=lambda t: (t[1]["launch_key"], pos[t[1]["mid"]][1])):
        if c.get("name") == "Read" and c.get("path"):
            kk = (r["launch_key"], c["path"])
            rep_seen[kk] += 1
            if rep_seen[kk] > 1:
                k = r.get("ws") or (f"run {r['run_id']}" if r.get("run_id") else None)
                if k:
                    tool_by_ent[k]["repeated reads"] += chars / CHARS_PER_TOKEN * sends
    harness_by_ent = collections.Counter()
    for m_, h in harness.items():
        r = mid_row[m_]
        k = r.get("ws") or (f"run {r['run_id']}" if r.get("run_id") else None)
        if k:
            harness_by_ent[k] += h * pos[m_][2]
    # Intensive measures, so a large entity is not 'unusual' merely for being large.
    DRIVERS = {
        "review rounds": lambda k, rs, t: len({(r["run_id"], r["round"]) for r in rs
                                               if loop_role(r) in LOOP_ROLES and r.get("round")}),
        "mean context per call": lambda k, rs, t: (sum(ctx(r) for r in rs if r["measured"])
                                                   / max(1, sum(1 for r in rs if r["measured"]))),
        "subagent share": lambda k, rs, t: sum(r["total"] for r in rs if r.get("sidechain")) / t,
        "harness re-sent share": lambda k, rs, t: harness_by_ent[k] / t,
        "tool-output share": lambda k, rs, t: tool_by_ent[k]["tool output"] / t,
        "repeated-read share": lambda k, rs, t: tool_by_ent[k]["repeated reads"] / t,
        "retry share": lambda k, rs, t: sum(r["total"] for r in rs if (r.get("attempt") or 1) > 1) / t,
    }
    metrics = {}
    for k, e in ent.items():
        rs = e["rows"]
        t = sum(r["total"] for r in rs) or 1
        metrics[k] = {d: f(k, rs, t) for d, f in DRIVERS.items()}
    meds = {d: median([m[d] for m in metrics.values() if m[d] > 0]) for d in DRIVERS}
    top = sorted(ent.items(), key=lambda kv: -sum(r["total"] for r in kv[1]["rows"]))[:10]
    w("| # | workstream / run | title | phase with most tokens | tokens | share | reason |")
    w("|---:|---|---|---|---:|---:|---|")
    for i, (k, e) in enumerate(top, 1):
        t = sum(r["total"] for r in e["rows"])
        m = metrics[k]
        best = max(((m[d] / meds[d]) if meds[d] else 0, d) for d in meds)
        ratio, d = best
        val = m[d]
        fmt = ((lambda x: f"{x:,.0f}") if d == "review rounds" else
               (lambda x: f"{100 * x:.1f}%") if d.endswith("share") else M)
        title = (wst.get(k) or {}).get("title") or ""
        phc = collections.Counter()
        for r in e["rows"]:
            phc[next(p for p, rs in PHASES if r["role"] in rs)] += r["total"]
        ph, phv = phc.most_common(1)[0]
        w(f"| {i} | `{k}` | {title[:70]} | {ph} ({pct(phv, t)}) | {M(t)} | {pct(t, grand)} | "
          f"{d}: {fmt(val)} vs median {fmt(meds[d])} ({ratio:.1f}×) |")
    w("")

    # ================================================================ levers
    w("## 6. Candidate levers, ranked by tokens saved")
    w("")
    w("Each saving is computed from the rows of the driver it targets, under the assumption stated beside it; "
      "categories show where the saving falls. **Confidence rule:** the share of the tokens the lever's saving "
      "sums — each call's or row's contribution to it — that is both attributed (not `unattributed`) and measured per response (not an aggregate estimate) — ≥ 95% high, "
      "≥ 80% medium, otherwise low. Levers whose saving is itself estimated from recorded text (tool output, "
      "repeated reads, harness prompt) are capped at medium, because the characters-per-token rate is an "
      "assumption.")
    w("")
    levers = []

    class Lever(Acc):
        """A lever's saving, built from (row, tokens) contributions. Its confidence
        is read off the same contributions, so the share it states is of exactly
        the tokens the saving sums."""
        def __init__(self, estimated):
            super().__init__()
            self.estimated = estimated
            self.w_all = self.w_good = 0.0

        def _weigh(self, r, t):
            self.w_all += t
            if r["measured"] and r["role"] != "unattributed":
                self.w_good += t

        def save(self, r, t):
            """t tokens no longer sent on call r, in r's recorded categories."""
            if alloc(self, r, t):
                self._weigh(r, t)

        def take(self, r, frac=1.0):
            """A fraction of row r's own tokens, category by category."""
            one = Acc()
            one.add(r)
            for c in ("inp", "cr", "cw5", "cw1h", "cwx", "out", "agg"):
                setattr(self, c, getattr(self, c) + frac * getattr(one, c))
            self.unknown.update(one.unknown)
            self._weigh(r, frac * r["total"])

        def conf(self):
            s = self.w_good / self.w_all if self.w_all else 0.0
            c = "high" if s >= 0.95 else "medium" if s >= 0.80 else "low"
            if self.estimated and c == "high":
                c = "medium"
            return c, s

    # L: cap rounds at 3.
    late_rows = [r for r in rows if loop_role(r) in LOOP_ROLES and (r.get("round") or 0) > 3]
    acc = Lever(False)
    for r in late_rows:
        acc.take(r)
    levers.append(("Cap every review loop at 3 rounds (park instead of running round 4+)", "rounds",
                   "every token spent in rounds 4 and later is not spent", acc))
    # L: halve harness prompt.
    acc = Lever(True)
    for m, h in harness.items():
        k, i, n = pos[m]
        for rr in by_launch[k][i:]:   # the prefix is sent on every call of the launch
            acc.save(rr, 0.5 * h)
    levers.append(("Halve the system prompt + tool definitions fresh launches carry (fewer tools, "
                   "shorter briefings)", "system-prompt size",
                   "half of each fresh launch's harness estimate, on every call of the launch, in that call's recorded categories",
                   acc))
    # L: cap tool results.
    acc = Lever(True)
    for c, r, ch, sends in big_results:
        t = (ch - 20_000) / CHARS_PER_TOKEN
        for rr in receivers(r, sends):
            acc.save(rr, t)
    levers.append(("Truncate tool results to 20,000 characters (page the rest on request)", "tool output volume",
                   "the part of each result above 20,000 characters, on every call that carries it, in that call's recorded categories",
                   acc))
    # L: repeated reads.
    acc = Lever(True)
    rs2 = collections.defaultdict(int)
    for c, r, chars, sends in sorted(tool_rows, key=lambda t: (t[1]["launch_key"], pos[t[1]["mid"]][1])):
        if c.get("name") == "Read" and c.get("path"):
            kk = (r["launch_key"], c["path"])
            rs2[kk] += 1
            if rs2[kk] > 1:
                t = chars / CHARS_PER_TOKEN
                for rr in receivers(r, sends):
                    acc.save(rr, t)
    levers.append(("Stop re-reading files already in context (read once per launch, or diff-only re-reads)",
                   "repeated reads", "every repeated read's result, on every call that carries it, in that call's recorded categories", acc))
    # L: eliminate retries.
    acc = Lever(False)
    for r in retry:
        acc.take(r)
    levers.append(("Remove the causes of reasks and relaunches (schema-valid first answers)", "retries",
                   "every retry launch's tokens", acc))
    # L: compact long contexts.
    acc = Lever(False)
    for r in big:
        acc.save(r, max(ctx(r) - 100_000, 0))
    levers.append(("Compact or restart a launch once its context passes 200k (back to 100k)", "context size",
                   "each call above 200k sends 100k instead, split across its own categories", acc))
    # L: fan-out.
    acc = Lever(False)
    for r in side:
        acc.take(r, 0.5)
    levers.append(("Halve subagent fan-out (answer narrow lookups in the parent)", "subagent fan-out",
                   "half of all subagent tokens", acc))
    levers.sort(key=lambda l: -l[3].total)
    w("| rank | lever | driver | assumption | input | cache-read | cache-write | output | saving | share of all tokens | confidence |")
    w("|---:|---|---|---|---:|---:|---:|---:|---:|---:|---|")
    for i, (name, drv, assume, acc) in enumerate(levers, 1):
        c, s = acc.conf()
        w(f"| {i} | {name} | {drv} | {assume} | {M(acc.inp)} | {M(acc.cr)} | {M(acc.cw5 + acc.cw1h + acc.cwx)} | "
          f"{M(acc.out)} | **{M(acc.total)}** | {pct(acc.total, grand)} | {c} ({100 * s:.0f}% attributed & measured) |")
    w("")
    w("The savings overlap (a late round's calls are also long-context calls), so they do not add up. "
      "A saving split by a call's recorded categories leaves out a category the call did not record: "
      + (", ".join(f"{name}: {sum(acc.unknown.values()):,} calls" for name, _, _, acc in levers
                   if acc.unknown) or "no call lacked one") + ".")
    w("")

    # ================================================================ caveats
    w("## 7. Data-quality caveats")
    w("")
    w(f"- **Unattributed: {pct(unattributed, grand)} of all tokens** ({M(unattributed)}). Per source store:")
    w("")
    w("| store | tokens | unattributed | unattributed share | first response | last response |")
    w("|---|---:|---:|---:|---|---|")
    for s, acc in sorted(acc_store.items(), key=lambda kv: -kv[1].total):
        w(f"| {STORE.get(s, s)} | {M(acc.total)} | {M(unattr_store[s])} | {pct(unattr_store[s], acc.total)} | "
          f"{first_by_store[s][:10]} | {last_by_store[s][:10]} |")
    w("")
    n_agg = sum(1 for r in rows if not r["measured"])
    w(f"- **Labelled aggregate estimates: {pct(agg_total, grand)} of all tokens** ({M(agg_total)}) come only from "
      f"{n_agg:,} codex reviewer launches whose rollout no longer survives under ~/.codex/sessions; each is its "
      f"log's rounded 'tokens used' footer for that launch. They count in the totals and the aggregate column and in no per-category "
      f"figure.")
    fc = collections.Counter(f["why"].split(":")[0] for f in failures)
    w(f"- **Parse failures:** {len(failures):,} files, lines or records could not be read — "
      + "; ".join(f"{v:,} × {k}" for k, v in fc.most_common()) + ". They contribute no tokens; an unreadable "
      "ledger entry, core event or run.edn (`edn`) is attribution evidence lost, so tokens its run or "
      "workstream would have claimed may be unattributed instead.")
    scaled = sum(1 for r in rows if r.get("out_scaled"))
    w(f"- **Output in log-only launches is rescaled.** A stream log records each message's usage at its first "
      f"content block, so its output counts fall short; where no transcript completes them (review-loop and core-turn "
      f"stream logs whose responses no transcript holds) each response's output is scaled to the launch's `result` "
      f"total. {scaled:,} responses ({pct(scaled, len(measured))}) were scaled.")
    unk = collections.Counter()
    for r in rows:   # a footer row records no category at all
        for c in ("inp", "cr", "cw", "out"):
            if r[c] is None:
                unk[(r["src"], c)] += 1
    nosplit_src = collections.Counter(r["src"] for r in measured
                                      if r["cw"] is not None and r["cw5"] is None and r["cw1h"] is None)
    nosplit = sum(nosplit_src.values())
    w(f"- **Categories a source does not record are unknown, not zero:** "
      + ("; ".join(f"{n:,} {STORE.get(s, s)} rows have no {c}" for (s, c), n in sorted(unk.items())) or "none")
      + f". {nosplit:,} rows carry cache-write without a 5m/1h split ("
      + ", ".join(f"{n:,} from {STORE.get(k, k)}" for k, n in nosplit_src.most_common())
      + f"); they are in the 'no split' column. Codex counts cached tokens inside its input; the collector subtracts them so 'input' "
      f"means uncached input in every source.")
    rule_tok = collections.Counter()
    for r in rows:
        rule_tok[(r.get("rule") or "none").split(" · subagent")[0] or "subagent of an unattributed session"] += r["total"]
    w("- **Attribution by rule** (the rule that claimed each token):")
    w("")
    w("| rule | tokens | share |")
    w("|---|---:|---:|")
    for k, v in rule_tok.most_common():
        w(f"| {k} | {M(v)} | {pct(v, grand)} |")
    w("")
    def flagged(prefix):
        return [r for r in rows if any(f.startswith(prefix) for f in r.get("flags") or [])]

    renamed = flagged("trigger not in today's triggers.edn")
    w(f"- **A run's trigger skill is read from today's triggers.edn.** A core run's role comes from the skill "
      f"its trigger fires, looked up in the project's triggers.edn as it stands now; a trigger renamed or removed "
      f"since is not there, and the role falls back to the trigger's name. {len(renamed):,} responses "
      f"({M(sum(r['total'] for r in renamed))}, {pct(sum(r['total'] for r in renamed), grand)} of all tokens) "
      f"took their role that way.")
    rev = flagged("review-run session, transcript only")
    rev_tok = sum(r["total"] for r in rev)
    rev_rule = collections.Counter()
    for r in rev:
        rev_rule[r.get("rule") or "unattributed"] += r["total"]
    w(f"- **Transcript-only review-run responses have no run directory.** A response that only a review run's "
      f"session transcript holds — its stream log never recorded it — carries no `run_dir`, so the review-run rule "
      f"cannot claim it and it falls to the session-id rules or to unattributed. Told by their session, "
      f"{len(rev):,} responses ({M(rev_tok)}, {pct(rev_tok, grand)} of all tokens) are such: "
      + ("; ".join(f"{M(v)} by {k}" for k, v in rev_rule.most_common()) or "none")
      + ". One whose session no review log holds at all cannot be told, and is not counted here.")
    late = flagged("after last stream response")
    late_tok = sum(r["total"] for r in late)
    w(f"- **A transcript-only response after a stream's last response goes to that stream's launch.** A response "
      f"only its transcript holds joins the launch of the nearest stream-held response before it; after the last "
      f"one, that may be a later launch whose stream holds none of it. {len(late):,} responses ({M(late_tok)}, "
      f"{pct(late_tok, grand)} of all tokens) are placed so; their launch, and the attempt, round and freshness "
      f"read from it, may be wrong.")
    unc = flagged("output uncorrected: cut transcript-only response")
    unc_launches = {r["launch_key"] for r in unc}
    unc_out = sum(r["out"] or 0 for r in unc)
    w(f"- **A cut transcript-only response disables its launch's output correction.** The cutoff drops a launch's "
      f"`result` total when it removes any response of the launch, so a launch that loses only a response its "
      f"transcript alone holds keeps its stream-only responses at the stream's short output count. "
      f"{len(unc_launches):,} launches ({len(unc):,} responses, {M(unc_out)} output tokens as recorded) are left "
      f"uncorrected that way; their output under-reports.")
    first_turn = first_by_store.get('turn-stream') or ''
    pre_core = sum(r["total"] for r in rows if r["role"] == "unattributed" and first_turn and r["ts"]
                   and instant_us(r["ts"]) < instant_us(first_turn))
    w(f"- **Pre-core work is unattributed.** Before the core ran unit turns, a session's implementation ran as a "
      f"person-launched agent in a worktree no unit was provisioned at, so no rule claims it: "
      f"{M(pre_core)} of the unattributed tokens predate the first core turn stream ({first_turn[:10]}).")
    w(f"- **Retention bounds the window.** Claude transcripts survive from {first_by_store['transcript'][:10]} and "
      f"codex rollouts from {first_by_store.get('codex-rollout', '')[:10]}; review-loop stream logs reach back to "
      f"{first_by_store.get('run-stream', '')[:10]}. Interactive and headless sessions before the transcript "
      f"horizon are missing entirely unless a review-loop log holds them.")
    w(f"- **Estimates from text** (first prompt, harness, tool output, repeated reads) use {CHARS_PER_TOKEN:g} "
      f"characters per token; code and JSON usually tokenize denser, so they lean low.")
    w("- **Work types are keyword rules**, not judgements; read the type tables as a coarse split.")
    w("")
    with open(a.out, "w") as f:
        f.write("\n".join(L) + "\n")


if __name__ == "__main__":
    main()
