(ns nido.coordinator.record.turns
  "The core's turns as facts a reader of spend joins on: whose each turn is — a workstream's or a
   trigger run's — how it stands, the
   conversation its executor ran it in, and when each of its runs was launched, last wrote and
   whether it ended asking.

   A turn's ownership and outcome are the core's state, read through the core client; its runs and
   conversation are its directory under the clutch's turns root, read through
   `nido.core.turn/run-facts`. Nothing here opens a turn directory."
  (:require [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.core.turn :as turn]))

(def ^:private statuses
  "A turn's status as the core holds it (`nido.core.domain`), as a reader of spend reads it: a
   turn whose ask was answered and is about to resume is still running; one that completed is
   done."
  {:running   :running
   :resolved  :running
   :asked     :asked
   :completed :done
   :failed    :failed
   :cancelled :cancelled})

(defn- turn-facts
  "Turn `t` of the stream `k` (the core's key for it) — of `project`, its `stream` a workstream's
   {:kind :ws :ws} or a trigger run's {:kind :run :run :trigger} — its runs read from under `root`. The core is the authority
   on how the turn stands: a turn it holds asked, or answered and not yet resumed, ended its latest
   run asking, whether or not that run's directory kept its outcome."
  [root k {:keys [project stream]} t]
  (let [{:keys [conversation runs unreadable]} (turn/run-facts root k (:id t))
        asked-now? (contains? #{:asked :resolved} (:status t))
        runs (cond-> runs
               (and asked-now? (seq runs)) (update (dec (count runs)) assoc :asked? true))]
    {:project      project
     :stream       stream
     :turn         (:id t)
     :unit         (:unit t)
     :status       (get statuses (:status t) :failed)
     :conversation conversation
     :runs         runs
     :unreadable   unreadable}))

(defn ^{:malli/schema [:=> [:cat [:? [:maybe :string]]]
                       [:vector [:map
                                 [:stream [:multi {:dispatch :kind}
                                           [:ws [:map {:closed true} [:kind [:= :ws]] [:ws :string]]]
                                           [:run [:map {:closed true} [:kind [:= :run]] [:run :string]
                                                  [:trigger :string]]]]]
                                 [:turn :string] [:unit [:maybe :string]]
                                 [:status :keyword] [:conversation [:maybe :string]]
                                 [:runs [:vector :map]] [:unreadable [:vector :map]]]]]}
  turns
  "Every turn the core holds of workstream `ws` (its id, in whichever project), or, given none, of
   every workstream and every trigger's run: its project, the :stream it belongs to — a
   workstream's {:kind :ws :ws} or a trigger run's {:kind :run :run :trigger}, exactly one — its id, unit (nil for the
   conductor's), status — :running, :asked, :done, :failed or :cancelled — the conversation its
   executor ran it in, and its runs and the files of its directory that do not read, as
   `nido.core.turn/run-facts` reads them. A loop's and a journal's stream hold no turn of this
   kind and are not answered. In stream order, each stream's turns in the order they started.
   Throws when the core cannot be reached."
  [& [ws]]
  (let [root   (:turns (release/paths))
        states (client/value! (client/states "") :states)]
    (vec (for [[k st] (sort-by key states)
               :let [[project ws-id] (client/split-key k)
                     r (when (and (nil? ws) (client/unit-of-work-key? k)) (:unit-of-work st))
                     owner (cond
                             ws-id {:project project :stream {:kind :ws :ws ws-id}}
                             r     {:project (str (or (:project r) (client/key-project k)))
                                    :stream {:kind :run :run (str (:id r)) :trigger (str (:trigger r))}})]
               :when (and owner (or (nil? ws) (= ws ws-id)))
               t (sort-by (juxt #(:started % 0) :id) (vals (:jobs st)))]
           (turn-facts root k owner t)))))
