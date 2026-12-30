# The cutover

How a clutch's home from before nido's runtime moves into it, how to give one back to the host it
came from, and what the person sets up on their own machine. Read it before landing the change that
carries the runtime, and before any step of a cutover.

A section named in italics is in this document, or in `docs/reference/runtime.md` (*The `nido` command
on the host*, *The clutch's zone*, *Upgrade by image*, *Who signs*) or `CLAUDE.md` (*Which fukan
answers — the pin*, *Advancing the pin*, *A mothership on another machine*).

## The cutover, step by step

**Read before landing the arc: one sitting.** The arc's landing, the mothership's retire and the
import happen in one sitting, and from the moment the arc is pushed until the mothership's retire
(step 3) no other nido change lands from the host and nobody follows main's own closing steps. Land
the arc with `bb nido:land` in its worktree — never the host's `nido land`, which runs
`~/Code/nido`'s older landing (its land:check now refuses it), and never by
pressing Land, which queues it for the host's core to land the same way. After the push leave `~/Code/nido`
where it is: do not `jj rebase` it onto main and do not run `bb nido:core:upgrade` there — main's
CLAUDE.md, which every session in `~/Code/nido` loads, says to, and for this landing that
instruction is void. Rebasing it would put the host's `nido` wrapper and session launcher on
runtime-only code (and dangle every mirrored brian agent and skill) while the host's services still
run. The landing says so itself: `land · core not upgraded · … ~/Code/nido and the host's services
were left as they are`.

**The cutover — a home into nido's runtime.** A clutch's home from before the runtime comes in
through the steps below, one clutch at a time, on the machine it runs on: **the devbox's brian
first, then the Mac's mothership** (design §9.3 — brian's phonehome outbox waits until the
mothership is cut over too, so either order works, but this one keeps the person's own clutch
running longest). Each step is one command, run in one terminal in order, and ends by showing
what it did; a step that fails changes nothing the next one needs, and is run again once its cause
is gone. Nothing of it touches another clutch. The blocks marked `# cutover` are what
`dev/runtime/verify-cutover.sh` runs, as written, on a copy of a live home (below) — all but
step 1's clone of nido (the rehearsal's checkout is the working tree, whose commit has not landed,
as the one commit of a repository of its own), step 6 (one machine), step 14 (the copy's intake stays
halted) and the blocks for the other clutch. Its last lines name every block that run left out, why, and
what runs it instead: `dev/runtime/verify-cutover-blocks.sh` steps 1 and 6, against stand-ins for GitHub,
ssh and the source's home; `dev/runtime/verify-verbs.sh` step 14, in a clutch of its own.

**The sitting: the landing, then both clutches, with no other nido landing between.** The cutover
starts the moment the change that carries the runtime lands on `main` (*Landing from a host
checkout, before cutover*), and runs through to the mothership's retire (its step 3) in the same
sitting — the devbox's pass in between. In that window:

- **Land nothing else of nido from the host**, by hand or by a seat: grant no Land on a nido
  workstream, and hold (the dashboard's hold) any nido workstream whose Land is granted and not yet
  landed. Let the landing queue empty and the upgrade it leaves owed be paid before the arc is
  pushed. The host's core and `bb nido:land` are main's old code: the upgrade a landing leaves owed
  rebases the root checkout `~/Code/nido` onto the new main and runs the new `core:upgrade` there, which refuses outside the
  runtime and leaves the rebase in place — so the host's `nido()` (`bb --config ~/Code/nido/bb.edn
  …`) and its session launcher would run the runtime's code outside it. A Land pressed all the same,
  after the arc is pushed and while the host's core still runs, lands nothing: its preparation copies
  the change onto the new main and runs that tree's `land:check`, which refuses it before anything is
  pushed. The queue reads that as an attempt cut off, not as work the change owes: it tries again,
  and after five asks the person, in the refusal's words. The entry moves with the home; once the
  mothership's core runs in the runtime, press Land on it again.
- **Leave every host checkout of nido where it is.** A host checkout rebased onto the new main runs
  the runtime's nido, which refuses outside its runtime as soon as it opens a Job or an Enclosure or
  calls a core verb — the old `nido()`, the devbox's REPL fronts (`nido-front --config
  ~/Code/nido/bb.edn nido:session:front`). It also loses every mirrored brian agent and skill: the
  links in `.claude/` now point at `/nido/code/brian/.claude/…`, which exists only in the runtime
  (native entries are unaffected), so a Claude session started on the host there sees none of
  brian's harness. The host's services keep running the release they installed
  (`<home>/core/current`) until their retire. The cutover's own host steps run from a fresh checkout
  (step 1), never from those.
- **Two gates while old and new code both run on a machine.** The host's nido declares gate protocol
  version 1 and keeps its gate at `/tmp/nido-admission-v1` (code from before versions,
  `/tmp/nido-admission`); this tree's declares version 2 and keeps its gate in its machine directory
  — the machine volume in the runtime, `~/.nido/admission/gate-v2` for the landing run from the host.
  Version 1 and version 2 code do not see each other's starts while both run on one machine: each
  takes account of the other's work only through the machine's free memory and load, so together they
  can admit more than fits until what they admitted has taken its memory. It holds from the first
  run of this tree's code on a machine — the landing itself — until the machine's last host clutch
  is retired (step 3) and what it started has ended: start no big work on one side while the other
  runs any.
- **Upgrade brian's clutch only once a release tag holds the runtime** (step 16): neither
  `nido core:upgrade` or `core:update` there, nor its dashboard's update, before that.
- **Prepare the Mac's checkout first**: run step 1 (both blocks) on the Mac before the devbox's
  pass — the devbox's step 11 runs on the Mac, from `~/nido-cutover`.

**Nothing of the home is staged on the host.** The export (step 4) writes only a small directory —
the manifest, the sessions registry, the credentials, the filter, the machine's fukan readings log —
and the import (step 7) streams the home from where it lies straight onto the runtime's machine
volume. What it leaves behind on the host is of three kinds:

- **History**, read by the clutch where it lies: every Attempt's logs (its `out` and `err`, under
  `launch/jobs/`; the Attempt's record, and the logs of one that ended within a day, are carried)
  and every run's logs (`runs/**/*.log`). Exactly two directories of the old home are mounted
  read-only into the clutch's own containers — `<home>/launch/jobs` at `/nido/history/jobs` and
  `<home>/runs` at `/nido/history/runs` (`nido.platform.runtime/history-root`) — and the launcher
  reads an old Attempt's or run's log there where the runtime's home holds none
  (`nido.platform.launch/history-file`: the turn transcripts the dashboard shows, `nido runs:show`).
  Nothing else of the old home is mounted, and nothing of `~/.claude` or `~/.codex`.
- **Fine measurements**, not carried and read by nothing after it: of `metrology/`, the raw points,
  the minute figures and the log of :fast passes (54 GiB of the devbox's `brian`, 2026-12-30), whose
  units are that host's processes. The hourly figures (400 days) and the lifecycle events are
  carried, and with them the last hours' finer segments the hourly figures do not hold yet and the
  newest day of :fast passes, by which a unit that ended with the move is recorded vanished
  (`nido.metrology.store/left-by-a-move`). The import says how much stayed. A reading that reaches
  back before the move is then of the hourly figures: `nido:metrology:show` names that tier,
  `nido:throughput` does not and counts what an hour leaves open as unknown. The Machine page's day
  and week read them anyway, and Spend reads the core's rows.
- **Dead data**, read by nothing once the import is done: everything else of the old home — what
  the import copied (its records, the core's log, ledgers) and what it left behind (per-session
  Postgres data under `state/`, the `shared/`, `templates/` and `test-pg/` clusters, the migrated
  `core/core.db`, the `snapshots/` cache, session homes, sockets, locks). And of the person's
  `~/.claude` and `~/.codex` nido needs nothing after step 7: what a resume and their own setup need
  was copied onto the claude volume, never their credential files.

**History, and its end.** Measured 2026-12-20:

| | history (mounted) | dead after the import | the whole home |
|---|---|---|---|
| Mac `mothership` | `launch/jobs` 12 G, `runs` 6.0 G | `core/` 9.3 G (`core.db` 4.7 G of it), `snapshots/` 1.6 G, `state/` 0.5 G, the rest | 32 G |
| devbox `brian` | `launch/jobs` 6.1 G, `runs` 3.5 G | `state/` 478 G, `templates/` 37 G, `shared/` 37 G, `core/` 4.5 G, the rest | 622 G |

The dead data is the way back until the look-back (the host's services re-enabled on the old home,
*The way back*); after it, delete it — everything of the old home but `launch/jobs` and `runs` — on the
devbox the ~560 G that the XFS volume, which after H2 also holds Docker's data root, wants back.
The history stays for as long as the clutch reads it: its core, intake, dashboard and cli bind those
two directories at every start, and **a bind whose source is gone does not start** — the role
container stays `Created`/`Exited` (`docker ps -a --filter label=nido.clutch=<c>`), `docker inspect
-f '{{.State.Error}}' nido-<c>-core` names the path, and `nido:runtime:up` says so. To end it, stop
reading it, then delete it:

```sh
n=${n:?set n to the clutch first, e.g. n=brian}   # a new terminal at the look-back: nothing of the cutover day's is set
I=$(docker inspect -f '{{.Image}}' "nido-$n-core") && docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_RUNTIME_VOLUMES "$I" bb --config /opt/nido/src/bb.edn nido:runtime:history:drop :clutch "$n"   # [:names [runs]] for one
```

It runs the release the clutch's core runs now (`$I`, its content id) — never the cutover day's
`$R`, which by the look-back an upgrade and a day's prune have removed, or which, kept, is an older
release than the containers it would make again.

It makes the clutch's gate and role containers again without those mounts — as an upgrade does, the
core taking its running turns back — after which an old Attempt's or run's log reads as absent, and
the two directories (and with them the whole old home) may go.

**The names** every step reads, set once in that terminal (the mothership's, on the Mac; brian's
differ where the comments say). In zsh, paste this line first, and alone: a zsh whose configuration
does not already say so reads no comments in what is pasted, and sets none of the names below:

```zsh
[ -z "${ZSH_VERSION:-}" ] || setopt interactive_comments
```

```sh
c=mothership                 # the clutch, as ~/.nido/clutches.edn names it (the devbox: brian)
n=$c                         # its name in the runtime: the same
M=$HOME/.nido                # the machine directory its home is in
U=$HOME                      # the home directory of the person the clutch runs as, on the machine it leaves: its
SM=$M                        #   records name it, and that machine's directory (another machine's: step 6 sets both)
N=$HOME/nido-cutover         # the checkout of the landed commit the host steps run from (step 1)
X=$HOME/nido-cutover-$c      # where its export goes: a new directory (it stays small)
R=$(cat "$X-image" 2>/dev/null)   # the release image, by its content id: step 2 writes it there, and sets it
AGENT=$HOME                  # whose ~/.claude, ~/.codex and ~/.claude.json the clutch's agents get
PIN=$(jj -R "$HOME/Code/fukan-pin" log -r @- --no-graph -T commit_id)   # the fukan commit the mothership's pin holds —
                             #   what the landing's checks ran on (step 10 pins exactly it; on the devbox,
                             #   which has no pin, paste the Mac's: PIN=<that commit>)
D=$HOME                      # where the runtime's Docker data will live: the Mac's is OrbStack's disk, so
                             #   any directory on it (the devbox: D=$HOME/.nido/docker, H2's target on the XFS volume)
B=$HOME/nido-cutover-brian   # the mothership: brian's checkout nido's harness borrows from (step 1)
BRIAN=git@github.com:brian-study/brian.git
CODE='{"nido" "'$HOME'/Code/nido" "nido-worktrees" "'$HOME'/Code/nido-worktrees" "fukan" "'$HOME'/Code/fukan" "fukan-worktrees" "'$HOME'/Code/fukan-worktrees" "lexicon" "'$HOME'/Code/lexicon" "lexicon-worktrees" "'$HOME'/Code/lexicon-worktrees" "brian" "'$B'"}'
# the devbox: CODE='{"brian" "'$HOME'/Code/brian" "babel" "'$HOME'/Code/babel" "document-service" "'$HOME'/Code/document-service" "conversion-service-worktrees" "'$HOME'/Code/conversion-service-worktrees" "fukan" "'$HOME'/Code/fukan"}'
#   (brian's worktrees are inside its checkout, under .worktrees/; document-service is conversion-service's checkout)
```

`CODE` names every project's checkout **and** its worktrees directory where it has one outside the
checkout (a session's worktree not copied is one revive cannot bring back), **`fukan`** on every
clutch — the release image's `:fukan` alias names its pin on the code volume (step 10), which every
design reading of a project that declares no `:fukan` of its own runs: a `canvas/` where it has one,
otherwise the fabric nido holds (converging a design, the implementation review, a landing's check).
brian's own `deps.edn` declares a `:fukan` alias (fukan by git, at the commit brian pins), which a
project's alias overrides the user-level one with, so brian's readings run that fukan, fetched into
the cache volume at its first reading — and on the mothership **`brian`**: nido's mirrored harness (`.claude/harness.edn`,
the agents and skills it links) borrows from `/nido/code/brian`, a checkout of brian's `main` made
for it in step 1 — never the person's working checkout. The preflight refuses a `CODE` that leaves
one of these out. A name is where the directory goes, `/nido/code/<name>` — a project's checkout goes under
the base name of the directory its registry names — and what is copied there is what every recorded path
under that directory becomes. So the import refuses, before it copies anything: two directories that would
land in one place (two projects whose checkouts have one base name are never renamed apart: move one, and
its `:directory`, first); one directory named twice; a project whose checkout is not named; and a worktrees
directory named otherwise than where its project's `session.edn` has the runtime look (`<project>-worktrees`
unless it says). It also refuses worktrees nothing in `CODE` accounts for, where a session of the clutch lay
there or the project names a directory of its own for them: name that directory, an empty one where there
are none. Where neither is so it says `no copy of the worktrees of project …` and goes on: it cannot see whether
that directory exists on the host the clutch left. The preflight can, and refuses a `CODE` that leaves out one that
does. A directory may be named by the path it had where the clutch came from, `{"/work/wip" "/here/wip"}`:
it goes to `/nido/code/wip`, and what the records name under `/work/wip` with it.

1. **The checkout.** The host steps run from a fresh checkout of the landed commit, never from
   `~/Code/nido`, which the host's live sessions run out of until step 3 ends them:

   ```sh
   # cutover 1 · checkout
   git clone -q git@github.com:YabMas/nido.git "$N" && git -C "$N" log -1 --format='%h %s'
   ```

   It prints main's tip, the commit that landed the runtime. On the mothership, also brian's
   `main`, shallow, for the harness:

   ```sh
   # cutover 1 · brian · mothership
   git clone -q --depth 1 --branch main "$BRIAN" "$B" && git -C "$B" remote set-url origin git@github.com:brian-study/brian.git && git -C "$B" log -1 --format='%h %s'
   ```

1b. **The preflight**, before anything of the clutch changes: what the move writes into the runtime
   against what is free there, and that `CODE` names everything the clutch needs:

   ```sh
   # cutover 1b · preflight
   (cd "$N" && bb nido:runtime:preflight :clutch "$c" :machine "$M" :code "$CODE" :agent "$AGENT" :data-root "$D")
   ```

   One line each — the home as the import streams it (less its history and its finer measurements), each `CODE` directory,
   each carried entry of `~/.claude` and `~/.codex`, and on Linux what H2 copies of Docker's current
   data root where it lies on another filesystem than `$D` (H2 copies it there at step 3b): on the
   containerd image store — the devbox's (`docker info` reads `driver-type io.containerd.snapshotter.v1`)
   — its local volumes and its containers alone, since image content and BuildKit's cache live in
   containerd's own root, `/var/lib/containerd`, which H2 leaves on `/`; on the classic store all of
   it — then their sum against the
   bytes free where the runtime will keep its volumes: on a Mac the disk OrbStack's data lies on; on
   Linux `$D`, the directory H2 makes Docker's data root, measured at its nearest existing directory
   since H2 makes it — never the data root being left, which on the devbox lies on `/`, not the XFS
   volume. Without `:data-root` on Linux it refuses: nothing is known to fit. Not counted: brian's
   template, which step 9 restores from a dump onto the same volume — leave room for it (about three
   times the dump). The row counts Docker's own `docker system df` figures; the true size of what H2
   copies is `sudo du -sh /var/lib/docker` — read it here too, before anything changes, and expect
   it near the row. Images and build cache are not what H2 copies: on the devbox dockerd runs against
   the system containerd (`dockerd --containerd=/run/containerd/containerd.sock`, `containerd.service`
   active), whose `/etc/containerd/config.toml` sets `root = '/var/lib/containerd'`, on `/` — read
   2026-12-22 without sudo (`docker info -f '{{json .Containerd}}'`, the config file); pruning them
   frees nothing on the XFS volume and is no remedy, and later in the sitting it would also remove
   the release image step 2 builds. **Nothing of the old home may be freed at 1b**: its `state/`,
   `shared/` and `templates/` are a running clutch's live data (its sessions' and its shared cluster's
   Postgres), and after the import they are what *The way back* starts on until the look-back — what
   *History, and its end* calls dead is dead only after the import. Where the preflight refuses for
   space, the only room to free now lies outside the old home: scratch a rehearsal left under
   `~/.nido` (`~/.nido/nido-build-*`) and Docker volumes no container uses (`docker volume ls -f
   dangling=true`, each read before it is removed). If that does not make room, stop: the cutover
   waits for room, never for the live clutch's data to be deleted. It refuses where the sum and a tenth more is not free, naming how much more
   to free, and where `CODE` leaves something out, naming it — and where it could not measure one of
   them (it reads both GNU rsync's and the Mac's openrsync's totals), naming it, never reading it as
   fitting. It also names every `claude` or `codex` of yours working on what the cutover copies
   (`AGENT RUNS`): each must be ended before step 3, which refuses while one runs. The core's own
   turns are named apart (`the core's turn · …`): step 3 waits for them (`:wait`), and while one still
   runs when the wait ends the retire stops INCOMPLETE and is run again — wait it out with a longer
   `:wait`, or end it (`kill -TERM <pid>`), knowing one ended is recorded failed.

   **On the devbox it counts brian's old undo files**, which step 3c sets aside, so before 3c it may refuse
   for space. Go on where that is all it refuses for and 3c would set more than the missing room aside (its first
   command counts it now, too, and moves nothing); run this block again after 3c, and go on only once it passes.

   **jj's own settings of a repository are not carried**: jj keeps them in the person's `~/.config/jj/repos` and
   `~/.config/jj/workspaces`, not in the checkout, and in the runtime it warns once and starts with none. Before the
   day, in each checkout `CODE` names, read `jj config list --repo` and `jj config list --workspace`: what is needed
   there must be set again in the runtime.

2. **The release image** of that commit:

   ```sh
   # cutover 2 · image
   (cd "$N" && bb nido:runtime:image:build :id-file "$X-image") && R=$(cat "$X-image") && echo "$R"
   ```

   `$R` is the release's content id, `sha256:<id>`, as the build itself reported it. Every command below
   that mounts the runtime's socket runs that id and never the tag `nido:<commit>`: a CI build of a
   clutch already on this runtime can move any tag, and what these commands start has the socket. In a
   new terminal the names block above reads it back from `$X-image`.

   **The release must be named after the commit it was built from.** By that name the clutch later tells
   whether it holds a landing; under a name that is no commit of nido's main, the mothership is refused
   every upgrade a landing leaves owed:

   ```sh
   # cutover 2 · name
   h=$(git -C "$N" rev-parse --short=12 HEAD); r=$(docker image inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$R" | sed -n 's/^NIDO_RELEASE=//p')
   if [ -n "$h" ] && [ "$r" = "$h" ]; then echo "MATCH $r"; else echo "NO MATCH: the release is named '$r', the checkout's commit is '$h'"; fi
   ```

   Go on only at `MATCH`. A name that is the commit with `-d…` behind it: a file of `$N` was changed
   or added (`git -C "$N" status --short` names it); put it back, or take it out. Another commit altogether: a jj repository lies
   above `$N`, and the build named that one's commit (`(cd "$N" && jj root)` says where); set `N` to a
   directory outside it and do step 1 again. Then build again, and check again.

3. **Retire the host's services**, on the machine the clutch leaves. From inside a container the
   export sees none of the host's processes, so the host's own check runs here, with its babashka.
   First, before it touches anything: while an agent of yours works on what the cutover copies it
   refuses, naming each, and changes nothing.

   ```sh
   # cutover 3 · retire
   (cd "$N" && bb nido:runtime:retire-host :clutch "$c" :machine "$M" :stop-sessions true) && cat "$M/homes/$c/retired-host.edn"
   ```

   It boots the clutch's LaunchAgents out (`dev.nido.<c>.{core,intake,dashboard}`, their plists
   moved to `~/Library/LaunchAgents/retired-nido/` so no login loads them) or disables its systemd
   `--user` units (`nido-<c>-{core,intake,dashboard}.service`) for good. It waits up to `:wait`
   seconds (1800) for every Attempt the host started to end — a turn, a check, a suite — and says
   how each ended: one that wrote its exit is carried with it, and the runtime's core records the
   outcome it wrote, never a failure. It then ends every other process a record under the home
   names, by its recorded pid, where it is shown to be the one recorded: it started no later than its entry says, and its
   command line or its directory names the clutch's home, a checkout or worktree of its projects, or the
   session — each session's REPL, its fronts and the service Jobs they run under
   (`launch/jobs/session:…`, which end with their session, never on their own), a preview, the
   private, shared, template and test clusters (`test-pg/`), a postmaster by SIGINT, Postgres's fast
   shutdown — and checks the dashboard's port is free. A pid the host has given to another process since
   is left alone. One it cannot tell, or whose command line or directory it could not read, is never ended: it is named with what it runs and where (`IN DOUBT, not
   ended · pid …`), and the retire stays INCOMPLETE until you end it, or run the block again with
   `:leave [<pid> …]`, your word that it is not the clutch's, which `retired-host.edn` keeps. A systemd unit
   whose `disable` failed is `failed` while its file is there, stopped or not: a login would start it.
   **Your own agents**: every `claude` or
   `codex` working under the clutch's home, checkouts or worktrees that does not descend from one of
   the host's Attempts is yours — an interactive session in a session home or a worktree, a tab you
   left open — and each is named (`AGENT RUNS · pid …`): checked before anything moves, and again
   once the Attempts ended. Quit each where it runs, or, one with no window, `kill -TERM <pid>`.
   Claude Code's own background processes (`claude daemon run`, `bg-pty-host`, `bg-spare`) hold none
   of it: since 2.1.35x a spare waits in `/tmp/cc-daemon-<uid>/…/spare` (read 2026-12-21), outside
   every root the retire looks under, and enters a project's directory only once a `claude` claims
   it — when it is an agent of yours like any other. What one writes after step 7 copies the code
   and the conversations would stay on the host, and the runtime's copy would silently diverge from
   it.
   It exits 0, recording `retired-host.edn`, only once nothing of the clutch and no agent of yours
   runs on the host; otherwise it names each, with its pid, the record naming it and the command
   that ends it, and exits 1: end those, run it again. To give the
   clutch back to the host, at this step or any later one until the look-back: *The way back*, below.
   As it starts it removes the `retired-host.edn` an earlier retire left, so that record always
   speaks for this one: refused or incomplete, the home holds none, and the export refuses.

3b. **The machine, once:** H1 of *The person's machine at cutover*, and on the devbox H2 — now,
   after the retire: both restart the Docker daemon (H2 stops it for as long as `/var/lib/docker`
   takes to copy), which kills whatever the host clutch still runs in Docker — a turn's CI run
   (brian's local-ci, `ci-…` containers), a project service its sessions use
   (`brian-document-service`). On a machine whose first clutch to cut over is not the one using
   Docker, the precondition is the same: `docker ps --format '{{.Names}}'` lists nothing of the
   host's clutches. Its setting is needed only from step 7 on.

   What the host clutch's sessions started in Docker is not a recorded pid, so the retire leaves it
   running — and a container restarted `unless-stopped` comes back after H2's daemon restart too.
   On the devbox that is `brian-document-service` (127.0.0.1:8090; the runtime declares brian's
   document-service as its own project service) and the buildx builder `brian-dev-builder`, beside
   exited ones the host era left (`brian-docsvc-local`, a `brian-wt-…` per old worktree). Remove
   them before H2, once step 3 has retired the clutch that used them — every name the first command
   lists but a runtime clutch's gates (`nido-<c>-gate`, `nido-<c>-ci-gate`):

   ```sh
   docker ps -a --format '{{.Label "nido.clutch"}}\t{{.Names}}\t{{.Status}}' | awk -F'\t' '$1 == ""'   # what is not the runtime's
   docker rm -f brian-document-service && docker buildx rm brian-dev-builder                   # the devbox's host-era two
   ```

3c. **The devbox's brian: its old undo files set aside — only with the person's yes, given on the day's list.**
   jj keeps a file of every bookmark and head for each operation it ever ran; in brian's checkout these views are
   most of what the import would copy. The script moves those of operations older than two days out of the
   repository. Every operation stays, and every view a workspace, a head or a younger operation names; nothing is
   deleted. On a copy of the devbox's: 87.1 GB became 10.1, 53,177 files, and all 110 workspaces and 8,081 bookmarks
   were as before. What is lost while they are away: `jj undo`, `jj op restore` and `--at-op` to an operation older
   than two days.

   **And jj needs them all again whenever it makes its index anew**: a damaged index, `jj debug reindex`, perhaps a
   later jj with another form of index. Without them it then does not open the repository at all (`Failed to read
   index`, `… of type view not found`). The runtime's copy is made without them, so it depends on `$A`:

   - **keep `$A` for good**, past the look-back, until its files are back in the runtime's copy;
   - take no release whose image carries another jj before they are, or before making the index anew was tried
     there with them.

   After the retire, with nothing at work in the checkout. The first command counts and moves nothing (where the
   operation log has two heads, jj joins them as it lists the workspaces, which writes one operation); the second moves:

   ```sh
   A=$HOME/nido-cutover-undo; df -h "$HOME" | tail -1     # where they go: on /, with room for all of them
   python3 "$N/dev/runtime/undo-aside.py" "$HOME/Code/brian" "$A" 2
   python3 "$N/dev/runtime/undo-aside.py" "$HOME/Code/brian" "$A" 2 --go
   ```

   `/` has 2 TB free. From another filesystem the move is a copy there, some 77 GB, and takes as long as one; cut
   off, it is run again. It finds the workspaces inside the checkout. One that lies elsewhere it cannot
   find (`run-checkouts`, `review-trees`, the sessions' `~/.nido/homes/brian/state/*/checkout`): it compares what it read with `jj workspace list` and refuses, naming each that is
   on disk and was not read. Give those directories behind the `2`, in both commands; for one it says jj does not
   know the directory of, give the directory too, or `gone=<workspace>` where there is none any more.

   To put them back into the host's checkout, which empties `$A`: `python3 "$N/dev/runtime/undo-aside.py" "$HOME/Code/brian" "$A" --back`.
   To give them to the runtime's copy, which opens again with them, and leaves `$A` as it is (some 77 GB on
   the volume; cut off, it is run again):

   ```sh
   A=$HOME/nido-cutover-undo; n=brian; I=$(docker inspect -f '{{.Image}}' "nido-$n-core")
   docker run --rm -u "$(id -u):$(id -g)" -v "$A:/aside:ro" -v "nido-$n-code:/nido/code" --entrypoint find "$I" /aside -type f ! -name '*.part' -exec cp -t /nido/code/brian/.jj/repo/op_store/views {} +
   ```

   **Never use `jj op abandon`**, neither for this nor as the way out of it: it renumbers the operations it keeps, and
   every workspace then errors, its own operation not found.

   Then run step 1b's block again: the sum is now the real one.

4. **Export**, in the release image, the old home bound in at its own path:

   ```sh
   # cutover 4 · export
   mkdir -p "$X" && docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -v "$M:$M" -v "$X:$X" -e NIDO_MACHINE="$M" -e NIDO_HOME="$M/homes/$c" "$R" bb --config /opt/nido/src/bb.edn nido:clutch:export :to "$X" :user-home "$U" :source-machine "$SM" && ls "$X"
   ```

   It lists `manifest.edn`, `sessions.edn`, `secrets`, `home-filter.txt`, `home-recent-logs.txt`
   and `fukan-readings` (the machine's readings log, which the import merges into the runtime's,
   so `nido:design:readings` keeps its history) — no copy of the home: the manifest names where it lies, and the filter
   what the import leaves of it behind and on the host as history. `:user-home` is told, because in a
   container only the container's own can be read: it is what the records and the person's agent files name
   (`~/.claude/hooks/…`), and the export refuses without it. Every credential is copied byte for byte. The directory is made first, so
   the bind mount does not make it as root; export takes a new or empty one. Run right after the
   retire, it waits out the intake's last heartbeat (it reads fresh for two minutes after the
   intake stopped) rather than refusing for it; a heartbeat written after the retire is an intake
   that still runs, and is refused. Run again after a failure, it refuses the `$X` the failed run
   left part-written: take it out whole first, `rm -rf "$X"` — it holds the clutch's credentials
   (`secrets/`), so never leave a partial one lying about — then run the block again.

5. **Credentials**, before anything of the clutch starts:

   ```sh
   # cutover 5 · credentials
   (cd "$N" && bb nido:runtime:carry-credentials :into "$X")
   ```

   It writes into the export what the release image could not read: on the Mac the Keychain's
   `nido-notion`, `nido-slack` and `nido-slack-app` (under `<service>@<c>@<home>`, else the bare
   name); `gh auth token` as `nido-github`; the name commits are made under, `Name <email>` from jj's
   `user.name` and `user.email` (else git's global ones), as `nido-committer`; and the Claude token as account `main` — from
   `CLAUDE_CODE_OAUTH_TOKEN`, else the Mac's Keychain item `nido-claude-token`. On the devbox, which
   has no Keychain, its home's `secrets/` carried the intake's already; set the Claude token first
   (`export CLAUDE_CODE_OAUTH_TOKEN=…`, from `claude setup-token`; never on a command line that is
   kept). It names each credential present and each missing, and exits 1 with no Claude token, no
   `nido-github` or no `nido-committer` — a commit with no author is refused by the push. Nothing is
   printed of a value.

6. **To another machine** only. Steps 1–3 run on the machine the clutch leaves, as above. Everything
   after runs on the target, in a directory of its own beside the target's `~/.nido`, which holds the
   target's clutches and is not touched. In a terminal there, set the names of *The names* first, then
   these, which replace four of them, and take the home, its registry entry, the machine's readings log
   and the person's agent files over:

   ```sh
   # cutover 6 · another machine
   S=${S:?the ssh name this machine reaches the source by}; U=${SU:?the home directory of the person on the source, in full, e.g. /home/p}
   SM=$U/.nido; M=$HOME/nido-cutover-$c-from; AGENT=$M/person
   mkdir -p "$M/homes/$c" "$M/fukan-gate/readings" "$AGENT/.claude" "$AGENT/.codex"
   rsync -a "$S:$SM/homes/$c/" "$M/homes/$c/" --exclude '/state/*/' --exclude /templates --exclude /shared --exclude /test-pg --exclude /core/releases --exclude '*.sock' &&
   rsync -a "$S:$SM/clutches.edn" "$M/clutches.edn" &&
   { rsync -a "$S:$SM/fukan-gate/readings/" "$M/fukan-gate/readings/" || echo "no readings log came with it"; } &&
   { rsync -a --copy-unsafe-links --exclude /.credentials.json "$S:$U/.claude/" "$AGENT/.claude/" || echo "~/.claude: READ what rsync names above"; } &&
   { rsync -a --copy-unsafe-links --exclude /auth.json --exclude /sessions "$S:$U/.codex/" "$AGENT/.codex/" || echo "~/.codex: READ what rsync names above"; } &&
   rsync -a "$S:$U/.claude.json" "$AGENT/.claude.json" && cat "$M/homes/$c/retired-host.edn" && grep -c "\"$c\"" "$M/clutches.edn"
   ```

   It ends by showing the retire's record, without which the export refuses, and that the registry which
   came over (`clutches.edn`: the clutch's band, its sources, whether it is the mothership) names the clutch.
   Where it says READ, a link whose target is not there (`no referent`) is no loss; anything else rsync names did
   not come over: make it readable at the source and run this again.
   The export says of each other clutch the registry lists that it is not carried. `CODE`
   then names directories **of the target**, under the same names: clone or `rsync` each checkout and
   worktrees directory there first (`rsync -a "$S:$U/Code/nido/" "$HOME/Code/nido/"`; a clone brings no unpushed work and
   no worktrees). Worktrees the source kept in a place of their own are named
   by it, `"/work/wip" "$HOME/wip"`. What the records name as `$U/Code/nido` goes where the target's directory of that name was copied. Go on
   with steps 1 (the checkout), 2 (the image), 1b (the preflight) and 4 there, in the same terminal. Step 5 reads the credentials of the machine
   it runs on, so from a Mac, whose Keychain holds them, run it on the source: take the export over and
   back (`rsync -a "$X/" "$S:$U/nido-cutover-$c/"`, step 5 there with `X` that directory, `rsync -a "$S:$U/nido-cutover-$c/" "$X/"`),
   then remove the source's copy, which holds the credentials. Then step 7. The history lies in `$M/homes/$c` on the target from then on: keep
   `$M` until *History, and its end*. The way back is the source's: *back · host* there.

7. **Import**: the volumes made, the code copied onto the code volume, what is carried of the
   person's agent files onto the claude volume, the home streamed onto the machine volume and
   registered, its paths relocated, the runtime's declarations installed, its credentials stored —
   every repository copied read once — and only then the clutch up, its history mounted read-only, its
   intake halted. The import ends well only once the clutch's core answers that it serves.

   **Nobody and nothing works in the checkouts `CODE` names until the import has ended**: no agent, no editor, no
   `jj` or `git` command of your own, a `jj status` included, which writes too. A repository written while it is
   copied does not read afterwards, and costs the whole copy again; with brian at work that happened three times in
   one rehearsal.

   **It is silent for minutes at a time**, longest while it rewrites the paths the home names: that is no hang. In
   the rehearsals of 2026-12-30 the Mac's took 1548 s in all, and the devbox's about 20 minutes for one pass.

   For brian, first compare `cutover/brian/` once more with brian's `main` of the day and with the `session.edn`
   its live home holds (`projects/brian/session.edn` there): what changed in either since 2026-12-30, when they
   were last compared. The import takes the declarations from the image, so a difference that matters is
   committed to nido, and the image built again (step 2), before this:

   ```sh
   # cutover 7 · import · mothership
   docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v "$X:$X" -e NIDO_RUNTIME_VOLUMES "$R" bb --config /opt/nido/src/bb.edn nido:runtime:import :from "$X" :user "$(id -u):$(id -g)" :zone "$(readlink /etc/localtime | sed 's|.*zoneinfo/||')" :name "$n" :declarations "cutover/$c" :code "$CODE" :claude "$AGENT/.claude" :codex "$AGENT/.codex" :claude-json "$AGENT/.claude.json" :remote-host devbox :remote-machine /nido/machine :remote-volume nido-machine && docker exec "nido-$n-cli" nido core:status && docker exec "nido-$n-cli" sh -c 'nido-keep list && ls /nido/history'
   ```

   ```sh
   # cutover 7 · import · brian
   docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v "$X:$X" -e NIDO_RUNTIME_VOLUMES "$R" bb --config /opt/nido/src/bb.edn nido:runtime:import :from "$X" :user "$(id -u):$(id -g)" :zone "$(readlink /etc/localtime | sed 's|.*zoneinfo/||')" :name "$n" :declarations "cutover/$c" :code "$CODE" :claude "$AGENT/.claude" :codex "$AGENT/.codex" :claude-json "$AGENT/.claude.json" :mothership '{:host "jaaps-macbook-pro.tail1c6c78.ts.net" :home "/nido/machine/homes/mothership"}' && docker exec "nido-$n-cli" nido core:status && docker exec "nido-$n-cli" sh -c 'nido-keep list && ls /nido/history'
   ```

   `:zone` is this host's own zone, which the clutch keeps (*The clutch's zone*): give another
   name there where the clutch is to run in another. It shows the core serving, the credentials on the secrets volume and the history mounted
   (`jobs runs`). The home is streamed by a container that binds it read-only — on the Mac
   through OrbStack's share of `/Users`, on Linux the host path itself. One import of a clutch runs at a time: a
   second is refused, naming the first, and one cut off is taken over by the next. Everything that can refuse the
   import is asked before the first byte is copied: that `CODE` lands where the records will look (*The
   names*), that the runtime holds no home and no code of a clutch of this name that this very import did not put there, that every directory named
   is there, that no service ran on the old home since the export, that the machine volume has free what
   the home needs and a tenth more, and all the import itself refuses for — the band, the mothership, a session.edn below.
   `:declarations cutover/<c>` names the runtime's session files for every project of the clutch,
   committed with nido's source (`cutover/mothership/`, `cutover/brian/`): each project's
   `session.edn` (and `session-profiles.edn`, `session.Dockerfile`) replaces the carried one, which
   declared the kinds the runtime retired; `projects-entries.edn` is merged key by key over each
   project's entry in `projects.edn` (brian's `:test-command` and its playwright MCPs);
   `playwright-mcp/` is placed in the machine volume where the export carried none. A project whose
   `session.edn` would still declare `:postgresql`, `:test-pg` or `:process` refuses the import
   before anything moves. Of the person's `~/.claude` and `~/.codex` what a resume and their own
   setup need is copied (*Nothing of the home is staged*, above) — never `.credentials.json` or
   `auth.json` (an agent is handed its token by env); `~/.claude.json` comes as
   `.claude/nido-claude.json`, which each container copies to its own HOME at start (`nido-home`),
   so none shares the file Claude Code rewrites. Every start failure the home carried is kept
   settled by the move: no recovery fires for a session of the old machine. The core starts with
   every credential in place; the intake waits, halted, for step 14. `:remote-host` makes the
   devbox's clutches phone the mothership home; brian's `:mothership` names it at its runtime home.
   On the Mac the import's own free-space check reads OrbStack's data disk, whose free space follows
   the Mac's (measured: 131 GB there against 133 GB on APFS) — the preflight measured the Mac's disk
   itself.

   Two failures it names itself. **A repository that does not read** (`NOT READ · …`): something on the
   host wrote it while it was copied. Stop what writes it, take out what the run made, below, and run
   the block again; nothing of the clutch has run. **A core that does not serve** within its bound: the
   import exits 1 with the core's last lines and what to do next, and the block stops there. Fix what
   they name and run the block again, which resumes, or take *The way back*. That is the import; after a
   later upgrade in the sitting, *nido does not come back ten minutes after an upgrade* (*Upgrade by
   image*) has the one command to run. A core its store refused
   stays up serving nothing, and the import starts no container that runs: once what refused it is
   repaired, `docker restart nido-<c>-core` first, then run the block again.

   **The board's data is made before the core first serves.** What the board is worked out from is made
   again from the whole log, by a container of the release that will run (`nido-<n>-data-import`), over the
   home at the path the core has it at and with the paths the import moved: `runtime:import · making the
   board's data from the log`. For brian, whose log is the long one, that takes some minutes; it needs 6 GiB
   of the runtime's memory. Where it cannot be made the import says so (`NOTE the board's data could not be
   made`) and goes on: the core makes it while it serves, and the board shows no rows until then.

   **Check that the first start made nothing anew**, in the rehearsal and on the day: ask
   `nido core:status` as soon as the core answers. Its readings line must not say
   `making the board's data, <n>% done`, unless the import printed the NOTE above. Said without that
   NOTE, the core looked for data of another name than the import made: a fault to report, not a wait.

   Until intake's first pass
   or the first session, the core may also log once that the sessions' heartbeats cannot be read:
   the home comes without their state, and nothing is wrong.

   **Run again after a failure.** Once the import has printed `import · <c> is in, relocated and
   registered — from here a run again resumes` — the home moved in, its files, checkout pointers and
   log relocated, the casualties and declarations placed, the clutch registered — running the same
   block again resumes after it: nothing is copied or streamed again, and it completes the
   credentials, the cutover's settling and the clutch's start. A failure before that line (a copy,
   the stream, the move, a relocation — `import · <c> moved to …` alone is not it) is undone exactly
   by taking out what the run made, then running the block again. (One interrupted while it still copied may be run
   again as it is: the machine volume says which import began there.) Only then: the clutch never ran, so
   its volumes hold nothing the host does not. After that line this removes a clutch that may have
   worked — that is *The way back*, never this:

   ```sh
   docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_RUNTIME_VOLUMES "$R" bb --config /opt/nido/src/bb.edn nido:runtime:down :clutch "$n" :volumes true
   ```

   It removes the clutch's containers, networks, its home on the machine volume with what a failed
   stream left there (`.imports/<c>`), every volume of its own (`nido-<n>-code`, `-ctl`, `-secrets`,
   `-signer`, `-signer-key` — the signing key made for it goes too, and it says so: the next import
   makes another, whose public half is then the one to add)
   and the data volume of each service its projects declare (`nido-<n>-<project>-<service>-data`); it
   names each and says `left`, with why, of one it could not remove — run it again then. `nido-claude`
   and `nido-cache`, which the runtime's clutches share, stay; the old home on the host and the export
   are untouched. An import that finds a conversation file already on `nido-claude` under the same
   name keeps the one modified last and sets the other aside under `~/.claude/projects-set-aside/`
   there, saying how many.

   Commits made in the runtime are signed by a key of the clutch's own, never by one of yours. The
   import made it, inside a volume only the clutch's signer mounts, and printed its public half; this
   prints it again (it makes a key only where there is none, and never replaces one):

   ```sh
   # cutover 7b · signing key
   docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$R" bb --config /opt/nido/src/bb.edn nido:runtime:signer:key :clutch "$n" :user "$(id -u):$(id -g)" && docker exec "nido-$n-cli" nido-sign --check
   ```

   **Add that line to GitHub before anything is pushed from the clutch:** Settings → SSH and GPG keys →
   New SSH key, **Key type: Signing Key** — never an Authentication Key, which would let whatever
   reaches the signer push as you. One key per clutch, each added once. GitHub shows a commit as
   verified where the committer's address (`nido-committer`) is one of your account's. A commit the
   checkouts brought unsigned, or signed by a key of yours, is signed by the clutch's when it is next
   rewritten, or at once, in its worktree: `jj sign -r 'mutable() & mine()'`.

   **Codex, where the clutch's agents use it,** is logged in by you, once per runtime: `auth.json` is
   never carried, because Codex renews its login in place and two machines renewing one would log
   each other out. Run `docker exec -it "nido-$n-cli" codex login --device-auth` and open the page it
   names; the login is kept on the claude volume, which every session and Job reads, and `docker exec
   "nido-$n-cli" codex login status` says whether it holds. Until then every call to Codex fails.

8. **The mothership:** H5 of *The person's machine at cutover* (phonehome over ssh).

9. **brian: its Postgres 18 templates**, seeded by its declaration's `:refresh` from a staging
   dump, as the host's template held staging data. The runtime holds no ssh key to staging, so the
   dump is brought: the newest one brian's tooling left on the devbox (`DUMP` below), or a fresh
   `bb db:dump` run from a host checkout of brian. It is copied onto the clutch's code volume,
   restored into the template `brian` (`pg_restore` as `brian_app`; `brian_test_template` gets the V1
   baseline), and removed:

   ```sh
   # cutover 9 · services · brian
   DUMP=${DUMP:-$(ls -t "$HOME"/backup/*.dump | head -1)} && docker exec "nido-$n-cli" mkdir -p /nido/code/.dumps && docker cp "$DUMP" "nido-$n-cli:/nido/code/.dumps/" && docker exec -i "nido-$n-cli" nido service:refresh :project brian pg :dump "/nido/code/.dumps/$(basename "$DUMP")"; e=$?; docker exec "nido-$n-cli" rm -f "/nido/code/.dumps/$(basename "$DUMP")"; [ $e = 0 ] && docker exec "nido-$n-brian-pg" psql -U user -d brian -tAc 'select count(*) > 1, bool_and(success) from brian.flyway_schema_history'
   ```

   It prints `t|t`: staging's migrations, every one succeeded. Flyway runs every later migration
   at each session's app boot, in the session's own database. Without `:dump` the template is
   brian's V1 baseline and nothing else.

10. **The fukan pin** (*Which fukan answers — the pin*), on every clutch — the mothership and
    brian — a workspace of the fukan `CODE` carried that nobody works in, which the release image's
    `:fukan` alias names (`/nido/code/fukan-pin`), on exactly `$PIN`, the commit the mothership's
    pin holds; the host's workspace record is not carried (forgotten first):

    ```sh
    # cutover 10 · pin
    docker exec -e PIN="$PIN" "nido-$n-cli" sh -c 'set -e; [ -n "$PIN" ] || { echo "fukan pin REFUSED: PIN names no commit"; exit 1; }; cd /nido/code/fukan; if ! jj log -r "$PIN" --no-graph -T commit_id >/dev/null 2>&1; then jj git fetch || { echo "fukan pin REFUSED: $PIN is not in the copied fukan, and fetching fukan from origin failed (above)"; exit 1; }; fi; c=$(jj log -r "$PIN" --no-graph -T commit_id) || { echo "fukan pin REFUSED: neither the copied fukan nor origin holds $PIN"; exit 1; }; [ "$c" != "$(jj log -r "root()" --no-graph -T commit_id)" ] || { echo "fukan pin REFUSED: $PIN names the root commit"; exit 1; }; if [ -d /nido/code/fukan-pin ]; then jj -R /nido/code/fukan-pin new "$c"; else jj workspace forget nido-pin 2>/dev/null || true; git worktree prune 2>/dev/null || true; jj workspace add --name nido-pin -r "$c" /nido/code/fukan-pin; fi; got=$(jj -R /nido/code/fukan-pin log -r @- --no-graph -T commit_id); [ "$got" = "$c" ] || { echo "fukan pin REFUSED: the pin sits on $got, not $c"; exit 1; }; echo "fukan pinned at $c"'
    ```

    It pins the commit the landing's design checks ran on, never whatever fukan's main is at cutover
    time: advancing the pin is a person's act, on purpose (*Advancing the pin*), apart from the move.
    It fetches fukan from origin only when the copied checkout lacks `$PIN` — the devbox's carried
    fukan is older than the Mac's pin — and fails, printing git's own error, when that fetch fails or
    origin holds no such commit; it never falls back to the commit the copy carried. It ends by
    reading back the commit the pin sits on and printing `fukan pinned at <commit>`, refusing when it
    is not `$PIN`. Run again, it moves the pin onto `$PIN` rather than failing on the workspace it made.
    jj warns there that `Name and email not configured … can't be pushed`: a plain `docker exec` carries
    no committer. That is harmless here: the pin's empty commit is never pushed.

11. **The desk:** H4 of *The person's machine at cutover*, for each clutch the Mac tethers — **on
    the Mac**, from the `~/nido-cutover` step 1 made there at the start of the sitting, also in the
    devbox's pass.

12. **Sessions.** On the machine's last clutch, H3 of *The person's machine at cutover* (the shell)
    first. On the Mac that is for revive: the desk opens each revived session's tab with the new
    `nido()`. A brian session's tab comes from the Mac's desk over `ssh -t devbox` into its container
    and uses no `nido()` on either machine, so on the devbox H3 is for the person's own shell there,
    not for revive. Every session the old
    home ran is held as a casualty of the move (`<home>/casualties/cutover-<export time>.edn`, its
    paths the runtime's). Revive brings back, newest first under the memory budget, each one a
    person works in on an open workstream whose worktree was copied, and its conversation resumes
    there:

    ```sh
    # cutover 12 · revive
    docker exec -i "nido-$n-cli" nido session:revive && docker ps --filter "label=nido.clutch=$n" --format '{{.Names}}  {{.Status}}' | sort
    ```

    It lists the clutch's containers, each revived session's among them (`nido-<c>-<project>-<session>`);
    a brian session's app answers at `http://<session>.brian.localhost:<brian's port>/`. Revive
    offers only a session whose worktree was copied: one under `CODE` that is missing is passed by.
    **A session's database is not carried**: the host's per-session clusters stay behind, and each
    revived session comes up on a fresh copy of the template (step 9's staging data), not the
    database its conversation last ran against — work a conversation left in its database (rows it
    wrote, a migration it applied there) is not there. Its worktree, branch and conversation are.
    Tell a conversation that was mid-investigation on its own data so when you resume it. A session's first boot fetches its
    dependencies into the clutch's empty cache volume, and one whose services are not healthy in
    time says `could not be brought up`: it is still owed, and running this step again brings it up
    on the cache the first run filled. A brian `:repl` that was killed while it compiled a git library
    leaves that library half prepared, and every later start takes it as whole: classes of it are not found.
    Remove its class directory (the `:ensure` of `:deps/prep-lib` in its `deps.edn`, under
    `/nido/cache/gitlibs/libs/<library>/<sha>/`) and bring the session `down` and `up`: it is compiled again.

    **What does not come over working, per project** (known, each a follow-up outside this
    cutover):
    - **conversion-service** runs on the release image (it declares no `session.Dockerfile`), which
      carries none of the converters document-service shells out to (pandoc, LibreOffice,
      chrome-headless-shell, Ghostscript, ImageMagick): its `:app` serves, but a conversion fails —
      as on the devbox host today. Its `:ci` and `:docker-test` stay as declared and **fail in the
      runtime** at document-service's test rig's first `docker run`: the CI gate refuses the rig's
      container names (`document-service-test-…`, not `ci-*`) and its `127.0.0.1::8080` publish,
      which it then probes from the runner, where that loopback is the CI Job's own. Making them
      pass is a document-service change (a name prefix, the suite reaching its service by alias),
      a PR to that repository.
    - **brian**: its `:ci` (and so `nido test` in a brian session) needs brian's own change to run
      `ci:stack-lock:test`: under the runtime's seccomp bubblewrap cannot make that suite's pid
      namespace, and brian's main without the change exits 2 ("the tests never started"). With it, the
      suite's worker runs in a container made for that run, from the image `NIDO_CI_IMAGE` names, which
      a session and a CI Job are given: their own. **brian's `nido test` stays red even then**: the
      other suites of `tasks.pid-namespace-test-runner` run from `bb check`, inside brian's checks
      container, whose image has no bubblewrap and which reaches no Docker API, so each exits 2 there.
      That is brian's image, not nido's runtime, so it is so outside nido too: read from
      `ci/Dockerfile.ci`, not run on a host. A change to brian, a follow-up.
      Its Postgres takes at most 1000 connections, for every session's app and tests together, and
      nothing in nido counts them against that or refuses a session for them. Read them yourself
      where connections start being refused:
      `docker exec nido-brian-brian-pg psql -U user -d brian -tAc 'select count(*) from pg_stat_activity'`
      (a few are Postgres's own). Follow-up: a declared service states how its own usage is read, so
      nido can show it.
    - **nido's own in-flight workstreams** (the mothership): a worktree under
      `/nido/code/nido-worktrees/<ws>` whose arc is based on the main from before the runtime
      carries the host-era launcher, and its own `bb nido:test`, `land:check` and `land` run that
      code, which looks for the launchd/systemd/darwin drivers the runtime has none of. Each works
      once its arc is rebased onto the new main (`jj rebase -s <bottom> -d main` in the worktree);
      until then a seat's suite or landing there fails, naming no driver.

13. **The browser is handed the clutch's key**, once per clutch and browser: until then the board
    reads, and every click on it is refused. Run, from the Mac, the clutch's own command — a plain
    `nido` there drives the mothership, and before H3 no clutch of the runtime at all — and open the
    address it prints in the browser you use:

    - brian: `ssh devbox docker exec nido-brian-cli nido ui:open`, once its desk is loaded (step 11);
    - the mothership, after H3: `nido ui:open`.

    It prints one line, `http://localhost:<the clutch's port>/_enter?key=…`; opened, it lands on the
    clutch's board, and what you press there acts. The key stays in that browser: treat the address as
    a password.

14. **Once the board reads right**, its intake fires again:

    ```sh
    # cutover 14 · resume
    docker exec "nido-$n-cli" nido coordinator:resume && docker exec "nido-$n-cli" nido coordinator:status
    ```

15. **After the last clutch on the machine** (H3 done at its step 12), nothing of nido reads
    `~/Code/<project>` any more: the code is on the code volume. Keep the root checkouts until the
    look-back, then remove them — and with them the shell's `git() { … }` guard, which H3 keeps
    until no host jj worktree is left; `~/nido-cutover` stays, the desk runs from it. **Keep the old
    home's `launch/jobs` and `runs`** for as long as the clutch reads them (*History, and its end*,
    above); the rest of the old home is dead data, the way back until the look-back. Nothing of
    `~/.claude` or `~/.codex` is bound into the clutch. A clutch moved to another machine is then
    dropped at its source: `bb nido:clutch:moved-away :name <c> [:host <ssh host of the target>
    :home <its home there>]`.

16. **The first release tag that holds the runtime.** The mothership follows nido's main; brian's
    clutch follows the newest `release/…` tag, and every tag cut before the runtime landed names a
    commit without it. Until a newer one is cut, an upgrade asked for in brian's clutch goes for that
    old release. Nothing there asks for one by itself: a core starts an upgrade only for a landing of
    nido, which only the mothership makes. So brian's clutch, cut over first, stays on the release of its
    step 2 and waits. Its board may say meanwhile that it is not behind: it counts to that old tag.

    The tag is cut once the mothership runs in the runtime and its board reads right (step 14), in its
    cli on the Mac:

    ```sh
    docker exec -i nido-mothership-cli nido release
    ```

    It verifies main's tip first where no verdict stands (the whole suite and the design check), and cuts
    nothing where that is not green. Not from the host's old nido before the mothership's cutover: nothing
    has shown that it can verify the runtime's tree. Then brian's clutch may be upgraded, whenever it
    suits: `ssh devbox docker exec -i nido-brian-cli nido core:upgrade`, whose log names the release it
    exports. It must be the new tag.

Export writes no copy of the home: it names where the home lies and writes the filter the import
streams it with — what is machine-local (session homes, the socket, pid/lock files, checkouts,
cluster data, the desk's record of where the person sits, and the casualties of the host's earlier
reboots: a session lost in one and never revived is not offered again, so revive those you want
before step 3), what the runtime retired (a host's
release directories, per-session state and Postgres clusters, the snapshots cache), the history it
leaves on the host (`tasks.nido-clutch/history-patterns`, every pid, lock and socket file by one pattern rather than a
line each) and the measurements finer than an hour; the sessions registry goes beside it (`sessions.edn`), for the import's casualty record.
A core on its Murmur log is carried whole — `murmur.db`, `control.db` and its blobs — and the
`core.db` it was migrated from is left behind. Every Attempt's record is carried with its exit, less
its pid and lock, and with its logs where it ended within the day before the export. It writes the
credentials it can read (every file of the home's `secrets/`) and a manifest — the manifest keeping a
remote mothership, so a clutch whose mothership lives elsewhere never becomes the target's — and
changes nothing at the source. Import streams the home onto the machine volume
(`<machine>/.imports/<c>/home`, `tasks.nido-clutch/home-in-argv`), then moves it into place by
renames on that volume, and rewrites every path it names under the source's home or a project's
checkout or worktrees — in files (but the metrology series, which keep the names they were measured
under), in every file by which the checkouts' repositories and workspaces name another directory (`tasks.nido-clutch/repository-files`
lists them; hooks, files a git config includes, a remote's `host:path`, what a link among a repository's own files leads to, and a file the working copy around it tracks, or does not say it does not, are left, that last one named: `import · LEFT AS IT IS`; one that cannot be written, on a full disk for example, ends the import with the reason, `import REFUSED`, and nothing is marked done), the links outside a working copy and a session's own inside one, however deep, in the Murmur log's rows and control's columns (`nido.core.store/relocate!`, which keeps each relocated key
canonical), and in the Job specs kept as blobs, which are content-addressed and so relocated as they
are read (`core/relocated.edn`) — to the runtime's (`/nido/code/<name>` as `:code` names them). It
renames each conversation directory on the claude volume (`.claude/projects/<the directory it ran
in>`) to the runtime's path, so `claude --resume` from the relocated directory finds it — a turn
parked at an ask resumes once answered — and rewrites the paths the person's agent files name.
A link inside a working copy is left, since the repository may track it, unless it is a session's
worktree — it lies where a session of the export lay, or directly in a project's worktrees directory —
and git and jj say they do not track it. The import names those left that lead to where a moved
directory was (`import · N link(s) inside … left as they are`): in a
worktree of nido's these are the harness's links into brian, which resolve once the worktree is
rebased onto the main whose links name `/nido/code/brian`. A
Job the old core had admitted and not started starts in the runtime in its relocated directory; one
whose Attempt the host retired with its exit written is recorded with that outcome; one whose
Attempt ended writing none is recorded failed, its launcher gone, for its conductor to decide.

`dev/runtime/verify-cutover.sh <copied home>` is the rehearsal: it runs the `# cutover` blocks above
— read from this file, as written — on a **full** copy of a live home (`dev/runtime/copy-home.sh
<live home> <dest>` makes one, reading the live home only: every file the export would read, APFS-
or reflink-cloned where the filesystem can, so the copy costs no disk; the core's stores by sqlite's
online backup), with the names pointing at throwaway things: the copy in a scratch machine directory,
a scratch checkout of the working tree, the runtime clutch `nido-build-…`, scratch clones of the
`CODE` checkouts. So the export and import meet the home's real size and the preflight reads the
real numbers. A copy's retire touches no service and ends no process (its records name the live
home's), and its credentials step reads nothing of the host: the copy carries stand-ins. It checks
each step's effect, that the history stays on the host and is mounted read-only, that every
workstream the copy holds open is on the board, that a command Job written into the copy's log
before the export runs after the import in its relocated directory, that the revived sessions serve,
that a clutch already there and a `CODE` whose paths would not follow refuse the import with nothing copied, that an ssh key reads
as it did, that a hook named by the person's home directory runs, that a repository without a commit and
two of one bundle's name come out or are named, that a second import beside one is refused and one cut off
taken over, that no link outside a working copy leads to a checkout's old place, that a hidden edit and a deep worktree come out, and — on brian — two readings. brian declares no canvas, so its `nido:design:check` answers that it has
no design and reads nothing through any fukan; the rehearsal checks only that it answers. What it
checks for real is a fabric liveness reading of brian, run as a Job of the clutch through brian's own
`:fukan` alias — a git dependency on fukan at the commit brian's `deps.edn` names (ed78c1a1 on
2026-12-22), not the clutch's pin — which must answer `:status :read`. (The reading's own record of
which fukan answered reads `:unread` in the runtime today — `clojure -Spath -M:fukan` fails in the cli
container, with no stderr — so that commit is read from brian's `deps.edn`, not from the reading.) The pin (step 10) is what nido's
own design check reads, checked on the mothership's copy. On the brian copy the rehearsal also restores
the real staging dump (step 9) and checks it, and revives a casualty with brian's private deps: those
need a real GitHub token, which it places only on the scratch clutch's secrets volume, by fd (as
`verify-sessions.sh` does), removed with the clutch at its end. It ends by
taking *The way back* as written — down, the code and the records out, then the removal — lists what
volumes of the clutch are left (none), and checks that step 7 on the old export is refused; the host's
services, shell and desk it leaves alone. `dev/runtime/verify-retire.sh` rehearses the retire itself
against stand-in services and processes.

## Landing nido outside the runtime

**Landing from a host checkout, before cutover.** Until a clutch runs in nido's runtime, nido lands
from a host checkout — the change that moves it into the runtime included. Outside the runtime
`bb nido:land` and `bb nido:land:check` register the test harness's Enclosure driver
(`nido.boot.jobs/harness-outside-runtime!`), as `bb nido:test` does, so their Jobs — the landing's own,
the check's fukan readings, the suite — run as process groups of the host, recorded by the core the
checkout's home is served by (on the Mac today, the mothership's host core). No core admits
its push, and after it the landing leaves no upgrade owed, asks no core for one, takes no lock of the host's home, and neither rebases `~/Code/nido` nor runs
anything there: it prints `land · core not upgraded · this landing ran outside nido's runtime … ~/Code/nido
and the host's services were left as they are` and `do not rebase ~/Code/nido or run core:upgrade on the
host: the cutover's sitting has begun`, and the host's services keep the release they run until the
cutover's retire. Land with `bb nido:land` in the worktree — this tree's own verb — never with the host's
`nido land`, which runs `~/Code/nido`'s older landing: that one rebases `~/Code/nido` onto the new main
after its push and restarts the host's services from it, so this tree's `land:check` refuses it before
anything is pushed ("a nido that predates its runtime is landing this tree"). When `land:check` refuses for want of a review ("no review has seen the
change as it is"), run the way out it names from the same checkout: `bb nido:review:loop` (and
`bb nido:review:design` where the design is owed) registers the same driver, so its own :review Job
and every judge, lens and fixer it opens run on the host, recorded by that same core; then
`bb nido:land:check` and `bb nido:land`. `dev/runtime/verify-land-host.sh` lands a follow-on change
from a fresh host clone onto a scratch bare remote — land:check's refusal, the review it names, the
green check, the push — over a scratch home with a core of its own (on macOS started from main's
release, as the live host core runs), to show it. `dev/runtime/suite-scratch.sh` runs the full suite
that way, on a machine whose one clutch home is a live clutch's. `DOCKER=none sh
dev/runtime/suite-scratch.sh` runs it where Docker does not answer, as in a Job container; the calls it
counts at the end are the run's own, one as it admits each child, never a test's.

## The way back

Giving a clutch back to the host it came from, until the look-back deletes the old home's dead data.
The import streamed the old home and never moved or changed it, so the host's services start again on
exactly what they left at step 3. **What the clutch did in the runtime since is not on the host**, and
nothing carries it there by itself:

- commits it did not push and edits it did not commit, on `nido-<c>-code`;
- its workstreams' records and ledgers, and the core's log — every workstream opened, advanced, landed
  or closed since — in its home on `nido-machine`. The host's board shows them as they stood at
  step 3: what landed since reads as still open there, and is yours to close;
- its conversations, on `nido-claude`: `claude --resume` on the host does not find them;
- its sessions' databases, on its Postgres's data volume, and any credential stored since, on
  `nido-<c>-secrets`;
- its signing key, on `nido-<c>-signer-key`: the host signs with yours, as before.

So the way back removes no volume: until *back · remove*, below, all of it is still there to read.
Before step 7's import there is no clutch in the runtime: then only *back · host* applies (and
`rm -rf "$X"` where step 4 made it).

Every command runs from the host's own shell — neither the old wrapper nor the cli container a down
removes is needed. In a new terminal, days later, set the names first (the mothership's; on the
devbox `c=brian`); each block stops, naming the one missing, without them:

```sh
c=mothership; n=$c; M=$HOME/.nido; X=$HOME/nido-cutover-$c
```

**Down, first**, so the two never run at once. It ends the clutch's running turns and sessions, and
keeps every volume. The release image it runs, which the blocks after it need and no container names
once this one is through, is noted in `$X-back/image`, by its content id:

```sh
# cutover back · down
mkdir -p "${X:?}-back" && { docker inspect -f '{{.Image}}' "nido-${n:?}-core" > "$X-back/image.new" 2>/dev/null && mv "$X-back/image.new" "$X-back/image"; I=$(cat "$X-back/image"); } && docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_RUNTIME_VOLUMES "$I" bb --config /opt/nido/src/bb.edn nido:runtime:down :clutch "$n"
```

**The code out**, off the code volume into `$X-back/<repository>.bundle`:

```sh
# cutover back · code
I=$(cat "${X:?}-back/image") && docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -v "nido-${n:?}-code:/nido/code" -v "$X-back:/out" --entrypoint sh "$I" /opt/nido/src/dev/runtime/code-out.sh /out
```

It reads every checkout and worktree there and takes, per repository, all that no remote's main
branch held when the volume last fetched it. A pushed branch is taken too, since it may have been
deleted at the remote since. It names each branch and each head of work — an uncommitted edit,
untracked files included, as a commit of its own (`work-<commit>`) — and each `git stash`
(`stash-<n>`), and counts the branches only a remote had (`remote/<remote>/<branch>`). Ignored files
are in none. An edit git was told not to look for (`assume-unchanged`, `skip-worktree`) is; so is a
worktree, however deep it lies. A repository with no commit yet comes as one holding its files. No bundle is written over another's:
of two repositories whose directories flatten to one name (`a-b` and `a/b`) the second is not taken, and the
command that takes it alone is named. Run again, or on a later move, it keeps the bundle that
was there under `$X-back/earlier/`, dated. What it did not take it names `NOT TAKEN` and exits 1: that is then only on the
volume. Then into the host's clones, each under `from-runtime/`, touching no branch or working copy
there; a bundle asks of the clone only commits of the remote's main:

```sh
for b in "${X:?}"-back/*.bundle; do p=$(basename "$b" .bundle); git -C "$HOME/Code/$p" fetch -q origin && git -C "$HOME/Code/$p" fetch "$b" '+refs/heads/*:refs/heads/from-runtime/*'; done
git -C "$HOME/Code/<project>" log --oneline --glob='refs/heads/from-runtime/*' --not origin/main     # what came
git -C "$HOME/Code/<project>" stash apply from-runtime/stash-0     # a stash back onto the working copy, where one came
```

**The records out**, to read — nothing takes them into the host's home, which has gone its own way
since step 3 — the ledgers and every other file of the home's `projects/`, into `$X-back/projects`:

```sh
# cutover back · records
I=$(cat "${X:?}-back/image") && docker run --rm -u "$(id -u):$(id -g)" -v nido-machine:/v/machine:ro -v "$X-back:/out" --entrypoint cp "$I" -R "/v/machine/homes/${n:?}/projects" /out/
```

**The host's services back**, on the machine the clutch left. The retire's record goes first: it
says nothing of the clutch runs there. On the Mac:

```zsh
rm -f "${M:?}/homes/${c:?}/retired-host.edn"
for r in core intake dashboard; do p=dev.nido.$c.$r.plist; mv ~/Library/LaunchAgents/retired-nido/$p ~/Library/LaunchAgents/ && launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/$p; done
launchctl print gui/$(id -u)/dev.nido.$c.core | grep 'state = running'
```

On Linux:

```sh
rm -f "${M:?}/homes/${c:?}/retired-host.edn"
systemctl --user enable --now "nido-$c-core.service" "nido-$c-intake.service" "nido-$c-dashboard.service"
systemctl --user is-active "nido-$c-core.service"
```

The host's core makes its relations again from its log, in the background, while it serves: for
brian some minutes, whose effect on the other checks has not been measured.

On the devbox, where step 3c set brian's old undo files aside, put them back:
`python3 "$HOME/nido-cutover/dev/runtime/undo-aside.py" "$HOME/Code/brian" "$HOME/nido-cutover-undo" --back`.

The retire ended the sessions' services too: bring each up as you need it (`nido session:up`, by the
wrapper restored next).

**Phonehome, while only one of the two clutches is back.** A clutch on its host phones home from its
host home, and one in the runtime from the machine volume; the mothership's `:remotes` names one of
the two for each machine. With brian back on the devbox's host and the mothership still in the
runtime, drop the `:volume` from the devbox's entry in `/nido/machine/clutches.edn` and set its
`:machine` to the devbox's `~/.nido`, written out in full; put both back when brian is imported again. With the
mothership back on the Mac's host and brian still in the runtime there is no such edit: the host's
older fetch reads a directory, never a volume. Meanwhile messages wait in the outbox they were
written to: none is lost, and none arrives.

**The shell and the desk**, where H3 and H4 were done. Without the shell's, `nido` still asks a cli
container that is gone. Each restores the backup that step made, so an edit of yours to that file
since is lost: `diff` the two first.

```zsh
[[ -f ~/.zshrc.before-nido-runtime ]] && cp ~/.zshrc.before-nido-runtime ~/.zshrc        # H3; a link keeps being one
[[ -f ~/.bashrc.before-nido-runtime ]] && cp ~/.bashrc.before-nido-runtime ~/.bashrc     # H3, the devbox
```

```zsh
# H4, on the Mac, for a clutch of either machine
launchctl bootout gui/$(id -u)/dev.nido.desk.${c:?} 2>/dev/null
p=~/Library/LaunchAgents/dev.nido.desk.$c.plist
if [[ -f $p.before-runtime ]]; then mv $p.before-runtime $p && launchctl bootstrap gui/$(id -u) $p; else rm -f $p; fi   # none kept: H4 made the first one
```

Then open a new terminal, and restart every live `claude` there. H1 and H2 stay: neither is in the
host clutch's way.

**A later try**, whenever it comes, starts again at **step 3**: the host's services have run since,
so the retire is owed again, and the export after it is a fresh one. In a new terminal set all of
step 1's names first (*The names*; those above are only what the way back reads), and run step 2 again
where `echo "$R"` prints nothing or the runtime no longer holds that image (`docker image inspect "$R"`). It needs the first try's clutch
gone — the import refuses while the runtime holds one another export moved in, before it copies
anything — and this is the step that deletes it, with everything listed at the top of this section
that you did not take out. Read `$X-back` first:

```sh
# cutover back · remove
I=$(cat "${X:?}-back/image") && docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_RUNTIME_VOLUMES "$I" bb --config /opt/nido/src/bb.edn nido:runtime:down :clutch "${n:?}" :volumes true && rm -rf "$X"
```

It removes the clutch's home on the machine volume, its own volumes, its signing key with them (remove its
public half from GitHub's signing keys; what it signed there stays verified), its declared services' data
volumes and the old export (which holds its credentials); one it says it `left` it names with why, and
running it again finishes. The conversations stay, on `nido-claude`: the later import keeps, of two
files of one name, the one written last, and sets the other aside. An export kept from the first try
is no way in: the import refuses it (`runtime:import REFUSED · … records its home as moved in, but the
runtime's machine volume holds no home …`).

## The person's machine at cutover

The cutover's steps name these by their letter. Each is the person's to run, on their own machine,
with a check that it took. Nothing in nido applies them: they change the person's dotfiles and system
config.

**H1 — the runtime host, once, before the first clutch.** BuildKit's whole control API is behind
`/grpc`, which a gate passes unread, so what a build may ask for beyond an ordinary step is the
daemon's to refuse. It knows three such things (moby 29, `builder.entitlements`):

| entitlement | the daemon's default | what a build granted it gets here |
|---|---|---|
| `network-host` | on | steps on the runtime host's own network: every published loopback port, and the clutches' networks |
| `security-insecure` | off | steps with every capability and no confinement: root on the runtime's host |
| `device` | on | any device a CDI spec on the host names (`/etc/cdi`, `/var/run/cdi`); with no spec there, none |

All three are stated, so no default decides. Until `network-host` is refused, the CI gate refuses CI's
BuildKit builds; that is the only one of the three a gate asks the builder about. Merge the setting into the daemon's
config, keeping every key already there:

```zsh
# Mac (OrbStack)
f=~/.orbstack/config/docker.json; [[ -s $f ]] || echo '{}' > $f
[[ -e $f.before-nido ]] || cp $f $f.before-nido      # the original, kept once: a second run changes nothing of it
jq '.builder.entitlements += {"network-host": false, "security-insecure": false, "device": false}' $f > $f.new && mv $f.new $f && orb restart docker
orb config set memory_mib 40960          # the runtime's memory (design: 40 GB), from OrbStack's next start
orb stop && orb start                    # stops every container and machine OrbStack runs, then starts it

# Linux (the devbox)
f=/etc/docker/daemon.json; sudo test -s $f || echo '{}' | sudo tee $f >/dev/null
sudo test -e $f.before-nido || sudo cp $f $f.before-nido
sudo sh -c "jq '.builder.entitlements += {\"network-host\": false, \"security-insecure\": false, \"device\": false}' $f > $f.new" && sudo mv $f.new $f && sudo systemctl restart docker
```

Check — a host-network build is refused before its step runs (before the setting it gets as far as
running it, `"/bin/sh -c true" did not complete`). It names `buildx`: a bare `docker build` with no
plugin falls back to the classic builder, which knows no entitlements:

```bash
printf 'FROM scratch\nRUN true\n' | docker buildx build --network host --no-cache - 2>&1 | grep -i 'network.host.*not allowed'
docker info -f '{{.MemTotal}}'          # Mac: about 42000000000 (40 GiB less the VM kernel's share)
```

Once a clutch runs, each of its gates asks its builder the same way and logs the first answer whatever
it is, then each that differs: `nido gate: builder network-host refused` is the one that lets CI build
(`docker logs nido-<c>-ci-gate 2>&1 | grep 'builder network-host'`). `allowed` means the setting has
not taken; `unknown` means the builder could not be asked, with the client's last line saying why.

**H2 — the devbox only, before its first clutch: Docker's data root onto the XFS volume.** Every
named volume — a project service's data, brian's PG18 template and every session's clone of it —
lives under Docker's data root, and a clone shares blocks only on a filesystem that reflinks. The
devbox's `/var/lib/docker` is ext4; `~/.nido` is XFS with reflink. (OrbStack's volumes are btrfs and
already reflink: nothing to do on the Mac.) Stopping the daemon stops every container on it:

```bash
sudo du -sh /var/lib/docker; df -h /home/$USER/.nido        # it fits, with room for the template's clones
f=/etc/docker/daemon.json
sudo systemctl stop docker.socket docker &&
  sudo mkdir -p /home/$USER/.nido/docker &&
  sudo rsync -aHAX --numeric-ids /var/lib/docker/ /home/$USER/.nido/docker/ &&
  { sudo test -e $f.before-data-root || sudo cp $f $f.before-data-root; } &&
  sudo sh -c "jq --arg d /home/$USER/.nido/docker '.[\"data-root\"] = \$d' $f > $f.new" &&
  sudo mv $f.new $f &&
  echo "data root moved"
sudo systemctl start docker                                  # always: on the new root, or — if a step above failed — on the old one
```

The steps chain with `&&`: a copy that fails (a full XFS volume) or a `jq` that fails (its output
goes to `$f.new` inside one `sh`, so its own exit status is the step's — never a `tee`'s) leaves
`daemon.json` as it was, and the daemon starts again on `/var/lib/docker`; only `data root moved`
printed means it moved. H1's writes are the same: a new file only once `jq` succeeded.
H2 copies `/var/lib/docker` alone — volumes and containers' state. Images and BuildKit's cache stay
in containerd's own store (`/var/lib/containerd`, the daemon's containerd snapshotter, on `/`): they
need no reflink, and they are not what the preflight counts against the XFS volume. Once it serves, `/var/lib/docker` is the way back; remove it only after the
look-back.

Check — the data root, its filesystem, and a clone in a volume:

```bash
docker info -f '{{.DockerRootDir}}'                          # /home/<you>/.nido/docker
sudo stat -f -c %T "$(docker info -f '{{.DockerRootDir}}')"  # xfs
docker run --rm -v nido-reflink-probe:/d --entrypoint sh eclipse-temurin:21-jdk-noble -c \
  'stat -f -c %T /d; head -c 1048576 /dev/urandom > /d/a && cp --reflink=always /d/a /d/b && echo reflink-ok'
docker volume rm nido-reflink-probe                          # it printed xfs, reflink-ok
```

**The devbox's `containers.slice`.** Its Docker daemon puts every container that names no other cgroup parent into
that slice, which has a limit of its own: `MemoryMax` 40G, swap 2G. From the cutover on these stand in it: the
clutch's core, intake, dashboard, cli, gates and signer; brian's Postgres, capped at 8 GiB, and its
document-service, at 6 GiB; and image builds, during which the slice rose by up to 7.8 GiB. Beside them stands
whatever else you start in Docker by hand. Jobs, sessions and the containers of a CI run are not in it (`nido-jobs.slice`,
`nido-sessions.slice`). At the limit the kernel ends a process in the slice, though the machine has memory left. What
it holds, and its limit:

```bash
cat /sys/fs/cgroup/containers.slice/memory.current /sys/fs/cgroup/containers.slice/memory.max
```

**H3 — the shell, once the last clutch on the machine is imported, before its sessions are
revived.** Until then the old `nido()` still drives the host's clutches; from then on the desk's
tabs for that machine's sessions run the new one (`nido shell …`), which revive's tabs need. The person edits their own rc files; nido never does. Where
`~/.zshrc` is a link (a dotfiles checkout), edit the file it points at.

1. Back up: `cp -L ~/.zshrc ~/.zshrc.before-nido-runtime` (on the devbox also
   `cp ~/.bashrc ~/.bashrc.before-nido-runtime`, whose `nido()` is a bash port of the same wrapper).
2. Delete the host-era blocks, each a whole statement with the comment above it:
   - the clutch's home: `[[ -d ~/.nido/homes/mothership ]] && export NIDO_HOME=…` on the Mac,
     `export NIDO_HOME=$HOME/.nido/homes/brian` on the devbox (it names a home the host no longer
     runs);
   - the `nido() { … }` that writes `.last-cd` and runs `bb nido:tui` (on the devbox, in
     `~/.bashrc` too);
   - the tab-title hook: `zmodload -F zsh/stat b:zstat`, `typeset -gA _nido_titles`,
     `typeset -g _nido_titles_mtime= _nido_tab_owned=`, `_nido_tab_title() { … }` and
     `add-zsh-hook precmd _nido_tab_title` (the desk names tabs now);
   - the kickoff hook: `_nido_kickoff() { … }` and `add-zsh-hook precmd _nido_kickoff`;
   - **not yet** the `git() { … }` guard: the image's shells carry it, where the jj worktrees now
     are, but the host's own jj worktrees (`~/Code/<p>-worktrees`, kept until the look-back,
     step 15) still bind a bare `git` to their parent repo; delete it at the look-back, with them;
   - the Notion export: the whole `if (( $+commands[security] )); then … fi` that reads
     `_nido_notion_token`, the `[[ -n "$_nido_notion_token" ]] && export NOTION_TOKEN=…` line and
     `unset _nido_notion_token` (the core hands the token to every container) — the `if` whole,
     never only its lines naming the token, which would leave an empty branch.
3. Add, in `~/.zshrc`, the clutch the host's `nido` drives — `export NIDO_RUNTIME_CLUTCH=mothership`
   on the Mac, `export NIDO_RUNTIME_CLUTCH=brian` on the devbox — and after it the new `nido()`
   (*The `nido` command on the host*).

Check, in a new terminal:

```zsh
zsh -n ~/.zshrc && echo syntax-ok
grep -nE '^ *(git|nido|_nido_tab_title|_nido_kickoff)\(\)|_nido_notion_token|_nido_titles|\.last-cd|export NIDO_HOME' ~/.zshrc
                                                 # the new `nido() {` line, and the guard's `git() {` line, which stays: nothing else
whence -w git _nido_tab_title _nido_kickoff      # git: function (the guard, kept until step 15), the other two: none
whence -f nido | grep -c 'nido-$NIDO_RUNTIME_CLUTCH-cli'   # 1
print -r -- "${NOTION_TOKEN:+set}${NIDO_HOME:+home}"     # an empty line
nido clutch:list                                 # answered by the clutch's cli container
```

On the devbox also `bash -n ~/.bashrc && ! grep -n '\.last-cd' ~/.bashrc && echo bash-ok`.
Restart every live `claude` the person runs on the host: a Claude Code shell snapshot keeps the
functions it started with.

**H4 — the desk, for each clutch the person's Mac tethers.** From the checkout of the landed commit
the cutover made (`~/nido-cutover`) — the desk runs there under the host's `bb`:

```zsh
cd ~/nido-cutover
bb nido:desk:install :clutch mothership                                     # this Mac's runtime
bb nido:desk:install :clutch brian :host devbox :dashboard-port <brian's port>   # the devbox's
```

`<brian's port>` is the first port of brian's band on the devbox: the import prints it (`import ·
registered brian band [<first> <last>]`), and `nido clutch:list` in a terminal on the devbox lists every clutch's band.

Each writes `~/Library/LaunchAgents/dev.nido.desk.<c>.plist` for the runtime form
(`bb nido:desk :container nido-<c>-cli`, with `:host`/`:dashboard-port` for another machine's) and
keeps a different plist it replaces beside it once, as `dev.nido.desk.<c>.plist.before-runtime` —
the way back. It loads nothing: it prints the two commands that do, and run them:

```zsh
launchctl bootout gui/$(id -u)/dev.nido.desk.<c> 2>/dev/null; launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/dev.nido.desk.<c>.plist
```

Check, once the clutch's cli container runs:

```zsh
launchctl print gui/$(id -u)/dev.nido.desk.<c> | grep 'state = running'
tail -n1 ~/Library/Logs/nido-desk-<c>.log
# [desk] reading the effects of nido-<c>-cli   — connected (or a `performed …` line after it);
# `could not start the connection` or `ended (exit …)` last means it is not
```

The plist runs babashka by its own path (a version manager's `bb` shim is passed over: a
LaunchAgent has no shell's activation) with a PATH reaching `docker` and `ssh`, from the checkout it
was installed in — so `~/nido-cutover` stays as the desk's code after the other host checkouts are
retired; to move it, run `desk:install` again from another checkout and reload. The desk runs on the
host in no Enclosure, whatever host-era home the Mac still holds. `:dir <directory>` writes the
plist there instead of `~/Library/LaunchAgents` (the rehearsal's).

**H5 — phonehome over ssh, for a mothership with `:remotes`.** The mothership's intake fetches each
remote machine's outboxes over ssh from its container, where HOME holds no `~/.ssh`: the clutch's
ssh config, key and known hosts are its credentials (*A mothership on another machine*).
On the Mac, once the mothership is imported, for its remote `devbox`:

```zsh
c=mothership r=devbox
hn=<an address of $r the runtime reaches>   # on this Mac the Tailscale name in ~/.ssh/config's `Host devbox`,
                                            # not the direct link its `Match` picks: OrbStack's VM does not route that
us=$(ssh -G $r 2>/dev/null | awk '$1=="user"{print $2}')
ka=$(ssh -G $r 2>/dev/null | awk '$1=="hostkeyalias"{print $2}')
{ print "Host $r"; print "  HostName $hn"; print "  User $us"; [[ -n $ka ]] && print "  HostKeyAlias $ka" } |
  docker exec -i nido-$c-cli nido runtime:secret:put nido-ssh-config
docker exec -i nido-$c-cli nido runtime:secret:put nido-ssh-key < ~/.ssh/id_ed25519
ssh-keygen -F "${ka:-$hn}" | grep -v '^#' | docker exec -i nido-$c-cli nido runtime:secret:put nido-ssh-known-hosts
```

The key goes by value on stdin, never in an argv, and is kept with its final newline. Check —
the address reaches the remote's sshd, and ssh from the intake container as the clutch's uid:

```zsh
docker exec -w /opt/nido/src nido-$c-intake bb --config bb.edn -e "(require '[nido.platform.phonehome]
  '[nido.boot.launcher :as l]) (l/bind!) (prn (#'nido.platform.phonehome/ssh! \"$r\" \"echo ssh-ok\"))"
```

A failure reading `No user exists for uid …` is an image without `nido-nss`; `Host key verification
failed`, a known-hosts line for another name than `HostKeyAlias`/`HostName`.
`dev/runtime/verify-phonehome.sh` (`REMOTE=devbox REMOTE_HOSTNAME=$hn`) rehearses all of it in
throwaway resources: the credentials put by `runtime:secret:put` on a scratch clutch's secrets volume,
then the intake's phonehome poll, as this machine's uid, fetching a scratch outbox on the remote over
ssh — from a plain machine directory and from the remote runtime's machine volume.
