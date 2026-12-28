(ns tasks.nido-session-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [babashka.fs :as fs]
   [babashka.process]
   [nido.coordinator.record.workstream]
   [nido.coordinator.work :as work]
   [nido.coordinator.record.session-events :as session-events]
   [nido.platform.launch]
   [nido.session.casualties :as casualties]
   [nido.session.fleet :as fleet]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as state]
   [tasks.nido-session :as task]))

;; ---------------------------------------------------------------------------
;; Fleet budget pre-flight
;;
;; The decision has to stay with the human, so what is tested here is that a
;; "no" actually stops the boot, and that a machine with room never asks.
;; ---------------------------------------------------------------------------

(def ^:private gb (* 1024 1024 1024))

(def ^:private busy-fleet
  [{:project "brian" :session "learning-goals" :bytes (* 3 gb) :candidate? false}
   {:project "brian" :session "stale-one"      :bytes (* 2 gb) :candidate? true
    :idle-ms (* 47 60 60 1000) :agent-seen-ms 1}])

(defn- with-fleet
  "Run f against a fixed fleet on a machine of the given size, with a human
   present who answers `answer`. Returns [result printed-output]."
  [{:keys [in-use machine answer]} f]
  (let [out (java.io.StringWriter.)]
    (with-redefs [fleet/snapshot    (fn [& _] busy-fleet)
                  fleet/in-use-bytes (fn [] in-use)
                  fleet/machine-bytes (fn [] machine)
                  task/interactive? (fn [] true)
                  task/confirm?     (fn [] answer)]
      (let [r (binding [*out* out] (f))]
        [r (str out)]))))

(deftest up-brings-a-persons-own-session-up-as-no-work
  (let [calls (atom [])]
    (with-redefs [lifecycle/up!          (fn [s o] (swap! calls conj [:up s o]))
                  state/session-home-dir (fn [_ _] "/tmp/home")]
      (binding [*out* (java.io.StringWriter.)]
        (task/up ":project" "brian" "refshot"))
      (is (= [[:up "refshot" {:project "brian" :wait false}]] @calls)
          "up! alone: no workstream, no runtime key but the one it is up under or its own name"))))

(deftest up-brings-a-held-session-up-on-its-workstreams-runtime
  ;; The workstream's key, not the session's own name, is what the session comes up under.
  (let [seen (atom [])]
    (with-redefs [lifecycle/up!          (fn [s o] (swap! seen conj [s (:runtime-key o)]))
                  state/session-home-dir (fn [_ _] "/tmp/home")
                  nido.coordinator.record.workstream/of-session
                  (fn [p s] (when (= [:brian "held"] [p s]) "ws-7"))]
      (binding [*out* (java.io.StringWriter.)]
        (task/up ":project" "brian" "held")
        (task/up ":project" "brian" "loose"))
      (is (= [["held" "ws-7"] ["loose" nil]] @seen)))))

(deftest up-refuses-a-workstream-and-names-the-activation
  (let [calls (atom [])]
    (with-redefs [lifecycle/up! (fn [s o] (swap! calls conj [:up s o]))]
      (let [out (with-out-str
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exit 1"
                                        (with-redefs [task/exit! (fn [c] (throw (ex-info (str "exit " c) {})))]
                                          (task/up ":project" "brian" "child-work" ":ws-id" "ws-child")))))]
        (is (str/includes? out "bb nido:activate :project brian :ws ws-child"))
        (is (= [] @calls) "nothing is provisioned")))))

(deftest destroy-destroys-the-session-it-is-named-once
  (let [calls (atom [])]
    (with-redefs [lifecycle/destroy! (fn [s o] (swap! calls conj [:destroy s o]))]
      (task/destroy ":project" "brian" "refshot")
      (is (= 1 (count @calls)) "one destroy of the session"))))

(deftest destroy-names-the-workstream-when-it-can-be-read-and-goes-ahead-when-it-cannot
  (let [calls (atom [])
        run   (fn [of-session & args]
                (reset! calls [])
                (with-redefs [lifecycle/destroy! (fn [s o] (swap! calls conj [s o]))
                              nido.coordinator.record.workstream/of-session of-session]
                  (with-out-str (apply task/destroy ":project" "brian" "refshot" args))))]
    (run (constantly "ws-7"))
    (is (= [["refshot" {:project "brian" :workstream "ws-7"}]] @calls))
    (let [said (run (fn [& _] (throw (ex-info "no core answers on its socket" {}))))]
      (is (= [["refshot" {:project "brian"}]] @calls) "the destroy goes ahead, only without the name")
      (is (str/includes? said "no core answers on its socket")))
    (run (fn [& _] (throw (ex-info "not asked" {}))) ":workstream" "ws-9")
    (is (= [["refshot" {:project "brian" :workstream "ws-9"}]] @calls))))

(deftest declining-the-budget-question-starts-nothing
  (let [started (atom [])]
    (with-redefs [lifecycle/up! (fn [s o] (swap! started conj [s o]))]
      (let [[_ out] (with-fleet {:in-use (* 34 gb) :machine (* 48 gb) :answer false}
                                #(task/up ":project" "brian" "another"))]
        (is (empty? @started) "a no must not boot the session")
        (is (str/includes? out "Aborted") "and says so plainly")
        (is (str/includes? out "would be session #3") "after showing what it would cost")
        (is (str/includes? out "brian/stale-one") "and what could be freed instead")))))

(deftest accepting-the-budget-question-boots-normally
  (let [started (atom [])]
    (with-redefs [lifecycle/up!            (fn [s o] (swap! started conj [s o]))
                  state/session-home-dir   (fn [_ _] "/tmp/home")
                  lifecycle/session-weight (fn [_ _] :heavy)]
      (let [[_ out] (with-fleet {:in-use (* 34 gb) :machine (* 48 gb) :answer true}
                                #(task/up ":project" "brian" "another"))]
        (is (= 1 (count @started)) "yes boots it")
        (is (str/includes? out "Session ready"))))))

(deftest a-machine-with-room-never-asks
  (let [asked (atom false)
        started (atom [])]
    (with-redefs [lifecycle/up!            (fn [s o] (swap! started conj [s o]))
                  state/session-home-dir   (fn [_ _] "/tmp/home")
                  lifecycle/session-weight (fn [_ _] :heavy)
                  fleet/snapshot           (fn [& _] busy-fleet)
                  fleet/in-use-bytes       (fn [] (* 12 gb))
                  fleet/machine-bytes      (fn [] (* 48 gb))
                  task/interactive?        (fn [] true)
                  task/confirm?            (fn [] (reset! asked true) false)]
      (let [out (java.io.StringWriter.)]
        (binding [*out* out] (task/up ":project" "brian" "another"))
        (is (false? @asked) "no question when the machine has room")
        (is (= 1 (count @started)) "and it just boots")
        (is (str/includes? (str out) "Fleet budget:") "the number is still shown")))))

(deftest an-already-live-session-is-never-questioned
  ;; `up` is idempotent and re-run just to refresh session-home artifacts. That
  ;; costs no memory, so it must not be charged for one.
  (let [asked (atom false)]
    (with-redefs [lifecycle/up!            (fn [_ _] nil)
                  state/session-home-dir   (fn [_ _] "/tmp/home")
                  lifecycle/session-weight (fn [_ _] :heavy)
                  fleet/snapshot           (fn [& _] busy-fleet)
                  fleet/in-use-bytes       (fn [] (* 40 gb))
                  fleet/machine-bytes      (fn [] (* 48 gb))
                  task/interactive?        (fn [] true)
                  task/confirm?            (fn [] (reset! asked true) false)]
      (binding [*out* (java.io.StringWriter.)]
        (task/up ":project" "brian" "learning-goals"))
      (is (false? @asked) "already live — refreshing it adds nothing to the fleet"))))

(deftest the-report-names-the-constraint-when-nothing-is-idle
  (let [rows   [{:project "brian" :session "a" :bytes (* 3 gb) :candidate? false :signals-ok? true}]
        totals {:sessions 1 :fleet (* 3 gb) :in-use (* 40 gb)
                :machine (* 48 gb) :typical (* 3 gb)}
        lines  (task/budget-report rows totals "brian" "new-one")]
    (is (some #(str/includes? % "No idle sessions") lines)
        "the honest answer when concurrency, not neglect, is the constraint")
    (is (not-any? #(str/includes? % "down one to make room") lines))))

(deftest a-reading-that-failed-is-not-said-to-be-a-busy-fleet
  (let [totals {:sessions 2 :fleet (* 5 gb) :in-use (* 34 gb) :machine (* 48 gb) :typical nil}
        row    (fn [s ok? cand?] {:project "brian" :session s :bytes gb :signals-ok? ok? :candidate? cand?
                                  :idle-ms (when cand? (* 47 60 60 1000))})
        report #(str/join "\n" (task/budget-report % totals "brian" "new-one"))
        busy   "touched within the last day" blind "could not be told"]
    (doseq [[why rows busy? blind?]
            [["every reading answered"                  [(row "a" true false) (row "b" true false)] true  false]
             ["none did"                                [(row "a" false false) (row "b" false false)] false true]
             ["one session's did not"                   [(row "a" true false) (row "b" false false)] false true]
             ["one is idle, another's did not answer"   [(row "a" true true) (row "b" false false)] false true]
             ["one is idle, and every reading answered" [(row "a" true true) (row "b" true false)] false false]
             ["there is no session"                     [] false false]]]
      (is (= [busy? blind?] (map #(str/includes? (report rows) %) [busy blind])) why))
    (is (str/includes? (report [(row "a" true true) (row "b" false false)]) "brian/a")
        "what is known to be idle is listed all the same")))

(defn- start-calls
  "Run start with every effect recorded instead of performed. `held` is the workstream already
   holding the name, `wt?` whether the name's worktree exists. Returns [calls printed-output]."
  [{:keys [held wt?]} & args]
  (let [calls (atom [])]
    (with-redefs [lifecycle/session-coords              (fn [s _] {:wt-path (str "/nonexistent-wt/" s)})
                  babashka.fs/exists?                   (fn [p & _] (boolean (and wt? (str/starts-with? (str p) "/nonexistent-wt/"))))
                  lifecycle/up!                         (fn [s _] (swap! calls conj [:up s]))
                  work/start-goal!                      (fn [p s b] (swap! calls conj [:start-goal p s b]) "ws-new")
                  nido.coordinator.record.workstream/of-session            (fn [_ _] held)
                  task/exit!                            (fn [c] (throw (ex-info (str "exit " c) {:exit c})))]
      (let [out (with-out-str
                  (try (apply task/start (concat [":project" "nido" "goal"] args))
                       (catch clojure.lang.ExceptionInfo e (println (ex-message e)))))]
        [@calls out]))))

(defn- the-brief [calls] (nth (first (filter #(= :start-goal (first %)) calls)) 3))

(deftest start-hands-a-minted-workstream-to-the-core-and-brings-nothing-up-itself
  (let [[calls out] (start-calls {} ":brief" "Make the widget; done when it renders.")]
    (is (= [[:start-goal :nido "goal"]] (mapv #(vec (take 3 %)) calls))
        "the core provisions the session: start brings none up and adopts none")
    (is (str/includes? out "Started workstream ws-new"))))

(deftest start-reads-its-brief-from-a-file
  (let [f (str (babashka.fs/create-temp-file))]
    (spit f "From a file.")
    (is (str/ends-with? (the-brief (first (start-calls {} ":brief-file" f))) "\n\nFrom a file."))))

(deftest start-tells-the-session-to-write-the-recipe-before-code
  (let [b  (the-brief (first (start-calls {} ":brief" "Ship the widget.")))
        at #(str/index-of b %)]
    (is (every? at [":intent" ":design"]) "every record the recipe owes is named")
    (is (not (at ":baseline")) "and no survey: the Design stage reads the design itself")
    (is (< (at ":intent") (at ":design") (at "Only then build")) "in the recipe's order, code last")
    (is (str/ends-with? b "\n\nShip the widget.") "the brief verbatim, last")))

(deftest start-refuses-a-name-a-session-already-has
  (doseq [[why opts] [["a workstream holds it" {:held "ws-old"}]
                      ["its worktree exists"   {:wt? true}]]]
    (let [[calls out] (start-calls opts ":brief" "Goal.")]
      (is (= [] calls) (str why ": refused before anything is written"))
      (is (str/includes? out "already exists") why))))

(deftest start-without-a-brief-starts-nothing
  (let [[calls out] (start-calls {})]
    (is (= [] calls))
    (is (str/includes? out "Missing :brief-file"))))

(defn- revive-world
  "Two casualties in temp worktrees — `quiz`, whose conversation is already running, and
   `conflicted` — with every effect revive could have recorded in `calls`."
  [calls f]
  (let [tmp  (fs/create-temp-dir)
        base (str (fs/create-dirs (fs/path tmp "brian-worktrees")))
        wt   (fn [n] (str (fs/create-dirs (fs/path base n))))
        cs   [{:boot-id "b" :instance-id "brian--quiz" :project "brian" :worktree (wt "quiz")
               :registered-at "2026-10-24T12:00:00Z"}
              {:boot-id "b" :instance-id "brian--conflicted" :project "brian"
               :worktree (wt "conflicted") :registered-at "2026-10-24T12:00:00Z"}]]
    (try
      (with-redefs [nido.coordinator.work/owed-revivals (constantly {:casualties cs :unreadable []})
                    casualties/settle!           (fn [c] (swap! calls conj [:settle (mapv :instance-id c)]) true)
                    nido.platform.project/list-projects (constantly {"brian" {:directory "/x"}})
                    lifecycle/worktrees-dir      (constantly base)
                    state/session-home-dir       (fn [_ s] (str "/homes/" s))
                    session-events/conversations (constantly [{:id "c-quiz" :cwd (str (fs/path base "quiz" "src"))
                                                               :last-at-ms 2}
                                                              {:id "c-conf" :cwd (str (fs/path base "conflicted"))
                                                               :last-at-ms 1}])
                    fleet/snapshot               (constantly [])
                    fleet/machine-bytes          (constantly (* 100 1024 1024 1024))
                    fleet/in-use-bytes           (constantly 0)
                    lifecycle/warp?              (constantly true)
                    lifecycle/up!                (fn [s o] (swap! calls conj [:up s (:project o)]))
                    lifecycle/spawn-tab!         (fn [s o] (swap! calls conj [:tab s o]))
                    nido.platform.launch/sh!     (fn [opts & cmd]
                                                   {:exit 0 :err "" :out (if (str/ends-with? (str (:dir opts)) "conflicted") "xyz" "")})
                    fs/exists?                   (fn [p & _] (or (str/ends-with? (str p) ".jj") (.exists (java.io.File. (str p)))))]
        (with-redefs-fn {#'task/running-conversations (constantly {"c-quiz" {:cwd "/running"}})} f))
      (finally (fs/delete-tree tmp)))))

(deftest revive-dry-run-changes-nothing
  (let [calls (atom [])
        out   (revive-world calls #(with-out-str (task/revive ":dry-run" "true")))]
    (is (= [] @calls) "no start, no tab, no settle")
    (is (str/includes? out "revive"))
    (is (str/includes? out "worktree has unresolved conflicts"))
    (testing "a dismissal under a dry run settles nothing and prints the plan"
      (let [calls (atom [])
            out   (revive-world calls #(with-out-str (task/revive ":dry-run" "true" ":dismiss" "[quiz]")))]
        (is (= [] @calls))
        (is (str/includes? out "Revive plan"))))))

(deftest revive-starts-what-it-may-and-reopens-only-what-is-not-running
  (let [calls (atom [])
        out   (revive-world calls #(with-out-str (task/revive)))]
    (is (= [[:up "quiz" "brian"]] (filter #(= :up (first %)) @calls))
        "the conflicted worktree is never started")
    (let [tabs (filter #(= :tab (first %)) @calls)]
      (is (= ["conflicted"] (map second tabs))
          "the running conversation is left alone; the other reopens")
      (is (str/ends-with? (:command (nth (first tabs) 2))
                          "'nido:work' ':resume' 'c-conf' ':project' 'brian' ':instance-id' 'brian--conflicted'")
          "reopened through nido's work verb, which enters the Session's chat Enclosure")
      (is (str/ends-with? (:dir (nth (first tabs) 2)) "/brian-worktrees/conflicted")
          "in the cwd it ran in"))
    (is (str/includes? out "taken up again since the session was lost, in /running"))
    (is (= #{["brian--quiz"] ["brian--conflicted"]}
           (set (map second (filter #(= :settle (first %)) @calls)))))))

(deftest revive-reopens-the-conversation-of-a-session-whose-services-do-not-start
  (let [run (fn [running up!]
              (let [calls (atom [])]
                [(revive-world
                  calls
                  (fn []
                    (with-redefs-fn {#'task/running-conversations (constantly running)
                                     #'lifecycle/up! (fn [s _] (swap! calls conj [:up s]) (up!))}
                      #(with-out-str (task/revive ":only" "[quiz]")))))
                 @calls]))
        fails #(throw (ex-info "no memory" {}))
        of    (fn [k calls] (filter #(= k (first %)) calls))]
    (testing "the start fails: the conversation opens, the services are said to be down"
      (let [[out calls] (run {} fails)]
        (is (= ["quiz"] (map second (of :tab calls))))
        (is (str/includes? out "quiz: services are down — could not be brought up: no memory"))
        (is (empty? (of :settle calls)) "it stays owed a revive")))
    (testing "revived again with the conversation running: the services alone are tried"
      (let [[out calls] (run {"c-quiz" {:cwd "/running"}} fails)]
        (is (= [[:up "quiz"]] calls) "no second tab, and still owed")
        (is (str/includes? out "in /running — left where it runs")))
      (let [[_ calls] (run {"c-quiz" {:cwd "/running"}} (constantly nil))]
        (is (= [[:up "quiz"] [:settle ["brian--quiz"]]] calls)
            "a start that succeeds settles it, with no second tab")))
    (testing "in nido's runtime the conversation is in the session's container, which is down"
      (let [[out calls] (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)] (run {} fails))]
        (is (= [[:up "quiz"]] calls) "no tab into nothing, and still owed")
        (is (str/includes? out "quiz: its conversation opens once the session is up"))))))

(deftest revive-in-nidos-runtime-opens-no-conversation-in-a-container-it-leaves-down
  (let [calls (atom [])
        out   (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)]
                (revive-world calls #(with-out-str (task/revive ":only" "[conflicted]"))))]
    (is (= [] @calls) "no tab into a container that does not run, and the session stays owed a revive")
    (is (str/includes? out "bring it up with `nido session:up :project brian conflicted`"))
    (is (str/includes? out "nido work :resume c-conf") "with what reopens its conversation then")))

(deftest revive-brings-a-held-session-back-on-its-workstream
  (let [calls (atom [])
        keys  (atom [])]
    (with-redefs [nido.coordinator.record.workstream/of-session
                  (fn [p s] (when (= [:brian "quiz"] [p s]) "ws-9"))]
      (revive-world calls
                    #(with-redefs [lifecycle/up! (fn [_ o] (swap! keys conj (:runtime-key o)))]
                       (with-out-str (task/revive)))))
    (is (= ["ws-9"] @keys) "a revived session rejoins its workstream's runtime")))

(deftest revive-brings-each-session-of-one-runtime-back-as-itself
  ;; [a-casualty-is-one-sessions]: two sessions of one workstream share an instance.
  (let [run (fn [& args]
              (let [calls (atom [])]
                (revive-world
                 calls
                 #(let [of (fn [c n] (assoc c :instance-id "brian--ws-9" :session n))
                        {[c] :casualties} (nido.coordinator.work/owed-revivals)]
                    (with-redefs [nido.coordinator.work/owed-revivals (constantly {:casualties [(of c "a") (of c "b")] :unreadable []})
                                  casualties/settle! (fn [cs] (swap! calls conj [:settle (mapv :session cs)]) true)]
                      (with-out-str (apply task/revive args)))))
                (filter (comp #{:up :settle} first) @calls)))]
    (is (= #{[:up "a" "brian"] [:settle ["a"]] [:up "b" "brian"] [:settle ["b"]]} (set (run))))
    (is (= [[:up "b" "brian"] [:settle ["b"]]] (run ":only" "[b]")) "and :only names one of them")))

(deftest recovery-verbs-bring-a-held-session-back-on-its-workstream
  (doseq [[verb v] [[task/reset 'reset!]]]
    (let [seen (atom nil)]
      (with-redefs [lifecycle/reset!   (fn [_ o] (reset! seen o))
                    nido.coordinator.record.workstream/of-session
                    (fn [p s] (when (= [:brian "held"] [p s]) "ws-7"))]
        (verb ":project" "brian" "held")
        (is (= "ws-7" (:runtime-key @seen)) (str v " starts it on its workstream's runtime"))
        (verb ":project" "brian" "loose")
        (is (nil? (:runtime-key @seen)) (str v " leaves a session no workstream holds on its own"))))))

(deftest revive-takes-the-conversation-whose-last-event-is-newest-in-the-home-or-worktree
  (let [newest #'task/newest-conversation
        c      {:project "brian" :worktree "/wt/quiz"}
        events {"c-late" [{:at "2026-10-24T12:00:00Z" :cwd "/wt/quiz"}
                          {:at "2026-10-24T15:00:00Z"}]}]
    (with-redefs [state/session-home-dir      (fn [_ s] (str "/homes/" s))
                  session-events/events-since (fn [id _] {:events (get events id []) :cursor 0})]
      (testing "a later event without a cwd counts toward a conversation's last event"
        (is (= "c-late"
               (:id (newest [{:id "c-late" :cwd "/wt/quiz" :last-at-ms 1}
                             {:id "c-mid" :cwd "/wt/quiz/src" :last-at-ms 2}]
                            c "quiz")))))
      (testing "the session's home itself qualifies; a directory below the home does not"
        (is (= "c-home" (:id (newest [{:id "c-home" :cwd "/homes/quiz" :last-at-ms 1}] c "quiz"))))
        (is (nil? (newest [{:id "c-below" :cwd "/homes/quiz/worktree" :last-at-ms 5}] c "quiz")))))))

(deftest a-session-lost-to-a-dockerd-restart-or-the-cutover-has-its-conversation-reopened
  ;; r6-sessions I1: neither a dockerd restart nor a cutover moves the kernel's boot, so reading
  ;; "running" against the boot read every conversation since it as running and reopened none.
  ;; Each casualty is read against its own loss — its record's instant (:lost-at).
  (let [tmp   (fs/create-temp-dir)
        base  (str (fs/create-dirs (fs/path tmp "brian-worktrees")))
        wt    (fn [n] (str (fs/create-dirs (fs/path base n))))
        ms    #(.toEpochMilli (java.time.Instant/parse %))
        cs    [;; a dockerd restart: its container stopped at 10:00, the kernel booted days before
               {:boot-id "stopped-202612201000" :instance-id "brian--docked" :project "brian"
                :worktree (wt "docked") :registered-at "2026-12-18T09:00:00Z"
                :lost-at "2026-12-20T10:00:00Z"}
               ;; the cutover: exported at 12:00 on the old machine, its last event before that
               {:boot-id "cutover-20261220T120000Z" :instance-id "brian--moved" :project "brian"
                :worktree (wt "moved") :registered-at "2026-12-18T09:00:00Z"
                :lost-at "2026-12-20T12:00:00Z"}
               ;; one taken up again after its loss, in a new container: left where it runs
               {:boot-id "stopped-202612201000" :instance-id "brian--again" :project "brian"
                :worktree (wt "again") :registered-at "2026-12-18T09:00:00Z"
                :lost-at "2026-12-20T10:00:00Z"}
               ;; one taken up again whose events since carry no cwd
               {:boot-id "stopped-202612201000" :instance-id "brian--bare" :project "brian"
                :worktree (wt "bare") :registered-at "2026-12-18T09:00:00Z"
                :lost-at "2026-12-20T10:00:00Z"}]
        convs [{:id "c-docked" :cwd (str (fs/path base "docked")) :last-at-ms (ms "2026-12-20T09:59:00Z")}
               {:id "c-moved" :cwd (str (fs/path base "moved")) :last-at-ms (ms "2026-12-20T11:30:00Z")}
               {:id "c-again" :cwd (str (fs/path base "again")) :last-at-ms (ms "2026-12-20T10:30:00Z")}
               {:id "c-bare" :cwd (str (fs/path base "bare")) :last-at-ms (ms "2026-12-20T09:50:00Z")}]
        calls (atom [])]
    (try
      (let [out (with-redefs [nido.coordinator.work/owed-revivals (constantly {:casualties cs :unreadable []})
                              casualties/settle!           (fn [c] (swap! calls conj [:settle (mapv :instance-id c)]) true)
                              nido.platform.project/list-projects (constantly {"brian" {:directory "/x"}})
                              lifecycle/worktrees-dir      (constantly base)
                              state/session-home-dir       (fn [_ s] (str "/homes/" s))
                              session-events/conversations (constantly convs)
                              session-events/events-since  (fn [id _]
                                                             {:cursor 0 :events (when (= "c-bare" id)
                                                                                  [{:at "2026-12-20T09:50:00Z" :cwd (str (fs/path base "bare"))}
                                                                                   {:at "2026-12-20T10:30:00Z"}])})
                              fleet/snapshot               (constantly [])
                              fleet/machine-bytes          (constantly (* 100 1024 1024 1024))
                              fleet/in-use-bytes           (constantly 0)
                              ;; the kernel booted long before both losses
                              nido.platform.process/host-boot (constantly {:id "k" :began-at "2026-12-01T00:00:00Z"})
                              nido.platform.enclosure.container/runtime? (constantly true)
                              lifecycle/warp?              (constantly false)
                              lifecycle/up!                (fn [s o] (swap! calls conj [:up s (:project o)]))
                              lifecycle/spawn-tab!         (fn [s o] (swap! calls conj [:tab s o]))
                              nido.platform.launch/sh!     (fn [& _] {:exit 0 :err "" :out ""})
                              fs/exists?                   (fn [p & _] (or (str/ends-with? (str p) ".jj") (.exists (java.io.File. (str p)))))]
                  (with-out-str (task/revive)))
            tabs (filter #(= :tab (first %)) @calls)]
        (is (= #{"docked" "moved"} (set (map second tabs)))
            "each lost conversation gets a tab: a resume is offered for both")
        (is (every? #(re-find #"nido work :resume c-(docked|moved)" (:command (nth % 2))) tabs))
        (is (re-find #"docked: asked the desk for a tab — without a desk running, type: nido shell" out)
            "and the command is printed for a person without a desk")
        (is (re-find #"moved: asked the desk for a tab" out))
        (is (str/includes? out "bare: conversation taken up again since the session was lost"))
        (is (str/includes? out "again: conversation taken up again since the session was lost")
            "a conversation written after its loss is left where it runs"))
      (finally (fs/delete-tree tmp)))))



(deftest a-slower-container-s-mid-turn-conversation-is-offered-back
  ;; r7-sessions I2: one dockerd restart stops each container at its own instant and one
  ;; stopped-<minute> record holds them; a slower container's conversation, written after the
  ;; first stop and before its own, is read against its own container's stop (:lost-at) and offered
  ;; back, not read as taken up again since the record's first stop.
  (let [tmp   (fs/create-temp-dir)
        base  (str (fs/create-dirs (fs/path tmp "brian-worktrees")))
        wt    (fn [n] (str (fs/create-dirs (fs/path base n))))
        ms    #(.toEpochMilli (java.time.Instant/parse %))
        cs    [;; one dockerd restart, one stopped-<minute> record: each container at its own stop
               {:boot-id "stopped-202612201200" :instance-id "brian--quick" :project "brian"
                :worktree (wt "quick") :registered-at "2026-12-18T09:00:00Z"
                :lost-at "2026-12-20T12:00:00.200Z"}
               {:boot-id "stopped-202612201200" :instance-id "brian--slow" :project "brian"
                :worktree (wt "slow") :registered-at "2026-12-18T09:00:00Z"
                :lost-at "2026-12-20T12:00:03Z"}]
        convs [{:id "c-quick" :cwd (str (fs/path base "quick")) :last-at-ms (ms "2026-12-20T11:59:00Z")}
               ;; mid-turn: its last event after the quick container's stop, before its own
               {:id "c-slow" :cwd (str (fs/path base "slow")) :last-at-ms (ms "2026-12-20T12:00:01Z")}]
        calls (atom [])]
    (try
      (let [out (with-redefs [nido.coordinator.work/owed-revivals (constantly {:casualties cs :unreadable []})
                              casualties/settle!           (fn [c] (swap! calls conj [:settle (mapv :instance-id c)]) true)
                              nido.platform.project/list-projects (constantly {"brian" {:directory "/x"}})
                              lifecycle/worktrees-dir      (constantly base)
                              state/session-home-dir       (fn [_ s] (str "/homes/" s))
                              session-events/conversations (constantly convs)
                              fleet/snapshot               (constantly [])
                              fleet/machine-bytes          (constantly (* 100 1024 1024 1024))
                              fleet/in-use-bytes           (constantly 0)
                              ;; the kernel booted long before both losses
                              nido.platform.process/host-boot (constantly {:id "k" :began-at "2026-12-01T00:00:00Z"})
                              nido.platform.enclosure.container/runtime? (constantly true)
                              lifecycle/warp?              (constantly false)
                              lifecycle/up!                (fn [s o] (swap! calls conj [:up s (:project o)]))
                              lifecycle/spawn-tab!         (fn [s o] (swap! calls conj [:tab s o]))
                              nido.platform.launch/sh!     (fn [& _] {:exit 0 :err "" :out ""})
                              fs/exists?                   (fn [p & _] (or (str/ends-with? (str p) ".jj") (.exists (java.io.File. (str p)))))]
                  (with-out-str (task/revive)))
            tabs (filter #(= :tab (first %)) @calls)]
        (is (= #{"quick" "slow"} (set (map second tabs)))
            "the slower container's mid-turn conversation is offered back, read against its own stop")
        (is (not (str/includes? out "taken up again"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-conversation-written-since-the-host-started-is-running
  ;; review3 #6: no process listing from one container sees another's agent, so a conversation is
  ;; read running by its transcript, which every container writes to the one claude volume.
  (let [convs [{:id "a" :last-at-ms 500} {:id "b" :last-at-ms 1500} {:id "c"}]]
    (is (= #{"b"} (set (keys (task/running-conversations convs 1000)))))
    (is (= {} (task/running-conversations convs nil)) "no loss instant read: none is taken as running")))

(deftest a-revived-conversation-in-the-runtime-is-reopened-in-its-container-through-nido-work
  ;; r3-sessions N1: `bb … nido:work` ran on the token the container started with; the shellrc's
  ;; `nido work` asks the core for the account in use now. The command is the host's `nido shell`
  ;; into the session's container, a login shell (which sources the shellrc) at the conversation's
  ;; directory, running `nido work :resume`.
  (let [dir (str (fs/create-temp-dir {:prefix "resume cwd"}))
        cmd (task/resume-command true {:project "brian" :session "feat/x" :instance-id "i-1"
                                       :id "c0nv'x" :cwd dir})
        sh  (fn [script] (:out (babashka.process/shell {:out :string} "bash" "-c" script)))
        ;; the host's `nido`, stubbed: each word it is given on a line
        words (str/split-lines (sh (str "nido() { for a; do printf '%s\\n' \"$a\"; done; }; " cmd)))]
    (try
      (is (= ["shell" ":project" "brian" "feat/x" "--" "bash" "-lc"] (butlast words)))
      ;; the container's `nido`, stubbed: where it runs, then its words
      (is (= [(str (fs/canonicalize dir)) "work" ":resume" "c0nv'x" ":project" "brian" ":instance-id" "i-1"]
             (str/split-lines (sh (str "nido() { pwd -P; for a; do printf '%s\\n' \"$a\"; done; }; " (last words))))))
      (is (str/starts-with? cmd "nido shell ") "the host's nido function, not a quoted word")
      (finally (fs/delete-tree dir)))))

(deftest revive-in-the-runtime-opens-each-tab-through-the-desk
  ;; r4-sessions I5: in the runtime revive only printed, though the desk opens session tabs
  (let [calls (atom [])
        out   (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)]
                (revive-world calls
                              (fn [] (with-redefs-fn {#'task/running-conversations (constantly {})}
                                       #(with-out-str (task/revive))))))
        tabs  (filter #(= :tab (first %)) @calls)]
    (is (= ["quiz"] (map second tabs)) "a tab is asked of the desk for the session brought up, none for the one left down")
    (let [o (nth (first tabs) 2)]
      (is (= "nido work :resume c-quiz :project brian :instance-id brian--quiz" (:command o))
          "running nido's work verb in the session's container, which asks the core for the account in use")
      (is (str/ends-with? (:dir o) "/brian-worktrees/quiz/src") "in the cwd it ran in"))
    (is (str/includes? out "asked the desk for a tab"))
    (is (str/includes? out "nido shell :project brian quiz") "and the command is printed for a person without a desk")))

