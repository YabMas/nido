(ns nido.coordinator.lane.establish
  "An Establish workstream's life: how one is started on a candidate pattern and what its session
   is told, how its session proposes an outcome, and how the person confirms or rejects it.

   Its session is a unit of its own workstream, opened in the core with the Establish guideline
   and the candidate pattern as its first turn, and nido's recipe runs on it, so whatever util,
   module or lib the pattern leverages is designed, reviewed and landed like any other change.
   The session proposes its outcome before it lands anything, since a landing closes its
   workstream and its session with it. Confirming an established proposal is refused while what it
   leverages is not on main: the workstream's own landing, when it says it leverages that landing,
   until its ledger records it merged, and each further commit it names, until the project's main
   holds it; one that leverages nothing new is confirmable without either. Confirming either outcome
   closes the workstream where it is still open. A rejection of an open workstream's proposal is
   told to its conductor once, with the person's reason; a closed one stays closed, unconcluded.

   THE TRUST BOUNDARY is propose!: the session's proposal arrives as data from outside and is
   parsed there into an EstablishOutcome, refused :invalid otherwise, so record-establish is handed
   only parsed values.

   Starting, confirming and rejecting are the person's acts, which the commit gate refuses from
   every turn; proposing is refused from any session but the workstream's own, and every act on a
   workstream that is no Establish one is refused (:not-establish) by record-establish's append.

   THE CORE IS REACHED THROUGH `core`, a map the work plane supplies, since this lane may not reach
   the work plane that calls it: {:open! (fn [project ws-id brief]) the workstream activated and its
   unit opened with `brief` as its first turn, :notice! (fn [project ws-id key text]) a notice to its
   conductor whose id is `key`, posted once, :state (fn [project ws-id]) the core's state of a
   workstream or nil, :close! (fn [project ws-id]) the workstream's open units retired and it closed
   in the core, answering the core's outcome — {:events ...} once admitted}."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [nido.coordinator.record.establish :as est]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.platform.project :as project]
   [nido.session.lifecycle :as lifecycle]))

(defn- refuse! [message reason data]
  (throw (ex-info message (assoc data :reason reason :refused :establish-lane))))

(def ^:private guideline-resource "guidelines/establish.md")

(defn- guideline
  "The Establish guideline, as nido ships it — the one source of what an Establish session is told."
  []
  (slurp (or (io/resource guideline-resource)
             (throw (ex-info (str "nido ships no " guideline-resource) {})))))

;; ── the project's repository ────────────────────────────────────────────────

(defn- project-dir [project]
  (get-in (project/list-projects) [(name project) :directory]))

(defn- jj-repo? [dir] (fs/directory? (str (fs/path dir ".jj" "repo"))))

(defn- sh
  "Run `argv` in `dir`, answering {:exit :out :err}; never throws on a non-zero exit."
  [dir argv]
  (apply process/shell {:dir (str dir) :out :string :err :string :continue true} argv))

(defn- on-main?
  "Whether the project's main holds commit `id` — an id or a prefix of one."
  [project id]
  (let [dir (project-dir project)]
    (boolean
     (when dir
       (if (jj-repo? dir)
         (let [r (sh dir ["jj" "--ignore-working-copy" "log" "--no-graph" "-r"
                          (str "(" id ") & ::main") "-T" "commit_id"])]
           (and (zero? (:exit r)) (not (str/blank? (:out r)))))
         (zero? (:exit (sh dir ["git" "merge-base" "--is-ancestor" (str id) "main"]))))))))

;; ── who is asking ───────────────────────────────────────────────────────────

(defn- calling-ws
  "[project-name ws-id] of the workstream whose session the process runs in: the core turn's, else
   the open workstream a unit of which has the session the working directory is in. nil outside
   both."
  []
  (or (some-> (ws/turn-ws) (update 0 name))
      (try
        (when-let [{:keys [project session]} (lifecycle/session-from-cwd (System/getProperty "user.dir"))]
          (when-let [id (ws/of-session (keyword project) session)]
            [(name project) id]))
        (catch Throwable _ nil))))

;; ── briefs ──────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :string]}
  session-brief
  "What an Establish session is told when it starts: the Establish guideline, which names the verb
   it proposes its outcome through, and the candidate pattern."
  [project ws-id]
  (let [w (ws/read-ws project ws-id)]
    (str (guideline)
         "\n\n## Your candidate pattern\n\n"
         "This is Establish workstream " ws-id " of " (name project) ". The candidate pattern:\n\n"
         (:candidate (est/birth w)) "\n")))

(defn- bullets [xs] (str/join "\n" (map #(str "- " %) xs)))

(defn- leveraged-commits
  "The commits an established conclusion leverages: its own landing's, when it says it leverages
   that landing and its ledger records one, then the further commits it names."
  [w outcome]
  (cond-> []
    (get-in outcome [:leverages :own-landing?])
    (into (keep :commit) (keep #(ws/entry-at-seq (:project w) (:id w) (:seq %))
                               (filter #(= :merged (:kind %)) (:entries w))))
    true (into (get-in outcome [:leverages :commits]))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] [:maybe :string]]}
  conclusion-text
  "An established workstream's conclusion as a drain's coordinator is told it — the pattern, the
   edge cases, the leveraged commits and the census counter — or nil for a workstream concluded
   no such thing."
  [project ws-id]
  (when-let [w (ws/read-ws project ws-id)]
    (let [c (est/conclusion w)
          o (:proposal c)]
      (when (= :established (:outcome o))
        (let [commits (leveraged-commits w o)]
          (str "Established by Establish workstream " ws-id " (concluded at entry " (:concluded c) "):\n"
               "Pattern: " (:pattern o) "\n"
               "Edge cases:\n" (bullets (:edge-cases o)) "\n"
               "Leveraged commits: " (if (seq commits) (str/join ", " commits) "none — it leverages nothing new") "\n"
               "Census counter: " (get-in o [:counter :command])))))))

;; ── the session's act ───────────────────────────────────────────────────────

(defn- parse-outcome
  "`proposal` — EDN text or a value — as an EstablishOutcome, or {::invalid why}."
  [proposal]
  (let [v (if (string? proposal)
            (try (edn/read-string proposal) (catch Exception e {::invalid (str "not EDN: " (ex-message e))}))
            proposal)]
    (cond
      (::invalid v)                        v
      (m/validate report/EstablishOutcome v) v
      :else {::invalid (str "not an Establish outcome: "
                            (pr-str (me/humanize (m/explain report/EstablishOutcome v))))})))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :any] :EstablishActed]}
  propose!
  "The session proposing its outcome, parsed here into an EstablishOutcome — refused :invalid
   otherwise. Refused (a throw, :not-the-session) from any session but the workstream's own."
  [project ws-id proposal]
  (when-not (= [(name project) ws-id] (calling-ws))
    (refuse! (str "Only " ws-id "'s own session proposes its outcome") :not-the-session {:ws-id ws-id}))
  (let [o (parse-outcome proposal)]
    (if-let [why (::invalid o)]
      {:refused :invalid :why why}
      (est/propose-outcome! project ws-id o))))

;; ── the person's acts ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :ProjectName [:string {:min 1}]] :WorkstreamId]}
  start!
  "Start an Establish workstream on a candidate pattern: its :establish birth, then its unit
   opened in the core, activated, with session-brief as its first turn. Answers its ws-id."
  [core project candidate]
  (let [id (est/start-establish! project candidate)]
    ((:open! core) project id (session-brief project id))
    id))

(defn- missing-leverage
  "What established outcome `o` of `w` leverages that is not on main: its own landing while its
   ledger records none, and each commit the project's main does not hold."
  [project w o]
  (let [{:keys [own-landing? commits]} (:leverages o)]
    (cond-> []
      (and own-landing? (not (some #(= :merged (:kind %)) (:entries w))))
      (conj (str "the landing of " (:id w)))
      true (into (remove #(on-main? project %) commits)))))

(defn- close-in-core!
  "Close `ws-id` in the core where it is still open, its open units retired first: nil once the
   core holds it closed, else the :core-refused refusal naming what the core answered."
  [core project ws-id]
  (let [st ((:state core) project ws-id)]
    (when (and st (not (:closed? st)))
      (let [r ((:close! core) project ws-id)]
        (when-not (or (contains? r :events) (= :workstream-closed (get-in r [:refused :reason])))
          {:refused :core-refused
           :why (str "The core did not close " ws-id ": " (pr-str (or (:refused r) (:error r))))})))))

(defn ^{:malli/schema [:=> [:cat :map :ProjectName :WorkstreamId [:int {:min 1}]] :EstablishActed]}
  confirm!
  "The person confirming the pending proposal: refused (:not-on-main) for an established one that
   leverages its own landing while that landing is not recorded merged, or that names a commit main
   does not hold; refused (:core-refused) when the core will not close the workstream — a turn of
   its unit still running, say — with nothing recorded; else the workstream closed in the core where
   it is still open, its open units retired first, then concluded and closed on its ledger where it
   is still open."
  [core project ws-id proposal-seq]
  (let [w (ws/read-ws project ws-id)
        p (when (and w (est/establish? w)) (est/pending-proposal w))
        o (when (= proposal-seq (:seq p)) (:proposal p))
        missing (when (= :established (:outcome o)) (missing-leverage project w o))]
    (cond
      ;; not the pending proposal: record-establish's refusal says why, and the core is untouched
      (nil? o)      (est/conclude! project ws-id proposal-seq)
      (seq missing) {:refused :not-on-main :missing missing
                     :why (str "Not on main yet: " (str/join ", " missing))}
      :else
      (or (close-in-core! core project ws-id)
          (let [r (est/conclude! project ws-id proposal-seq)]
            (when (and (:seq r) (not (ws/closure (ws/read-ws project ws-id))))
              (ws/close! project ws-id :done nil :person))
            r)))))

(defn ^{:malli/schema [:=> [:cat :map :ProjectName :WorkstreamId [:int {:min 1}] [:string {:min 1}]]
                       :EstablishActed]}
  reject!
  "The person rejecting the pending proposal with their reason, which the workstream's conductor
   is told once, while the workstream is open."
  [core project ws-id proposal-seq reason]
  (when (str/blank? (str reason))
    (refuse! "A rejection gives its reason" :no-reason {:ws-id ws-id}))
  (let [r (est/reject-proposal! project ws-id proposal-seq (str/trim (str reason)))]
    (when (and (:seq r) (not (ws/closure (ws/read-ws project ws-id))))
      ((:notice! core) project ws-id (str "establish-rejected-" proposal-seq)
       (str "The person rejected Establish proposal " proposal-seq ": " (str/trim (str reason))
            "\nKeep stress-testing the pattern, and propose again with "
            "`bb --config ~/Code/nido/bb.edn nido:establish:propose :file <proposal.edn>`.")))
    r))
