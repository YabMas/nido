(ns nido.boot.attention
  "What wants a person right now, and which of it is NEW since the last look.

   Five things are items here: a gate (a workstream parked on a human — the same
   rows the gate inbox shows), a halted coordinator, a trigger whose breaker
   tripped on its own, a host boot whose casualties are still owed a revive, and an upgrade the
   landings owed that failed. A session blocked on a person, and a
   turn that ended on a workstream not activated, are announced apart from them, by
   blocked-notifications and turn-end-notifications. Each becomes one keyed notification; `arrivals` is the
   keys that were absent last time. Edge-triggered on purpose: a gate that sits
   for a day is announced once, and announced again only after it has left the
   set — a resumed session that parks again is a new question.

   Pure. The daemon owns the reading, the remembering and the posting."
  (:require
   [clojure.string :as str]))

(def ^:private sound "Glass")

(defn- gate-item [{:keys [project ws-id stage label resume-error]}]
  [[:gate project ws-id]
   {:title    "nido · waiting on you"
    :subtitle (str project (when stage (str " · " (name stage))))
    :message  (str (or (not-empty label) ws-id)
                   (when resume-error " — its last resume failed"))
    :sound    sound}])

(defn- halt-item [{:keys [source note halted-at]}]
  [[:halt halted-at]
   {:title   "nido · coordinator halted"
    :message (or (not-empty note)
                 (str "halted by " (name (or source :unknown)) " — nothing new will run"))
    :sound   sound}])

(defn- breaker-item [{:keys [project trigger info]}]
  [[:breaker (name project) (name trigger)]
   {:title    "nido · trigger paused"
    :subtitle (name project)
    :message  (str (name trigger) " tripped after "
                   (:consecutive-failures info 0) " consecutive failures")
    :sound    sound}])

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  blocked-notifications
  "One notification for each session that has just entered blocked, as the conduct pass reported
   them. Never folded into an overflow count nor summarised on a first look: the session's own
   facet marks the entry announced, across restarts, so each entry reaches here exactly once."
  [blocked]
  (mapv (fn [{:keys [project session]}]
          {:title    "nido · a session needs you"
           :subtitle (name project)
           :message  (str session " is blocked — answer it in claude agents")
           :sound    sound})
        blocked))

(defn- excerpt [s n]
  (let [s (str/trim (str/replace (str s) #"\s+" " "))]
    (if (> (count s) n) (str (subs s 0 (dec n)) "…") s)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  turn-end-notifications
  "One notification for each turn end the conduct pass reported on a workstream not activated, in
   a session other than a conductor's, that ended no instruction recorded for a Run: no conductor
   reads it there, so the person is told. Conduct reports each turn end once, so each reaches here
   once."
  [turn-ends]
  (into []
        (comp (filter #(and (nil? (:run %)) (false? (:activated? %)) (not (:conductor? %))))
              (map (fn [{:keys [project session event]}]
                     {:title    "nido · a turn ended"
                      :subtitle (name project)
                      :message  (str session " finished its turn"
                                     (when-let [said (not-empty (str/trim (str (:last-message event))))]
                                       (str " — " (excerpt said 120))))
                      :sound    sound})))
        turn-ends))

(defn- casualty-item
  "One boot's casualties owed a revive as one item. It carries how many workstreams it holds,
   which the first look's summary names; a notifier reads only the notification's own keys."
  [[boot-id cs]]
  (let [n (count cs)]
    [[:casualties boot-id]
     {:title       "nido · workstreams to revive"
      :message     (str n (if (= 1 n) " workstream" " workstreams")
                        " died with the host — run `nido session:revive`")
      :sound       sound
      :workstreams n}]))

(defn- failed-upgrade-item [{:keys [commit words]}]
  [[:failed-upgrade commit]
   {:title   "nido · an upgrade failed"
    :message (str "nido's services are not on " (subs (str commit) 0 (min 8 (count (str commit))))
                  (when (not-empty words) (str ": " (excerpt words 160))))
    :sound   sound}])

(defn- cut-off-upgrade-item [{:keys [id words]}]
  [[:cut-off-upgrade id]
   {:title   "nido · an upgrade was not put back"
    :message (str "an upgrade was cut off with " (excerpt words 160) " — run `nido core:upgrade`")
    :sound   sound}])

(defn ^{:malli/schema [:=> [:cat :map] [:map-of :any :map]]}
  items
  "Everything wanting a person, as {key notification}. `:gates` is
   `work/all-gates`, `:halt` is the halt info or nil, `:breakers` is
   `breakers/auto-tripped-triggers` — a trigger a person paused on purpose is
   not news to them, so user-disabled breakers are not passed here.
   `:casualties` is `work/owed-revivals`'s casualties — one per workstream — one item per boot.
   `:failed-upgrade` is `work/failed-upgrade`'s answer, one item per commit it failed for.
   `:cut-off-upgrade` is `runtime/recovery-given-up`'s, one item per upgrade.
   A blocked session is not an item: see blocked-notifications."
  [{:keys [gates halt breakers casualties failed-upgrade cut-off-upgrade]}]
  (into {}
        (concat (map gate-item gates)
                (when halt [(halt-item halt)])
                (map breaker-item breakers)
                (map casualty-item (group-by :boot-id casualties))
                (when failed-upgrade [(failed-upgrade-item failed-upgrade)])
                (when cut-off-upgrade [(cut-off-upgrade-item cut-off-upgrade)]))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:set :any]] :map] [:vector :map]]}
  arrivals
  "The notifications to post, given the keys seen last time (`seen`, nil before
   the first look) and the items now (`current`, as `items` returns them).

   The first look announces nothing individually: what is already waiting when
   the daemon starts is not news, and a restart must not replay every open
   gate. It posts one summary instead, so a person returning to a restarted
   daemon still learns that something is there — and, after a host boot, how
   many sessions there are to revive."
  [seen current]
  (if (nil? seen)
    (if (empty? current)
      []
      (let [n (count current)
            m (reduce + 0 (keep :workstreams (vals current)))]
        [{:title   "nido · waiting on you"
          :message (str n (if (= 1 n) " thing needs" " things need") " your attention"
                        (when (pos? m) (str " — " m (if (= 1 m) " workstream" " workstreams") " to revive")))
          :sound   sound}]))
    (->> current
         (remove (fn [[k _]] (contains? seen k)))
         (sort-by (comp str key))
         (mapv val))))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:vector :map]]}
  coalesce
  "At most `limit` notifications, the overflow folded into one. A burst — a
   review queue landing ten gates at once — posts three banners and a count,
   not ten banners a person dismisses unread."
  ([ns] (coalesce ns 3))
  ([ns limit]
   (if (<= (count ns) (inc limit))
     ns
     (let [overflow (drop limit ns)
           where    (distinct (keep :subtitle overflow))]
       (conj (vec (take limit ns))
             {:title   "nido · waiting on you"
              :message (str "and " (count overflow) " more"
                            (when (seq where) (str " — " (str/join ", " where))))})))))
