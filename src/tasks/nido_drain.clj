;; src/tasks/nido_drain.clj
(ns tasks.nido-drain
  "bb-task entrypoints: a drain's verbs — the person's (start, approve, land, close), the
   coordinator's levers (propose, plan, withdraw, clear, return, dispose, answer, graduate), a slice's misfit, and the
   census. Who may run each is lane-drain's and the commit gate's to refuse."
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.lane.drain :as drain-lane]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work :as work]
   [nido.coordinator.source.drain :as source-drain]
   [nido.platform.task-args :as task-args]
   [nido.review.cwd :as rcwd]
   [nido.review.envision :as envision]
   [nido.session.lifecycle :as lifecycle]))

(defn- target
  "[project ws-id] of the drain the options name — `:project`/`:drain` when both are given, else
   the workstream `:cwd` (default: the process's) resolves to — or nil."
  [{:keys [cwd project drain]}]
  (if (and project drain)
    [(keyword (name project)) (str drain)]
    (let [given (or cwd (System/getProperty "user.dir"))]
      (rcwd/project+ws-from-cwd (or (lifecycle/worktree-from-cwd given) given)))))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  census-cmd*
  "Take the drain's census now — the take-census stage — and answer :census-taken for a reading,
   appended or unchanged, :no-claim for a drain whose claim is not approved — nothing to read — or
   the failure's cause (:reading-failed, :no-recipe; :no-workstream when nothing resolves)."
  [opts]
  (let [[p id] (target opts)]
    (if-not id
      (do (println "census: no drain resolves here — pass :project <p> :drain <ws-id>") :no-workstream)
      (let [r (source-drain/take-census! p id envision/read-drain)]
        (println (str "census: " (pr-str r)))
        (cond (:failed r)  (:failed r)
              (:skipped r) (:skipped r)
              :else        :census-taken)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  census-cmd [& args]
  (let [[_ opts] (task-args/split-args args)
        status   (census-cmd* opts)]
    (when-not (= :census-taken status) (System/exit 1))))

;; ── the drain's other verbs ─────────────────────────────────────────────────

(defn- edn-arg [v] (if (string? v) (edn/read-string v) v))
(defn- int-arg [v] (if (string? v) (parse-long (str/replace v #"^:" "")) v))
(defn- kw-arg [v] (when v (keyword (str/replace (str v) #"^:" ""))))

(defn- refusing
  "Run `f`, printing what it answers; a refusal is printed and exits 1."
  [f]
  (try (prn (f))
       (catch clojure.lang.ExceptionInfo e
         (println (str "Refused — " (ex-message e)))
         (System/exit 1))))

(defn- drain-target [opts]
  (let [[p id] (target opts)]
    (when-not id
      (println "No drain resolves here — pass :project <p> :drain <ws-id>")
      (System/exit 1))
    [p id]))

(defn start-cmd
  "The person starting a drain: `:project <p> :exit \"…\"` and `:established-by-ws <ws-id>` or
   `:established-by-commit <rev>` — what established the pattern it rolls out."
  [& args]
  (let [[_ {:keys [project exit established-by-ws established-by-commit]}] (task-args/split-args args)]
    (when-not (and project exit (or established-by-ws established-by-commit))
      (println "Pass :project <p> :exit \"…\" and :established-by-ws <ws-id> or :established-by-commit <rev>")
      (System/exit 1))
    (refusing #(drain-lane/start-drain! (keyword (name project))
                                       {:exit (str exit)
                                        :established-by (if established-by-ws
                                                          {:ws-id (str established-by-ws)}
                                                          {:commit (str established-by-commit)})}))))

(defn approve-cmd
  "The person approving recipe proposal `:proposal <seq>`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/approve! p id (int-arg (:proposal opts))))))

(defn claim-cmd
  "The person approving the drain's claim — the :design entry `:design <seq>` — as design. A
   canvas project names the canvas-only commit that landed it, `:commit <rev>`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/approve-claim! p id (cond-> {:design (int-arg (:design opts))}
                                                 (:commit opts) (assoc :commit (str (:commit opts))))))))

(defn reject-cmd
  "The person rejecting recipe proposal `:proposal <seq>` with `:reason \"…\"`; the drain's
   coordinator is woken with it."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/reject! p id (int-arg (:proposal opts)) (str (:reason opts))))))

(defn land-cmd
  "The person landing slice `:slice <ws-id>` of the drain."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p _]    (drain-target opts)]
    (refusing #(work/drain-land! p (str (:slice opts))))))

(defn close-cmd
  "The person closing the drain on its observed exit. A canvas drain whose claim has a computed
   generic owes its graduation to a law (D9): `:graduated <commit>`, the canvas-only commit on main
   naming the drain that made it, unless the coordinator recorded one."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (let [{:keys [ok refused]} (work/drain-act! p id :close (some-> (:graduated opts) str))]
      (if refused
        (do (println (str "Refused — " refused)) (System/exit 1))
        (prn ok)))))

(defn mode-cmd
  "The person setting the drain's mode: `:mode autonomous` — nido lands its cleared slices and
   closes it on its observed exit, under its current recipe version — or `:mode supervised`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (let [{:keys [ok refused]} (work/drain-act! p id :mode (some-> (:mode opts) name))]
      (if refused
        (do (println (str "Refused — " refused)) (System/exit 1))
        (prn ok)))))

(defn propose-cmd
  "The coordinator proposing a recipe: `:reason \"…\" :recipe '{…}'`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/propose! p id {:reason (str (:reason opts)) :recipe (edn-arg (:recipe opts))}))))

(defn plan-cmd
  "The coordinator planning a batch: `:instances '[…]' :census <seq>` and optionally `:rests-on '[…]'
   :start on-top|after-landing :replaces <seq> :note \"…\"` — or the drain's graduation (D9),
   `:graduation true` with no `:instances`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/plan! p id (cond-> {:instances (vec (map str (or (edn-arg (:instances opts)) [])))
                                               :rests-on (vec (or (edn-arg (:rests-on opts)) []))
                                               :census (int-arg (:census opts))}
                                        (:start opts)    (assoc :start (kw-arg (:start opts)))
                                        (:replaces opts) (assoc :replaces (int-arg (:replaces opts)))
                                        (:note opts)     (assoc :note (str (:note opts)))
                                        (:graduation opts) (assoc :graduation true))))))

(defn withdraw-cmd
  "The coordinator withdrawing open plan `:plan <seq>` with `:why \"…\"`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/withdraw! p id (int-arg (:plan opts)) (str (:why opts))))))

(defn clear-cmd
  "The coordinator clearing `:slice <ws-id>`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/clear! p id (str (:slice opts))))))

(defn return-cmd
  "The coordinator returning `:slice <ws-id>` to its own conductor with `:note \"…\"`, what it
   still owes — taken word for word. Any other option is refused: a return carries no grant."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:slice :note})
        [p id]   (drain-target opts)]
    (refusing #(if-let [why (task-args/unknown-opts-refusal opts #{:slice :note :project :drain :cwd})]
                 (throw (ex-info why {}))
                 (drain-lane/return! p id (:slice opts) (:note opts))))))

(defn move-cmd
  "The coordinator moving `:instance \"…\"` between batches: off `:from <plan seq>` (none for an
   instance in no batch) `:to` a plan, `'{:plan <seq>}'`, or `:closing` or `:out`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)
        to       (let [t (edn-arg (:to opts))] (if (map? t) t (kw-arg (:to opts))))]
    (refusing #(drain-lane/move! p id (cond-> {:instance (str (:instance opts)) :to to}
                                         (:from opts) (assoc :from (int-arg (:from opts))))))))

(defn graduate-cmd
  "The coordinator recording the drain's graduation (D9): `:commit <rev>`, the canvas-only commit on
   main naming the drain that replaced each computed generic its exit owes one for with a law."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (when (str/blank? (str (:commit opts)))
      (println "Pass :commit <rev> — the canvas-only commit on main, naming the drain, that graduated it")
      (System/exit 1))
    (refusing #(drain-lane/graduate! p id (str (:commit opts))))))

(defn answer-cmd
  "The coordinator answering open misfit `:misfit <seq>` with `:answer '{:as …}'`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)]
    (refusing #(drain-lane/answer-misfit! p id (int-arg (:misfit opts)) (edn-arg (:answer opts))))))

(defn brief-cmd
  "Print drain `:project <p> :drain <ws-id>`'s coordinator brief, as its conductor turn is told it.
   Exits 1, printing nothing to stdout, when the workstream is no drain or the brief cannot be read."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (drain-target opts)
        b        (try (when (drain/drain? (ws/read-ws p id)) (drain-lane/coordinator-brief p id))
                      (catch Exception e
                        (binding [*out* *err*] (println (str "brief: " (ex-message e))))
                        nil))]
    (if (str/blank? b)
      (do (binding [*out* *err*] (println (str "brief: " id " is no drain of " (name p) ", or has no brief")))
          (System/exit 1))
      (println b))))

(defn misfit-cmd
  "A slice's session recording `:instance \"…\" :note \"…\"` of its batch its recipe does not
   establish."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        given    (or (:cwd opts) (System/getProperty "user.dir"))
        [p _]    (rcwd/project+ws-from-cwd (or (lifecycle/worktree-from-cwd given) given))]
    (refusing #(drain-lane/misfit! (or p (keyword (name (:project opts)))) {:instance (str (:instance opts)) :note (str (:note opts))}))))
