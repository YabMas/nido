# nido's runtime

What runs in nido's container runtime and how: a clutch's own containers, its Jobs and its sessions,
its gates, networks, volumes and credentials, what the runtime keeps apart and what it does not, and
how a clutch is upgraded. Read it before changing any of that, and before starting, upgrading or
repairing a clutch by hand.

A section named in italics is in this document, or in `docs/reference/cutover.md` (*The person's
machine at cutover*, with its steps H1 to H5) or `CLAUDE.md` (*Session lifecycle*).

## The `nido` command on the host

On the person's machine `nido` forwards into the clutch's cli container (`NIDO_RUNTIME_CLUTCH`
names the clutch). It needs no checkout of nido on the host: every verb runs in the release the
clutch runs.

```zsh
nido() {
  local c=nido-$NIDO_RUNTIME_CLUTCH-cli t=(-i)
  [[ -t 0 && -t 1 ]] && t+=(-t)      # a terminal gets one: the cli's questions need a console
  if [[ "$1" == shell ]]; then
    # a shell in a session's container: `nido shell :project <p> <s> [-- cmd …]`
    local -a verb cmd; local seen=0 a line container dir user
    for a in "${@:2}"; do
      if (( seen )); then cmd+=("$a"); elif [[ $a == -- ]]; then seen=1; else verb+=("$a"); fi
    done
    line=$(docker exec -i "$c" nido session:shell "${verb[@]}" | tail -n1) || return
    IFS=$'\t' read -r container dir user <<<"$line"
    [[ -n $container && -n $dir ]] || { print -u2 "nido shell: $line"; return 1; }
    [[ -n $user ]] && t+=(-u "$user")
    if (( seen )); then docker exec "${t[@]}" -w "$dir" "$container" "${cmd[@]}"
    else docker exec "${t[@]}" -w "$dir" -e TERM="${TERM:-xterm-256color}" "$container" bash -l; fi
  elif (( $# == 0 )) || [[ "$1" == tui ]]; then
    docker exec -it "$c" nido tui "${@:2}"
  else
    docker exec "${t[@]}" "$c" nido "$@"
  fi
}
```

Verbs run in the cli with no session cwd to resolve, so name it: `:project <p> <session>`. Inside
`nido shell` the session's own verbs resolve it from the cwd as before.

## Jobs in containers — nido's runtime

nido runs in a container runtime (OrbStack on a Mac, Docker on Linux) from one image,
`resources/runtime/Dockerfile`: the same toolchain on every machine and architecture (bb, the
Clojure CLI, jj, git from a snapshot of the git-core PPA, the agents, `clj-nrepl-eval`, the docker CLI with buildx,
tini), with `NIDO_RUNTIME=1` set. Every file it fetches is of a pinned version and checked against a
SHA-256 for each architecture before it runs. nido's tools of more than one file (node, the npm
packages, the Clojure CLI, `clj-nrepl-eval`, Cozo's library) lie under `/opt/nido/tools`, with
`/opt/nido/bin` last on `PATH`, and `/usr/local` is left to a project's session image, which unpacks
its own node or Clojure there. What npm installs is locked in
`resources/runtime/npm-package-lock.json` (bump `npm-package.json`, then `npm install
--package-lock-only` on a copy named as npm names them). A release is that image plus nido's source at one commit and its
dependencies fetched (`release.Dockerfile`), tagged `nido:<commit>`:

```
bb nido:runtime:image:build [:only base | :only release :base sha256:<id>] [:commit c] [:id-file f]   # through the gate in the runtime
```

**In the runtime every Job is a container.** Where `NIDO_RUNTIME=1`, the Enclosure port's container
driver (`nido.platform.enclosure.container`) encloses every `:job` Enclosure, and an `:operator`
Enclosure is the container the process already runs in (read, never started). A Job's container is
started detached — `docker run -d --init`, labelled `nido.enclosure`, `nido.clutch` and
`nido.attempt`, capped — from the release image (`NIDO_CONTAINER_IMAGE`), as the clutch's user,
with the clutch's named volumes at fixed paths (machine `/nido/machine`, code `/nido/code`, cache
`/nido/cache` with its `m2` at `/nido/user/.m2`, and the claude volume's `claude`/`codex` directories under a tmpfs HOME at
`/nido/user` — never ctl or secrets; `NIDO_RUNTIME_VOLUMES` names them) and its environment passed by name. Its outcome
is the exit its wrapper writes in the run directory in the clutch's home, else the runtime's
(`docker inspect`). Ending one stops it and keeps it; it is removed only once its Attempt's outcome
is recorded, and the reaper removes any exited labelled container whose Job has ended. Because a
Job's container outlives whoever started it, a core that starts again takes back every Job whose
Attempt still runs (or has exited unrecorded) in one, and records its outcome. A `:session`
Enclosure — a person's chat in a session's container — is the processes carrying its id
(`NIDO_ENCLOSURE`) in the container it was made in: ending it ends them and leaves the container
running. Outside the runtime no driver encloses — nido runs in its runtime. The test suite runs in a Job
container like any other Job, and registers a process-group driver of its own
(`nido.test.enclosure-driver`), which wins there over the container driver: the suite's own
children are process groups of its container, sharing its files.

**nido's Docker gate** (`nido.platform.docker-gate`, `bb nido:runtime:gate`) is how the core,
intake, the upgrader and a verb's container reach the runtime's socket: an HTTP proxy that passes
only what it knows. The endpoints, the parameters each takes and every key of a JSON body are lists
(`nido.platform.docker-api`), read letter for letter: anything else is refused by name, so a client
that needs a new field gets it by adding that field there, with the rule it falls under. A request
is read one way or refused (`nido.platform.plain-http`), and what reaches the runtime is the gate's
own writing of what it judged, on one connection per request; a client's further bytes pass only once
the runtime's answer has taken the connection over (an attach, an exec, a build session). It refuses any container create asking for privilege, added
capabilities, a namespace of the host's, devices, an unconfined profile, a bind mount outside its
allowlist, a negative out-of-memory score, a disabled out-of-memory kill or a cgroup parent but
nido's own slices, and acts only on containers labelled for its clutch. It reads who asks off the
labels of the container on the API network the request comes from, never its name: only the clutch's core and its upgrader
create, rename to or act on (but to read, or to put one an upgrade set aside back) the clutch's own
containers (`nido-<c>-core|intake|dashboard|cli|upgrade`), create a container on the API network, or
build, tag, pull or remove a release or census image; intake and a verb's container do none of it.
A caller that is no container of its clutch on that network is answered nothing but the CLI's
handshake, reads included.
No caller takes a gate's name, and no route of a gate's replaces one. Its CI mode manages only `ci-*`
containers (created and renamed only under such a name), caps each as a Job is (memory, out-of-memory
score, the Jobs' cgroup parent), refuses binds outside the CI checkout, and rewrites those under it
onto the code volume. It copies files into and out of the asker's own containers (`docker cp`), which
the clutch's gate refuses, and gives a container that asks for the host's ipc namespace (`ipc: host`,
which brian's compose files say) one of its own, of the `shm_size` beside it: a rewrite, so a project's
CI runs as it is written: brian's `bb ci` with one setting of its own in our declaration,
`BRIAN_CI_LAB_BAND=1`, since no container has `systemd-run --user`. A bind whose source is not there
yet it has made, as Docker makes one, by a container of the gate's own image that mounts nothing but
the asker's own directories; a long-form bind that does not ask for that keeps failing, as Docker's
does. What it creates it labels with whose it
is (`nido-ci.owner`) and which container asked (`nido-ci.by`). A CI Job killed before its own teardown
leaves its `ci-*` containers, networks and volumes: the core removes them before it removes the ended Job's container,
those the worktree's Jobs made and never the session's own, only once no other CI Job of that
worktree is left to end, and none starts while it does. It sets no deadline, so builds, logs and attaches stream through. A Job's
container never reaches it.

**What a CI's containers may take.** A project's CI command declares the most memory one of its containers
may take, `:cap "20g"`; the CI gate holds each to it, or to less where the container asks for less. A
project that declares none gets 12 GiB. The core reads the cap from the clutch's `session.edn` as it starts
the CI Job, never takes it from who asks and never lowers it to fit, and puts it on the Job's container as the label `nido.ci-memory`, the one place the gate reads it. No
container CI creates may carry a `nido.*` label, and a container's labels never change, so a run cannot
raise its own cap. The CI Job's own container does mount the clutch's home, `session.edn` with it, so what
runs there could edit the declaration a later run is held to.

**How many at once.** `:each {:cores 3 :memory "9g"}` says what an ordinary one of its parts takes. The
command finds in `NIDO_AT_ONCE` how many the runtime holds now, one of `:cap` and the rest of `:each`, for
its `:cmd` to pass on (brian's: `bb ci --max-parallel "$NIDO_AT_ONCE"`); the run's log says the figure and
what it came from. The Job requests that same memory of admission, all of it, and what its containers use
counts as used by it, so nothing else is started into the room they have yet to take. Where that memory,
the 4 GiB admission keeps free and what the clutch's always-on containers take are more than the runtime
has in all, the Job is refused at once with those figures: give the runtime more memory. What fits in the
runtime but not beside what runs now waits.

**A judge's Job only reads, and its container is what holds it.** The Job of a `:read-only` agent call —
every review judge, Claude's or Codex's — mounts the machine, code and cache volumes read-only. On them it
writes only its Attempt's directory and, for Codex, the file of its answer; beside them its own HOME and
`/tmp`, and the home of the agent it runs (`.codex` or `.claude`, never the other's). It is on Docker's
default network and not the clutch's; it mounts no
signer, holds no Job token and no GitHub or Notion credential, and finds the cores' directories empty.
Codex runs there with `-s danger-full-access`: its own sandbox makes a namespace, which Docker's seccomp
profile refuses, so in a container every command it ran would fail. What that sandbox held and the container
does not: a command of Codex's reaches the internet, and can write Codex's own home, its login and
configuration with it. It can read every file on the clutch's volumes, as before, so what it reads it could
now send out. A Codex in a session (`nido work :agent codex`) runs without its sandbox too: the session's
container is its boundary, as it is for Claude there.

**A session's nREPL is a way round that on OrbStack.** What is held is what the judge's own container can
write. A session's nREPL runs code for whoever reaches it, and on OrbStack a container on the default bridge
reaches listeners on every network (*What listens on nido's networks*, below), so what runs in a judge's Job
could have a session write for it. Docker on Linux documents that it drops that traffic, which is not checked.

**The signer goes only to what commits.** The gate refuses any container a mount of the volume holding
the clutch's signing key, whoever asks, and one of the signer's socket but read-only in a role, a verb's
container, a session or a Job off the CI network. A declared service, a CI Job and a container made
through the CI gate get neither (*Who signs*, below).

**The gates are replaced from the host.** A gate's code never comes from inside the clutch: no
upgrade, landing or caller of a gate replaces one. The person replaces both, and the signer with them, from the runtime's
host, with its own socket, onto the release built from a checkout they name:

```
bb nido:runtime:gates:replace :clutch <c> :dir <nido checkout>   # builds that tree, pins it, replaces both gates and the signer
bb nido:runtime:gates:replace :clutch <c> :image sha256:<id>      # or an image the runtime holds, by content id
```

**Nothing is built on a tag.** A CI build can name its output anything inside BuildKit's `/grpc`,
which no gate reads — nido's images' and their bases' names included — so `:dir` (like a landing's
upgrade) builds the runtime image again, its external bases (`docker:…-cli`, `eclipse-temurin:…`)
pulled by the digests `resources/runtime/Dockerfile` pins and checked against the provenance the
build reports, and then the release FROM that image's content id, with the daemon's classic
builder. Bump a base by its tag and its digest together (`docker buildx imagetools inspect
<name:tag>`).

Each gate is renamed aside while it still serves, the new one run under its name and kept once it
says it serves, else removed and the old one renamed back; no Job or session is touched. Refused in
any container of a clutch. Do it after a landing that changed the gate (`nido.platform.docker-gate`), the signer
(`resources/runtime/nido-signer`) or the release image the gates run.

**git and jj run under nido's configuration, not the repository's.** Every git and jj call nido makes
in the runtime (`nido.platform.vcs-guard`, applied by the bounded call) overrides from the command line
every setting a repository's own configuration could name a program in — hooks, fsmonitor, external
diff, filter/textconv/merge drivers, credential helpers but nido's, the ssh command, a remote's
upload-pack, the signing program, format and key (nido's own are pinned: *Who signs*), pager and editor, jj's git executable and diff formatter — since a repository's
configuration is on the code volume every Job writes. git's system file is replaced by the image's
entries carried in by value; its global file is the image's (`/etc/nido/gitconfig`).
A Job can also change that configuration between nido's reading of it and the call. So a call gets a common
directory of nido's own, in the container's temp directory: its `config` holds the settings that one
reading found and nido knows to be data (remotes, branches, object format, line endings and the like — an
allowlist, so aliases, URL rewrites and anything unknown are left out), and the rest are links to the
repository's. It is removed when the call ends. Work a call left there that could not be brought into the
repository fails the call, which names the directory it is kept in. A repository with an extension nido
does not know is refused.
A repository nested in the one a call is made on, a submodule for example, has a configuration of its own,
which nothing nido passes can override. In a process that holds the clutch's credentials, `git status` and
`git diff` therefore do not look inside one, and the kinds of git call that could start something there with
no way to keep them out (`add`, `stash`, `commit`, `merge`, `rebase` and any nido has not read) are refused,
naming the command to run in the session. `session:destroy` refuses a git worktree with a checked-out
submodule: it cannot say from there whether that one holds uncommitted work.
In such a process git and jj also run only on a repository whose refs are its own or a registered project's: a
worktree of a repository that no project registers is refused, naming both paths. Register the project, or run the call in a session.
They run on no repository with a link among the files it keeps for itself (in `.git`, a linked worktree's directory there, or
`.jj`): the refusal names the link and not where it leads. Replace the link with what it stands for, or remove it. A repository whose
`core.worktree` names another directory is refused, and so is a git call that would print what files hold (`git diff` without
`--name-only` or `--quiet`, `git status -v`, `git show :<path>`). The look is taken once, just before the call.
A link swapped in after it is still followed.

**A Job opens Jobs through the core.** The clutch's gate answers only the core, intake, the upgrader and verb containers. A process of the
runtime that reaches no runtime — a Job, the dashboard, the cli — asks the core over `core.sock` for
each runtime command a Job's container needs (`bb nido:runtime:job <verb> <edn>`, the `:runtime`
op): the core starts it through the gate with its own image, volumes, clutch and user, the caller's
labels, caps and Attempt, and reads, ends and removes it on request; it refuses anything that names
no Job container. Only variable names cross in an argv; their values travel on the socket. The
opener awaits the Job through its exit file in the clutch's home, as for one it started itself.

**Claude accounts.** A container reads no Keychain, so a Job's agent is handed a setup-token of the
clutch's (`nido.platform.claude-accounts`):

```
claude setup-token                                   # once per account; prints a long-lived token
nido container:token:add work                        # paste it: checked with one call, then kept
nido container:token:list                            # > in use, * your choice, spent until …
nido container:token:use home
nido container:token:remove old
```

An account whose usage limit refuses a call is spent until the limit resets, and one whose token
is refused until it is added again; the next call goes to the next unspent account by itself. A
core turn is charged the same way: the account it ran under is kept in its run directory
(`claude-account`), so a turn the core takes back after a restart is charged too.

**Who gives way for CPU.** No container has a CPU weight of its own. The two slices weigh the same, so
where the CPU is contended all Jobs together get no more than all sessions together, however many Jobs
run. Measured on the Mac on one contended core: beside a role of the clutch, 1 Job or 6 get half
between them; beside a role and a session, a third. Under the devbox's systemd driver both slices sit
under `nido.slice`, so what a role gets beside them differs there, and is not measured.

## What the runtime isolates — and what it does not

**The boundary is the runtime host and its Docker daemon.** Nothing nido runs — a Job, a session,
an agent in either, CI's containers — may become root on the host or reach the daemon unchecked:
the clutch's gate answers only the core, intake, the upgrader and verb containers — of them only the
core and the upgrader act on the clutch's own containers, the API network or its release images —
only sessions and CI Jobs reach the CI gate, and both gates refuse every knob that makes a container's
root the host's (privileged, added
capabilities, host namespaces, devices and device requests, any security option but
`no-new-privileges`, `systempaths=unconfined` — MaskedPaths/ReadonlyPaths — a runtime other than
runc), a port published anywhere but `127.0.0.1`, `PublishAllPorts`, a bind mount outside their
allowlist, a volume mounted by a path with a `..` in it, any repeated query parameter and any form body. Root inside a CI container passes: with
the defaults kept it is not the host's. The clutch gate passes an exec that names no
user or a `<uid>[:<gid>]` in digits, neither of them 0, and acts only on
containers labelled for its clutch (a clutch's names are never a longer one's: `a` is not `a-b`); a
request about a container the daemon holds no record of passes through, so the caller reads the
daemon's own 404. The CI gate answers only an asker it can name — a container on `nido-<c>-ci`
labelled for the clutch, working under `/nido/code` — and lets it act only on the `ci-*`
containers, networks and volumes labelled as its own, binding only under its worktree and its temp
directory (`/nido/code/.ci-tmp/<worktree>`), and
giving nothing it creates a `nido.*` or `dev.orbstack.*` label: one a request says is refused, one an
image carries is set to nothing. A step of a classic build is the exception it cannot see: the daemon
runs it in a container of its own naming, labelled as the Dockerfile says. So the core answers on
`core.sock` only a running container whose name is the one nido gives what its labels say it is
(`docker-gate/fits-name?`), which no build and no CI create can take. It passes BuildKit only once the daemon refuses
`network.host` builds (H1 of *The person's machine at cutover*); each gate asks the builder through `docker buildx` at start and every ten minutes, every minute while it gets no answer.
CI builds, tags and pulls no `nido*` image by name; inside BuildKit's own stream a build may name its
output anything, which the gate cannot read — what holds there is that nothing nido runs, and no command of the person's
that mounts the runtime's socket, resolves an image by a tag. An anchor (`nido-pin:<id>`) goes only on the image whose content id it names.

**Inside a clutch, Jobs and sessions are trusted as an agent on the host is.** They share the
clutch's machine, code and claude volumes read-write; one can write another's worktree, the core's
store and ledgers in the home, or `core.sock`. That is parity with a host, where all of it is under
the person's `~/.nido` and `~/Code`, and it is not a defect. So is a clutch reaching another
clutch's home: the machine volume is one per runtime, shared by its clutches, as `~/.nido` is on a
host.

**The separations kept are cheap ones, and they must hold:**

- **Secrets.** The clutch's credentials and the dashboard's key are on its secrets volume, as the keeper's own
  (*nido-keep*, below), which only the core, intake, the
  dashboard and the cli mount — the clutch's gate refuses a container mounting it to every caller
  but the core and the upgrader, which make those four. A Job or session gets the ones it needs by environment, by name
  (`NOTION_TOKEN`, `GH_TOKEN`, `NIDO_GITHUB_TOKEN`, a Claude token) — never in an argv or a file.
- **The signing key.** It is on a volume only the clutch's signer mounts, made there, and nothing prints
  or carries its private half. Whoever holds the signer's socket — a session, a Job, an agent in either —
  can have anything signed as you while the signer is up, as any process on your Mac can with your agent
  today; it cannot take the key away with it.
- **Control.** `ctl.sock` is on the control volume, which no Job or
  session mounts (a verb's container its `images/` subpath alone — the gate holds every other caller
  to that): a person's verbs that destroy, reset or stop come from the cli. On `core.sock` a
  container acts on its own session and its workstream's sessions; of another's it may only bring
  one up. The `core.sock` token is a separation inside a clutch, not a boundary.
  What lies there and says what nido runs — which content id an image is, an upgrade's records,
  an export, the store nido's main is fetched into — carries no write bit but while nido's own writer
  has its turn (`nido.platform.sealed`), since the processes that mount it also write where every Job
  does and a link left there would lead them to it.
- **The dashboard** reads for anyone who asks under a name of its own and acts only for a holder of
  the clutch's key. Its names are `localhost`, `127.0.0.1`, `[::1]` and its container's; a request under
  any other is refused with 403, a read included, so a web page cannot point a name of its own at it. That
  holds pages, not programs: a program names whatever host it likes. Every request but a read
  (GET/HEAD) — an answer, a hold, an Update, a session verb — carries the key as its `x-nido-key` header, and nothing stands in for it. `nido ui:open` prints
  `http://localhost:<port>/_enter?key=…`; opened once, that page keeps the key in the browser's storage
  for that origin — `http://localhost:<port>`, no other port or name of it, so use the address as
  printed — and every page of the dashboard sends it with what acts (`nido.ui.person-key`). It is in no
  cookie: a browser sends a cookie to every port of `localhost`, a CI container's published one
  included, and an earlier release's is cleared. CI publishes on no port a
  clutch's dashboard holds, on `127.0.0.1` or `::1`. A network split could not do this on a Mac: a
  container on OrbStack reaches the Mac's `127.0.0.1`-published port through
  `host.docker.internal`, a name the dashboard does not answer to. The dashboard reloads no code in
  place: a Surface-only landing replaces its container (`upgrade-dashboard!`).
- **What a page reaches** follows from what it was handed, and from nothing else. The dashboard's *own*
  pages are nido's code: they are of its origin, hold the key and act on nido. A *guest* page is a
  project's or a session's code the dashboard only shows — fukan's explorer, a session's app, the
  catalog's preview. The browser holds it as a page of no origin, so it can read no key. It is handed one
  address, `/_guest/<token>/…`, made from the dashboard's key; the dashboard passes what is asked under it
  to the one app it stands for and to nothing of its own, so no guest acts on nido. A page handed neither,
  another site's, is answered nothing, a script included; a link you follow into the dashboard opens.
  What this does not hold: a guest can give its own address away, and whoever has it reaches that one app
  until the dashboard's key changes; and a program on the machine can send any header, and read the
  addresses in a page it asks for (`nido.ui.person-key`).
- **Images by content.** Every container nido runs — the gate, the roles, the upgrader, verb
  containers, Jobs, the census — is created from its image's content id (`sha256:<id>`, the image kept named `nido-pin:<id>`),
  fixed by the bootstrap or an upgrade, so retagging `nido:<tag>` changes nothing that runs. The
  bootstrap itself, the one container a person starts with the runtime's socket, is run by the id the image's
  build printed, and it and an upgrade take an image by its id alone. The
  release's name is the `nido.release` label and `NIDO_RELEASE`.

A crash, a race or a lost record in any of this is a defect, whoever could cause it.

**What listens on nido's networks, and whom it answers.** A Docker network is not a boundary here.
On OrbStack (dockerd 29.8.2, measured 2026-12-23) a container on any other network, one on the default
bridge, and a build's `RUN` and `ADD`, by BuildKit and by the classic builder, all reach a listener on
a network they are not on, an `--internal` one included; the listener sees the network's gateway as
the caller. Only `--network none` keeps a container from it. Docker on Linux documents that it drops traffic
between bridges, which has not been checked on the devbox; an `ADD` is fetched by the daemon from the
host's own network there too. So read "reached by" as everything that runs on the runtime, a build
step included, and the last column as what holds:

| listener | port | network | whom it answers, and with what |
|---|---|---|---|
| the clutch's gate | 2375 | `nido-<c>-api` | a container labelled for the clutch whose address is on that network, by its role; anyone else gets `_ping` and `version` and is refused the rest, reads included |
| the CI gate | 2375 | `nido-<c>-ci` | a container labelled for the clutch whose address is on that network, working under `/nido/code`, on its own `ci-*` objects; anyone else as above |
| the dashboard | 8800, published on the host's `127.0.0.1` | `nido-<c>` | reads: anyone, under one of its own names. Anything that acts: a holder of the clutch's key. A session's host name: that session's app, or its preview |
| a session's preview | 20000–30000 | its own container's, on `nido-<c>` | reads: anyone, under one of its own names. It holds no key, so it acts for nobody |
| a chat's relay | 7341 | its own container's, on `nido-<c>` | a holder of the key the core made for that container alone, one connection at a time; anyone else gets nothing, and is closed within 5 s or 256 bytes |
| a session's app | its `:port` | `nido-<c>`, `nido-<c>-ci` | anyone, as the app itself decides (brian's login) |
| a session's nREPL | its `:port` (7888, 1667) | `nido-<c>`, `nido-<c>-ci` | **anyone, with no authentication: whoever reaches it runs code as that session** |
| a project's service (brian's Postgres, document-service) | its `:port` | `nido-<c>` | anyone, as the service itself decides: Postgres by the password in session.edn |
| the design explorer | 20000–30000 | its Job's | anyone: a page drawn from the declared design |
| CI's own containers | their own | their `ci-*` network | anyone, as the container itself decides |

The core, the signer and the cli listen on Unix sockets alone, on the volumes that say who mounts them.
A gate knows a caller by its address, so nothing nido or a gate creates may answer for another's:
every container nido starts on those networks, and every one a gate creates, is without `NET_RAW`,
and the clutch's gate connects none that has it. So no rule here rests on which network a caller is on:
what holds is a volume it does or does not mount, a key or token it does or does not carry, or what
the gate knows of the container at its address.

A session's nREPL and a project's declared services are therefore open to every container and build
step on the runtime, CI's included, and whoever reaches the nREPL has that session's tokens and the
signer's socket. Inside one clutch that adds nothing: whoever can run a CI container or a build step of a
project already has its code and its dependencies run in its sessions, with the same tokens. **Two
clutches on one runtime are not separated from each other in this.** What separates two clutches is
that each has a runtime of its own.

**A build has no memory cap where BuildKit runs it.** Its steps run under the Docker daemon, outside
every container's limit, as they do on a host without nido. A classic build's steps are capped by the
CI gate as a Job is. What a BuildKit build uses is only counted for: the CI Job that asks for it
requests enough for the build's peak beside its own. brian's `bb ci` builds its image before any of its
tests runs, and that build peaked at 2.4 GiB on the Mac (1.9 GiB of it not page cache; both targets, the
first with no cached layer), against the 12 GiB its CI Job requests.

## A clutch as containers

In the runtime a clutch is eight named volumes — five its own, three the runtime's clutches share —, three networks and seven long-lived containers
(`nido.platform.runtime`). The volumes, at fixed paths in every container that mounts them:

| volume | mounted at | holds | mounted by |
|---|---|---|---|
| `nido-machine` (one per runtime, shared by its clutches) | `/nido/machine` | `clutches.edn`, admission, the test slot, every clutch's home `homes/<c>` | every container but the two gates and the signer |
| `nido-<c>-code` | `/nido/code` | checkouts and worktrees | every container but the two gates and the signer |
| `nido-claude` (one per runtime, shared by its clutches) | `claude/`→`/nido/user/.claude`, `codex/`→`/nido/user/.codex` | the agents' conversations and settings | every container but the two gates and the signer |
| `nido-cache` (one per runtime, shared by its clutches) | `/nido/cache`, and its `m2/` at `/nido/user/.m2` | the tools' caches, the projects' Maven dependencies | every Job and session container; the clutch's own containers (core, intake, dashboard, cli, gates, upgrader, verb, import) load bb's and the JVM's jars from their image's `/opt/nido/m2` alone, never this m2 |
| `nido-<c>-ctl` | `/nido/ctl` | `ctl.sock`, upgrade records, an upgrade's export | core, intake, dashboard, cli, upgrader |
| `nido-<c>-secrets` | `/nido/secrets` | the clutch's credentials and the dashboard's key, one file per name, the keeper's (uid 970) alone | core, intake, dashboard, cli, upgrader, its maker, setup, import |
| `nido-<c>-signer` | `/nido/signer` | the signer's agent socket, the signing key's public half, `allowed_signers` | the signer; read-only, everything that commits: core, intake, dashboard, cli, upgrader, verb, import, every session, every Job but a CI one |
| `nido-<c>-signer-key` | `/nido/signer-key` | the clutch's signing key | the signer alone |

Beside them, each `:project` service a project declares with `:data` keeps it on a volume of its own,
`nido-<c>-<project>-<service>-data` (brian's Postgres: `nido-<c>-brian-pg-data`). `nido:runtime:down
:clutch <c> :volumes true` removes the clutch's own five — its signing key with them, which it says — its home on `nido-machine` and those data
volumes, each by its exact name as the home's `session.edn` files declare it; `nido-machine`,
`nido-claude` and `nido-cache` stay, whichever clutch goes. A container that carries the clutch's label but
no name of nido's for it (a step of another clutch's classic build can) is left running and said (`kept`).

The networks are `nido-<c>` (the clutch), `nido-<c>-api` (its gate) and `nido-<c>-ci` (CI's gate,
which sessions and CI Jobs reach). The containers, each from the release image run by its content
id (`sha256:<id>`) but the gates' own:

| container | runs | networks |
|---|---|---|
| `nido-<c>-gate` | nido's Docker gate, the runtime's socket mounted | api |
| `nido-<c>-ci-gate` | the gate in CI mode: only `ci-*` containers, each its asker's | ci |
| `nido-<c>-signer` | the signer (`resources/runtime/nido-signer`): an ssh-agent holding the signing key | none |
| `nido-<c>-core` | the core (`nido.core.release run`), `DOCKER_HOST` the gate | api, clutch |
| `nido-<c>-intake` | the intake host, `DOCKER_HOST` the gate | api, clutch |
| `nido-<c>-dashboard` | the dashboard, published on `127.0.0.1:<port>` | clutch |
| `nido-<c>-cli` | `sleep infinity`: where a person's verbs run | clutch |

Each is named and hostnamed `nido-<c>-<role>` — the stable hostname is what lets a core started again
under it take back the Jobs its predecessor started — restarted `unless-stopped`, run as the clutch's
user with a tmpfs HOME at `/nido/user`, and labelled with what it was brought up with (`nido.clutch`,
`nido.role`, `nido.user`, `nido.port`, `nido.volumes`, `nido.zone`). A runtime clutch's home is
`NIDO_HOME=/nido/machine/homes/<c>` with `NIDO_MACHINE=/nido/machine`, its dashboard serving on 8800
inside its container, published on the host at `:port`. Bring one up — idempotently: a missing
container is started, a stopped one started again, a running one left — from the host's runtime,
the one verb that runs with its socket:

```bash
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock sha256:<id> \
  bb --config /opt/nido/src/bb.edn nido:runtime:up :clutch <c> :user $(id -u):$(id -g) :port <p> \
  :zone "$(readlink /etc/localtime | sed 's|.*zoneinfo/||')"
# …:runtime:down :clutch <c> [:volumes true]   — every container of it, its Jobs', its CIs', its gates' and its signer; with
#   :volumes true its networks, its CIs', its home and its own volumes too (never the shared ones)
```

`<id>` is the release image's content id: what `bb nido:runtime:image:build` printed (and wrote to its
`:id-file`), or for a clutch that is up, `docker inspect -f '{{.Image}}' nido-<c>-core`. A tag is never
named beside the runtime's socket, since a CI build can move it; `:image` takes an id alone, and left
out it is the image that container itself was made from.

**The clutch's zone.** `:zone` is the zone the clutch runs in: when the nightly suite and a trigger
with an `:at` start, what "today" is in a report, the times the dashboard shows. The core, the intake
host, the dashboard, the cli, every Job and every session get it as `TZ`; a declared service keeps its
own `:env`. The person's shell reads it off the host, since a bring-up runs in a container, which on a
Mac is another machine's. It is needed once, at the first bring-up or the import, which refuse without
it; from then on every bring-up and upgrade reads it off the clutch's containers (`nido.zone`).
**It does not follow the host**: a laptop that travels keeps the zone it was brought up in, across
restarts too, and a bring-up asked for another says that it did not apply it. To change it, take the
clutch down (its volumes stay; what runs ends) and up again from where you are, with the command above
and the image it ran, read before the down.

**Upgrade by image.** `bb nido:core:upgrade` in the runtime is the same verb as on a host and keeps
the same gate: a release serves only once it answers. It starts `nido-<c>-upgrade` from the running release — through the core, from the cli — and prints what
it says to the same verdict lines. Given `:image sha256:<id>` (an unlanded tree: build it with
`bb nido:runtime:image:build` on the host, which prints the id) it moves onto that image; a tag
(`nido:<tag>`) is refused, since a build may have moved it. Otherwise the upgrade fetches nido's main from the
URL the running release carries (`resources/runtime/release.origin`) into the bare store on the
control volume (`/nido/ctl/origin.git`, one fetch at a time across the clutch's containers) and builds
the runtime image (its bases by their pinned digests) and the release image FROM its content id,
through the gate, from a clean export — `git archive` out of that store — of what the clutch follows (main's
tip on the mothership, the newest release tag elsewhere: *What a clutch upgrades onto*), or of `:commit <c>`
where main holds it. The build asks the machine's gate for 6 GiB and waits ten minutes for it at most: then the
upgrade is refused, nothing stopped, with the commands that need no room; a landing's is asked for again and
counts as no try;
no checkout, git configuration or projects registry on the code volume is read. All of that is the maker's
(`nido-<c>-make-<id>`, `start-maker!`), which stops nothing and is no upgrade under way; it then has a
container of the new image (`nido-<c>-data-<id>`: the machine volume alone, no network, no credential, 6 GiB
asked of the machine's gate as a Job's memory is) make **the board's data**, what that release's readings go on
from, while the running core goes on. Where it cannot be made — tried once more unless the release's own code is
the cause — nothing is upgraded; `:without-data true` upgrades all the same, and the board is then without rows
for some minutes. The maker then starts the upgrader onto the image it made the data with, by its content id.
Data deleted meanwhile is made once more, and where another upgrade moved the core meanwhile this one is refused
and is to be run again. A release whose core writes a store format the running one does not read is refused too:
no store is converted back. The upgrader stops the core
and keeps it as `nido-<c>-core-prev`, starts the new release's core under the same name and hostname on
the same home volume, and keeps it only once it serves (`core.sock` as that release, and `read.sock`,
within 180s) and says it goes on from that data — told from the core before it by a mark each core makes
at its start, written in `release.edn` and `derivation.edn` — else the old one is put back, with why; then it replaces intake and the dashboard and keeps them only once intake writes a
heartbeat and the dashboard answers; then the cli. It never touches the gates (*The gates are replaced
from the host*). On any failure every container set aside is put back and the old core
is checked to serve again (`REFUSED … restored`), and where a core did not serve the verdict carries the
last lines of its log. **One case does not go back.** Each release says what its core can read of the
store (`resources/nido/core/fold-values.edn`, held to the code by its test). Where the new one may write
what the running one cannot read, the upgrade names it at the start, and once the new core has served the old one is not put
back, since it could not open the store: if intake or the dashboard then does not serve, those two go
back to their release, the core stays on the new one, and the verdict (`MIXED`) says so. The way out is
forward: repair the release and upgrade again.

**An upgrade cut off is put back by itself.** An upgrader's container ends after 85 minutes at the latest
(`upgrade-limit-ms`), and one that ends without a verdict, or is killed, leaves a record of what it set
aside. The core reads it as it starts, before it opens its store, and every five minutes after, and
starts a recovery: at most five for one upgrade, at least five minutes apart. After the fifth it starts
none; the Operations page says so as **Cut-off upgrade**, with why, and one desktop notification does.
`nido core:upgrade` still puts it back before it upgrades. Where no core runs, intake puts the old one back;
where the new one was made and cannot start, it starts the old one as `nido-<c>-core-prev`, which it may, and
that core's recovery gives it its name. A new core that serves and may have written what the old one cannot
read is not taken down for it: it stays, and the verdict says `MIXED`. The record names the core until the one
put back serves and intake and the dashboard were asked, or it has given way, so a recovery killed while it
waits is done again by the next. A core of a third release, brought up by hand meanwhile, is left as it is by
the recovery and by intake. While the old core runs as `nido-<c>-core-prev`, `bb nido:runtime:up` starts no other.

**One process at a time writes the store.** A core takes the lock on `core/serving.lock` before it opens the
store and holds it until it ends; a second one says in its log that it waits, serves nothing, and takes over once
the first ends. `nido.core.release` `setup` and `gate` take it too, as does an import while it rewrites the store's paths, and refuse beside a core. A release from
before this lock takes none, so it holds only between two that have it.

**nido does not come back ten minutes after an upgrade** (the dashboard does not answer or stands still,
`nido core:status` says the core does not serve): a new core that never reaches its own code, or stands
frozen, holds the old one's place, and nothing in the clutch may remove it. On the runtime's host, once
`docker ps --filter name=nido-<c>-upgrade` lists nothing and `docker ps -a --filter
name=nido-<c>-core-prev` lists the old core:

```bash
docker rm -f nido-<c>-core
```

Remove nothing else. Within five minutes intake puts the old core back under its name and starts it, and
that core recovers the rest of the upgrade. If no core is back after five minutes, run
`bb nido:runtime:up`. While the upgrader still runs, wait for it: it puts back what does not serve itself.

Job containers are never touched: the core that
serves afterwards takes them back. The upgrade container's name is its lock. Its log and verdict are
`<home>/core/upgrades/<id>.{log,exit}`. `bb nido:core:upgrade :only dashboard` — and the upgrade a
Surface-only landing leaves owed, through the core — moves the dashboard alone instead (`upgrade-dashboard!`): it builds the
release the same way, sets the dashboard aside as `nido-<c>-dashboard-prev` (recorded first, so a move cut
off is put back like any upgrade), starts it on the new release and keeps it only once it answers on its
port, else puts the old one back. It is refused, nothing stopped, where that release is another tree outside
the dashboard than the one the core runs, since its pages could expect rows that core does not serve: each
image says what it holds there (`outside-dashboard.edn`). Where a landing owed that move, the whole clutch's
upgrade is owed instead from then on, and begins once its data is made. The core, intake and the cli are never stopped. The move is recorded on
the control volume (`releases.edn` `:dashboard`), so a bring-up starts a missing dashboard on it; the next
whole-clutch upgrade puts every role on one release again.

**What a clutch upgrades onto.** On the mothership `bb nido:core:upgrade` (and a landing's upgrade)
builds nido's main as fetched into the clutch's origin store; on every other clutch it builds the
newest release tag origin holds (`release/<yyyy-mm-dd>-<n>`, cut by `bb nido:release` on the
mothership from a commit `bb nido:verify` found green), never main, and upgrades onto nothing while
origin holds none. The release records the tag naming its commit, which `bb nido:core:status`
prints, and every namespace's code key; a release whose declared readings reach I/O is refused as
its image is built.


**The host edge.** On the person's machine `nido` forwards to the clutch's cli container (*The
`nido` command on the host*, above).
The desk
reads the clutch's effects from the cli container — in the runtime the person is always elsewhere —
and opens a terminal effect as `docker exec -it` into the cli, or into a session's container for a
shell in a session. A clutch whose runtime is on another machine is read over ssh: the stream is
`ssh <host> docker exec -i nido-<c>-cli …`, the dashboard's port forwarded to this machine, and a
terminal effect opens `ssh -t <host>` and the same `docker exec -it` there:

```bash
bb nido:desk :container nido-<c>-cli [:dry-run true]                              # this machine's runtime
bb nido:desk :host <ssh host> :container nido-<c>-cli :dashboard-port <p>         # another machine's
```

The desk runs under a LaunchAgent, `dev.nido.desk.<c>`, whose `ProgramArguments` are one of those
lines, run by the host's `bb` from a checkout of nido. `bb nido:desk:install :clutch <c> [:host <h>
:dashboard-port <p>]` writes it and prints the commands that load it (step H4 of *The person's
machine at cutover*); it loads nothing itself.

Credentials are carried in from the Keychain once, by value on stdin, never in an argv. A clutch
adopted on the host keeps each under `<service>@<c>@<its home>`, the legacy home under the bare name:

```zsh
H=$HOME/.nido/homes/<c>
for s in nido-notion nido-slack nido-slack-app; do
  v=$(security find-generic-password -s "$s@<c>@$H" -w 2>/dev/null ||
      security find-generic-password -s $s -w 2>/dev/null) && [[ -n $v ]] &&
    print -r -- "$v" | docker exec -i nido-<c>-cli nido runtime:secret:put $s
done
gh auth token | docker exec -i nido-<c>-cli nido runtime:secret:put nido-github
print -r -- "$(jj config get user.name) <$(jj config get user.email)>" |
  docker exec -i nido-<c>-cli nido runtime:secret:put nido-committer
security find-generic-password -s nido-claude-token -w | tr -d '[:space:]' |
  docker exec -i nido-<c>-cli nido container:token:add <account>
```

They land in the clutch's secrets volume (`/nido/secrets`), which the core, intake, the dashboard and the
cli mount and no Job or session does. There they belong to a user no container runs as (970), so no
process of nido's can open one, whatever link a Job leaves in its way: each is asked for by name with
`nido-keep` (`resources/runtime/keep/keep.c`; `docker exec nido-<c>-cli nido-keep list` prints the
names), which has that user's setuid bit. A runtime that starts containers with `no-new-privileges`
gives it none: bring-up tries one read before it starts a role, and says so. It refuses to bring a clutch
up as root or as uid 970, which nothing would keep out of the credentials. It leaves a role that runs on the
image it runs on: a clutch gets onto another version by its upgrade, never by `up` with another image. A Job, a session and a chat
mount no credential and are started with `no-new-privileges` on purpose: root in a CI container can leave a
setuid program in a worktree, and there it gives nobody another user. So a project's session image cannot use
`sudo`. The containers that mount
the volume run from a read-only image: a command that has the Clojure CLI compute a classpath, one with
an alias above all, belongs in a session, not in the cli. So does a project's own command: `nido run <command>` is refused
in the cli, the declared suite and the CI aside, which run as Jobs. The host keys ssh learns go to the control volume.

### How a landing's upgrade is built

It asks the clutch's core to put the clutch onto the newest landed commit (`:land-upgrade` on `core.sock`,
by the commit alone; the core first asks for that commit's data to be made, `:prepare?`, in a run of its own
that holds no merge lane): any container of the clutch holding a token the core handed it may ask that, it is
the only move of a release `core.sock` answers, and only the mothership grants it — a clutch that follows
release tags refuses it, moving nothing. The core starts its upgrader; the upgrader fetches nido's main
and its release tags from the URL the running release's image carries (`resources/runtime/release.origin`) into a bare store on
the control volume (`/nido/ctl/origin.git`, which no Job or session mounts) and builds the release from a
clean export of the landed commit, which main there must hold — of the commit the dashboard runs, where a
Surface-only landing moved it past that. The upgrade itself builds nothing: it goes onto the image the landing's
data was made by. Nothing on the code volume — a checkout,
its git configuration or remotes, the projects registry, all of which a Job can write — says what is built.
A main that does not hold the landing upgrades nothing. **The gates are never an upgrade's or a landing's**:
see *The gates are replaced from the host*. The upgrader then replaces the clutch's
containers onto the release, keeping it only once it serves and otherwise restoring the release that ran
(*Upgrade by image*). A turn the core was running survives the upgrade — it runs in a container of its own,
and the new core takes it back. It prints one `land · core …` line saying what was upgraded, or why the
previous release still serves. A failed making is told as one: `the board's data could not be prepared: <why>`. It upgrades the mothership's services alone; any other clutch follows release tags, so it takes a landing only once `bb nido:release`
cuts a tag that holds it, at its own `nido core:upgrade` (*What a clutch upgrades onto*). Outside nido's
runtime (a host checkout before cutover) it upgrades nothing and says so. A landing published from the
dashboard runs as a `:publish` Job, in a container of its own the core owns, which opens the `:landing`
Job of its gate as a landing from a terminal does, and appends its output and its exit line to the publish's kept file: the dashboard container an upgrade replaces is not
the landing's, and the dashboard that takes its place reads from that file how the landing ended — or,
where the file records no end, asks the core how the Job ended — and says so in the conversation.

## Sessions in the runtime

A session is one long-lived container, `nido-<c>-<p>-<s>` (`/` in the name a `-`), on the clutch's
network as `<s>.<p>`, with the clutch's volumes at their fixed paths, created `--restart no`
(`nido.session.container`). It runs from its project's **session image**: session.edn's `:image` —
`{:dockerfile "<file beside session.edn>"}`, built FROM the release the clutch runs (`ARG BASE`) and
tagged `nido-session-<p>:<hash of the Dockerfile and release>`, or an image name — else the release
image itself. Built FROM the release so a Job in it has nido's source.

A project declares **every service** in session.edn's `:services`, each with a `:scope`; nido knows
none by name (`nido.session.declared`). nido has no built-in service kind. `{:services []}` is valid.

- `:scope :project` — one container per project per clutch, `nido-<c>-<p>-<name>`, `<name>.<p>` on
  the network: `:image` (pinned), or `:build {:repo :commit :steps}` with `:image` a template over
  `{{build.commit}}`; `:env`, `:command`, `:memory`, `:data` (its volume's mount point), `:port`,
  `:health` (`{:exec argv}` | `{:http path}`, else a TCP connect), `:init` (idempotent exec argvs run
  on every up), `:session {:provision :release :exports}` — a session's copy, made once and recorded
  in its state directory, released by destroy — and `:refresh` (shell steps run by
  `nido:service:refresh`, each as a `:service-refresh` Job in the session image, working in the
  project's checkout — accounted, capped and recorded like any Job; a `:build`'s steps run as one
  `:service-build` Job). A container on another image than declared is refused, naming
  `bb nido:service:advance :project <p> <name>`, which replaces it keeping its data.
- `:scope :session` — a process in the session's container: a `:command` (a shell line or argv,
  restarted when it exits, logged to `<state>/logs/<name>.log`) or an `:eval {:repl <svc> :form …}`
  sent to another session service's nREPL, only while the service is unhealthy — a form that throws
  fails the up at once, naming what it printed; `:port`, `:health`, `:exports`. `:route true` (else
  the one named `:app`) is the app the dashboard serves.
- `:config {path data}` renders the exports into the worktree: an EDN map under nido's marker, or a
  string. Templates read `{{services.<name>.<export>}}`, `{{session.id}}` (the name as a database
  identifier), `{{session.name}}`, `{{session.worktree}}`, `{{project.name}}`. A template renders to
  a string, so a value read as a number is written as one.

`session:up` makes the worktree on the code volume, brings the project's services up, makes the
session its copies, renders the config, builds the session image where missing, starts the container
(made where missing, started where stopped), runs `:setup` steps (`{:command … :skip-if-exists …}`)
**inside it** once it is made, awaits its services and registers it. `:wait false` returns early (*Session lifecycle*).
A Job working in a session's worktree — a unit's turn — runs in that session's image on the same
network and reaches its services by name, never by `docker exec`. Where Docker does not say which image
that is, the Job does not start, and its failure says why; it never runs in the clutch's image instead.

**A changed credential, committer or memory cap** reaches a session with its next container. The
GitHub token, the Notion token and the committer's name are given to a session's container when it is
made. At an `up`, a stopped container made before one of them was last stored (or removed), under
another `:memory`, or on another image is made again and its `:setup` runs again; the worktree, the
session's home and state, and its copies of the project's services are on volumes and stay, and only
what was written elsewhere in the container (`/tmp`) goes. A running one is never replaced: the verb
that stores the credential names each session still on the old one, and a `down` and an `up` takes it.
nido compares when each was stored, never what it is. The Claude token is asked for by each agent as
it starts, so no session has to be made again for it.

**A project's git hooks.** nido's commit gate runs the project's `commit-msg` hook before a push or a
titled `gh pr create`/`gh pr edit`, in the container the agent's command runs in. It reads
`core.hooksPath` from the repository's configuration and otherwise looks in the repository's hooks
directory. A checkout in the runtime is a fresh clone and holds no hooks, so a project that installs
its hooks declares a `:setup` step that does (brian's is `git-hooks`). Where a hook is configured but
missing, unreadable or not executable, the gate lets the command through and says it was not checked.

**Routing.** Only the dashboard's port is published. The dashboard passes every request for
`<session>.<project>.localhost:<port>` to the session's app port on the network, so the app is
`http://<s>.<p>.localhost:<dashboard port>/` from the host's browser. A UI chat's preview is
`http://<s>.<p>.preview.localhost:<dashboard port>/` the same way: a container of its own, a Job's, which
mounts neither the secrets nor the control volume, since it runs the session's unreviewed code. It is
started only by a request that carries the dashboard's key (the button in the chat, or the catalog as
it opens) and by the end of the chat's own turn, and it only reads: nothing pressed in it acts.

**A shell in a session.** `nido shell :project <p> <s>` (the host edge above) asks the cli where the
session's shell is (`bb nido:session:shell`) and runs `docker exec -it` into the session's container,
at its worktree, as the clutch's user; `nido shell … -- <cmd>` runs a command there instead.

**Private git dependencies.** The clutch keeps a GitHub token on its secrets volume
(`nido-github`), carried in from the host's `gh auth token` by value on stdin:

```zsh
gh auth token | docker exec -i nido-<c>-cli bb --config /opt/nido/src/bb.edn nido:runtime:secret:put nido-github
```

The core hands that token by name to every container it starts, as `NIDO_GITHUB_TOKEN` (and as
`GH_TOKEN`, for `gh`). The image's system git config answers `https://github.com` with
`nido-git-credential`, which reads `NIDO_GITHUB_TOKEN` — or, in a container holding the secrets
volume (core, intake, the dashboard, the cli), asks `nido-keep` — and hands it to git on stdout alone,
never in an argv; it reads every ssh spelling of a GitHub URL as https. So a project's private git deps and `jj git
fetch` resolve in every session and Job container.

**Who commits.** No container holds a jj or git configuration of the person's, so the clutch keeps the
name its commits are made under as the credential `nido-committer` (`Name <email>`). The core hands it
to every session and Job as jj's and git's own variables (`JJ_USER`, `GIT_AUTHOR_NAME`, …), and nido's
own guarded jj and git calls take it from there; without one, a commit has no author and no push takes it.

**Who signs.** Every commit made in the runtime is signed over ssh by the clutch's signer: jj with
`signing.behavior = "force"`, so another author's commit is signed too when it is rewritten, and git with `commit.gpgSign`, both through `nido-sign`, which reaches the
signer's socket and nothing else. Agents and persons get this by environment (`JJ_CONFIG`,
`GIT_CONFIG_*`), nido's own guarded calls on their command line, where no repository's configuration
changes it. **Nothing falls back to unsigned**: with the signer down, `jj` and `git commit` fail, naming
it and the way out — and so does any jj command that would snapshot an edited working copy, since that
writes a commit. `nido-sign --check`, in any container that commits, says whether it signs; so does
`nido core:status`. `nido:runtime:up` starts the signer before anything that commits, and stops where it
does not sign; an upgrade leaves it running; Docker starts it again after a reboot. `nido land` signs
what it is about to push where it is unsigned and refuses, naming the commit, where one stays so. A CI
Job gets no signer: what jj would commit there fails, and its git, which its tests' own repositories use,
signs nothing. The key never leaves its volume, `clutch:export` does not carry it (it says so), and a
volume that is lost is lost: `bb nido:runtime:signer:key :clutch <c> :user <uid:gid> :new true`, from the
host, makes another, to be added to GitHub as a signing key.

**nido's own verbs in the runtime.** `dev/runtime/verbs.edn` says of every `nido:*` verb which script runs
it there for real, or why none does; `nido.runtime-verbs-test` fails for a verb with no row.
`dev/runtime/verify-verbs.sh` runs nido's own work in a throwaway mothership whose origin is a scratch
one: the readings, a workstream's records, both reviews, and `nido land` through its suite to the push
and the upgrade onto it, then `nido verify` and `nido release`.

`dev/runtime/verify-sessions.sh` checks all of it in a throwaway clutch (`BRIAN=<checkout>` adds brian
for real, its private dependencies fetched inside the runtime; `KEEP=1` leaves it up).
