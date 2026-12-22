(ns nido.test.fake-core
  "An in-memory core for tests of what speaks to it: the work plane's requests answered by the
   core's own domain, each workstream's state held in an atom, keyed commands answered once.
   What a surface reads of it is what the feed would have delivered — each workstream's state and
   the asks awaiting the person in it."
  (:require [nido.core.domain :as d]
            [nido.coordinator.work.core :as wcore]
            [nido.test.sessions :as sessions]))

(defn- answer [{:keys [states outcomes sent]} {:keys [op ws command key] :as req}]
  (case op
    :state   {:state (get @states ws d/empty-state)}
    :command (do (swap! sent conj req)
                 (or (get @outcomes key)
                     (let [[s2 evs r] (d/step (get @states ws d/empty-state)
                                              ;; stamped as the writer stamps a command it decides
                                              (cond-> (assoc command :now (System/currentTimeMillis) :stream ws)
                                                (= :set-watch (:command command))
                                                (assoc :watcher ws
                                                       :running-sources
                                                       (vec (get-in @states [d/sources-stream :running-sources])))))
                           o (if r {:refused r} {:events (vec evs)})]
                       (when-not r (swap! states assoc ws s2))
                       (swap! outcomes assoc key o)
                       o)))
    :project-states {:states (into {} (filter (fn [[k st]] (and (.startsWith (str k) (str (:project req) "/"))
                                                                  (not (and (:open? req) (:closed? st))))))
                                   @states)}
    {:error :unknown-op}))

(defn ^{:malli/schema [:=> [:cat fn?] :any]} with-fake-core
  "Call `(f core)` with the work plane speaking to a fresh in-memory core. `core` is
   {:states (atom {ws-key state}) :sent (atom [requests])}."
  [f]
  (let [core {:states (atom {}) :outcomes (atom {}) :sent (atom [])}]
    ;; what a surface reads of coordination is what the fake holds, as a followed feed would have
    ;; delivered it; records are read from the in-process core as ever
    (with-redefs [wcore/request! #(answer core %)
                  wcore/held-ws  (fn [project ws-id]
                                   (some-> (get @(:states core) (wcore/ws-key project ws-id)) wcore/of-state))]
      (f core))))

(defn ^{:malli/schema [:=> [:cat :map :any :string [:sequential :map]] :map]} seed!
  "Commit `commands` on workstream `ws-id` of `project` in fake `core`, as the daemon's own rules
   would; throws on a refusal. Answers the state after them. An :open-unit naming a :session-cwd
   is its unit come up there, nothing owed for it (`sessions/settle`)."
  [core project ws-id commands]
  (let [k (wcore/ws-key project ws-id)]
    (swap! (:states core) assoc k (sessions/settle (get @(:states core) k d/empty-state) commands))
    (get @(:states core) k)))

(def ^{:doc "Commands that leave a workstream with a unit whose conductor turn asks the person."}
  asking
  [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
   {:command :start-job :job "c1" :unit nil :spec {:executor :fake :instructions "i"}}
   {:command :record-outcome :job "c1" :attempt 1 :outcome :asked
    :call {:id "call-1" :question "Ship it?" :explored "Looked at it." :options [{:option "Yes" :consequence "That is what happens."} {:option "No" :consequence "That is what happens."}]
           :recommendation "Yes"}}
   {:command :raise-operator-ask :ask "a1" :binds #{"c1"}
    :content {:question "Ship it?" :explored "Looked at it."
              :options [{:option "Yes" :consequence "It ships."} {:option "No" :consequence "It waits."}] :recommendation "Yes"}}])
