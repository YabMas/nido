(ns canvas.claims.watches
  "The claims the watches design commits nido to: a generic way for anything that ends a turn
   waiting on something to say \"wake me when X\", held by the core, fired by one command whoever
   decided X, heard by the conductor, and read on the board as a deliberate wait.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :refer [boot-intake event-watches!]]
            [canvas.coordinator.source.core :refer [source-registry]]
            [canvas.coordinator.reading.activity :refer [of]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.buffer :refer [core-buffer call-tool brief]]
            [canvas.core.domain :refer [core-domain Watch watch-fires watch-next-due]]
            [canvas.core.writer :refer [core-writer]]
            [canvas.tasks.nido-workstream :refer [nido-workstream watch*]]))

(Claim watch-is-core-state
  "A workstream's open watches are part of its core state, each a Watch numbered by the fold; one is added only by :set-watch (or by a command whose events include :watch-set) and removed only by firing, by :withdraw-watch, by a :set-watch that takes over the open readiness watch on the same unit's session ([conductor-watch-replaces-core-watch]), or by the workstream closing. A workstream holds at most eight open watches; a ninth is refused."
  {:evidence "round" :owner core-domain :reads [core-domain Watch] :kind "guarantee" :source "judged"})

(Claim condition-parsed-at-set
  "The domain holds one registry of watch kinds, each naming whether the core decides it (over a workstream's state and the time) or an observer attests it, and :set-watch refuses a condition whose kind the registry lacks or whose fields do not parse; nothing downstream re-checks a condition's shape. Seed kinds: :review-claim-free, :session (a unit's session in a named status), :entry (a ledger entry of a kind after a seq), :time (a moment) — each optionally naming another workstream — and :event (an admitted event of a named running source passing a filter), attested by the intake host. An :event condition names its source by the opaque id nido already gives a configured source instance, never by a source config, so the core parses no plugin's config ([event-names-running-source])."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})

(Claim every-watch-lapses
  "Every watch carries a lapse, defaulting to 24 hours after it is set and refused beyond seven days; no watch outlives its lapse: by then it has fired, as :fired where the condition it names is one the core decides and holds then, else as :lapsed, so its waiter is woken whether or not X happened — but on a workstream that closed first, whose watches end unheard with it."
  {:evidence "round" :owner core-domain :reads [core-domain Watch] :kind "guarantee" :source "judged"})

(Claim one-fire-command
  "A watch ends with delivery only through :fire-watch, whoever decided it. For a condition the core decides over the watching workstream's own state or the time, and for a lapse, decide refuses :fire-watch unless watch-fires holds at the writer's :now; for any other condition decide refuses it unless the watch is open and the command names the observer its kind names, and it carries what was observed."
  {:evidence "round" :owner core-domain :reads [core-domain watch-fires] :kind "guarantee" :source "judged"})

(Claim fire-is-heard
  ":watch-fired removes the watch and puts exactly one :watch-fired item in the conductor's inbox, naming the watch, its why, and what was observed or that it lapsed; it is not a person's input, so its wake is under the cap."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/evolve Watch] :kind "guarantee" :source "judged"})

(Claim fire-is-heard-in-the-brief
  "The brief renders a :watch-fired item in its words — the watch, its why, and what was observed or that it lapsed — never as its raw kind."
  {:evidence "round" :owner brief :reads [brief] :kind "guarantee" :source "judged"})

(Claim buffer-fires-core-watches
  "The buffer issues a :fire-watch for every open watch that core-domain's watch-fires says fires over committed state at now, keyed by the observation the attempt was made over — the workstream, the watch's number, whether it fires or lapses, the committed position of each workstream it read, and for a fire the time decides the moment it fell due — as its other rules key by committed position, so a refusal the writer committed under one attempt's key is never replayed for a later observation, while :watch-fired removing the watch keeps its retirement once-only; it does so each time the writer hands over what it committed — for each workstream a batch of commands changed, its state after the last of them — the batch that set the watch included, so a watch set while X still holds at that batch's end fires at once. A watch waits for X to hold, not for X to have happened: an entry or a moment, once there, stays, but a review claim let go and taken again, or a session's status come and gone, within one batch fires nothing, and the watch stays open until X holds at a later look or, at the latest, it lapses, by default 24 hours after it was set ([every-watch-lapses]). For a condition the core decides over another workstream's state it attests what it read there; between commits it looks again as soon as the moment watch-next-due names over every workstream's committed state has passed, or earlier where the exhaustion backoff ends sooner."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim intake-fires-event-watches
  "For each event a source the intake host runs from configuration delivers, after an open :event watch naming that source was set, that the watch's filter accepts, the intake host submits :fire-watch carrying the event; a watch starts no source."
  {:evidence "round" :owner event-watches! :reads [event-watches!] :kind "guarantee" :source "judged"})

(Claim intake-fires-event-watches-same-command
  "An external arrival and a core event retire a watch by the same command, :fire-watch, and a new external condition is a source configured as any other plus an :event watch, needing no change to the core."
  {:evidence "round" :owner boot-intake :reads [event-watches! boot-intake] :kind "guarantee" :source "judged"})

(Claim conductor-can-watch
  "The conductor's tools include watch (a condition, a why and an optional lapse, sent as :set-watch) and unwatch (:withdraw-watch). The brief tells the conductor that a turn which ends waiting on anything ends by setting a watch on it, never by saying it will check again, and, where a run holds the workstream, to watch the review claim being free instead of looking again later."
  {:evidence "round" :owner core-buffer :reads [call-tool brief] :kind "guarantee" :source "judged"})

(Claim verb-sets-watch
  "A nido verb sets, lists and withdraws watches on the workstream resolved from cwd or named, through the same core commands the conductor's tools send, so a unit's process or a person sets a watch as the conductor does."
  {:evidence "round" :owner nido-workstream :reads [watch* nido-workstream] :kind "guarantee" :source "judged"})

(Claim retry-sets-watch
  "A :retry-provision of a session its unit wants up yields, with the retry, a watch set by the core on that unit's session being ready — unless a readiness watch on that session is already open, whoever set it, in which case it sets none and the open one stays ([conductor-watch-replaces-core-watch]), and unless the workstream is closed between phases, where it sets none, since a closed workstream holds no watch and its conductor is woken by nothing — so, on an open workstream, whoever retried it, the session coming up puts one item in the conductor's inbox: the firing of the readiness watch open on it, and no :unit-ready item of its own while one is. What else the inbox held then is other news, and may be heard in a wake of its own; a session's failure is already heard as :session-failed. A retry of a failed stop or destroy brings nothing up, so it sets no watch. A :retry-provision whose watch would be a ninth is refused, as any ninth watch is ([watch-is-core-state])."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})

(Claim watched-is-not-stalled
  "An unsettled workstream the core holds with an open watch has :waits-on :watch and :watching the why of its soonest-lapsing watch — unless its landing is under way, a slice's or a change the landing queue moves on, or nido's drain pass moves it, a slice or a drain that is closing, which is then the wait it names — and so is never stalled; a stall is then a workstream with no watch, nothing running and nothing owed."
  {:evidence "round" :owner canvas.coordinator.reading.activity/reading-activity :reads [of canvas.coordinator.reading.activity/Activity] :kind "guarantee" :source "judged"})

(Claim conductor-watch-replaces-core-watch
  "A workstream holds at most one open watch waiting for any one unit's session to be ready, its own unit's or another workstream's, whoever set it; two workstreams may each hold one, each waking its own conductor. A :set-watch from anyone other than the core waiting for a unit's session to be ready, when the workstream already holds an open readiness watch on that session, removes the open one and adds the new one in the same events, so the session coming up puts one item in the conductor's inbox, the firing of that watch, in the newest setter's words, in one slot of the eight; the core's own retry defers to an open one ([retry-sets-watch]). A :session watch on any other status of that session neither removes the readiness watch nor is removed by it."
  {:evidence "round" :owner core-domain :reads [core-domain Watch] :kind "guarantee" :source "judged"})

(Claim withdraw-is-silent
  ":withdraw-watch, whoever sends it — the conductor's unwatch, the verb, or a person's control on the dashboard — removes the watch and puts nothing in the conductor's inbox, so a withdrawal starts no conductor turn; the workstream is then read by the watches it still holds, or by [watched-is-not-stalled]'s stall reading when it holds none."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/evolve Watch] :kind "guarantee" :source "judged"})

(Claim event-names-running-source
  "The core holds the running source-instance ids as its own state outside every workstream, and decide refuses an :event watch whose source id is not in the set stamped onto its :set-watch; a source id is opaque to the core, which parses no source config and never reaches the source registry, and an :event watch starts no source: if the source it names stops, the watch waits until it fires or lapses ([every-watch-lapses])."
  {:evidence "round" :owner core-domain :reads [canvas.core.domain/decide Watch] :kind "guarantee" :source "judged"})

(Claim event-names-running-source-stamped
  "The writer stamps the core's running-source set onto each :set-watch as it stamps :now."
  {:evidence "round" :owner core-writer :reads [canvas.core.writer/submit! core-writer] :kind "guarantee" :source "judged"})

(Claim event-names-running-source-recorded
  "The intake host records in the core, by a command, the ids of the source instances it runs from configuration whenever that set changes."
  {:evidence "round" :owner boot-intake :reads [canvas.boot.intake/run! canvas.boot.intake/sources-for] :kind "guarantee" :source "judged"})
