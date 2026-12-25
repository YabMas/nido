(ns canvas.claims.slice-scope
  "The claims a drain slice's scope commits nido to, restated as batches (Claim<T>): a slice is a
   batch of its drain's instances — `<generic>@<element>` claim ids — and a move takes an instance
   off a batch without ever unbinding it, so the one reading of a slice's scope (`batch-held`) is
   what its brief lists, what its review holds it to and what its readiness reads.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [slice-brief! wakes!]]
            [canvas.coordinator.reading.drain :as reading-drain]
            [canvas.coordinator.record.drain :refer [census-of]]
            [canvas.tasks.nido-envision :refer [review-cmd]]))

(Claim moves-take-instances-off-a-batch
  "batch-held answers a plan's instances, in its order, less exactly those whose newest :moved entry touching that plan took them off it — to another batch, the closing batch or out of every batch, wherever the move sends them; a later move back onto the plan holds the instance again, and a move off another plan, or naming another instance, takes nothing off."
  {:evidence "test" :owner reading-drain/batch-held :reads [reading-drain/batch-held] :kind "guarantee" :source "judged"})

(Claim a-slice-is-judged-on-its-batch
  "The implementation review of a drain slice holds it to exactly what batch-held answers for its plan, passed as :must-hold, so each must hold at the slice's tip, or have left its role as a-stale-instance-is-reported describes, and none is excused as failing on main too; its :review cites that plan and those instances."
  {:evidence "test" :owner review-cmd :reads [review-cmd] :kind "guarantee" :source "judged"})

(Claim a-slice-is-ready-when-its-batch-held
  "slice-review-passed? reads a slice ready only on its newest :review citing a batch, clean or converged, whose instances cover every instance its batch holds now: a move off the batch leaves the pass standing, a move onto it does not, and a newer recipe version moves nothing."
  {:evidence "test" :owner reading-drain/slice-review-passed? :reads [reading-drain/slice-review-passed?] :kind "guarantee" :source "judged"})

(Claim a-slice-is-briefed-on-its-batch
  "slice-brief! lists exactly what batch-held answers for the slice's plan — each instance with its element and its generic's statement — beside the recipe verbatim, and names the instances moved off it as not the slice's."
  {:evidence "test" :owner slice-brief! :reads [slice-brief!] :kind "guarantee" :source "judged"})

(Claim a-slice-hears-what-its-drain-decided
  "wakes! posts to the conductor of each slice of an open drain that has neither landed nor closed, once each, every :moved naming its plan recorded after the slice started, whether it took the instance off the batch or put it on, and every answer to a misfit the slice recorded."
  {:evidence "test" :owner wakes! :reads [wakes!] :kind "guarantee" :source "judged"})

(Claim an-unbatched-instance-keeps-the-drain-open
  "A due instance in no started batch — unbatched, a new match among them, or one moved out of every batch — stays due in the drain's reading, so exit-holds? does not hold while one exists."
  {:evidence "test" :owner reading-drain/exit-holds? :reads [reading-drain/exit-holds?] :kind "guarantee" :source "judged"})

(Claim a-stale-instance-is-reported
  "A slice's must-hold claim the tip reading no longer produces is routed to the slice's agent as :stale, never dropped, so the review is not clear while one is — unless it is an instance whose generic the tip reading still states: that one left its role, because the slice took its player out of what the generic is about, and route answers it as :left-role, owed by nobody, for the drain to read on main once the slice lands."
  {:evidence "test" :owner review-cmd :reads [review-cmd] :kind "guarantee" :source "judged"})

(Claim an-unbound-instance-keeps-the-drain-open
  "exit-holds? does not hold while the newest census names an instance unbound — one that left its role while holding, and that census-of does not name absent — so a drain whose role's description lost a player because it was fixed cannot exit until the role is restated or the instance disputed."
  {:evidence "test" :owner reading-drain/exit-holds? :reads [reading-drain/exit-holds?] :kind "guarantee" :source "judged"})

(Claim an-absent-instance-holds-no-drain-open
  "census-of names an instance that left its role while holding under :absent, and not under :unbound, exactly when the reading says both that its element is absent from the model and that it was taken over the project's whole code; an instance whose element is present or unread, or of which the reading says neither, stays :unbound."
  {:evidence "test" :owner census-of :reads [census-of] :kind "guarantee" :source "judged"})

(Claim a-changed-claim-retires-its-instances
  "census-of counts as unbound only an instance whose held verdict is newer than the drain's newest claim approval: one last held before the person approved a change to the claim — its generic's text, its role's text or description — was retired with that claim, and holds no drain open."
  {:evidence "test" :owner census-of :reads [census-of] :kind "guarantee" :source "judged"})
