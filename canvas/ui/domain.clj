(ns canvas.ui.domain
  "Self-spec: `nido.ui.domain` — the Domain slice's reading of a project's vocabulary, on `main`."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.design.check :as check]
            [canvas.design.explorer :as explorer]
            [canvas.platform.project :as project]
            [canvas.ui.explorer-frame :as frame]
            [canvas.platform.jj :as jj]
            [fukan.common.typing.malli]))

(Module ui-domain
  "A project's Lexicon vocabulary as fukan reads it from the code on `main`, and fukan's explorer
   drawing it, reached through the dashboard.

   HIDES that there is one reading per project pinned to the commit `main` named when it started,
   read off the request path from main's source roots and spec dirs written out at that commit;
   that a visit to the slice is what notices `main` moved and replaces it; that the drawing is an
   explorer started over the same tree with the domain plane, only once the reading found a
   vocabulary to draw; and that the browser reaches it only through a forward under the project's
   prefix — one origin, and no explorer port ever leaves the dashboard."
  (Operation ensure!
    "The reading of a project's vocabulary on `main`, started or replaced as `main` requires —
     reading while fukan reads, then the readings and where their drawing is, none, or why fukan
     did not answer; saying so when there is no `main`. A reading fukan did not finish stands
     until the person asks for it again."
    {:signature [:=> [:catn [:project :string] [:opts [:? [:maybe :map]]]] :map]
     :delegates [project/get-project check/design-of check/spec-dirs check/domain
                 jj/jj! jj/materialize-tree!
                 explorer/start! explorer/address explorer/stop!]})
  (Operation forward
    "Answer a request under a project's drawing with what its explorer answers, or a notice while
     it reads, starts or after it failed. One that has ended is started again over the reading's
     own tree; with no reading held, the reading is started, as a visit does."
    {:signature [:=> [:catn [:project :string] [:path :string] [:query-string [:maybe :string]]] :map]
     :delegates [frame/answer frame/notice]}))
