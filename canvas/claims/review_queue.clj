(ns canvas.claims.review-queue
  "The claims the review-queue grooming design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.control :refer [fire!]]
            [canvas.coordinator.source.core :refer [source-queue]]
            [canvas.coordinator.source.review-queue-nightly :refer [due-day poll-once!]]
            [canvas.coordinator.work :refer [begin-review-apply! decide-review-item! review-queues]]
            [canvas.ui.surface :refer [handle-request review-queue-fragment]]))

(Claim review-apply-fires-once-on-frozen-decisions
  "A review-queue plan's decisions are recorded per item number, only for items the plan holds and only as approved or skipped. begin-review-apply! refuses, freezing nothing, while any item holds no decision; otherwise it freezes the decisions, after which no decision changes, and under the plan's lock queues the apply through the control/fire! handle-request hands it, keyed by the plan run's id. control/fire! queues a keyed envelope and takes its key in one atomic write that the drain never undoes, and a fire whose key is taken queues nothing — so one plan's apply trigger is queued exactly once however often Apply is pressed and wherever a process stops: a stop after queueing leaves the key taken and the retry queues nothing, a stop before it leaves the key free and the retry queues the one envelope. A plan whose fire is recorded is refused; a frozen plan whose fire is unrecorded is fired again with the same decisions on the next Apply."
  {:about [decide-review-item! begin-review-apply! handle-request fire!] :evidence "round" :reads [decide-review-item! begin-review-apply! handle-request fire!] :kind "guarantee" :source "judged"})

(Claim triggers-fire-through-control
  "Every envelope the Operations surface queues, it queues through control/fire! — the review-queue page's run lever calling it, and its apply lever handing it to begin-review-apply! to call under the plan's lock — and never through the queue namespace or an envelope the work plane builds."
  {:about [handle-request fire!] :evidence "round" :reads [handle-request fire!] :kind "guarantee" :source "judged"})

(Claim review-queue-by-priority-bucket
  "review-queues presents a plan's tickets by the Priority bucket the plan gives each, 0 – Release Blocker first and a ticket with none after all six, tickets in one bucket in the order the plan lists them, and a plan none of whose tickets carries a bucket in their :rank order; the review-queue page renders them in that order, a bucketed plan's tickets grouped under a heading per bucket, with each ticket's bucket and the Priority it replaces, and its log shows a plan run alike whether its plan carries buckets or ranks."
  {:about [review-queues review-queue-fragment] :evidence "round" :reads [review-queues review-queue-fragment] :kind "guarantee" :source "judged"})

(Claim grooming-writes-approved-priority
  "A grooming's plan proposes at most one :priority item per ticket, naming one of brian's six Priority options, above or below the ticket's current Priority, with its reason; sorting the Review view by Priority is a numbered item too. The grooming's apply leg sets a ticket's Priority to exactly the option an approved :priority item names, refusing none for being a lowering, and writes no Priority and no view sort that is not a numbered item recorded :approved — decided by a person through decide-review-item!, or for a nightly grooming by the nightly source."
  {:about [decide-review-item!] :evidence "round" :owner decide-review-item! :reads [decide-review-item!] :kind "guarantee" :source "judged"})

(Claim nightly-plan-once-a-day
  "The nightly source queues a project's plan trigger at most once per calendar day in its zone — the configured :zone, or the daemon's system default zone when none is configured — on its first poll at or after :at that day, under a key naming the project and that day; a daemon down at :at queues it on its first poll later the same day, and none before :at. brian's :review-queue trigger declares this source with :at \"00:00\"."
  {:about [poll-once! due-day source-queue] :evidence "round" :reads [poll-once! due-day source-queue] :kind "guarantee" :source "judged"})

(Claim nightly-plan-applied-in-full-once
  "For each plan run the nightly source fired whose plan is written and whose apply fire is not recorded, a later poll records every undecided item :approved, freezes the decisions as decided by :nightly unless they are already frozen, and queues the apply under the key begin-review-apply! uses for that plan run, whether or not any item is :approved, so the plan is applied once whether the source or the page queues it; an item a person already decided keeps that decision, and the poll that queued a plan run queues no apply."
  {:about [poll-once! begin-review-apply! source-queue] :evidence "round" :reads [poll-once! begin-review-apply! source-queue] :kind "guarantee" :source "judged"})

(Claim person-groomings-stay-human
  "A plan run the nightly source did not fire is decided and applied only through the page's levers; the nightly source never decides or freezes it."
  {:about [poll-once! decide-review-item! handle-request] :evidence "round" :reads [poll-once! decide-review-item! handle-request] :kind "guarantee" :source "judged"})

(Claim groomings-logged-with-decider
  "review-queues gives each project a log of its 14 newest plan runs, newest first, each with when it started, whether :nightly or :person decided it once frozen — :person when the freeze names no decider — its stage, and how many of its writes the apply run recorded :applied, :failed and :skipped; the page renders that log under the project's grooming."
  {:about [review-queues review-queue-fragment] :evidence "round" :reads [review-queues review-queue-fragment] :kind "guarantee" :source "judged"})
