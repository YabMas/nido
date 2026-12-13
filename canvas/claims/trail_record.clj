(ns canvas.claims.trail-record
  "The claims the trail-record design commits nido to: trail records name the design claims they
   bear on, and a design check says
   which fukan answered it — recorded now because none of it can be rebuilt later.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.workstream :refer [record-workstream append-entry!]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.design.check :as design-check]
            [canvas.tasks.nido-design :as nido-design]
            [canvas.tasks.nido-workstream :refer [nido-workstream layer-complete*]]))

(Claim trail-claims-optional
  "A finished layer, a finished implementation and a QA plan step may carry :claims, a vector of one or more claim ids; absent means not said, and an empty vector is refused at write. A review finding row of a record written before the implementation review moved onto the fabric may carry them too, and still reads; a review written now has no finding rows. Every record written before the field existed still validates."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim trail-claims-name-cited-design
  "The ledger refuses a finished layer, a finished implementation or a QA plan whose :claims, on the record itself or on any of its steps, names an id that is not a claim id of the effective model (report-model/effective) of the design the record cites; a record citing no design, or a design whose model has no claim ids, may name none. A review is written with no finding rows, so it names no claims to hold; the review rows of records written before the implementation review moved onto the fabric are read as they were written."
  {:evidence "round" :owner append-entry! :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim layer-claims-from-builder
  "layer:complete records the claim ids the builder names for the layer as the record's :claims."
  {:evidence "round" :owner layer-complete* :reads [layer-complete*] :kind "guarantee" :source "judged"})

(Claim layer-claims-from-builder-stack-asks-the-builder
  "/stack asks the builder for the claims the layer works toward."
  {:evidence "round" :owner nido-workstream :reads [layer-complete* nido-workstream] :kind "guarantee" :source "judged"})

(Claim qa-step-claims-asked
  "The instruction that asks for a QA plan, and the QA brief it points at, ask for each step's :claims: the ids of the design's claims the step exercises."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim implementation-claims-derived
  "An :implementation-completed's :claims is derived and never authored: the ledger refuses one supplied, and stamps the union of the :claims of the :layer-completed entries citing the same design when there is at least one and every one of them names some; otherwise the record carries none."
  {:evidence "round" :owner append-entry! :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim check-reports-fukan
  "Every modelled check result carries :fukan, read as the check starts: the root its configured command resolves fukan from and, where that root is a jj workspace, the commit its working copy sits on, whether the copy holds edits, and whether the root is the fukan project's registered checkout; a revision that cannot be read is said under :unread and never changes the check's status."
  {:evidence "round" :owner design-check/design-check :reads [design-check/check design-check/fukan-revision design-check/FukanRevision] :kind "guarantee" :source "judged"})

(Claim check-reports-fukan-printed
  "design:check prints the :fukan its check result carries."
  {:evidence "round" :owner nido-design/check :reads [nido-design/check] :kind "guarantee" :source "judged"})

(Claim nido-never-moves-fukan
  "nido reads the revision of the root fukan resolves to. Fukan roots that are not the pin are outside this claim; a check run against fukan's registered checkout reports :working-copy true."
  {:evidence "round" :owner design-check/fukan-revision :reads [design-check/fukan-revision] :kind "guarantee" :source "judged"})

(Claim nido-never-moves-fukan-never-moves
  "nido never moves the pinned fukan workspace — the jj workspace the documented recipe keeps for the pin: no nido code moves its working copy, so the pin advances only when a person runs that recipe."
  {:evidence "round" :owner design-check/design-check :reads [design-check/fukan-revision design-check/design-check] :kind "guarantee" :source "judged"})

(Claim fukan-pinned-on-mothership
  "On the mothership the host's :fukan alias resolves to a jj workspace of fukan kept for the pin, not fukan's registered checkout, so a check there reports :working-copy false and a commit made in fukan's working copy leaves the :fukan a check reports unchanged, as one check before and one after such a commit show; nido's docs give the recipe for advancing the pin."
  {:evidence "round" :owner design-check/design-check :reads [design-check/fukan-revision design-check/design-check] :kind "guarantee" :source "judged"})

(Claim change-gates-green
  "With the change, bb nido:test passes and bb nido:design:check reports nido's design :satisfied."
  {:evidence "round" :owner nido-design/nido-design :reads [nido-design/check nido-design/nido-design] :kind "guarantee" :source "judged"})
