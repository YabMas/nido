(ns nido.core.policy
  "Every retry, backoff, cap, grace, lease and concurrency bound the core's rules and loops use, in
   one table. A rule or a loop reads its bound from here and states none of its own; a loop's start
   option of the same name overrides it (a test's shorter clock, an operator's override), never a
   literal in the loop.

   A duration is in milliseconds, a count is a plain integer. A backoff is
   {:base-ms :max-ms :max-doublings}: `base-ms` before the first retry, doubling with each further
   one at most `max-doublings` times, and never longer than `max-ms` (`backoff-ms`).")

(def ^:private second-ms 1000)
(def ^:private minute-ms (* 60 second-ms))
(def ^:private hour-ms (* 60 minute-ms))
(def ^:private day-ms (* 24 hour-ms))

(def ^{:malli/schema [:map-of :keyword :map]} table
  "The policy table, by the part of the core it bounds."
  {;; A workstream's watches (`nido.core.domain` :set-watch, :fire-watch).
   :watch       {:max-open         8               ; open watches one workstream may hold
                 :default-lapse-ms day-ms          ; when its setter names no lapse
                 :max-lapse-ms     (* 7 day-ms)}   ; the longest a watch may wait
   ;; A workstream's conductor (`nido.core.domain`, `nido.core.buffer`).
   :conductor   {:max-failures      3              ; consecutive failed jobs that raise the stop ask
                 :wake-cap          4              ; conductor jobs hearing no person's input at once
                 :withheld-retry-ms (* 30 second-ms) ; wakes decided again after one was withheld
                 ;; after its nth consecutive exhausted job: the host's limit is shared, so waking
                 ;; at once only adds to what exhausted it
                 :exhaustion-backoff {:base-ms (* 30 second-ms) :max-ms (* 15 minute-ms)
                                      :max-doublings 10}}
   ;; The machine's gate (`nido.core.buffer` dispatch).
   :machine     {:gate-retry-ms  (* 5 second-ms)   ; asked again while a Job waits on memory or CPU
                 :lease-grace-ms minute-ms}        ; a machine lease outlives its last sync by
   ;; Session provisioning (`nido.core.provision`).
   :provision   {:verb-timeout-ms (* 20 minute-ms)  ; a cold up clones a database and boots a JVM
                 ;; a stop or destroy that failed is made again after this, and given up on at
                 ;; the cap; a failed up is the conductor's to retry, never control's
                 :backoff      {:base-ms (* 30 second-ms) :max-ms (* 15 minute-ms) :max-doublings 10}
                 :max-attempts 8
                 ;; a unit skipped while another attempt at it was made is looked at again after
                 :in-flight-recheck-ms (* 5 second-ms)}
   ;; Review claims' leases, control's (`nido.core.reconcile/lapse-claims!`).
   :claim       {:lapse-grace-ms (* 30 second-ms)  ; a lease is lapsed this long after it passed
                 :check-ms       (* 10 second-ms)} ; how often the leases are looked over
   ;; Which sessions are up (`nido.core.domain/presence-owed`), their heartbeats looked over.
   :presence    {:look-ms (* 5 second-ms)           ; how often
                 :read-ms (* 10 second-ms)          ; reading them all takes no longer, or that look decides nothing
                 ;; a container still beating this long after its session was taken down was not
                 ;; stopped: a stop waits 30 s in the container and gives up at 120
                 :stop-ms (* 150 second-ms)}
   ;; The read socket (`nido.core.read`).
   :read        {:wait-ms (* 10 second-ms)         ; a read naming a position waits this long for it
                 :concurrent 8}                    ; reads answered at once; the rest wait their turn
   ;; The reaper (`nido.core.reconcile`).
   :reaper      {:resync-ms      minute-ms         ; a pass at least this often with nothing heard
                 :retry-ms       (* 2 second-ms)   ; an unanswered command sent again
                 :start-grace-ms minute-ms}        ; a launcher not seen yet is not reaped before
   ;; Turns (`nido.core.turn`).
   :turn        {:default-deadline-ms (* 2 hour-ms) ; start-to-close when a spec names none
                 :settle-ms           (* 2 minute-ms) ; at rest this long at a final answer, ended
                 :check-ms            (* 15 second-ms)}
   ;; The core's own rebases onto a moved main (`nido.core.rebase`).
   :rebase      {:max-failures 6                   ; in a row onto one main, before an agent takes it over
                 :backoff {:base-ms minute-ms :max-ms (* 30 minute-ms) :max-doublings 10}
                 ;; a session somebody is in is looked at again after
                 :occupied-recheck-ms (* 5 minute-ms)
                 :held-told-ms (* 60 minute-ms)   ; not brought on for this long, whatever the reason: the row says so
                 :budget-ms (* 30 minute-ms)}      ; one try: a fetch, a rebase and, at worst, its undo
   ;; The landing queue (`nido.core.landing`).
   :landing     {:max-preparing     3               ; changes prepared at once, outside the lane
                 :max-interruptions 5               ; in a row, before the person is asked; an owed upgrade's tries too
                 :backoff           {:base-ms minute-ms :max-ms (* 30 minute-ms) :max-doublings 10} ; and its waits
                 :upgrade-after-ms  (* 45 minute-ms) ; a full upgrade waits no longer for a busy queue
                 :readings-budget-ms (* 45 minute-ms) ; one making of what a release's readings go on from
                 :upgrade-check-ms  (* 20 second-ms) ; how often the reconciler asks whether one is due
                 :upgrade-retry-ms  (* 10 minute-ms) ; before a run that only settles a push runs again for it
                 :settle-after-ms   (* 2 minute-ms) ; a hand landing's push unanswered this long has main read for it
                 :budget-ms         (* 90 minute-ms) ; one landing's time in the lane
                 :prepare-budget-ms (* 4 hour-ms) ; one preparation, its review and its judges included
                 :upgrade-budget-ms (* 2 hour-ms)} ; a release built and served, and the 100 minutes it is followed for
   ;; The readings' engine (`nido.core.derivation`).
   :derivation  {:batch     500                    ; positions stepped between two looks at the heap
                 ;; what was stepped is in the store after this many positions of a long fold, or
                 ;; this long: most of a fold's time is its flushes
                 :flush-positions 5000
                 :flush-ms  minute-ms
                 :guard-ms  (* 5 second-ms)        ; halted for memory, the heap is looked at this often
                 :status-ms (* 15 second-ms)       ; its status is written at most this often
                 :times-ms  (* 10 minute-ms)       ; the times it tells are of the last one or two of these
                 :retry     {:base-ms (* 30 second-ms) :max-ms (* 30 minute-ms) :max-doublings 10}
                 ;; of the core's 4 GB: over soft, the coldest streams leave memory; over hard,
                 ;; everything derived does, until a collection leaves less than soft
                 :soft-mb   1480
                 :hard-mb   2870
                 ;; parsed ledger entries held in memory, by their estimated size; the rest are read
                 ;; back from the disk
                 :parse-bytes (* 64 1024 1024)
                 ;; left free on the disk, which the log shares, by making a store beside the running one
                 :spare-bytes (* 2 1024 1024 1024)}
   ;; A client that follows what the core derives (`nido.core.follower`), its rows found not to be the
   ;; core's: how long before the whole is sent again, longer each time until none was for forget-ms.
   :follower    {:whole-again {:base-ms second-ms :max-ms minute-ms :max-doublings 6}
                 :forget-ms   (* 30 minute-ms)
                 ;; wholes in a row that did not arrive as sent, after which no other is asked for
                 :whole-tries 6
                 ;; a commit the core has not worked into its rows this long makes them no longer current
                 :behind-ms   (* 10 second-ms)}
   ;; The writer (`nido.core.writer`).
   :writer      {:max-batch 64}})                  ; commands decided in one batch

(defn ^{:malli/schema [:=> [:cat [:vector :keyword]] :any]} of
  "The bound at `path` in the table; a path the table does not hold throws, so a misspelt key
   never reads as no bound."
  [path]
  (let [v (get-in table path ::absent)]
    (when (= ::absent v) (throw (ex-info (str "no policy at " path) {:path path})))
    v))

(defn ^{:malli/schema [:=> [:cat [:map [:base-ms :int] [:max-ms :int] [:max-doublings :int]] :int]
                       :int]}
  backoff-ms
  "How long to wait before the next try after the `n`th consecutive failure under `backoff`."
  [{:keys [base-ms max-ms max-doublings]} n]
  (min max-ms (* base-ms (bit-shift-left 1 (min max-doublings (max 0 (dec n)))))))
