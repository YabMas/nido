(ns tasks.nido-envision
  "The Design stage's verbs, run from a session worktree (`nido.review.envision`):

     bb nido:design:affirm :scope [ns …]   what the design already says about a scope — the elements
                                           covering each namespace and the claims reading its code
     bb nido:review:design                 converge the workstream's design: the judge answers what
                                           is routed to it until nothing is, then the design clears
                                           or the verb names who owes what
     bb nido:design:accept :claim <id>     the person accepts an assumption the design rests on

     bb nido:review:loop                   review the change on the fabric: what it put at stake
                                           in the design is judged, what is broken repaired, and
                                           what is owed named (`nido.review.implementation`)

   `nido:review:design` exits 0 when the design cleared, 2 when the workstream's agent owes the
   items it names, 3 when only the person's answers are owed, 1 when the reading could not be had
   or the judge answered nothing it was asked. `nido:review:loop` answers the same way: 0 when the
   change is clear, 2 when the agent owes, 3 when only the person does, 1 otherwise."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.coordinator.record.activity :as activity]
            [nido.coordinator.record.drain :as drain]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.records :as records]
            [nido.core.client :as client]
            [nido.coordinator.agent :as agent]
            [nido.boot.jobs :as jobs]
            [nido.platform.core :as pcore]
            [nido.platform.launch :as plaunch]
            [nido.review.implementation :as impl]
            [nido.review.launch :as launch]
            [tasks.nido-design :as nido-design]
            [nido.coordinator.record.standing :as standing]
            [nido.coordinator.record.workstream :as ws]
            [nido.platform.project :as nido-project]
            [nido.platform.task-args :as task-args]
            [nido.review.envision :as ev]
            [nido.review.cwd :as rcwd]
            [nido.session.lifecycle :as lifecycle]))

(defn- opts-of [args] (second (task-args/split-args args)))

(defn- resolve-ws
  "`{:project :ws-id :worktree}` for the session at `cwd`, or nil when no workstream owns it; throws
   as `rcwd/known-owner` does when that could not be read."
  [cwd]
  (let [given (or cwd (System/getProperty "user.dir"))
        wt    (or (lifecycle/worktree-from-cwd given) given)]
    (when-let [[project ws-id] (rcwd/known-owner wt)]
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

(defn- saying-unread
  "What `f` answers, reading whose worktree verb `task` runs in — which it refuses to go on without,
   exit 1, when that could not be read."
  [task f]
  (rcwd/refusing-unread #(fail! 1 (str task " REFUSED · " %)) f))

(defn- by-node [reading] (into {} (map (juxt :node identity)) (:nodes reading)))

(defn- doc-line [n id] (str "  " id "  — " (str/trim (str (:doc (n id))))))

;; ── running as a Job ─────────────────────────────────────────────────────────

(def ^:private run-wall-clock
  "The wall clock a review verb runs under when its caller names none (`:wall-clock`)."
  "2h")

(def ^:private job-margin-ms
  "What a review Job's :budget allows past the verb's own wall clock, for recording what it ended
   on."
  (* 15 60 1000))

(def ^:private review-mark
  "What marks the Attempt a review verb opened of itself, and whatever it starts."
  "NIDO_REVIEW_JOB")

(defn- unidentified-job
  "Why a review verb whose environment is `env` may open no Job and run nowhere: it is the Attempt
   a review verb opened of itself, yet was told no Job — so it would open another, which would open
   another. nil otherwise. Pure."
  [env]
  (when (and (seq (get env review-mark)) (not (seq (get env "NIDO_CORE_JOB"))))
    (str "runs as the review Job another opened (" review-mark ") but was not told which "
         "(NIDO_CORE_JOB): it opens no second one. That is a defect of nido's.")))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :any] fn?] :any]}
  as-review-job
  "Run review verb `task` with `args` — `run`, which runs it here — as a person runs it by hand: in
   no Job (no `NIDO_CORE_JOB`) and from a workstream's worktree, the verb opens a :review Job owned
   by that workstream, through coordinator-agent, and runs itself again as that Job's Attempt —
   marked as one (`review-mark`), so a run that was not told its Job refuses rather than opens
   another (`unidentified-job`) — so
   every judge, lens and fixer it opens is a Job owned by the review's [judges-are-child-jobs]. Its
   :budget is the run's wall clock (`:wall-clock`, else `run-wall-clock`) and `job-margin-ms`.
   Inside a Job, or where no workstream owns the directory, `run` runs here. Otherwise this process
   exits with the exit of the Attempt that ran the verb — 2 when no Job could be run, saying why.
   Either way a core restarting under it, as the upgrade landings leave owed restarts it, is waited out.
   A core that still does not say who owns the directory has it refused, exit 1: run as nobody's, the
   review would be under no wall clock and recorded on no workstream.
   Outside nido's runtime the review's Job, and every Job it opens — its judges, lens and fixer, its
   fukan readings — run under the harness's Enclosure driver (`jobs/harness-outside-runtime!`), as
   `bb nido:land:check`'s do, in this process and in the Attempt that runs the verb again: what lets
   the review `land:check` names as its way out run from a host checkout, before cutover."
  [task args run]
  (jobs/harness-outside-runtime!)
  (records/awaiting-core-restart
   (fn []
     (let [[_ opts] (task-args/split-args args)
           cwd       (str (or (:cwd opts) (System/getProperty "user.dir")))
           _         (when-let [why (unidentified-job (System/getenv))]
                       (binding [*out* *err*] (println (str "nido: " task " " why)))
                       (System/exit 2))
           [p ws-id] (when-not (System/getenv "NIDO_CORE_JOB")
                       (saying-unread task #(rcwd/known-owner (or (lifecycle/worktree-from-cwd cwd) cwd))))]
       (if-not (and p ws-id)
         (run)
         (let [wall   (launch/budget-ms! (or (some-> (:wall-clock opts) str) run-wall-clock))
               config (or (System/getProperty "babashka.config")
                          (str (fs/path (pcore/nido-source-dir) "bb.edn")))
               answer (agent/launch! {:argv (into ["bb" "--config" config task] (map str args))
                                      :job-type :review
                                      :owner {:kind :workstream :id (client/ws-key p ws-id)}
                                      :budget (str (quot (+ wall job-margin-ms 999) 1000) "s")
                                      :cwd cwd
                                      :env {review-mark "1"}})]
           (System/exit
            (case (:answer answer)
              :succeeded 0
              :ended (let [{:keys [ended exit]} (:outcome answer)] (if (= :exited ended) exit 1))
              (do (binding [*out* *err*]
                    (println "nido: the review's Job did not run —" (pr-str answer)))
                  2)))))))))

;; ── affirm ───────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  affirm-cmd
  "Print what the design already says about `:scope`: for each namespace, the elements its code
   realizes — or that none does, which the change's design establishes — and the claims whose
   footprint reaches its code."
  [& args]
  (let [{:keys [cwd scope]} (opts-of args)
        {:keys [project ws-id worktree]} (or (saying-unread "nido:design:affirm" #(resolve-ws cwd)) (fail! 2 "affirm: no session workstream at this directory"))
        scope   (mapv str (if (sequential? scope) scope [scope]))
        _       (when (empty? scope) (fail! 2 "affirm: name the change's :scope, the namespaces it touches"))
        {:keys [intent]} (records-of project ws-id)
        reading (ev/read! project ws-id worktree (or intent {:goal "" :done-when []}) {:scope scope} false)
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

(defn- held-lines
  "What the converge verb prints of the routing `r` beside what it asks of the agent and the person:
   each thing in its `:held-by` with the state it is in, or, where neither it nor anything asked says
   why the design did not clear, that the reading holds no part of the goal to clear it by."
  [n {:keys [held-by designer person]}]
  (if (empty? held-by)
    (when (and (empty? designer) (empty? person))
      ["the reading holds no part of the goal as an obligation, so there is nothing the design could clear by"])
    (cons "the design is held back by what no one above is asked for:"
          (for [{:keys [id status because]} held-by]
            (str (doc-line n id) "\n      → "
                 (case status
                   :absent "the reading holds nothing by this name"
                   :moot   "moot: nothing this change serves wants it, so nothing can meet it here"
                   (str (name status)
                        (when (seq because) (str ", because of " (str/join ", " (map name because)))))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  converge-cmd
  "Converge the workstream's governing design, and clear it when it converges."
  [& args]
  (let [{:keys [cwd budget max-rounds reviewer]} (opts-of args)
        {:keys [project ws-id worktree]} (or (saying-unread "nido:review:design" #(resolve-ws cwd)) (fail! 2 "design: no session workstream at this directory"))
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
      (when-let [e (:base-error r)]
        (println (str "main's design could not be read (" e ") — every claim is judged as main's, and"
                      " every unaccounted function in scope is owed")))
      (when-let [xs (seq (:main-unresolved (:reading r)))]
        (println (str "main's own design names what nothing answers to — main's, not owed by this change: "
                      (str/join ", " xs))))
      ;; the fabric's laws are a reading: shown, never owed, and no exit code moves on them
      (when-let [rd (when (= :read (:status (:reading r))) (:reading r))]
        (doseq [l (ev/law-lines (or (:laws-of-change rd) (ev/laws-of-change nil rd)))] (println l)))
      (case (:status r)
        :cleared
        (let [res (clear! project ws-id (:seq design) r)]
          (if (:refused res)
            (fail! 1 (str "design: converged, but the clearance was refused — " (pr-str res)))
            (println "cleared: the design may be built")))

        :designer
        (do (when (seq (:designer r))
              (println "owed by this workstream's agent:"))
            (doseq [{:keys [id why]} (:designer r)]
              (println (str (doc-line n id) "\n      → " (why-line why (name why)))))
            (when (seq (:person r))
              (println "and by the person — accept or reject each assumption:")
              (doseq [id (:person r)] (println (doc-line n id))))
            (doseq [l (held-lines n r)] (println l))
            (System/exit 2))

        :person
        (do (println "owed by the person — accept (bb nido:design:accept :claim <id>) or reject each assumption:")
            (doseq [id (:person r)] (println (doc-line n id)))
            (doseq [l (held-lines n r)] (println l))
            (System/exit 3))

        (fail! 1 (str "design: " (or (:error r) "the judge answered nothing it was asked")))))))

;; ── accept ───────────────────────────────────────────────────────────────────

(defn- accept-in-project!
  "Accept `claim` for the change at `cwd` that no workstream holds: read as the implementation
   review reads it, written to the project's fabric ledger."
  [cwd claim]
  (let [given (or (some-> cwd str) (System/getProperty "user.dir"))
        [project worktree] (or (nido-design/coords (or (lifecycle/worktree-from-cwd given) given))
                               (fail! 2 "accept: this directory belongs to no project nido knows"))
        r       (impl/read-change! {:project project :worktree (str worktree)})
        reading (:tip r)
        row     (when-not (:error r) ((by-node reading) (str claim)))]
    (cond
      (:error r)              (fail! 1 (str "accept: " (:error r)))
      (not (:assumption row)) (fail! 2 (str "accept: " claim " is not an assumption the change reads"))
      :else (println (str "accepted " claim ": "
                          (count (ev/accept-in-project! project reading (str claim))) " record(s) written")))))

(defn- accept-in-ws!
  "Accept `claim` on the workstream `ws-id`, at the digest its design reads now."
  [project ws-id worktree claim]
  (let [{:keys [design intent]} (records-of project ws-id)
        reading (ev/read! project ws-id worktree intent design false)
        row     ((by-node reading) (str claim))]
    (cond
      (not= :read (:status reading)) (fail! 1 (str "accept: " (:error reading)))
      (not (:assumption row))        (fail! 2 (str "accept: " claim " is not an assumption the design reads"))
      :else (println (str "accepted " claim ": "
                          (count (ev/accept! project ws-id reading (str claim))) " record(s) written")))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  accept-cmd
  "Record the person's acceptance of the assumption `:claim` — and of every finding open against
   it — as residual risk, at the digest the design reads now."
  [& args]
  (let [{:keys [cwd claim]} (opts-of args)
        _       (when-not claim (fail! 2 "accept: name the assumption, :claim <id>"))]
    (if-let [{:keys [project ws-id worktree]} (saying-unread "nido:design:accept" #(resolve-ws cwd))]
      (accept-in-ws! project ws-id worktree claim)
      (accept-in-project! cwd claim))))

;; ── implementation review ────────────────────────────────────────────────────

(defn- slice-batch
  "The batch a drain slice's review holds it to — `{:plan p :instances [...] :rulings {...}}`, the
   plan it was started from as it holds it now (`drain/batch-held`), with what the coordinator ruled
   on the instances it met misfits at (`drain/rulings`) — or nil for a workstream that is no slice,
   or one whose drain or plan cannot be read."
  [project ws-id]
  (let [w (try (ws/read-ws project ws-id) (catch Exception _ nil))]
    (when (and w (drain/slice? w))
      (let [d    (some->> (drain/drain-of w) (ws/read-ws project))
            n    (:plan (drain/slice-birth w))
            plan (when d (first (filter #(= n (:seq %)) (drain/plans d))))]
        (when plan {:plan n :instances (drain/batch-held d plan) :rulings (drain/rulings d ws-id)})))))

(defn- review-entry
  "The :review entry a finished review `r` writes, citing the design it was judged under where the
   workstream holds one and, for a drain slice, the batch it held the slice to: its plan and the
   instances it held then."
  [r run-id design batch]
  (cond-> {:format      :fabric-review
           :status      (:status r)
           :base        (str (get-in r [:change :base]))
           :rounds      (long (:rounds r))
           :run-id      run-id
           :at-stake    (vec (:at-stake r))
           :live        (vec (:live r))
           :unaccounted (vec (get-in r [:agenda :unaccounted]))
           :agent       (mapv #(select-keys % [:id :why :because :statement :owner :reads :where]) (:agent r))
           :fixer       (mapv :id (:fixer r))
           :person      (vec (:person r))
           :judged      (long (:judged r 0))
           :dropped     (long (:dropped r 0))}
    (seq (:pre-existing r))    (assoc :pre-existing (count (:pre-existing r))
                                      :pre-existing-at (impl/pre-existing-path (:project r) run-id))
    (:error r)                 (assoc :error (str (:error r)))
    (:fukan r)                 (assoc :fukan (:fukan r))
    batch                      (assoc :batch (select-keys batch [:plan :instances]))
    design                     (assoc :design {:seq (:seq design)})))

(def ^:private owed-line
  {:disputed    "the fixer disputes it: amend the design, or say why the code is wrong"
   :compound    "split it: it says more than one checkable thing"
   :unanswered  "its rule gave no answer"
   :waiting     "it waits on a premise that is not met"
   :unaccounted "declare it in the design, or make it private"
   :unresolved  "the design names code nothing answers to: write it, or take the name out of the design"
   :gap         "the design is missing this claim: add it, then review again"
   :stale       "the reading no longer produces it, nor the generic it is an instance of: restore what it names, or record a misfit for the drain's coordinator (bb nido:drain:misfit :instance … :note …)"})

(defn- print-review! [r]
  (println (str "implementation review: " (name (:status r)) " after " (:rounds r) " reading(s) — "
                (count (:at-stake r)) " claim(s) at stake, " (count (:live r)) " live, "
                (:judged r 0) " judgement(s) recorded"
                (when (pos? (:dropped r 0)) (str ", " (:dropped r) " defect(s) out of the design's scope"))))
  (when-let [e (:error r)] (println (str "  " e)))
  (when (seq (:pre-existing r))
    (println (str "  " (count (:pre-existing r)) " claim(s) at stake fail on main too — main's, not this change's,"
                  " and owed by nobody here: " (impl/pre-existing-path (:project r) (:run r)))))
  (when (seq (:left-role r))
    (println (str "  " (count (:left-role r)) " instance(s) of the batch left their role — the change took"
                  " their player out of what the generic is about, so they are discharged here and the"
                  " drain reads them on main once it lands: " (str/join ", " (:left-role r)))))
  (when (seq (:agent r))
    (println "owed by this workstream's agent:")
    (doseq [{:keys [id why because statement where]} (:agent r)]
      (println (str "  " (if statement (str statement " (" where ")") id)
                    "\n      → " (owed-line why (name why))
                    (when because (str "\n      " because))))))
  (when (seq (:fixer r))
    (println "still broken after the fixer's rounds:")
    (doseq [id (:fixer r)] (println (str "  " id))))
  (when (seq (:person r))
    (println "owed by the person — accept (bb nido:design:accept :claim <id>) or reject each assumption:")
    (doseq [id (:person r)] (println (str "  " id))))
  ;; the fabric's laws are a reading: shown, never owed, and no exit code moves on them
  (when-let [laws (:laws r)]
    (doseq [l (ev/law-lines laws)] (println l))))

(def ^:dynamic *end-retry-sleep-ms*
  "How long a review waits between attempts to end its stream. Bound shorter by tests only."
  2000)

(def ^:dynamic *end-retry-ms*
  "How long a review keeps trying to end its stream before it leaves it to intake's sweep. Bound
   shorter by tests only."
  (* 3 60 1000))

(defn- attempt-within
  "Call `f` on a daemon thread and answer nil when it returns, the exception when it throws, or a
   timeout exception when it has done neither within `ms` — a core that took the connection and
   never answers is waited on no longer than that. The thread left waiting is a daemon, so it
   never keeps the process alive."
  [f ms]
  (let [p (promise)
        t (doto (Thread. ^Runnable (bound-fn [] (deliver p (try (f) nil (catch Throwable e e)))))
            (.setDaemon true)
            (.start))
        r (deref p (max 0 (long ms)) ::timeout)]
    (if (= ::timeout r)
      (do (.interrupt t) (ex-info "the core did not answer the end in time" {:timeout-ms ms}))
      r)))

(defn- end-stream!
  "End loop stream `k` with terminal `status`, its queued records flushed first when they can be:
   a flush that throws or times out never skips the end. An end the core cannot take — a restart,
   an error, no answer at all — is tried again under the one command key `end-loop!` sends, so a
   retry whose first attempt landed is answered, not made twice, for up to `*end-retry-ms*`, every
   attempt waited on no longer than what remains of it. Past that it says so on stderr and gives
   up: a review never hangs on a core it cannot reach, and the stream, under a claim no longer
   renewed, is ended :abandoned by intake's sweep (`review-impl/end-dead-loops!`).
   Answers whether the stream was ended."
  [k flush! status rounds]
  (try (flush! 30000) (catch Exception _ nil))
  (let [at    (str (java.time.Instant/now))
        start (System/currentTimeMillis)]
    (loop []
      (let [left (- *end-retry-ms* (- (System/currentTimeMillis) start))
            e    (attempt-within #(records/end-loop! k status at rounds) (max left 1000))]
        (cond
          (nil? e) true
          (>= (- (System/currentTimeMillis) start) *end-retry-ms*)
          (do (binding [*out* *err*]
                (println (str "nido: the review could not end its loop stream " k " " (name status)
                              " (" (ex-message e) ") — intake's sweep will end it")))
              false)
          :else (do (Thread/sleep (long *end-retry-sleep-ms*)) (recur)))))))

(def ^:dynamic *release-wait-ms*
  "How long a review whose work is done waits for its claim's release before it goes on without
   it. Bound shorter by tests only."
  60000)

(defn- letting-go
  "Call `(claim body)` — `claim` holding a claim around `body` and releasing it after — on a daemon
   thread, and answer what it answers, rethrowing what it throws. Once `body` has finished, the
   release is waited on no longer than `*release-wait-ms*`: a core that took the connection and
   never answers cannot hold the review after its work is done. Past that it says so on stderr and
   answers what `body` did; the claim, no longer renewed, lapses at its lease."
  [claim body]
  (let [ran   (promise)
        outer (promise)
        outcome (fn [f] (try [:ok (f)] (catch Throwable t [:threw t])))
        unwrap  (fn [[tag v]] (if (= :threw tag) (throw v) v))
        inner   (fn [] (let [o (outcome body)] (deliver ran o) (unwrap o)))]
    (doto (Thread. ^Runnable (bound-fn [] (deliver outer (outcome #(claim inner)))))
      (.setDaemon true)
      (.start))
    (loop []
      (let [o (deref outer 250 ::pending)]
        (cond
          (not= ::pending o) (unwrap o)
          (realized? ran)
          (let [o (deref outer (long *release-wait-ms*) ::pending)]
            (if (not= ::pending o)
              (unwrap o)
              (do (binding [*out* *err*]
                    (println "nido: the core did not answer the review claim's release — it lapses at its lease"))
                  (unwrap @ran))))
          :else (recur))))))

(defn- under-claim
  "Run `f` with a progress function, holding the workstream's review claim and its loop stream —
   so the board says which round the review is in — when there is a workstream; plainly otherwise.
   Answers `f`'s value, or :refused when another holds the claim. A release the core never answers
   is waited on no longer than `*release-wait-ms*` (`letting-go`)."
  [project ws-id run-id target f]
  (if-not ws-id
    (f (fn [_]))
    (let [res (letting-go
                #(activity/with-claim project ws-id {:kind :diff-review :target target :run-id run-id} %)
                (fn []
                  (let [k (records/open-loop! project run-id {:ws (client/ws-key project ws-id) :kind :diff-review
                                                              :target target :started-at (str (java.time.Instant/now))
                                                              :pid (.pid (java.lang.ProcessHandle/current))})
                        {:keys [append! flush! close!]} (records/loop-appender k)
                        rounds (atom 0)]
                    (try
                      (let [r (try
                                (binding [launch/*loop-launch* {:project project :loop run-id}]
                                  ;; every launch the review makes keeps its record on this stream
                                  (f (fn [{:keys [round] :as p}]
                                       (reset! rounds round)
                                       (append! {:kind :progress :progress p}))))
                                (catch Throwable t
                                  ;; a review that throws still ends its stream, terminal, before
                                  ;; its claim goes: a stream left :running reads as a live review
                                  (try (end-stream! k flush! :failed @rounds)
                                       (catch Exception e (.addSuppressed t e)))
                                  (throw t)))]
                        ;; ended before the claim goes, or thrown: never a pass over a stream
                        ;; still :running
                        (end-stream! k flush! (:status r) @rounds)
                        r)
                      (finally (close!))))))]
      (if (activity/refused? res) :refused res))))

(defn- ws-of
  "The workstream of the session `worktree` is, or nil when it is none's; throws as
   `rcwd/known-owner` does when that could not be read."
  [worktree]
  (second (rcwd/known-owner worktree)))

(defn- review-cmd*
  "Review the change at `:cwd` (the working directory) on the fabric, record its :review on the
   workstream when there is one, print what is owed, and answer the exit code: 0 clear, 2 the agent owes, 3 the
   person does, 1 otherwise — and 1 whenever the workstream refused its :review entry, which is
   what the pipeline reads. Its reviewer is `launch/reviewer-for`'s: `:reviewer` on the command
   line, else the project's configured `:reviewer`, else the registry's default."
  [{:keys [cwd budget max-rounds reviewer fixer-model wall-clock]}]
  (let [given (or (some-> cwd str) (System/getProperty "user.dir"))
        [project worktree] (or (nido-design/coords (or (lifecycle/worktree-from-cwd given) given))
                               (fail! 2 "review: this directory belongs to no project nido knows"))
        ws-id   (saying-unread "nido:review:loop" #(ws-of worktree))
        design  (when ws-id (standing/governing-design project ws-id))
        ;; a drain slice is held to exactly its batch's instances: they must hold at its tip
        batch   (when ws-id (slice-batch project ws-id))
        run-id  (str "fabric-review-" (System/currentTimeMillis))
        dir     (str (fs/path (rf/project-fabric-dir project) "review" run-id))
        chg     (impl/change (str worktree))
        ;; the :review entry is appended while the claim is still held: released first, a review
        ;; that started after this one could record its finding, and this older one land on top of it.
        ;; Held is asked of the core at the append, under its lock: a run paused past its lease
        ;; keeps running until the core's refusal reaches it, so its own view cannot fence it
        record! (fn [r]
                  (or (nil? ws-id)
                      (try
                        (let [res (ws/append-entry-holding-claim! project ws-id run-id {:kind :review}
                                                                  (pr-str (review-entry r run-id design batch)))]
                          (if (:refused res)
                            (do (println (str "review: the :review entry was refused — " (pr-str res))) false)
                            true))
                        (catch Exception e
                          (println (str "review: the :review entry was refused — " (ex-message e)))
                          false))))
        held    (under-claim project ws-id run-id {:base (:base chg)}
                  (fn [progress]
                    (let [r (impl/review! {:project project :ws-id ws-id :worktree (str worktree) :design design
                                           :run run-id :dir dir :must-hold (:instances batch)
                                           :rulings (:rulings batch) :budget budget :progress progress
                                           :reviewer (launch/reviewer-for reviewer (:reviewer (nido-project/get-project (name project))))
                                           :fixer-model fixer-model
                                           :max-rounds (some-> max-rounds long)
                                           :wall-clock-ms (launch/budget-ms! (or (some-> wall-clock str) run-wall-clock))})]
                      (assoc r ::recorded? (record! r)))))]
    (when (= :refused held)
      (fail! 1 "review: another review of this workstream is running — follow it on the board"))
    (print-review! held)
    ;; a passing review the workstream did not record passes nothing: the pipeline reads the entry
    (let [r held recorded? (::recorded? held)]
      (if recorded? (case (:status r) (:clean :converged) 0 :agent 2 :person 3 1) 1))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  review-cmd
  "The `nido:review:loop` entry point: `review-cmd*` over the command line, exiting with its code."
  [& args]
  (System/exit (review-cmd* (opts-of args))))

(defn- run-review!
  "Run `bb nido:review:loop` on `worktree` as a process of its own, its output shown as it comes, and
   answer its exit code."
  [worktree]
  (let [config (or (System/getProperty "babashka.config") (str (fs/path (pcore/nido-source-dir) "bb.edn")))]
    (:exit (plaunch/sh! {:dir worktree :out :inherit :err :inherit
                         ;; the review keeps its own wall clock; this only outlasts it
                         :timeout-ms (+ (launch/budget-ms! run-wall-clock) (* 2 job-margin-ms))}
                        "bb" "--config" config "nido:review:loop" ":cwd" worktree))))

(defn- unsearched-in
  "Why no review stands for the change `worktree` holds, as `{:why :outcome}` — the outcome read,
   nil where the change has none — or nil when one does. A change
   or outcome that cannot be read — jj reads no plain git worktree — is not known to be searched, so
   it answers why too, with `:unread? true`."
  [project worktree]
  (try
    (let [outcome (impl/outcome-of project worktree (impl/change worktree))]
      (when-let [why (impl/unsearched outcome)]
        {:why why :outcome outcome}))
    (catch Exception e
      {:why     (str "no review of the change can be read (" (str/trim (or (ex-message e) (str (class e)))) ")")
       :unread? true})))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  review-first!
  "See to it that a review has searched the change the worktree at `cwd` holds, as it is, before that
   change goes on to land: nil when one has, or when `cwd` is no project's. When none has, or whether
   one has cannot be read, the review runs here, once, and the outcome is read again for the change
   as the review left it, since its fixer may have edited it. `{:refused :way-out}` when it did not
   end clear or still shows no search of the change, with `:unanswered? true` where that says nothing
   of the change: no search of the change as it now is stands, and this review left no outcome for it
   that names something owed. The exit code does not tell: the verb also exits 2 when its Job never
   ran. Whether the change is clear is the landing check's to say."
  [cwd]
  (when-let [[project worktree] (nido-design/coords (or (lifecycle/worktree-from-cwd cwd) cwd))]
    (let [worktree (str worktree)
          unread   (str "a review reads a change through jj: make `jj log` work in " worktree
                        ", or land the change from a jj workspace that holds it")]
      (when-let [{:keys [why outcome]} (unsearched-in project worktree)]
        (println (str "review first · " why " — running bb nido:review:loop before landing"))
        (flush)
        (let [exit  (run-review! worktree)
              still (unsearched-in project worktree)
              left  (:outcome still)
              ;; an outcome that stood before this run is no word of this run's
              owed? (and (not= left outcome) (contains? #{:agent :person} (:status left)))
              unanswered? (and still (not owed?))]
          (cond
            (not (zero? exit))
            (cond-> {:refused (str "the review the change needed before landing did not end clear (exit " exit ")"
                           (when (:unread? still) (str ": " (:why still))))
                     :way-out (cond
                                (:unread? still) unread
                                unanswered?      "nothing was found out about the change: clear what stopped the review, shown above, then land again"
                                :else            "settle what the review names above, then land again")}
              unanswered? (assoc :unanswered? true))

            still
            ;; it ended with nothing owed, yet no outcome shows a search of the change as it now is
            {:refused     (str "the change was reviewed, and still " (:why still))
             :way-out     (if (:unread? still)
                            unread
                            "the change moved while it was reviewed, or its outcome cannot be read: finish any edit, then land again")
             :unanswered? true}))))))
