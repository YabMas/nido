(ns nido.review.launch-test
  "Launching a reviewer: who judges, through the one-shot seam, with its stand-in and retries."
  (:require
   [nido.test.launches :as launches]
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.records :as records]
   [nido.platform.core]
   [nido.platform.project]
   [nido.review.launch :as launch]))

;; ── Which agent judges ──────────────────────────────────────────────────────

(deftest a-run-names-its-reviewer-before-its-project-does
  (is (= (agent/default-agent) (launch/reviewer-for nil nil)) "the registry's default when nobody says")
  (is (= :claude (launch/reviewer-for nil :claude)) "the project's :reviewer")
  (is (= :codex (launch/reviewer-for "codex" :claude)) "the run's own choice wins")
  (is (= :claude (launch/reviewer-for 'claude nil)) "however a command line spells it"))

(deftest a-misspelled-reviewer-is-refused-rather-than-read-as-the-default
  (let [e (try (launch/reviewer-for nil :cladue) nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :unknown-reviewer (:reason (ex-data e))))
    (is (str/includes? (ex-message e) "claude, codex") "and says what it would accept")))

(deftest the-second-reader-is-another-agent
  (is (= :claude (launch/other-reviewer :codex)))
  (is (= :codex (launch/other-reviewer :claude))))

(deftest which-reviewers-can-run-commands
  (is (launch/executes? :codex))
  (is (not (launch/executes? :claude)))
  (is (not (launch/executes? nil)) "a reading nobody can place observed nothing")
  (is (= "/r/x.log" (launch/log-of "/r/x.log" {:reviewer :codex})))
  (is (= "/r/x-claude.log" (launch/log-of "/r/x.log" {:reviewer :claude :instead-of :codex}))
      "a stand-in streams beside the log of the reviewer it replaced"))

;; ── what a reviewer's log shows, through its adapter ───────────────────────

(deftest a-tool-failure-and-refused-reads-are-read-by-the-agent-that-wrote-the-log
  (let [dir   (fs/create-temp-dir)
        write (fn [n s] (let [f (str (fs/path dir n))] (spit f s) f))
        codex-fail (write "c.log" "exec\n/bin/zsh -lc 'x' in /t\n exited 1 in 12ms:\n")
        claude-den (write "a.log" (str "{\"type\":\"result\",\"is_error\":false,\"permission_denials\":"
                                       "[{\"tool_name\":\"Read\",\"tool_input\":{\"file_path\":\"/svc/a.clj\"}}]}\n"))]
    (is (launch/tool-failed? :codex codex-fail))
    (is (not (launch/tool-failed? :claude codex-fail))
        "each reviewer's stream is read in its own format")
    (is (launch/tool-failed? :claude claude-den))
    (is (not (launch/tool-failed? :nobody claude-den)) "no installed agent grounds nothing")
    (is (not (launch/tool-failed? :claude nil)))
    (is (= ["/svc/a.clj"] (launch/refused-paths :claude claude-den)))
    (is (= [] (launch/refused-paths :codex codex-fail)))
    (is (= [] (launch/refused-paths :claude nil)))
    (is (= "exited 1 in 12ms:" (launch/last-line codex-fail :codex)))
    (is (nil? (launch/last-line nil)))))

;; ── what a reviewer may read ────────────────────────────────────────────────

(deftest read-roots-are-the-registered-checkouts-and-the-run-dir
  (let [tmp (str (fs/create-temp-dir))
        a   (str (fs/create-dirs (fs/path tmp "a")))
        run (str (fs/create-dirs (fs/path tmp "run")))]
    (with-redefs [nido.platform.core/nido-root (constantly (str tmp "/no-nido"))
                  nido.platform.project/list-projects
                  (constantly {"read-roots-a" {:directory a} "gone" {:directory (str tmp "/missing")}})]
      (is (= [a run] (launch/read-roots (str run "/round-1.log")))
          "a project whose checkout is gone adds nothing"))
    (with-redefs [nido.platform.core/nido-root (constantly (str tmp "/no-nido"))
                  nido.platform.project/list-projects (fn [] (throw (ex-info "unreadable" {})))]
      (is (= [run] (launch/read-roots (str run "/round-1.log")))
          "an unreadable registry never fails the review"))))

(defn- git! [dir & args]
  (apply p/shell {:dir (str dir) :out :string :err :string}
         "git" "-c" "user.email=t@t" "-c" "user.name=t" args))

(deftest a-reviewer-launched-over-a-second-repos-worktree-may-read-it-and-the-ledgers
  ;; BR-7085: a worktree added by hand BESIDE the registered checkout, and the workstream's ledger
  ;; entries, were refused on every read, and six claims went out unchecked.
  (let [home (str (fs/create-temp-dir))
        svc  (str (fs/create-dirs (fs/path home "Code" "document-service")))
        wt   (str (fs/path home "Code" "document-service-br-7085"))
        loose (str (fs/create-dirs (fs/path home "Code" "unregistered" "src")))
        nido (str (fs/create-dirs (fs/path home ".nido")))
        projects (str (fs/create-dirs (fs/path nido "projects")))
        runs (str (fs/create-dirs (fs/path nido "runs")))
        run  (str (fs/create-dirs (fs/path runs "design-loop-1")))
        brian (str (fs/create-dirs (fs/path home "Code" "brian")))
        _ (do (git! svc "init" "-q" "-b" "main")
              (git! svc "commit" "-q" "--allow-empty" "-m" "root")
              (git! svc "worktree" "add" "-q" "-b" "fix/BR-7085" wt)
              (git! (fs/parent loose) "init" "-q"))
        prompt (str "Claims rest on ~/Code/document-service-br-7085/src/document_service/html_math.clj:41"
                    " and on " loose "/a.clj:3; entry 145 is under ~/.nido/projects.")
        canon (comp str fs/canonicalize)]
    (with-redefs [launch/home-dir (constantly home)
                  nido.platform.core/nido-root (constantly nido)
                  nido.platform.project/list-projects
                  (constantly {"read-roots-brian" {:directory brian}
                               "read-roots-conversion" {:directory svc}})]
      (let [roots (set (map canon (launch/read-roots (str run "/round-1.log") prompt)))]
        (testing "the worktree beside the registered checkout, which git names"
          (is (contains? roots (canon wt))))
        (testing "a repo nido does not drive, because the prompt names a file in it"
          (is (contains? roots (canon (fs/parent loose))))
          (is (= [(str (fs/parent loose))] (launch/cited-repos (str loose "/a.clj:3")))))
        (testing "the ledgers and runs it is asked to cite"
          (is (contains? roots (canon projects)))
          (is (contains? roots (canon runs))))
        (is (contains? roots (canon brian))))
      (testing "the launched reviewer is handed every one of them as readable, read-only"
        (let [seen (atom nil)]
          (with-redefs [agent/launch! (launches/as-answer (fn [call] (reset! seen call) {:status :answered :exit-code 0}))]
            (launch/run-reviewer! {:reviewer :claude :cwd brian :prompt prompt
                                   :schema-path (doto (str run "/s.json") (spit "{}"))
                                   :out-path (str run "/out.json") :log-path (str run "/round-1.log")}))
          (is (= :read-only (:tools @seen)))
          (is (= :claude (:agent @seen)))
          (is (= "{}" (:schema @seen)) "the schema's text")
          ;; compared canonically, as the roots are above: git names a worktree by its real path,
          ;; which on macOS is under /private/tmp where the temp dir is /tmp
          (is (contains? (set (map canon (:readable @seen))) (canon wt)) "the second repo's worktree")
          (is (contains? (set (map canon (:readable @seen))) (canon projects)) "the workstream's ledger entries"))))))

(deftest a-reviewer-whose-log-cannot-be-reset-is-a-failed-launch-not-a-throw
  (let [dir  (fs/create-temp-dir)
        logs (str (fs/create-dirs (fs/path dir "logs")))
        log  (str (fs/path logs "round-1.log"))]
    (spit log "an earlier attempt\n")
    (p/shell "chmod" "555" logs)
    (try
      (let [r (launch/run-reviewer! {:reviewer :claude :cwd (str dir) :prompt "p"
                                     :schema-path (doto (str (fs/path dir "s.json")) (spit "{}"))
                                     :out-path (str (fs/path dir "out.json")) :log-path log
                                     :budget "1m"})]
        (is (= -1 (:exit r)) "answered as a launch that could not be made"))
      (finally (p/shell "chmod" "755" logs)))))

;; ── run-reviewer!: stand-in, retries, the clock ────────────────────────────

(def quota {:signal :usage-limit :message "ERROR: You've hit your usage limit. try again at Sep 7th."})
(def capacity {:signal :capacity :message "ERROR: Selected model is at capacity."})
(def degenerate {:signal :degenerate-output :message "string too long"})
(def credential {:signal :unauthorized :message "401 Unauthorized"})

(defn- attempted
  "`run-reviewer!` (`opts` over defaults) with `launch!` answering each call by agent from
   `answers` ({agent [report …]}, the last repeated) — :answered, or {:unavailable u}, or a whole
   report. Returns the result, the calls [agent log-file budget], and the waits slept."
  ([answers] (attempted answers {}))
  ([answers opts]
   (let [dir   (str (fs/create-temp-dir))
         left  (atom answers)
         calls (atom [])
         slept (atom [])]
     (with-redefs [agent/launch!       (launches/as-answer (fn [{a :agent :keys [out-file budget]}]
                                         (swap! calls conj [a (str (fs/file-name out-file)) budget])
                                         (let [[r & more] (get @left a [:answered])]
                                           (when more (swap! left assoc a more))
                                           (cond (= :answered r) {:status :answered :exit-code 0
                                                                  :usage {:total 7}}
                                                 (:status r)     r
                                                 :else {:status :unavailable :exit-code 1
                                                        :unavailable (:unavailable r)}))))
                   launch/sleep!       #(swap! slept conj %)]
       (assoc (launch/run-reviewer! (merge {:cwd dir :prompt "p"
                                            :schema-path (doto (str dir "/s.json") (spit "{}"))
                                            :out-path (str dir "/o.json")
                                            :log-path (str dir "/stack-round-1.log")}
                                           opts))
              :calls (mapv (partial take 2) @calls) :budgets (mapv #(nth % 2) @calls) :slept @slept)))))

(deftest a-run-that-names-no-reviewer-is-judged-by-the-default
  (let [{:keys [exit judged-by calls usage]} (attempted {})]
    (is (zero? exit))
    (is (= [[(agent/default-agent) "stack-round-1.log"]] calls))
    (is (= {:reviewer (agent/default-agent) :executes? (agent/executes? (agent/default-agent))} judged-by))
    (is (= {:total 7} usage) "the report's token usage, for the probe")))

(deftest an-agent-out-of-quota-hands-the-review-to-its-stand-in
  (let [{:keys [exit log-path judged-by calls]} (attempted {:codex [{:unavailable quota}]})]
    (is (= [[:codex "stack-round-1.log"] [:claude "stack-round-1-claude.log"]] calls)
        "beside codex's log, never over it — that log holds why claude ran")
    (is (zero? exit))
    (is (str/ends-with? log-path "stack-round-1-claude.log"))
    (is (= {:reviewer :claude :executes? false :instead-of :codex :because (:message quota)} judged-by))))

(deftest a-usage-limit-keeps-the-limit-the-launch-read
  (let [limit {:type "seven_day" :resets-at-ms 1795932000000}
        {:keys [usage-limit result-text]}
        (attempted {:claude [{:status :unavailable :exit-code 1 :unavailable quota
                              :usage-limit limit :result-text "weekly limit"}]}
                   {:reviewer :claude})]
    (is (= limit usage-limit) "the reset, as data, is what the round's stop names")
    (is (= "weekly limit" result-text))))

(deftest only-a-quota-is-stood-in-for
  (let [{:keys [exit calls unavailable]} (attempted {:codex [{:unavailable credential}]})]
    (is (= [[:codex "stack-round-1.log"]] calls) "a stand-in would hide the broken login")
    (is (= 1 exit))
    (is (= credential unavailable)))
  (let [{:keys [calls unavailable]} (attempted {:codex [{:status :failed :exit-code 1}]})]
    (is (= [[:codex "stack-round-1.log"]] calls) "a failure nothing classifies is this run breaking")
    (is (nil? unavailable)))
  (let [{:keys [calls]} (attempted {:claude [{:unavailable quota}]} {:reviewer :claude})]
    (is (= [[:claude "stack-round-1.log"]] calls) "claude has no stand-in")))

(deftest a-capacity-refusal-is-retried-on-the-same-reviewer
  (let [{:keys [exit unavailable calls slept]} (attempted {:codex [{:unavailable capacity} :answered]})]
    (is (zero? exit))
    (is (nil? unavailable))
    (is (= [[:codex "stack-round-1.log"] [:codex "stack-round-1.log"]] calls))
    (is (= 1 (count slept)) "after a backoff"))
  (let [{:keys [exit unavailable calls slept]} (attempted {:codex [{:unavailable capacity}]})]
    (is (= 1 exit))
    (is (= 3 (count calls)) "bounded")
    (is (= 2 (count slept)))
    (is (= capacity unavailable) "reported as the vendor's line")))

(deftest a-degenerate-reply-is-re-sampled-once-at-once
  (let [{:keys [exit calls slept]} (attempted {:codex [{:unavailable degenerate} :answered]})]
    (is (zero? exit))
    (is (= 2 (count calls)))
    (is (= [0] slept)))
  (let [{:keys [unavailable calls]} (attempted {:codex [{:unavailable degenerate}]})]
    (is (= 2 (count calls)) "once: not re-sampled forever")
    (is (= :degenerate-output (:signal unavailable)))))

(deftest only-a-transient-signal-is-retried
  (let [{:keys [calls slept]} (attempted {:codex [{:unavailable credential} :answered]})]
    (is (= 1 (count calls)))
    (is (empty? slept))))

(def stalled {:signal :stalled :message "codex was stopped: it wrote nothing for 15m"})

(deftest a-stalled-judge-is-relaunched-once-at-once
  (let [{:keys [exit timed-out calls slept]} (attempted {:codex [{:unavailable stalled} :answered]})]
    (is (zero? exit))
    (is (not timed-out))
    (is (= [[:codex "stack-round-1.log"] [:codex "stack-round-1.log"]] calls))
    (is (= [0] slept))))

(deftest a-judge-that-stalls-again-is-stood-in-for
  (let [{:keys [exit judged-by calls]} (attempted {:codex [{:unavailable stalled}]})]
    (is (zero? exit))
    (is (= [[:codex "stack-round-1.log"] [:codex "stack-round-1.log"] [:claude "stack-round-1-claude.log"]]
           calls))
    (is (= {:reviewer :claude :executes? false :instead-of :codex :because (:message stalled)} judged-by))))

(deftest a-stall-nothing-recovered-is-answered-as-the-clock
  (let [{:keys [timed-out unavailable calls] why :stalled}
        (attempted {:claude [{:unavailable stalled}]} {:reviewer :claude})]
    (is (= 2 (count calls)) "relaunched once; claude has no stand-in")
    (is timed-out "the round's outcome is the clock's, never a reviewer its vendor refused")
    (is (= (:message stalled) why))
    (is (nil? unavailable))))

(deftest a-judge-launches-under-its-idle-clock
  (let [idles (atom [])
        dir   (str (fs/create-temp-dir))]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [idle]}] (swap! idles conj idle) {:status :answered :exit-code 0}))]
      (launch/run-reviewer! {:cwd dir :prompt "p" :schema-path (doto (str dir "/s.json") (spit "{}"))
                             :out-path (str dir "/o.json") :log-path (str dir "/r.log")}))
    (is (= [launch/judge-idle] @idles))))

(deftest a-stall-is-not-relaunched-once-the-deadline-leaves-nothing
  (let [dir   (str (fs/create-temp-dir))
        log   (str dir "/r.log")
        calls (atom 0)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [out-file]}]
                                  (swap! calls inc)
                                  (spit out-file "hung here")
                                  (Thread/sleep 300)
                                  {:status :unavailable :exit-code 143 :unavailable stalled}))]
      (let [r (binding [launch/*deadline-ms* (+ (System/currentTimeMillis) 200)]
                (launch/run-reviewer! {:reviewer :codex :cwd dir :prompt "p"
                                       :schema-path (doto (str dir "/s.json") (spit "{}"))
                                       :out-path (str dir "/o.json") :log-path log}))]
        (is (= 1 @calls) "neither the relaunch nor the stand-in")
        (is (:timed-out r))
        (is (fs/exists? log) "nothing was relaunched over it")))))

(deftest a-relaunch-keeps-the-stalled-transcript-aside
  (let [dir (str (fs/create-temp-dir))
        log (str dir "/r.log")
        n   (atom 0)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [out-file]}]
                                  (spit out-file (str "attempt " (swap! n inc)))
                                  (if (= 1 @n)
                                    {:status :unavailable :exit-code 143 :unavailable stalled}
                                    {:status :answered :exit-code 0})))
                  launch/sleep! (fn [_])]
      (launch/run-reviewer! {:reviewer :codex :cwd dir :prompt "p"
                             :schema-path (doto (str dir "/s.json") (spit "{}"))
                             :out-path (str dir "/o.json") :log-path log}))
    (is (= "attempt 1" (slurp (str dir "/r-stalled.log"))) "where the stream hung")
    (is (= "attempt 2" (slurp log)))))

(deftest a-judge-killed-on-its-budget-while-working-is-not-relaunched
  (let [{:keys [timed-out unavailable calls budgets]}
        (attempted {:codex [{:status :timed-out :exit-code 143}]} {:budget "2m"})]
    (is timed-out)
    (is (nil? unavailable))
    (is (= [[:codex "stack-round-1.log"]] calls))
    (is (= ["120s"] budgets) "one launch, under the budget it was given")))

(deftest a-killed-judge-names-the-clock-that-killed-it
  (is (= :budget (:killed-on (attempted {:codex [{:status :timed-out :exit-code 143}]} {:budget "2m"})))
      "its own budget, which the deadline left whole")
  (is (= :wall-clock (:killed-on (binding [launch/*deadline-ms* (+ (System/currentTimeMillis) 60000)]
                                   (attempted {:codex [{:status :timed-out :exit-code 143}]}
                                              {:budget "2m"}))))
      "the run's wall clock, which had cut its budget")
  (is (str/includes? (binding [launch/*deadline-source* :turn-deadline]
                       (launch/killed-line "codex" :wall-clock))
                     "core turn's deadline")
      "a wall clock the turn's deadline cut says so")
  (is (= "codex was killed on its launch :budget" (launch/killed-line "codex" :budget))))

(deftest a-judge-runs-under-the-default-budget-cut-to-the-deadline
  (is (= ["1800s"] (:budgets (attempted {}))) "judge-budget when the caller names none")
  (is (= ["3600s"] (:budgets (attempted {} {:budget "60m"}))) "the caller's, when it names one")
  (let [[b] (binding [launch/*deadline-ms* (+ (System/currentTimeMillis) 60000)]
              (:budgets (attempted {})))]
    (is (<= 55 (parse-long (str/replace b "s" "")) 60) "cut to what the deadline leaves")))

(deftest a-judge-past-the-deadline-is-not-launched
  (let [{:keys [timed-out exit calls]}
        (binding [launch/*deadline-ms* (- (System/currentTimeMillis) 1)] (attempted {}))]
    (is timed-out)
    (is (= -1 exit))
    (is (empty? calls))))

(deftest a-reviewer-stopped-with-the-claim-answers-the-lapse-not-the-clock
  (let [{:keys [lapsed timed-out calls]} (attempted {:codex [{:status :lapsed :exit-code -1 :lapsed? true}]}
                                                    {:reviewer :codex})]
    (is lapsed)
    (is (not timed-out) "no budget was reached")
    (is (= 1 (count calls)) "and nothing stands in for it: no launch runs under a lapsed claim")))

;; ── which attempt each launch is ────────────────────────────────────────────

(def ^:private stalled {:signal :stalled :message "codex was stopped: it wrote nothing for 15m"})

(defn- kept-launches
  "`run-reviewer!` over `opts` with each agent's calls answered from `answers` as `attempted`
   does, every report naming a conversation of its own, each kept as launch! keeps a launch's
   record (`keep-launch!`): the records it kept, as [attempt conversation provider]."
  [answers opts]
  (let [dir  (str (fs/create-temp-dir))
        left (atom answers)
        n    (atom 0)
        kept (atom [])]
    (with-redefs [agent/launch!        (fn [{a :agent ll :loop-launch}]
                                         (let [[r & more] (get @left a [:answered])
                                               conv (str "conv-" (swap! n inc))
                                               _ (when more (swap! left assoc a more))
                                               report (if (= :answered r)
                                                        {:status :answered :exit-code 0 :agent a :session-id conv}
                                                        {:status :unavailable :exit-code 1 :agent a :session-id conv
                                                         :unavailable (:unavailable r)})
                                               answer {:answer :succeeded :job "j" :output report}]
                                           (when ll (#'agent/keep-launch! ll a answer 0 1))
                                           answer))
                  records/append-loop! (fn [k [r]] (swap! kept conj [k r]) true)
                  launch/sleep!        (fn [_])]
      (launch/run-reviewer! (merge {:cwd dir :prompt "p"
                                    :schema-path (doto (str dir "/s.json") (spit "{}"))
                                    :out-path (str dir "/o.json")
                                    :log-path (str dir "/stack-round-1.log")}
                                   opts))
      @kept)))

(def ^:private a-loop {:project :nido :loop "review-9" :stage :review :round 3 :role :review-judge})

(deftest each-attempt-a-reviewer-makes-keeps-a-record-of-its-own
  (let [kept (kept-launches {:codex [{:unavailable capacity} {:unavailable quota}]}
                            {:reviewer :codex :loop-launch a-loop})]
    (is (= [[:first "conv-1" :codex] [:retry "conv-2" :codex] [:stand-in "conv-3" :claude]]
           (map (fn [[_ r]] ((juxt :attempt :conversation :provider) r)) kept))
        "a transient retry and a stand-in each name the attempt they were and their own conversation")
    (is (every? (fn [[k r]] (and (= "loop:nido/review-9" k) (= ["review-9" :review 3 :review-judge]
                                                  ((juxt :loop :stage :round :role) r))))
                kept)
        "on the loop, stage, round and role the caller handed"))
  (is (= [:first :relaunch]
         (map (comp :attempt second)
              (kept-launches {:codex [{:unavailable stalled} :answered]}
                             {:reviewer :codex :loop-launch a-loop})))
      "a stall's is a relaunch"))

(deftest a-reviewer-no-loop-launches-keeps-no-record
  (is (empty? (kept-launches {:codex [{:unavailable quota}]} {:reviewer :codex}))
      "the probe hands no loop launch, and neither its launch nor its stand-in keeps one"))

(deftest an-aborted-judge-reads-timed-out
  ;; [review-runs-inside-a-wall-clock] [one-job-machine]: a launch the dispatcher Aborted — its
  ;; budget spent as the core counts it, seen before the Attempt's own clock — reads :timed-out,
  ;; never as an ordinary failure, whether or not an Attempt's clock said so.
  (is (= :timed-out (:status (launch/answer-report {:answer :ended :job "j" :state :aborted} {:agent :claude}))))
  (is (= :timed-out (:status (launch/answer-report {:answer :ended :job "j" :state :aborted
                                                    :outcome {:ended :clock :clock :start-to-close}}
                                                   {:agent :claude}))))
  (is (= :failed (:status (launch/answer-report {:answer :ended :job "j" :state :cancelled} {:agent :claude})))
      "a cancelled one is no timeout"))
