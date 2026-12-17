(ns canvas.requirements.admission
  "The admission AREA's standing requirements, the beliefs about the host they rest on, the
   decisions that shaped the gate, and the arguments that carry the requirements down to
   platform-admission — the admission pilot of fukan's doc/STACK.md §9, step 3.

     intent   HeavyStart          Host               Person
                 ▲ admission-brings-about-heavy-starts (formal)
     design   platform-admission, and the guarantees canvas.claims.admission and
              canvas.claims.host-admission state

   Unlike a workstream's intent, these stand for as long as the area does, so they live in the
   canvas rather than in a workstream's record. The world elements are fukan's `Grouping`, the
   least vocabulary that holds a requirement or an assumption: nothing about them is ours to say
   beyond that they are there."
  (:require [fukan.common.vocab.grouping :refer [Grouping]]
            [fukan.fabric.claim :refer [Requirement Assumption]]
            [fukan.fabric.realizes :refer [Realizes Obligation]]
            [fukan.fabric.justification :refer [Justification]]
            [fukan.fabric.decision :refer [Decision Declined]]
            [canvas.claims.admission :as a]
            [canvas.claims.host-admission :as ha]
            [canvas.platform.admission :as admission]))

;; ── the world: what the requirements and assumptions are about ───────────────

(Grouping HeavyStart
  "A start of memory-heavy work on the machine: an agent run, a session's services or JVM, a fukan
   reading, a test run.")

(Grouping Host
  "The machine the work runs on, and its kernel: given, never made by nido.")

(Grouping Person
  "The person whose machine it is, and who waits on the work.")

;; ── requirements: what must come to hold, owed to the person ─────────────────

(Requirement heavy-work-is-safe-and-fair
  "Memory-heavy work starts only when the machine can take it, as far as the machine can be read,
   never by destroying running work, and waits in a known order."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "reliability"
   :fit "Over a week of normal use the throughput reading counts no kernel OOM kill of an allocation the gate admitted on readings it could take, and no heavy start left waiting while what was ahead of it has been admitted."})

(Requirement starts-only-when-it-fits
  "A heavy start begins only when the machine can take it, as far as the machine can be read; one
   admitted without a reading says so."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "reliability"
   :fit "Every start the admission log records was admitted while memory pressure was at or below its threshold and the gate's estimate of free memory covered its request plus headroom, or, where a reading could not be taken, is logged as admitted unmeasured with the reading it lacked; and the throughput reading counts no admitted allocation killed by the kernel for memory over a week."})

(Requirement room-never-destroys-work
  "Making room for a heavy start never destroys running work."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "reliability"
   :fit "No running process is stopped, signalled or throttled to admit another start; the only work admission ends is an allocation's helpers past that allocation's own declared cap."})

(Requirement no-start-around-the-gate
  "No heavy start gets around the gate."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "reliability"
   :fit "Over a week the census counts no unadmitted process of a named kind but session-preview's dashboard, which decision preview-exempt exempts, and every operation that reaches the process-starting primitive is declared a launcher or a tool call."})

(Requirement waiting-is-ordered
  "Waiting starts are admitted in a known order."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "functional-suitability"
   :fit "No waiter is admitted while one ahead of it — nested, then by class, then by arrival — still waits, and every waiter is admitted once everything ahead of it has been."})

(Requirement waiting-is-not-work
  "Waiting for admission is never charged as work or shown as working."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "functional-suitability"
   :fit "A start held longer than its deadline still runs its full deadline once admitted, and while it waits its run reads as waiting for memory, never working."})

(Requirement restarts-lose-no-decision
  "Restarting or killing any nido process loses no admission of work that started, and admits
   nothing twice."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "must"
   :characteristic "reliability"
   :fit "After the core, the intake host or a waiting process is stopped, killed or restarted, every start whose process began is admitted exactly as long as its cgroup (on macOS, its wrapper) has a process, none is admitted twice, and an admission whose process never began is withdrawn with the process that took it and asked again."})

(Requirement the-gate-is-visible
  "The person can see what the gate does and why."
  {:owner HeavyStart :reads [HeavyStart] :source "judged" :stakeholder Person :priority "should"
   :characteristic "interaction-capability"
   :fit "The Machine page shows the gate's status, the readings it could not take and the idle sessions it offers to stop; the queues list the waiters in the order they will be admitted, each with its class; bb nido:throughput :day reports what the gate admitted and what ran around it."})

(Justification refine-safe-and-fair
  "Heavy work starts only when the machine can take it, destroys nothing to make room and waits in
   order, since a start begins only when it fits, making room destroys nothing, nothing gets
   around the gate, waiting is ordered and not charged as work, and a restart loses no admission
   of work that started."
  {:owner HeavyStart :form "refinement" :target heavy-work-is-safe-and-fair
   :premises [starts-only-when-it-fits room-never-destroys-work no-start-around-the-gate
              waiting-is-ordered waiting-is-not-work restarts-lose-no-decision]})

;; ── assumptions: beliefs about the host, accepted and watched ────────────────

(Assumption memavailable-estimates-room
  "MemAvailable, less what admitted allocations still owe, is a good enough estimate of the
   memory a start may use."
  {:owner Host :reads [Host] :source "judged" :criticality "high"
   :watch "Metrology's host series against the admitted starts, and the throughput reading's allocations killed by the kernel while the gate's estimate said they fit."})

(Assumption pressure-rises-first
  "Memory pressure — PSI memory some avg10 on Linux, the memorystatus level on macOS — rises
   before memory runs out."
  {:owner Host :reads [Host] :source "judged" :criticality "high"
   :watch "A kernel OOM kill the throughput reading counts while the pressure reading stood at or below its threshold."})

(Assumption peak-predicts-peak
  "A kind's measured peak in the cost table predicts its next peak."
  {:owner Host :reads [Host] :source "judged" :criticality "medium"
   :watch "Allocations whose memory exceeded their kind's request, from the throughput reading."})

;; ── the link: platform-admission is how heavy starts come about ──────────────

(Realizes admission-brings-about-heavy-starts
  "platform-admission is how a heavy start comes about: it answers for each of the area's
   requirements but the whole, which is refined, and the gate's visibility, which the views
   answer for."
  {:lower admission/platform-admission :upper HeavyStart :formal true
   :cancels [heavy-work-is-safe-and-fair the-gate-is-visible]})

(Justification fulfil-starts-only-when-it-fits
  "A start admitted only under the pressure threshold and when the estimate covers its kind's
   request plus headroom, decided under one lock from what the kernel says is held, begins only
   when it fits — given that MemAvailable estimates room, pressure rises first and a kind's peak
   predicts its next."
  {:owner admission/platform-admission :form "fulfilment"
   :target (Obligation {:link admission-brings-about-heavy-starts :claim starts-only-when-it-fits})
   :premises [ha/admit-on-observed-headroom ha/request-is-the-kinds-peak a/unreadable-admits-and-says-so
              ha/held-is-read-off-the-kernel ha/one-decision-lock
              memavailable-estimates-room pressure-rises-first peak-predicts-peak]})

(Justification fulfil-room-never-destroys-work
  "Admission never stops, signals or throttles running work and only pauses new starts under
   pressure, so making room destroys nothing — given that what it reads is a fair picture of
   room and pressure rises before memory runs out."
  {:owner admission/platform-admission :form "fulfilment"
   :target (Obligation {:link admission-brings-about-heavy-starts :claim room-never-destroys-work})
   :premises [ha/never-kills-to-make-room a/pressure-pauses-never-kills
              memavailable-estimates-room pressure-rises-first]})

(Justification fulfil-no-start-around-the-gate
  "Every launcher reaches the one host-wide gate, at the process's entry or from inside an
   allocation, and what runs around it is counted, so no heavy start gets around it."
  {:owner admission/platform-admission :form "fulfilment"
   :target (Obligation {:link admission-brings-about-heavy-starts :claim no-start-around-the-gate})
   :premises [ha/bypass-is-closed a/admission-is-host-wide ha/admission-at-process-entry
              ha/nested-work-runs-on-its-allocation ha/bypass-is-closed-unadmitted-reading]})

(Justification fulfil-waiting-is-ordered
  "Waiters go nested first, then by class, then by arrival, and none passes one ahead of it, so
   waiting is ordered."
  {:owner admission/platform-admission :form "fulfilment"
   :target (Obligation {:link admission-brings-about-heavy-starts :claim waiting-is-ordered})
   :premises [ha/order-is-class-then-arrival]})

(Justification fulfil-waiting-is-not-work
  "A wrapper makes its admission visible the moment it happens, so a deadline armed over the
   start counts from there and not from its wait."
  {:owner admission/platform-admission :form "fulfilment"
   :target (Obligation {:link admission-brings-about-heavy-starts :claim waiting-is-not-work})
   :premises [ha/waiting-spends-no-wall-clock]})

(Justification fulfil-restarts-lose-no-decision
  "What a start holds is read off the kernel and its description is parsed in one place, so no
   process's restart has a decision of its own to lose."
  {:owner admission/platform-admission :form "fulfilment"
   :target (Obligation {:link admission-brings-about-heavy-starts :claim restarts-lose-no-decision})
   :premises [ha/held-is-read-off-the-kernel ha/one-description-parse]})

;; ── decisions: the choices that shaped the gate ──────────────────────────────

(Decision waiter-order
  "Waiting starts are admitted nested first, then by class, then by arrival."
  {:question "In what order are waiting starts admitted?"
   :chosen "nested, then class (:person, :unit, :background), then arrival"
   :declined [(Declined {:option "nested, then caller priority, then arrival"
                         :why "A priority each caller invents is not comparable across callers, and no caller set one; the host-admission recut (ws-20261203-c4f31e) replaced it with a class the launcher states."})
              (Declined {:option "backfill, as Slurm does"
                         :why "It needs run-time estimates nido does not have."})
              (Declined {:option "nested, then class, then arrival, with aging, so no waiter starves"
                         :why "Not weighed when the recut chose: strict class order lets a steady stream of :person starts hold a :background waiter back indefinitely. Owed: whether a waiter must be guaranteed admission."})]
   :criteria [waiting-is-ordered]
   :introduces [ha/order-is-class-then-arrival ha/order-is-class-then-arrival-core-stamps-class]})

(Decision unmeasured-request
  "A kind with no measured cost requests its allocation's memory cap."
  {:question "What does a kind with no measured cost request?"
   :chosen "its allocation's memory cap"
   :declined [(Declined {:option "a first-measurement mode"
                         :why "Not recorded when the recut chose; request-is-the-kinds-peak rules it out, defaulting the request from the limit as Kubernetes LimitRange does."})
              (Declined {:option "refusing the start"
                         :why "A new kind would never run until someone benched it."})]
   :criteria [starts-only-when-it-fits]
   :bets [peak-predicts-peak]
   :introduces [ha/request-is-the-kinds-peak]})

(Decision who-decides
  "Each waiting process decides its own admission under one host-wide lock, and the core's
   dispatcher decides for its Jobs."
  {:question "Who decides admission?"
   :chosen "each waiting process for itself under one host-wide lock, the core's dispatcher for its Jobs"
   :declined [(Declined {:option "a scheduler daemon"
                         :why "One more process whose stop or restart stalls or loses every decision; processes sharing one OS lock need none, as make's jobserver shows."})]
   :criteria [starts-only-when-it-fits restarts-lose-no-decision]
   :introduces [ha/one-decision-lock]})

(Decision preview-exempt
  "session-preview's dashboard takes no lease."
  {:question "Does session-preview's dashboard take a lease?"
   :chosen "no"
   :declined [(Declined {:option "yes, a session-start lease like any session's services"
                         :why "Not recorded when it was chosen; the claim only states the exemption. Owed: the reason, or the exemption reversed."})]
   :criteria [no-start-around-the-gate]
   :introduces [a/admission-is-host-wide-preview-exempt]})
