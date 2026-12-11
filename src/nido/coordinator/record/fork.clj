(ns nido.coordinator.record.fork
  "A unit forked into a child workstream: its lineage, and the fork itself.

   A fork is a CHILD WORKSTREAM, never a second unit on the parent's. Every reader of a workstream
   takes its governing design, so a child unit on the parent's ledger would become the parent's
   design; on its own ledger it is nobody else's. Forking therefore writes only to the child — its
   goal and a `:fork` entry naming the parent's design — and the parent's ledger and record are
   untouched.

   The child then envisions its own design in the Design stage, as every unit does: its goal is
   its own, so which design elements serve each part of it is its own to say. What it inherits is
   the design it was forked from — the delta that design lays over the project's design
   (`workstream/inherited-delta`), beneath the child's own — so it reads what its parent
   established without restating it. A parent design written before the stage envisioned designs
   holds no delta, and its child envisions from the project's design alone.

   Lineage is read off the child's `:fork` entry whenever it is asked, and stored nowhere else."
  (:require
   [malli.error :as me]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :Lineage]]}
  lineage
  "Where `w` came from — `{:parent <ws-id> :design-seq <n>}`, with the `:baseline-seq` a fork
   written before the Design stage also cited — read from its `:fork` entry, or nil for a
   workstream that was not forked.

   Throws when `w` holds a `:fork` entry that cannot be read, rather than answering nil: a fork
   read as no fork would read its design as though it inherited nothing."
  [w]
  (when-let [row (->> (:entries w) (filter #(= :fork (:kind %))) first)]
    (let [e (or (ws/entry-at-seq (:project w) (:id w) (:seq row))
                (throw (ex-info (str "The :fork entry at " (:seq row) " on " (:id w)
                                     " could not be read, so where this unit came from cannot be said")
                                {:ws-id (:id w) :seq (:seq row)})))]
      (cond-> {:parent     (get-in e [:parent :ws-id])
               :design-seq (get-in e [:parent :design :seq])}
        (get-in e [:parent :baseline :seq]) (assoc :baseline-seq (get-in e [:parent :baseline :seq]))))))

(defn- refuse!
  [message data]
  (throw (ex-info message (assoc data :refused :fork))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map] :Workstream]}
  fork!
  "Mint a child workstream from `parent`, whose governing design stands, and return the child.

   `opts` carries the child's goal — `:goal`, `:done-when`, optionally `:context` — because a child
   is a unit of its own, and a unit is rooted in a goal. Appends, on the child only: that :intent
   and a :fork naming the parent's governing design. Nothing is written on the parent. The child
   owes its design next, envisioned over the one it was forked from.

   Refuses — throwing with `:refused :fork` and writing nothing anywhere — a parent with no design,
   a design that does not stand, because nothing cleared it or something blocks it, and a goal the
   ledger would not accept, saying why. All of it is decided before the child is minted, so a
   refused fork leaves no workstream behind."
  [project parent {:keys [goal done-when context]}]
  (let [design (or (standing/governing-design project parent)
                   (refuse! (str "Workstream " parent " holds no design to fork") {:parent parent}))
        st     (standing/of-design project parent design)
        _      (when-not (:buildable? st)
                 (refuse! (str "The design at entry " (:seq design) " on " parent " does not stand"
                               (if-let [b (:blocked st)]
                                 (str " — " (:detail b))
                                 " — nothing has cleared it"))
                          {:parent parent :design-seq (:seq design)}))
        intent (cond-> {:format :intent :goal goal :done-when (vec done-when)}
                 context (assoc :context context))
        _      (try (report/validate-event :intent intent)
                    (catch clojure.lang.ExceptionInfo e
                      (refuse! (str "The child's goal would not be accepted: " (ex-message e)
                                    (some->> (:explain (ex-data e)) me/humanize pr-str (str " — ")))
                               {:parent parent :explain (:explain (ex-data e))})))
        child  (:id (ws/create! project {:external-refs []}))]
    (ws/append-entry! project child {:kind :intent} (pr-str intent))
    (ws/append-entry! project child {:kind :fork}
                      (pr-str {:format :fork
                               :parent {:ws-id parent :design {:seq (:seq design)}}}))
    (ws/read-ws project child)))
