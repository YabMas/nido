(ns canvas.tasks.nido-design
  "Self-spec: `tasks.nido-design` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.jj :as jj]
            [fukan.common.typing.malli]))

(Module nido-design
  "`bb nido:design:check` — does this worktree's code stand up the project's declared design?
   `bb nido:design:diff` — what does this branch change about the declaration it stands up?
   `bb nido:design:readings` — what did the heavy fukan readings cost on this machine?
   `bb nido:fabric:retrace` — carry what was judged of the claims this branch moved."
  (Operation coords
    "[project worktree] for `cwd`: a nido session's if cwd is inside one, otherwise the project's"
    {:signature [:=> [:catn [:opts [:* :any]]] :any]})
  (Operation check
    "Report the design status of the worktree at `:cwd` (default: here). Returns the exit code."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation cmd
    "bb entry point: exits non-zero on a refusal, so a recipe that runs it before the push stops"
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation diff
    "Print what this branch changes about the declared design, against a base revision."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [coords jj/materialize-spec-dirs!]})
  (Operation diff-cmd
    "bb entry point for the diff."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation retrace
    "Carry the fabric records about the claims this change moved onto their new ids, each copy into
     the ledger its original is in. Returns the exit code."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [coords jj/materialize-spec-dirs!]})
  (Operation retrace-cmd
    "bb entry point for retrace."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [retrace]})
  (Operation readings-summary
    "The readings log as a row per project, verb, scope and fukan commit — how many ran, how many a
     remembered reading answered, the median and p95 wall clock, the median build, work and
     outside-fukan time — and a call-out for each whose newest fukan is markedly slower than the
     fukan before it."
    {:signature [:=> [:catn [:readings [:vector :map]]] :map]})
  (Operation readings-cmd
    "bb entry point: print the summary of the last `:days`. A reading, not a gate: exits 0."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [readings-summary]}))
