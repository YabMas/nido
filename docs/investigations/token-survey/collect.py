#!/usr/bin/env python3
"""Stage 1 of the token survey: the collector.

Reads, and only reads, the stores nido's launches write into and parses them into
six flat tables under the data directory. Untrusted shape is parsed here and
nowhere else; the attributor and the reporter read only these tables.

  responses.jsonl   one row per model response, deduplicated by message id
  events.jsonl      prompts, tool calls, tool results, launch inits and review
                    prompt files, per source file in file order
  joinkeys.jsonl    the keys nido wrote BESIDE the logs: turn dirs, report.json,
                    units, and every EDN record (run.edn, the ledger, the core's
                    entry and provision events) read by ledger_export.clj
  totals.jsonl      aggregate-only observations (a codex log's rounded total)
  dropped.jsonl     every stream launch whose result total was dropped, and why
  failures.jsonl    every file, line or record the collector could not read,
                    and every response or marker that carries no readable time

Token categories a source does not carry are null (unknown), never zero.

usage: collect.py --out DIR [--until ISO8601]
"""
import argparse
import bisect
import collections
import glob
import json
import os
import re
import sqlite3
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from multiprocessing import Pool

HOME = os.path.expanduser("~")
CLAUDE_PROJECTS = f"{HOME}/.claude/projects"
NIDO_RUNS = f"{HOME}/.nido/runs"
NIDO_PROJECTS = f"{HOME}/.nido/projects"
CORE_TURNS = f"{HOME}/.nido/core/turns"
CORE_DB = f"{HOME}/.nido/core/core.db"
CODEX_SESSIONS = f"{HOME}/.codex/sessions"
HERE = os.path.dirname(os.path.abspath(__file__))

TOOL_USE_ID = re.compile(r'"tool_use_id"\s*:\s*"([^"]+)"')
CODEX_SID = re.compile(r"^session id:\s*(\S+)", re.M)
CODEX_MODEL = re.compile(r"^model:\s*(\S+)", re.M)
CODEX_WORKDIR = re.compile(r"^workdir:\s*(\S+)", re.M)
CODEX_TOTAL = re.compile(r"^tokens used\s*\n\s*([\d,]+)", re.M)


# ---------------------------------------------------------------- row schema

STR = (str, type(None))
COUNT = "count"          # a token or character count: a non-negative int, or None (unknown)
INT = "int"              # an int that is not a bool
STRS = "strs"            # a list of strings
TS = "ts"                # an ISO-8601 time datetime.fromisoformat reads: never None
_KEYS = {"subagent_of": STR, "turn_dir": STR, "turn_run": INT, "run_dir": STR}
SCHEMA = {
    "response": {"mid": str, "ts": STR, "model": STR, "src": str, "file": str, "ord": INT,
                 "sid": STR, "cwd": STR, "sidechain": bool, "launch": INT, "agent": STR,
                 "entrypoint": STR, "inp": COUNT, "cr": COUNT, "cw": COUNT, "cw5": COUNT,
                 "cw1h": COUNT, "out": COUNT, "file_start": str, **_KEYS},
    "event": {"file": str, "ord": INT, "kind": str, "sid": STR, "cwd": STR, "model": STR,
              "launch": INT, "out": COUNT, "subtype": STR, "name": STR, "tool_use_id": STR,
              "skill": STR, "path": STR, "subagent_type": STR, "sidechain": bool, "mid": STR,
              "chars": COUNT, "head": str, "ts": STR},
    "codex_log": {"file": str, "launch": INT, "key": str, "codex_sid": STR, "model": STR,
                  "rounded_total": COUNT, **_KEYS},
    "total": {"file": str, "launch": INT, "key": str, "codex_sid": STR, "model": STR,
              "rounded_total": COUNT, "kind": str, "rollout": str, "rollout_tasks": INT,
              "tokens": COUNT, "inp": COUNT, "cr": COUNT, "cw": COUNT, "out": COUNT,
              "label": str, **_KEYS},
    # Parser state carried from one record to the next.
    "claude_state": {"launch": INT, "first_parent": STR},
    "rollout_state": {"sid": STR, "cwd": STR, "model": STR, "last_total": COUNT,
                      "have_records": bool},
    # Join keys, by their table.
    "turn_dir": {"table": str, "turn_dir": str, "key": str, "turn": str,
                 "claude_session_id": STR, "runs": list},
    "report_json": {"table": str, "run_dir": str, "run_id": str, "cwd": STR, "started_at": STR,
                    "ended_at": STR, "status": STR, "rounds": COUNT, "review_entry_ws": STR},
    "prompt_file": {"table": str, "run_dir": str, "file": str, "chars": COUNT, "mtime": float},
    "log_file": {"table": str, "run_dir": str, "file": str, "mtime": float},
    "unit": {"table": str, "ws": str, "unit": str, "status": STR},
    "turn": {"table": str, "ws": str, "turn": str, "unit": STR, "status": STR},
    "entry": {"table": str, "ws": str, "seq": INT, "file": STR, "format": STR, "at": STR,
              "verdict": STR, "recommend": STR, "status": STR, "rounds": COUNT, "commit": STR,
              "session": STR, "goal": STR, "title": STR, "summary": STR, "determination": STR,
              "baseline-seq": INT, "unruled": COUNT, "read-once": COUNT,
              "amendment-read-once": bool, "retracts-seq": INT, "intent-seq": INT,
              "supersedes-seq": INT, "run-ids": STRS},
    "ws": {"table": str, "ws": str, "project": STR, "title": STR, "closed": bool,
           "discarded": bool, "intake": bool, "created-at": STR, "last-at": STR,
           "external-refs": STRS},
    "entry_at": {"table": str, "ws": str, "seq": INT, "at": str, "amended-by": STR},
    "unit_cwd": {"table": str, "ws": str, "unit": str, "cwd": str},
    "run_edn": {"table": str, "run_dir": str, "run_id": str, "claude_session_id": STR,
                "workstream_id": STR, "trigger": STR, "skill": STR, "project": STR,
                "fired_at": STR},
    "run_started": {"table": str, "ws": str, "run_id": str, "project": STR, "trigger": STR},
    "trigger_def": {"table": str, "project": str, "name": str, "skill": STR},
}

# What a row must carry to be passed on, beyond its table's SCHEMA. A copy of a
# response may lack a time another copy supplies, so a parser's row may be
# undated; the merged response may not. A prompt or a tool call is a marker the
# attributor places by its time, so it may not either. A row that fails this is
# a failure row, like any record the collector cannot read: the attributor never
# sees an undated response or marker, and keeps no fallback for one.
DATED_EVENTS = ("prompt", "meta_prompt", "tool_call")
PASSED_ON = {"response": {"ts": TS}, "event": {"ts": TS}}


def undated(table, row):
    """Why `row` may not be passed on as `table`, or None when it may."""
    for k, t in PASSED_ON[table].items():
        if not _fits(row.get(k), t):
            return f"undated: {row.get('kind') or table} {row.get('mid') or ''} has {k} {row.get(k)!r}"[:200]
    return None


_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)


def instant(s):
    """The instant ISO-8601 string `s` names, in whole microseconds since the
    epoch: every ordering or window test over a timestamp compares these, never
    the strings, which sort wrong across fractional precisions and UTC offsets.
    Raises ValueError on a string that names no time."""
    dt = datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", s).replace("Z", "+00:00"))
    if dt.tzinfo is None:
        dt = dt.astimezone()
    return (dt - _EPOCH) // timedelta(microseconds=1)


def _fits(v, t):
    if t == COUNT:
        return v is None or (type(v) is int and v >= 0)
    if t == INT:
        return type(v) is int
    if t == TS:
        if not isinstance(v, str):
            return False
        try:
            instant(v)
        except ValueError:
            return False
        return True
    if t == STRS:
        return isinstance(v, list) and all(isinstance(x, str) for x in v)
    if t is float:
        return type(v) in (int, float)
    if t is bool:
        return type(v) is bool
    return isinstance(v, t)


def checked(table, row):
    """`row`, every field of it the type `SCHEMA[table]` names; else a ValueError
    naming the field. Every row the collector emits, and the parser state its
    rows are built from, is made through this, so nothing past the collector
    meets a field of the wrong type."""
    schema = SCHEMA[table]
    for k, v in row.items():
        t = schema.get(k)
        if t is None:
            raise ValueError(f"{table}: unexpected field {k}")
        if not _fits(v, t):
            raise ValueError(f"{table}: {k} is {type(v).__name__} {str(v)[:40]}")
    return row


def kept(rows, table, row, source):
    """Append `checked(table, row)` to `rows`, or a failure row naming `source`."""
    try:
        rows.append(checked(table, row))
    except ValueError as ex:
        rows.append({"table": "failure", "file": source, "line": None, "why": str(ex)[:200]})


def _claude_usage(u):
    cc = u.get("cache_creation") or {}
    cw = u.get("cache_creation_input_tokens")
    cw5 = cc.get("ephemeral_5m_input_tokens")
    cw1 = cc.get("ephemeral_1h_input_tokens")
    if cw is not None and cw5 is None and cw1 is None:
        # Older rows carry only the cache-write total, no 5m/1h split.
        cw5 = cw1 = None
    return {
        "inp": u.get("input_tokens"),
        "cr": u.get("cache_read_input_tokens"),
        "cw": cw,
        "cw5": cw5,
        "cw1h": cw1,
        "out": u.get("output_tokens"),
    }


def _text_of(content):
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "".join(b.get("text", "") for b in content
                       if isinstance(b, dict) and b.get("type") == "text")
    return ""


def read_record(text, path, line, failures, table=None):
    """The JSON object `text` holds, or None with a failure row naming `path` and
    `line` appended to `failures`: every record any parser here reads goes
    through this, so nothing unreadable becomes a data row."""
    try:
        o = json.loads(text)
    except ValueError:
        why = "json"
    else:
        if isinstance(o, dict):
            return o
        why = "json: not an object"
    f = {"file": path, "line": line, "why": why}
    failures.append({"table": table, **f} if table else f)
    return None


def each_record(f, path, failures, handle, state, state_table):
    """Every nonblank line of `f`, each read by `read_record` and then handed to
    `handle(line_no, record, st)`, which returns that record's (responses,
    events) and may change `st`, a copy of the parser `state`. A line that does
    not parse, or whose record `handle` cannot read — a nested field of the
    wrong shape or type included — becomes a failure row naming the file and
    line, leaves every other record's rows standing, and changes no state: the
    copy replaces `state` only once the record's rows are built and the copy is
    `checked` as `state_table`. Nothing is skipped before it is parsed. Returns
    (responses, events)."""
    responses, events = [], []
    for ord_, line in enumerate(f):
        if not line.strip():
            continue
        o = read_record(line, path, ord_, failures)
        if o is None:
            continue
        st = dict(state)  # the state holds only scalars, so a shallow copy is whole
        try:
            rs, es = handle(ord_, o, st)
            checked(state_table, st)
        except Exception as ex:  # one record's shape must not cost the file
            failures.append({"file": path, "line": ord_, "why": f"record: {type(ex).__name__}: {ex}"[:200]})
            continue
        state.update(st)
        responses.extend(rs)
        events.extend(es)
    return responses, events


def _result_chars(content):
    """Characters of a tool result's text as the model reads it (not its JSON escaping)."""
    if isinstance(content, str):
        return len(content)
    if isinstance(content, list):
        n = 0
        for b in content:
            if isinstance(b, dict):
                if b.get("type") == "text":
                    n += len(b.get("text") or "")
                elif b.get("type") == "image":
                    n += 0  # images are not text; their tokens are not estimable from characters
                else:
                    n += len(json.dumps(b))
        return n
    return len(json.dumps(content)) if content is not None else 0


def parse_claude_jsonl(path, source, keys):
    """A Claude transcript or a stream-json log: both are JSON lines whose
    assistant records carry message.id and message.usage."""
    failures = []
    st = {"launch": -1, "first_parent": "unseen"}
    try:
        f = open(path, "r", encoding="utf-8", errors="replace")
    except OSError as e:
        return [], [], [{"file": path, "line": None, "why": f"open: {e}"}]

    def handle(ord_, o, st):
        rs, es = [], []
        t = o.get("type")
        if st["first_parent"] == "unseen" and t in ("user", "assistant"):
            st["first_parent"] = o.get("parentUuid")
        if t == "system" and o.get("subtype") == "init":
            st["launch"] += 1
            es.append(checked("event", {"file": path, "ord": ord_, "kind": "init",
                                        "sid": o.get("session_id"), "cwd": o.get("cwd"),
                                        "model": o.get("model"), "launch": st["launch"]}))
            return rs, es
        launch = st["launch"]
        if t == "result":
            u = o.get("usage") or {}
            es.append(checked("event", {"file": path, "ord": ord_, "kind": "result",
                                        "sid": o.get("session_id"), "launch": launch,
                                        "out": u.get("output_tokens"),
                                        "subtype": o.get("subtype")}))
            return rs, es
        msg = o.get("message") if isinstance(o.get("message"), dict) else None
        sidechain = bool(o.get("isSidechain")) or bool(o.get("parent_tool_use_id"))
        sid = o.get("sessionId") or o.get("session_id")
        if t == "assistant" and msg and msg.get("usage") and msg.get("id"):
            if msg.get("model") == "<synthetic>":
                return rs, es
            row = {"mid": msg["id"], "ts": o.get("timestamp"), "model": msg.get("model"),
                   "src": source, "file": path, "ord": ord_, "sid": sid,
                   "cwd": o.get("cwd"), "sidechain": sidechain, "launch": launch,
                   # The subagent conversation it belongs to: a stream names
                   # the spawning call, a transcript the agent's id.
                   "agent": o.get("parent_tool_use_id") or o.get("agentId"),
                   "entrypoint": o.get("entrypoint")}
            row.update(_claude_usage(msg["usage"]))
            row.update(keys)
            row["file_start"] = "unknown"  # set from the file's first record once all are read
            rs.append(checked("response", row))
            for b in msg.get("content") or []:
                if isinstance(b, dict) and b.get("type") == "tool_use":
                    inp = b.get("input") if isinstance(b.get("input"), dict) else {}
                    es.append(checked("event", {
                        "file": path, "ord": ord_, "kind": "tool_call",
                        "name": b.get("name"), "tool_use_id": b.get("id"),
                        "skill": inp.get("skill") if b.get("name") == "Skill" else None,
                        "path": inp.get("file_path") if b.get("name") == "Read" else None,
                        "subagent_type": inp.get("subagent_type"),
                        "sidechain": sidechain, "mid": msg["id"], "ts": o.get("timestamp")}))
            return rs, es
        if t == "user" and msg:
            c = msg.get("content")
            if isinstance(c, list) and any(isinstance(b, dict) and b.get("type") == "tool_result" for b in c):
                for b in c:
                    if isinstance(b, dict) and b.get("type") == "tool_result":
                        es.append(checked("event", {"file": path, "ord": ord_, "kind": "tool_result",
                                                    "tool_use_id": b.get("tool_use_id"),
                                                    "chars": _result_chars(b.get("content")),
                                                    "sidechain": sidechain}))
                return rs, es
            text = _text_of(c)
            # Injected text, not a person's prompt: a transcript marks it isMeta,
            # a stream log isSynthetic (a skill's body, for one).
            if o.get("isMeta") or o.get("isSynthetic") or o.get("isCompactSummary"):
                kind = "meta_prompt"
            else:
                kind = "prompt"
            es.append(checked("event", {"file": path, "ord": ord_, "kind": kind,
                                        "head": text[:200], "chars": len(text),
                                        "sidechain": sidechain, "ts": o.get("timestamp")}))
        return rs, es

    with f:
        responses, events = each_record(f, path, failures, handle, st, "claude_state")
    first_parent = st["first_parent"]
    for r in responses:
        # The file's own start: no parent is a fresh conversation, a parent is one
        # carried over from before the file, and no message at all shows neither.
        # Only a transcript records parents; a stream log's lines carry none.
        r["file_start"] = ("unknown" if first_parent == "unseen" or source != "transcript"
                           else "fresh" if first_parent is None else "carried")
    return responses, events, failures


def parse_codex_log(path, keys):
    """A codex reviewer log: human-readable; per launch, a header naming its
    session id and a final rounded 'tokens used' total. One info per launch, in
    order, each with its ordinal; a launch's total is the last one before the next
    launch's header."""
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            text = f.read()
    except OSError as e:
        return [], [{"file": path, "line": None, "why": f"open: {e}"}]
    sids = list(CODEX_SID.finditer(text)) or [None]
    infos = []
    for n, sid in enumerate(sids):
        start = sid.start() if sid else 0
        end = sids[n + 1].start() if n + 1 < len(sids) else len(text)
        # The launch's header block precedes its session id line.
        models = list(CODEX_MODEL.finditer(text, sids[n - 1].end() if n else 0, start if sid else end))
        totals = CODEX_TOTAL.findall(text, start, end)
        info = {"file": path, "launch": n, "key": path if n == 0 else f"{path}#{n}",
                "codex_sid": sid.group(1) if sid else None,
                "model": models[-1].group(1) if models else None,
                "rounded_total": int(totals[-1].replace(",", "")) if totals else None}
        info.update(keys)
        infos.append(checked("codex_log", info))
    return infos, []


def parse_codex_rollout(path):
    """A codex rollout: per-response usage in token_usage_record rows (newer
    CLIs) or, failing those, deltas of token_count's running total."""
    failures = []
    st = {"sid": None, "cwd": None, "model": None, "last_total": None, "have_records": False}
    try:
        f = open(path, "r", encoding="utf-8", errors="replace")
    except OSError as e:
        return [], [], [{"file": path, "line": None, "why": f"open: {e}"}], None

    # A token_count fallback row and a task start come back among the record's
    # rows, marked, so they too stand only when the record is read whole.
    def handle(ord_, o, st):
        rs, es = [], []
        t = o.get("type")
        p = o.get("payload") or {}
        if t == "session_meta":
            st["sid"] = p.get("session_id") or p.get("id")
            st["cwd"] = p.get("cwd")
        elif t == "turn_context":
            st["model"] = p.get("model") or st["model"]
        elif t == "event_msg" and p.get("type") == "task_started":
            es.append({"kind": TASK_START, "ord": ord_})
        elif t == "token_usage_record":
            u = p.get("usage") or {}
            rs.append(_codex_row(path, ord_, o.get("timestamp"), st["sid"], st["cwd"], st["model"],
                                 p.get("response_id") or f"{path}#{ord_}", u))
            st["have_records"] = True
        elif t == "event_msg" and p.get("type") == "token_count":
            info = p.get("info") or {}
            tot = (info.get("total_token_usage") or {})
            tt = tot.get("total_tokens")
            if tt is not None and tt != st["last_total"]:
                last = info.get("last_token_usage") or {}
                # Built now, so a malformed count fails on its own line.
                row = _codex_row(path, ord_, o.get("timestamp"), st["sid"], st["cwd"],
                                 st["model"], f"{path}#{ord_}", last)
                rs.append({**row, FALLBACK: True})
                st["last_total"] = tt
        elif t == "response_item" and p.get("type") in ("function_call", "custom_tool_call"):
            es.append(checked("event", {"file": path, "ord": ord_, "kind": "tool_call",
                                        "name": p.get("name"), "tool_use_id": p.get("call_id"),
                                        "sidechain": False, "ts": o.get("timestamp")}))
        elif t == "response_item" and p.get("type") in ("function_call_output", "custom_tool_call_output"):
            es.append(checked("event", {"file": path, "ord": ord_, "kind": "tool_result",
                                        "tool_use_id": p.get("call_id"),
                                        "chars": _codex_output_chars(p.get("output")),
                                        "sidechain": False}))
        return rs, es

    with f:
        rows, marks = each_record(f, path, failures, handle, st, "rollout_state")
    tasks = [e["ord"] for e in marks if e["kind"] == TASK_START]
    events = [e for e in marks if e["kind"] != TASK_START]
    responses = [r for r in rows if not r.get(FALLBACK)]
    if not st["have_records"]:
        responses.extend({k: v for k, v in r.items() if k != FALLBACK}
                         for r in rows if r.get(FALLBACK))
    sid, cwd, model = st["sid"], st["cwd"], st["model"]
    # A codex response's usage record follows the items it emitted, so a call
    # belongs to the first response recorded after it in the rollout.
    # Each task_started opens a turn of the session; a resumed launch opens one.
    for r in responses:
        r["task"] = max(0, bisect.bisect_right(tasks, r["ord"]) - 1)
    by_ord = sorted((r["ord"], r["mid"]) for r in responses)
    ords = [o for o, _ in by_ord]
    for e in events:
        if e["kind"] == "tool_call":
            i = bisect.bisect_right(ords, e["ord"])
            e["mid"] = by_ord[i][1] if i < len(by_ord) else None
    for r in responses:
        r["sid"] = sid
        r["cwd"] = cwd
        r["model"] = r["model"] or model
    return responses, events, failures, {"rollout": path, "sid": sid, "cwd": cwd, "tasks": len(tasks)}


def _codex_output_chars(output):
    """Characters of a codex tool output's text: a string, or input_text blocks."""
    if isinstance(output, list):
        return sum(len(b.get("text") or "") if isinstance(b, dict) and "text" in b
                   else len(json.dumps(b)) for b in output)
    return _result_chars(output)


TASK_START = "task_start"   # a rollout's task boundary, among its parser's marks only
FALLBACK = "_fallback"      # a rollout's token_count row, kept only without usage records


def _codex_row(path, ord_, ts, sid, cwd, model, mid, u):
    cw = u.get("cache_write_input_tokens")  # absent on older CLIs: unknown
    row = checked("response", {
        "mid": mid, "ts": ts, "model": model, "src": "codex-rollout", "file": path,
        "ord": ord_, "sid": sid, "cwd": cwd, "sidechain": False, "launch": 0,
        "inp": u.get("input_tokens"), "cr": u.get("cached_input_tokens"), "cw": cw,
        "cw5": None, "cw1h": None, "out": u.get("output_tokens"), "file_start": "unknown"})
    # OpenAI counts cached tokens inside input_tokens; split them out, from the
    # counts just checked, so 'inp' means uncached input in every source.
    if row["inp"] is not None:
        row["inp"] -= (row["cr"] or 0) + (cw or 0)
    return row


# ---------------------------------------------------------------- work items

def work_item(item):
    kind, path, keys = item
    try:
        if kind == "transcript":
            r, e, f = parse_claude_jsonl(path, "transcript", keys)
            return r, e, f, None, None
        if kind == "turn-stream":
            r, e, f = parse_claude_jsonl(path, "turn-stream", keys)
            return r, e, f, None, None
        if kind == "run-log":
            with open(path, "rb") as fh:
                head = fh.read(64)
            if not head.strip():
                return [], [], [{"file": path, "line": None, "why": "empty log"}], None, None
            if head.lstrip().startswith(b"{"):
                r, e, f = parse_claude_jsonl(path, "run-stream", keys)
                return r, e, f, None, None
            infos, f = parse_codex_log(path, keys)
            return [], [], f, infos, None
        if kind == "rollout":
            r, e, f, meta = parse_codex_rollout(path)
            return r, e, f, None, meta
    except Exception as ex:  # a parser bug must not lose the file silently
        return [], [], [{"file": path, "line": None, "why": f"{type(ex).__name__}: {ex}"}], None, None
    return [], [], [], None, None


def list_items():
    items = []
    for p in sorted(glob.glob(f"{CLAUDE_PROJECTS}/*/*.jsonl")):
        items.append(("transcript", p, {"subagent_of": None}))
    for p in sorted(glob.glob(f"{CLAUDE_PROJECTS}/*/*/subagents/*.jsonl")):
        parent = os.path.basename(os.path.dirname(os.path.dirname(p)))
        items.append(("transcript", p, {"subagent_of": parent}))
    for p in sorted(glob.glob(f"{CORE_TURNS}/*/*/run-*/out")):
        run_dir = os.path.dirname(p)
        turn_dir = os.path.dirname(run_dir)
        items.append(("turn-stream", p, {"turn_dir": turn_dir,
                                         "turn_run": int(os.path.basename(run_dir)[4:])}))
    for p in sorted(glob.glob(f"{NIDO_RUNS}/*/*.log")):
        if p.endswith(".err.log"):
            continue
        items.append(("run-log", p, {"run_dir": os.path.dirname(p)}))
    for p in sorted(glob.glob(f"{CODEX_SESSIONS}/**/rollout-*.jsonl", recursive=True)):
        items.append(("rollout", p, {}))
    # Largest first, so the pool's tail is short.
    items.sort(key=lambda it: -_size(it[1]))
    return items


def _mtime(p):
    try:
        return os.path.getmtime(p)
    except OSError:
        return 0


def _size(p):
    try:
        return os.path.getsize(p)
    except OSError:
        return 0


# ---------------------------------------------------------------- join keys

def read_text(p):
    try:
        with open(p, "r", encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return None


def join_keys(out, until):
    rows = []
    edn_raw = []   # EDN records ledger_export.clj reads with Clojure's reader
    # Turn directories: key, turn id, claude-session-id, each run's launch time.
    for td in sorted(glob.glob(f"{CORE_TURNS}/*/*")):
        if not os.path.isdir(td):
            continue
        key = os.path.basename(os.path.dirname(td))
        sid = (read_text(os.path.join(td, "claude-session-id")) or "").strip() or None
        runs = []
        for rd in sorted(glob.glob(f"{td}/run-*")):
            launched = (read_text(os.path.join(rd, "launched")) or "").strip()
            ended = (read_text(os.path.join(rd, "ended-by")) or "").strip()
            runs.append({"n": int(os.path.basename(rd)[4:]),
                         "launched_ms": int(launched) if launched.isdigit() else None,
                         "ended_by": ended or None})
        kept(rows, "turn_dir", {"table": "turn_dir", "turn_dir": td,
                                "key": key.replace("%2F", "/").replace("%3A", ":"),
                                "turn": os.path.basename(td).replace("+", " "),
                                "claude_session_id": sid, "runs": runs}, td)
    # run.edn / report.json / prompt files under ~/.nido/runs.
    for rd in sorted(glob.glob(f"{NIDO_RUNS}/*")):
        if not os.path.isdir(rd):
            continue
        run_id = os.path.basename(rd)
        edn = read_text(os.path.join(rd, "run.edn"))
        if edn is not None:
            edn_raw.append({"run_edn": True, "run_dir": rd, "run_id": run_id, "content": edn})
        rep = read_text(os.path.join(rd, "report.json"))
        j = read_record(rep, os.path.join(rd, "report.json"), None, rows, table="failure") if rep is not None else None
        if j is not None:
            tgt = j.get("target") if isinstance(j.get("target"), dict) else {}
            summ = j.get("summary") if isinstance(j.get("summary"), dict) else {}
            rev = j.get("review-entry") if isinstance(j.get("review-entry"), dict) else {}
            kept(rows, "report_json", {"table": "report_json", "run_dir": rd, "run_id": run_id,
                                       "cwd": tgt.get("cwd"), "started_at": j.get("started-at"),
                                       "ended_at": j.get("ended-at"), "status": j.get("status"),
                                       "rounds": summ.get("rounds"),
                                       "review_entry_ws": rev.get("ws-id")},
                 os.path.join(rd, "report.json"))
        for pf in sorted(glob.glob(f"{rd}/*-prompt.txt")):
            kept(rows, "prompt_file", {"table": "prompt_file", "run_dir": rd,
                                       "file": os.path.basename(pf),
                                       "chars": _size(pf), "mtime": os.path.getmtime(pf)}, pf)
        for lf in sorted(glob.glob(f"{rd}/*.log")):
            if not lf.endswith(".err.log"):
                kept(rows, "log_file", {"table": "log_file", "run_dir": rd,
                                        "file": os.path.basename(lf),
                                        "mtime": os.path.getmtime(lf)}, lf)
    # The core store: units and turns, read-only.
    db = sqlite3.connect(f"file:{CORE_DB}?mode=ro", uri=True)
    for ws, uid, status in db.execute("select ws, id, status from units"):
        kept(rows, "unit", {"table": "unit", "ws": ws, "unit": uid, "status": status},
             f"core.db units {ws}")
    for ws, tid, unit, status in db.execute("select ws, id, unit, status from turns"):
        kept(rows, "turn", {"table": "turn", "ws": ws, "turn": tid, "unit": unit, "status": status},
             f"core.db turns {ws}")
    # Entry times, amenders' stamps and unit cwds live in the core's event log,
    # not in the entries. The LIKE only picks the events; their fields are read
    # by ledger_export.clj.
    for ws, data in db.execute("select ws, data from events where data like '{:event :entry-appended%' "
                               "or data like '{:event :provision-recorded%' "
                               "or data like '{:event :run-started%'"):
        edn_raw.append({"event": True, "ws": ws, "content": data})
    # Each project's triggers, for the skill a run's trigger fires.
    for tf in sorted(glob.glob(f"{NIDO_PROJECTS}/*/triggers.edn")):
        text = read_text(tf)
        if text is not None:
            edn_raw.append({"triggers": True, "file": tf,
                            "project": os.path.basename(os.path.dirname(tf)), "content": text})
    # The ledger: EDN, so it is read by Clojure's reader (ledger_export.clj).
    tmp = os.path.join(out, "ledger-raw.jsonl")
    with open(tmp, "w") as f:
        for r in edn_raw:
            f.write(json.dumps(r) + "\n")
        for ws, seq, content in db.execute("select ws, seq, content from entries"):
            f.write(json.dumps({"ws": ws, "seq": seq, "content": content}) + "\n")
        for proj, ws, file, content in db.execute("select project, ws, file, content from legacy_entries"):
            f.write(json.dumps({"ws": f"{proj}/{ws}", "file": file, "content": content}) + "\n")
        for ws, project, data in db.execute("select ws, project, data from summaries"):
            f.write(json.dumps({"ws": ws, "summary": True, "content": data}) + "\n")
    db.close()
    res = subprocess.run(["bb", os.path.join(HERE, "ledger_export.clj"), tmp],
                         capture_output=True, text=True)
    if res.returncode != 0:
        sys.exit(f"ledger_export failed: {res.stderr[-2000:]}")
    for line in res.stdout.splitlines():
        if line.strip():
            r = json.loads(line)
            if r.get("table") == "failure":
                rows.append(r)
            else:
                kept(rows, r.get("table"), r, f"ledger_export.clj {r.get('table')} {r.get('ws')}")
    os.remove(tmp)
    return rows


# ---------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--until", default=None, help="drop responses at or after this ISO time")
    ap.add_argument("--jobs", type=int, default=max(1, (os.cpu_count() or 2) // 2))
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    items = list_items()
    print(f"collect: {len(items)} source files", file=sys.stderr)
    copies = {}      # mid -> merged response
    by_mid = {}      # mid -> every copy read, merged once all are in
    codex_logs = []
    rollouts = {}
    failures = []
    ev_f = open(os.path.join(a.out, "events.jsonl.tmp"), "w")
    n = 0
    with Pool(a.jobs, maxtasksperchild=200) as pool:
        for r, e, f, codex, meta in pool.imap_unordered(work_item, items, chunksize=4):
            n += 1
            if n % 1000 == 0:
                print(f"collect: {n}/{len(items)}", file=sys.stderr)
            for row in r:
                by_mid.setdefault(row["mid"], []).append(row)
            for ev in e:
                ev_f.write(json.dumps(ev, separators=(",", ":")) + "\n")
            failures.extend(f)
            if codex:
                codex_logs.extend(codex)
            if meta and meta.get("sid"):
                rollouts[meta["sid"]] = meta
    ev_f.close()
    # Merge each response's copies in one total order — source rank, then file,
    # then position — so the kept copy, and the session, agent and launch that
    # travel with it, never depend on which worker finished first.
    stream_launches = {}   # mid -> every (file, launch) a stream copy of it sits in
    for mid in sorted(by_mid):
        for row in sorted(by_mid[mid], key=lambda r: (SRC_RANK[r["src"]], r["file"], r["ord"])):
            merge_copy(copies, row)
        stream_launches[mid] = {(r["file"], r["launch"]) for r in by_mid[mid]
                                if r["src"] in ("run-stream", "turn-stream")}
    del by_mid
    # A merged response no copy dates is a failure row, not a response. Its
    # launch loses its result total, as a cut response's does below: the total
    # covers it, and spread over the rest it would count its output after all.
    # A transcript-only one cannot be placed in a launch without its time, so
    # every stream launch of its session loses it.
    # `dropped` names each launch whose result total goes, and why.
    dropped = {}
    undated_sids = set()
    for mid in sorted(copies):
        why = undated("response", copies[mid])
        if not why:
            continue
        r = copies.pop(mid)
        failures.append({"file": r["file"], "line": r["ord"], "why": why})
        sl = stream_launches.pop(mid)
        for l in sl:
            dropped.setdefault(l, "undated response")
        if not sl and r.get("sid"):
            undated_sids.add(r["sid"])
    for mid, sl in stream_launches.items():
        if copies[mid].get("sid") in undated_sids:
            for l in sl:
                dropped.setdefault(l, "undated transcript-only response")
    # The cutoff reads the merged response, whose timestamp any copy may carry:
    # a stream copy without one must not outlive its transcript copy's exclusion.
    # A launch that loses a response to it loses its result total too: that
    # total covers the cut responses, and whatever is derived from it would
    # count their output after all.
    # A response only its transcript holds belongs to the stream launch of its
    # session that began last before it, as the attributor reads it.
    if a.until:
        until_i = instant(a.until)
        cut = {mid for mid, r in copies.items() if instant(r["ts"]) >= until_i}
        began = collections.defaultdict(dict)   # sid -> stream launch -> its first time
        for mid, sl in stream_launches.items():
            r = copies[mid]
            for l in sl:
                if r.get("sid") and (l not in began[r["sid"]] or instant(r["ts"]) < began[r["sid"]][l]):
                    began[r["sid"]][l] = instant(r["ts"])
        for mid in sorted(cut):
            r = copies.pop(mid)
            if stream_launches[mid]:
                for l in stream_launches[mid]:
                    dropped.setdefault(l, "cut response")
            elif r.get("sid"):
                before = [(t, l) for l, t in began[r["sid"]].items() if t <= instant(r["ts"])]
                if before:
                    dropped.setdefault(max(before)[1], "cut transcript-only response")
    del stream_launches

    # Codex logs: per-call rows come from the rollout their header names; only
    # where none survives is the rounded footer kept, as an aggregate estimate.
    totals = []
    until_s = None
    if a.until:
        until_s = instant(a.until) / 1e6
    for c in sorted(codex_logs, key=lambda c: (c["file"], c["launch"])):
        sid = c["codex_sid"]
        if sid and sid in rollouts:
            # Hand the log's attribution keys to the rollout's rows.
            c["rollout"] = rollouts[sid]["rollout"]
            c["rollout_tasks"] = rollouts[sid]["tasks"]
            totals.append(checked("total", {**c, "kind": "rollout-link"}))
        elif until_s and _mtime(c["file"]) >= until_s:
            # The cutoff bounds each row by what dates it: a link's rollout rows
            # carry their own timestamps, a footer only its log's last write.
            continue  # written after the window closed
        elif c["rounded_total"] is not None:
            totals.append(checked("total", {**c, "kind": "aggregate",
                                            "tokens": c["rounded_total"],
                                            "inp": None, "cr": None, "cw": None, "out": None,
                                            "label": "estimate: codex log footer, rounded total"}))
        else:
            failures.append({"file": c["file"], "line": None,
                             "why": "codex log with neither a surviving rollout nor a readable total"})

    with open(os.path.join(a.out, "responses.jsonl"), "w") as f:
        for mid in sorted(copies):
            f.write(json.dumps(copies[mid], separators=(",", ":")) + "\n")
    with open(os.path.join(a.out, "dropped.jsonl"), "w") as f:
        for (fp, launch), why in sorted(dropped.items()):
            f.write(json.dumps({"file": fp, "launch": launch, "why": why}, separators=(",", ":")) + "\n")
    with open(os.path.join(a.out, "totals.jsonl"), "w") as f:
        for t in totals:
            f.write(json.dumps(t, separators=(",", ":")) + "\n")
    # Events sorted by file then order, so the attributor reads them in file order.
    with open(os.path.join(a.out, "events.jsonl.tmp")) as f:
        evs = [json.loads(l) for l in f]
    evs = [e for e in evs if not (e["kind"] == "result" and (e["file"], e["launch"]) in dropped)]
    kept_evs = []
    for e in evs:
        why = undated("event", e) if e["kind"] in DATED_EVENTS else None
        if why:
            failures.append({"file": e["file"], "line": e["ord"], "why": why})
        else:
            kept_evs.append(e)
    evs = kept_evs
    evs.sort(key=lambda e: (e["file"], e["ord"], e["kind"]))
    with open(os.path.join(a.out, "events.jsonl"), "w") as f:
        for e in evs:
            f.write(json.dumps(e, separators=(",", ":")) + "\n")
    os.remove(os.path.join(a.out, "events.jsonl.tmp"))
    del evs

    jk = join_keys(a.out, a.until)
    with open(os.path.join(a.out, "joinkeys.jsonl"), "w") as f:
        for r in jk:
            if r.get("table") == "failure":
                failures.append(r)
                continue
            f.write(json.dumps(r, separators=(",", ":"), sort_keys=True) + "\n")
    with open(os.path.join(a.out, "failures.jsonl"), "w") as f:
        for r in sorted(failures, key=lambda r: (r["file"], r.get("line") or -1)):
            f.write(json.dumps(r, separators=(",", ":")) + "\n")
    print(f"collect: {len(copies)} responses, {len(totals)} codex log rows, "
          f"{len(failures)} failures", file=sys.stderr)


SRC_RANK = {"run-stream": 0, "turn-stream": 1, "transcript": 2, "codex-rollout": 3}
CATS = ("inp", "cr", "cw", "cw5", "cw1h", "out")


def merge_copy(copies, row):
    """Each response counts once. Its attribution keys come from the copy whose
    path carries them (run dir, then turn dir, then transcript); its token counts
    are the largest any copy shows, because a stream copy records usage at its
    first content block and under-reports output that the transcript completes."""
    mid = row["mid"]
    prev = copies.get(mid)
    if prev is None:
        row["copies"] = [row["src"]]
        row["files"] = [row["file"]]
        if row["src"] == "transcript":
            row["transcript"] = row["file"]
            row["transcript_ord"] = row["ord"]
        copies[mid] = row
        return
    prev["copies"] = sorted(set(prev["copies"]) | {row["src"]})
    if row["file"] not in prev["files"]:
        prev["files"] = sorted(set(prev["files"]) | {row["file"]})
    for c in CATS:
        a, b = prev.get(c), row.get(c)
        if b is not None and (a is None or b > a):
            prev[c] = b
    for k in ("ts", "model", "turn_dir", "turn_run", "run_dir", "subagent_of", "cwd", "sid", "entrypoint"):
        if prev.get(k) is None and row.get(k) is not None:
            prev[k] = row[k]
    prev["sidechain"] = prev.get("sidechain") or row.get("sidechain")
    if SRC_RANK[row["src"]] < SRC_RANK[prev["src"]]:
        for k in ("src", "file", "ord", "launch", "agent", "turn_dir", "turn_run", "run_dir"):
            if row.get(k) is not None or k in ("src", "file", "ord", "launch", "agent"):
                prev[k] = row.get(k)
    if row["src"] == "transcript" and prev.get("transcript") is None:
        prev["transcript"] = row["file"]
        prev["transcript_ord"] = row["ord"]
        prev["file_start"] = row.get("file_start")
        prev["subagent_of"] = prev.get("subagent_of") or row.get("subagent_of")
    # Keep the identical message id's position in every file it was read from,
    # so its events in either file can be read against it.


if __name__ == "__main__":
    main()
