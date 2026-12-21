(ns nido.coordinator.record.activity
  "What is running against a workstream right now, and who is running it.

   THE CLAIM IS A LEASE IN THE CORE. A workstream's review claim is a fact of its core state
   (`nido.core.domain/review-claim`): `with-claim` takes it with :take-review-claim, renews it on a
   heartbeat while the work runs, and releases it when the work returns or throws. A holder that
   dies stops renewing, and the core lapses its claim once its lease has passed (a fact control
   posts), so a dead loop holds its workstream for about one lease.

   A core that does not answer is a restart to wait out, not a lost claim: while it is stopped
   nobody can be granted the claim, and its start resumes every lease that held at its stop
   (`nido.core.domain/claims-resuming`) and lapses none in the grace after it starts or its host
   wakes. So the claim lapses only on the core's answer —
   a renewal it refuses (`:claim-not-held` when another run took it) — never on the holder's own
   clock: a renewal that goes unanswered or is answered with an error is asked again, and so is
   one owed across a pause of the holder itself (a host suspend, a freeze), which the core grants
   again when no other run took the claim meanwhile. Once the claim lapses the work is stopped —
   the agents it launched are ended (`on-lapse!`) and `lapsed?` answers true, so no further round
   runs — and `lapse-cause` says what the heartbeat observed. Accepted outside this: a holder that
   wakes from a pause after another run took its claim works on until the core's refusal arrives.

   The claim's identity is what a reader cannot derive: which activity, which run, and what it
   is judging. What the run is doing and did is its loop stream's, never the claim's."
  (:require
   [nido.core.replica :as replica]
   [malli.core :as m]
   [nido.core.client :as client]))

(def kinds
  "The activities that can take a claim. Enumerated in one place on purpose: a
   surface renders the kind rather than a generic `busy`, so an absent claim
   reads as `none of the things that can say so are running` rather than as
   `nothing is running`. Daemon and merge work are NOT here — they are composed
   into the activity projection as reads of records they already write."
  #{:diff-review :baseline-round :design-round})

(def Claim
  [:map {:closed true}
   [:kind        (into [:enum] kinds)]
   ;; WHAT the activity is judging, in whatever terms its own command uses — the
   ;; baseline a round names by :seq, the revision a diff review takes as its
   ;; base. Opaque here on purpose: this module knows that two activities of one
   ;; kind can be about different things, and nothing more. A second caller
   ;; compares it to decide whether the holder is doing ITS work, and a kind
   ;; alone cannot answer that. Optional so a claim written before there was one
   ;; still reads.
   [:target      {:optional true} [:maybe :map]]
   [:run-id      string?]])

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  validate [c]
  (if (m/validate Claim c)
    c
    (throw (ex-info "Invalid activity Claim" {:errors (m/explain Claim c) :claim c}))))

;; ── Reading ─────────────────────────────────────────────────────────────────

(def ^:dynamic *lease-ms*
  "How long a review claim holds unrenewed. A dead loop holds its workstream for at most this; a
   lease shorter than a loaded machine's pause between heartbeats would make a live loop stop
   its own work. Bound shorter by tests only."
  120000)

(def ^:dynamic *renew-ms*
  "How often a holder renews its claim: a quarter of the lease, so three renewals can go
   unanswered before the lease the core granted runs out. Also how long one renewal is waited
   for."
  30000)

(def ^:private unanswered-retry-ms
  "How often a holder whose core does not answer asks again, so a core that serves again after a
   restart hears it well inside the lease its start resumed."
  5000)

(defn- now-ms [] (System/currentTimeMillis))

(defn- as-run-claim
  "A review claim as the core holds it — naming the loop that holds it as `:loop` — in the terms
   this namespace's callers read it in: the review run that loop is, as `:run-id`."
  [c]
  (when c (-> c (dissoc :loop) (assoc :run-id (:loop c)))))

(defn- core-claim
  "The review claim the core holds on this workstream now, or nil. Throws when the core cannot be
   reached."
  [project ws-id & [fresh?]]
  (some-> (replica/state (client/ws-key project ws-id) {:fresh? (boolean fresh?)}) :review-claim as-run-claim))

(defn ^{:malli/schema [:=> [:cat] [:set :string]]} live-run-ids
  "The run id of every review claim the core holds now, on any workstream of any project. Throws
   when the core cannot be reached."
  []
  (let [ps  (->> (client/value! (client/workstreams) :workstreams)
                 (filter client/workstream-key?)
                 (keep #(first (client/split-key %)))
                 distinct)]
    (into #{} (for [p ps
                    [_ sm] (client/value! (client/summaries p) :summaries)
                    :let [c (:review-claim sm)]
                    :when c]
                (:loop c)))))

(declare refused? refused)

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  read-live
  "The claim held against this workstream right now — the core's review claim,
   {:run-id :kind :target :lease-until} — or nil when none is. Throws when the core cannot be
   reached."
  [project ws-id]
  (core-claim project ws-id))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  held?
  "Whether an unexpired review claim holds this workstream in the core, asked of the core itself:
   what a decision under the append lock reads, never this process's copy at the feed's lag."
  [project ws-id]
  (boolean (core-claim project ws-id true)))

(def ^:dynamic ^:private *claim*
  "The claim this thread's work runs under: {:lapsed (atom bool) :on-lapse (atom {id fn})
   :cause (atom string-or-nil)}, or nil outside one."
  nil)

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  lapsed?
  "Whether the claim the calling work runs under has lapsed: the core refused its renewal. Work
   that asks it before each round runs no round after. False outside a claim."
  []
  (boolean (some-> *claim* :lapsed deref)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  lapse-cause
  "Why the claim the calling work runs under lapsed, as a clause a report can carry: the core's
   refusal, and what the heartbeat saw since its last granted renewal — the longest pause of its
   own, the renewals it sent, the error the core last answered with, since when the core went
   unanswered. nil when it has not lapsed or there is no claim."
  []
  (when (lapsed?) (some-> *claim* :cause deref)))

(defn ^{:malli/schema [:=> [:cat [:=> [:cat] :any]] [:=> [:cat] :any]]}
  on-lapse!
  "Have `stop` called once if the claim the calling work runs under lapses — how what the work
   launched is ended with it — and answer a fn that withdraws it. Outside a claim nothing is
   registered. Called at once when the claim has already lapsed."
  [stop]
  (if-let [{:keys [lapsed on-lapse]} *claim*]
    (let [id (Object.)]
      (swap! on-lapse assoc id stop)
      (when (lapsed?) (when-let [f (get @on-lapse id)] (swap! on-lapse dissoc id) (f)))
      #(swap! on-lapse dissoc id))
    (fn [])))

(defn- claim-key [run-id what] (str "claim/" run-id "/" what "/" (random-uuid)))

(defn- seconds [ms] (format "%.0fs" (/ ms 1000.0)))

(defn- observed
  "What the heartbeat saw since the claim was last granted, as clauses after a refusal: the
   longest pause of its own, the renewals it sent, the error the core last answered with, and
   since when the core has gone unanswered."
  [{:keys [pause pause-from sent error]} unanswered-since]
  (str (when pause
         (str "; the holder did not run for " (seconds pause) " from "
              (java.time.Instant/ofEpochMilli pause-from) " (host suspended or frozen)"))
       "; " sent (if (= 1 sent) " renewal" " renewals") " sent since the last grant"
       (when error (str "; the core last answered " (pr-str error)))
       (when unanswered-since
         (str "; the core went unanswered from " (java.time.Instant/ofEpochMilli unanswered-since)))))

(defn- heartbeat!
  "Renew `run-id`'s claim every `*renew-ms*` — every `unanswered-retry-ms` while the core does not
   answer — until `stop?`, and lapse the claim when the core refuses a renewal: record why in
   `cause`, mark it, and call every `on-lapse` registered. A renewal the core does not answer
   within `*renew-ms*` (connection refused, or taken and never answered) or answers with an error
   (a command it could not commit) is one more attempt, never a lapse. A pause between two of the
   heartbeat's own ticks longer than `*renew-ms*` and ten ticks — the host suspended, the process
   frozen — is a renewal owed, sent at once: no renewal was answered across it. Answers the thread."
  [k run-id {:keys [lapsed on-lapse cause]} stop?]
  (let [lease *lease-ms* renew *renew-ms* tick (min 1000 renew)
        pause-ms (max renew (* 10 tick))
        ;; The tick the next one is measured from, after a renewal sent at tick `t`: the clock
        ;; read now — unless the renewal, whose answer is awaited at most `renew`, spanned a pause
        ;; itself, which is then measured from `t` as any other pause is, not lost behind it.
        after-renewal (fn [t] (let [now (now-ms)] (if (> (- now t) (+ renew pause-ms)) t now)))
        seen  (atom {:sent 0})
        lapse! (fn [why]
                 (when-not @lapsed
                   (reset! cause why)
                   (reset! lapsed true)
                   (binding [*out* *err*]
                     (println "nido: the review claim of" run-id "lapsed —" why "— stopping its work"))
                   (doseq [[id f] @on-lapse]
                     (swap! on-lapse dissoc id)
                     (try (f) (catch Throwable _ nil)))))]
    (doto (Thread. ^Runnable
           (fn []
            (try
             (loop [last-try (now-ms), last-tick (now-ms), unanswered-since nil]
               (when-not (or @stop? @lapsed)
                 (Thread/sleep (long tick))
                 (let [t     (now-ms)
                       gap   (- t last-tick)
                       pause (> gap pause-ms)
                       unanswered-since (if pause (or unanswered-since last-tick) unanswered-since)]
                   (when (and pause (> gap (or (:pause @seen) 0)))
                     (swap! seen assoc :pause gap :pause-from last-tick))
                   (if (or pause
                           (>= (- t last-try) (if unanswered-since (min renew unanswered-retry-ms) renew)))
                     (let [call (future (client/command! k (claim-key run-id "renew")
                                                         {:command :renew-review-claim :loop run-id
                                                          :now t :lease-ms lease}))
                           _    (swap! seen update :sent inc)
                           o    (try (deref call renew nil)
                                     (catch java.util.concurrent.ExecutionException _ nil))]
                       (when-not (realized? call) (future-cancel call))
                       (cond
                         (:events o)
                         (do (reset! seen {:sent 0}) (recur t (after-renewal t) nil))

                         (:refused o)
                         (do (when-not @stop?
                               (lapse! (str "the core refused its renewal"
                                            (if (= :claim-not-held (get-in o [:refused :reason]))
                                              " as no longer held"
                                              (str " (" (pr-str (get-in o [:refused :reason])) ")"))
                                            (when-let [h (get-in o [:refused :holder :loop])]
                                              (str " (" h " holds it)"))
                                            (observed @seen unanswered-since))))
                             (recur t (after-renewal t) unanswered-since))

                         :else
                         (do (when-let [e (:error o)] (swap! seen assoc :error e))
                             (recur t (after-renewal t) (or unanswered-since t)))))
                     (recur last-try t unanswered-since)))))
             ;; Interrupted by the release that ends it.
             (catch InterruptedException _ nil))))
      (.setDaemon true)
      (.start))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map [:=> [:cat] :any]] :any]}
  with-claim
  "Run `f` holding this workstream's review claim, or refuse without running it
   when someone else holds it.

   A refusal is `{::refused true ::holder <the claim the core's decision named> ::same-work? bool}`:
   the holder as the core answered the take, never a read after it, which a holder that let go in
   between would leave empty. Ask `refused?` all the same, never whether a holder came back.
   `::same-work?` is the core's answer to whether
   the holder's kind and target are this taker's, so the caller can join rather than refuse.

   Refusing rather than waiting is the point: a loser has somewhere better to be — the holder's
   own loop stream. So the refusal carries the holder's claim rather than a boolean.

   `base` is {:kind :target :run-id}; it is validated before anything is taken, so a claim
   nothing could render never excludes anybody. A core that cannot answer is thrown as an error,
   {:core :unreachable}, and nothing runs. Once taken, the claim is renewed on a heartbeat while
   `f` runs and released when it returns or throws."
  [project ws-id base f]
  (validate base)
  (let [k      (client/ws-key project ws-id)
        run-id (:run-id base)
        lease  *lease-ms*
        sent   (now-ms)
        o      (client/command! k (claim-key run-id "take")
                                {:command :take-review-claim :loop run-id :kind (:kind base)
                                 :target (:target base) :now sent :lease-ms lease})]
    (when (client/unavailable? o) (client/value! o :events))
    (cond
      (= :claim-held (get-in o [:refused :reason]))
      ;; The holder the core's decision named, not a read after it: a holder that releases between
      ;; the two would otherwise turn a caller the core answered with its run into a second taker.
      {::refused true ::holder (as-run-claim (get-in o [:refused :holder]))
       ::same-work? (boolean (get-in o [:refused :same-work?]))}

      (not (:events o))
      (throw (ex-info (str "the core refused the review claim on " ws-id ": "
                           (pr-str (or (:refused o) (:error o))))
                      {:project project :ws-id ws-id :outcome o}))

      :else
      (let [ctx      {:lapsed (atom false) :on-lapse (atom {}) :cause (atom nil)}
            stop?    (atom false)
            beat     (binding [*lease-ms* lease] (heartbeat! k run-id ctx stop?))
            release! (fn []
                       (reset! stop? true)
                       (client/command! k (claim-key run-id "release")
                                        {:command :release-review-claim :loop run-id}))]
        (try
          (binding [*claim* ctx] (f))
          (finally
            (release!)
            (.interrupt ^Thread beat)))))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  refused?
  "Whether a `with-claim` call refused. THE question a caller asks first, and it
   is answered by the refusal itself rather than by what the refusal carries."
  [result]
  (boolean (and (map? result) (::refused result))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  refused
  "The claim a `with-claim` call refused to compete with, as the core's decision named it — nil
   when it ran. Ask `refused?` first; this only says who, never whether. Callers branch on
   these two rather than on the keys, so the sentinel stays this namespace's
   business."
  [result]
  (when (map? result) (::holder result)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  same-work?
  "Whether a `with-claim` refusal was by a holder doing the same work — the same kind and target —
   which the caller joins rather than refuses."
  [result]
  (boolean (and (map? result) (::same-work? result))))
