(ns canvas.claims.strata-seats
  "The claims the seats-and-generations design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.generation :as generation]
            [canvas.coordinator.record.seats :as coordinator-record-seats]
            [canvas.coordinator.record.standing :as standing]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.coordinator.report :as report]
            [canvas.coordinator.report.model :as model]
            [canvas.review.merge :as merge]
            [canvas.session.briefing :as briefing]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.provisioning :as provisioning]
            [canvas.session.test-pg :as test-pg]
            [canvas.tasks.nido-workstream :as nido-workstream]))

(Claim generation-partitions-ledger
  "Every ledger entry other than an intent, a baseline, a baseline's review or a retraction of one of those belongs to exactly one generation, the one opened by the newest :generation entry at or before it — so a :generation entry belongs to the generation it opens — and a ledger with no :generation entry is wholly its first generation. Intents, baselines, their reviews and their retractions belong to none and are read in every generation: a re-cut changes the design, not the status quo it was surveyed against, so a new generation starts from the workstream's intent and baseline, and a baseline retracted in any generation is retracted in all. record-generation is the one partition provider: a reader that reads by generation takes an entry's generation, the current span or the entry that opened it from there and cuts no generation itself."
  {:evidence "round" :owner generation/record-generation :reads [generation/record-generation] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-person
  "open-generation! is the one writer of a :generation entry: it refuses one while the workstream is closed between phases or unless it cites a :recut of the generation it closes, asks the guard its caller supplies of the workstream it reads under its append lock, and observes no execution state, and the generic appends refuse the kind, as they refuse a phase gate."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/open-generation! workstream/append-entry!] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-person-verb
  "generation-open* opens a generation carrying the person's words and the generation-defining element ids they approve, and it refuses while a review run of the workstream is live, naming the run, through the guard it hands open-generation!."
  {:evidence "round" :owner nido-workstream/generation-open* :reads [nido-workstream/generation-open*] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-person-verb-the-one-verb
  "generation-open* is the one verb a person runs to open a generation."
  {:evidence "round" :owner nido-workstream/nido-workstream :reads [nido-workstream/generation-open* nido-workstream/nido-workstream] :kind "guarantee" :source "judged"})

(Claim citations-within-generation
  "A record may cite an intent, a baseline, a baseline's review or a retraction of one of those whatever the generation, and otherwise only entries of its own generation, with three crossings allowed: a :generation entry cites the :recut of the generation it closes, a record cites the :generation entry that opened its own generation, and the first design of a generation supersedes the design that governed the generation before it, which the append check takes from record-generation. The append refuses any other citation that crosses a generation boundary."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim inherited-record-names-crossing
  "What a new generation inherits is carried two ways. Its :generation entry carries by value the claims the previous generation saw falsified with what falsified them, the tensions its :recut names as cause and the base revision the conductor chose, and cites only that :recut. Its first design supersedes the design that governed the previous generation, so that design's claims, rejected alternatives and the person's grants carry forward under the ordinary amendment reading, without a new intent or baseline. A new occupant's brief and the readings it is built from carry nothing an earlier occupant wrote or concluded except as a record the :generation entry carries; the conductor, which continues across the opening, is not bound by this in what it says in free messages. Accepted limit: a reading of a design's lineage — one that follows its supersession chain, as the amendment reading does — crosses the boundary through that first supersession, so a new generation's design round is shown earlier generations' designs and the decisions and findings that judged them."
  {:evidence "round" :owner report/coordinator-report :reads [report/coordinator-report] :kind "guarantee" :source "judged"})

(Claim strata-fixed-within-generation
  "Within a generation its generation-defining elements hold: its ids are fixed by one event — in a re-cut generation the :generation entry that opens it carries them; in a first generation the first design marking any element to be cleared or approved fixes them, and until then the generation has none — and record-generation reads a design's mark and nothing about how an element is carried."
  {:evidence "round" :owner generation/record-generation :reads [generation/fixed-ids generation/fixing-design generation/defining-ids] :kind "guarantee" :source "judged"})

(Claim strata-fixed-within-generation-append-refuses
  "The append refuses a later design of a generation whose generation-defining ids differ from the generation's fixed ones."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/check-entry workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim strata-fixed-within-generation-design-marks
  "A design's model marks which of its elements define its generation; a design that keeps the ids but moves a generation-defining element's secret — rather than its interface growing by an operation or a data type — is not cleared by the design round, which asks for a :recut instead."
  {:evidence "round" :owner model/report-model :reads [model/Element model/Model model/report-model] :kind "guarantee" :source "judged"})

(Claim governing-design-one-reading
  "Which design governs a workstream is one ledger reading over the current generation's span, which record-generation provides — the design a :between-phases close or a gate newer than every design names, else the newest design — and record-status gives that design with its standing. Every reader within this record's bound that asks which design governs a workstream, the ledger's merge check and the landing included, takes it from one of those two and none takes the newest :design entry for it. A goal amendment's reading of a unit's newest design in the span asks which of that unit's designs answers its amended goal, not which design governs, and is not such a reader."
  {:evidence "round" :owner standing/record-standing :reads [standing/record-standing] :kind "guarantee" :source "judged"})

(Claim readers-read-through-the-span
  "record-generation's current-span is what standing, open findings, a workstream's position, the append checks and a design round given no design to review take the designs, design decisions and findings they read from, each declared over that span, and record-generation gives the append check that admits a generation's first design the design it may supersede; intents, baselines and their retractions belong to no generation and are read whole, a design round whose span holds no design reviews none and says so, and, as an accepted limit, a reading handed a design by its caller judges the design it is handed whatever generation the caller took it from, and the merge check also reads a child's ledger and its fork base on the parent."
  {:evidence "round" :owner generation/record-generation :reads [generation/current-span generation/current-design] :kind "guarantee" :source "judged"})

(Claim seats-derived
  "Which seats a generation has is [seats-of-a-generation]'s. A seat of an element is one of the current generation's fixed generation-defining ids, and its interface is that element's :interface in the governing design; a generation whose ids are not yet fixed has no seat of an element, so a draft design's marks occupy nothing. The seats level reads the fixed ids from record-generation, takes no selection from its caller and names no sort of element itself; no entry or file stores a seat."
  {:evidence "round" :owner coordinator-record-seats/record-seats :reads [coordinator-record-seats/record-seats] :kind "guarantee" :source "judged"})

(Claim tension-state-derived
  "A :tension names the seat raising it, the seat or the conductor it is addressed to, and the element or claim ids at issue, whom it is addressed to and which addressees are accepted being [conductor-addressed-by-role]'s; tensions derives it open until an :accord from the addressee that reading gives it, or a :withdrawal from its raiser, cites it, never storing whether it is open, and the writer of a :tension, :accord or :withdrawal is stamped, not stated — the occupancy lane's record! taking it from the session it runs in, a seat's occupant as its seat and the conductor as the conductor."
  {:evidence "round" :owner coordinator-record-seats/record-seats :reads [coordinator-record-seats/tensions coordinator-record-seats/SeatId] :kind "guarantee" :source "judged"})

(Claim recut-proposed-by-anyone
  "A :recut may be proposed by any seat occupant, the conductor, any other session or a person; it is appended only through append-stamped!, the occupancy lane's record! stamping who proposed it, and names the generation-defining ids it proposes, and it changes nothing on its own — the generation's ids, its seats and their occupants stand until a person opens a generation from it."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/append-stamped! workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim merge-within-generation
  "merge! refuses a merge whose fork base lies before the parent's current generation, naming the generation the base belongs to; a merge within one generation combines by id as it does today."
  {:evidence "round" :owner merge/merge! :reads [merge/merge!] :kind "guarantee" :source "judged"})

(Claim runtime-per-workstream
  "A runtime — one JVM and REPL, one app instance, and one database where the project gives sessions a database of their own — belongs to a workstream: the first of its sessions to come up starts it, and it stops only when none of the workstream's sessions is up. A session that no workstream holds when it comes up has a runtime of its own, keyed by its whole project-and-session name, and when a workstream comes to hold it, up or not, it is moved onto that workstream's runtime at once, its services restarted under the workstream's key while its Claude session and working copy continue; the project's own checkout is the one exception, always a runtime of its own keyed by the project's name, which no workstream's session joins."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/runtime-of lifecycle/up! lifecycle/down!] :kind "guarantee" :source "judged"})

(Claim runtime-per-workstream-union-restart
  "A runtime provides the deduplicated union of the services its members' profiles ask for: a later session whose profile asks for nothing the runtime lacks joins it without provisioning anything, and one that asks for a service it lacks restarts the whole runtime under the union of every member's profile and its own while every member's Claude session and working copy continue — a runtime is never grown, nor rolled back, service by service — and a restart that fails leaves the runtime down, its members continuing, until a member's start brings it up again, nothing retrying it on its own."
  {:evidence "round" :owner provisioning/session-engine :reads [provisioning/start-session! provisioning/restart-session!] :kind "guarantee" :source "judged"})

(Claim runtime-per-workstream-keyed-by-caller
  "session-engine keys a runtime by the whole key its caller supplies, never by a path leaf, and knows nothing of workstreams; nido supplies the key."
  {:evidence "round" :owner provisioning/session-engine :reads [provisioning/runtime-key-of provisioning/runtime-instance-id] :kind "guarantee" :source "judged"})

(Claim session-own-working-copy
  "Every session of a workstream keeps a working copy of its own, and a runtime backs onto one of two things, by the kind of the project's sessions. In a project whose sessions are jj workspaces, a runtime runs out of a checkout of its own — a jj workspace of the project whose working copy merges the working copy of every member — and no member's worktree backs it: its JVM's classpath, the app's resources and templates and its generated config are that checkout's, so every file a member changes, code or not, reaches the runtime when the checkout is brought up to date, which every member's sync and every member joining or leaving does; a merge that conflicts is refused, naming the members and paths, and the runtime keeps serving the checkout it had. In a project whose sessions are git worktrees or symlinks, a runtime runs out of its starter's worktree, as the seam on those runtimes names; only such a worktree backs a runtime, and only that runtime's other members are told to load their changes. The app instance serves whatever the JVM holds."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/session-lifecycle] :kind "guarantee" :source "judged"})

(Claim sessions-told-workstream-runtime
  "Every session of a workstream is told its workstream's runtime — the nREPL, the app and the database — by its briefing and MCP config, with its own working copy as its working directory."
  {:evidence "round" :owner briefing/session-launcher :reads [briefing/session-launcher] :kind "guarantee" :source "judged"})

(Claim running-sessions-join-at-landing
  "Landing this moves every session that is up off a runtime keyed by its worktree leaf: one a workstream holds onto its workstream's runtime, joining the one another session of the workstream already brought up there, and one no workstream holds onto a runtime of its own keyed by its whole project-and-session name. Its services are restarted under the new key while its Claude session and working copy continue. After landing, no session runs on a runtime keyed by a worktree leaf. A slash-named session started before this change moves like any other; its session links stay filed under its leaf key, which is a seam, not a runtime."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/session-lifecycle] :kind "guarantee" :source "judged"})

(Claim test-db-own-on-shared-runtime
  "A session on a runtime that runs out of a worktree other than its own is handed, in the config files the runtime's services render into its worktree, a test database of its own keyed by the session — never the runtime's or another session's — and what its worktree held before is restored when it leaves the runtime; the runtime's own test database is the one rendered where the runtime runs out of."
  {:evidence "round" :owner test-pg/session-test-pg :reads [test-pg/member-context test-pg/ensure-session-db!] :kind "guarantee" :source "judged"})

(Claim test-db-own-on-shared-runtime-destroy-drops
  "destroy! drops a session's own test database, and the runtime's only once no other session is on the runtime."
  {:evidence "round" :owner lifecycle/destroy! :reads [lifecycle/destroy!] :kind "guarantee" :source "judged"})
