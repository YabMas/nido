(ns nido.coordinator.record.turns
  "The core's turns as facts a reader of spend joins on: whose each turn is — a workstream's or a
   trigger run's — how it stands, the
   conversation its executor ran it in, and when each of its runs was launched, last wrote and
   whether it ended asking.

   A turn's ownership, outcome and conversation are the core's state, read through the core client:
   an Attempt's conversation is committed on its record. What was kept of each of its runs is
   platform-launch's, read through kept-record under the launcher's Job id `<stream key>/<job id>`
   (`nido.core.turn`). A turn a core before the factory design ran kept its runs and conversation
   in its directory under the clutch's turns root instead, and is read from there."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.core.client :as client]
            [nido.core.domain :as domain]
            [nido.core.release :as release]
            [nido.platform.launch :as launch])
  (:import [java.net URLEncoder]
           [java.nio.charset StandardCharsets]))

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

(defn- part [x] (URLEncoder/encode (str x) StandardCharsets/UTF_8))

(defn- legacy-file
  "File `name` of the directory a core before the factory design kept turn `turn` of stream `k`
   in, under turns root `root`."
  [root k turn & names]
  (apply io/file root (part k) (part turn) names))

(defn- legacy-read [^java.io.File f]
  (when (.isFile f) (some-> (slurp f) str/trim not-empty)))

(defn- run-fact
  "Run `n` of turn `t` of stream `k`: what the launcher kept of it, else what the run directory a
   core before the factory design ran it from keeps — with any path that did not read."
  [root k t n asked?]
  (let [kept (launch/kept-record (str k "/" (:id t)) n)]
    (if (:started-ms kept)
      {:run n :launched-ms (:started-ms kept) :last-write-ms (:last-write-ms kept) :asked? asked?
       :unreadable (:unreadable kept)}
      (let [out (legacy-file root k (:id t) (str "run-" n) "out")]
        {:run n
         :launched-ms (some-> (legacy-read (legacy-file root k (:id t) (str "run-" n) "launched")) parse-long)
         :last-write-ms (when (.isFile out) (.lastModified out))
         :asked? asked?
         :unreadable []}))))

(defn- turn-facts
  "Turn `t` of the stream `k` (the core's key for it) — of `project`, its `stream` a workstream's
   {:kind :ws :ws} or a trigger run's {:kind :run :run :trigger}. The core is the authority on how
   the turn stands: every run but its latest ended asking, since only an asked turn is resumed, and
   its latest did when the core holds it asked, or answered and not yet resumed."
  [root k {:keys [project stream]} t]
  (let [asked-now? (contains? #{:asked :resolved} (:status t))
        last-n     (or (:attempt t) 0)
        runs       (mapv #(run-fact root k t % (or (< % last-n) asked-now?)) (range 1 (inc last-n)))
        ;; A run neither the launcher nor an old directory kept is no run anyone saw start.
        runs       (filterv #(or (:launched-ms %) (seq (:unreadable %))) runs)]
    {:project      project
     :stream       stream
     :turn         (:id t)
     :unit         (:unit t)
     :status       (if (= :aborted (get-in t [:machine :state])) :aborted (get statuses (:status t) :failed))
     :conversation (or (get-in t [:launch :executor-state :conversation])
                       (legacy-read (legacy-file root k (:id t) "claude-session-id")))
     :runs         (mapv #(dissoc % :unreadable) runs)
     :unreadable   (vec (mapcat :unreadable runs))}))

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
   executor ran it in, and its runs and what of them did not read, as kept-record reads them. A loop's and a journal's stream hold no turn of this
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
               ;; the core's rebase of a unit is a command, no turn of an agent's
               t (sort-by (juxt #(:started % 0) :id) (remove domain/core-rebase? (vals (:jobs st))))]
           (turn-facts root k owner t)))))
