(ns canvas.platform.enclosure
  "Self-spec: `nido.platform.enclosure` and its drivers — the Enclosure, nido's own abstraction of
   containment (the factory design, ws-20261205-0d3cbd). An Enclosure is where an Attempt's or a
   Session's processes live: it is named for its owner, every process started in it can be found
   again, all of them can be ended together, and what they use can be measured. How strongly it
   is enforced is the driver's, and each driver says so in its capabilities rather than the model
   pretending every platform is Linux."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Kind Capabilities
  "What a driver can promise: whether caps are kernel-enforced or enforced by a watchdog that
   samples and kills, which usages it measures (memory peak, CPU, I/O), and whether membership is
   exact (a cgroup) or reconstructed (environment tag plus process-group and parent ancestry)."
  [:map {:closed true}
   [:enforcement [:enum :kernel :watchdog]]
   [:measures [:set [:enum :mem-peak :cpu :io]]]
   [:membership [:enum :exact :reconstructed]]])

(Kind Enclosure
  "One enclosure: its id (which is also the metrology unit name its usage is recorded under), its
   Owner, its class — :job for a Job's Attempt other than a session service's, :session for a
   Session's chat, a session service Job's Attempt and a project-wide Postgres cluster Sessions
   share, :operator for its clutch's operator Enclosure — its driver, its
   caps, and the Capabilities the driver gave it. Owner and class are independent: a project-wide
   cluster's Enclosure is of class :session and owned by its clutch's :operator Owner."
  [:map {:closed true}
   [:id :string] [:owner :map] [:class [:enum :job :session :operator]]
   [:driver [:enum :systemd :darwin :container]]
   [:caps [:map [:memory {:optional true} :int] [:tasks {:optional true} :int]]]
   [:capabilities Capabilities]])

(Kind Unavailable
  "What an observing operation answers in place of what it observes when its driver's command did
   not answer — it timed out, could not start or failed — and why. It is never an empty answer:
   an enclosure whose members could not be read is not an empty one."
  [:map {:closed true} [:unavailable [:= true]] [:why :string]])

(Kind Ended
  "What end! answers: :ended once no member of the enclosure is left, or that the end was not
   confirmed — a member still live, or the driver's command did not answer — and why."
  [:or
   [:map {:closed true} [:ended [:= true]]]
   [:map {:closed true} [:ended [:= false]] [:why :string]]])

(Module platform-enclosure
  "The Enclosure port.

   HIDES which platform mechanism contains a process. Its interface: wrap an argv so it starts
   inside an enclosure, move a live process into one (adopt!), list an enclosure's live members,
   end all of them, sample what they use, and say which enclosures exist on the machine — what
   the launcher, the reaper and an upgrade keeping its live sessions are written in. A reading its
   driver could not make answers Unavailable, never an empty reading, and an end! answers Ended,
   confirmed or not.

   No driver starts a process. Wrapping only builds the argv the launcher starts; every command a
   driver runs to list, end, sample or enumerate its enclosures (`ps`, `systemctl`, the container
   runtime's CLI) is made through the bounded call its caller hands it as `call` — platform-
   launch's call! — so the drivers need no edge back to the launcher."
  {:child [Capabilities Enclosure Unavailable Ended]}
  (Operation make
    "The Enclosure of `class` for `owner` on this host: an id of its own (the unit name its usage
     is recorded under), the host's driver — or the container driver where `opts` names it, never
     for a :session Enclosure — the caps its class takes, and the
     Capabilities that driver gives it. Builds a value; runs no command. The port's own, so that
     which driver encloses and what it can promise stay hidden from whoever asks for one."
    {:signature [:=> [:catn [:owner :map] [:class [:enum :job :session :operator]] [:opts :map]] Enclosure]})
  (Operation bind-call!
    "Hand the port the bounded call — platform-launch's call!, handed over as the launcher loads —
     through which it probes, once per process, which driver encloses on this host: systemd's only
     where a probe scope carrying every property a :job Enclosure is placed with runs `true` within
     10s, the userland driver everywhere else, one line naming the driver it chose logged."
    {:signature [:=> [:catn [:call fn?]] :nil]})
  (Operation wrap
    "The argv and environment that start `argv` inside `enclosure`; it runs no command."
    {:signature [:=> [:catn [:enclosure Enclosure] [:argv [:sequential :string]]]
                 [:map [:argv [:sequential :string]] [:env [:map-of :string :string]]]]})
  (Operation adopt!
    "Move live processes into `enclosure`, under its caps, any command run through `call`: answers
     the pids moved and each it could not move with why — one moved where its caps could not be set
     among them. A process not moved stays where it was; a driver that cannot move a running
     process answers every one not moved."
    {:signature [:=> [:catn [:call fn?] [:enclosure Enclosure] [:pids [:sequential :int]]]
                 [:map [:adopted [:vector :int]] [:failed [:vector [:map [:pid :int] [:why :string]]]]]]})
  (Operation members
    "The live pids of an enclosure, any command read through `call`; or that they could not be
     read, and why — never an empty vector in its place."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]] [:or [:map {:closed true} [:members [:vector :int]]] Unavailable]]})
  (Operation elsewhere
    "Which of `pids` are in another Enclosure than `home` — in any, where `home` is none — any
     command read through `call`; or that it could not be read, and why — never none in its place.
     `home` is an Enclosure's id, or the process that starts something and the marker it gives it:
     the driver tells which Enclosure that is by what places a process under it."
    {:signature [:=> [:catn [:call fn?] [:home [:or :string [:map {:closed true} [:pid :int] [:marker [:maybe :string]]]]]
                         [:pids [:sequential :int]]]
                 [:or [:map {:closed true} [:elsewhere [:vector :int]]] Unavailable]]})
  (Operation end!
    "End every member of an enclosure, any command run through `call`: answers :ended once no
     member is left, or that the end was not confirmed, and why."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]] Ended]})
  (Operation sample
    "What an enclosure's members use now, each figure marked partial where the driver cannot see it whole; any command read through `call`; or that nothing could be read, and why."
    {:signature [:=> [:catn [:call fn?] [:enclosure-id :string]] [:or [:map {:closed true} [:usage :map]] Unavailable]]})
  (Operation class-of
    "The class an Enclosure id names, or nil for an id no driver made: from its Owner where the id
     names one, else from the id alone where its driver names its class there (macOS's)."
    {:signature [:=> [:catn [:id :string]] [:maybe [:enum :job :session :operator]]]})
  (Operation owner-of
    "The class and Owner an Enclosure id names, read from the id alone — truncated where its driver
     cut the owner to fit — or nil for an id that names none (a macOS or container id is a nonce).
     Metrology records an Enclosure's usage under its id and knows no work; a reader joins it to
     work through this."
    {:signature [:=> [:catn [:id :string]]
                 [:maybe [:map [:class [:enum :job :session :operator]]
                          [:owner [:map [:kind :keyword] [:id :string]]]
                          [:truncated {:optional true} :boolean]]]]})
  (Operation another-drivers?
    "Whether an Enclosure was made by a driver other than the one that encloses on this host now, and
     not by the container one: what a `:partial` reading of `live` may miss."
    {:signature [:=> [:catn [:id :string]] :boolean]})
  (Operation live
    "The ids of every enclosure with a live member on this machine, any command read through `call`;
     or that they could not be read, and why — never an empty set in its place. Where only the driver
     that enclosed on this host before could not be read, what the others list, with why it is
     `:partial`."
    {:signature [:=> [:catn [:call fn?]] [:or [:map {:closed true} [:live [:set :string]] [:partial {:optional true} :string]] Unavailable]]}))

(Module enclosure-systemd
  "The Linux driver: a transient systemd user scope per enclosure, kernel-enforced caps, exact
   membership and cgroup-read usage. A :job enclosure sits in nido-jobs.slice, capped, its process
   at oom_score_adj 900; a :session enclosure sits in nido-sessions.slice, uncapped, at 200; an
   :operator enclosure sits in nido-operator.slice, a scope of its own for each process started in
   it, uncapped and given no rank by the driver. The clutch's core, intake and dashboard units, as
   the unit renderer writes them — the core's at OOMScoreAdjust=100 — are not in it: they are the
   factory's own processes, and it holds what they start and call. Slice, cap and rank follow
   the enclosure's class alone, never its Owner. It adopts a live process by moving it into a new
   scope.

   HIDES systemd-run (an argv its wrap builds), scope naming, slice placement, OOM ranks and
   cgroup file reading; a scope it
   stops through systemctl is stopped by the bounded call handed to it."
  (Operation adopt-live!
    "Move live processes into a new scope inside `enclosure`'s slice, under its caps and its class's
     OOM policy and rank: this driver's adopt!, private to it and named here for the claims about it."
    {:signature [:=> [:catn [:call fn?] [:enclosure Enclosure] [:pids [:sequential :int]]]
                 [:map [:adopted [:vector :int]] [:failed [:vector [:map [:pid :int] [:why :string]]]]]]}))

(Module enclosure-darwin
  "The macOS driver, userland and weaker than a kernel cap, and its Capabilities say so
   (:watchdog, :reconstructed). Each member carries NIDO_ENCLOSURE=<id> in its environment and
   starts in a process group of its own; membership is the env-tagged processes (`ps -E` reads the
   tag for non-Apple binaries) united with the process group's and the parent chain's, because
   Apple platform binaries hide their environment; caps are enforced by sampling and killing, and
   a :job process's lower priority by `nice -n 10` prefixed to the argv its wrap builds — never
   macOS's background policy, which confines a process to the efficiency cores. An :operator enclosure
   is its env tag like any other class, uncapped. It sets no OOM rank and
   adopts no running process, whose environment it cannot tag. Its `ps` reads run through the
   bounded call handed to it.

   HIDES ps/pgid/ppid reading, the env tag and the watchdog."
  (Claim an-end-follows-the-members-it-found
    "While the macOS driver ends an Enclosure, a member it has found is still one while it runs in the process group it was found in, whether or not anything still names it, and so is every descendant of it the driver reads; a process that is another Enclosure's member is neither."
    {:evidence "round" :kind "guarantee" :source "judged"}))

(Module enclosure-container
  "The container driver (OrbStack or Apple container), offered only to Job types that declare it
   and only once a measured spike has shown it pays for them: short single-goal Jobs, never a
   Session. Bind-mounts the worktree and the jj store, and carries a setup-token credential
   instead of the Keychain. Its wrap builds the runtime's run argv; every other runtime command it
   makes runs through the bounded call handed to it.

   HIDES the container runtime's CLI, mounts and credentials.")
