(ns canvas.claims.review-queue
  "The claims the review-queue grooming design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.control :refer [fire!]]
            [canvas.coordinator.source.core :refer [source-queue]]
            [canvas.coordinator.source.review-queue-nightly :refer [due-day poll-once!]]
            [canvas.coordinator.work :refer [coordinator-work begin-review-apply! decide-review-item! review-queues start-reaction!]]
            [canvas.ui.surface :refer [handle-request review-queue-fragment]]))

(Claim review-apply-fires-once-on-frozen-decisions
  "begin-review-apply! refuses, freezing nothing, while any item of a review-queue plan holds no decision, and refuses a person's Apply of a plan none of whose items is approved, since it would carry out nothing; otherwise it freezes the plan's decisions and, under the plan's lock, queues the plan's apply trigger through the control fire! its caller hands it, keyed by the plan run's id. It refuses a plan whose fire is recorded, and fires a frozen plan whose fire is unrecorded again with the same decisions on the next Apply it does not refuse."
  {:evidence "round" :owner begin-review-apply! :reads [begin-review-apply!] :kind "guarantee" :source "judged"})

(Claim review-apply-fires-once-on-frozen-decisions-queued-exactly-once
  "With a fire that takes its key atomically [review-apply-fires-once-on-frozen-decisions-fire-key-atomic], one plan's apply trigger is never queued twice, however often Apply is pressed and wherever a process stops, and an Apply begin-review-apply! does not refuse leaves it queued. An Apply it refuses queues nothing [review-apply-fires-once-on-frozen-decisions], a person's Apply of a plan none of whose items is approved among them."
  {:evidence "round" :owner coordinator-work :reads [begin-review-apply! coordinator-work] :kind "guarantee" :source "judged"})

(Claim review-apply-fires-once-on-frozen-decisions-decisions-recorded
  "decide-review-item! records a review-queue plan's decisions per item number, only for items the plan holds and only as approved or skipped, and once begin-review-apply! has frozen the decisions no decision changes."
  {:evidence "round" :owner coordinator-work :reads [decide-review-item! begin-review-apply!] :kind "guarantee" :source "judged"})

(Claim review-apply-fires-once-on-frozen-decisions-fire-key-atomic
  "fire! queues a keyed envelope and takes its key in one atomic write that the drain never undoes, and a fire whose key is taken queues nothing: a stop after queueing leaves the key taken and the retry queues nothing, a stop before it leaves the key free and the retry queues the one envelope."
  {:evidence "round" :owner canvas.coordinator.control/coordinator-control :reads [fire! canvas.coordinator.control/coordinator-control] :kind "guarantee" :source "judged"})

(Claim triggers-fire-through-control
  "Every envelope the Operations surface queues, handle-request queues through coordinator-control's fire! — calling it for the review-queue page's run lever, and handing it to begin-review-apply! to call under the plan's lock for its apply lever — and never through an envelope coordinator-work builds."
  {:evidence "round" :owner handle-request :reads [handle-request] :kind "guarantee" :source "judged"})

(Claim review-queue-by-priority-bucket
  "review-queues presents a plan's tickets by the Priority bucket the plan gives each, 0 – Release Blocker first and a ticket with none after all six, tickets in one bucket in the order the plan lists them, and a plan none of whose tickets carries a bucket in their :rank order."
  {:evidence "round" :owner review-queues :reads [review-queues] :kind "guarantee" :source "judged"})

(Claim review-queue-by-priority-bucket-page-renders
  "The review-queue page renders a plan's tickets in the order review-queues presents them, a bucketed plan's tickets grouped under a heading per bucket with each ticket's bucket and the Priority it replaces, and its log shows a plan run alike whether its plan carries buckets or ranks."
  {:evidence "round" :owner canvas.ui.surface/ui-views :reads [review-queue-fragment canvas.ui.surface/review-queue-page] :kind "guarantee" :source "judged"})

(Claim grooming-writes-approved-priority
  "A grooming's plan proposes at most one :priority item per ticket, naming one of brian's six Priority options, above or below the ticket's current Priority, with its reason; sorting the Review view by Priority is a numbered item too. The grooming's apply leg sets a ticket's Priority to exactly the option an approved :priority item names, refusing none for being a lowering, and writes no Priority and no view sort that is not a numbered item recorded :approved — decided by a person through decide-review-item!, or for a nightly grooming by the nightly source."
  {:evidence "round" :owner coordinator-work :reads [decide-review-item! coordinator-work] :kind "guarantee" :source "judged"})

(Claim nightly-plan-once-a-day
  "The nightly source queues a project's plan trigger at most once per calendar day in its zone — the configured :zone, or the daemon's system default zone when none is configured — on its first poll at or after :at that day, midnight when none is configured, under a key naming the project and that day; a daemon down at :at queues it on its first poll later the same day, and none before :at. Which projects are groomed nightly, and when, is what their own trigger declarations say."
  {:evidence "round" :owner canvas.coordinator.source.review-queue-nightly/source-review-queue-nightly :reads [canvas.coordinator.source.review-queue-nightly/source-review-queue-nightly poll-once! due-day] :kind "guarantee" :source "judged"})

(Claim nightly-plan-applied-in-full-once
  "For each plan run that records an envelope of the nightly source as what fired it — every one this source fires; one from before runs recorded that is left as it is — whose plan is written and whose apply fire is not recorded, a later poll records every undecided item :approved, freezes the decisions as decided by :nightly unless they are already frozen, and queues the apply under the key the work plane's begin-review-apply! uses for that plan run, whether or not any item is :approved, so the plan is applied once whether the source or the page queues it; an item a person already decided keeps that decision, and the poll that queued a plan run queues no apply."
  {:evidence "round" :owner canvas.coordinator.source.review-queue-nightly/source-review-queue-nightly :reads [canvas.coordinator.source.review-queue-nightly/source-review-queue-nightly poll-once!] :kind "guarantee" :source "judged"})

(Claim person-groomings-stay-human
  "The review-queue nightly source decides and freezes only plan runs it fired itself; a plan run it did not fire it never decides or freezes."
  {:evidence "round" :owner poll-once! :reads [poll-once!] :kind "guarantee" :source "judged"})

(Claim person-groomings-stay-human-page-levers
  "The review-queue nightly source queues an apply only for a plan run it fired itself."
  {:evidence "round" :owner canvas.coordinator.source.review-queue-nightly/source-review-queue-nightly :reads [poll-once! canvas.coordinator.source.review-queue-nightly/source-review-queue-nightly] :kind "guarantee" :source "judged"})

(Claim groomings-logged-with-decider
  "review-queues gives each project a log of its 14 newest plan runs, newest first, each with when it started, whether :nightly or :person decided it once frozen — :person when the freeze names no decider — its stage, and how many of its writes the apply run recorded :applied, :failed and :skipped."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work review-queues] :kind "guarantee" :source "judged"})

(Claim groomings-logged-with-decider-page
  "The review queue page renders each project's log of plan runs under the project's grooming."
  {:evidence "round" :owner canvas.ui.surface/ui-views :reads [canvas.ui.surface/ui-views review-queue-fragment] :kind "guarantee" :source "judged"})

(Claim run-records-what-fired-it
  "The payload start-reaction! records a run with names, as :fired-by, the identity of the envelope that fired it, and carries no :fired-by for a fire that has none; whatever the fire's own payload says there is replaced."
  {:evidence "round" :owner start-reaction! :reads [start-reaction!] :kind "guarantee" :source "judged"})
