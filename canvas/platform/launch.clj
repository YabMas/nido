(ns canvas.platform.launch
  "Self-spec: `nido.platform.launch` — the one place nido starts an operating-system process (the
   factory design, ws-20261205-0d3cbd). Its SpawnSeam is the only one declared."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.vocab.launch :refer [SpawnSeam]]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.test-slot :as test-slot]
            [fukan.common.typing.malli]))

(Kind Recorded
  "What the recorder port answers when the launcher asks the core to commit an Attempt's record,
   or asks whether an owned process's Owner is durable, one of three: committed, refused by the
   core with its reason, or the core unreachable. Only :committed lets a process start; it carries
   the commit time of the record it committed or of the Owner it confirmed, which for an Attempt's
   record is that Attempt's committed start."
  [:or
   [:map {:closed true} [:recorded [:= :committed]] [:position :int] [:committed-at :int]]
   [:map {:closed true} [:recorded [:= :refused]] [:reason :keyword]]
   [:map {:closed true} [:recorded [:= :unreachable]] [:cause :string]]])

(Kind Started
  "What start-attempt! answers: the started Attempt's handle, carrying its committed start — the
   :committed-at the recorder port answered for its record — or why it did not start: its record
   was not committed, its Enclosure could not be made, or the host refused to start its process. With
   :may-run, its Enclosure's id, it is not known that nothing started: its container's start was not
   plainly refused, so the Attempt is over only once end-unanswered! confirms it."
  [:or
   [:map {:closed true} [:started [:= true]] [:job :string] [:attempt :int] [:enclosure :string]
    [:started-at :int]]
   [:map {:closed true} [:started [:= false]] [:refused [:enum :unrecorded :enclosure-failed :host-refused]]
    [:because :string] [:may-run {:optional true} :string]]])

(Kind StartOver
  "Whether it is confirmed that nothing of an Attempt whose start was not answered for runs or will;
   where it is not, the Enclosure still held and why."
  [:or
   [:map {:closed true} [:over [:= true]]]
   [:map {:closed true} [:over [:= false]] [:enclosure :string] [:why :string]]])

(Kind KeptRecord
  "What the launcher kept of one Attempt, read back for a reader of how it went: when it started,
   when its output was last written, all it wrote to its stdout — which its executor parses to its
   outcome — the last its stderr carried, its whole stderr, the forks the
   host refused it while it ran — what its own Enclosure refused it, as the wrapper kept it, with the
   rise in refusals at the launcher's cgroup and its ancestors from a count kept just before its
   launch to its end, where the launcher saw its end; nil where nothing was counted — the usage its
   Enclosure was sampled at while it lived and at its end, each figure its largest reading; and every path
   of the record that could not be read, with why. Its conversation and whether it asked are the
   executor's, carried on the committed Attempt."
  [:map {:closed true}
   [:started-ms [:maybe :int]] [:last-write-ms [:maybe :int]] [:stdout [:maybe :string]]
   [:stderr-tail [:maybe :string]]
   [:stderr [:maybe :string]] [:forks-refused [:maybe :int]] [:usage :map]
   [:unreadable [:vector [:map [:file :string] [:why :string]]]]])

(Kind Outcome
  "The one outcome a started Attempt ends with, as a process ended and nothing more: it exited
   with a code, a clock the launcher watches ran out, or it was ended on request. Which JobState
   that means is core-job's, never the launcher's."
  [:or
   [:map {:closed true} [:ended [:= :exited]] [:exit :int]]
   [:map {:closed true} [:ended [:= :clock]] [:clock [:enum :start-to-close :heartbeat]]]
   [:map {:closed true} [:ended [:= :on-request]]]])

(Kind Streams
  "How an owned process's standard streams are connected, each one of three: kept by the
   launcher's wrapper in the file beside its exit (:kept — for :in, nothing to read), piped back to
   the caller, which speaks to the process over it for as long as it lives (:pipe), or the caller's
   own, inherited (:inherit)."
  [:map {:closed true}
   [:in [:enum :kept :pipe :inherit]]
   [:out [:enum :kept :pipe :inherit]]
   [:err [:enum :kept :pipe :inherit]]])

(Kind Spawned
  "What start-owned! answers: the started process's Enclosure and pid, with each stream its
   Streams pipe back to the caller, or why nothing started — the recorder port answered that the
   Enclosure's Owner is not durable, or that the core could not be reached, the Enclosure could
   not be made, or the host refused to start its process."
  [:or
   [:map {:closed true} [:started [:= true]] [:enclosure :string] [:pid :int]
    [:start-log {:optional true} :string]
    [:in {:optional true} :any] [:out {:optional true} :any] [:err {:optional true} :any]]
   [:map {:closed true} [:started [:= false]]
    [:refused [:enum :unowned :unreachable :enclosure-failed :host-refused]]
    [:because :string]]])

(Kind Tethered
  "What start-tethered! answers: the started process's pid, with each stream its Streams pipe back
   to the caller, or that the host refused to start it, and why."
  [:or
   [:map {:closed true} [:started [:= true]] [:pid :int]
    [:in {:optional true} :any] [:out {:optional true} :any] [:err {:optional true} :any]]
   [:map {:closed true} [:started [:= false]] [:refused [:= :host-refused]] [:because :string]]])

(Kind CallResult
  "What a bounded call answers: its exit and output, that its deadline ended it, or that it could
   not be started and why — refused as :unenclosed where its caller runs in no Enclosure and is not
   the desk on a machine that holds no clutch."
  [:or
   [:map {:closed true} [:exit :int] [:out :string] [:err :string]]
   [:map {:closed true} [:timed-out [:= true]]]
   [:map {:closed true} [:not-started [:= true]] [:refused {:optional true} [:= :unenclosed]]
    [:message :string]]])

(Kind Exit
  "How a process no launcher awaits ended, read from the exit record the launcher's wrapper keeps
   for it: its exit code once it has ended, :running while it still runs, or :unrecorded when it
   went with no exit written — a SIGKILL or an out-of-memory kill, the only ends the wrapper
   cannot record."
  [:or
   [:map {:closed true} [:exit :int]]
   [:map {:closed true} [:running [:= true]]]
   [:map {:closed true} [:unrecorded [:= true]]]])

(Module platform-launch
  "Starts processes, and nothing else does. What callers depend on is the public vars of
   nido.platform.launch that its requirers use: the entry points that start a process, and the
   helpers a start is composed with or read back through. Every process it starts sits on two
   independent axes, and each entry point is one point on them.

   WHOSE it is. A recorded Owner: the start asks first through the recorder port each process's
   composition root binds — the core daemon to its writer; the verb that sets up a clutch, for what
   it starts before its core answers, and an upgrade and its restore, for what they start while the
   core they stopped is down, to a read of the store they open; every other process to the core
   client — starts nothing on any answer but :committed, and places the process in that Owner's
   Enclosure (a bounded call in its caller's). Or, for the desk alone on a machine that holds no
   clutch, the desk's own lifetime, unrecorded and in no Enclosure.

   WHAT ENDS it. Its Launcher, awaiting it to one Outcome: a one-shot Attempt, started by
   start-attempt! once its Job's record is durable and the dispatcher admitted it, given its run
   directory and watched against its start-to-close and heartbeat clocks, each counted from the
   Attempt's committed start. Its Enclosure, and its
   caller's process where the caller asks: an owned process that is no Job's Attempt — a Session's
   chat, a clutch's service, a kept landing, the desk's connection on a machine that holds a
   clutch — started by start-owned!, each of its standard streams kept by the wrapper, piped back
   to its caller or inherited from it, as its caller's Streams say. The desk's end: the tethered
   process start-tethered! starts, unrecorded, with its tree. Its deadline: a bounded call — a
   short jj, git, gh, psql or sysctl command — run synchronously and ended with its descendants at
   the deadline. Every command an Enclosure driver runs is such a bounded call, handed to the
   driver's operation by its caller, so the drivers start nothing and need no edge back to this
   module.

   A service Attempt and an owned process both run under the launcher's exit-keeping wrapper, which
   writes the process's exit beside its output once it ends, on every way it ends but SIGKILL;
   exit-of reads it back, which is how the reaper learns how a service Attempt ended.

   HIDES the launch order on each pair of axes, the run directory protocol, the deadline and heartbeat
   watch, the exit-keeping wrapper and its record, and the process API."
  {:child [Recorded Started KeptRecord Streams Spawned Tethered Outcome Exit CallResult]}
  (Operation start-attempt!
    "Start a one-shot Job's admitted Attempt in its Enclosure once its record is durable, bound to the calling process as its Launcher; answers the Attempt's handle, or why nothing started."
    {:signature [:=> [:catn [:job :map] [:enclosure :map]] Started]
     :delegates [enclosure/wrap enclosure/refused-start? test-slot/note-job!]})
  (Operation await-outcome!
    "Block until a one-shot Attempt ends, watching its start-to-close and heartbeat clocks from its committed start, the :started-at its Started carries, and sampling its Enclosure's usage as it lives and at its end for kept-record; its one Outcome. A silence its caller's predicate excuses — an agent composing an answer it does not stream — is left to start-to-close."
    {:signature [:=> [:catn [:started Started] [:opts [:? [:map [:quiet-excused? {:optional true} fn?]]]]] Outcome]}
    (Claim an-attempt-is-ended-with-its-whole-enclosure
      "An Attempt its Launcher ends — at its start-to-close, at its heartbeat, or on request — is ended with every member of its own Enclosure, one whose parent has already exited among them, and with no member of another Enclosure nested under it. Its members are those the Enclosure's driver names as it is ended: where the driver's membership is reconstructed, a process it can no longer trace to the Enclosure is not one of them. Where the Enclosure's driver does not confirm that end, it is asked again until it does, for as long as the Launcher's process lives; the Attempt's Outcome does not wait for that past a bounded grace."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation kept-record
    "What the launcher kept of an Attempt, read from its run directory, which no other module reads."
    {:signature [:=> [:catn [:job :string] [:attempt :int]] KeptRecord]})
  (Operation expire-outputs!
    "Delete the stdout kept of every Attempt of one JobType that wrote its exit longer ago than an age, leaving the rest of its record; answers how many files went and the bytes they held. An Attempt with no exit written is left alone. For a JobType whose output nobody reads back once its Job has ended."
    {:signature [:=> [:catn [:job-type :string] [:min-age-ms :int] [:now-ms :int]]
                 [:map [:files :int] [:bytes :int]]]})
  (Operation history-file
    "A file of the home, or — where the home holds none and the clutch reads a cutover's history —
     the same file the old host home left in one of the trees it keeps as history (an Attempt's or a
     run's logs), read-only."
    {:signature [:=> [:catn [:f :any]] :any]})
  (Operation start-owned!
    "Start a process that is no Job's Attempt in an Enclosure once the recorder port answers that its Owner is durable, under the exit-keeping wrapper, its standard streams connected as `streams` says; it ends when it exits or its Enclosure is ended, and, when `ends` is :caller, also with its tree when the calling process ends. Answers its pid and the streams piped back to the caller, or why nothing started, the host's refusal among them."
    {:signature [:=> [:catn [:enclosure :map] [:argv [:sequential :string]] [:streams Streams]
                     [:ends [:enum :enclosure :caller]]] Spawned]
     :delegates [enclosure/wrap]})
  (Operation start-tethered!
    "Start a process tied to the calling process's lifetime, with no recorder port asked and in no Enclosure, ended with every process under it when the caller ends; offered to the desk, on a machine that holds no clutch, and to a chat's relay, whose agent is its container's one work. Answers its pid and the streams piped back to the caller, or that the host refused to start it."
    {:signature [:=> [:catn [:argv [:sequential :string]] [:streams Streams]] Tethered]})
  (Operation operator-enclosure
    "Its clutch's operator Enclosure where this process runs — in nido's runtime its own container — as the process's composition root gives it: of class :operator, owned by the :operator Owner its clutch's core store records — for an owned process a person's verb or the dashboard starts past itself; refused, by a throw, where no root gave one."
    {:signature [:=> [:catn] enclosure/Enclosure]})
  (Operation launcher
    "This process as a Launcher — its host, pid and when it started — as an Attempt's record binds it, for a Job's opener to record itself before any Attempt of the Job is recorded."
    {:signature [:=> [:catn] [:map [:host :string] [:pid :int] [:process-started :int] [:start-ticks {:optional true} :int]]]})
  (Operation start-ticks
    "When a process of this container started, in the kernel's ticks since it booted, which no change of the wall clock moves; nil where there is none."
    {:signature [:=> [:catn [:pid :int]] [:maybe :int]]})
  (Operation exit-of
    "How a service Attempt or an owned process ended, from the exit record its wrapper kept."
    {:signature [:=> [:catn [:kept :string]] Exit]})
  (Operation apart-attempt?
    "Whether an Attempt was started apart from the process that started it — detached, in a Job's
     container — so that, its Launcher gone, another process can await it to its end: its run
     directory names such an Enclosure, and its wrapper's exit is written or its driver keeps it."
    {:signature [:=> [:catn [:job :string] [:attempt :int]] :boolean]
     :delegates [enclosure/exit-status]})
  (Operation start-open?
    "Whether an Attempt's detached start is under way or was never answered for, by what its run
     directory says alone."
    {:signature [:=> [:catn [:job :string] [:attempt :int]] :boolean]})
  (Operation unanswered?
    "Whether an Attempt whose Launcher is gone can only be ended, not awaited: its start was never
     answered for, it wrote no exit, and nothing is read to run in its container; nil where that
     reading did not answer."
    {:signature [:=> [:catn [:job :string] [:attempt :int]] [:maybe :boolean]]
     :delegates [start-open? enclosure/members]})
  (Operation end-unanswered!
    "End and remove what an Attempt's start may have started, one try; whether it is confirmed that
     nothing of it runs or will. The Enclosure is the caller's word for an Attempt whose run
     directory is gone."
    {:signature [:=> [:catn [:job :string] [:attempt :int] [:enclosure [:maybe :string]]] StartOver]
     :delegates [enclosure/end! enclosure/remove! enclosure/exit-status]}
    (Claim an-unanswered-start-is-over-only-once-gone
      "A Job container's start that was not plainly refused — it ran out its deadline, lost its connection, threw, or failed in words that do not say nothing was made — is answered :may-run, and end-unanswered! confirms it over only when three things hold, in this order: the call that made the start has returned or its process was ended; the container was then removed, or the runtime said there is none; and the runtime then said, asked again, that it holds no such container. An answer that did not come confirms none of them. Nothing of the Attempt runs after that: its program is started by a request the start's own call sends only once the request that makes the container is answered, so a container still made after that call is gone is never started. An Attempt no start was made for — thrown on before the start's own call, so neither its run directory nor the process that began it holds one — is not answered :may-run, and is confirmed over at once; a start that was made is still held where its run directory is gone, by what the process that made it holds."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation still-held
    "End what is left in an Enclosure, one try: nil once it is confirmed to hold no process, else
     why it is not."
    {:signature [:=> [:catn [:id :string]] [:maybe :string]]
     :delegates [enclosure/members enclosure/end!]})
  (Operation end-ended!
    "End what is left of an Attempt that was ended rather than exited, one try, and whether it is
     confirmed that nothing of it runs. The Enclosure is the caller's word for an Attempt no record
     of which is kept."
    {:signature [:=> [:catn [:job :string] [:attempt :int] [:enclosure [:maybe :string]]] StartOver]
     :delegates [still-held]})
  (Operation may-run?
    "Whether a Job may still run in an Enclosure: it holds a process, or its driver did not say."
    {:signature [:=> [:catn [:id :string]] :boolean]
     :delegates [enclosure/members]})
  (Operation held-for
    "What to say of an Enclosure not confirmed gone: its id, why, and for a Job's container the
     command that removes it by hand."
    {:signature [:=> [:catn [:enclosure :string] [:why :string]] :string]})
  (Operation release!
    "Let go of what is kept of an Attempt past its end once its outcome is recorded: a Job's
     container, stopped and kept for its exit, is removed."
    {:signature [:=> [:catn [:job :string] [:attempt :int]] :any]
     :delegates [enclosure/remove!]})
  (Operation call!
    "Run a short command to its end or its deadline, inside the caller's Enclosure: the one the calling process was started inside, else the one its composition root bound, into which the call is wrapped; refused where there is neither, unless the caller is the desk on a machine that holds no clutch."
    {:signature [:=> [:catn [:argv [:sequential :string]] [:opts :map]] CallResult]
     :delegates [enclosure/wrap]}
    (Claim a-call-is-started-as-its-process-exits
      "A bounded call under way or made while its process exits is started all the same: deleting the launcher's named pipes at exit never removes the name of a pipe a call has taken but not yet started its program on, and no pipe or directory of pipes is made once that deletion has run."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim pipes-are-to-be-deleted-at-exit-once
      "A process arranges for its named pipes to be deleted as it exits at most once, however many times the directory they lie in could not be made."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation desk-unenclosed!
    "Declare the calling process the desk on a machine that holds no clutch, which runs in no Enclosure, so a bounded call it makes runs under its deadline alone; offered to the desk, to the bootstrap's image build (`bb nido:runtime:image:build`), which runs on a host outside nido's runtime, where no driver encloses, and to a Docker gate, a container of its own that starts nothing else."
    {:signature [:=> [:catn] :nil]})
  (Operation sh!
    "A bounded call answered as an exit and its output whatever became of it, for a caller that reads nothing else: a deadline that ended it reads exit 124, a start the host refused exit 127, each with why on its stderr; asked to check, any exit but 0 throws."
    {:signature [:=> [:catn [:opts :map] [:argv [:* :any]]]
                 [:map [:exit :int] [:out :string] [:err :string]]]
     :delegates [call!]})
  (Operation argv-in
    "The argv that runs `argv` in directory `dir` with `env` added to the environment it inherits (a nil value removing the variable), for a start that takes neither — an owned process's."
    {:signature [:=> [:catn [:dir [:maybe :string]] [:env [:maybe :map]] [:argv [:sequential :string]]]
                 [:vector :string]]})
  (Operation exec!
    "Replace the calling process with a command run in a directory — a person's terminal hand-off to an agent. No process starts, so it stays in the caller's Enclosure; given an Enclosure instead, the command is started inside it, wrapped by its driver, once the recorder port answers that its Owner is durable, and nothing is started otherwise."
    {:signature [:function [:=> [:catn [:argv [:sequential :string]] [:dir [:maybe :string]]] :any]
                 [:=> [:catn [:argv [:sequential :string]] [:dir [:maybe :string]] [:enclosure :map]] :any]]
     :delegates [argv-in enclosure/wrap]}))

(SpawnSeam job-launch
  "The job launcher is the only namespace that starts a process. Its launchers start what its
   caller's deadline does not end — a Job's Attempt, an owned process, the desk's tethered one, a
   person's hand-off; its tool calls are the bounded call, which sh! and every Enclosure driver's
   command (the container driver's docker calls among them) reach it through, and the ending of what
   a start nobody answered for may have left."
  {:names      ["nido.platform.launch"]
   :launchers  [start-attempt! start-owned! start-tethered! exec!]
   :tool-calls [call! end-unanswered! still-held end-ended!]})
