(ns canvas.claims.drains
  "The claims the drains design (ws-20261112-9a89a7) commits nido to: a drain is a workstream class
   of its own, with a versioned recipe, a census nido measures, a slice roster on its own ledger,
   one coordinator, and landings by the person.

   The claims this design once made about autonomous drains — a standing grant, its brakes and a
   recipe change returning the choice — and about landing Runs in each slice's session are no
   longer declared: that machinery was removed, and a slice now lands by the person's :merge grant
   on its own workstream, as [slice-landing-heard-by-slice] (canvas.claims.drain-coordinators)
   states.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.record.drain :refer [record-drain]]
            [canvas.coordinator.lane.drain :refer [advance! lane-drain]]
            [canvas.coordinator.source.drain :refer [source-drain]]
            [canvas.coordinator.view.drains :refer [view-drains]]
            [canvas.coordinator.record.workstream :refer [Workstream]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.coordinator.view.workstreams :refer [grouped-by-stage]]
            [canvas.ui.surface :refer [drains-page ui-server]]))

(Claim drain-born-from-established-pattern
  "start-drain!, which the drains page offers, makes a workstream a drain: it refuses a named workstream the project does not hold or whose Establish recipe did not conclude its pattern established, and a named commit the project does not hold, and otherwise writes the :drain birth entry naming what established the pattern (a workstream or a landed commit), with the exit label the person gave, if any."
  {:evidence "round" :owner canvas.coordinator.lane.drain/start-drain! :reads [canvas.coordinator.lane.drain/start-drain!] :kind "guarantee" :source "judged"})

(Claim drain-born-from-established-pattern-class
  "A workstream is a drain exactly when its ledger holds a :drain birth entry, and the drain class is read from that entry alone."
  {:evidence "round" :owner record-drain :reads [canvas.coordinator.record.drain/drain? record-drain] :kind "guarantee" :source "judged"})

(Claim drain-lists-its-slices
  "A slice is a workstream born with a :slice birth entry naming its drain and the recipe version it starts under; each later version it moves to is a :slice-rebased entry on it citing that :recipe entry's seq, and the version it runs under is the newest of these. The drain's ledger holds a :slice-started entry for each slice it started. A drain's slices are read off the drain's own ledger."
  {:evidence "round" :owner record-drain :reads [record-drain] :kind "guarantee" :source "judged"})

(Claim no-slice-without-recipe-and-census
  "A slice start on an open drain whose ledger holds no :recipe, or no :census entry citing its current :recipe entry, is refused, naming which is missing, before any workstream or session is made; a closed drain's start is refused as :drain-closed before either is asked ([a-closed-drain-starts-no-slice])."
  {:evidence "round" :owner lane-drain :reads [lane-drain] :kind "guarantee" :source "judged"})

(Claim a-closed-drain-starts-no-slice
  "lane-drain makes no slice for a start on a drain the core or its ledger holds closed: it refuses the start as :drain-closed, for good, whenever it was fired."
  {:evidence "test" :owner lane-drain :reads [lane-drain] :kind "guarantee" :source "judged"})

(Claim a-reopened-drains-starts-are-asked-for-anew
  "poll-once! fires a plan's start under one event id for as long as the drain is not reopened, and under another after each :reopened entry, so a start refused for good while the drain was closed does not keep its plan, or any plan after it, from starting."
  {:evidence "test" :owner canvas.coordinator.source.drain/poll-once! :reads [canvas.coordinator.source.drain/poll-once!] :kind "guarantee" :source "judged"})

(Claim recipe-versioned-by-amendment
  "A drain's recipe is its newest :recipe entry, and its version is that entry's seq. The coordinator prepares every recipe and every change to one as a :recipe-proposed naming its reason, and a :recipe entry is appended only by the person's approval of such a proposal. That approval joins the person's acts the commit gate refuses, so it is refused from the coordinator's own turns and from every turn nido gives a slice's session for no Run."
  {:evidence "round" :owner record-drain :reads [record-drain] :kind "guarantee" :source "judged"})

(Claim census-measured-by-nido
  "source-drain reads the drain on the project's main through the reader it is registered with — the fabric's reading with the drain's approved claim over it, as census-of — and appends it as a :census citing the current recipe's seq; a reading that fails (:reading-failed) appends no :census, and source-drain fires that failure instead, naming the drain and its cause; a drain whose claim is not approved is skipped quietly — no census, no failure fired — its :claim-owed position already owing the coordinator the claim. A drain's progress is its newest :census; no recipe's counter is run."
  {:evidence "round" :owner canvas.coordinator.source.drain/take-census! :reads [canvas.coordinator.source.drain/take-census!] :kind "guarantee" :source "judged"})

(Claim a-drain-is-read-only-when-a-reading-is-owed
  "poll-once! reads a drain on main only while the drain has no census of its current recipe since its newest claim approval, when its last reading failed, when a slice of it has landed, or landed one of its phases, since that reading and fewer open plans than its in-flight cap are ready to start, or when that reading is an hour old; every other poll reads nothing and may still start a planned slice, from the census the drain has."
  {:evidence "test" :owner canvas.coordinator.source.drain/poll-once! :reads [canvas.coordinator.source.drain/poll-once!] :kind "guarantee" :source "judged"})

(Claim a-census-reading-a-new-computed-generic-is-recorded
  "take-census! records a fresh reading whose computed generics differ from those of the newest census under the current recipe, even when its counts, due, exempt and unbound instances are unchanged, so the graduation a canvas drain's exit owes is read off a recorded census [a-computed-generic-graduates-at-exit]."
  {:evidence "round" :owner canvas.coordinator.source.drain/take-census! :reads [canvas.coordinator.source.drain/take-census!] :kind "guarantee" :source "judged"})

(Claim a-census-after-a-claim-approval-is-recorded
  "take-census! records the first reading taken after the drain's newest claim approval even when its measurements equal the newest census, which was taken before that approval, so what the drain owes under the approved claim — the graduation of a computed generic among it [a-computed-generic-graduates-at-exit] — is read off a census taken after it."
  {:evidence "round" :owner canvas.coordinator.source.drain/take-census! :reads [canvas.coordinator.source.drain/take-census!] :kind "guarantee" :source "judged"})

(Claim drain-kinds-appended-only-stamped
  "Every entry kind record-drain owns is appended only through record-drain's typed appends, stamped by the verb that writes it, and the ledger's other appends refuse one as they refuse a stamped kind. The slice-start gate, the brakes and the closure read these entries, so no turn writes one on its own word."
  {:evidence "round" :owner record-drain :reads [record-drain] :kind "guarantee" :source "judged"})

(Claim coordinator-plans-each-slice
  "The coordinator plans the roll-out continuously, never once up front: each slice it wants is a :slice-planned on the drain naming its batch — due instances of the drain's claim, as that census reads them — the slices it rests on and the census it was planned from, and it may withdraw or replace any plan no start has consumed. lane-drain accepts a plan only from the drain's coordinator and against the newest census of the current recipe, and starts a slice only from an unconsumed plan."
  {:evidence "round" :owner lane-drain :reads [canvas.coordinator.lane.drain/plan! canvas.coordinator.lane.drain/withdraw!] :kind "guarantee" :source "judged"})

(Claim recipe-chosen-by-class
  "The pipeline reads a workstream's position against the recipe of its class. A drain follows the drain recipe (charter, recipe, census, running, closing), a slice follows the slice recipe (slice plan, implementation, review of its batch, ready, landing), and every other workstream follows the standard recipe, whose positions and next actions are unchanged — save that an Establish workstream whose decidable proposal awaits the person, with no blocker put and no findings open, is placed :establish-proposed, its next action the person's :decide-establish, whatever else its records say. A drain's and a slice's positions are handed to it by lane-pipeline, which reads them through record-drain's interface."
  {:evidence "round" :owner position/of :reads [position/of] :kind "guarantee" :source "judged"})

(Claim drain-closes-on-observed-exit
  "A drain is closed done only through close!, by the person — which the drain page offers — or by advance! on a drain that is autonomous. close! refuses unless the drain's newest census reads zero remaining — every instance of its claim live on main, or exempt — and names no instance unbound [an-unbound-instance-keeps-the-drain-open], the drain owes no graduation it is not given [a-computed-generic-graduates-at-exit], and nothing is open on it [no-drain-closes-with-something-open], and otherwise appends an :exit-observed naming who closed it and that census's seq (and the charter's exit label, where it has one), then the drain's close; advance! closes an autonomous drain on the first pass on which it holds, no graduation is owed and nothing is open on the drain."
  {:evidence "round" :owner lane-drain :reads [canvas.coordinator.lane.drain/close! advance!] :kind "guarantee" :source "judged"})

(Claim a-computed-generic-graduates-at-exit
  "A canvas drain whose claim has a computed generic — a census since its newest claim approval read it computed — is not closed, by the person or by nido, until its graduation commit is given to the person's close as :graduated or recorded by the coordinator, and the :exit-observed names it. close! and graduate! accept a commit as the graduation only when it is canvas-only, on main and names the drain, and when, for each generic owed, fukan's element reading of the canvas — the one design:check loads — finds the generic declared at the commit's parent and no longer declared at the commit, and finds the generic's graduation claim declared at the commit, its statement quoting the generic's as the parent declared it. Nothing else of the commit is read: that a law states the generic and enforces what it did is the graduation claim's to say, judged by the graduation slice's review [a-graduation-is-judged-by-its-slice]. A drain whose design nido holds, and a canvas drain with no computed generic, owe none and close as before. While the exit holds and the graduation is owed, the drain's coordinator is woken for it, once per set of generics owed."
  {:evidence "round" :owner lane-drain :reads [canvas.coordinator.lane.drain/close! canvas.coordinator.lane.drain/graduate! canvas.coordinator.lane.drain/wakes!] :kind "guarantee" :source "judged"})

(Claim a-graduation-is-judged-by-its-slice
  "A graduation plan's batch is, for each generic the drain owes a graduation for, the id of its graduation claim (graduation-claim: <generic>-graduated, in the generic's namespace), stating that the law replacing the generic enforces, of every element in its role, what the generic's instances did. The slice started from that plan is reviewed with its batch as :must-hold, so its review judges each graduation claim at the slice's tip, and finds it stale — owed, never passed — where the tip does not declare it."
  {:evidence "round" :owner record-drain :reads [canvas.coordinator.record.drain/plan-slice! canvas.coordinator.record.drain/graduation-claim] :kind "guarantee" :source "judged"})

(Claim overview-bands-derived-from-origin-and-position
  "grouped-by-stage draws no :done band and none for :drained, the band an open drain or slice takes [overview-bands-derived-from-origin-and-position-placed], which another page owns."
  {:evidence "round" :owner grouped-by-stage :reads [grouped-by-stage] :kind "guarantee" :source "judged"})

(Claim overview-bands-derived-from-origin-and-position-placed
  "A workstream's band on the overview is the one its origin, its position and the recorded stage choice give, with overrides, in this order: a workstream the core reads stuck is :in-progress, whatever else would place it, so no undrawn band hides a process that will not exit; an Establish workstream whose proposal awaits the person is :in-progress, whatever closed it; one its ledger closed is on :awaiting-gate where that close is between phases, on :dismissed where it is a dismissal, and else on :done, whether or not the core holds it closed; any other the core holds closed is :done; and one the core has placed at work while its ledger reads intake is :in-progress where that band is :triage or :ready. An open workstream whose origin is :drain or :slice takes :drained, which the overview does not draw, save one the core reads stuck, which the first override puts in progress."
  {:evidence "round" :owner board/with-status :reads [board/with-status] :kind "guarantee" :source "judged"})

(Claim drains-page-and-one-inbox-row
  "The drains page, /structure/drains, lists each open drain with its exit label, its progress under its current recipe and the trend of its census, how many slices are in flight and how many decisions it owes the person, and leads from each to the drain's own page."
  {:evidence "round" :owner drains-page :reads [drains-page] :kind "guarantee" :source "judged"})

(Claim drains-page-and-one-inbox-row-inbox
  "A drain's escalations reach the gate inbox as the drain's own card, activated or not, from the :blocker its coordinator raised until it is answered, save while a pause a person gave the drain stands, and each slice's as that slice's own [needs-you-list-is-the-activity]."
  {:evidence "round" :owner coordinator-work :reads [canvas.coordinator.work/gates coordinator-work] :kind "guarantee" :source "judged"})

(Claim slices-rest-on-slices
  "A slice whose plan names slices it rests on is started on top of their unlanded work, or after they land, as its plan says — asked again as the start is carried out, before the slice is made, so a start whose rested-on slice was given up on or reopened since it was fired is refused, and owed while its plan stands open — and is never landed before every slice it rests on has landed. A slice that lands in phases has landed once its last phase has [landed-means-its-last-phase]; between two it is neither landed nor unlanded work to start on. A slice reopened, landed before or not, holds the starts that rest on it until it lands again or is closed done. A slice already started on it goes on: one reopened after it landed still counts as landed for the landing of every slice that rests on it."
  {:evidence "round" :owner lane-drain :reads [lane-drain] :kind "guarantee" :source "judged"})

(Claim residue-is-derived
  "A drain's residue is derived, never recorded: unbatched answers the due instances of its newest census no started batch holds, a batch whose slice closed without landing holding none, and one closed between phases still holding its own."
  {:evidence "round" :owner canvas.coordinator.record.drain/unbatched :reads [canvas.coordinator.record.drain/unbatched] :kind "guarantee" :source "judged"})

(Claim a-move-never-unbinds
  "What the coordinator records of an instance is a move — off a batch whose plan holds it, to another plan naming it, to the closing batch or out of every batch — and move-instance! writes nothing that takes the instance out of the drain's reading: it stays due until it holds."
  {:evidence "round" :owner canvas.coordinator.record.drain/move-instance! :reads [canvas.coordinator.record.drain/move-instance!] :kind "guarantee" :source "judged"})

(Claim a-misfit-is-answered-by-d7
  "A misfit names an instance of the slice's batch, and the coordinator answers it as the claim changed (citing a :design entry of the drain), disputed (citing the rebuttal that disputes the instance), moved off the batch (citing the :moved naming that instance), or escalated; answer-misfit! refuses an answer to a misfit that is not open, an answer of the legacy :proposed or :carved shape older ledgers hold, a :design that is no :design entry of the drain and a :move that is no :moved naming the misfit's instance, and checks nothing more — whether the design is newer and the rebuttal open are the coordinator's to judge"
  {:evidence "round" :owner canvas.coordinator.record.drain/answer-misfit! :reads [canvas.coordinator.record.drain/answer-misfit!] :kind "guarantee" :source "judged"})

(Claim an-escalated-misfit-raises-a-blocker
  "answer-misfit! of {:as :escalated :asks s} appends a :blocker on the drain whose question is s and whose context names the misfit's instance, slice and note."
  {:evidence "round" :owner canvas.coordinator.record.drain/answer-misfit! :reads [canvas.coordinator.record.drain/answer-misfit!] :kind "guarantee" :source "judged"})

(Claim an-escalated-answer-cites-its-blocker
  "The :misfit-answered that answer-misfit! appends for an escalated misfit cites, as :blocker, the seq of the :blocker it appended before it."
  {:evidence "round" :owner canvas.coordinator.record.drain/answer-misfit! :reads [canvas.coordinator.record.drain/answer-misfit!] :kind "guarantee" :source "judged"})

(Claim a-refused-escalation-appends-nothing
  "An escalated answer that answer-misfit! refuses appends neither a :blocker nor a :misfit-answered."
  {:evidence "round" :owner canvas.coordinator.record.drain/answer-misfit! :reads [canvas.coordinator.record.drain/answer-misfit!] :kind "guarantee" :source "judged"})

(Claim an-escalated-misfit-stays-open-until-answered
  "The :blocker an escalated misfit raised is among open-escalations from the misfit's answer until a :blocker-answered on the drain names it."
  {:evidence "round" :owner record-drain :reads [canvas.coordinator.record.drain/open-escalations canvas.coordinator.record.drain/answer-misfit!] :kind "guarantee" :source "judged"})
