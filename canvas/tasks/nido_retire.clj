(ns canvas.tasks.nido-retire
  "Self-spec: `tasks.nido-retire` — the host's half of a cutover, run on the machine a clutch leaves.

   A COMPOSITION ROOT on a host outside nido's runtime: it boots the clutch's services out of the
   host's supervisor, waits for the Attempts they left running, ends the sessions' processes by
   their recorded pids, and records the retire the export requires."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.launch :as launch]
            [canvas.tasks.nido-clutch :as clutch-task]
            [fukan.common.typing.malli]))

(Module nido-retire
  "The host's half of a clutch's cutover: retire its host services, and carry the credentials only
   the host reads into its export."
  (Operation unit-names
    "The names the host's supervisor knows a clutch's three services by: LaunchAgent labels on
     macOS, systemd --user units on Linux. Pure."
    {:signature [:=> [:catn [:clutch [:maybe :string]]] [:vector :string]]})
  (Operation host-turns
    "The Attempts a host started that still run out of a home: each pid record with no exit whose
     process — started no later than the record — still lives; a session's service Job, which ends
     only with its session, is none."
    {:signature [:=> [:catn [:home :string]] [:vector :map]]})
  (Operation to-end
    "Of the recorded pids a process holds, those the retire ends: all but the
     awaited Attempts', whatever else names their pid — a session's service among them — each once by pid,
     a postmaster marked as one. Pure."
    {:signature [:=> [:catn [:recorded [:sequential :map]]] [:vector :map]]})
  (Operation standing-of
    "Whether a running process is the one records name by its pid: recorded, where it started no
     later than the time an entry gives and its command line or directory names the clutch; another's, where it
     started after every entry and names none of it, both read; else in doubt. Pure."
    {:signature [:=> [:catn [:proc :map] [:records [:sequential :map]] [:roots [:sequential :string]]] [:enum :recorded :doubt :other]]
     :delegates [clutch/relocator]})
  (Operation host-processes
    "Every process a record under the home names that still runs, but the Attempts — read by the
     export's own scan — each with whether it is shown to be the one recorded or in doubt
     (standing-of); one shown to be another's, or ended before it was judged, is none."
    {:signature [:=> [:catn [:home :string]] [:vector :map]]
     :delegates [to-end standing-of clutch-task/recorded-processes]})
  (Operation end-processes!
    "End those processes by their recorded pids: the others by SIGTERM first, then the postmasters
     by SIGINT (fast shutdown), each awaited, each looked at again as it is signalled; never by
     pattern, never SIGKILL. Answers what still runs."
    {:signature [:=> [:catn [:ps [:sequential :map]]] [:vector :map]]})
  (Operation ended-attempts
    "How each Attempt the retire waited for ended: the exit its wrapper wrote, carried by the export
     so the runtime's core reads its outcome from it, or none."
    {:signature [:=> [:catn [:home :string] [:turns [:sequential :string]]] [:vector :map]]})
  (Operation keychain-items
    "The Keychain item names a host clutch kept a credential under: per clutch, then bare. Pure."
    {:signature [:=> [:catn [:svc :string] [:clutch :string] [:home :string]] [:vector :string]]})
  (Operation retire-host-cmd
    "`bb nido:runtime:retire-host [:clutch <c>] [:wait <s>] [:stop-sessions true] [:leave [<pid> …]] [:dry-run true]`:
     boot the services out for good — a unit a login would start again is not — await the host's Attempts and say how each ended, end every
     other process shown to be a recorded one when asked, name each in doubt and complete only once it
     is gone or the person's :leave says it is not the clutch's, check the dashboard's port is free, and record the retire
     in the home (retired-host.edn), an earlier retire's record removed as it starts — refused before anything is touched while an agent of the
     person's works on what the cutover copies (agents-in; the core's own turns, turn-of, are
     waited for instead); what still runs is named with its pid, its record and the command
     that ends it. Refused in nido's runtime. Every process it starts is a bounded call of
     a process declared unenclosed, as the desk is."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [unit-names host-turns host-processes end-processes! ended-attempts
                 agent-processes agents-in parents turn-of worktrees-of launch/desk-unenclosed! launch/sh!]})
  (Operation agent-processes
    "The agents a process listing names: each process whose program, or the script a node or bun
     runs, is named claude or codex. Pure."
    {:signature [:=> [:catn [:ps-out :string]] [:vector :map]]})
  (Operation agents-in
    "Of those agents, the ones working under one of the clutch's roots — its home, its projects'
     checkouts and worktrees — or whose directory could not be read: what holds the retire, since
     what one writes after the import copies stays on the host. Pure."
    {:signature [:=> [:catn [:agents [:sequential :map]] [:roots [:sequential :string]]] [:vector :map]]})
  (Operation worktrees-of
    "A project's worktrees directory as its session.edn names it, read from a home on the host. Pure
     but for the home directory ~ expands to."
    {:signature [:=> [:catn [:p :string] [:dir :string] [:configured [:maybe :string]]] :string]
     :delegates [clutch-task/worktrees-of]})
  (Operation parents
    "Each process's parent, from a process listing. Pure."
    {:signature [:=> [:catn [:ps-out :string]] [:map-of :int :int]]})
  (Operation turn-of
    "The running Attempt a process descends from, or nil: an agent that descends from one is the
     clutch's own turn, never the person's. Pure."
    {:signature [:=> [:catn [:pid :int] [:parents [:map-of :int :int]] [:roots [:set :int]]] [:maybe :int]]})
  (Operation preflight-refusals
    "Why the preflight refuses: something it could not measure — never a sum that leaves it out —
     what is free unread, too little free, and what CODE leaves out. Pure."
    {:signature [:=> [:catn [:rows [:sequential [:tuple :string [:maybe :int]]]] [:free [:maybe :int]] [:gaps [:sequential :string]]]
                 [:vector :string]]})
  (Operation docker-df-bytes
    "The bytes H2 copies when it moves Docker's data root, as `docker system df` reports them in
     Docker's decimal units: on the containerd image store its local volumes and containers alone
     (images and build cache stay in containerd's own root), on the classic store every row — or
     nil where a counted line is not one Docker writes, or one is missing: never nothing to copy. Pure."
    {:signature [:=> [:catn [:out [:maybe :string]] [:containerd-store? [:? :boolean]]] [:maybe :int]]})
  (Operation containerd-store?
    "Whether `docker info`'s driver status names the containerd image store; false where it cannot
     be told, so every row is counted. Pure."
    {:signature [:=> [:catn [:out [:maybe :string]]] :boolean]})
  (Operation harness-source
    "The checkout a harness.edn borrows from, by its name: the runtime's /nido/code/<name>/ or a host
     checkout's ~/Code/<name>/. Pure but for the home directory."
    {:signature [:=> [:catn [:from [:maybe :string]]] [:maybe :string]]})
  (Operation code-gaps
    "What the cutover's CODE leaves out that the clutch needs: each project's checkout — on another machine, where the
     recorded one is not, the one named as it is — its worktrees outside it, fukan (every design reading runs it from the code volume), and the checkout a
     project's harness borrows from. Pure."
    {:signature [:=> [:catn [:projects :map] [:code [:map-of :string :string]] [:existing [:set :string]]] [:vector :string]]})
  (Operation preflight-cmd
    "`bb nido:runtime:preflight :clutch <c> :code {…} [:data-root <dir>]`: what the move writes into
     the runtime — the home as the import streams it, less its history and its finer measurements, each CODE directory, the
     carried agent files, and off a Mac Docker's current data root where H2 copies it onto another
     filesystem — against what is free where the runtime will write (a Mac: OrbStack's disk;
     elsewhere :data-root, H2's target, never the root being left; none named is a refusal); refused where any of it could not be measured, short, and where
     CODE leaves out what the clutch needs; the person's agents named, apart from the core's own
     turns. Refused in nido's runtime."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [code-gaps harness-source preflight-refusals docker-df-bytes containerd-store? parents turn-of worktrees-of agent-processes agents-in clutch-task/stream-filter
                 clutch-task/export-exclusions clutch-task/carried-logs clutch-task/copy-bytes
                 clutch-task/copied-from launch/desk-unenclosed! launch/sh!]})
  (Operation carry-credentials-cmd
    "`bb nido:runtime:carry-credentials :into <export>`: write into an export the credentials only
     the host reads — the Keychain's, `gh auth token`, the Claude token — named in its manifest, so
     the import stores them before the clutch starts; a rehearsal's export reads none of the host's.
     Exits 1 when the clutch would have no Claude account or GitHub token."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [keychain-items launch/desk-unenclosed! launch/sh!]}))
