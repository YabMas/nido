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
            [canvas.review.passes :refer [review-pass review-verdict]]
            [canvas.tasks.nido-design :as nido-design]
            [canvas.tasks.nido-workstream :refer [nido-workstream layer-complete*]]))

(Claim trail-claims-optional
  "A review finding row, a finished layer, a finished implementation and a QA plan step may carry :claims, a vector of one or more claim ids; absent means not said, and an empty vector is refused at write. Every record written before the field existed still validates."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim trail-claims-name-cited-design
  "The ledger refuses a record whose :claims, on the record itself or on any of its rows or steps, names an id that is not a claim id of the effective model (report-model/effective) of the design the record cites; a record citing no design, or a design whose model has no claim ids, may name none."
  {:evidence "round" :owner record-workstream :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim review-rows-claims-filtered
  "Before an entry holding review finding rows (a :review, or the :review-settled a stopped run is settled with) is written, every row's :claims, inherited and carried rows' included, is cut to the claim ids of the effective model of the design the entry cites, and a row left with none carries no :claims, so a row's claims never cause the entry to be refused."
  {:evidence "round" :owner review-verdict :reads [canvas.review.passes/cut-row-claims canvas.review.passes/run!] :kind "guarantee" :source "judged"})

(Claim review-rows-claims-filtered-asked
  "A diff reviewer is asked, in its answer schema and its prompt, for the ids, among the claims the design itself displays in its yardstick, of the claims each finding contradicts or puts at risk."
  {:evidence "round" :owner review-pass :reads [canvas.review.passes/schema-json canvas.review.passes/review!] :kind "guarantee" :source "judged"})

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
  {:evidence "round" :owner record-workstream :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim check-reports-fukan
  "Every modelled check result carries :fukan, read as the check starts: the root its configured command resolves fukan from and, where that root is a jj workspace, the commit its working copy sits on, whether the copy holds edits, and whether the root is the fukan project's registered checkout; a revision that cannot be read is said under :unread and never changes the check's status."
  {:evidence "round" :owner design-check/design-check :reads [design-check/check design-check/fukan-revision design-check/FukanRevision] :kind "guarantee" :source "judged"})

(Claim check-reports-fukan-printed
  "design:check prints the :fukan its check result carries."
  {:evidence "round" :owner nido-design/check :reads [nido-design/check] :kind "guarantee" :source "judged"})

(Claim nido-never-moves-fukan
  "nido reads the revision of the root fukan resolves to and never moves the pinned fukan workspace — the jj workspace the documented recipe keeps for the pin: no nido code moves its working copy, so the pin advances only when a person runs that recipe. Fukan roots that are not the pin are outside this claim; a check run against fukan's registered checkout reports :working-copy true."
  {:evidence "round" :owner design-check/design-check :reads [design-check/fukan-revision] :kind "guarantee" :source "judged"})

(Claim fukan-pinned-on-mothership
  "On the mothership the host's :fukan alias resolves to a jj workspace of fukan kept for the pin, not fukan's registered checkout, so a check there reports :working-copy false and a commit made in fukan's working copy leaves the :fukan a check reports unchanged, as one check before and one after such a commit show; nido's docs give the recipe for advancing the pin."
  {:evidence "round" :owner design-check/design-check :reads [design-check/fukan-revision] :kind "guarantee" :source "judged"})

(Claim change-gates-green
  "With the change, bb nido:test passes and bb nido:design:check reports nido's design :satisfied."
  {:evidence "round" :owner nido-design/nido-design :reads [nido-design/check nido-design/nido-design] :kind "guarantee" :source "judged"})
