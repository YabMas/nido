(ns canvas.coordinator.reading.relation.gate
  "Self-spec: `nido.coordinator.reading.relation.gate` — what needs the person of each project, kept by
   relations."
  (:require [canvas.coordinator.reading.card :as card]
            [canvas.coordinator.reading.relation.workstream :as workstream]
            [canvas.coordinator.reading.schedule :as schedule]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-relation-gate
  "What needs the person, project by project, kept by relations: the scheduled triggers that are red, the
   cards of a project, and how many there are of each kind.

   HIDES how a trigger's newest finished run is found among all its runs, and that a project's cards come
   from its workstreams' rows and its triggers both."
  (Operation triggers-add
    "`:triggers`'s add: the trigger set last recorded of a project."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:r :map]] :map]})
  (Operation triggers-extract
    "`:triggers`'s extract: a project's trigger set."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:reads :any]] [:maybe :map]]})
  (Operation scheduled
    "`:scheduled-trigger`: each trigger of a project a schedule fires, with its place among them."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only]})
  (Operation trigger-run
    "`:trigger-run`: a run that finished, by the trigger that fired it."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [schedule/run-of]})
  (Operation fired-order
    "`:trigger-standing`'s order: when a run fired."
    {:signature [:=> [:catn [:r :map]] :any]})
  (Operation standing-of
    "`:trigger-standing`'s add and retract: of a trigger's finished runs, the newest, and the newest before it that completed."
    {:signature [:=> [:catn [:acc :any] [:r :map] [:rows :map]] :map]})
  (Operation standing-extract
    "`:trigger-standing`'s extract."
    {:signature [:=> [:catn [:acc :any] [:reads :any]] [:maybe :map]]})
  (Operation red
    "`:red-schedule`: a scheduled trigger that is red, with its place among its project's."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [schedule/red-trigger workstream/only]})
  (Operation of-workstream
    "`:ws-gate`: the card a workstream's row puts on Needs you, or its ask's where its ledger cannot
     be read; one the core's ask makes at the gate whatever stage its row is at."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only workstream/split-key]})
  (Operation of-project
    "`:project-gate`: every card of a project, with the kind it is counted under."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [card/red-schedule-gate card/needs-kind]})
  (Claim a-project-s-cards-are-its-rows-and-its-red-triggers
    "After any commit, reading-relation-gate holds as a project's cards exactly those its workstreams' board rows owe and those the asks of workstreams whose ledgers cannot be read keep [unreadable-ledger-keeps-its-ask], one the core's ask makes at stage :awaiting-gate, and one of each scheduled trigger reading-schedule's red names, over the trigger set last recorded of it, and counts each card once, under its project and its kind."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim a-commit-moves-its-own-project-s-tally-alone
    "A commit to a workstream moves the cards and the tally reading-relation-gate holds of no project but the workstream's own, except where it moves another's place in the landing queue."
    {:evidence "test" :kind "guarantee" :source "judged"}))
