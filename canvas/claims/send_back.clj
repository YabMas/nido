(ns canvas.claims.send-back
  "The claims of the send-back design: once the person's word to the conductor sends a
   workstream back for rework from a landing, its :sent-back takes back the landing request and
   what that word supersedes, so it reads as work underway.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.reading.reentry :as reentry]
            [canvas.coordinator.reading.standing :as standing-reading]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.coordinator.report :as report]
            [canvas.coordinator.reading.activity :as activity]
            [canvas.coordinator.work :as work]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.tasks.nido-workstream :as nido-workstream]
            [canvas.ui.surface :as surface]))

(Claim send-back-is-a-record
  "That the person's word sent a workstream back is one typed ledger entry, :sent-back, carrying the person's words and the landing position it was sent back from; record-workstream refuses it in every generic append, as it refuses a :phase-gate, and appends it only through append-sent-back!, under the append lock and only if the ledger has not moved since the caller read the position."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/append-sent-back! workstream/append-entry!] :kind "guarantee" :source "judged"})

(Claim send-back-is-a-record-only-from-landing-rungs
  "send-back* appends a :sent-back only while the workstream is placed :release-candidate, :published, :land-granted or :landing-refused; at any other position it refuses, naming the position, and appends nothing."
  {:evidence "round" :owner nido-workstream/send-back* :reads [nido-workstream/send-back*] :kind "guarantee" :source "judged"})

(Claim send-back-withdraws-the-asks
  "An accepted :send-back command, whose commit also appends the :sent-back [send-back-is-a-record], closes each operator ask it names as :withdrawn with the reason the command carries, which is never blank, and leaves every ask it does not name as it stands; it is refused whole, changing nothing, when a named ask is not open or is a :conductor-stopped ask, or when the ledger has moved since its verb read it."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain domain/decide] :kind "guarantee" :source "judged"})

(Claim send-back-withdraws-the-asks-word-answers
  "The person's word reaches the conductor either posted to its chat or, when an operator ask that is no machine failure is open, as the answer to the first such ask by id; an ask the word answered is closed by that answer and awaits nobody, and the landing request it asked about is the position, which the :sent-back takes back [candidate-again-only-after-new-review] — save for the landing queue's own question about a change interrupted too often (:landing-interrupted), whose answer the queue reads: trying the landing again requeues the change, any other answer takes it out of the queue and spends the :merge grant, and no :sent-back is recorded."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain] :kind "guarantee" :source "judged"})

(Claim send-back-withdraws-the-asks-brief-names-moot
  "The send_back tool names, among the operator asks open on the workstream, those the rework makes moot, and the brief tells the conductor to name each that asks about landing or about the candidate it sends back, and none that concerns a decision the rework leaves standing."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/brief buffer/call-tool] :kind "guarantee" :source "judged"})

(Claim send-back-withdraws-the-asks-verb-hands-asks
  "send-back* hands the core the asks the conductor named in one :send-back command; when the core refuses it, send-back* answers that refusal as its value, naming it, and a send-back refused at its position check sends no command."
  {:evidence "round" :owner nido-workstream/send-back* :reads [nido-workstream/send-back*] :kind "guarantee" :source "judged"})

(Claim a-send-back-says-land-is-pressed-again
  "Every accepted send-back's answer says that the person presses Land after the rework, whatever the message that sent the work back grants, and that their Land is used up when it spent one."
  {:evidence "test" :owner nido-workstream/send-back-cmd :reads [nido-workstream/send-back-cmd] :kind "guarantee" :source "judged"})

(Claim a-grant-beside-rework-is-not-promised
  "Wherever the brief tells the conductor to record a send-back, it says that a merge grant in the same message does not count for after the rework, and to tell the person so, never that the grant stands."
  {:evidence "test" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim the-conductor-decides-and-records
  "The conductor that hears the person's word decides whether it sends the work back, and records that through its send_back tool before it directs any unit to the rework. Every brief of a conductor that conducts units says so, among its rules beside the rule never to ask the person whether to land — a drain's conductor, briefed by its coordinator brief in place of those rules, conducts no landing of its own, its slices landing through it — for a workstream at :release-candidate, :published or :land-granted, and says that a word which only asks a question or says to land sends nothing back. tell* and person-says! still append nothing to the ledger."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/brief] :kind "guarantee" :source "judged"})

(Claim conductor-acts-through-core-commands
  "Each nido-conductor tool is a core command or a read of core state, except send_back, which runs nido-workstream's send-back verb as a subprocess and is the one nido-conductor tool that reaches the ledger. The brief still tells the conductor to act only through its tools and that units write every other record."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/call-tool] :kind "guarantee" :source "judged"})

(Claim restart-makes-the-trail-history
  "A :phase-gate, a :findings or a :sent-back entry is a restart for the position's trail clauses: trail records written before the newest one no longer place :implemented, :reviewed or :published, nor does a :pr-opened before it make a PR project landable."
  {:evidence "round" :owner reentry/reading-reentry :reads [reentry/reading-reentry reentry/standing-trail-records] :kind "guarantee" :source "judged"})

(Claim candidate-again-only-after-new-review
  "implementation-review-passed? reads only the :review entries written after the newest restart, its other conditions unchanged: the newest such review is :clean or :converged and no implementation was recorded after it. So after a :sent-back the workstream is placed off the landing rungs, and is placed :release-candidate again only once a passing :review is written after the :sent-back, on a project that lands a PR and on one that lands its working copy alike; it is placed :published again, as after any restart, by a :pr-opened written after the newest restart — or, on a project that lands its working copy, by a :review standing in the trail after it that did not pass and owes the agent nothing, since there a review is what makes the change landable — one that owes the agent places the workstream :review-owed instead. A :findings or :phase-gate restart is read the same way, so a fixed findings round whose rerun review loop passes reaches the candidate as it does now."
  {:evidence "round" :owner position/reading-pipeline :reads [position/implementation-review-passed? position/of] :kind "guarantee" :source "judged"})

(Claim send-back-spends-the-grant
  "Each grant the core holds carries the occurrence the core numbered it with when it was given, and the :send-back command, whose commit appends the :sent-back [send-back-withdraws-the-asks], names the :merge occurrence its verb read held and spends the held :merge grant only when it is that occurrence, so a :merge grant given after the verb read the core stands."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain domain/decide] :kind "guarantee" :source "judged"})

(Claim send-back-spends-the-grant-in-the-ledger
  "unspent-grants counts a :sent-back, beside a :merged, as spending each :merge grant older than it and spends no other act's grant."
  {:evidence "round" :owner standing-reading/unspent-grants :reads [standing-reading/unspent-grants] :kind "guarantee" :source "judged"})

(Claim send-back-spends-the-grant-in-the-ledger-merge-granted-after-send-back
  "merge-granted? after a send-back holds only on a :merge grant given after the newest :sent-back."
  {:evidence "round" :owner workstream/record-workstream :reads [workstream/unspent-grants workstream/record-workstream] :kind "guarantee" :source "judged"})

(Claim surfaces-follow-the-position
  "of has no branch on a :sent-back and reads the state a send-back's commit leaves by its unchanged rule: the position the restart places — off the landing rungs [candidate-again-only-after-new-review], at a move next-by-position gives an agent — and the operator asks it was not handed [send-back-withdraws-the-asks], so that state with none of those asks open and no failure standing is not :needs-you while the agent's move is being made or a deliberate wait stands — with the core idle and no such wait it is a stall, needing the person as a :system-error, as any agent-owed move nothing makes — an ask the send-back left open keeps it :needs-you, and whatever a later record or ask makes of the workstream is read by the same rule."
  {:evidence "round" :owner activity/reading-activity :reads [activity/of activity/reading-activity] :kind "guarantee" :source "judged"})

(Claim surfaces-follow-the-position-state-marks
  "status-heading and state-mark read a workstream's state only from the observation and records they read now, with no branch on a :sent-back, so a state of reads off Needs you carries no ' · needs you' heading and no awaiting mark on its Land rung, and its state mark is the working dot while a turn runs."
  {:evidence "round" :owner surface/ui-components-state :reads [surface/status-heading surface/state-mark] :kind "guarantee" :source "judged"})

