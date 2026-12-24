(ns canvas.claims.strata-seats
  "The claims the seats-and-generations design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.ledger :as reading-ledger]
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
  "Every ledger entry other than an intent, a baseline, a baseline's review or a retraction of one of those belongs to exactly one generation, the one opened by the newest :generation entry at or before it — so a :generation entry belongs to the generation it opens — and a ledger with no :generation entry is wholly its first generation. Intents, baselines, their reviews and their retractions belong to none and are read in every generation: a re-cut changes the design, not the status quo it was surveyed against, so a new generation starts from the workstream's intent and baseline, and a baseline retracted in any generation is retracted in all. reading-ledger is the one place a ledger is cut."
  {:evidence "round" :owner reading-ledger/reading-ledger :reads [reading-ledger/reading-ledger] :kind "guarantee" :source "judged"})

(Claim generation-partitions-ledger-answered
  "record-generation is the one partition provider over a workstream record, and answers from reading-ledger's cut: a reader of the work plane that reads by generation takes an entry's generation, the current span or the entry that opened it from there, and none cuts a generation itself."
  {:evidence "round" :owner generation/record-generation :reads [generation/record-generation] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-person
  "open-generation! is the one writer of a :generation entry: it refuses one while the workstream is closed between phases or unless it cites a :recut of the generation it closes, and while a review run of the workstream is live, asked of activity (held?) under its append lock — the one execution state it observes — and the generic appends refuse the kind, as they refuse a phase gate."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/open-generation! workstream/append-entry!] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-person-verb
  "generation-open* opens a generation carrying the person's words and the generation-defining element ids they approve, and it refuses while a review run of the workstream is live, naming the run — a refusal open-generation! makes under the workstream's append lock, so generation-open* hands it nothing but the person's payload."
  {:evidence "round" :owner nido-workstream/generation-open* :reads [nido-workstream/generation-open*] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-person-verb-the-one-verb
  "generation-open* is the one verb a person runs to open a generation."
  {:evidence "round" :owner nido-workstream/nido-workstream :reads [nido-workstream/generation-open* nido-workstream/nido-workstream] :kind "guarantee" :source "judged"})

(Claim citations-within-generation
  "A record may cite an intent, a baseline, a baseline's review or a retraction of one of those whatever the generation, and otherwise only entries of its own generation, with three crossings allowed: a :generation entry cites the :recut of the generation it closes, a record cites the :generation entry that opened its own generation, and the first design of a generation supersedes the design that governed the generation before it, which the append check takes from record-generation. The append refuses any other citation that crosses a generation boundary."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim inherited-record-names-crossing
  "What a new generation inherits is carried two ways. Its :generation entry carries by value the claims the previous generation saw falsified with what falsified them, the tensions its :recut names as cause and the base revision the conductor chose, and cites only that :recut. Its first design supersedes, and so cites, the design that governed the previous generation, without a new intent or baseline. A new occupant's brief and the readings it is built from carry nothing an earlier occupant wrote or concluded except as a record the :generation entry carries, or as an intent, a baseline, a baseline's review or a retraction of one of those, which belong to no generation and are read in every one [generation-partitions-ledger]; the conductor, which continues across the opening, is not bound by this in what it says in free messages."
  {:evidence "round" :owner report/coordinator-report :reads [report/coordinator-report] :kind "guarantee" :source "judged"})

(Claim strata-fixed-within-generation
  "Within a generation its generation-defining elements hold: its ids are fixed by one event — in a re-cut generation the :generation entry that opens it carries them; in a first generation the first design marking any element to be cleared or approved fixes them, and until then the generation has none — and record-generation reads a design's mark and nothing about how an element is carried."
  {:evidence "round" :owner generation/record-generation :reads [generation/fixed-ids generation/fixing-design generation/defining-ids] :kind "guarantee" :source "judged"})

(Claim strata-fixed-within-generation-append-refuses
  "The append refuses a later design of a generation whose generation-defining ids differ from the generation's fixed ones."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/check-entry workstream/record-workstream] :kind "guarantee" :source "judged"})


(Claim governing-design-one-reading
  "Which design governs a workstream is one ledger reading over the current generation's span, reading-ledger's current-design — the design a :between-phases close or a gate newer than every design names, else the newest design. It is asked in three places: record-generation asks it over a stored workstream; reading-standing's governing-design gives the design it names over a ledger handed to it; and record-standing gives that design, and its standing, over a stored workstream by way of reading-standing. The pipeline's position asks reading-standing, both the pure reading and the lane that fetches the ledger for it. Every reader within this record's bound that asks which design governs a workstream, the ledger's merge check and the landing included, takes it from one of those three and none takes the newest :design entry for it. A goal amendment's reading of a unit's newest design in the span asks which of that unit's designs answers its amended goal, not which design governs, and is not such a reader."
  {:evidence "round" :owner standing/record-standing :reads [standing/record-standing] :kind "guarantee" :source "judged"})

(Claim readers-read-through-the-span
  "The current span — reading-ledger's cut, which standing and open findings take from it and record-generation answers over a workstream record — is what standing, open findings, a workstream's position, the append checks and a design round given no design to review take the designs, design decisions and findings they read from, each declared over that span, and record-generation gives the append check that admits a generation's first design the design it may supersede; intents, baselines and their retractions belong to no generation and are read whole, a design round whose span holds no design reviews none and says so, and, as an accepted limit, a reading handed a design by its caller judges the design it is handed whatever generation the caller took it from, and the merge check also reads a child's ledger and its fork base on the parent."
  {:evidence "round" :owner generation/record-generation :reads [generation/current-span generation/current-design] :kind "guarantee" :source "judged"})

(Claim seats-derived
  "Which seats a generation has is [seats-of-a-generation]'s. A seat of an element is one of the current generation's fixed generation-defining ids, and its interface is that element's :interface in the governing design; a generation whose ids are not yet fixed has no seat of an element, so a draft design's marks occupy nothing. The seats level reads the fixed ids from record-generation, takes no selection from its caller and names no sort of element itself; no entry or file stores a seat."
  {:evidence "round" :owner coordinator-record-seats/record-seats :reads [coordinator-record-seats/record-seats] :kind "guarantee" :source "judged"})

(Claim tension-state-derived
  "A :tension names the seat raising it, the seat or the conductor it is addressed to, and the element or claim ids at issue, whom it is addressed to and which addressees are accepted being [conductor-addressed-by-role]'s; tensions derives it open until an :accord from the addressee that reading gives it, or a :withdrawal from its raiser, cites it, never storing whether it is open, and the writer of a :tension, :accord or :withdrawal is stamped, not stated — its caller stamping it through append-stamped! or appending!, a seat's occupant as its seat and the conductor as the conductor, never read from the entry's own content."
  {:evidence "round" :owner coordinator-record-seats/record-seats :reads [coordinator-record-seats/tensions coordinator-record-seats/SeatId] :kind "guarantee" :source "judged"})

(Claim recut-proposed-by-anyone
  "A :recut may be proposed by any seat occupant, the conductor, any other session or a person; it is appended only as a stamped kind — through append-stamped!, or appending!'s append! under the append lock, which appends a stamped kind as append-stamped! does — its writer stamped by its caller with who proposed it, and names the generation-defining ids it proposes, and it changes nothing on its own — the generation's ids, its seats and their occupants stand until a person opens a generation from it."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/append-stamped! workstream/appending! workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim merge-within-generation
  "merge! refuses a merge whose fork base lies before the parent's current generation, naming the generation the base belongs to; a merge within one generation combines by id as it does today."
  {:evidence "round" :owner merge/merge! :reads [merge/merge!] :kind "guarantee" :source "judged"})

(Claim runtime-per-workstream
  "A runtime — one JVM and REPL, one app instance, and one database where the project gives sessions a database of their own — belongs to a workstream: the first of its sessions to come up starts it, and it stops when none of the workstream's sessions is up, and once no member left asks for a service — a conductor alone keeps no JVM running — it is restarted under what the remaining members ask for. A session that no workstream holds when it comes up has a runtime of its own, keyed by its whole project-and-session name, and once a workstream comes to hold it, it is moved onto that workstream's runtime at its next start — leaving the runtime it ran on, admitted by its destination before it leaves — while its Claude session and working copy continue, save that a move giving it another database, as one between an isolated runtime and any other does, ends its running chat and says so: an agent that ran on would keep working on the old database. Where other sessions stay on the runtime it leaves, whose chats share its chat's Enclosure, such a move ends no chat: the session's own runs on, on the old database, and the move says that, and that it has to be stopped and resumed; so does a move whose chat's Enclosure a session that moved away earlier still has its own chat in; the project's own checkout is the one exception, always a runtime of its own keyed by the project's name, which no workstream's session joins."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/runtime-of lifecycle/up! lifecycle/down!] :kind "guarantee" :source "judged"})

(Claim runtime-per-workstream-union-restart
  "A runtime provides the deduplicated union of the services its members' profiles ask for: a later session whose profile asks for nothing the runtime lacks joins it without provisioning anything but an app of the runtime that had stopped, which it starts again, and one that asks for a service it lacks, or finds the runtime running out of a member's worktree where it should run out of a checkout of its own, restarts the whole runtime under the union of every member's profile and its own while every member's Claude session and working copy continue, save that a restart giving them another database ends their running chats and says so, or, where a session that moved away still has its own chat in the Enclosure theirs run in, ends none there and says that a chat runs on, on the old database, and has to be stopped and resumed — a runtime is never grown, nor rolled back, service by service — and a restart that fails leaves the runtime down, its members continuing, until a member's start brings it up again, nothing retrying it on its own."
  {:evidence "round" :owner provisioning/session-engine :reads [provisioning/start-session! provisioning/restart-session!] :kind "guarantee" :source "judged"})

(Claim runtime-per-workstream-keyed-by-caller
  "session-engine keys a runtime by the whole key its caller supplies, never by a path leaf, and knows nothing of workstreams; nido supplies the key."
  {:evidence "round" :owner provisioning/session-engine :reads [provisioning/runtime-key-of provisioning/runtime-instance-id] :kind "guarantee" :source "judged"})

(Claim session-own-working-copy
  "Every session of a workstream keeps a working copy of its own, and a runtime backs onto one of two things, by the kind of the project's sessions. In a project whose sessions are jj workspaces, a runtime runs out of a checkout of its own — a jj workspace of the project whose working copy merges the working copy of every member whose profile asks for a service (a member asking for none, as a conductor does, reads no code from the runtime and is never merged) — and no member's worktree backs it: its JVM's classpath, the app's resources and templates and its generated config are that checkout's, so every file such a member changes, code or not, reaches the runtime when the checkout is brought up to date — save the config files the runtime's services rendered, which a refresh keeps, since a member's copy carries none of the runtime's ports or database, and save the files jj leaves out of a member's working-copy commit: one the project ignores, and a new one over jj's size limit for a new file, which every start, join and sync that leaves it out names with its size in a warning, refusing nothing for it — which every member's sync and every member joining or leaving does; a merge that conflicts is refused, naming the members and paths, and the runtime keeps serving the checkout it had. In a project whose sessions are git worktrees or symlinks, a runtime runs out of its starter's worktree, as the seam on those runtimes names; only such a worktree backs a runtime, and only that runtime's other members are told to load their changes. The app instance serves whatever the JVM holds."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/session-lifecycle] :kind "guarantee" :source "judged"})

(Claim sessions-told-workstream-runtime
  "Every session of a workstream is told its workstream's runtime — the nREPL, the app and the database — by its briefing and MCP config, with its own working copy as its working directory."
  {:evidence "round" :owner briefing/session-launcher :reads [briefing/session-launcher] :kind "guarantee" :source "judged"})

(Claim test-db-own-on-shared-runtime
  "A session on a runtime that runs out of a worktree other than its own is handed, in the config files the runtime's services render into its worktree, a test database of its own keyed by the session — never the runtime's or another session's — and what its worktree held before is restored when it leaves the runtime, for every rendered file the project keeps a backup of (one declared :backup? false keeps none, and is left as rendered); the runtime's own test database is the one rendered where the runtime runs out of."
  {:evidence "round" :owner test-pg/session-test-pg :reads [test-pg/member-context test-pg/ensure-session-db!] :kind "guarantee" :source "judged"})

(Claim test-db-own-on-shared-runtime-destroy-drops
  "destroy! drops a session's own test database once the session's worktree is gone — one whose worktree stays on disk keeps it [owned-destroy-unchanged] — and the runtime's only once no other session is on the runtime."
  {:evidence "round" :owner lifecycle/destroy! :reads [lifecycle/destroy!] :kind "guarantee" :source "judged"})
