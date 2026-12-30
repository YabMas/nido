#!/usr/bin/env python3
"""undo-aside.py <repo> <aside dir> [days=2] [workspace dir ...] [gone=<workspace> ...] [--go | --back]

Sets a jj repository's old undo files aside: the VIEW files (.jj/repo/op_store/views) of operations older than
<days> go to <aside dir>. Every operation stays, so no id changes, and so does every view that a workspace's
working copy, an operation head or a younger operation names. Nothing is deleted, and nothing may be: jj reads
the old views again whenever it makes its index anew, and without them does not open the repository.

Without --go it only counts; where the operation log has two heads, jj joins them as it lists the workspaces,
which writes one operation. --back puts the views back. <aside dir> is given in full; it holds views and nothing
else, and is not the repository, the home directory, or a directory above or in the repository.

The workspaces inside <repo> are found; one that lies elsewhere is given as an argument. One `jj workspace list`
names that is on disk and was not read is refused by name: its view could be among those moved. So is one whose
directory jj does not know, unless gone=<workspace> says there is none any more.

Nothing may work in the repository meanwhile. `jj op abandon` is no substitute: it renumbers the operations it
keeps, and every workspace then fails to find its own."""
import os, re, shutil, subprocess, sys, time


def field(b, want):
    """The bytes of field `want` of the protobuf message `b`, or None."""
    def varint(i):
        r = s = 0
        while True:
            c = b[i]; i += 1; r |= (c & 127) << s; s += 7
            if c < 128: return r, i
    i = 0
    while i < len(b):
        t, i = varint(i); n, w = t >> 3, t & 7
        if w == 0: _, i = varint(i)
        elif w == 2:
            l, i = varint(i)
            if n == want: return b[i:i + l]
            i += l
        elif w == 1: i += 8
        elif w == 5: i += 4
        else: raise ValueError("wire type %d" % w)
    return None


def read(p):
    with open(p, "rb") as f: return f.read()


def there(p):
    """Whether `p` is there: only a plain "no such file" is a no, anything else is raised."""
    try: os.stat(p); return True
    except (FileNotFoundError, NotADirectoryError): return False


def move(names, src, dst):
    """Each file whole under its own name in one of the two places at any moment, on one filesystem or two."""
    for m in names:
        a, b = os.path.join(src, m), os.path.join(dst, m)
        try: os.replace(a, b)
        except OSError:
            shutil.copy2(a, b + ".part"); os.replace(b + ".part", b); os.unlink(a)


def is_view(e): return re.fullmatch("[0-9a-f]{128}", e.name) and e.is_file(follow_symlinks=False)


args = sys.argv[1:]
flags = {x for x in args if x.startswith("--")}
if flags - {"--go", "--back"} or len(flags) > 1: sys.exit(__doc__)
gone = {x[5:] for x in args if x.startswith("gone=")}
a = [x for x in args if not x.startswith("--") and not x.startswith("gone=")]
if len(a) < 2: sys.exit(__doc__)
repo, aside, days = os.path.realpath(a[0]), a[1], float(a[2]) if len(a) > 2 else 2.0
store = os.path.join(repo, ".jj/repo")
ops, views = store + "/op_store/operations", store + "/op_store/views"

real = os.path.realpath(aside)
above = lambda p: os.path.commonpath([real, p]) == real
if not os.path.isabs(aside) or above(repo) or above(os.path.realpath(os.path.expanduser("~"))) \
        or os.path.commonpath([real, repo]) == repo:
    sys.exit("%r cannot be the aside directory: nothing done" % aside)
back = []
for e in os.scandir(aside) if there(aside) else []:
    if is_view(e): back.append(e.name)
    elif not re.fullmatch(r"[0-9a-f]{128}\.part", e.name):      # what a move cut off left half written
        sys.exit("%s holds what is no view, %s: nothing done" % (aside, e.name))
if "--back" in flags:
    if not back: sys.exit("no view in %s: nothing done" % aside)
    move(back, aside, views)
    sys.exit(print("put back", len(back), "views from", aside))


def ours(t):
    """Whether `t` is a workspace of this repository: its .jj/repo is the store, or a file naming it."""
    r = t + "/.jj/repo"
    if os.path.isfile(r): r = os.path.join(t, ".jj", read(r).decode())
    return os.path.realpath(r) == os.path.realpath(store)


trees = [repo]
for base, ds, _ in os.walk(repo):
    if base != repo and ".jj" in ds:
        if ours(base): trees.append(base)
        ds[:] = []
    ds[:] = [d for d in ds if d not in (".jj", ".git", "node_modules")] if base.count("/") - repo.count("/") < 3 else []
for t in map(os.path.realpath, a[3:]):
    if not there(t + "/.jj") or not ours(t): sys.exit("%s is no workspace of %s: nothing done" % (t, repo))
    trees.append(t)
trees = list(dict.fromkeys(trees))
checkouts = {t: read(t + "/.jj/working_copy/checkout") for t in trees}
names = {(field(c, 3) or b"").decode() for c in checkouts.values()}

r = subprocess.run(["jj", "--no-pager", "--color", "never", "--ignore-working-copy", "-R", repo, "workspace", "list",
                    "-T", r'name ++ "\t" ++ root ++ "\n"'], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
listed = [l.split("\t", 1) for l in r.stdout.splitlines() if "\t" in l]
if r.returncode or not listed: sys.exit("jj did not list the workspaces of %s: nothing done\n%s" % (repo, r.stderr))
unread = []
for name, root in listed:
    if not root.startswith("/"):
        if name not in names and name not in gone: unread.append("%s: jj does not know its directory; give it, or gone=%s" % (name, name))
    elif there(root + "/.jj"):
        if os.path.realpath(root) not in trees: unread.append("%s: %s; give it" % (name, root))
    elif name not in names: print("no longer there:", name, root)
if unread: sys.exit("NOT READ, nothing done:\n  " + "\n  ".join(unread))

view_of = lambda op: field(read(os.path.join(ops, op)), 1).hex()
named = {t: field(c, 2).hex() for t, c in checkouts.items()}
heads = os.listdir(store + "/op_heads/heads")
if not heads: sys.exit("no operation head read: nothing done")
keep = set()
for o in list(named.values()) + heads:
    if there(os.path.join(ops, o)): keep.add(view_of(o))
    else: print("NOT THERE before this: operation", o[:12], [t for t, x in named.items() if x == o])
cut = time.time() - days * 86400; kept = size = 0; old = []
for e in os.scandir(ops):
    if e.stat().st_mtime >= cut: keep.add(view_of(e.name))
for e in os.scandir(views):
    s = e.stat()
    if e.name in keep or s.st_mtime >= cut or not is_view(e): kept += 1
    else: old.append(e.name); size += s.st_size
print("workspaces", len(trees), "· views kept", kept, "· to set aside", len(old), "·", round(size / 2**30, 2), "GiB")
if "--go" in flags and old:
    os.makedirs(aside, exist_ok=True)
    move(old, views, aside)
    print("set aside in", aside, "· left in views:", len(os.listdir(views)))
