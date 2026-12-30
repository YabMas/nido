(ns canvas.platform.enclosure
  "Self-spec: `nido.platform.enclosure` and its drivers — the Enclosure, nido's own abstraction of
   containment (the factory design, ws-20261205-0d3cbd). An Enclosure is where an Attempt's or a
   Session's processes live: it is named for its owner, every process started in it can be found
   again, all of them can be ended together, and what they use can be measured. How strongly it
   is enforced is the driver's, and each driver says so in its capabilities. nido runs in its
   runtime, where the container driver is the one driver."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Kind Capabilities
  "What a driver can promise: whether caps are kernel-enforced or not enforced at all (a test
   harness's driver), which usages it measures (memory peak, CPU, I/O), and whether membership is
   exact (a container) or reconstructed (environment tag plus process-group and parent ancestry)."
  [:map {:closed true}
   [:enforcement [:enum :kernel :none]]
   [:measures [:set [:enum :mem-peak :cpu :io]]]
   [:membership [:enum :exact :reconstructed]]])

(Kind Enclosure
  "One enclosure: its id (which is also the metrology unit name its usage is recorded under), its
   Owner, its class — :job for a Job's Attempt, :session for a Session's chat, :operator for a clutch's operator Enclosure, one for each container of the runtime a service or a verb of it runs in — its driver, its caps, and the Capabilities
   the driver gave it. Its driver
   is :container in nido's runtime, or the key a harness registered its driver under outside it."
  [:map {:closed true}
   [:id :string] [:owner :map] [:class [:enum :job :session :operator]]
   [:driver :keyword]
   [:caps [:map [:memory {:optional true} :int] [:tasks {:optional true} :int]]]
   [:capabilities Capabilities]])

(Kind Unavailable
  "What an observing operation answers in place of what it observes when its driver's command did
   not answer — it timed out, could not start or failed — and why. It is never an empty answer:
   an enclosure whose members could not be read is not an empty one."
  [:map {:closed true} [:unavailable [:= true]] [:why :string]])

(Kind Ended
  "What end! answers: :ended once no member of the enclosure is left, or that the end was not
   confirmed — a member still live, or the driver's command did not answer — and why. With an end,
   the processes nothing could place, neither its own nor another's as far as its driver can read."
  [:or
   [:map {:closed true} [:ended [:= true]] [:undecided {:optional true} [:vector :int]]]
   [:map {:closed true} [:ended [:= false]] [:why :string]]])

(Module platform-enclosure
  "The Enclosure port.

   HIDES which platform mechanism contains a process. Its interface: wrap an argv so it starts
   inside an enclosure, list an enclosure's live members,
   end all of them, sample what they use, and say which enclosures exist on the machine — what
   the launcher, the reaper and an upgrade keeping its live sessions are written in. A reading its
   driver could not make answers Unavailable, never an empty reading, and an end! answers Ended,
   confirmed or not.

   One driver encloses in nido's runtime (NIDO_RUNTIME=1): the container driver. Outside it no
   driver of nido's encloses, and every operation throws naming the runtime (`bb
   nido:runtime:up`) — but where a harness that runs nido outside its runtime, its test suite, has
   registered the driver that encloses there (`register-host-driver!`, or NIDO_HOST_ENCLOSURE_DRIVER
   naming it for the processes the harness starts).

   No driver starts a process. Wrapping only builds the argv the launcher starts; every command a
   driver runs to list, end, sample or enumerate its enclosures (the container runtime's CLI) is
   made through the bounded call its caller hands it as `call` — platform-
   launch's call! — so the drivers need no edge back to the launcher."
  {:child [Capabilities Enclosure Unavailable Ended]}
  (Operation make
    "The Enclosure of `class` for `owner`: an id of its own (the unit name its usage is recorded
     under), the driver that encloses here — in nido's runtime the container driver for every
     class, an :operator Enclosure being the container the process runs in and a :session
     Enclosure the processes of that container that carry its id; outside it, a harness's registered driver, and with none registered
     it throws naming the runtime — or the driver `opts` names; the caps its class takes, and the
     Capabilities that driver gives it. Builds a value; runs no command. The port's own, so that
     which driver encloses and what it can promise stay hidden from whoever asks for one."
    {:signature [:=> [:catn [:owner :map] [:class [:enum :job :session :operator]] [:opts :map]] Enclosure]})
  (Operation past-itself
    "An :operator Enclosure as one started past its starter: with an id of its own where its driver
     gives every other the same. Any other as it is. Pure."
    {:signature [:=> [:catn [:enclosure Enclosure]] Enclosure]})
  (Operation register-host-driver!
    "Register the driver that encloses outside nido's runtime, under its key: the test harness's
     seam (`bb nido:test` runs nido on a host). No production process registers one, and in the
     runtime the container driver encloses whatever is registered."
    {:signature [:=> [:catn [:k :keyword] [:driver :map]] :nil]})
  (Operation wrap
    "The argv and environment that start `argv` inside `enclosure`; it runs no command. `opts`
     says what the process is started with — its working directory, its environment and the paths
     it must see — for a driver that starts it apart from the host's view of them (a container);
     a driver that does not ignores it. Where the driver starts it detached — a Job's container,
     which outlives whoever started it — the answer says so with :detached, and its argv is a
     bounded call that returns once the container runs."
    {:signature [:=> [:catn [:enclosure Enclosure] [:argv [:sequential :string]] [:opts :map]]
                 [:map [:argv [:sequential :string]] [:env [:map-of :string :string]]
                  [:detached {:optional true} :boolean]]]})
  (Operation refused-start?
    "Whether what the bounded call of a detached start answered says plainly that nothing was
     started: its driver's word, false wherever that is in doubt."
    {:signature [:=> [:catn [:enclosure Enclosure] [:result :map]] :boolean]})
  (Operation made-here?
    "Whether a driver this process has made an Enclosure id, so that it can be read here at all."
    {:signature [:=> [:catn [:id :string]] :boolean]})
  (Operation members
    "The live pids of an enclosure, any command read through `call`; or that they could not be
     read, and why — never an empty vector in its place."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]] [:or [:map {:closed true} [:members [:vector :int]]] Unavailable]]})
  (Operation elsewhere
    "Which of `pids` are in another Enclosure than `home` — in any, where `home` is none — any
     command read through `call`; or that it could not be read, and why — never none in its place.
     `home` is an Enclosure's id, or the process that starts something and the marker it gives it:
     the driver tells which Enclosure that is by what places a process under it. One whose place
     could not be read is named under :unread, and says nothing of the rest."
    {:signature [:=> [:catn [:call fn?] [:home [:or :string [:map {:closed true} [:pid :int] [:marker [:maybe :string]]]]]
                         [:pids [:sequential :int]]]
                 [:or [:map {:closed true} [:elsewhere [:vector :int]] [:unread {:optional true} [:vector :int]]] Unavailable]]})
  (Operation end!
    "End every member of an enclosure, any command run through `call`: answers :ended once no
     member is left, or that the end was not confirmed, and why."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]] Ended]})
  (Operation sample
    "What an enclosure's members use now, each figure marked partial where the driver cannot see it whole; any command read through `call`; or that nothing could be read, and why."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]] [:or [:map {:closed true} [:usage :map]] Unavailable]]})
  (Operation class-of
    "The class an Enclosure id names, or nil for an id no driver made: from its Owner where the id
     names one, else from the id alone where its driver names its class there (a container's)."
    {:signature [:=> [:catn [:id :string]] [:maybe [:enum :job :session :operator]]]})
  (Operation reached-at
    "The host name another process of the clutch reaches a server in an enclosure by, read from its
     id alone: a Job's container by its name, what shares its opener's network by localhost."
    {:signature [:=> [:catn [:enclosure-id :string]] :string]})
  (Operation owner-of
    "The class and Owner an Enclosure id names, read from the id alone — truncated where its driver
     cut the owner to fit — or nil for an id that names none (a container's id is a nonce).
     Metrology records an Enclosure's usage under its id and knows no work; a reader joins it to
     work through this."
    {:signature [:=> [:catn [:id :string]]
                 [:maybe [:map [:class [:enum :job :session :operator]]
                          [:owner [:map [:kind :keyword] [:id :string]]]
                          [:truncated {:optional true} :boolean]]]]})
  (Operation live
    "The ids of every enclosure with a live member on this machine, any command read through `call`; or that they could not be read, and why — never an empty set in its place."
    {:signature [:=> [:catn [:call fn?]] [:or [:map {:closed true} [:live [:set :string]]] Unavailable]]})
  (Operation exit-status
    "How an enclosure whose driver keeps its end ended — a container's exit code, killed for memory
     or not — any command read through `call`; that it runs, that nothing of it is kept, or
     Unavailable, as an enclosure whose driver keeps no end of its own answers."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]]
                 [:or [:map {:closed true} [:exit :int] [:oom-killed {:optional true} :boolean]]
                  [:map {:closed true} [:running [:= true]]]
                  [:map {:closed true} [:gone [:= true]]]
                  Unavailable]]})
  (Operation remove!
    "Forget an ended enclosure its driver keeps past its end (a stopped container), any command run
     through `call`, once what is read of its end is recorded; removed at once where nothing is kept."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]]
                 [:or [:map {:closed true} [:removed [:= true]]]
                  [:map {:closed true} [:removed [:= false]] [:why :string]]]]})
  (Operation exited
    "The ids of every enclosure of this clutch that has ended and is still kept by its driver, any
     command read through `call`; none where no driver keeps anything past an end."
    {:signature [:=> [:catn [:call fn?]] [:or [:map {:closed true} [:exited [:set :string]]] Unavailable]]}))

(Module enclosure-container
  "The runtime's driver (the `docker` CLI, through nido's gate): in nido's runtime (NIDO_RUNTIME=1)
   it encloses every :job Enclosure, and an :operator Enclosure is the container the process runs in, so one for each of them — read, never started or ended. A :session Enclosure — a Session's `nido work` chat — is the processes that carry
   its id (NIDO_ENCLOSURE) in the container the process that made it runs in, which its id names:
   for `nido work` in `nido shell`, the session's container (`nido.session.container`'s, which
   this driver never starts or stops). Its argv runs where it is started; its members are read, and
   ended — SIGTERM, then SIGKILL past a grace — by a shell in that container, here or through the
   runtime's exec; ending it leaves the container running, it keeps nothing past its end, and
   `live` does not list it. A Job's container is started detached
   with an init first, on the clutch's network, labelled nido.enclosure, nido.clutch and
   nido.attempt, capped, and kept
   past its end — never removed with it — until its Attempt's outcome is recorded. It runs as the
   clutch's user, with the clutch's named volumes (home, code, cache, and the claude volume's
   claude and codex directories under a HOME of its own on tmpfs) at fixed paths, no path of any
   host's, and its environment passed by name. Its members are no processes of the caller's, so
   whether an Attempt in one lives, how it ended, its end and its removal are the driver's to read
   and make; ending one stops it and keeps it. A Job working in a session's worktree runs in that
   session's image, read from the session's container when the Job starts (`image-for`), so a unit's
   turn has its project's toolchain and reaches its session's services by name, never by exec into
   the session's container. A process of the runtime that reaches no runtime —
   no gate, no socket — asks the core for each of those (`delegated?`), and the core makes it with
   its own image, volumes, clutch and user (`answer-delegated`): so a Job opens Jobs, and only the
   core and intake reach the gate. Only variable names cross to the core in an argv; their values
   travel on its socket. Removing an ended CI Job first removes what its CI
   left, unless another CI Job of its worktree has not ended, and no CI Job of that worktree starts
   meanwhile; a container goes with the anonymous volumes its image declares (`driver`).

   HIDES the runtime's CLI, labels, volumes, mounts and credentials."
  (Operation work-mounts
    "What a container that works in the clutch mounts, a Job's and a chat agent's: never the clutch's
     secrets nor its control volume. Pure."
    {:signature [:=> [:catn [:user [:maybe :string]] [:volumes [:map-of :keyword :string]]] [:vector :string]]})
  (Claim what-took-an-ended-cis-name-stays
    "Removing an ended CI Job takes away no container and no network made since under a name its CI left: each goes by the id it was listed with. A volume has only its name, so it is asked again just before its removal whether that name is still the listed Job's, and stays where it is not or that could not be read; what is left is a volume another process than the core removes and makes again under that name between that answer and the removal, which the removal then takes unless a container uses it."
    {:evidence "test" :reads [enclosure-container] :kind "guarantee" :source "judged"})
  (Claim a-clients-environment-is-not-its-users-to-read
    "What the core hands the runtime's client by a variable's name, a credential for a Job or a session among it, cannot be read from that client's process by another process of the same user: the image makes the client executable and not readable, and it rests on the kernel's rule that a process running a program its user may not read shows its environment to root alone. An image, or a mount over it, that makes the client readable again ends that."
    {:evidence "round" :reads [enclosure-container] :kind "guarantee" :source "judged"})
  (Claim a-job-is-handed-only-paths-it-shares
    "In nido's runtime no Job is started with a directory, an argument that is a path or a list of paths, or a variable its opener set for it, naming a path only its opener's own container holds — for the directory, any but one on what every Job mounts; for an argument or a variable, one in a temporary directory, /tmp or /var/tmp: the start is refused, naming the path, before any container is made, by the opener's own process, and by the core for the directory and the arguments of a start asked of it. Of a variable the opener merely inherited, the Job is given only what names no such path: the other items of a list, split at its colons or, where it has none, at its commas, and nothing where none is left. A text of several words, such as a prompt, a script or a string of options, names a path only where it begins with it or is a list of absolute paths, or, as an argument, where it is one option whose value does or is."
    {:evidence "round" :reads [enclosure-container unshared answer-delegated] :kind "guarantee" :source "judged"})
  (Claim no-program-gives-a-job-another-user
    "No program run in a Job's container, a CI Job's included, gives a process there a user or a capability that process did not have, though root in a CI container can leave a setuid program, or one with file capabilities, on the code volume every Job mounts: the container is made with no-new-privileges."
    {:evidence "test" :reads [enclosure-container run-argv] :kind "guarantee" :source "judged"})
  (Claim a-removed-container-is-not-made-after
    "Once the core has answered a removal of a Job's container with :removed true, no start another process asked of the core for that container runs anything in it: every one under way, however many name that container, is waited for or the removal is answered not made, and one that reaches the same core within twice the time a start has, ten minutes unless set otherwise, is refused. The start is one command, docker run -d, whose client sends the runtime two requests: to make the container, and, only once that is answered, by the id in the answer, to start it; a start whose call is cut off has its client killed before the core takes it as no longer under way, so nothing asks for more on its behalf. Cut off before the first is answered, it may still have the runtime make the container after the removal is answered, which nothing starts; cut off after, the container is there, the removal's rm -f takes it with whatever it runs, and the runtime starts none it has removed. A process that asked the removal by its container's token holds back only the starts it asked for itself; the core, and one that asks on the core's own control socket, all of them."
    {:evidence "test" :reads [enclosure-container answer-delegated] :kind "guarantee" :source "judged"})
  (Claim a-job-that-only-reads-writes-only-what-it-names
    "The container of a Job started to only read mounts the machine, code and cache volumes read-only, and on them writable only its own Attempt's directory and the paths its start names, each an existing file or directory of the machine or code volume. Beside those, what runs in it writes only what its container holds for itself and goes with it, its HOME, kept in memory, and its /tmp, on the container's own disk layer, among it, and the home of the one agent it is started for, whose login and earlier conversations lie there. It is not on its clutch's network, mounts no signer, holds no Job token and no GitHub or Notion credential, and finds an empty directory where a core of the machine keeps its sockets and store, of each whose directory was there as it started. It is not held from the internet, nor from reading the rest of those volumes and that agent's login: what it reads it could send out. This is about what its own container can write: what a session's nREPL does for whoever asks it is not held. On OrbStack a container on any network reaches one, so what runs in such a Job could have a session write for it; Docker on Linux documents that it cannot, which is not checked."
    {:evidence "round" :reads [enclosure-container run-argv answer-delegated] :kind "guarantee" :source "judged"})
  (Claim a-job-that-only-reads-is-never-started-to-write
    "A Job asked for as one that only reads, by the core or by another process through it, whose request cannot be met — no such agent's home, a path to write that lies on neither the machine nor the code volume, climbs, or holds a comma, a quote or a control character, or a CI Job's, whose containers would write — is refused with why, before its container is made. It is never started with more to write than it named."
    {:evidence "test" :reads [enclosure-container answer-delegated] :kind "guarantee" :source "judged"})
  (Operation own-exec
    "The argv by which nido itself runs something in a container through the runtime's exec. One that
     :asks is marked as nido's own until its call's deadline, and runs as the container's own user;
     one that :works, as a setup step does, is not marked, so it counts as somebody at work. Every exec of nido's own is made by it, and none
     that opens a shell for a person. Pure."
    {:signature [:=> [:catn [:kind [:enum :asks :works]] [:cli :string] [:container :string] [:argv [:sequential :any]] [:opts :map]]
                 [:vector :any]]})
  (Operation runtime?
    "Whether this process runs in nido's runtime: NIDO_RUNTIME=1, as the runtime image sets."
    {:signature [:=> [:catn] :boolean]})
  (Operation self-id
    "The id of the container's own Enclosure, which what runs there in no Job's or session's is in."
    {:signature [:=> [:catn] :string]})
  (Operation delegated?
    "Whether this process runs in nido's runtime and reaches no runtime itself, so the core makes
     its Job containers' runtime commands."
    {:signature [:=> [:catn] :boolean]})
  (Operation host-running?
    "Whether a process started at a time in the container a hostname names can still run, as far
     as the runtime tells from outside: false where that container is gone, stopped or started
     again since; nil where it could hold it."
    {:signature [:=> [:catn [:call fn?] [:host :string] [:since [:maybe :int]]] [:maybe :boolean]]})
  (Operation answer-delegated
    "The core's answer to a Job container's runtime command another process asked of it — a
     start, a reading of its members or exit, its end or removal — made as for a Job of its own,
     for a privileged asker or for the container a token names, and for the latter only of the
     Jobs it opened — a Job whose opener the runtime does not say is acted on by none; a start's
     caps clamped to the Job class's, a CI Job's directory the asker's own worktree or below it,
     and of the asker's environment only what a Job may carry, a turn's variables only as the
     asker's own container is labelled with them; anything that names no Job container is
     refused."
    {:signature [:=> [:catn [:call fn?] [:req :map] [:opts [:? :map]]] :map]})
  (Operation unshared
    "Why a Job cannot be handed what a start names — the path of the opener's own container its
     directory, an argument or a variable it is given names, `inherited` being the opener's own
     environment — or nil. Pure."
    {:signature [:=> [:catn [:inherited [:map-of :string :any]] [:start :map]] [:maybe :string]]})
  (Operation live-jobs-text
    "The directory, argv and environment of every live Job's container as one text, to be searched
     and never shown, since it holds credentials; nil where they cannot be read whole."
    {:signature [:=> [:catn [:call fn?]] [:maybe :string]]})
  (Operation asker-env?
    "Whether an asker may pass a variable of its name to a Job it opens: never the runtime's CLI's,
     a loader's or a shell's, nor one the core sets itself. Pure."
    {:signature [:=> [:catn [:k :string]] :boolean]})
  (Operation asker-args
    "A new token for a container the core starts: the argv that labels it with the token's hash and
     names it, and the value, by environment."
    {:signature [:=> [:catn] [:map [:argv [:vector :string]] [:env [:map-of :string :string]]]]})
  (Operation credential-env
    "The clutch's carried credentials a container is handed by name, where this process reads them."
    {:signature [:=> [:catn] [:map-of :string :string]]})
  (Operation session-credentials
    "The credentials a session's container is handed: the carried ones and the Claude token of the
     account a call now runs under."
    {:signature [:=> [:catn] [:map-of :string :string]]})
  (Operation asker-of
    "The one running container of the clutch a token names, by its hash label, where it has the name
     nido gives what its labels say it is; nil for none."
    {:signature [:=> [:catn [:call fn?] [:token [:maybe :string]]] [:maybe :string]]})
  (Operation scope-labels
    "The labels a Job's container started with an environment carries to say whose turn it is. Pure."
    {:signature [:=> [:catn [:env [:map-of :string :any]]] [:map-of :string :string]]})
  (Operation scoped-env
    "Of an asker's environment for a Job, a turn's variables only as the asker's own labels carry
     them; everything else as it is. Unread labels are a turn of none. Pure."
    {:signature [:=> [:catn [:labels [:maybe [:map-of :string :any]]] [:env [:map-of :string :string]]] [:map-of :string :string]]})
  (Operation told-env
    "The environment a Job's container is told: an asker's scoped one, and which Job it is where the
     asker names the very Job the container is started for. Pure."
    {:signature [:=> [:catn [:scoped [:map-of :string :string]] [:attempt [:maybe :string]]
                      [:env [:map-of :string :string]]] [:map-of :string :string]]})
  (Operation labels-of
    "A container's labels; nil where the runtime holds none such or did not answer."
    {:signature [:=> [:catn [:call fn?] [:n [:maybe :string]]] [:maybe [:map-of :string :string]]]})
  (Operation ci-scope-refusal
    "Why a container working in a directory may not have a CI Job started in another — not its
     own worktree nor below it, or its own the whole code volume — or nil. Pure."
    {:signature [:=> [:catn [:own [:maybe :string]] [:dir [:maybe :string]]] [:maybe :string]]})
  (Operation heap-opts
    "The JAVA_OPTS a capped Job's container is given: a default heap sized to its cap, before what its own environment held. Pure."
    {:signature [:=> [:catn [:caps :map] [:existing [:maybe :string]]] :string]})
  (Operation ci-of
    "What a session's or CI Job's container is given of its clutch's CI gate: its network, it as
     the runtime and the temporary directory of the worktree it works in, on the code volume. Pure."
    {:signature [:function [:=> [:catn [:clutch :string]] :map]
                 [:=> [:catn [:clutch :string] [:worktree [:maybe :string]]] :map]]})
  (Operation populated?
    "Whether a Job container's cgroup holds a process now, read without asking the runtime of that
     container; nil where that is not known here."
    {:signature [:=> [:catn [:call fn?] [:id [:maybe :string]]] [:maybe :boolean]]})
  (Operation job-caps
    "An asker's caps clamped to the Job class's: memory and tasks at most the class's, nothing
     else but a CI mark with the project command it runs, and the census's image. Pure."
    {:signature [:=> [:catn [:caps [:maybe :map]]] :map]})
  (Operation ci-used
    "The memory the containers each CI Job's CI created use now, by the Job that asked for them; nil
     where they could not be listed."
    {:signature [:=> [:catn [:call fn?]] [:maybe [:map-of :string :int]]]})
  (Operation remove-below!
    "Remove one name and all below it from a directory of the code volume, entered only where it is
     itself the path it was asked by, no link followed; nil, or why not."
    {:signature [:=> [:catn [:call fn?] [:dir :string] [:child :string]] [:maybe :string]]})
  (Operation checkout-lock
    "The name of the lock a run holds for as long as its committed checkout may be read. Pure."
    {:signature [:=> [:catn [:run :string]] :string]})
  (Operation ci-checkouts
    "The committed checkouts the CI runs of a worktree left, by run: whether a run holds it still."
    {:signature [:=> [:catn [:worktree :string]] [:map-of :string :boolean]]})
  (Operation always-on
    "The memory the clutch's containers that are always up — its roles, its projects' services, its
     gates and its signer — use now, together; nil where they could not be read."
    {:signature [:=> [:catn [:call fn?]] [:maybe :int]]})
  (Operation volumes
    "The clutch's named volumes — machine, code, claude, cache, ctl, secrets — as `spec` names them
     (\"machine=…,code=…\"), each one it leaves out named after the clutch."
    {:signature [:=> [:catn [:spec [:maybe :string]] [:clutch :string]] [:map-of :keyword :string]]})
  (Operation own-user
    "The uid:gid this process runs as, the user every container it starts runs as; nil where
     unreadable."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation image-in
    "Of the clutch's session containers, as [name worktree image-id] rows, the image id of the one
     whose worktree a directory lies in, the nearest where worktrees nest; nil for none. Pure."
    {:signature [:=> [:catn [:rows [:sequential [:tuple :string :string :string]]] [:clutch :string] [:dir :string]] [:maybe :string]]})
  (Operation image-for
    "The content id of the image the clutch's session container working in the worktree a
     directory lies in runs, read from the runtime when a Job starts; nil for none. Throws where the
     runtime could not be asked or did not answer, so the Job does not start in another image."
    {:signature [:=> [:catn [:dir [:maybe :string]]] [:maybe :string]]})
  (Operation run-argv
    "The runtime argv that starts `argv` detached in a Job's container: its name and labels, its
     user, its network, its working directory, its volumes and tmpfs HOME, its caps, its
     environment by name, its image. Pure."
    {:signature [:=> [:catn [:enc :map] [:argv [:sequential :string]] [:opts :map]] [:vector :string]]}))
