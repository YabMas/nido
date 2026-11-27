(ns canvas.coordinator.record.trend
  "Self-spec: `nido.coordinator.record.trend` — how the review loops converge across runs."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module record-trend
  "What the review loops do across runs, rather than what one run did: each finished loop's
   figures, and the readings a sweep and a person take over them.

   It hides where a loop's figures are read from and how convergence and regression are reckoned
   from them; its readers ask for recent figures and readings and never open a loop's record."
  (Operation figures
    "One finished loop's figures — kind, status, outcome, rounds, minutes — or nil."
    {:signature [:=> [:catn [:report :map]] [:maybe :map]]})
  (Operation read-recent!
    "The figures of every review loop started in the last `days` days."
    {:signature [:=> [:catn [:days :int]] [:vector :map]]
     :delegates [figures]})
  (Operation summary
    "What a set of runs of one kind did: how many, their median rounds and minutes, and the share
     that converged or were handed to a person."
    {:signature [:=> [:catn [:runs [:sequential :map]]] :map]})
  (Operation weekly
    "`summary` per kind per week."
    {:signature [:=> [:catn [:runs [:sequential :map]]] [:map-of :keyword [:map-of :string :map]]]
     :delegates [summary]})
  (Operation regression
    "Each way the recent window converged worse than the one before it, per kind."
    {:signature [:=> [:catn [:runs [:sequential :map]] [:today :string]] [:vector :map]]})
  (Operation regression-line
    "One regression as a sentence."
    {:signature [:=> [:catn [:r :map]] :string]})
  (Operation released?
    "Whether a person has released the convergence hold through a day."
    {:signature [:=> [:catn [:project :keyword] [:day :string]] :boolean]})
  (Operation release!
    "Release the hold through a day, saying why."
    {:signature [:=> [:catn [:project :keyword] [:until :string] [:note :string]] :string]}))
