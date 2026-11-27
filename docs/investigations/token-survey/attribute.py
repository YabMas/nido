#!/usr/bin/env python3
"""Stage 2 of the token survey: the attributor.

Joins each response row and each aggregate row the collector wrote to a
workstream, a lifecycle role and a work type, using only the collector's tables.
A row no rule claims is kept, as 'unattributed', never dropped.

Writes attributed.jsonl (one row per response or aggregate) and wstypes.jsonl
(one row per workstream: its inferred work types and the rule that set each).

usage: attribute.py --data DIR
"""
import argparse
import bisect
import collections
import json
import os
import re
from datetime import datetime, timezone

# ------------------------------------------------------------------ tables

def load(path):
    with open(path) as f:
        return [json.loads(l) for l in f if l.strip()]


def iso_ms(s):
    if not s:
        return None
    s = re.sub(r"(\.\d{6})\d+", r"\1", s).replace("Z", "+00:00")
    try:
        return int(datetime.fromisoformat(s).timestamp() * 1000)
    except ValueError:
        return None


# ------------------------------------------------------------------ roles

# The role vocabulary. The first nine are the intent's lifecycle phases.
ROLES = [
    "intake/triage", "baseline rounds: judge", "baseline rounds: amend",
    "design rounds: judge", "design rounds: amend", "review loop: judge",
    "review loop: fix", "review loop: warden", "review loop: verdict",
    "baseline authoring", "design authoring", "implementation seats",
    "local CI/fix", "landing", "conductor turns", "operator chat",
    "review-loop analysis", "improvement sweep", "review-queue grooming",
    "other triggered runs", "title sweep", "review: unrecognised", "unattributed",
]

# A '/<skill>' prompt or a Skill call starts that skill's role (design claim
# turn-attributed-by-session-id); skills not listed keep the turn's base role.
SKILL_ROLE = {
    "local-ci": "local CI/fix",
    "land": "landing", "drive-home": "landing",
    "recover-session": "intake/triage",
}


def skill_role(skill):
    skill = (skill or "").split(":")[-1].strip()
    if skill.startswith("triage-"):
        return "intake/triage"
    return SKILL_ROLE.get(skill)


# A run's own skill (run.edn :skill, or a run: turn's run kind) names its role.
def run_skill_role(skill):
    s = (skill or "").split(":")[-1]
    r = skill_role(s)
    if r:
        return r
    if s in ("plan-bug", "smoke-new-reports", "video-provider-alerts", "triage-new"):
        return "intake/triage"
    if s in ("analyze-review-loop", "review-analysis", "nido-review-analysis"):
        return "review-loop analysis"
    if s in ("plan-improvements", "implement-improvement", "improvement-claim", "improvement-sweep"):
        return "improvement sweep"
    if s.startswith("review-queue"):
        return "review-queue grooming"
    return "other triggered runs"


RUN_TURN_SKILL = [  # a run: turn's run id prefix -> its skill
    ("review-analysis-", "analyze-review-loop"), ("recover-", "recover-session"),
    ("review-queue-", "review-queue"), ("triage-", "triage-slack"),
]

STAND_IN = re.compile(r"-(claude|codex|opus|sonnet)$")


STANDING_FORMATS = {"baseline", "baseline-review", "design", "design-cleared", "design-approved", "retraction"}


def _newest(entries, formats):
    return max((seq for _, seq, f, _ in entries if f in formats), default=0)


def baseline_stands(standing, ms):
    """Whether the baseline stands at ms: the newest baseline review then is
    sufficient and newer than the newest baseline then."""
    now = [x for x in standing if x[0] <= ms]
    reviews = sorted((seq, v) for _, seq, f, v in now if f == "baseline-review")
    return bool(reviews) and reviews[-1][1] == "sufficient" and reviews[-1][0] > _newest(now, {"baseline"})


def design_cleared(standing, ms):
    """Whether a design stands cleared at ms, as the core's code-held reads it: a
    clearance newer than the newest design and the newest retraction then."""
    now = [x for x in standing if x[0] <= ms]
    d, c = _newest(now, {"design"}), _newest(now, {"design-cleared", "design-approved"})
    return d > 0 and c > d and c > _newest(now, {"retraction"})


def review_log_role(run_kind, fname):
    """Role and attempt of a review-loop log, from its file name. Returns
    (role, attempt, round) or None when no entry of the table claims it."""
    base = fname[:-4] if fname.endswith(".log") else fname
    base = STAND_IN.sub("", base)
    attempt = 1
    m = re.search(r"-reask-(\d+)$", base)
    if m:
        attempt = int(m.group(1)) + 1
        base = base[:m.start()]
    rnd = re.search(r"round-(\d+)", base)
    rnd = int(rnd.group(1)) if rnd else None
    if run_kind == "baseline-loop":
        if base.startswith("baseline-review-round-"):
            return "baseline rounds: judge", attempt, rnd
        if base.startswith("amend-round-"):
            return "baseline rounds: amend", attempt, rnd
    if run_kind in ("design-loop", "design-outside-gate"):
        if base.startswith("design-decision-round-") or base.startswith("outside-gate-"):
            return "design rounds: judge", attempt, rnd
        if base.startswith("design-amend-round-"):
            return "design rounds: amend", attempt, rnd
    if run_kind == "review":
        if base.startswith("fix-"):
            return "review loop: fix", attempt, rnd
        if re.search(r"-round-\d+$", base):
            return "review loop: judge", attempt, rnd
    return None


def run_kind_of(run_id):
    for k in ("baseline-loop", "design-loop", "design-outside-gate", "review-analysis",
              "review-queue", "recover", "review"):
        if run_id.startswith(k + "-"):
            return k
    return "dated-run" if re.match(r"\d{4}-\d{2}-\d{2}-", run_id) else "other"


# ------------------------------------------------------------------ work types

TYPE_RULES = [
    ("triage-only", "the ledger holds a triage-report, triage-accepted or proposed-ticket entry and no design, layer-completed, implementation-completed or merged entry"),
    ("review-machinery", "project is nido and the title or intent goal matches /review|loop|judge|amend|warden|verdict|fixer|reviewer|round/"),
    ("refactor/design-band", "the title or intent goal matches /refactor|restructur|band|strat|canvas|rename|retire|consolidat|extract|split|move|declar|design|unif|architect|model|drain|seal|guard|isolat|rule set|one rule/"),
    ("bug fix", "the title or intent goal matches /fix|bug|broken|regress|crash|error|fail|wrong|stale|missing|leak|never|stop|renders|keep/ or a triage-report determines a bug"),
    ("feature", "the title or intent goal matches /add|new|support|introduc|enable|allow|show|let|build|implement|create|improve|option|default|surface|becomes|card|toggle|speaks/"),
]
RE = {
    "review-machinery": re.compile(r"review|loop|judge|amend|warden|verdict|fixer|reviewer|round", re.I),
    "refactor/design-band": re.compile(r"refactor|restructur|\bband|strat|canvas|rename|retire|consolidat|extract|split|\bmove|declar|design|unif|architect|\bmodel|drain|\bseal|guard|isolat|rule set|one rule", re.I),
    "bug fix": re.compile(r"\bfix|bug|broken|regress|crash|error|fail|wrong|stale|missing|leak|\bnever\b|\bstop|renders|\bkeep", re.I),
    "feature": re.compile(r"\badd|\bnew\b|support|introduc|enable|allow|\bshow|\blet\b|build|implement|creat|improve|option|default|surface|becomes|\bcard\b|toggle|speaks", re.I),
}


def work_type(info):
    fmts = info["formats"]
    text = " ".join(t for t in [info.get("title")] + info["goals"] if t)
    if fmts & {"triage-report", "triage-accepted", "proposed-ticket", "proposed-tickets"} and not (
            fmts & {"design", "layer-completed", "implementation-completed", "merged"}):
        return "triage-only"
    if info.get("project") == "nido" and RE["review-machinery"].search(text):
        return "review-machinery"
    for t in ("refactor/design-band", "bug fix", "feature"):
        if RE[t].search(text):
            return t
    if "bug" in info["determinations"]:
        return "bug fix"
    return "unclassified"


def size_bucket(lines):
    if lines is None:
        return "no landing recorded"
    if lines < 0:
        return "landed, diff unknown"
    for lim, name in ((50, "≤50 lines"), (300, "51–300 lines"), (1500, "301–1500 lines")):
        if lines <= lim:
            return name
    return ">1500 lines"


def rounds_bucket(n):
    if n == 0:
        return "0 rounds"
    if n <= 3:
        return "1–3 rounds"
    if n <= 10:
        return "4–10 rounds"
    if n <= 30:
        return "11–30 rounds"
    return ">30 rounds"


# ------------------------------------------------------------------ main

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    a = ap.parse_args()
    D = a.data
    responses = load(f"{D}/responses.jsonl")
    totals = load(f"{D}/totals.jsonl")
    jk = load(f"{D}/joinkeys.jsonl")
    diffs = {d["commit"]: d for d in load(f"{D}/diffs.jsonl")} if os.path.exists(f"{D}/diffs.jsonl") else {}

    by_table = collections.defaultdict(list)
    for r in jk:
        by_table[r["table"]].append(r)

    turn_by_sid = {}
    turn_by_dir = {}
    for t in by_table["turn_dir"]:
        turn_by_dir[t["turn_dir"]] = t
        if t.get("claude_session_id"):
            turn_by_sid[t["claude_session_id"]] = t
    turn_status = {(t["ws"], t["turn"]): t["status"] for t in by_table["turn"]}
    run_edn_by_sid = {r["claude_session_id"]: r for r in by_table["run_edn"] if r.get("claude_session_id")}
    report_by_run = {r["run_id"]: r for r in by_table["report_json"]}

    # Workstreams and their ledgers.
    ws = {}
    for s in by_table["ws"]:
        ws[s["ws"]] = {"ws": s["ws"], "project": s.get("project") or s["ws"].split("/")[0],
                       "title": s.get("title"), "created": iso_ms(s.get("created-at")),
                       "refs": s.get("external-refs") or [], "goals": [], "formats": set(),
                       "determinations": set(), "commits": [], "standing": []}
    run_ws = collections.defaultdict(set)
    entry_at = {(r["ws"], r["seq"]): r["at"] for r in by_table["entry_at"]}
    for e in by_table["entry"]:
        if e.get("at") is None and e.get("seq") is not None:
            e["at"] = entry_at.get((e["ws"], e["seq"]))
        w = ws.setdefault(e["ws"], {"ws": e["ws"], "project": e["ws"].split("/")[0], "title": None,
                                     "created": None, "refs": [], "goals": [], "formats": set(),
                                     "determinations": set(), "commits": [], "standing": []})
        f = e.get("format")
        if f:
            w["formats"].add(f)
        if f == "intent" and e.get("goal"):
            w["goals"].append(e["goal"])
        if f in ("triage-report", "proposed-ticket") and e.get("title"):
            w["goals"].append(e["title"])
        if e.get("determination"):
            w["determinations"].add(str(e["determination"]).lower())
        if f == "merged" and e.get("commit"):
            w["commits"].append(e["commit"])
        at = iso_ms(e.get("at"))
        if f in STANDING_FORMATS and at and e.get("seq") is not None:
            w["standing"].append((at, e["seq"], f, e.get("verdict")))
        for rid in e.get("run-ids") or []:
            run_ws[rid].add(e["ws"])

    # Units: a session name names a unit's worktree and session home.
    units_by_name = collections.defaultdict(list)
    for u in by_table["unit"]:
        units_by_name[u["unit"]].append(u["ws"])
    # The time each workstream's units' turns ran, for picking among workstreams
    # that reused one session name.
    ws_turn_ms = collections.defaultdict(list)
    for t in by_table["turn_dir"]:
        if "/" in t["key"] and not t["key"].startswith("run:"):
            for r in t["runs"]:
                if r.get("launched_ms"):
                    ws_turn_ms[t["key"]].append(r["launched_ms"])

    def pick_ws(cands, ms):
        cands = sorted(set(cands))
        if len(cands) <= 1 or ms is None:
            return cands[0] if cands else None
        best, bestd = None, None
        for c in cands:
            times = ws_turn_ms.get(c) or ([ws[c]["created"]] if c in ws and ws[c]["created"] else [])
            if not times:
                continue
            started = min(times)
            d = ms - started if ms >= started else (started - ms) * 10  # prefer a ws already begun
            if bestd is None or d < bestd:
                best, bestd = c, d
        return best or cands[0]

    def session_names_of(cwd):
        """(project, [candidate session names]) for a worktree or session-home cwd.
        A nested brian worktree (.worktrees/explore/<name>) may be named either way."""
        if not cwd:
            return None, []
        m = re.match(r".*/Code/([^/]+)-worktrees/([^/]+)", cwd)
        if m:
            return m.group(1), [m.group(2)]
        m = re.match(r".*/Code/([^/]+)/\.worktrees/([^/]+)(?:/([^/]+))?", cwd)
        if m:
            names = ([f"{m.group(2)}/{m.group(3)}", m.group(3)] if m.group(3) else []) + [m.group(2)]
            return m.group(1), names
        m = re.match(r".*/\.nido/sessions/([^/]+)/([^/]+)", cwd)
        if m:
            return m.group(1), [m.group(2), m.group(2).replace("~", "/")]
        return None, []

    unit_cwd_ws = collections.defaultdict(set)
    for u in by_table["unit_cwd"]:
        unit_cwd_ws[u["cwd"].rstrip("/")].add(u["ws"])

    def operator_ws(cwd, ms):
        """The workstream of the unit whose worktree a session ran in. Returns (ws, how)."""
        proj, names = session_names_of(cwd)
        if not names:
            return None, None
        def scoped(c):
            c = set(c)
            return sorted(w for w in c if w.startswith(proj + "/")) or sorted(c)
        root = re.sub(r"(/(worktree|\.worktrees/[^/]+|[^/]+-worktrees/[^/]+)).*$", r"\1", cwd or "")
        # Only a unit's worktree names its workstream: a session name, a briefing
        # or a ticket ref is no evidence the rule admits.
        tiers = [("unit worktree cwd", lambda n: unit_cwd_ws.get(root) or units_by_name.get(n))]
        for how, look in tiers:
            for name in names:
                cands = look(name)
                if cands:
                    w = pick_ws(scoped(cands), ms)
                    if w:
                        return w, how
        return None, None

    # When each unit came into service: its first turn's launch. The core's
    # provision record carries no time of its own.
    turn_unit = {(t["ws"], t["turn"]): t["unit"] for t in by_table["turn"]}
    unit_up_ms = {}
    for t in by_table["turn_dir"]:
        u = turn_unit.get((t["key"], t["turn"]))
        for r in t["runs"]:
            if u and r.get("launched_ms"):
                k = (t["key"], u)
                unit_up_ms[k] = min(unit_up_ms.get(k, r["launched_ms"]), r["launched_ms"])
    provisions = collections.defaultdict(list)   # cwd -> [(up ms, ws)]
    for u in by_table["unit_cwd"]:
        up = unit_up_ms.get((u["ws"], u["unit"]))
        if up is not None:
            provisions[u["cwd"].rstrip("/")].append((up, u["ws"]))

    def provisioned_ws(cwd, ms):
        """The workstream whose unit was provisioned at cwd and in service when
        the run started at ms: the latest such provision. None without both."""
        if ms is None:
            return None
        before = [p for p in provisions.get(cwd.rstrip("/"), []) if p[0] <= ms]
        return max(before)[1] if before else None

    def run_ws_of(run_id):
        c = run_ws.get(run_id)
        if c:
            rep = report_by_run.get(run_id) or {}
            pref = rep.get("review_entry_ws")
            for w in sorted(c):
                if pref and w.endswith("/" + pref):
                    return w, "ledger entry stamped with the run id"
            return sorted(c)[0], "ledger entry stamped with the run id"
        rep = report_by_run.get(run_id)
        if rep and rep.get("cwd"):
            w = provisioned_ws(rep["cwd"], iso_ms(rep.get("started_at")))
            if w:
                return w, "unit provisioned at the run's target cwd"
        return None, None

    # agent.log in a review run holds several launches: give each its role
    # from the prompt files written for it, in the order they were written.
    prompt_files = collections.defaultdict(list)
    for p in by_table["prompt_file"]:
        prompt_files[p["run_dir"]].append(p)
    prompt_chars = {(p["run_dir"], p["file"]): p["chars"] for p in by_table["prompt_file"]}

    def agent_log_roles(run_dir):
        pf = sorted((p for p in prompt_files.get(run_dir, [])
                     if p["file"].startswith("warden-round-") or p["file"].startswith("verdict")),
                    key=lambda p: (p["mtime"], p["file"]))
        out = []
        for p in pf:
            if p["file"].startswith("verdict"):
                out.append(("review loop: verdict", 1, None, p["file"]))
            else:
                n = int(re.search(r"round-(\d+)", p["file"]).group(1))
                out.append(("review loop: warden", 2 if "relaunch" in p["file"] else 1, n, p["file"]))
        return out

    # ---------------------------------------------------------- events per file
    # Skill transitions, by file, as sorted (ord, role-or-None) markers.
    skill_marks = collections.defaultdict(list)
    first_prompt = {}
    results_out = collections.defaultdict(int)
    with open(f"{D}/events.jsonl") as f:
        for l in f:
            e = json.loads(l)
            k = e["kind"]
            if k == "prompt":
                # A subagent's transcript is all sidechain: its first prompt is its own.
                first_prompt.setdefault(e["file"], e["chars"])
            if k == "prompt" and not e.get("sidechain"):
                fp = e["file"]
                h = (e.get("head") or "").lstrip()
                m = re.match(r"/([\w:-]+)", h)
                skill_marks[fp].append((e["ord"], skill_role(m.group(1)) if m else None, True))
            elif k == "tool_call" and e.get("name") == "Skill" and not e.get("sidechain"):
                skill_marks[e["file"]].append((e["ord"], skill_role(e.get("skill")), False))
            elif k == "result" and e.get("out") is not None:
                results_out[(e["file"], e["launch"])] += e["out"]

    mark_ords = {}

    def skill_at(fp, ord_):
        marks = skill_marks.get(fp)
        if not marks:
            return None
        ords = mark_ords.get(fp)
        if ords is None:
            ords = mark_ords[fp] = [m[0] for m in marks]
        i = bisect.bisect_right(ords, ord_) - 1
        cur = None
        # Walk back to the latest prompt boundary; a Skill call after it wins.
        while i >= 0:
            o, role, is_prompt = marks[i]
            if role and cur is None:
                cur = role
            if is_prompt:
                return cur
            i -= 1
        return cur

    # ---------------------------------------------------------- codex links
    rollout_log = {}
    aggregates = []
    for t in totals:
        if t["kind"] == "rollout-link":
            rollout_log[t["rollout"]] = t
        elif t["kind"] == "aggregate":
            aggregates.append(t)

    # Output correction for log-only stream launches: the stream records usage
    # at each message's first content block; the launch's result event carries
    # the true output total.
    stream_out = collections.defaultdict(int)
    for r in responses:
        if r["src"] == "run-stream" and "transcript" not in r["copies"]:
            stream_out[(r["file"], r["launch"])] += r.get("out") or 0

    # Fresh launches: first response of each launch whose record shows a fresh start.
    seen_sid_in_run = collections.defaultdict(set)
    log_mtime = {(l["run_dir"], l["file"]): l["mtime"] for l in by_table["log_file"]}

    out_rows = []
    # Responses in file order so 'first response of a launch' is well defined.
    responses.sort(key=lambda r: (r.get("run_dir") or "", log_mtime.get((r.get("run_dir"), os.path.basename(r["file"])), 0),
                                  r["file"], r["ord"]))
    launch_first = set()
    for r in responses:
        lk = (r["file"], r.get("launch"))
        if lk not in launch_first:
            launch_first.add(lk)
            r["_first_in_launch"] = True

    # Subagent responses inherit the role their parent session held at the time.
    parent_role_ts = collections.defaultdict(list)

    def attribute(r):
        ms = iso_ms(r.get("ts"))
        sid = r.get("sid")
        role = ws_id = rule = None
        run_id = None
        attempt = 1
        rnd = None
        fresh = None
        prompt_tok_chars = None
        # Subagent transcripts take their parent session's role (resolved after the pass).
        if r.get("subagent_of") and r["src"] == "transcript":
            return "__subagent__", None, None, None, 1, None, None, None
        # 1. A core turn, by its directory or its session id.
        t = turn_by_dir.get(r.get("turn_dir")) if r.get("turn_dir") else None
        if t is None and sid in turn_by_sid and not r.get("run_dir"):
            t = turn_by_sid[sid]
        if t is not None and not r.get("run_dir"):
            key = t["key"]
            rule = "core turn"
            if key.startswith("run:"):
                run_id = key.split("/", 1)[1]
                skill = next((s for p, s in RUN_TURN_SKILL if run_id.startswith(p)), run_id)
                role = run_skill_role(skill)
            else:
                ws_id = key
                start = min([x["launched_ms"] for x in t["runs"] if x.get("launched_ms")] or [ms or 0])
                if t["turn"].startswith("conductor-"):
                    role = "conductor turns"
                else:
                    w = ws.get(key) or {}
                    recipe = w.get("formats", set()) & {"intent", "baseline", "design", "activated"}
                    if not recipe:
                        # No recipe stage on this ledger: the unit's work is the work itself.
                        role = "implementation seats"
                    elif not baseline_stands(w.get("standing", []), start):
                        role = "baseline authoring"
                    elif not design_cleared(w.get("standing", []), start):
                        role = "design authoring"
                    else:
                        role = "implementation seats"
            if role != "conductor turns":
                fp = r.get("transcript") or r["file"]
                sr = skill_at(fp, r.get("transcript_ord", r["ord"]) if r.get("transcript") else r["ord"])
                if sr:
                    role = sr
            run_n = r.get("turn_run")
            if r.get("_first_in_launch"):
                if r["src"] == "turn-stream":
                    fresh = (run_n == 1)
                elif r.get("file_first_parent_null"):
                    fresh = True
            prompt_tok_chars = first_prompt.get(r.get("transcript") or r["file"])
            return role, ws_id, rule, run_id, attempt, rnd, fresh, prompt_tok_chars
        # 2. A review-loop log in a run directory (claude stream or codex rollout).
        run_dir = r.get("run_dir")
        log_file = None
        if r["src"] == "codex-rollout" and r["file"] in rollout_log:
            link = rollout_log[r["file"]]
            run_dir, log_file = link["run_dir"], os.path.basename(link["file"])
        elif run_dir:
            log_file = os.path.basename(r["file"]) if r["src"] == "run-stream" else None
            if log_file is None:
                log_file = next((os.path.basename(f) for f in r["files"] if f.startswith(run_dir)), None)
        if run_dir and log_file:
            run_id = os.path.basename(run_dir)
            kind = run_kind_of(run_id)
            got = None
            if log_file == "agent.log" and kind == "review":
                roles = agent_log_roles(run_dir)
                li = r.get("launch") if r["src"] == "run-stream" else None
                if li is not None and 0 <= li < len(roles):
                    rl, attempt, rnd, pfile = roles[li]
                    got = (rl, attempt, rnd)
                    if r.get("_first_in_launch"):
                        prompt_tok_chars = prompt_chars.get((run_dir, pfile))
            else:
                got = review_log_role(kind, log_file)
                # A launch after the first in one log is a further attempt: a
                # stream's init ordinal, or the codex launch its rollout is.
                li = (r.get("launch") if r["src"] == "run-stream"
                      else rollout_log[r["file"]].get("launch") if r["src"] == "codex-rollout" else 0)
                if got and (li or 0) > 0:
                    got = (got[0], got[1] + li, got[2])
                if got and r.get("_first_in_launch"):
                    stem = STAND_IN.sub("", log_file[:-4])
                    prompt_tok_chars = prompt_chars.get((run_dir, stem + "-prompt.txt"))
                    if prompt_tok_chars is None and r.get("transcript"):
                        # A fixer has no prompt file; its transcript holds the first prompt.
                        prompt_tok_chars = first_prompt.get(r["transcript"])
            if got:
                role, attempt, rnd = got
            else:
                role = "review: unrecognised"
            rule = "review run directory"
            ws_id, how = run_ws_of(run_id)
            if how:
                rule += " · " + how
            else:
                # Neither run rule claims it: unattributed, its review role kept aside.
                r["_review_role"], role, rule = role, "unattributed", None
            if r.get("_first_in_launch"):
                if sid in seen_sid_in_run[run_id]:
                    fresh = False
                else:
                    fresh = True
                if sid:
                    seen_sid_in_run[run_id].add(sid)
            return role, ws_id, rule, run_id, attempt, rnd, fresh, prompt_tok_chars
        # 3. A triggered run's session, by run.edn.
        if sid in run_edn_by_sid:
            re_ = run_edn_by_sid[sid]
            role = run_skill_role(re_.get("skill") or re_.get("trigger"))
            w = re_.get("workstream_id")
            ws_id = f"{re_.get('project')}/{w}" if w and re_.get("project") else w
            if r.get("_first_in_launch") and r.get("file_first_parent_null"):
                fresh = True
            return role, ws_id, "run.edn session id", re_["run_id"], 1, None, fresh, first_prompt.get(r["file"])
        # 4. Subagent of an attributed parent session: resolved after the pass.
        if r.get("subagent_of"):
            return "__subagent__", None, None, None, 1, None, None, None
        # 5. A session in a unit's worktree or session home: operator chat.
        w, how = operator_ws(r.get("cwd"), ms)
        if w:
            if r.get("_first_in_launch") and r.get("file_first_parent_null"):
                fresh = True
            return "operator chat", w, how, None, 1, None, fresh, first_prompt.get(r["file"])
        # 6. The board-title sweep: haiku, headless, no nido key.
        # Freshness and the first prompt are the launch's own record, claimed or not.
        if r.get("_first_in_launch") and r.get("file_first_parent_null"):
            fresh = True
        if "haiku" in (r.get("model") or "") and (r.get("entrypoint") in ("sdk-cli", None)):
            return "title sweep", None, "haiku headless, no key", None, 1, None, fresh, first_prompt.get(r["file"])
        return "unattributed", None, None, None, 1, None, fresh, first_prompt.get(r["file"])

    pending_sub = []
    for r in responses:
        role, ws_id, rule, run_id, attempt, rnd, fresh, pchars = attribute(r)
        row = make_row(r, role, ws_id, rule, run_id, attempt, rnd, fresh, pchars)
        # Output correction for log-only launches (claude reviewer).
        if r["src"] == "run-stream" and "transcript" not in r["copies"]:
            k = (r["file"], r["launch"])
            true_out, seen = results_out.get(k), stream_out.get(k)
            if true_out and seen and true_out > seen:
                row["out"] = round((r.get("out") or 0) * true_out / seen)
                row["out_scaled"] = True
        row["total"] = sum(row[c] or 0 for c in ("inp", "cr", "cw", "out"))
        if role == "__subagent__":
            pending_sub.append(row)
            continue
        if not r.get("sidechain") and sid_of(r):
            parent_role_ts[sid_of(r)].append((iso_ms(r.get("ts")) or 0, role, ws_id, rule, run_id))
        out_rows.append(row)
    for v in parent_role_ts.values():
        v.sort(key=lambda x: x[0])
    for row in pending_sub:
        # A subagent launch's freshness and first prompt are its own transcript's.
        if row["first_in_launch"]:
            row["first_prompt_chars"] = first_prompt.get(row["file"])
            if row["file_first_parent_null"]:
                row["fresh"] = True
        par = parent_role_ts.get(row["subagent_of"])
        if par:
            ms = iso_ms(row.get("ts")) or 0
            i = max(0, bisect.bisect_right([p[0] for p in par], ms) - 1)
            _, role, ws_id, rule, run_id = par[i]
            row.update(role=role, ws=ws_id, rule=(rule or "") + " · subagent of parent session",
                       run_id=run_id)
        else:
            row.update(role="unattributed", ws=None, rule=None)
        out_rows.append(row)

    # Aggregate rows (codex log footers): by their log like any review log.
    for t in aggregates:
        run_id = os.path.basename(t["run_dir"])
        got = review_log_role(run_kind_of(run_id), os.path.basename(t["file"]))
        w, how = run_ws_of(run_id)
        rep = report_by_run.get(run_id) or {}
        review_role = got[0] if got else "review: unrecognised"
        li = t.get("launch") or 0   # a launch after the first in its log is a further attempt
        out_rows.append({
            "mid": None, "key": t.get("key") or t["file"], "ts": rep.get("started_at"), "model": t.get("model"),
            "src": "codex-log-footer", "measured": False, "label": t["label"],
            "inp": None, "cr": None, "cw": None, "cw5": None, "cw1h": None, "out": None,
            "total": t["tokens"], "role": review_role if how else "unattributed",
            "review_role": None if how else review_role,
            "attempt": (got[1] if got else 1) + li, "round": got[2] if got else None,
            "ws": w, "rule": "review run directory · " + how if how else None,
            "run_id": run_id, "fresh": None, "sidechain": False, "file": t["file"],
            "sid": t.get("codex_sid"), "launch_key": t.get("key") or t["file"]})

    # Turn failure status, for the retries driver.
    for row in out_rows:
        td = row.pop("_turn_dir", None)
        if td and td in turn_by_dir:
            t = turn_by_dir[td]
            row["turn_status"] = turn_status.get((t["key"], t["turn"]))
        if row.get("ws") and row["ws"] in ws:
            row["project"] = ws[row["ws"]]["project"]
        elif row.get("ws"):
            row["project"] = row["ws"].split("/")[0]
        else:
            row["project"] = None

    out_rows.sort(key=lambda r: (r.get("ts") or "", r.get("mid") or r.get("key") or ""))
    with open(f"{D}/attributed.jsonl", "w") as f:
        for row in out_rows:
            f.write(json.dumps(row, separators=(",", ":"), sort_keys=True) + "\n")

    # Work types.
    rounds_by_ws = collections.Counter()
    for rid, rep in report_by_run.items():
        w, _ = run_ws_of(rid)
        if w and isinstance(rep.get("rounds"), int):
            rounds_by_ws[w] += rep["rounds"]
    with open(f"{D}/wstypes.jsonl", "w") as f:
        for w in sorted(ws):
            info = ws[w]
            lines = None
            known = [diffs[c]["lines"] for c in info["commits"] if c in diffs and diffs[c].get("lines") is not None]
            if known:
                lines = sum(known)
            elif "merged" in info["formats"]:
                lines = -1  # landed, but no commit the local repository holds
            f.write(json.dumps({
                "ws": w, "project": info["project"], "title": info.get("title"),
                "type": work_type(info), "diff": size_bucket(lines), "diff_lines": lines,
                "review_rounds": rounds_by_ws.get(w, 0),
                "rounds_bucket": rounds_bucket(rounds_by_ws.get(w, 0))}, sort_keys=True) + "\n")
    with open(f"{D}/typerules.json", "w") as f:
        json.dump(TYPE_RULES, f)
    print(f"attribute: {len(out_rows)} rows", flush=True)


def sid_of(r):
    return r.get("sid")


def make_row(r, role, ws_id, rule, run_id, attempt, rnd, fresh, pchars):
    measured_cats = [c for c in ("inp", "cr", "cw", "out") if r.get(c) is not None]
    return {
        "mid": r["mid"], "ts": r.get("ts"), "model": r.get("model"), "src": r["src"],
        "copies": r.get("copies"), "measured": True, "measured_cats": measured_cats,
        "inp": r.get("inp"), "cr": r.get("cr"), "cw": r.get("cw"), "cw5": r.get("cw5"),
        "cw1h": r.get("cw1h"), "out": r.get("out"), "role": role, "ws": ws_id, "rule": rule,
        "run_id": run_id, "attempt": attempt, "round": rnd, "fresh": fresh,
        "review_role": r.get("_review_role"),
        "first_prompt_chars": pchars if r.get("_first_in_launch") else None,
        "first_in_launch": bool(r.get("_first_in_launch")),
        "sidechain": bool(r.get("sidechain")), "subagent_of": r.get("subagent_of"),
        "file": r["file"], "sid": r.get("sid"), "launch_key": f'{r["file"]}#{r.get("launch")}',
        "file_first_parent_null": bool(r.get("file_first_parent_null")),
        "_turn_dir": r.get("turn_dir"), "turn_run": r.get("turn_run"),
    }


if __name__ == "__main__":
    main()
