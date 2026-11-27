#!/usr/bin/env python3
"""Part of stage 1: the diff size of every landing the ledger records (a :merged
entry's commit), read from the project's local repository with read-only git.
A commit the local repository does not hold is recorded with lines = null.

usage: collect_diffs.py --data DIR
"""
import argparse, json, os, subprocess

ap = argparse.ArgumentParser()
ap.add_argument("--data", required=True)
a = ap.parse_args()
commits = set()
with open(f"{a.data}/joinkeys.jsonl") as f:
    for l in f:
        r = json.loads(l)
        if r.get("table") == "entry" and r.get("format") == "merged" and r.get("commit"):
            commits.add((r["ws"].split("/")[0], r["commit"]))
with open(f"{a.data}/diffs.jsonl", "w") as out:
    for proj, c in sorted(commits):
        repo = os.path.expanduser(f"~/Code/{proj}")
        lines = None
        if os.path.isdir(repo):
            # execvp, not a shell: no shell function stands between us and git.
            res = subprocess.run(["git", "-C", repo, "show", "--numstat", "--format=", c],
                                 capture_output=True, text=True)
            if res.returncode == 0:
                lines = 0
                for row in res.stdout.splitlines():
                    parts = row.split("\t")
                    if len(parts) >= 2 and parts[0].isdigit() and parts[1].isdigit():
                        lines += int(parts[0]) + int(parts[1])
        out.write(json.dumps({"project": proj, "commit": c, "lines": lines}) + "\n")
