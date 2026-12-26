(ns canvas.claims.silent-stall
  "The claims the silent-stall design commits nido to: a person's blocker answer and their Wake
   reach the conductor's inbox, and a workstream the core is the mover of that nothing will move
   needs the person as a system error, wherever Needs you is read.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.reading.activity :refer [of]]
            [canvas.coordinator.work :refer [coordinator-work resolve-gate!]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.tasks.nido-workstream :refer [blocker-answer*]]))

(Claim blocker-answer-wakes
  "decide decides an :append-entry of a :blocker-answered row to events that put exactly one item, naming the entry's seq, in the conductor's inbox, :blocker-answered being one of person-input-kinds, so an answer recorded through that command wakes a conductor that is open, not stopped, with fewer than :max-failures of its turns failed in a row, not backing off a host's refusal of resources [nothing-wakes-a-backing-off-conductor] and running no turn nor holding one resolved to resume [handover-wakes-are-capped], with or without a live session; while one backs off, the answer stays in its inbox and is heard by the turn woken once the retried one has ended."
  {:evidence "test" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim recorded-events-fold-as-before
  ":entry-appended's fold changes only the ledger index, whatever the entry's kind, but for these: a :landing entry recording a landing step refused or ejected while the :merge grant is held also marks every open unit :landing-refused-under that grant's occurrence, but for an ejection older than a recorded add of its PR [late-removal-fails-no-landing], and adds the step to its :landing-refusals, with the entry's :event-at as :at when it has one, in the same fold — the other half of a failed landing — and one recording a step submitted, or queued by an add no recorded ejection followed, takes off what marks a landing failed under the grant held [submitted-clears-the-failures-before-it]; one recording a step queued with its PR and a GitHub time keeps the newest such time on every open unit under :landing-added; and but for what a close says it was for: a :closed entry records the outcome it names as :closed-as, a :reopened or a :phase-gate clears it, and a :closed one naming a dismissal on a workstream the core holds closed marks what its conductor had not heard as quiet, for entries recorded before this rule as well. The inbox item a blocker answer carries comes from a separate event that only new decisions yield, so folding a workstream's events recorded before this change gives the state it gave before but for :closed-as, those quiet marks, the failure marks a submitted or queued step takes off the :at of a :landing-refusals row, the mark an ejection older than a recorded add would have left and a unit's :landing-added — each of which reads times and PRs only off index rows this change's appends write —, inbox ids included."
  {:evidence "test" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})

(Claim stall-needs-you-as-error
  "of reads a workstream as :stalled when nido owes its next move and nothing will make it: the core holds it, with the recipe activated on it or an open unit of it nobody holds; the move is an agent's or the machine's; the core does nothing — a unit's running rebase is a Job of it like any other, so it reads as :working — and is owed nothing, nothing is underway (a merge waiting its turn included), no pause stands and no failure only the person clears stands; and its observation's :waits-on names no deliberate wait. A stalled answer has :needs-you, :needs :system-error and :owed-by :person, and needs-categories stays :ask, :landing and :system-error."
  {:evidence "test" :owner canvas.coordinator.reading.activity/reading-activity :reads [of canvas.coordinator.reading.activity/Observation] :kind "guarantee" :source "judged"})

(Claim stall-needs-you-as-error-four-waits
  "observation sets an observation's :waits-on for six waits only, each a move something other than the idle core makes: :watch for a workstream the core holds with an open watch [watched-is-not-stalled], whose lapse or fire moves it, named by the why of the one that lapses soonest; :landing-under-way for a slice at :slice-landing, whose merge or landing failure moves it, or a change the landing queue moves on by itself, as its caller answers from landing/moves-on?; :drain-pass for a slice at :slice-autonomous — a cleared slice nido may land, slice-unlandable admitting it — or a drain at :drain-closing — an exhausted autonomous drain whose exit holds and that owes no graduation, the only drain record-drain's drain-position places there — which nido's drain pass (lane-drain's advance!) moves; :person-act for a row on an intake band (:incoming, :triage or :ready), where the board offers the person the Promote or Apply that moves it; and :open-slice for a drain while its caller answers that a slice of it is open [stall-needs-you-as-error-four-waits-open-slice], that slice read by the same rule; and :main-look for a drain whose waiting claim nobody has looked for on main yet, which the intake host does. A :landing-under-way or :drain-pass outranks an open watch, which outranks the rest."
  {:evidence "test" :owner board/observation :reads [board/observation] :kind "guarantee" :source "judged"})

(Claim stall-needs-you-as-error-four-waits-open-slice
  "coordinator-work answers the board's reading whether a slice of a drain is open: one the core has not closed and whose ledger holds no closure standing, or one that closed it only :between-phases."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim stalls-carded-without-rows
  "read-gates cards, for each project, every workstream the core holds whose observation view-activity's of answers :stalled, reading the core's held state and the work records its observation is built from rather than this process's held rows, so the Needs-you list and the tally read from read-gates include it in a process that holds no rows or has built none; the CLI list's 'waiting on a person' count stays the list-workstreams rows whose of-answer has :needs-you, which a stall now has."
  {:evidence "test" :owner coordinator-work :reads [canvas.coordinator.work/read-gates canvas.coordinator.work/list-workstreams] :kind "guarantee" :source "judged"})

(Claim stall-card-wakes
  "A stalled workstream's Needs you card offers Wake, which takes no words, and resolve-gate! answers a Wake on that card with one :wake-conductor command."
  {:evidence "test" :owner coordinator-work :reads [resolve-gate! canvas.coordinator.work/read-gates] :kind "guarantee" :source "judged"})

(Claim stall-card-wakes-core-admits
  "An admitted :wake-conductor command's event puts a :woken item, one of person-input-kinds, in the conductor's inbox; the command is refused on a closed workstream, a stopped conductor (its stop ask is how that one is woken) and a conductor turn already running or resolved."
  {:evidence "test" :owner canvas.core.domain/decide :reads [canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim conductor-hears-what-woke-it
  "The conductor's brief describes a blocker-answer item as the person's answer at that ledger seq, to read and act on, and a :woken item as the person waking a stalled workstream with nothing running or owed. Neither is rendered as its raw kind."
  {:evidence "test" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})
