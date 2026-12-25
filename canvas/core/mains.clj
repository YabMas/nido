(ns canvas.core.mains
  "Self-spec: `nido.core.mains`, the newest main of each project and what is owed onto it."
  (:require [canvas.core.domain :as domain]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-mains
  "The newest main of each project, and the rebases its open units owe onto it, kept by relations: a main
   that moves reaches the open units of its project and nothing else.

   HIDES that a main is noted on every workstream it moves under, and which note is the project's."
  (Operation main-add
    "`:project-main`'s add: the main last observed of a project; of two observed at once, the first
     noted."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:r :map]] :map]})
  (Operation main-order
    "`:project-main`'s order: that the notes were recorded in."
    {:signature [:=> [:catn [:r :map]] :any]})
  (Operation main-extract
    "`:project-main`'s extract."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:reads :any]] [:maybe :map]]})
  (Operation open-units
    "`:open-unit`: each open unit of a workstream, with what `d/rebases-owed` reads of it and of its
     workstream, and whether that workstream is closed."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation cold
    "`:units-cold`: that no main moving reaches a workstream's units, it being closed."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation owed
    "`:rebases-owed`: the open units of a workstream that owe a rebase onto their project's newest main,
     and who owes each (`d/rebases-owed`): the main the project's, whichever this workstream was last
     told of."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [domain/rebases-owed]})
  (Claim owed-onto-the-projects-newest-main
    "After any commit, the relations of core-mains hold, for every open unit of every workstream not closed, the rebase core-domain's rebases-owed says it owes, asked of the main last observed of the unit's project on any stream rather than of the one its own workstream was told of; and of a closed workstream none."
    {:evidence "test" :kind "guarantee" :source "judged"}))
