(ns canvas.coordinator.reading.relation.recovery
  "Self-spec: `nido.coordinator.reading.relation.recovery` — which sessions' failed starts are held, kept by
   relations."
  (:require [canvas.coordinator.reading.entry :as entry]
            [canvas.coordinator.reading.recovery :as recovery]
            [canvas.coordinator.reading.relation.workstream :as workstream]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-relation-recovery
  "Which sessions' failed starts are held on a nido defect, kept by relations: a failure kept, settled or
   phoned home, or the clutch running another release, reaches the starts it is about and no other.

   HIDES where a recovery's records are — a run's own, an archived one's journal, its project's recovery
   journal — and that what a split kept stands beside them."
  (Operation release-add
    "`:running-source`'s add: the release last recorded."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:r :map]] :map]})
  (Operation release-extract
    "`:running-source`'s extract: the source the running release was built from."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:reads :any]] [:maybe :map]]
     :delegates [recovery/release-source]})
  (Operation run-opening?
    "`:run-opened`: whether a stream's opening is a run's."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation run-record?
    "`:run-records`: whether a record says what a run did of the failures."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation said
    "`:recovery-said`: what one recovery says of the failures, with those it phoned home."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [entry/record entry/value recovery/recovery? recovery/said recovery/phoned workstream/only]})
  (Operation named
    "`:recovery-named`: each failure named on a recovery."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation settled
    "`:recovery-settled`: each failure a recovery settled."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation phoned
    "`:recovery-phoned`: each failure a recovery phoned home, with its source."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation start-record?
    "`:start-records`: whether a record is a start failure the clutch kept."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation dismissal-record?
    "`:dismissal-records`: whether a record is a person's dismissal of a recovery."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation kept-record?
    "`:kept-records`: whether a record is what a split kept settled or held."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation start-failure
    "`:start-failure`: a start failure the clutch kept, with the session whose start it was."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [entry/record recovery/own-start? workstream/only]})
  (Operation dismissal
    "`:recovery-dismissal`: the run a person dismissed."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [entry/record workstream/only]})
  (Operation dismissed
    "`:recovery-dismissed`: that a run was dismissed, in whichever project's journal."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation kept-settled
    "`:kept-settled`: each failure a split kept settled."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [entry/record workstream/only]})
  (Operation kept-held
    "`:kept-held`: each failure a split kept held, with its source."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [entry/record recovery/phoned workstream/only]})
  (Operation failure-settled
    "`:failure-settled`: that a failure is settled, whoever says so."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation failure-phoned
    "`:failure-phoned`: that a failure was phoned home under a source, whoever says so."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation held-start
    "`:held-start`: that a session's failed start is owed a recovery and held."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation failed-start
    "`:failed-start`: the session whose failed start a workstream's card is about."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/only workstream/split-key]})
  (Claim a-start-is-held-while-the-reading-holds-it
    "After any commit, reading-relation-recovery holds a session's failed start exactly while reading-recovery's held-start? answers that it is held over every failure, recovery, dismissal and split hand-off the core's log records, of whichever project, under the release last recorded."
    {:evidence "test" :kind "guarantee" :source "judged"}))
