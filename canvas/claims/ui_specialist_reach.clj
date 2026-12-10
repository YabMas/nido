(ns canvas.claims.ui-specialist-reach
  "The claims the ui-specialist-reach design commits nido to: a UI specialist side chat may start a
   workstream when the person asks for one, through the start verb run for the dashboard's clutch,
   and reads where a workstream it started stands through the read verbs. How its last Publish went
   reaches it through the publish-outcome claims.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.clutch :refer [child-env]]
            [canvas.tasks.nido-session :refer [start]]
            [canvas.ui.side-chat :refer [ui-side-chat]]))

(Claim ui-may-start-workstreams
  "The UI specialist's instructions permit it to start a workstream with nido:workstream:start when the person asks for one, under a session name of its choosing that no session has, and no longer tell it only to write a brief for the person to start; they still forbid it changing existing workstreams, tickets, sessions, triggers or breakers, posting to Slack, Notion or GitHub, pushing, moving main and landing."
  {:about [ui-side-chat start] :evidence "round" :reads [ui-side-chat start] :kind "guarantee" :source "judged"})

(Claim ui-verbs-run-for-the-clutch
  "The UI specialist's instructions, rendered at each of its agent starts, give the one command through which it runs nido's verbs: the shell-env of the dashboard clutch's child-env, then `bb --config '<nido-source-dir>/bb.edn'` — the clutch the operator's briefing names and the bb.edn its directory links — so a verb it runs acts in the dashboard's clutch on nido's live source, never through its worktree's own bb.edn."
  {:about [ui-side-chat child-env] :evidence "round" :reads [ui-side-chat child-env] :kind "guarantee" :source "judged"})

(Claim ui-reach-tested
  "nido.ui tests assert that the UI specialist's instructions permit starting a workstream through the clutch command and name the read verbs; bb nido:test passes with them."
  {:about [ui-side-chat] :evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})

(Claim ui-reads-its-workstreams
  "The UI specialist's instructions tell it to read where a workstream it started stands with nido:workstream:show and nido:workstream:list, through the same clutch command it starts one with."
  {:about [ui-side-chat] :evidence "round" :owner ui-side-chat :reads [ui-side-chat] :kind "guarantee" :source "judged"})
