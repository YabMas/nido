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
                 :lease-grace-ms minute-ms         ; a machine lease outlives its last sync by
                 :lease-cover-ms (* 30 second-ms)} ; how often a held lease's members are covered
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
   ;; The read model (`nido.core.read`).
   :read        {:tail-ms 20                       ; how often it looks for new transactions
                 :wait-ms (* 10 second-ms)         ; a read naming a position waits this long for it
                 :stuck-after 500}                 ; failed folds running before it exits to be restarted
   ;; The reaper (`nido.core.reconcile`).
   :reaper      {:resync-ms      minute-ms         ; a pass at least this often with nothing heard
                 :retry-ms       (* 2 second-ms)   ; an unanswered command sent again
                 :start-grace-ms minute-ms}        ; a launcher not seen yet is not reaped before
   ;; Turns (`nido.core.turn`).
   :turn        {:default-deadline-ms (* 2 hour-ms) ; start-to-close when a spec names none
                 :settle-ms           (* 2 minute-ms) ; at rest this long at a final answer, ended
                 :check-ms            (* 15 second-ms)}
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
