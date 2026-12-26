(ns canvas.coordinator.source.drain
  "Self-spec: `nido.coordinator.source.drain` — the :drain source plugin."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Reading
  "One census reading — the drain's reading on main, as record-drain's census-of answers it: the
   instances of the drain's generics bound, those due (their ids, and how many remain), those
   exempt — the design does not ask the claim of them — each with why, and each generic's statement."
  [:map
   [:bound nat-int?]
   [:remaining nat-int?]
   [:due [:vector :string]]
   [:exempt [:vector [:map [:instance [:string {:min 1}]] [:why [:string {:min 1}]]]]]
   [:generics [:map-of :string :string]]])

(Module source-drain
  "Polls open drains: takes census readings through the reader it is registered with — the
   drain's reading on main, its claim's instances bound, due and exempt — each reading citing the
   current recipe, and fires at most one thing per drain per poll, within
   the drain's in-flight cap: the start of a slice the coordinator planned and no start has
   consumed, a landing, or — when the drain's census reading fails — that failure, naming the drain
   and its cause, which lane-drain consumes as a brake. It plans nothing itself — the coordinator plans, this source schedules."
  {:child [Reading]}
  (Operation landed?
    "Whether slice workstream `slice-ws-id` has landed, its last phase included, as record-workstream's stands-landed? reads it. What the source's scheduling, lane-drain's closing and the drains page read as landed."
    {:signature [:=> [:catn [:project :project/id] [:slice-ws-id :any]] :any]})
  (Operation landed-at
    "When a slice last put work on main, or nil: its newest merge since its phase opened or it was reopened, else its close done, else the merge before that. What a reading is owed for and the time the drains page shows."
    {:signature [:=> [:catn [:sw :any]] [:maybe :string]]})
  (Operation unmet-rests
    "The seqs of the plans of drain `w` that `plan` rests on whose slice does not stand as its :start asks: started and not closed short of landing, for :on-top; landed, for :after-landing; neither while it is reopened. What plan-holds holds a plan on, and lane-drain asks again as it carries a start out."
    {:signature [:=> [:catn [:project :project/id] [:w :any] [:plan :any]] :any]})
  (Operation next-start
    "The open plan of drain `w` a slice should start from now, or nil: the oldest whose rested-on plans stand as it asks — started for :on-top, landed for :after-landing, and not reopened since, so a plan resting on a withdrawn plan or on a slice closed without landing is never started — and whose start lane-drain has not refused, while fewer than `cap` of the drain's slices take a slot. What the source starts, and what the drain page reads nido's next move off."
    {:signature [:=> [:catn [:project :project/id] [:w :any] [:cap :any]] :any]})
  (Operation plan-holds
    "What holds each open plan of drain `w` from starting now, by plan seq — exactly one of {:hold :refused} (lane-drain refused its start), {:hold :unstartable :reason r} (the drain could start none), {:hold :rests :plans [seq …]} (each rested-on plan whose slice does not stand as its :start asks), {:hold :cap :cap n :slices [ws-id …]} (as many of the drain's slices as `cap` take a slot — started, not landed, closed or awaiting their merge — each named), checked in that order — or nil, none. `cap` nil is the cap of the source that polls the drain."
    {:signature [:=> [:catn [:project :project/id] [:w :any] [:cap :any]] :any]})
  (Operation open-drains
    "The ids of `project`'s drains that are not closed."
    {:signature [:=> [:catn [:project :project/id]] :any]})
  (Operation poll-once!
    "One poll over the project's open drains: take the census of each one owed a reading through `read`, fire at most one thing for it — a slice's start needs no new reading — and answer the state to persist, with what each drain's last reading came to and when it began. A drain whose poll throws is logged and skipped."
    {:signature [:=> [:catn [:source-config :any] [:emit-fn :any] [:read fn?]] :any]})
  (Operation register!
    "Register the :drain source, taking each census through `:read` — the drain's reading on main, which the composition root supplies, since reading the fabric is the review band's."
    {:signature [:=> [:catn [:opts [:map [:read fn?]]]] :any]})
  (Operation last-poll
    "When the source last read drain `ws-id`'s census and what that reading came to — {:at :outcome}, the outcome {:census seq}, {:unchanged seq} or {:failed cause} — read from the source instance's state; nil before any poll of it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]})
  (Operation take-census!
    "Read drain `ws-id` on main through `read` — record-drain's census-of, or {:failed cause}: :no-claim, :reading-failed — and append the reading, citing the current recipe, unless it reads the same as the newest under that recipe (its :bound, :remaining, :due and :exempt) and no slice of the drain has landed, or landed a phase, since that one was taken. Answers {:census seq} for an appended reading, {:unchanged seq} for a repeated one, {:failed cause} for a failed one, {:failed :no-recipe} for a drain with none, and {:skipped :no-claim} — nothing read, nothing fired — for one whose claim is not approved."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:read fn?]] :any]}))
