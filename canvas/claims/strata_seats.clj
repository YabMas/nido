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
            [canvas.session.briefing :as briefing]))

(Claim generation-partitions-ledger
  "Every ledger entry other than an intent, a baseline, a baseline's review or a retraction of one of those belongs to exactly one generation, the one opened by the newest :generation entry at or before it — so a :generation entry belongs to the generation it opens — and a ledger with no :generation entry is wholly its first generation. Intents, baselines, their reviews and their retractions belong to none and are read in every generation: a re-cut changes the design, not the status quo it was surveyed against, so a new generation starts from the workstream's intent and baseline, and a baseline retracted in any generation is retracted in all. reading-ledger is the one place a ledger is cut."
  {:evidence "round" :owner reading-ledger/reading-ledger :reads [reading-ledger/reading-ledger] :kind "guarantee" :source "judged"})

(Claim generation-partitions-ledger-answered
  "record-generation is the one partition provider over a workstream record, and answers from reading-ledger's cut: a reader of the work plane that reads by generation takes an entry's generation, the current span or the entry that opened it from there, and none cuts a generation itself."
  {:evidence "round" :owner generation/record-generation :reads [generation/record-generation] :kind "guarantee" :source "judged"})

(Claim generation-opened-by-nothing
  "Nothing opens a generation: the write contract of a :generation entry admits none, so every path a record joins a ledger by refuses the kind, and a :generation a ledger already holds reads as it was written."
  {:evidence "round" :owner report/coordinator-report :reads [report/validate-event report/parse-event] :kind "guarantee" :source "judged"})

(Claim citations-within-generation
  "A record may cite an intent, a baseline, a baseline's review or a retraction of one of those whatever the generation, and otherwise only entries of its own generation, with two crossings allowed: a record cites the :generation entry that opened its own generation, and the first design of a generation supersedes the design that governed the generation before it, which the append check takes from record-generation. The append refuses any other citation that crosses a generation boundary."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/record-workstream] :kind "guarantee" :source "judged"})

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
  "A :recut may be proposed by any seat occupant, the conductor, any other session or a person; it is appended only as a stamped kind — through append-stamped!, or appending!'s append! under the append lock, which appends a stamped kind as append-stamped! does — its writer stamped by its caller with who proposed it, and names the generation-defining ids it proposes, and it changes nothing on its own — the generation's ids, its seats and their occupants stand, and nothing opens a generation from it [generation-opened-by-nothing]."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/append-stamped! workstream/appending! workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim merge-within-generation
  "merge! refuses a merge whose fork base lies before the parent's current generation, naming the generation the base belongs to; a merge within one generation combines by id as it does today."
  {:evidence "round" :owner merge/merge! :reads [merge/merge!] :kind "guarantee" :source "judged"})

(Claim sessions-told-workstream-runtime
  "Every session with services is told, once it is up, its own runtime: by its briefing the nREPL and the app its container serves and what its project's services export to it, its own copy of each that gives a session one, and by its MCP config its own copy of each database. Its briefing names its own worktree as where its code is. What nido writes there of a runtime or a worktree is never another session's, one of the same workstream included."
  {:evidence "round" :owner briefing/session-launcher :reads [briefing/session-launcher] :kind "guarantee" :source "judged"})
