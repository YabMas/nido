(ns canvas.coordinator.record.session
  "Self-spec: `nido.coordinator.record.session` — which sessions a person prompted in, and the stage vocabulary."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.clock :as clock]
            [canvas.coordinator.record.state :as state :refer [WorkstreamId SessionName]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind Session
  "A session as nido names it to a person or an agent: a unit's, as the core holds it. SHAPELESS —
   no record of one is kept in a file.")


(Module record-session
  "What nido knows of sessions beyond the core's units: which a person has prompted in, and which
   session each conversation belongs to. A session itself is the core's — a unit's — and nido
   keeps no record of one in a file."

  {:child [Session]}
  (Operation person-prompt?
    "Whether a recorded prompt was typed by a person: it carries neither nido's [nido-send] tag nor
     a wrapper the harness puts round what another agent delivers."
    {:signature [:=> [:catn [:p :map]] :boolean]})
  (Operation prompted-sessions
    "The sessions a person typed one of the given prompts in, as #{[project session-name]}: the
     session whose home, or whose worktree, holds the directory the prompt was submitted in. A
     directory more than one session runs in, or a project's own checkout, names no one."
    {:signature [:=> [:catn [:prompts [:sequential :map]]] [:set [:tuple :string :string]]]
     :delegates [person-prompt?]})
  (Operation conversation-sessions
    "The conversations of each session among the given ones, as {[project session-name] #{id}}: a
     conversation belongs to the session whose home, or whose worktree, holds its recorded cwd,
     the deepest such directory. One in a directory no session, or more than one, runs in belongs
     to none."
    {:signature [:=> [:catn [:conversations [:sequential :map]]] [:map-of [:tuple :string :string] [:set :string]]]}))
