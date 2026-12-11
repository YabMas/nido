(ns tasks.nido-envision
  "The Design stage's verbs, run from a session worktree (`nido.review.envision`):

     bb nido:design:affirm :scope [ns …]   what the design already says about a scope — the elements
                                           covering each namespace and the claims reading its code
     bb nido:review:design                 converge the workstream's design: the judge answers what
                                           is routed to it until nothing is, then the design clears
                                           or the verb names who owes what
     bb nido:design:accept :claim <id>     the person accepts an assumption the design rests on

   `nido:review:design` exits 0 when the design cleared, 2 when the workstream's agent owes the
   items it names, 3 when only the person's answers are owed, 1 when the reading could not be had
   or the judge answered nothing it was asked."
  (:require [clojure.string :as str]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.standing :as standing]
            [nido.coordinator.record.workstream :as ws]
            [nido.platform.task-args :as task-args]
            [nido.review.envision :as ev]
            [nido.review.stages :as stages]
            [nido.session.lifecycle :as lifecycle]))

(defn- opts-of [args] (second (task-args/split-args args)))

(defn- resolve-ws
  "`{:project :ws-id :worktree}` for the session at `cwd`, or nil."
  [cwd]
  (let [given (or cwd (System/getProperty "user.dir"))
        wt    (or (lifecycle/worktree-from-cwd given) given)]
    (when-let [[project ws-id] (stages/project+ws-from-cwd wt)]
      {:project project :ws-id ws-id :worktree (str wt)})))

(defn- records-of
  "The workstream's governing design and the intent it cites — or, with no design yet, its newest
   intent."
  [project ws-id]
  (let [design (standing/governing-design project ws-id)
        intent (or (some->> (get-in design [:intent :seq]) (ws/entry-at-seq project ws-id))
                   (ws/latest-entry project ws-id :intent))]
    {:design design :intent intent}))

(defn- fail! [code & lines] (doseq [l lines] (println l)) (System/exit code))

(defn- by-node [reading] (into {} (map (juxt :node identity)) (:nodes reading)))

(defn- doc-line [n id] (str "  " id "  — " (str/trim (str (:doc (n id))))))

;; ── affirm ───────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  affirm-cmd
  "Print what the design already says about `:scope`: for each namespace, the elements its code
   realizes — or that none does, which the change's design establishes — and the claims whose
   footprint reaches its code."
  [& args]
  (let [{:keys [cwd scope]} (opts-of args)
        {:keys [project ws-id worktree]} (or (resolve-ws cwd) (fail! 2 "affirm: no session workstream at this directory"))
        scope   (mapv str (if (sequential? scope) scope [scope]))
        _       (when (empty? scope) (fail! 2 "affirm: name the change's :scope, the namespaces it touches"))
        {:keys [intent]} (records-of project ws-id)
        reading (ev/read! project ws-id worktree (or intent {:goal "" :done-when []}) {:scope scope})
        _       (when (not= :read (:status reading)) (fail! 1 (str "affirm: " (:error reading))))
        n       (by-node reading)
        cover   (ev/coverage reading scope)
        reach   (fn [ns-name] (for [r (:nodes reading)
                                    :when (and (= :claim (:kind r))
                                               (some #(or (= % ns-name) (str/starts-with? % (str ns-name "/")))
                                                     (:footprint r)))]
                                (:node r)))]
    (println (str "design: " (name (:home reading))
                  (when (= :facts (:home reading)) " — held by nido for this project")))
    (doseq [[ns-name els] cover]
      (println)
      (if (seq els)
        (println (str ns-name " — covered by " (str/join ", " els)))
        (println (str ns-name " — NOT COVERED: establish its element, claims and code in the design")))
      (doseq [c (sort (reach ns-name))] (println (doc-line n c))))
    (when-let [un (seq (filter (fn [f] (some #(str/starts-with? f (str % "/")) scope))
                               (get-in reading [:flags :unaccounted])))]
      (println)
      (println "public functions in scope the design does not account for:")
      (doseq [f un] (println (str "  " f))))))

;; ── converge ─────────────────────────────────────────────────────────────────

(defn- clear!
  "Append the clearance of the design at `design-seq`, from the reading that cleared it, at the
   ledger position it was read at — again from the top when the ledger moved under it."
  [project ws-id design-seq {:keys [serving reading]}]
  (let [n (by-node reading)]
    (loop [attempts 0]
      (let [at  (count (:entries (ws/read-ws project ws-id)))
            res (ws/append-entry-at!
                 project ws-id at {:kind :design-cleared}
                 (pr-str {:format :design-cleared
                          :design {:seq design-seq}
                          :fabric {:fukan (:fukan reading) :records (count (rf/read-records project ws-id))}
                          :claims (vec (for [id serving] {:id id :statement (str/trim (str (:doc (n id))))}))}))]
        (if (and (= :stale (:refused res)) (< attempts 20))
          (recur (inc attempts))
          res)))))

(def ^:private why-line
  {:compound    "split it: it says more than one checkable thing"
   :refuted     "amend it, or the design or code it reads: the judge found it does not hold"
   :unanswered  "its rule gave no answer"
   :unargued    "argue it: say which claims meet this part"
   :unserved    "place it: no design element serves this part"
   :unaccounted "declare it in the design, or make it private"
   :unresolved  "the design names something nothing answers to"})

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  converge-cmd
  "Converge the workstream's governing design, and clear it when it converges."
  [& args]
  (let [{:keys [cwd budget max-rounds reviewer]} (opts-of args)
        {:keys [project ws-id worktree]} (or (resolve-ws cwd) (fail! 2 "design: no session workstream at this directory"))
        {:keys [design intent]} (records-of project ws-id)]
    (cond
      (nil? design)
      (fail! 2 "design: the workstream has no design yet — envision one (/design), then run this again")

      (not (:envisioned design))
      (fail! 2 (str "design: the design at entry " (:seq design) " predates the one-stage Design stage"
                    " — envision it again (/design), superseding it, then run this again")))
    (let [r (ev/converge! {:project project :ws-id ws-id :worktree worktree :intent intent :design design
                           :dir (str (rf/fabric-dir project ws-id) "/judge")
                           :budget budget :reviewer (some-> reviewer keyword)
                           :max-rounds (some-> max-rounds long)})
          n (by-node (:reading r))]
      (println (str "design " (:seq design) ": " (name (:status r)) " after " (:rounds r) " reading(s)"
                    " — " (count (:serving r)) " claim(s) serve this change, "
                    (count (:obligations r)) " part obligation(s)"))
      (case (:status r)
        :cleared
        (let [res (clear! project ws-id (:seq design) r)]
          (if (:refused res)
            (fail! 1 (str "design: converged, but the clearance was refused — " (pr-str res)))
            (println "cleared: the design may be built")))

        :designer
        (do (println "owed by this workstream's agent:")
            (doseq [{:keys [id why]} (:designer r)]
              (println (str (doc-line n id) "\n      → " (why-line why (name why)))))
            (when (seq (:person r))
              (println "and by the person — accept or reject each assumption:")
              (doseq [id (:person r)] (println (doc-line n id))))
            (System/exit 2))

        :person
        (do (println "owed by the person — accept (bb nido:design:accept :claim <id>) or reject each assumption:")
            (doseq [id (:person r)] (println (doc-line n id)))
            (System/exit 3))

        (fail! 1 (str "design: " (or (:error r) "the judge answered nothing it was asked")))))))

;; ── accept ───────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  accept-cmd
  "Record the person's acceptance of the assumption `:claim` — and of every finding open against
   it — as residual risk, at the digest the design reads now."
  [& args]
  (let [{:keys [cwd claim]} (opts-of args)
        {:keys [project ws-id worktree]} (or (resolve-ws cwd) (fail! 2 "accept: no session workstream at this directory"))
        _       (when-not claim (fail! 2 "accept: name the assumption, :claim <id>"))
        {:keys [design intent]} (records-of project ws-id)
        reading (ev/read! project ws-id worktree intent design)
        row     ((by-node reading) (str claim))]
    (cond
      (not= :read (:status reading)) (fail! 1 (str "accept: " (:error reading)))
      (not (:assumption row))        (fail! 2 (str "accept: " claim " is not an assumption the design reads"))
      :else (println (str "accepted " claim ": "
                          (count (ev/accept! project ws-id reading (str claim))) " record(s) written")))))

