(ns canvas.claims.fukan-readings
  "The claims the readings log commits nido to: every heavy fukan reading is logged with what it
   cost, and the summary compares like with like and speaks only of the newest fukan.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.design.check :as design-check]
            [canvas.tasks.nido-design :as nido-design]))

(Claim heavy-readings-logged
  "Every heavy fukan reading — check, elements, domain, liveness — appends one line to the machine's readings log as it answers, a reading answered from memory included: its project, verb, fukan commit, scope and whether memory answered it, and for one fukan ran its exit or timeout, wall clock and admission wait, with the phases, queries and held relations fukan's --stats reported; a fukan that refuses --stats is asked again without it, and a log that cannot be written never changes the reading."
  {:evidence "round" :owner design-check/design-check :reads [design-check/readings design-check/check design-check/liveness] :kind "guarantee" :source "judged"})

(Claim readings-scope-by-code-root
  "A logged reading's scope is :whole when fukan was given the design's code root or no code, and :part when it was given anything else, however few paths; the summary keeps a row, and compares medians, only within one project, verb and scope."
  {:evidence "round" :owner nido-design/readings-summary :reads [nido-design/readings-summary] :kind "guarantee" :source "judged"})

(Claim readings-slower-names-newest-fukan
  "The summary calls a project, verb and scope slower only of its newest fukan, when that fukan has at least three runs that exited — not answered from memory, not timed out, not left waiting for a turn — and a median more than 25% above the latest earlier fukan with as many; a newest fukan with fewer readings gets no call-out, whatever the fukans before it did."
  {:evidence "round" :owner nido-design/readings-summary :reads [nido-design/readings-summary] :kind "guarantee" :source "judged"})

(Claim readings-held-back-by-the-gate-alone
  "A heavy fukan reading is held back only by the host's admission gate, in the gate's order: it takes no host-wide lock before its Job is admitted, and holds its inputs' in-flight lock only from the moment one of its Jobs runs until that Job's answer is remembered — giving it up before it asks for a second Job, never holding it while a Job of it waits for admission — so an identical reading waits only on one that runs, and one that waits past the in-flight wait answers as not finished, logged unrun."
  {:evidence "round" :owner design-check/design-check :reads [design-check/check design-check/elements design-check/domain design-check/liveness] :kind "guarantee" :source "judged"})
