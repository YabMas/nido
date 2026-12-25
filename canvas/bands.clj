(ns canvas.bands
  "Nido's high-level design: the bands, and what each may depend on.

   `Band` itself is fukan's — `fukan.common.vocab.code.band`, promoted out of this file once a
   second project wanted it. What lives here is only what is nido's: which strata this codebase
   has, which namespaces each claims, and which of them may reach which.

   Membership is DERIVED from the namespace path rather than authored, which is what the
   2026-05-28 restructure bought: every band is a package under src/nido/, so a namespace's band
   is readable from its name and cannot drift from the tree."
  (:require [fukan.common.vocab.code.band :refer [Band]]))

;; ── the bands, floor first ───────────────────────────────────────────────────

(Band Platform
  "Generic low-level libraries and the nido home. Depends on nothing."
  {:prefix ["nido.platform."]})

(Band Metrology
  "Measuring what nido's work consumes: samplers that read the host, nido's units, their JVMs,
   Postgres, named directories and the agent conversations on the machine as points; a local
   append-only series store with downsampled tiers; and the pure math over a series — windows,
   rates, spikes.

   It measures NAMED UNITS — scope and service unit names, the host, a directory, an agent
   conversation named by its provider's id — and knows nothing of sessions, runs or workstreams: the owner a unit name encodes is Platform's to
   decode, and joining a series to the work that caused it belongs above, in a read model. That
   is why it may reach Platform and nothing else: a sampler that knew a workstream would measure
   what nido believes rather than what the kernel reports. Tools measure; agents interpret."
  {:prefix ["nido.metrology."]
   :may-depend [Platform]})

(Band Library
  "Libraries nido develops inside its own codebase that are meant to outlive it:
   `nido.libraries.ui`, the UI machinery a server-rendered Clojure + Datastar app builds its
   visual components with; `nido.libraries.murmur`, which keeps derived relations up to date
   over an append-only log of facts at a cost proportional to the change; and
   `nido.libraries.dock`, a docking layout for such an app, which loads from a root of its own
   with its own deps.edn.

   It depends on NO other band, not even Platform, and that is the whole point of the band. A
   library here is held to the shape it would have in a repo of its own — a dependency nido takes,
   never a part of nido — so lifting it out later is a move of files, not an unpicking of
   requires. Only the bands that consume it may reach it."
  {:prefix ["nido.libraries."]})

(Band Domain
  "Nido's domain, declared: one vocabulary of what a workstream holds — Workstream, UnitOfWork,
   Session, Job and its call, OperatorAsk, Grant, Watch, ReviewClaim, the inbox — each noun in a
   namespace of its own with its behaviour beside it, and the actors and scenarios over them, as
   literal Lexicon declarations assembled in `nido.domain.model`. It is the reading of the core's
   state a person, a test and a design share; the core is held to it by a generative property
   (`nido.domain.model-test`), never by a call.

   It depends on NO band of nido's: it requires Lexicon alone, so it states what the domain is
   without reaching into how any band keeps it. No band depends on it either, Core included —
   the core keeps its own state shape for its folds, and the projection from that state onto
   these words lives beside the tests, where a mismatch fails a run instead of a build. A band
   that comes to speak these words (a reading on Surface, a check in Design) reaches it by
   adding it to its :may-depend."
  {:prefix ["nido.domain."]})

(Band Design
  "Reading a project's declared design and checking its code against it.

   A capability band over the floor: it shells to fukan and reads
   findings back. It is deliberately NOT a floor namespace despite everything
   above eventually wanting it — high fan-in is not what makes something
   generic, and a seam that knows what a `canvas/` is belongs to nido, not to
   its standard library."
  {:prefix ["nido.design."]
   :may-depend [Platform]})

(Band Integration
  "Outbound adapters: Notion, Slack, GitHub, video transcription, and the Agent Client Protocol
   a coding agent is spoken to over."
  {:prefix ["nido.notion." "nido.slack." "nido.github." "nido.transcribe." "nido.acp."]
   :may-depend [Platform]})

(Band Session
  "Bringing a development session up and down: worktrees, services, the session home."
  {:prefix ["nido.session." "nido.bench."]
   :may-depend [Platform Integration Design]})

(Band Core
  "The coordination core: one daemon that is the single writer of one store, the Turns it runs
   and the conductor that disposes of their asks. It replaces the work plane below, which the
   cut-over retires.

   A band of its own rather than a member of the work plane, because it is the work plane's
   successor and shares none of its namespaces. Its reach starts at the floor and grows one
   realised edge at a time, as everywhere in this file.

   Its provider adapters (`nido.executor.*`) are in it too, under a prefix of their own so that
   \"names no provider\" is checkable by prefix: a namespace outside `nido.executor.` that
   requires an adapter is visible as exactly that. Only `nido.executor.registry` is reached from
   outside the prefix — by the core's composition root and by `nido.coordinator.agent`, the seam
   for an agent call that is not a Turn — and it names every provider so nothing else has to.
   They are not a band apart, because their hooks reach the core's ask rules and the core's
   composition root reaches them: apart, the two would be a cycle.

   It reaches `Metrology` for one reading: an ended Attempt's tokens, read off its conversation's
   transcript by the count the agent series is sampled with, at the composition root that hands
   every reported end to the writer. The transcript is the provider's own durable record — it
   outlives a Launcher that died, and holds a headless Codex call's usage whole where its stream
   prints an estimate — so every AccountingRow's tokens come from one source the host keeps.
   Metrology still knows no Job: the core hands it a conversation and a start, nothing else.

   It reaches `Library` for Murmur: the core's log is Murmur's, its vocabulary
   (`nido.core.vocab`) is declared against Murmur's."
  {:prefix ["nido.core." "nido.executor."]
   :may-depend [Platform Metrology Library]})

;; ── the work plane, floor first ──────────────────────────────────────────────
;;
;; The six strata that were one `Coordination` band until 2026-08-30. Fifty-two namespaces and
;; 157 dependencies between them, about which a single band could say nothing: everything was
;; permitted to reach everything, and the only claim on record was that the region existed.
;;
;; They are SIBLINGS rather than sub-bands of a retained `Coordination`, and that is forced, not
;; stylistic. A band's membership is every namespace under its prefix, so a child's members are
;; also the parent's; a child's own internal edge then demands `Child :may-depend [Parent]` while
;; the parent reaching its children demands the reverse, and the acyclicity law refuses the pair.
;; Nesting can seal a LEAF sub-region. It cannot partition a band — the parent has to dissolve.
;;
;; Every `:may-depend` below is the reach the code actually has, measured, with nothing added as
;; headroom: a declared edge no call realizes is over-declaration, and the point of writing this
;; down is that the next edge has to be a decision rather than an accident.

(Band Report
  "`nido.coordinator.report` — the triage report: its schema, its parsers, its markdown.

   SHARED VOCABULARY, not a stratum member, and the dependency graph is what says so: six of the
   nine bands speak it — a Record validating an event, a Lane driving one, WorkPlane composing a
   workstream, Surface rendering it, Review judging it, Tasks printing it. It was inside `Record`
   until the seal made the question sharp, where it forced the surfaces to reach the persistence
   stratum for six pure accessors over a value.

   A value type every altitude speaks belongs to none of them. It reads nothing, writes nothing,
   and depends on no other stratum, so being reachable from all of them costs nothing. If a second
   such type appears it joins this band and the band becomes a package."
  {:prefix ["nido.coordinator.report"]
   :may-depend [Platform]})

(Band Reading
  "`nido.coordinator.reading.*` — what a workstream's records say, as pure functions of the records
   handed to them.

   A band of its own so that its purity is checked on every landing: it may reach Report, whose
   parse and vocabulary are pure, and nothing else — no store, no client, no clock, no floor. The
   core keeps these readings up to date as relations over its log, which holds only while what a
   reading answers is decided by what it was handed; a reading that fetched would be stale and
   nothing would say so. The core names them by symbol in its vocabulary and gains no edge to this
   band; the strata above fetch what a reading weighs and ask it."
  {:prefix ["nido.coordinator.reading."]
   :may-depend [Report]})

(Band Record
  "The durable records the work plane is about: workstreams, tickets, runs, sessions, and the
   filesystem paths and clock they are read and written through. Depends on no other stratum of
   the work plane — everything else depends on it.

   It reaches Core because a workstream's records are the core's: its identity and its ledger
   are committed by the core's writer and read back from the core's store, through
   `nido.core.client`. The ledger module keeps its interface and the core is where it keeps
   what it records — one store per workstream, written by one writer.

   It reaches Reading because what a ledger says is derived there: this band fetches the entries a
   reading weighs and answers with what the reading makes of them."
  {:prefix ["nido.coordinator.record."]
   :may-depend [Platform Session Report Reading Core]})

(Band Agent
  "`nido.coordinator.agent` — launch a headless agent for a run and wait for it, under a budget.

   A CAPABILITY the work plane offers, and it was inside `Daemon` until the question was asked
   directly. Nothing in Daemon reached it and it reached nothing in Daemon; its callers are two
   lanes, three Review namespaces and the composition root. It was grouped there by theme — an
   agent launcher sounds like part of a daemon — and the dependency graph never agreed.

   Its own band rather than a move into Lane, because Review needs it and Review has no business
   reaching eighteen lanes to get it. This is what the split buys: Review's daemon-side reach
   goes from eleven namespaces to one, and pid, halt, breakers, launchctl and the scheduler stop
   being things a judgment loop is permitted to touch."
  {:prefix ["nido.coordinator.agent"]
   ;; Core, for nido.executor.registry alone: the provider behind a call is the adapter's secret,
   ;; and the adapters are in Core.
   :may-depend [Platform Record Core]})

(Band Source
  "Where work arrives from: the source plugin registry, the Notion/Slack pollers, the manual
   envelope queue, and the routing and filtering that turns an arrival into a fire.

   It reaches `Session` because a session start that failed is an arrival too. The substrate
   keeps the failure — it is the only place every start passes through — and cannot reach the
   queue itself, so the source that turns kept failures into recovery fires has to read them.
   It reads; it starts, stops and repairs nothing, which stays the lifecycle's.

   It reaches Reading because which of those failures are settled, owed and held is derived there: the
   source fetches the recovery runs and what was kept, and answers with what the reading makes of them."
  {:prefix ["nido.coordinator.source."]
   :may-depend [Platform Integration Session Record Report Reading]})

(Band Daemon
  "The running coordinator: its scheduler, agent launcher, pid and heartbeat files, the
   brakes — circuit breakers, halt flag, startup reconciliation — and the collector loop that
   runs Metrology's passes on a schedule, beside the intake loop and outside the halt."
  {:prefix ["nido.coordinator.daemon."]
   :may-depend [Platform Integration Record Report Metrology]})

(Band View
  "Pure read models over the records, for the surfaces to render. No writes.

   It reaches Metrology for the read models that join what Metrology measured — the machine's
   units, the agent conversations' tokens — to the work that caused it, above both, so Metrology
   keeps knowing nothing of work and the records keep knowing nothing of what it measures. A
   person's page and an agent's verb read the one model each join produces.

   It reaches Reading because what a workstream's observation says is derived there: a view fetches
   and answers with what the reading makes of it."
  {:prefix ["nido.coordinator.view."]
   :may-depend [Platform Record Source Daemon Report Reading Metrology]})

(Band Lane
  "The verbs: pickup, promote, spawn, drive, ship, resume, intake, and the housekeeping
   reconciliations. Each lane advances a workstream from one state to the next.

   It reaches Reading because where a workstream stands is derived there: a lane fetches what the
   position weighs — the ledger, the binding, how the governing design stands, a drain's or a
   slice's own position, the sessions — and answers with what the reading makes of them."
  {:prefix ["nido.coordinator.lane."]
   ;; Core, for nido.core.client: a lane that names a workstream to the core names it by the
   ;; core's own stream key, so the key's spelling stays the client's.
   ;; Design, for nido.design.check: a drain's exit reads the declared design at a commit — the
   ;; graduation of its computed generics is checked on fukan's element reading of the canvas there.
   :may-depend [Platform Integration Session Design Record Source View Report Reading Agent Core]})

(Band Control
  "`nido.coordinator.control` — daemon control, as its callers ask for it: is the coordinator
   healthy, will this envelope run, pause it, resume it, clear a breaker.

   The work plane's SECOND facade, and it is separate because the first one is about a different
   subject. WorkPlane is the vocabulary of workstreams, tickets and runs; nothing in it wants to
   know about a pid file. Routing halt and breakers through it to satisfy a dependency rule would
   have made one facade answer two unrelated questions, which is how a facade becomes a junk
   drawer. Two questions, two facades.

   It is the only thing above Record that may reach Daemon, which is what makes the seal mean
   something: a surface asking whether the coordinator is up goes through here, and a surface
   cannot reach a launchd plist at all.

   It reaches `Core` for the release the clutch's services run: which one, how it stands to nido's
   main, and the person's update of it are daemon control, and the release is `nido.core.release`'s
   to describe. Without the edge the dashboard had no facade through which to ask either."
  {:prefix ["nido.coordinator.control"]
   :may-depend [Platform Record Source Daemon Report Core]})

(Band WorkPlane
  "`nido.coordinator.work` — the single vocabulary every surface is meant to wrap.

   Its own prefix, and its own band, because being separately addressable is the whole point: a
   surface that may depend on WorkPlane and not on the strata beneath it is a facade with teeth.
   That is NOT yet declared — 110 of the 117 edges into the work plane currently go around this
   namespace — so the seal is a decision still to be made, not a claim this file makes.

   It reaches Reading because what a row's card offers and says is derived there: the work plane
   fetches what a reading weighs and answers with what the reading makes of it."
  {:prefix ["nido.coordinator.work"]
   :may-depend [Platform Integration Session Record Source View Lane Report Reading Core]})

;; ── the bands above the work plane ───────────────────────────────────────────

(Band Review
  "The judgment loops over a record, a design, a diff."
  {:prefix ["nido.review."]
   :may-depend [Platform Session Design Record Report Control Agent]})

(Band Boot
  "The daemon composition root: it wires the other bands together, and is reached
   by nothing but the task that starts it.

   It does NOT declare a dependency on Surface, and that omission is the point. A
   composition root sits above everything, so `Surface :may-depend [Boot]` is the
   direction that holds — a task starting the daemon is what tasks are for. The
   daemon used to start and stop the dashboard HTTP server itself, which made the
   reverse edge real; it now takes a dashboard lifecycle as an argument and the
   task supplies both. The declaration is what forced that."
  {:prefix ["nido.boot."]
   :may-depend [Platform Integration Session Review Metrology
                Record Source Daemon Lane WorkPlane Report Control Agent Core]})

(Band Surface
  "The long-lived surfaces a human looks at: the TUI, the web dashboard, the views behind them.

   Five thousand lines that outlive any one command, which is why this is the band worth sealing
   and `Tasks` is not.

   TWO facades above it, not one. `WorkPlane` carries the vocabulary of workstreams, tickets and
   runs; `Control` carries daemon control — health, brakes, breakers — and they are separate
   because they answer different questions (see `Control`). `View` reads and `Report` renders.

   The seal is NOT yet what those four would make it, and this docstring used to say otherwise:
   it claimed `WorkPlane` to act, `View` to read and nothing beneath, which is the seal intended
   rather than the one declared. A reader trusting it believed in a seal that was never enforced,
   and the conformance law checks the declaration. What is actually reached beneath: `Session` in
   seventeen live call sites across five namespaces, and `Platform` plus `Integration` in sixteen
   more. Closing the Session edge is FU-37, and the three permissions nothing uses at all —
   `Review`, `Boot`, `Design` — are FU-38."
  {:prefix ["nido.ui."]
   :may-depend [Platform Integration Session Review Boot Design
                View WorkPlane Control Report Library]})

(Band Tasks
  "The bb task entry points — one namespace per CLI verb.

   A COMPOSITION ROOT band, not a surface, and the split from `Surface` is the point. A task is
   a hundred-odd lines of parse-the-args, call-the-domain, print; its job is to wire strata
   together for exactly one command, which is what a composition root is for. Boot is the same
   shape for the daemon. Holding them to a facade would push a hundred forwarding functions into
   `work` and make it shallow — the opposite of what a facade is for.

   Its reach is wide and DECLARED, so it is still checked: a task reaching somewhere new is a
   line in this file, not an accident. It reaches `Surface` for the same reason Boot does not:
   a task STARTS the TUI and the dashboard, and starting them is what tasks are for.

   ⚠ NAMING. A task namespace mirrors its bb task path — `bb nido:notion:views` is
   `tasks.nido-notion-views` — and when that path also names a production namespace, the mirror
   collides: fukan pairs a design Module to a namespace by treating `-` and `.` alike and taking
   a dotted suffix, so `tasks.nido-notion-views` answered to `notion-views` exactly as
   `nido.notion.views` did. Both modules then claimed both namespaces, and everything downstream
   read a pairing that was no longer one. A task whose path shadows a production namespace ends
   in `-cmd` — the marker has to be at the END, because a suffix match is all that reads it. Two
   do; the rest need nothing. Forgetting it is not silent any more: fukan's
   `:correspondence/module-ambiguous` fails the check."
  {:prefix ["tasks."]
   :may-depend [Platform Integration Session Review Boot Design Surface
                Record Source Daemon View Lane WorkPlane Report Control Agent Core
                Library Metrology]})
