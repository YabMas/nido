(ns nido.coordinator.source.phonehome
  "The :phonehome source — the mothership's end of phonehome, a source plugin.

   Only the mothership's intake host runs it, or the legacy home's before adoption: the built-in
   triggers of the nido project on this source are the only ones that start it (nido.boot.intake).
   Each message another clutch handed off becomes one event, which the built-in trigger for its kind
   takes up — a defect a nido workstream of fix-nido-defect. A daily report an older release still
   phones home is dropped before it is read (platform-phonehome's `pending`). It is the one reader of phonehome's pending messages, and acknowledges each only
   once its event is admitted: a crash in between emits it again on the next pass, and the event's
   id — the message's — answers the second emit as a duplicate rather than run it twice."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.platform.phonehome :as phonehome]))

(def ^:private headline-max
  "How much of a body with no heading a defect's title carries: enough for the title generator to
   read past a preamble to what broke."
  400)

(defn- headline
  "What a defect message says broke, as the :title of the workstream it opens: its first markdown
   heading, else the start of its body on one line. Without it the workstream's only name is its
   session's, `phonehome-defect-<hex>`, and every defect is titled the same."
  [body]
  (or (some (fn [l] (when-let [[_ h] (re-matches #"\s*#+\s+(.*\S)\s*" l)]
                      (str/replace h #"^(?i)defect:\s*" "")))
            (str/split-lines body))
      (let [flat (str/trim (str/replace body #"\s+" " "))]
        (not-empty (subs flat 0 (min headline-max (count flat)))))))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  poll-once!
  "Emit each pending message — {:id :kind :origin :body :sent-at}, its :kind a string, which the
   built-in triggers filter on, and a defect's `headline` as :title, which names the workstream it
   opens — acknowledge it once its event is admitted, and return the state to persist. An emit answered :failed throws before its message is acknowledged, leaving it and every
   later one pending for the next pass."
  [source-config emit-fn]
  (let [msgs (phonehome/pending)]
    (doseq [{:keys [id kind origin body sent-at]} msgs]
      (when (= :failed (emit-fn (let [body (if (string? body) body (pr-str body))
                                      t    (when (= :defect (keyword kind)) (headline body))]
                                  (cond-> {:id id :kind (name kind) :origin origin :sent-at sent-at
                                           :body body}
                                    t (assoc :title t)))))
        (throw (ex-info "a phoned-home message's event was not admitted" {:id id})))
      (phonehome/ack! id))
    {:type             :phonehome
     :source-config    source-config
     :last-polled-at   (clock/now-iso)
     :last-poll-result :ok
     :received         (mapv :id msgs)}))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one instance on `deliver`: a poller of its own (`sources/poller`) runs `poll-once!`."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver opts]
   (let [emit (fn [p] (deliver {:type :phonehome :source-config source-config
                                :event-id (:id p) :payload p}))]
     (sources/poller source-config (fn [_] {:result :ok :state (poll-once! source-config emit)}) opts))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:clutch-wide? true
    :type   :phonehome
    :schema [:map [:type [:= :phonehome]] [:poll {:optional true} string?]]
    :events [:map [:id string?] [:kind string?]]
    :start! start-instance!}))
