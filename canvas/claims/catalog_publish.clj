(ns canvas.claims.catalog-publish
  "The claims the catalog-publish design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.chat :refer [session-change onto-main!]]
            [canvas.tasks.nido-land :refer [nido-land prepare! gate! land check claims-check]]
            [canvas.ui.chat-host :refer [ui-chat-host]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]))

(Claim landing-names-its-revision
  "A landing lands one revision fixed when it starts — named by its caller, or the cwd's tip read once. Its tests run over that revision's arc duplicated onto origin's main as fetched once the gate holds the machine's test slot — so what reached main meanwhile is in the tested tree — less each copy main's content empties, in a jj workspace the gate creates for the landing and forgets after it; when no copy is left the gate refuses, as there is nothing to land. The landing check runs before the gate, over a copy prepare! makes the same way in a workspace of its own, and again in the gate only when origin's main moved since or a review has spoken since the check was last read. Each bb nido:test and bb nido:land:check a landing runs is a process in the workspace whose copy it is asked about, so each runs the code and reads the files of that tree; the check takes its workstream from the landing's cwd. The landing's own code is fixed as it starts: for bb nido:land the tree bb loaded it from, copied before it prints its first `land ·` line, and for a landing the core's queue starts the core's installed release. Nothing written to any worktree of nido after the start reaches the tested tree, nido's checking code, the checked files or the pushed commit other than through origin's main, and nothing written after that first line reaches the landing's own code. The tools the host supplies — the fukan its :fukan alias names, clojure, bb, jj — are the host's, and no landing freezes them."
  {:evidence "round" :owner nido-land :reads [prepare! gate! land check claims-check] :kind "guarantee" :source "judged"})

(Claim landing-rewrites-only-its-own
  "The gate rewrites commits outside its own workspace in two ways, each leaving the cwd's workspace current: the snapshot jj records of the cwd's working copy when the gate runs jj there, and, for a landing its caller named no revision for, bringing the cwd onto origin's main once origin's main has taken the push — a rebase onto it of the cwd's arc, and of every commit standing on the arc or on a commit of it, that drops each commit main's content empties, so a later landing from that cwd does not carry again what this one landed; a rebase that conflicts stays in the cwd with its conflicts, and the gate names the paths conflicted in every commit it rebased, those above the working copy included, or says that they could not be read. A landing told its revision, as Publish is, leaves the cwd's commits where they were, but for that snapshot. It undoes a conflicting duplicate by abandoning the commits it made. No step of a landing runs `jj op restore`, and the upgrade it leaves owed rebases no checkout."
  {:evidence "round" :owner nido-land :reads [gate! land] :kind "guarantee" :source "judged"})

(Claim one-landing-gate
  "bb nido:land (the catalog's Publish runs it) pushes main only through gate!, which records no landing: it appends no :merged and closes no workstream."
  {:evidence "round" :owner nido-land :reads [gate! land] :kind "guarantee" :source "judged"})

(Claim landing-recorded-as-the-gates-commit
  "land records on its cwd's workstream, and the :merged it appends names the commit the gate returned, not the worktree's tip."
  {:evidence "round" :owner land :reads [land] :kind "guarantee" :source "judged"})

(Claim chat-open-while-publishing
  "A publish never refuses a send: the catalog host's :holds? does not read the publish state. The catalog chat accepts a send, seals for a Publish and rejoins main each under one lock of its own, the worktree lock, and under it seals or rejoins only when no turn and no publish runs; a send that finds the lock held waits for it. A Publish keeps the lock from its seal until bb nido:land has printed its first `land ·` line or exited, so the verb loads its code from the sealed revision's tree [landing-names-its-revision]. Publish carries the revision of the change the bar rendered and seals the change that revision holds: that revision, or, where it is an empty change above the edits, the newest change below it that is not empty. So the agent's next edits live on a change above what was sealed; when the worktree's change is another revision by then, it seals nothing and the bar is rendered again."
  {:evidence "round" :owner ui-catalog-chat :reads [canvas.ui.catalog-chat/handle! ui-catalog-chat] :kind "guarantee" :source "judged"})

(Claim newer-work-joins-main-between-turns
  "Whether the design worktree owes a rejoin is read from jj — origin's main is not an ancestor of its working copy — and never held. At a landing's end, a turn's end, a catalog stream opening or a Publish press, the catalog takes the worktree lock [chat-open-while-publishing] names and, when a rejoin is owed and neither a turn nor a publish runs, rebases the worktree onto origin's main under it through session-change's onto-main!, dropping commits that main's content empties; so a dashboard restarted after a landing rejoins the worktree when the catalog is next opened. A rebase that conflicts stays in the worktree with its conflicts, the chat says which paths, and Publish is withheld while the change holds a conflict."
  {:evidence "round" :owner ui-catalog-chat :reads [canvas.ui.catalog-chat/handle! canvas.ui.catalog-chat/page] :kind "guarantee" :source "judged"})

(Claim bar-shows-landing-apart
  "While the dashboard holds a publish's sealed revision — as the publish runs, and after it lands until the worktree is on main — the change bar shows as the change landing the sealed arc — the commits of origin's main..that revision, taken together, which is what the gate lands — with its step, and as pending the diff from that revision to the worktree's tip, each read from jj at render. A Publish seals only an arc that sits on origin's main: a press that finds a rejoin owed rejoins as [newer-work-joins-main-between-turns] says, seals nothing, and the bar is rendered again. The sealed revision is held in the dashboard's memory alone: a publish that pushes nothing drops it, and so does a dashboard restart, after which the bar shows one pending change."
  {:evidence "round" :owner ui-catalog-chat :reads [ui-catalog-chat] :kind "guarantee" :source "judged"})

(Claim refusal-keeps-newer-work
  "A publish refused at any step before origin's main takes the push loses none of the sealed change or the edits above it: the bar lists them together as the pending change, a rejoin that follows carries them onto main, conflicts included, as [newer-work-joins-main-between-turns] says, the chat note says it was refused and why, and none of the newer edits is pushed. The catalog reads a publish as landed by the land verb's line saying origin's main has taken the push, not by the verb's exit code, so a landing whose recording fails afterwards is shown as published, with the recording's own words [refusal-said-whole], and one whose services were not put onto it with the upgrade's [published-says-an-upgrade-that-did-not-complete]. The landing's output is kept outside the dashboard's process, so a dashboard restarted meanwhile reads it again and shows the same once the output records an end."
  {:evidence "round" :owner ui-catalog-chat :reads [canvas.ui.catalog-chat/handle! canvas.ui.catalog-chat/page] :kind "guarantee" :source "judged"})

(Claim refusal-keeps-newer-work-land
  "land prints a line saying when origin's main has taken the push, and a landing refused before that changes the content of none of the changes it was given."
  {:evidence "round" :owner land :reads [land] :kind "guarantee" :source "judged"})
