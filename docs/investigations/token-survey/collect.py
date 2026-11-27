#!/usr/bin/env python3
"""Stage 1 of the token survey: the collector.

Reads, and only reads, the stores nido's launches write into and parses them into
five flat tables under the data directory. Untrusted shape is parsed here and
nowhere else; the attributor and the reporter read only these tables.

  responses.jsonl   one row per model response, deduplicated by message id
  events.jsonl      prompts, tool calls, tool results, launch inits and review
                    prompt files, per source file in file order
  joinkeys.jsonl    the keys nido wrote BESIDE the logs: turn dirs, run.edn,
                    report.json, the ledger (via ledger_export.clj), units
  totals.jsonl      aggregate-only observations (a codex log's rounded total)
  failures.jsonl    every file or line the collector could not read

Token categories a source does not carry are null (unknown), never zero.

usage: collect.py --out DIR [--until ISO8601]
"""
import argparse
import bisect
import glob
import json
import os
import re
import sqlite3
import subprocess
import sys
from multiprocessing import Pool

HOME = os.path.expanduser("~")
CLAUDE_PROJECTS = f"{HOME}/.claude/projects"
NIDO_RUNS = f"{HOME}/.nido/runs"
CORE_TURNS = f"{HOME}/.nido/core/turns"
CORE_DB = f"{HOME}/.nido/core/core.db"
CODEX_SESSIONS = f"{HOME}/.codex/sessions"
HERE = os.path.dirname(os.path.abspath(__file__))

TOOL_USE_ID = re.compile(r'"tool_use_id"\s*:\s*"([^"]+)"')
CODEX_SID = re.compile(r"^session id:\s*(\S+)", re.M)
CODEX_MODEL = re.compile(r"^model:\s*(\S+)", re.M)
CODEX_WORKDIR = re.compile(r"^workdir:\s*(\S+)", re.M)
CODEX_TOTAL = re.compile(r"^tokens used\s*\n\s*([\d,]+)", re.M)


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
    responses, events, failures = [], [], []
    launch = -1
    first_parent = "unseen"
    try:
        f = open(path, "r", encoding="utf-8", errors="replace")
    except OSError as e:
        return [], [], [{"file": path, "line": None, "why": f"open: {e}"}]
    with f:
        for ord_, line in enumerate(f):
            if not line.strip():
                continue
            try:
                o = json.loads(line)
            except ValueError:
                failures.append({"file": path, "line": ord_, "why": "json"})
                continue
            if not isinstance(o, dict):
                continue
            t = o.get("type")
            if first_parent == "unseen" and t in ("user", "assistant"):
                first_parent = o.get("parentUuid")
            if t == "system" and o.get("subtype") == "init":
                launch += 1
                events.append({"file": path, "ord": ord_, "kind": "init",
                               "sid": o.get("session_id"), "cwd": o.get("cwd"),
                               "model": o.get("model"), "launch": launch})
                continue
            if t == "result":
                u = o.get("usage") or {}
                events.append({"file": path, "ord": ord_, "kind": "result",
                               "sid": o.get("session_id"), "launch": launch,
                               "out": u.get("output_tokens"),
                               "subtype": o.get("subtype")})
                continue
            msg = o.get("message") if isinstance(o.get("message"), dict) else None
            sidechain = bool(o.get("isSidechain")) or bool(o.get("parent_tool_use_id"))
            sid = o.get("sessionId") or o.get("session_id")
            if t == "assistant" and msg and msg.get("usage") and msg.get("id"):
                if msg.get("model") == "<synthetic>":
                    continue
                row = {"mid": msg["id"], "ts": o.get("timestamp"), "model": msg.get("model"),
                       "src": source, "file": path, "ord": ord_, "sid": sid,
                       "cwd": o.get("cwd"), "sidechain": sidechain, "launch": launch,
                       "entrypoint": o.get("entrypoint")}
                row.update(_claude_usage(msg["usage"]))
                row.update(keys)
                responses.append(row)
                for b in msg.get("content") or []:
                    if isinstance(b, dict) and b.get("type") == "tool_use":
                        inp = b.get("input") if isinstance(b.get("input"), dict) else {}
                        events.append({
                            "file": path, "ord": ord_, "kind": "tool_call",
                            "name": b.get("name"), "tool_use_id": b.get("id"),
                            "skill": inp.get("skill") if b.get("name") == "Skill" else None,
                            "path": inp.get("file_path") if b.get("name") == "Read" else None,
                            "subagent_type": inp.get("subagent_type"),
                            "sidechain": sidechain, "mid": msg["id"]})
                continue
            if t == "user" and msg:
                c = msg.get("content")
                if isinstance(c, list) and any(isinstance(b, dict) and b.get("type") == "tool_result" for b in c):
                    for b in c:
                        if isinstance(b, dict) and b.get("type") == "tool_result":
                            events.append({"file": path, "ord": ord_, "kind": "tool_result",
                                           "tool_use_id": b.get("tool_use_id"),
                                           "chars": _result_chars(b.get("content")),
                                           "sidechain": sidechain})
                    continue
                text = _text_of(c)
                if o.get("isMeta") or o.get("isCompactSummary"):
                    kind = "meta_prompt"
                else:
                    kind = "prompt"
                events.append({"file": path, "ord": ord_, "kind": kind,
                               "head": text[:200], "chars": len(text),
                               "sidechain": sidechain, "ts": o.get("timestamp")})
    for r in responses:
        # The file's own start: no parent is a fresh conversation, a parent is one
        # carried over from before the file, and no message at all shows neither.
        r["file_start"] = ("unknown" if first_parent == "unseen"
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
        infos.append(info)
    return infos, []


def parse_codex_rollout(path):
    """A codex rollout: per-response usage in token_usage_record rows (newer
    CLIs) or, failing those, deltas of token_count's running total."""
    responses, events, failures = [], [], []
    sid = cwd = model = None
    last_total = None
    have_records = False
    rows_tc = []
    tasks = []
    try:
        f = open(path, "r", encoding="utf-8", errors="replace")
    except OSError as e:
        return [], [], [{"file": path, "line": None, "why": f"open: {e}"}], None
    with f:
        for ord_, line in enumerate(f):
            if ('"token_' not in line and '"session_meta"' not in line
                    and '"turn_context"' not in line and '"function_call"' not in line
                    and '"custom_tool_call"' not in line and '"function_call_output"' not in line
                    and '"custom_tool_call_output"' not in line and '"task_started"' not in line):
                continue
            try:
                o = json.loads(line)
            except ValueError:
                failures.append({"file": path, "line": ord_, "why": "json"})
                continue
            t = o.get("type")
            p = o.get("payload") or {}
            if t == "session_meta":
                sid = p.get("session_id") or p.get("id")
                cwd = p.get("cwd")
            elif t == "turn_context":
                model = p.get("model") or model
            elif t == "event_msg" and p.get("type") == "task_started":
                tasks.append(ord_)
            elif t == "token_usage_record":
                have_records = True
                u = p.get("usage") or {}
                responses.append(_codex_row(path, ord_, o.get("timestamp"), sid, cwd, model,
                                            p.get("response_id") or f"{path}#{ord_}", u))
            elif t == "event_msg" and p.get("type") == "token_count":
                info = p.get("info") or {}
                tot = (info.get("total_token_usage") or {})
                tt = tot.get("total_tokens")
                if tt is not None and tt != last_total:
                    last = info.get("last_token_usage") or {}
                    rows_tc.append((ord_, o.get("timestamp"), last))
                    last_total = tt
            elif t == "response_item" and p.get("type") in ("function_call", "custom_tool_call"):
                events.append({"file": path, "ord": ord_, "kind": "tool_call",
                               "name": p.get("name"), "tool_use_id": p.get("call_id"),
                               "sidechain": False})
            elif t == "response_item" and p.get("type") in ("function_call_output", "custom_tool_call_output"):
                events.append({"file": path, "ord": ord_, "kind": "tool_result",
                               "tool_use_id": p.get("call_id"),
                               "chars": _codex_output_chars(p.get("output")),
                               "sidechain": False})
    if not have_records:
        for ord_, ts, u in rows_tc:
            responses.append(_codex_row(path, ord_, ts, sid, cwd, model, f"{path}#{ord_}", u))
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


def _codex_row(path, ord_, ts, sid, cwd, model, mid, u):
    inp = u.get("input_tokens")
    cached = u.get("cached_input_tokens")
    cw = u.get("cache_write_input_tokens")  # absent on older CLIs: unknown
    return {"mid": mid, "ts": ts, "model": model, "src": "codex-rollout", "file": path,
            "ord": ord_, "sid": sid, "cwd": cwd, "sidechain": False, "launch": 0,
            # OpenAI counts cached tokens inside input_tokens; split them out so
            # 'inp' means uncached input in every source.
            "inp": (inp - (cached or 0) - (cw or 0)) if inp is not None else None,
            "cr": cached, "cw": cw, "cw5": None, "cw1h": None,
            "out": u.get("output_tokens"), "file_start": "unknown"}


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


EDN_KW = lambda k: re.compile(r":" + re.escape(k) + r'\s+"([^"]*)"')


def join_keys(out, until):
    rows = []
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
        rows.append({"table": "turn_dir", "turn_dir": td,
                     "key": key.replace("%2F", "/").replace("%3A", ":"),
                     "turn": os.path.basename(td).replace("+", " "),
                     "claude_session_id": sid, "runs": runs})
    # run.edn / report.json / prompt files under ~/.nido/runs.
    for rd in sorted(glob.glob(f"{NIDO_RUNS}/*")):
        if not os.path.isdir(rd):
            continue
        run_id = os.path.basename(rd)
        edn = read_text(os.path.join(rd, "run.edn"))
        if edn is not None:
            g = lambda k: (EDN_KW(k).search(edn) or [None, None])[1]
            trig = re.search(r":trigger\s+:([\w-]+)", edn)
            skill = re.search(r":skill\s+:([\w-]+)", edn)
            proj = re.search(r":project\s+:([\w-]+)", edn)
            rows.append({"table": "run_edn", "run_dir": rd, "run_id": g("id") or run_id,
                         "claude_session_id": g("claude-session-id"),
                         "workstream_id": g("workstream-id"),
                         "trigger": trig.group(1) if trig else None,
                         "skill": skill.group(1) if skill else None,
                         "project": proj.group(1) if proj else None,
                         "fired_at": g("fired-at")})
        rep = read_text(os.path.join(rd, "report.json"))
        if rep is not None:
            try:
                j = json.loads(rep)
                tgt = j.get("target") if isinstance(j.get("target"), dict) else {}
                summ = j.get("summary") if isinstance(j.get("summary"), dict) else {}
                rev = j.get("review-entry") if isinstance(j.get("review-entry"), dict) else {}
                rows.append({"table": "report_json", "run_dir": rd, "run_id": run_id,
                             "cwd": tgt.get("cwd"), "started_at": j.get("started-at"),
                             "ended_at": j.get("ended-at"), "status": j.get("status"),
                             "rounds": summ.get("rounds"), "review_entry_ws": rev.get("ws-id")})
            except ValueError:
                rows.append({"table": "failure", "file": os.path.join(rd, "report.json"), "why": "json"})
        for pf in sorted(glob.glob(f"{rd}/*-prompt.txt")):
            rows.append({"table": "prompt_file", "run_dir": rd, "file": os.path.basename(pf),
                         "chars": _size(pf), "mtime": os.path.getmtime(pf)})
        for lf in sorted(glob.glob(f"{rd}/*.log")):
            if not lf.endswith(".err.log"):
                rows.append({"table": "log_file", "run_dir": rd, "file": os.path.basename(lf),
                             "mtime": os.path.getmtime(lf)})
    # The core store: units and turns, read-only.
    db = sqlite3.connect(f"file:{CORE_DB}?mode=ro", uri=True)
    for ws, uid, status in db.execute("select ws, id, status from units"):
        rows.append({"table": "unit", "ws": ws, "unit": uid, "status": status})
    for ws, tid, unit, status in db.execute("select ws, id, unit, status from turns"):
        rows.append({"table": "turn", "ws": ws, "turn": tid, "unit": unit, "status": status})
    # Entry times and unit cwds live in the core's event log, not in the entries.
    for ws, data in db.execute("select ws, data from events where data like '{:event :entry-appended%' "
                               "or data like '{:event :provision-recorded%'"):
        head = data.split(":content", 1)[0]
        if head.startswith("{:event :entry-appended"):
            at = re.search(r':at "([^"]+)"', head)
            seq = re.search(r":seq (\d+)", head)
            if at and seq:
                rows.append({"table": "entry_at", "ws": ws, "seq": int(seq.group(1)), "at": at.group(1)})
        else:
            cwd = re.search(r':cwd "([^"]+)"', head)
            unit = re.search(r':unit "([^"]+)"', head)
            if cwd and unit:
                rows.append({"table": "unit_cwd", "ws": ws, "unit": unit.group(1), "cwd": cwd.group(1)})
    # Session homes: the briefing nido writes there names the workstream the
    # session was last brought up for — the only key a pre-core session has.
    for home in sorted(glob.glob(f"{HOME}/.nido/sessions/*/*")):
        brief = read_text(os.path.join(home, "CLAUDE.md")) or ""
        wt = os.path.join(home, "worktree")
        rows.append({"table": "session_home", "home": home,
                     "project": os.path.basename(os.path.dirname(home)),
                     "session": os.path.basename(home),
                     "worktree": os.path.realpath(wt) if os.path.islink(wt) else None,
                     "ws_ids": sorted(set(re.findall(r"ws-\d{8}-[0-9a-f]{6}", brief)))})
    # The ledger: EDN, so it is read by Clojure's reader (ledger_export.clj).
    tmp = os.path.join(out, "ledger-raw.jsonl")
    with open(tmp, "w") as f:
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
            rows.append(json.loads(line))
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
                if a.until and row.get("ts") and row["ts"] >= a.until:
                    continue
                merge_copy(copies, row)
            for ev in e:
                ev_f.write(json.dumps(ev, separators=(",", ":")) + "\n")
            failures.extend(f)
            if codex:
                codex_logs.extend(codex)
            if meta and meta.get("sid"):
                rollouts[meta["sid"]] = meta
    ev_f.close()

    # Codex logs: per-call rows come from the rollout their header names; only
    # where none survives is the rounded footer kept, as an aggregate estimate.
    totals = []
    until_s = None
    if a.until:
        from datetime import datetime
        until_s = datetime.fromisoformat(a.until.replace("Z", "+00:00")).timestamp()
    for c in sorted(codex_logs, key=lambda c: (c["file"], c["launch"])):
        if until_s and _mtime(c["file"]) >= until_s:
            continue  # written after the window closed
        sid = c["codex_sid"]
        if sid and sid in rollouts:
            # Hand the log's attribution keys to the rollout's rows.
            c["rollout"] = rollouts[sid]["rollout"]
            c["rollout_tasks"] = rollouts[sid]["tasks"]
            totals.append({**c, "kind": "rollout-link"})
        elif c["rounded_total"] is not None:
            totals.append({**c, "kind": "aggregate",
                           "tokens": c["rounded_total"],
                           "inp": None, "cr": None, "cw": None, "out": None,
                           "label": "estimate: codex log footer, rounded total"})
        else:
            failures.append({"file": c["file"], "line": None,
                             "why": "codex log with neither a surviving rollout nor a readable total"})

    with open(os.path.join(a.out, "responses.jsonl"), "w") as f:
        for mid in sorted(copies):
            f.write(json.dumps(copies[mid], separators=(",", ":")) + "\n")
    with open(os.path.join(a.out, "totals.jsonl"), "w") as f:
        for t in totals:
            f.write(json.dumps(t, separators=(",", ":")) + "\n")
    # Events sorted by file then order, so the attributor reads them in file order.
    with open(os.path.join(a.out, "events.jsonl.tmp")) as f:
        evs = [json.loads(l) for l in f]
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
    for k in ("turn_dir", "turn_run", "run_dir", "subagent_of", "cwd", "sid", "entrypoint"):
        if prev.get(k) is None and row.get(k) is not None:
            prev[k] = row[k]
    prev["sidechain"] = prev.get("sidechain") or row.get("sidechain")
    if SRC_RANK[row["src"]] < SRC_RANK[prev["src"]]:
        for k in ("src", "file", "ord", "launch", "turn_dir", "turn_run", "run_dir"):
            if row.get(k) is not None or k in ("src", "file", "ord", "launch"):
                prev[k] = row.get(k)
    if row["src"] == "transcript":
        prev["transcript"] = row["file"]
        prev["transcript_ord"] = row["ord"]
        prev["file_start"] = row.get("file_start")
        prev["subagent_of"] = prev.get("subagent_of") or row.get("subagent_of")
    # Keep the identical message id's position in every file it was read from,
    # so its events in either file can be read against it.


if __name__ == "__main__":
    main()
