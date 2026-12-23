(ns canvas.claims.error-band
  "The claims the error-band design commits nido to, declared where they live on. A stopped
   conductor is a :system-error on Needs you (canvas.claims.activity-model); what its card says
   and how it is recovered are these.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.platform.launch :refer [kept-record]]
            [canvas.coordinator.work :refer [coordinator-work resolve-gate! person-says!]]))

(Claim an-error-says-what-failed
  "A stopped conductor's :system-error card names what failed, says why from its Dispose Jobs' Attempts that failed since one last did not, the Jobs taken in the order the core started them — each Attempt's recorded reason in words and, when the core kept it, the last its process wrote to stderr — and offers one action, :wake, and no question."
  {:evidence "test" :owner board/core-gate :reads [board/core-gate] :kind "guarantee" :source "judged"})

(Claim an-error-says-what-failed-stderr-kept
  "A Dispose Attempt that ends without an outcome, whether it exited or its clock ended it, has the last its process wrote to stderr recorded on its :detail."
  {:evidence "test" :owner canvas.platform.launch/platform-launch :reads [kept-record canvas.platform.launch/KeptRecord] :kind "guarantee" :source "judged"})

(Claim wake-is-the-only-way-through-a-stop
  "resolve-gate! :wake answers the open machine failure and nothing else; an option, a reply or a withdrawal answers the open question it names, is refused as stale when the one it names is no longer open, and answers the oldest open question when it names none; never a machine failure. person-says! words on a workstream holding only a stop are posted to the conductor's chat and then wake it."
  {:evidence "test" :owner coordinator-work :reads [resolve-gate! person-says!] :kind "guarantee" :source "judged"})
