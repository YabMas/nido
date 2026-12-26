(ns nido.core.writer
  "The single writer. One platform thread takes commands from one queue in bounded batches,
   decides each against committed state and commits it — one store transaction per command, so
   the next is decided on what the store folds the commit to — answers each caller once its commit
   is durable, and hands what the batch changed to `:publish`. Nothing else writes the store.

   Order. A command marked `:input?` (a person's input on a surface) is taken ahead of every
   background command still queued; within a class, commands are taken in arrival order. A
   batch holds at most `:max-batch` commands, so input waits on at most the batch in progress
   and earlier input.

   Keys. Every command carries the key its sender chose. A key already committed is answered
   with the outcome committed under it and is not decided again; a key repeated within one batch
   is decided once. A refusal is an outcome too, committed under its key with no events. One key is
   not its sender's to choose: an Attempt's end reported with its meter is taken only under that
   Attempt's own key (`job/stray-meter?`), so no Attempt is metered twice.

   Failure. A command whose decision or commit throws is answered {:error ...}, nothing is
   recorded under its key, so its sender may resend it, and the batch goes on.

   Time. Every command is decided with :now set to the writer's own clock at the moment it is
   decided, whatever its sender put there: a command that judges a lease (a review claim's take or
   renewal) is judged at the time it is decided, not the time it was sent,
   so one that waited in the queue past a lease's end cannot revive it. A command on a
   Session's stream is given a time later than that of every earlier one on any Session's stream,
   across a restart too (`latest-session-time`), so times committed on different Sessions' streams
   say which came first. Any other may be given the time of the command before it. None is given a
   time before the last one given, nor before what the Sessions held when the writer started, also
   where the system's clock is set back (`ticking`). What control keeps is
   stamped on the commands that read it (`stamped`): a `:set-watch` is decided with the ids of the
   source instances the intake host last recorded running, so a watch on an event names only a
   source running when it was set, and a `:lapse-review-claim` with the claim's lease as control
   holds it then, so a lapse a renewal overtook is refused.

   Idle, the thread blocks on the queue and executes nothing."
  (:require [nido.core.domain :as d]
            [nido.core.job :as job]
            [nido.core.latency :as latency]
            [nido.core.policy :as policy]
            [nido.core.store :as store])
  (:import [java.util.concurrent PriorityBlockingQueue]
           [java.util.concurrent.atomic AtomicLong]))

(def ^:private stop-class
  "Orders the stop request ahead of everything still queued."
  -1)

(defn- queue-order [a b]
  (let [c (compare (:class a) (:class b))]
    (if (zero? c) (compare (:seq a) (:seq b)) c)))

(defn- malformed
  "Why `envelope` cannot be decided at all, or nil."
  [{:keys [key ws command]}]
  (cond
    (not (and (string? key) (seq key)))     :key-missing
    (not (and (string? ws) (seq ws)))       :workstream-missing
    (not (keyword? (:command command)))     :command-missing
    (job/stray-meter? ws key command)       :meter-under-another-key))

;; ── deciding a batch ─────────────────────────────────────────────────────────

(defn- stamped
  "`command` as it is decided: with `:now` the writer's own clock, whatever its sender put there,
   `:stream` the key of the stream `ws` it is decided on (what an AccountingRow names its owner by),
   a `:set-watch` with `:running-sources`, the ids `sources-state` (the core's
   `d/sources-stream`) holds as running, and `:watcher`, the workstream `ws` it is for, and a
   `:lapse-review-claim` with `:lease`, control's lease of `ws`'s claim, and a command opening a
   Job with `:job-recorded?`, whether `ws` has an AccountingRow of a Job by its id — one settled and
   retired since — so an id is never used twice on a stream; a sender's own list, name, lease or
   word is never read."
  [command now sources-state lease ws recorded? position]
  (cond-> (assoc command :now now :stream ws)
    ;; a Land's place in the landing queue is the position its commit is about to take
    (= :give-grant (:command command))
    (assoc :position position)
    ;; a push's place in the order pushes reached main, whenever each landing is recorded
    (= :admit-push (:command command))
    (assoc :position position)
    ;; a Job's place in the order Jobs were opened, which two openings in one millisecond share
    ;; no clock to tell apart [lane-admits-in-arrival-order]
    (#{:open-job :start-job} (:command command))
    (assoc :position position)
    (#{:open-job :start-job} (:command command))
    (assoc :job-recorded? (boolean recorded?))
    (= :set-watch (:command command))
    (assoc :running-sources (vec (sort (:running-sources sources-state))) :watcher ws)
    (= :lapse-review-claim (:command command))
    (assoc :lease lease)))

(defn- latest-session-time
  "The latest time committed on any Session's stream of `store`, in epoch ms, 0 with none: of its
   downs, its chats' Enclosures, its conversations, its members, their coming up and going down
   and its service Jobs' opening — the times one Session's are told from another's by."
  [store]
  (transduce (comp (filter :session-stream)
                   (mapcat (fn [{:keys [down-at chat-enclosures chat-conversations members presence jobs]}]
                             (concat [down-at] (map :at chat-enclosures)
                                     (vals chat-conversations) (map :at (vals members)) (map :at (vals presence))
                                     (map #(get-in % [:machine :opened-at]) (vals jobs)))))
                   (filter int?))
             max 0 (vals (store/states store ""))))

(defn- ticking
  "A clock over the system's, in epoch ms, asked with whether the command is on a Session's stream
   and answering by `d/next-times`, from `floor` on. Only a Session's waits: asked for one within
   the millisecond of the last Session's, it waits that millisecond out, so it does not run ahead
   of the system's however fast it is asked, since what is stamped there is compared with times
   others wrote, a transcript's among them. Where the system's stands behind the last answer, as
   one set back does, a Session's is the millisecond after the last Session's, or the last answer
   where that is later. For one thread, the writer's."
  [floor]
  (let [times (volatile! {:any floor :session floor})]
    (fn [session?]
      (when (and session? (<= (System/currentTimeMillis) (:session @times)))
        (Thread/sleep 1))
      (:any (vswap! times d/next-times session? (System/currentTimeMillis))))))

(defn- report! [what ^Throwable t]
  (binding [*out* *err*]
    (println "nido.core.writer:" what "-" (.getMessage t) (or (some-> (ex-data t) pr-str) ""))))

(defn- outcome!
  "Decide `pending` against committed state and commit it, answering the outcome committed — with
   the position its commit was given — or, when a command with its key was committed before, in
   this batch or ever, what the store holds under it, so a repeat is answered the same whenever it
   comes. Answers the change to publish, or nil."
  [{:keys [store decide clock commit-times]} {:keys [envelope answer]}]
  (let [{:keys [key ws command]} envelope]
    ;; A key committed before is answered as it was, where its events landed too.
    (if-let [o (when-let [o (store/command-outcome store key)]
                 (if-let [pos (store/command-position store key)] (assoc o :position pos) o))]
      (do (deliver answer o) nil)
      (let [st (store/state store ws)
            srcs (when (= :set-watch (:command command)) (store/state store d/sources-stream))
            lease (when (= :lapse-review-claim (:command command)) (store/lease store ws))
            recorded? (when (#{:open-job :start-job} (:command command))
                        (store/job-recorded? store ws (:job command)))
            [st' evs refused] (decide st (stamped command (clock (d/session-command? st command)) srcs lease ws recorded?
                                                  (inc (store/position store))))
            o (if refused {:refused refused} {:events (vec evs)})
            t (System/nanoTime)
            [pos] (store/commit! store [{:key key :ws ws :events (vec evs) :outcome o :state st'}])
            _ (latency/add! commit-times (- (System/nanoTime) t))
            o (cond-> o pos (assoc :position pos))]
        (deliver answer o)
        (when pos {:ws ws :pos pos :state (store/state store ws)})))))

(defn- run-batch!
  "Decide and commit each of `pendings` in turn, answering each once its commit is durable, then
   hand what changed to `:publish`, one message per stream at its last commit, in commit order, and
   every commit to `:committed`. A
   command whose decision or commit throws is answered {:error ...} and nothing is recorded under
   its key, so its sender may resend it; the others go on."
  [{:keys [publish committed] :as w} pendings]
  (let [changed (into [] (keep (fn [p]
                                 (try (outcome! w p)
                                      (catch Throwable t
                                        (report! (str "command " (pr-str (get-in p [:envelope :key])) " not committed") t)
                                        (deliver (:answer p) {:error {:message (.getMessage t) :data (ex-data t)}})
                                        nil))))
                      pendings)
        latest  (reduce (fn [m c] (assoc m (:ws c) c)) {} changed)]
    (when (seq changed)
      (try (publish (vec (sort-by :pos (vals latest))))
           (catch Throwable t (report! "publish failed" t)))
      (try (committed (mapv #(cond-> %
                               (not= (:pos %) (:pos (latest (:ws %)))) (assoc :superseded? true)
                               (not= (:pos %) (:pos (peek changed)))   (assoc :followed? true))
                            changed))
           (catch Throwable t (report! "handing on the commits failed" t))))))

;; ── the thread ───────────────────────────────────────────────────────────────

(defn- take-batch
  "Block for one pending, then take what else is queued up to `max-batch`. Answers nil when the
   first thing taken is the stop request; a stop request met later is put back for the next take."
  [^PriorityBlockingQueue q max-batch]
  (let [first-p (.take q)]
    (when-not (= stop-class (:class first-p))
      (loop [batch [first-p]]
        (if (>= (count batch) max-batch)
          batch
          (if-let [p (.poll q)]
            (if (= stop-class (:class p))
              (do (.put q p) batch)
              (recur (conj batch p)))
            batch))))))

(defn- run-loop [{:keys [queue max-batch stopped] :as w}]
  (loop []
    (if-let [batch (take-batch queue max-batch)]
      (do (run-batch! w batch) (recur))
      (do (reset! stopped true)
          (loop []
            (when-let [p (.poll ^PriorityBlockingQueue queue)]
              (when-let [a (:answer p)] (deliver a {:error :writer-stopped}))
              (recur)))))))

;; ── interface ────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] :map]} start
  "Start the writer over `store` (one `nido.core.store/open` handle, which it alone then uses).

   Options:
     :max-batch  commands per batch, at least 1 (default the policy's [:writer :max-batch])
     :publish    called on the writer thread after each durable commit with the batch's
                 changes, [{:ws :pos :state} ...] in commit order; it must not block (default no-op)
     :committed  called after :publish with every commit of the batch, in commit order: each but
                 the batch's last marked :followed?, and each that a later one on its own stream
                 followed marked :superseded? too; it must not block (default no-op)
     :decide     (fn [state command]) -> [state events refusal] (default `nido.core.domain/step`)
     :clock      (fn []) -> epoch ms, stamped as :now on each command as it is decided
                 (default the system's time, as `ticking` gives it)

   Answers a map; how long each commit took is counted in its :commit-times
   (`nido.core.latency`)."
  [store {:keys [max-batch publish committed decide clock]
          :or {max-batch (policy/of [:writer :max-batch]) publish (fn [_]) committed (fn [_]) decide d/step}}]
  (let [clock (if clock (fn [_] (clock)) (ticking (latest-session-time store)))
        w {:store     store
           :decide    decide
           :clock     clock
           :publish   publish
           :committed committed
           :max-batch (max 1 max-batch)
           :queue     (PriorityBlockingQueue. 64 queue-order)
           :seq       (AtomicLong.)
           :commit-times (latency/window)
           :stopped   (atom false)}
        t (doto (Thread. ^Runnable #(run-loop w) "nido-core-writer") (.setDaemon true) (.start))]
    (assoc w :thread t)))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]} submit!
  "Queue `envelope` {:key :ws :command :input?} and answer a promise of its outcome: {:events [...]}
   when admitted, {:refused {...}} when not, or {:error ...} when it could not be decided or
   committed. The promise is delivered only after the outcome is durable, or never recorded."
  [writer envelope]
  (let [p (promise)]
    (cond
      (malformed envelope) (deliver p {:error (malformed envelope)})
      @(:stopped writer)   (deliver p {:error :writer-stopped})
      :else (.put ^PriorityBlockingQueue (:queue writer)
                  {:class    (if (:input? envelope) 0 1)
                   :seq      (.incrementAndGet ^AtomicLong (:seq writer))
                   :envelope envelope
                   :answer   p}))
    p))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Finish the batch in progress, answer every command still queued {:error :writer-stopped}, and
   wait for the thread to end. The store stays open; its owner closes it."
  [writer]
  (.put ^PriorityBlockingQueue (:queue writer) {:class stop-class :seq 0})
  (.join ^Thread (:thread writer))
  nil)
