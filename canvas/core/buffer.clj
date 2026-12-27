(ns canvas.core.buffer
  "Self-spec: `nido.core.buffer`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.domain :as core-domain]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.landing :as core-landing]
            [fukan.common.typing.malli]))

(Module core-buffer
  "The workstream's one conductor, as the core runs it. Every outcome of any of
   its UnitOfWorks' Jobs, in any project, and every outside event that bears on them
   (a merge, a premise moved) comes to it, and it directs the arc: the
   UnitOfWork's next Job, a new unit proposed for the person to grant, or an
   operator ask, which binds the pending calls of the units' asks it raises or,
   where no unit's call is pending, its own Dispose Job's call. Each ask
   a UnitOfWork's Job raises that no hold on its unit has taken over, it
   answers, returns for further exploration, or raises in an operator ask, alone or consolidated
   with asks from sibling units, bound to their pending calls; it withdraws an operator
   ask whose premise changed, including by a sibling unit — one binding a Dispose
   Job's own call among them — which answers no call it binds. It runs
   asleep — woken per outcome or event — or resident, while a person chats
   with it.

   HIDES the policy that decides between them, so a unit's ask awaits the person only
   in an operator ask it raised."
  (Operation decisions
    "The keyed commands the rules issue for a workstream at a committed state, each admitted by the domain against the state the ones before it leave."
    {:signature [:=> [:catn [:opts :map] [:ws :string] [:state :map] [:pos :int]] [:sequential :map]]})
  (Operation machine-scope?
    "Whether a Request is of a machine-scope resource — the memory and the CPU every agent Job
     requests — held by the machine's gate rather than counted in the clutch."
    {:signature [:=> [:catn [:request :map]] :boolean]})
  (Operation brief
    "What a Dispose Job is told: its role, what it has not yet heard, and the workstream now —
     past a cleared design, what the recipe owes next, as the pipeline places it."
    {:signature [:=> [:catn [:ws :string] [:state :map] [:items [:sequential :map]] [:owed [:? [:maybe :map]]]] :string]}
    (Claim a-slices-conductor-is-told-its-recipe
      "The brief of a drain's slice whose recipe nobody stopped says what the pipeline places it to owe next, as any activated workstream's brief does, though its ledger holds no :activated entry: a QA plan citing its batch, a walk, what a walk found, findings, the review of its batch. At its landing it is told to land under the grant that stands, and never while its QA is owed or failed, or findings or a question are open on it."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim what-a-review-leaves-the-person-reaches-them
      "Where a workstream, a drain's slice among them, owes its implementation review again and the review that judges its change as it stands ended owing the person alone, whatever :merge grant the core holds, the brief names the assumptions that review left and directs them put to the person in an ask, each quoted with a way to accept and to reject it, an acceptance recorded only on their word, and the review run only after they answered. It directs neither the conductor nor a unit to settle them, no review before the answer, and no landing."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-landing-held-over-a-settled-ticket-is-told
      "Where a person settled a workstream's ticket in Notion while the core holds its :merge grant, brief says what is owed as the owed answer's :beneath gives it, the place its own records leave it — what has not settled, then the landing under that grant — and never that nothing is owed; and that the board shows the person nothing owed there, so what is theirs is asked of them."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-slices-failed-landing-is-cleared-under-its-grant
      "While the core holds a :merge grant on a drain's slice whose landing failed under it, and nothing else on the slice is owed first, the brief of the slice's conductor directs the unit to clear what the refusal named and to land nothing, whether or not the drain's coordinator has cleared the slice. Where the landing queue sent the slice's change back, its landing still under way, the brief says to clear what the refusal named first and then to land."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation drain-brief-reader
    "A drain's coordinator brief, asked of nido's own drain brief verb: the brief is lane-drain's,
     which the core may not require. Nil when the verb gives none, which withholds the drain's wake."
    {:signature [:=> [:catn [:opts :map]] fn?]})
  (Operation owed-reader
    "What the recipe owes a workstream, asked of nido's own owed verb: the pipeline that places it
     is not the core's to require."
    {:signature [:=> [:catn [:opts :map]] fn?]})
  (Operation read-back
    "What a conductor's read tool answers from a read: the workstream as its conductor reads it,
     or one job by id, served whole."
    {:signature [:=> [:catn [:tool :string] [:args :map] [:r :map]] :any]})
  (Operation call-tool
    "Run one conductor tool for a Dispose Job; answers what the agent reads back. Each is a core
     command or a read of core state, through core-api, but send_back, which runs nido's send-back
     verb as a subprocess and is the one conductor tool that reaches the ledger."
    {:signature [:=> [:catn [:conn :any] [:ws :string] [:job :string] [:tool :string] [:args :map] [:opts [:? :map]]] :string]})
  (Operation send-back-argv
    "The argv send_back runs: nido's send-back verb in the nido checkout, for one workstream, with
     the person's words and the asks it withdraws."
    {:signature [:=> [:catn [:opts :map] [:ws :string] [:args :map]] [:vector :string]]})
  (Operation respond
    "The MCP response to one message, for the conductor tools of one Dispose Job."
    {:signature [:=> [:catn [:ctx :map] [:msg :map]] [:maybe :map]]})
  (Operation mcp-server
    "The conductor tools as an MCP server entry an executor hands its agent."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation conductor-spec-fn
    "The spec of a Dispose Job as the daemon runs it: the brief, in the workstream's directory, with its tools. A drain's Dispose Job is told its coordinator brief, read through the injected brief reader, in place of the generic role and the Rules for conducting units, keeping the Rules on asking the person and on chat; with no brief the spec is nil and the wake is withheld."
    {:signature [:=> [:catn [:opts :map]] fn?]})
  (Operation start
    "Start applying the rules to committed changes."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation changed!
    "Hand the rules a commit's changes without blocking."
    {:signature [:=> [:catn [:buffer :map] [:changes [:sequential :map]]] :nil]})
  (Operation stop!
    "Stop applying the rules."
    {:signature [:=> [:catn [:buffer :map]] :nil]})
  (Operation person-input?
    "Whether a state's inbox holds a person's input."
    {:signature [:=> [:catn [:state :map]] :boolean]})
  (Operation background-running
    "How many of a state's Dispose Jobs run hearing no person's input."
    {:signature [:=> [:catn [:state :map]] :int]})
  (Operation wake-owed?
    "Whether a state owes its conductor a wake: its inbox holds an item an undone dismissal did not quiet, it is not closed, no
     Dispose Job runs or waits to resume, and it is not stopped."
    {:signature [:=> [:catn [:state :map] [:max-failures :int]] :boolean]})
  (Operation queues
    "The catalogue as the dispatcher counts it over the committed states of streams, at a time: one
     entry per resource a Job holds or waits on — its capacity and what is held of it where the core
     counts it, its holders (a running Job's Requests, a unit holding its limits' resource, a stream
     holding an exclusive) and its waiters in the one order the dispatcher considers them, oldest
     opened first. Memory and CPU are marked machine-scope: the machine's gate counts them, and a
     CPU holder or waiter carries the centicores its Job requests. A read; it decides nothing."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int]] [:vector :map]]})
  (Operation wakes
    "The conductor wakes to issue across every workstream: a wake for a person's input at once, the
     rest only while fewer than the wake cap of background Dispose Jobs run, in the order they
     became owed. Nothing runs while idle."
    {:signature [:=> [:catn [:opts :map] [:states [:map-of :string :map]] [:owed-order [:sequential :string]]]
                 [:sequential :map]]})
  (Operation landings
    "The commands the landing queue owes across every workstream: the Job of each step core-landing
     says is due, run on the command executor."
    {:signature [:=> [:catn [:opts :map] [:states [:map-of :string :map]]] [:sequential :map]]
     :delegates [core-landing/owed]})
  (Operation rebases
    "The commands opening the core's own rebases across every workstream: one Job on the command
     executor for each unit core-domain says is due one."
    {:signature [:=> [:catn [:opts :map] [:states [:map-of :string :map]]] [:sequential :map]]
     :delegates [core-domain/core-rebases-due]})
  (Operation next-retry-in
    "Milliseconds until the earliest conductor backoff among the states ends, or nil when none is
     pending: a backoff ends with no commit to say so, so the rules wait no longer than this and
     then decide the wakes again. A workstream backing off is woken by nothing, a person's input
     included."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int]] [:maybe :int]]}))
