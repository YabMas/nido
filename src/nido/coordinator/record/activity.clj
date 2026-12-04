(ns nido.coordinator.record.activity
  "What is running against a workstream right now, and who is running it.

   THE CLAIM IS A LEASE IN THE CORE. A workstream's review claim is a fact of its core state
   (`nido.core.domain/review-claim`): `with-claim` takes it with :take-review-claim, renews it on a
   heartbeat while the work runs, and releases it when the work returns or throws. A holder that
   dies stops renewing, and its claim lapses once its lease ends, so a dead loop holds its
   workstream for at most one lease.

   A core that does not answer is a restart to wait out, not a lost claim: while it is stopped
   nobody can be granted the claim, and its start resumes every claim that held at its stop
   (`nido.core.domain`'s :resume-review-claim). So the holder keeps its claim for as long as its
   renewals go unanswered, and lapses only when the core refuses one (`:claim-not-held`) or when
   its own deadline passes with the core answering. The holder reckons that deadline as one lease
   from the moment it SENT the last take or renewal the core granted, so it never falls after the
   expiry the core granted however late the answer came. Once the claim lapses the work is
   stopped — the agents it launched are ended (`on-lapse!`) and `lapsed?` answers true, so no
   further round runs — and `lapse-cause` says why. One case is accepted outside this: a holder
   frozen past its lease while agents it launched keep running.

   The claim's identity is what a reader cannot derive: which activity, which run, and what it
   is judging. What the run is doing and did is its loop stream's, never the claim's."
  (:require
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
   unanswered before the holder's own deadline passes. Also how long one renewal is waited for."
  30000)

(def ^:private unanswered-retry-ms
  "How often a holder whose core does not answer asks again, so a core that serves again after a
   restart hears it well inside the lease its start resumed."
  5000)

(defn- now-ms [] (System/currentTimeMillis))

(defn- core-claim
  "The review claim the core holds unexpired on this workstream now, or nil. Throws when the core
   cannot be reached."
  [project ws-id]
  (let [st (client/value! (client/state (client/ws-key project ws-id)) :state)]
    (when-let [c (:review-claim st)]
      (when (> (:lease-until c) (now-ms)) c))))

(defn ^{:malli/schema [:=> [:cat] [:set :string]]} live-run-ids
  "The run id of every review claim the core holds unexpired now, on any workstream of any
   project. Throws when the core cannot be reached."
  []
  (let [now (now-ms)
        ps  (->> (client/value! (client/workstreams) :workstreams)
                 (filter client/workstream-key?)
                 (keep #(first (client/split-key %)))
                 distinct)]
    (into #{} (for [p ps
                    [_ sm] (client/value! (client/summaries p) :summaries)
                    :let [c (:review-claim sm)]
                    :when (and c (> (:lease-until c) now))]
                (:run-id c)))))

(declare refused? refused)

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] [:maybe :map]]}
  read-live
  "The claim held against this workstream right now — the core's unexpired review claim,
   {:run-id :kind :target :lease-until} — or nil when none is. Throws when the core cannot be
   reached."
  [project ws-id]
  (core-claim project ws-id))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :boolean]}
  held?
  "Whether an unexpired review claim holds this workstream in the core."
  [project ws-id]
  (boolean (core-claim project ws-id)))

(def ^:dynamic ^:private *claim*
  "The claim this thread's work runs under: {:lapsed (atom bool) :deadline (atom epoch-ms)
   :on-lapse (atom {id fn}) :unanswered-since (atom epoch-ms-or-nil) :cause (atom string-or-nil)},
   or nil outside one. `:unanswered-since` is when the run of unanswered renewals now going on
   began, nil while the core answers."
  nil)

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  lapsed?
  "Whether the claim the calling work runs under has lapsed: the core refused its renewal, or its
   holder's own deadline passed with no renewal granted while the core answered. Read from the
   deadline itself, not only from the heartbeat's mark, so work admitted between the deadline
   passing and the heartbeat's next look — or under a take granted after its lease had already
   run out — is refused all the same. Work that asks it before each round runs no round after.
   False outside a claim."
  []
  (boolean (when-let [{:keys [lapsed deadline unanswered-since]} *claim*]
             (or @lapsed (and (>= (now-ms) @deadline) (nil? @unanswered-since))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  lapse-cause
  "Why the claim the calling work runs under lapsed, as a clause a report can carry — the core
   refused its renewal, or its lease ran out with the core answering, either naming when the core
   had last gone unanswered when it had — or nil when it has not lapsed or there is no claim."
  []
  (when (lapsed?)
    (or (some-> *claim* :cause deref)
        "its lease ran out before the heartbeat renewed it, with the core answering")))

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

(defn- since-clause [since]
  (when since (str " after the core went unanswered from " (java.time.Instant/ofEpochMilli since))))

(defn- heartbeat!
  "Renew `run-id`'s claim every `*renew-ms*` — every `unanswered-retry-ms` while the core does not
   answer — until `stop?`, and lapse the claim when the core refuses a renewal as no longer held,
   or when `deadline` (one lease from the last granted take or renewal, as sent) passes with the
   core answering: mark it, record why in `cause`, and call every `on-lapse` registered. A renewal
   the core does not answer within `*renew-ms*` — connection refused, or taken and never answered
   — is one more attempt, never a lapse. Answers the thread."
  [k run-id deadline {:keys [lapsed on-lapse unanswered-since cause]} stop?]
  (let [lease *lease-ms* renew *renew-ms*
        lapse! (fn [why]
                 (when (compare-and-set! lapsed false true)
                   (reset! cause why)
                   (binding [*out* *err*]
                     (println "nido: the review claim of" run-id "lapsed —" why "— stopping its work"))
                   (doseq [[id f] @on-lapse]
                     (swap! on-lapse dissoc id)
                     (try (f) (catch Throwable _ nil)))))]
    (doto (Thread. ^Runnable
           (fn []
            (try
             (loop [last-try (now-ms)]
               (when-not (or @stop? @lapsed)
                 (Thread/sleep (long (min 1000 renew)))
                 (let [t (now-ms)]
                   (cond
                     (and (>= t @deadline) (nil? @unanswered-since))
                     (lapse! "its lease ran out unrenewed with the core answering")

                     (>= (- t last-try) (if @unanswered-since (min renew unanswered-retry-ms) renew))
                     (let [call (future (client/command! k (claim-key run-id "renew")
                                                         {:command :renew-review-claim :run-id run-id
                                                          :now t :lease-ms lease}))
                           o    (try (deref call renew nil)
                                     (catch java.util.concurrent.ExecutionException _ nil))]
                       (when-not (realized? call) (future-cancel call))
                       (if (or (nil? o) (client/unavailable? o))
                         (swap! unanswered-since #(or % t))
                         (let [since @unanswered-since]
                           (reset! unanswered-since nil)
                           (cond
                             (:events o) (reset! deadline (+ t lease))
                             (= :claim-not-held (get-in o [:refused :reason]))
                             (when-not @stop?
                               (lapse! (str "the core refused its renewal as no longer held"
                                            (when-let [h (get-in o [:refused :holder :run-id])]
                                              (str " (" h " holds it)"))
                                            (since-clause since)))))))
                       (recur t))
                     :else (recur last-try)))))
             ;; Interrupted by the release that ends it.
             (catch InterruptedException _ nil))))
      (.setDaemon true)
      (.start))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map [:=> [:cat] :any]] :any]}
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
                                {:command :take-review-claim :run-id run-id :kind (:kind base)
                                 :target (:target base) :now sent :lease-ms lease})]
    (when (client/unavailable? o) (client/value! o :events))
    (cond
      (= :claim-held (get-in o [:refused :reason]))
      ;; The holder the core's decision named, not a read after it: a holder that releases between
      ;; the two would otherwise turn a caller the core answered with its run into a second taker.
      {::refused true ::holder (get-in o [:refused :holder])
       ::same-work? (boolean (get-in o [:refused :same-work?]))}

      (not (:events o))
      (throw (ex-info (str "the core refused the review claim on " ws-id ": "
                           (pr-str (or (:refused o) (:error o))))
                      {:project project :ws-id ws-id :outcome o}))

      :else
      (let [deadline (atom (+ sent lease))
            ctx      {:lapsed (atom false) :deadline deadline :on-lapse (atom {})
                      :unanswered-since (atom nil) :cause (atom nil)}
            stop?    (atom false)
            beat     (binding [*lease-ms* lease] (heartbeat! k run-id deadline ctx stop?))
            release! (fn []
                       (reset! stop? true)
                       (client/command! k (claim-key run-id "release")
                                        {:command :release-review-claim :run-id run-id}))]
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
