(ns canvas.coordinator.reading.relation.drain
  "Self-spec: `nido.coordinator.reading.relation.drain` — where drains and slices stand, kept by relations."
  (:require [canvas.coordinator.reading.drain :as drain]
            [canvas.coordinator.reading.phase :as phase]
            [canvas.coordinator.reading.relation.workstream :as workstream]
            [canvas.coordinator.reading.standing :as standing]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-relation-drain
  "Where a drain and its slices stand, kept by relations: what a drain's ledger says is held by the slice
   it is about, so an entry on a drain reaches the slices it concerns and no other.

   HIDES what of a drain's ledger concerns one slice."
  (Operation drain-entry?
    "`:drain-entries`: whether an entry says something of a drain or a slice that the others here read."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation birth?
    "`:slice-births`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation clearance?
    "`:clearances`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation return?
    "`:slice-returns`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation request?
    "`:landing-requests`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation mode?
    "`:mode-entries`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation start?
    "`:slice-starts`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation plan?
    "`:slice-plans`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation move?
    "`:batch-moves`."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation landing-entry?
    "`:landing-entries`: whether an entry says something of whether a workstream landed."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation slice-of
    "`:slice-of`: a slice's drain and the plan it was started from, from its own birth."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/entries-of workstream/sibling]})
  (Operation cleared
    "`:cleared`: each clearance a drain gave a slice that still stands (`drain/cleared?`): newer than its
     last return of that slice."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/entries-of workstream/sibling]})
  (Operation requests
    "`:landing-request`: each landing nido requested of a slice on its drain."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/entries-of workstream/sibling]})
  (Operation roster
    "`:roster`: each slice a drain started, with the plan it started it from."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/entries-of workstream/sibling]})
  (Operation plans
    "`:slice-plan`: each plan on a drain, the plans it rests on and the instances it was planned with."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/entries-of]})
  (Operation moves
    "`:batch-move`: each instance a drain moved off one plan, and where to."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/entries-of]})
  (Operation mode
    "`:drain-mode`: the workstream's mode (`drain/autonomy`), one row for every workstream, so a slice's
     drain can be read exactly when its row is there."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [drain/autonomy workstream/ledger-of]})
  (Operation landed
    "`:landed`: that the workstream stands landed, its last phase included (`drain/landed?`)."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [drain/landed? workstream/ledger-of]})
  (Operation shut
    "`:slice-shut`: that the workstream is closed to the drain that started it: by its ledger for good, or
     by the core, whatever its ledger says and whether or not it still reads as a workstream."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation closed
    "`:slice-closed`: that the workstream's own ledger closed it for good (`drain/slice-closed?`): nothing
     on its drain moves it any more."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation slice-position
    "`:slice-position`: what places a slice on its recipe (`drain/slice-placement`), over its own ledger,
     its units and what the relations hold of what its own drain says of it (`drain/said-of`): another
     drain's word says nothing of it. The relations joined from the drain hold no row for a slice its own
     ledger closed, whose position asks none of them."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only drain/slice-placement workstream/ledger-of drain/batch-held drain/rests-unlanded phase/opened-at phase/made-since?]})
  (Operation drain-position
    "`:drain-position`: what places a drain on its recipe (`drain/drain-placement`), its ledger's alone."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/ledger-of standing/drain? drain/drain-placement]})
  (Claim drain-rows-say-what-the-reading-says
    "After any commit to a drain, to a slice or to one it rests on, the relations of reading-relation-drain place each slice as reading-drain's slice-placement does — its position, and whether its review covers its batch — over the slice's whole ledger, its units and what its own drain's ledger says of it, place each drain where drain-placement does, and hold as open the slices the drain started that neither their ledger closed for good nor the core closed."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim a-drain-reaches-no-closed-slice
    "No relation of reading-relation-drain joined from a drain holds a row for a slice its own ledger closed for good, so nothing written on the drain computes that slice's position again."
    {:evidence "test" :kind "guarantee" :source "judged"}))
