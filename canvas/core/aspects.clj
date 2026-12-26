(ns canvas.core.aspects
  "Self-spec: `nido.core.aspects`, a workstream's state cut into the parts its readings read, and the
   claims it owns."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.answers :as answers]
            [canvas.core.domain :as domain]
            [canvas.core.fold :as fold]
            [canvas.vocab.claim :refer [Claim]]))

(Module core-aspects
  "A workstream's state cut into the parts its readings read, each a row of its own, so a fact that moves
   one part reaches the readings of that part alone.

   HIDES which facts can move what a reading reads, what of a state any reading reads, and where in it a
   path is kept."
  (Operation touches
    "The rows of its stream a fact can move."
    {:signature [:=> [:catn [:r :map]] [:sequential :any]]}
    (Claim facts-touch-what-they-move
      "touches names, of every fact a core's log can hold, each row of its stream whose extract the fact changes: every fact the stream's head, and its view each one that moves anything the view holds."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation live?
    "Whether a state reads as a workstream: it holds an identity and was not discarded."
    {:signature [:=> [:catn [:st [:maybe :map]]] :boolean]})
  (Operation extract
    "The engine's extract: a stream's head, and by its kind a workstream's view, a Session's members up or
     a run that finished."
    {:signature [:=> [:catn [:acc :any] [:key :any]] [:maybe :map]]
     :delegates [fold/head fold/state live? domain/attempt-awaited? domain/core-rebase? domain/session-members-up domain/summary]})
  (Operation view?
    "Whether a row of the stream fold is a workstream's view."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation closed-head?
    "Whether a row of the stream fold is the head of a stream the core holds closed."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation aspects
    "A workstream's view cut into its aspects: that it is one, its identity, its units' sessions, its units
     as what is granted on them, and what the core answers of it, as it stands and once its close reached
     the core."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [answers/of answers/settled answers/unit-sessions answers/units answers/unit-session-name]}
    (Claim aspects-read-as-the-state
      "What the core answers of a workstream (as it stands and settled), its units, their sessions, the rebases it owes, its review claim and the turns that stopped its conductor are the same read from its aspects as from its state whole, a change in the landing queue included; and a stream that holds no identity, or was discarded, has no aspect."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim aspects-hold-resolved-paths
      "Every path in an aspect is what the resolver bound around the reading makes of the path the log keeps: aspects hands the view to it once, before any aspect is made of it, each path a session was recorded with marked as one; and with no resolver bound, a view refuses to be cut."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation live-aspect?
    "Whether an aspect is the one saying a stream is a workstream."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation record-aspect?
    "Whether an aspect is a workstream's identity."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation sessions-aspect?
    "Whether an aspect is its units' sessions."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation units-aspect?
    "Whether an aspect is its units."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation core-aspect?
    "Whether an aspect is what the core answers of it."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation up?
    "Whether a row of the stream fold is a Session's members up."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation members-up
    "`:session-up`: each member of a Session that is up, by its project and its name."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation live-session
    "`:live-session`: that a session of a project is up."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]}
    (Claim live-sessions-are-the-members-up
      "After any commit, live-session holds a session of a project exactly while core-domain's session-members-up names it on some Session of the project. A session no release has recorded coming up, as every one in a log from before that was recorded, reads as down until it is."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation run?
    "Whether a row of the stream fold is a run that finished."
    {:signature [:=> [:catn [:row :map]] :boolean]}))
