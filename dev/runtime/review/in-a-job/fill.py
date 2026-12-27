"""Fills the check's volumes for one call, from what argv.clj printed on stdin: fill.py <uid:gid> <the model's host>."""
import json, os, sys
j = json.load(sys.stdin)
uid, gid = map(int, sys.argv[1].split(":"))
home = "/nido/machine/homes/c"
for d in ("/nido/code/w", home + "/review", home + "/core", home + "/launch/jobs/other", j["rdir"], "/nido/cache/m2", "/cl/claude", "/cl/codex"):
    os.makedirs(d, exist_ok=True)
files = {"/nido/code/w/a.txt": "the worktree is read\n", home + "/core/core.sock": "", j["rdir"] + "/stdin": j["stdin"] or "",
         "/cl/codex/config.toml": 'model = "standin"\nmodel_provider = "s"\n[model_providers.s]\nname = "s"\n'
                                  'base_url = "http://%s:8080/v1"\nwire_api = "responses"\n' % sys.argv[2]}
files.update(j["files"] or {})
for p, t in files.items():
    with open(p, "w") as f:
        f.write(t)
for root in ("/nido/machine", "/nido/code", "/nido/cache", "/cl"):
    os.chown(root, uid, gid)
    for a, ds, fs in os.walk(root):
        for x in ds + fs:
            os.chown(os.path.join(a, x), uid, gid)
