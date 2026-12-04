(ns nido.coordinator.source.events
  "Envelope routing: turn an incoming envelope into a vector of fire
   requests. Two envelope shapes (spec §Event sources):
     {:target {:project :p :trigger :t} :payload <m>}   — direct-target
     {:broadcast {:type :<src-type>
                  :source-config <m>
                  :payload <event-payload>}}            — broadcast"
  (:require
   [nido.coordinator.source.filter :as f]
   [nido.coordinator.record.triggers :as triggers]))

(defn- route-direct
  [{:keys [target payload] :as envelope} triggers-by-project]
  (let [{:keys [project trigger]} target
        ts (get triggers-by-project project)]
    (cond
      (nil? ts)
      [{:error :unknown-project :project project}]

      :else
      (if-let [t (triggers/find-by-name ts trigger)]
        [(cond-> {:project project :trigger t :payload payload :priority (or (:priority t) 0)
                  :session-profile (:session-profile t)
                  :uncapped? (boolean (:uncapped? t))}
           (:id envelope) (assoc :event-id (:id envelope)))]
        [{:error :unknown-trigger :project project :trigger trigger}]))))

(defn- source-config-match?
  "Compare source-configs by value, ignoring :type and the injected :project.
   `discover-source-configs` tags the running source-config with :project so the
   source plugin can resolve per-project registries; the trigger's declared
   :source does not carry it, so it must be excluded from the comparison.
   A :main source is one watcher per project, whatever each trigger declares beside its type
   [main-move-observed]: every :main trigger of the project hears it, so nothing else is compared."
  [a b]
  (or (= :main (:type a))
      (= (dissoc a :type :project) (dissoc b :type :project))))

(defn- route-broadcast
  [{:keys [broadcast] :as envelope} triggers-by-project]
  (let [{:keys [type source-config payload]} broadcast]
    (vec
      (for [[project ts] triggers-by-project
            t ts
            ;; an event for the Lane's consumers alone — a Notion page's recorded status —
            ;; reaches no trigger
            :when (not (:lane-only? payload))
            :when (= type (-> t :source :type))
            ;; a trigger declaring :enabled? false hears its source and fires nothing
            :when (not (false? (:enabled? t)))
            ;; a project-tagged broadcast only matches that project's triggers
            :when (or (nil? (:project source-config))
                      (= project (:project source-config)))
            :when (source-config-match? source-config (:source t))
            :when (f/accept? (:filter t) payload)]
        (cond-> {:project project :trigger t :payload payload
                 :priority (or (:priority payload) (:priority t) 0)
                 :session-profile (:session-profile t)
                 :uncapped? (boolean (:uncapped? t))}
          (:id envelope) (assoc :event-id (:id envelope)))))))

(defn ^{:malli/schema [:=> [:cat :Envelope :map] [:vector :FireRequest]]}
  route
  "Resolve an envelope to a vector of fire-requests:
     [{:project <kw> :trigger <trigger-map> :payload <m> :priority <int> :event-id <id>} ...]
   — :event-id the envelope's identity, which keys every outcome its dispatch produces.
   Or, on routing errors for :target envelopes, a vector of error maps:
     [{:error <kw> :project ... :trigger ...}]
   Broadcast envelopes with no matches return an empty vector; a trigger declaring
   :enabled? false matches no broadcast."
  [envelope triggers-by-project]
  (cond
    (:target envelope)    (route-direct envelope triggers-by-project)
    (:broadcast envelope) (route-broadcast envelope triggers-by-project)
    :else                 [{:error :unknown-envelope}]))
