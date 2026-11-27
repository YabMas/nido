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
from datetime import datetime, timedelta, timezone

# ------------------------------------------------------------------ tables

def load(path):
    with open(path) as f:
        return [json.loads(l) for l in f if l.strip()]


_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)


def instant_us(s):
    """The instant ISO-8601 string `s` names, in whole microseconds since the
    epoch, or None. Exact, unlike iso_ms, so two times a string compare held
    apart stay apart; every ordering of timestamps compares these or iso_ms,
    never the strings, which sort wrong across precisions and UTC offsets."""
    if not s:
        return None
    s = re.sub(r"(\.\d{6})\d+", r"\1", s).replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(s)
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.astimezone()
    return (dt - _EPOCH) // timedelta(microseconds=1)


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


# A run's own skill (run.edn :skill, or the skill a run: turn's trigger fires) names its role.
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


STAND_IN = re.compile(r"-(claude|codex|opus|sonnet)$")


STANDING_FORMATS = {"intent", "baseline", "baseline-review", "design", "design-cleared",
                    "design-approved", "retraction"}


def _newest(entries, formats):
    return max((e["seq"] for e in entries if e["format"] in formats), default=0)


def review_holds(r):
    """nido.coordinator.report/review-holds?: a verdict in verdict-holds
    (sufficient, or the older accurate), no check left unruled, none on its
    first reading, and not the first reading of an amendment its run made."""
    return (r.get("verdict") in ("sufficient", "accurate") and not r.get("unruled")
            and not r.get("read-once") and not r.get("amendment-read-once"))


def _replacement(records, seq_n):
    """standing/replacement: the newest record reachable from seq_n by
    :supersedes citations, or None."""
    by_superseded = {r["supersedes-seq"]: r["seq"] for r in records if r.get("supersedes-seq") is not None}
    at, seen, found = seq_n, {seq_n}, None
    while by_superseded.get(at) is not None and by_superseded[at] not in seen:
        at = by_superseded[at]
        seen.add(at)
        found = at
    return found


def _goal_unseated(retracted, intents, goal_seq, record_seq):
    """standing/goal-unseated: whether the goal at goal_seq is retracted and not
    restated since, or replaced after the record at record_seq."""
    if goal_seq is None:
        return False
    by = _replacement(intents, goal_seq)
    if goal_seq in retracted:
        return True   # unanswered: retracted; answered: replaced-by — both unseat it
    return by is not None and by > record_seq


def baseline_stands(standing, ms):
    """Whether the baseline stands at ms, as nido's pipeline/baseline-verified?
    reads it (standing/of-baseline :verified?) over the ledger then: the newest
    baseline has a review naming its :seq that holds (review_holds), nothing
    retracts it, and the goal it cites is neither retracted nor replaced since."""
    now = [x for x in standing if x["at"] <= ms]
    baselines = [x for x in now if x["format"] == "baseline"]
    if not baselines:
        return False
    b = max(baselines, key=lambda x: x["seq"])
    retracted = {x["retracts-seq"] for x in now if x["format"] == "retraction" and x.get("retracts-seq") is not None}
    intents = [x for x in now if x["format"] == "intent"]
    sufficient = any(x["format"] == "baseline-review" and x.get("baseline-seq") == b["seq"] and review_holds(x)
                     for x in now)
    return (sufficient and b["seq"] not in retracted
            and not _goal_unseated(retracted, intents, b.get("intent-seq"), b["seq"]))


def design_cleared(standing, ms):
    """Whether a design stands cleared at ms, as the core's code-held reads it: a
    clearance newer than the newest design and the newest retraction then."""
    now = [x for x in standing if x["at"] <= ms]
    d, c = _newest(now, {"design"}), _newest(now, {"design-cleared", "design-approved"})
    return d > 0 and c > d and c > _newest(now, {"retraction"})


# Every file-name shape a review loop writes a log or a prompt under, as
# (run kinds it is read in, pattern over the stem, role). The stem is the name
# without .log / -prompt.txt, a stand-in suffix and a -reask-N suffix; every
# field read off a name — role, round, attempt — comes from the one shape that
# matches it, so no field reads a narrower list of shapes than another. A review
# round's log is named for its layer, so only that run kind's shapes are read in
# a review run. The baseline and design shapes are read in every other run kind:
# a design run's re-survey child (<design-run-id>-resurvey-N) runs the baseline
# pipeline, so its logs are baseline rounds. A shape with no round group has no
# round; a 'relaunch' group is a second attempt.
_REVIEW = {"review"}
_PIPELINES = None   # every run kind but review
LOG_SHAPES = [
    (_REVIEW, re.compile(r"^fix-.+-round-(?P<round>\d+)$"), "review loop: fix"),
    (_REVIEW, re.compile(r"^warden-round-(?P<round>\d+)(?P<relaunch>-relaunch)?$"), "review loop: warden"),
    (_REVIEW, re.compile(r"^verdict$"), "review loop: verdict"),
    (_REVIEW, re.compile(r"^.+-round-(?P<round>\d+)$"), "review loop: judge"),
    (_PIPELINES, re.compile(r"^baseline-review-round-(?P<round>\d+)$"), "baseline rounds: judge"),
    (_PIPELINES, re.compile(r"^amend-round-(?P<round>\d+)$"), "baseline rounds: amend"),
    (_PIPELINES, re.compile(r"^design-decision-round-(?P<round>\d+)(?:-stratum-.+)?$"), "design rounds: judge"),
    (_PIPELINES, re.compile(r"^outside-gate-(?P<round>\d+)(?:-stratum-.+)?$"), "design rounds: judge"),
    (_PIPELINES, re.compile(r"^design-amend-round-(?P<round>\d+)$"), "design rounds: amend"),
]


def review_log_role(run_kind, fname):
    """Role, attempt and round of a review-loop log or prompt file, from its
    name by LOG_SHAPES. Returns (role, attempt, round) or None when no shape
    claims it."""
    base = fname
    for suffix in (".log", "-prompt.txt"):
        if base.endswith(suffix):
            base = base[:-len(suffix)]
    base = STAND_IN.sub("", base)
    attempt = 1
    m = re.search(r"-reask-(\d+)$", base)
    if m:
        attempt = int(m.group(1)) + 1
        base = base[:m.start()]
    for kinds, pat, role in LOG_SHAPES:
        if (run_kind in kinds) if kinds is not None else (run_kind not in _REVIEW):
            m = pat.match(base)
            if m:
                g = m.groupdict()
                rnd = int(g["round"]) if g.get("round") else None
                return role, attempt + (1 if g.get("relaunch") else 0), rnd
    return None


# The run kinds a review loop writes; every other run directory is a triggered
# run, attributed by its run.edn. An outside gate is the design loop's own run.
REVIEW_KINDS = {"baseline-loop", "design-loop", "design-outside-gate", "review"}


def run_kind_of(run_id):
    for k in ("baseline-loop", "design-loop", "design-outside-gate", "review-analysis",
              "review-queue", "recover", "review"):
        if run_id.startswith(k + "-"):
            return k
    return "dated-run" if re.match(r"\d{4}-\d{2}-\d{2}-", run_id) else "other"


# ------------------------------------------------------------------ work types

RE = {
    "review-machinery": re.compile(r"review|loop|judge|amend|warden|verdict|fixer|reviewer|round", re.I),
    "refactor/design-band": re.compile(r"refactor|restructur|\bband|strat|canvas|rename|retire|consolidat|extract|split|\bmove|declar|design|unif|architect|\bmodel|drain|\bseal|guard|isolat|rule set|one rule", re.I),
    "bug fix": re.compile(r"\bfix|bug|broken|regress|crash|error|fail|wrong|stale|missing|leak|\bnever\b|\bstop|renders|\bkeep", re.I),
    "feature": re.compile(r"\badd|\bnew\b|support|introduc|enable|allow|\bshow|\blet\b|build|implement|creat|improve|option|default|surface|becomes|\bcard\b|toggle|speaks", re.I),
}
TRIAGE_FORMATS = {"triage-report", "triage-accepted", "proposed-ticket", "proposed-tickets"}
BUILT_FORMATS = {"design", "layer-completed", "implementation-completed", "merged"}
# Printed by the report in the order work_type tries them, each condition
# stated with the very pattern and format sets the code applies.
TYPE_RULES = [
    ("triage-only", "the ledger holds a " + ", ".join(sorted(TRIAGE_FORMATS)) + " entry and no "
     + ", ".join(sorted(BUILT_FORMATS)) + " entry"),
    ("review-machinery", f"project is nido and the title or intent goal matches /{RE['review-machinery'].pattern}/i"),
    ("refactor/design-band", f"the title or intent goal matches /{RE['refactor/design-band'].pattern}/i"),
    ("bug fix", f"the title or intent goal matches /{RE['bug fix'].pattern}/i or a triage-report determines a bug"),
    ("feature", f"the title or intent goal matches /{RE['feature'].pattern}/i"),
]


def work_type(info):
    fmts = info["formats"]
    text = " ".join(t for t in [info.get("title")] + info["goals"] if t)
    if fmts & TRIAGE_FORMATS and not fmts & BUILT_FORMATS:
        return "triage-only"
    if info.get("project") == "nido" and RE["review-machinery"].search(text):
        return "review-machinery"
    if RE["refactor/design-band"].search(text):
        return "refactor/design-band"
    if RE["bug fix"].search(text) or "bug" in info["determinations"]:
        return "bug fix"
    if RE["feature"].search(text):
        return "feature"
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
    # Stream launches whose result total the collector dropped, and why.
    dropped = {(d["file"], d["launch"]): d["why"] for d in load(f"{D}/dropped.jsonl")}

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
    # A core run's trigger, from its :run-started event, and the skill that
    # trigger fires, from its project's triggers.edn.
    trigger_skill = {(t["project"], t["name"]): t.get("skill") for t in by_table["trigger_def"]}
    run_trigger = {r["ws"][len("run:"):]: r for r in by_table["run_started"]}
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
    for r in by_table["entry_at"]:
        if r.get("amended-by"):   # the index's stamp for an amender's entry
            run_ws[r["amended-by"]].add(r["ws"])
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
        if f == "triage-report" and e.get("determination"):
            w["determinations"].add(str(e["determination"]).lower())
        if f == "merged" and e.get("commit"):
            w["commits"].append(e["commit"])
        at = iso_ms(e.get("at"))
        if f in STANDING_FORMATS and at and e.get("seq") is not None:
            w["standing"].append({"at": at, "seq": e["seq"], "format": f, **{
                k: e.get(k) for k in ("verdict", "baseline-seq", "unruled", "read-once",
                                      "amendment-read-once", "retracts-seq", "intent-seq",
                                      "supersedes-seq")}})
        for rid in e.get("run-ids") or []:
            run_ws[rid].add(e["ws"])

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
        if len(cands) <= 1:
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

    unit_cwd_ws = collections.defaultdict(set)
    for u in by_table["unit_cwd"]:
        unit_cwd_ws[u["cwd"].rstrip("/")].add(u["ws"])

    def operator_ws(cwd, ms):
        """The workstream of the unit whose worktree a session ran in: the unit
        provisioned at the longest path that is cwd or contains it. The core's
        provision records are the only evidence. Returns (ws, how)."""
        cwd = (cwd or "").rstrip("/")
        best = None
        for ucwd in unit_cwd_ws:
            if (cwd == ucwd or cwd.startswith(ucwd + "/")) and (best is None or len(ucwd) > len(best)):
                best = ucwd
        if best is None:
            return None, None
        return pick_ws(sorted(unit_cwd_ws[best]), ms), "unit worktree cwd"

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
        out = []
        for p in sorted(prompt_files.get(run_dir, []), key=lambda p: (p["mtime"], p["file"])):
            got = review_log_role("review", p["file"])
            if got and got[0] in ("review loop: warden", "review loop: verdict"):
                out.append((*got, p["file"]))
        return out

    # ---------------------------------------------------------- events per file
    # Skill transitions, by file, as (ord, role-or-None, is-prompt, time) markers.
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
                skill_marks[fp].append((e["ord"], skill_role(m.group(1)) if m else None, True, instant_us(e["ts"])))
            elif k == "tool_call" and e.get("name") == "Skill" and not e.get("sidechain"):
                skill_marks[e["file"]].append((e["ord"], skill_role(e.get("skill")), False, instant_us(e["ts"])))
            elif k == "result" and e.get("out") is not None:
                results_out[(e["file"], e["launch"])] += e["out"]

    # Skill transitions are read off the turn (see skill_scope), not off one
    # file: every copy of it (a stream, its transcript) and every run of it
    # contributes its markers, so a prompt only the transcript records still
    # governs a response only the stream holds. A marker joins the scope of the
    # first response after it in its file (or of that file's last response when
    # none follows), and takes its place there by its own recorded time — never
    # by where its file's held responses fall, which differ from copy to copy.
    launch_marks = None

    def skill_scope(r):
        """What a skill's role lasts for: the core turn the response belongs to
        — every run of it, and every copy — so a skill started in one run holds
        in the run that resumes it until a prompt ends it; outside a turn, its
        launch."""
        t = turn_by_dir.get(r.get("turn_dir")) or turn_by_sid.get(r.get("sid"))
        return "turn " + t["turn_dir"] if t else launch_of(r)

    def build_launch_marks():
        in_file = collections.defaultdict(list)   # file -> [(ord, response)]
        for r in responses:
            in_file[r["file"]].append((r["ord"], r))
            if r.get("transcript") and r["transcript"] != r["file"]:
                in_file[r["transcript"]].append((r["transcript_ord"], r))
        out = collections.defaultdict(list)
        for fp, marks in skill_marks.items():
            rs = sorted(in_file.get(fp, []), key=lambda x: x[0])
            if not rs:
                continue
            ords = [x[0] for x in rs]
            for o, role, is_prompt, ts in marks:
                k = bisect.bisect_right(ords, o)
                at = rs[k][1] if k < len(rs) else rs[-1][1]
                # A prompt precedes a response of its own instant; a Skill call
                # carries its response's time and keeps the role that response
                # had, so it acts from the next one.
                out[skill_scope(at)].append(((ts, -1 if is_prompt else 1, fp, o), role))
        for v in out.values():
            v.sort(key=lambda x: x[0])
        return {k: ([m[0] for m in v], [m[1] for m in v]) for k, v in out.items()}

    def skill_of(r):
        nonlocal launch_marks
        if launch_marks is None:
            launch_marks = build_launch_marks()
        got = launch_marks.get(skill_scope(r))
        if not got:
            return None
        keys, roles = got
        i = bisect.bisect_left(keys, (instant_us(r["ts"]), 0)) - 1
        # The latest marker governs: a Skill call starts its skill's role, and
        # one that maps to none returns the turn to its base role; a prompt
        # ends whatever skill ran before it, starting its own '/<skill>' if any.
        return roles[i] if i >= 0 else None

    # ---------------------------------------------------------- codex links
    rollout_log = collections.defaultdict(list)   # rollout -> its log launches, in order
    aggregates = []
    for t in totals:
        if t["kind"] == "rollout-link":
            rollout_log[t["rollout"]].append(t)
        elif t["kind"] == "aggregate":
            aggregates.append(t)

    # One launch, whichever copy each of its responses kept. A response only its
    # transcript holds belongs to the launch of the nearest response before it
    # in that transcript that a stream also holds — the stream's launch, file and
    # position — so overlapping copies never split one launch in two. One no
    # stream response precedes keeps its transcript's own launch.
    for r in responses:
        r["_launch_ord"] = (r["ord"], -1)
    tr_rows = collections.defaultdict(list)
    for r in responses:
        if r.get("transcript"):
            tr_rows[r["transcript"]].append(r)
    for rs in tr_rows.values():
        rs.sort(key=lambda r: r["transcript_ord"])
        anchor = None
        for r in rs:
            if r["src"] != "transcript":
                anchor = r
            elif anchor is not None:
                r["_launch_key"] = launch_of(anchor)
                r["_stream_launch"] = (anchor["file"], anchor["launch"])
                r["_launch_ord"] = (anchor["ord"], r["transcript_ord"])
        # One after the transcript's last stream-held response has no stream
        # response after it: it may belong to a later launch whose stream holds
        # nothing of it, not to the anchor's. The report states its share.
        for r in reversed(rs):
            if r["src"] != "transcript":
                break
            if r.get("_stream_launch"):
                r["_flags"] = r.get("_flags", []) + ["after last stream response"]

    # Output correction for log-only stream launches: the stream records usage
    # at each message's first content block; the launch's result event carries
    # the true output total.
    # Responses a transcript also holds already carry their true output, so
    # only what the launch total leaves after them is spread over the rest.
    stream_out = collections.defaultdict(int)
    held_out = collections.defaultdict(int)
    # Which launches: every one whose log recorded a result total, whichever
    # store's stream the parser read it from.
    for r in responses:
        k = r.get("_stream_launch") or (r["file"], r["launch"])
        if k in results_out:
            if "transcript" in r["copies"]:
                held_out[k] += r.get("out") or 0
            else:
                stream_out[k] += r.get("out") or 0

    # Fresh launches: first response of each launch whose record shows a fresh start.
    seen_conv = collections.defaultdict(set)   # container -> conversations launched in it
    log_mtime = {(l["run_dir"], l["file"]): l["mtime"] for l in by_table["log_file"]}

    out_rows = []
    # Responses in file order so 'first response of a launch' is well defined.
    responses.sort(key=lambda r: (r.get("run_dir") or "", log_mtime.get((r.get("run_dir"), os.path.basename(r["file"])), 0),
                                  r["file"], r["ord"]))
    # Each codex rollout row to the log launch it belongs to. Launches of one log
    # sharing a rollout are told apart by its tasks when it has one per launch;
    # otherwise nothing separates them and the attempt is unknown.
    for r in responses:
        links = rollout_log.get(r["file"]) if r["src"] == "codex-rollout" else None
        if not links:
            continue
        links.sort(key=lambda t: (t["file"], t["launch"]))
        if len(links) == 1:
            r["_link"], r["_link_launch"] = links[0], links[0]["launch"]
        elif links[0].get("rollout_tasks") == len(links):
            k = min(r.get("task") or 0, len(links) - 1)
            r["_link"], r["_link_launch"] = links[k], links[k]["launch"]
            r["launch"] = k   # a separate launch of the session
        else:
            r["_link"], r["_link_launch"] = links[0], None
            # Launches in different logs name different rounds: the round is unknown too.
            r["_link_round_unknown"] = len({t["file"] for t in links}) > 1

    # A launch's first response, in the launch's own order (its responses may
    # sit in more than one file, so iteration order does not give it).
    launch_first = {}
    for r in responses:
        lk = launch_of(r)
        if lk not in launch_first or r["_launch_ord"] < launch_first[lk]["_launch_ord"]:
            launch_first[lk] = r
    for r in launch_first.values():
        r["_first_in_launch"] = True

    # A response only its transcript holds carries no run directory, so one of
    # a review run's session falls to the session-id rules or to unattributed.
    # It is told by its session: one a review run's own log also holds.
    review_sids = {r["sid"] for r in responses
                   if r.get("sid") and r.get("run_dir")
                   and run_kind_of(os.path.basename(r["run_dir"])) in REVIEW_KINDS}
    for r in responses:
        if r["src"] == "transcript" and not r.get("run_dir") and r.get("sid") in review_sids:
            r["_flags"] = r.get("_flags", []) + ["review-run session, transcript only"]
        # A stream-only response of a launch whose result total was dropped
        # keeps the stream's short output: no correction applies to it.
        k = (r["file"], r["launch"])
        if "transcript" not in r["copies"] and k in dropped:
            r["_flags"] = r.get("_flags", []) + ["output uncorrected: " + dropped[k]]

    # Subagent responses inherit the role their parent session held at the time.
    parent_role_ts = collections.defaultdict(list)

    def attribute(r):
        ms = iso_ms(r["ts"])   # the collector passes on no undated response
        sid = r.get("sid")
        role = ws_id = rule = None
        run_id = None
        attempt = 1
        rnd = None
        prompt_tok_chars = None
        # Subagent transcripts take their parent session's role (resolved after the pass).
        if r.get("subagent_of") and r["src"] == "transcript":
            return attribution("__subagent__"), None
        # The review-loop log this row sits in, if it sits in one (a claude
        # stream, or a codex rollout linked to its log). A run directory of any
        # other kind is a triggered run's, which the run.edn rule attributes.
        run_dir = r.get("run_dir")
        log_file = None
        if r.get("_link"):
            link = r["_link"]
            run_dir, log_file = link["run_dir"], os.path.basename(link["file"])
        elif run_dir:
            log_file = os.path.basename(r["file"]) if r["src"] == "run-stream" else None
            if log_file is None:
                log_file = next((os.path.basename(f) for f in r["files"] if f.startswith(run_dir)), None)
        in_review = bool(run_dir and log_file and run_kind_of(os.path.basename(run_dir)) in REVIEW_KINDS)
        # 1. A core turn, by its directory or its session id.
        t = turn_by_dir.get(r.get("turn_dir")) if r.get("turn_dir") else None
        if t is None and sid in turn_by_sid and not in_review:
            t = turn_by_sid[sid]
        if t is not None and not in_review:
            key = t["key"]
            rule = "core turn"
            if key.startswith("run:"):
                run_id = key.split("/", 1)[1]
                # The run's own record names its trigger, and the trigger its
                # skill; a run with neither recorded takes the role that says so.
                rs_ = run_trigger.get(key[len("run:"):]) or {}
                trig = rs_.get("trigger")
                role = run_skill_role(trigger_skill.get((rs_.get("project"), trig)) or trig)
                # The skill is read from today's triggers.edn: a trigger since
                # renamed or removed is not there, and its name stands in.
                renamed = bool(trig) and (rs_.get("project"), trig) not in trigger_skill
            else:
                ws_id = key
                start = min([x["launched_ms"] for x in t["runs"] if x.get("launched_ms")] or [ms])
                if t["turn"].startswith("conductor-"):
                    role = "conductor turns"
                else:
                    w = ws.get(key) or {}
                    if not baseline_stands(w.get("standing", []), start):
                        role = "baseline authoring"
                    elif not design_cleared(w.get("standing", []), start):
                        role = "design authoring"
                    else:
                        role = "implementation seats"
            # Within any turn, a skill started in it holds the role that follows.
            sr = skill_of(r)
            if sr:
                role = sr
            elif key.startswith("run:") and renamed:
                r["_flags"] = r.get("_flags", []) + ["trigger not in today's triggers.edn"]
            prompt_tok_chars = first_prompt.get(r.get("transcript") or r["file"])
            return attribution(role, ws_id, rule, run_id, attempt, rnd), prompt_tok_chars
        # 2. A review-loop log in a run directory (claude stream or codex rollout).
        if in_review:
            run_id = os.path.basename(run_dir)
            kind = run_kind_of(run_id)
            got = None
            if log_file == "agent.log" and kind == "review":
                roles = agent_log_roles(run_dir)
                li = r.get("launch") if r["src"] == "run-stream" else None
                if li is not None and 0 <= li < len(roles):
                    rl, attempt, rnd, pfile = roles[li]
                    # The prompt names the role; a launch after the first in
                    # the log is a further attempt of it, as in any other log.
                    got = (rl, attempt + li, rnd)
                    if r.get("_first_in_launch"):
                        prompt_tok_chars = prompt_chars.get((run_dir, pfile))
            else:
                got = review_log_role(kind, log_file)
                # A launch after the first in one log is a further attempt: a
                # stream's init ordinal, or the codex launch its rollout is.
                li = (r.get("launch") if r["src"] == "run-stream"
                      else r["_link_launch"] if r.get("_link") else 0)
                if got and li is None:
                    got = (got[0], None, None if r.get("_link_round_unknown") else got[2])   # attempt unknown
                elif got and (li or 0) > 0:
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
            review_role = None
            if how:
                rule += " · " + how
            else:
                # Neither run rule claims it: unattributed, its review role kept aside.
                review_role, role, rule = role, "unattributed", None
            r["_review_run"] = run_id
            return attribution(role, ws_id, rule, run_id, attempt, rnd, review_role), prompt_tok_chars
        # 3. A triggered run's session, by run.edn.
        if sid in run_edn_by_sid:
            re_ = run_edn_by_sid[sid]
            role = run_skill_role(re_.get("skill") or re_.get("trigger"))
            w = re_.get("workstream_id")
            ws_id = f"{re_.get('project')}/{w}" if w and re_.get("project") else w
            return attribution(role, ws_id, "run.edn session id", re_["run_id"]), first_prompt.get(r["file"])
        # 4. Subagent of an attributed parent session: resolved after the pass.
        if r.get("subagent_of"):
            return attribution("__subagent__"), None
        # 5. A session in a unit's worktree or session home: operator chat.
        w, how = operator_ws(r.get("cwd"), ms)
        if w:
            return attribution("operator chat", w, how), first_prompt.get(r["file"])
        # 6. The board-title sweep: haiku, headless, no nido key.
        if "haiku" in (r.get("model") or "") and (r.get("entrypoint") in ("sdk-cli", None)):
            return attribution("title sweep", None, "haiku headless, no key"), first_prompt.get(r["file"])
        return attribution("unattributed"), first_prompt.get(r["file"])

    def launch_freshness(r):
        """Whether a launch started fresh (True), carried a conversation (False) or
        shows neither (None), from the launch's own record alone, whatever rule
        claims its rows. A launch of a conversation already launched in the same
        container (a core turn's directory, a review run, a file) carries it on.
        Otherwise a core turn's run-1 starts fresh and a later run resumes; a
        review run's first launch of a session starts fresh; and a transcript
        shows it in its first message."""
        if not r.get("_first_in_launch"):
            return None
        if r.get("_link") and r.get("_link_launch") is None:
            return None   # launches of one log that its rollout cannot separate
        container = (r.get("turn_dir") if r["src"] == "turn-stream"
                     else r.get("_review_run") or r["file"])
        conv = (r.get("sid"), r.get("agent"))
        if r.get("sid"):
            if conv in seen_conv[container]:
                return False
            seen_conv[container].add(conv)
        by_transcript = {"fresh": True, "carried": False}.get(r.get("file_start"))
        if r.get("agent"):
            return by_transcript   # a subagent's own conversation: its transcript's start
        if r["src"] == "turn-stream":
            return r.get("turn_run") == 1
        if r.get("_review_run"):
            return True
        return by_transcript

    pending_sub = []
    for r in responses:
        attr, pchars = attribute(r)
        fresh = launch_freshness(r)
        row = make_row(r, attr, fresh, pchars)
        # Output correction for responses only a stream log holds.
        k = (r["file"], r["launch"])
        if k in results_out and "transcript" not in r["copies"]:
            true_out, seen = results_out.get(k), stream_out.get(k)
            left = true_out - held_out.get(k, 0) if true_out else None
            if left and seen and left > seen:
                row["out"] = round((r.get("out") or 0) * left / seen)
                row["out_scaled"] = True
        row["total"] = sum(row[c] or 0 for c in ("inp", "cr", "cw", "out"))
        if attr["role"] == "__subagent__":
            pending_sub.append(row)
            continue
        if not r.get("sidechain") and sid_of(r):
            parent_role_ts[sid_of(r)].append((iso_ms(r["ts"]), {k: row[k] for k in ATTR_FIELDS}))
        out_rows.append(row)
    for v in parent_role_ts.values():
        v.sort(key=lambda x: x[0])
    for row in pending_sub:
        # A subagent launch's first prompt is its own transcript's.
        if row["first_in_launch"]:
            row["first_prompt_chars"] = first_prompt.get(row["file"])
        par = parent_role_ts.get(row["subagent_of"])
        if par:
            ms = iso_ms(row["ts"])
            i = max(0, bisect.bisect_right([p[0] for p in par], ms) - 1)
            inherited = dict(par[i][1])
            inherited["rule"] = (inherited["rule"] or "") + " · subagent of parent session"
            row.update(inherited)
        else:
            row.update(attribution("unattributed"))
        out_rows.append(row)

    # Aggregate rows (codex log footers): by their log like any review log.
    for t in aggregates:
        run_id = os.path.basename(t["run_dir"])
        got = review_log_role(run_kind_of(run_id), os.path.basename(t["file"]))
        w, how = run_ws_of(run_id)
        rep = report_by_run.get(run_id) or {}
        review_role = got[0] if got else "review: unrecognised"
        li = t.get("launch") or 0   # a launch after the first in its log is a further attempt
        attr = attribution(review_role if how else "unattributed", w,
                           "review run directory · " + how if how else None, run_id,
                           (got[1] if got else 1) + li, got[2] if got else None,
                           None if how else review_role)
        out_rows.append({
            "mid": None, "key": t.get("key") or t["file"], "ts": rep.get("started_at"), "model": t.get("model"),
            "src": "codex-log-footer", "measured": False, "label": t["label"],
            "inp": None, "cr": None, "cw": None, "cw5": None, "cw1h": None, "out": None,
            "total": t["tokens"], **attr,
            # A footer is a whole launch whose record shows no start: it opens
            # its launch, with freshness unknown.
            "fresh": None, "first_in_launch": True, "sidechain": False, "file": t["file"],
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

    out_rows.sort(key=lambda r: (instant_us(r.get("ts")) or 0, r.get("mid") or r.get("key") or ""))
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


# What a row's attribution is: every field one attribution rule decides, taken
# together. A row gets all of them from one `attribution` value, and a row that
# inherits or derives its attribution (a subagent's transcript from its parent)
# takes that value whole, so no field of it can be left at a default.
ATTR_FIELDS = ("role", "ws", "rule", "run_id", "attempt", "round", "review_role")


def attribution(role, ws=None, rule=None, run_id=None, attempt=1, rnd=None, review_role=None):
    return {"role": role, "ws": ws, "rule": rule, "run_id": run_id, "attempt": attempt,
            "round": rnd, "review_role": review_role}


def sid_of(r):
    return r.get("sid")


def launch_of(r):
    """A launch: one conversation's run in one log — the file, its init ordinal,
    and the subagent whose conversation it is, if any. A response only its
    transcript holds carries the launch of the stream response before it."""
    if r.get("_launch_key"):
        return r["_launch_key"]
    k = f'{r["file"]}#{r.get("launch")}'
    return k + f'@{r["agent"]}' if r.get("agent") else k


def make_row(r, attr, fresh, pchars):
    measured_cats = [c for c in ("inp", "cr", "cw", "out") if r.get(c) is not None]
    return {
        "mid": r["mid"], "ts": r.get("ts"), "model": r.get("model"), "src": r["src"],
        "copies": r.get("copies"), "measured": True, "measured_cats": measured_cats,
        "inp": r.get("inp"), "cr": r.get("cr"), "cw": r.get("cw"), "cw5": r.get("cw5"),
        "cw1h": r.get("cw1h"), "out": r.get("out"), **attr, "fresh": fresh,
        "first_prompt_chars": pchars if r.get("_first_in_launch") else None,
        "first_in_launch": bool(r.get("_first_in_launch")),
        "sidechain": bool(r.get("sidechain")), "subagent_of": r.get("subagent_of"),
        "file": r["file"], "ord": r["ord"], "sid": r.get("sid"), "launch_key": launch_of(r),
        "launch_ord": list(r["_launch_ord"]),
        "file_start": r.get("file_start"),
        "_turn_dir": r.get("turn_dir"), "turn_run": r.get("turn_run"),
        "flags": r.get("_flags", []),
    }


if __name__ == "__main__":
    main()
