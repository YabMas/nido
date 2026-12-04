(ns nido.coordinator.record.turns
  "The core's turns as facts a reader of spend joins on: whose each turn is, how it stands, the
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
  "Turn `t` of workstream `k` (the core's key for it), its runs read from under `root`. The core
   is the authority on how the turn stands: a turn it holds asked, or answered and not yet resumed,
   ended its latest run asking, whether or not that run's directory kept its outcome."
  [root k t]
  (let [[project ws] (client/split-key k)
        {:keys [conversation runs unreadable]} (turn/run-facts root k (:id t))
        asked-now? (contains? #{:asked :resolved} (:status t))
        runs (cond-> runs
               (and asked-now? (seq runs)) (update (dec (count runs)) assoc :asked? true))]
    {:project      project
     :ws           ws
     :turn         (:id t)
     :unit         (:unit t)
     :status       (get statuses (:status t) :failed)
     :conversation conversation
     :runs         runs
     :unreadable   unreadable}))

(defn ^{:malli/schema [:=> [:cat [:? [:maybe :string]]]
                       [:vector [:map [:ws :string] [:turn :string] [:unit [:maybe :string]]
                                 [:status :keyword] [:conversation [:maybe :string]]
                                 [:runs [:vector :map]] [:unreadable [:vector :map]]]]]}
  turns
  "Every turn the core holds of workstream `ws` (its id, in whichever project), or of every
   workstream given none: its project, workstream, id, unit (nil for the conductor's), status —
   :running, :asked, :done, :failed or :cancelled — the conversation its executor ran it in, and
   its runs and the files of its directory that do not read, as `nido.core.turn/run-facts` reads
   them. A background run's turns and a loop's are
   not a workstream's and are not answered. In workstream order, each workstream's turns in the
   order they started. Throws when the core cannot be reached."
  [& [ws]]
  (let [root   (:turns (release/paths))
        states (client/value! (client/states "") :states)]
    (vec (for [[k st] (sort-by key states)
               :let [[_ ws-id] (client/split-key k)]
               :when (and ws-id (or (nil? ws) (= ws ws-id)))
               t (sort-by (juxt #(:started % 0) :id) (vals (:turns st)))]
           (turn-facts root k t)))))
