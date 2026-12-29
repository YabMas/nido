(ns nido.core.release-test
  "A unit's session provisioned before its first job, a session still owed made at start, one
   upgrade at a time, a clutch's setup and the leases a start resumes."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.buffer :as buffer]
            [nido.core.domain :as d]
            [nido.core.feed :as feed]
            [nido.core.landing :as landing]
            [nido.core.policy :as policy]
            [nido.core.provision :as provision]
            [nido.core.read :as read]
            [nido.core.release :as release]
            [nido.core.store :as store]
            [nido.core.writer :as writer]
            [nido.executor.registry :as registry]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- tmp [] (str (Files/createTempDirectory "nido-release-" (make-array FileAttribute 0))))

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(defn- fake-verb [calls]
  (fn [argv _timeout]
    (swap! calls conj argv)
    (let [want (second (drop-while #(not= ":want" %) argv))]
      {:exit 0 :out (str "booting…\n" (pr-str (if (= "up" want) {:cwd (str "/wt/" (last argv))} {:stopped true})))})))

(defn- control
  "Control as the core wires it, over store `s` and its writer `w`: the attempts being made and what
   failed of them, kept by a command the writer decides."
  [s w]
  {:in-flight (atom #{})
   :attempt   (fn [ws unit] (store/attempt s ws unit))
   :attempt!  (fn [ws unit a]
                (deref (writer/submit! w {:key (str "provision-attempts/" ws "/" unit "/" (random-uuid)) :ws ws
                                          :command {:command :keep-provision-attempts :unit unit :record a}})
                       60000 nil))})

(deftest a-core-its-store-refuses-has-looked-for-a-cut-off-upgrade-first
  ;; a new release whose core cannot open the store never serves, and is itself what is to be undone
  (let [home (tmp) did (atom []) op {:id "op-1" :at 5}]
    (with-redefs-fn {#'release/reaches-runtime? (constantly true)
                     #'release/operator-of      (fn [h] (when (= home h) op))
                     #'release/stay-stopped!    (fn [e] (throw (ex-info "stays stopped" {} e)))
                     #'store/open               (fn [_] (swap! did conj :store) (throw (ex-info "never migrated" {:refused :unmigrated})))
                     #'launch/call!             (fn [argv _]
                                                  (swap! did conj [argv ((:owner launch/*recorder*) op) (:recorded ((:owner launch/*recorder*) {:id "x"}))])
                                                  {:exit 0})
                     #'runtime/recover-if-cut-off!     (fn [call] (call ["docker" "x"] {}))
                     #'runtime/watch-cut-off-upgrades! (fn [_ first-ms & _] (swap! did conj [:every first-ms]))}
      (fn []
        (is (thrown-with-msg? Exception #"stays stopped" (release/run! {:home home})))
        (is (= [[["docker" "x"] {:recorded :committed :position 0 :committed-at 5} :refused] [:every 300000] :store] @did)
            "the runtime is asked for the clutch's operator, whom the store's core recorded")
        (with-open [ch (#'release/lock-of (release/paths home) "serving.lock")]
          (is (some? ch) "it opened no store, so it holds none back from another core"))
        (testing "a look that fails keeps no core from starting"
          (reset! did [])
          (with-redefs-fn {#'runtime/recover-if-cut-off! (fn [_] (throw (ex-info "no runtime" {})))}
            #(is (thrown-with-msg? Exception #"stays stopped" (release/run! {:home home}))))
          (is (= [[:every 300000] :store] @did)))))))

(deftest a-unit-s-session-is-up-before-its-first-turn
  (let [dir (tmp) s (store/open (str dir "/core.db")) calls (atom [])
        parts (atom nil)
        w (writer/start s {:publish (fn [cs] (provision/changed! (:p @parts) cs))
                           :committed (fn [cs] (buffer/changed! (:b @parts) cs))})
        submit #(writer/submit! w %)
        b (buffer/start {:submit submit :spec-fn (fn [& _] {:executor :fake :instructions "c"})})
        p (provision/start {:submit submit :control (control s w) :nido-dir "/nido" :run-verb (fake-verb calls)})]
    (reset! parts {:b b :p p})
    (try
      @(submit {:key "k1" :ws "ws" :command {:command :open-unit :unit "u1" :project "brian" :goal "g"}})
      (is (await-until #(= :ready (get-in (store/state s "ws") [:units "u1" :session :status])) 60000))
      (is (= "/wt/u1" (get-in (store/state s "ws") [:units "u1" :session :cwd])))
      (is (= "u1" (get-in (store/state s "ws") [:units "u1" :session :name]))
          "the unit records the session its :up ran under")
      (is (= ["bb" "--config" "/nido/bb.edn" "nido:session:provision" ":project" "brian" ":want" "up" "u1"
              ":for-ws" "ws" ":for-unit" "u1"]
             (first @calls)))
      (testing "the unit's job runs in its session"
        (let [o @(submit {:key "k2" :ws "ws" :command {:command :start-job :job "t" :unit "u1"
                                                       :spec {:executor :fake :instructions "i" :cwd "/nowhere"}}})]
          (is (= "/wt/u1" (get-in o [:events 0 :spec :cwd])))))
      (finally (buffer/stop! b) (writer/stop! w) (store/close s)))))

(deftest a-start-records-the-release-it-runs
  (let [dir (tmp) s (store/open (str dir "/core.db"))
        w (writer/start s {})
        submit #(writer/submit! w %)]
    (try
      (#'release/record-release! submit "20261215-120000-abc")
      (is (= "20261215-120000-abc" (:running-release (store/state s d/release-stream))))
      (let [pos (store/position s)]
        (#'release/record-release! submit "20261215-120000-abc")
        (is (= pos (store/position s)) "a start on the release already recorded writes nothing"))
      (#'release/record-release! submit "20261216-090000-def")
      (is (= "20261216-090000-def" (:running-release (store/state s d/release-stream))))
      (finally (writer/stop! w) (store/close s)))))

(deftest a-session-owed-when-the-core-stopped-is-made-at-start
  ;; Nothing of an attempt is written before it is made: what a kill cut short is simply still
  ;; owed, and the provisioner the next core starts makes it.
  (let [dir (tmp) db (str dir "/core.db") calls (atom [])]
    (let [s (store/open db) w (writer/start s {:publish (fn [_])})]
      @(writer/submit! w {:key "k1" :ws "ws" :command {:command :open-unit :unit "u1" :project "p" :goal "g"}})
      (writer/stop! w) (store/close s))
    (let [s (store/open db)
          w (writer/start s {:publish (fn [_])})
          p (provision/start {:submit #(writer/submit! w %) :control (control s w) :nido-dir "/n"
                              :run-verb (fake-verb calls)})]
      (try
        (provision/changed! p (store/changed-since s 0))
        (is (await-until #(= :ready (get-in (store/state s "ws") [:units "u1" :session :status])) 60000))
        (is (= 1 (count @calls)))
        (finally (writer/stop! w) (store/close s))))))

(deftest a-watch-on-a-workstream-closed-before-the-start-is-decided-over-it
  ;; [every-watch-lapses] the start seeds the rules with no closed workstream nothing is owed for;
  ;; a watch naming one is decided over what the store holds of it
  (let [dir (tmp) db (str dir "/core.db")
        created {:command :create-workstream :identity {:project :p :created-at "2026-12-25"}}]
    (let [s (store/open db) w (writer/start s {:publish (fn [_])})
          submit (fn [k ws c] (let [o @(writer/submit! w {:key k :ws ws :command c})] (is (nil? (:refused o)) (pr-str o))))]
      (submit "k1" "p/over" created)
      (submit "k2" "p/over" {:command :close-workstream})
      (submit "k3" "p/waits" created)
      (writer/stop! w) (store/close s))
    (let [s (store/open db) b (atom nil)
          w (writer/start s {:publish (fn [_]) :committed (fn [cs] (buffer/changed! @b cs))})
          submit #(writer/submit! w %)]
      (reset! b (buffer/start {:submit submit :spec-fn (fn [& _] {:executor :fake :instructions "c"})
                               :read-ws #(#'release/held-in-store s %)}))
      (try
        (let [seed (#'release/rules-seed (comp not :closed? :state) (store/changed-since s 0))]
          (is (not-any? #{"p/over"} (map :ws seed)))
          (buffer/changed! @b seed))
        @(submit {:key "k5" :ws "p/waits" :command {:command :set-watch :on {:kind :review-claim-free :ws "p/over"}
                                                    :why "its review lets go" :by :person}})
        ;; in the inbox, or already with the conductor's job it woke
        (let [heard #(let [st (store/state s "p/waits")]
                       (first (filter (comp #{:watch-fired} :kind)
                                      (mapcat vals (cons (:inbox st) (map :hears (vals (:jobs st))))))))]
          (is (await-until heard 20000))
          (is (= [:fired "p/over"] ((juxt :how (comp :ws :observed)) (heard))) (pr-str (store/state s "p/waits"))))
        (is (nil? (#'release/held-in-store s "p/unknown")) "one no commit made is read as none")
        (finally (buffer/stop! @b) (writer/stop! w) (store/close s))))))

(deftest the-rules-a-core-starts-read-what-they-were-not-handed-from-its-store
  ;; [every-watch-lapses] over `run!`'s own wiring: it runs up to where it starts the rules
  (let [home     (tmp)
        db       (:db (release/paths home))
        wired    (atom nil)
        asked    (atom [])
        given    (atom [])
        gate     {:PreToolUse [{:matcher "Bash"}]}
        recorder launch/*recorder*]
    (io/make-parents db)
    (let [s (store/open db) w (writer/start s {:publish (fn [_])})]
      @(writer/submit! w {:key "k1" :ws "p/over" :command {:command :create-workstream
                                                           :identity {:project :p :created-at "2026-12-26"}}})
      @(writer/submit! w {:key "k2" :ws "p/over" :command {:command :close-workstream}})
      (writer/stop! w) (store/close s))
    (try
      (with-redefs [read/serve!  (fn [_] {:publish (fn [_])})
                    release/commit-gate-hooks (fn [& from] (swap! asked conj from) gate)
                    registry/executors        (fn [opts] (swap! given conj (:hooks opts)) {})
                    buffer/start (fn [options] (reset! wired options) (throw (ex-info "wired" {::wired true})))]
        (is (= {::wired true}
               (try (release/run! {:home home :rev "r" :nido-dir "/nido" :bb-bin "bb" :probes {}})
                    (catch clojure.lang.ExceptionInfo e (ex-data e))))))
      (testing "[core-serves-only-with-the-gate] whoever starts it, it reads the commit gate, once, and gives it to its executors"
        (is (= [["/nido" "bb"]] @asked))
        (is (= [gate] @given)))
      (let [read-ws (:read-ws @wired)]
        (is (true? (get-in (read-ws "p/over") [:state :closed?])))
        (is (int? (:pos (read-ws "p/over"))))
        (is (nil? (read-ws "p/unknown"))))
      (finally (alter-var-root #'launch/*recorder* (constantly recorder))))))

(deftest what-was-prepared-is-said-of-one-commit
  (let [ps {:core (str (java.nio.file.Files/createTempDirectory "prepared-" (make-array java.nio.file.attribute.FileAttribute 0)))}]
    (is (not (release/readings-prepared? ps "c1")))
    (release/readings-prepared! ps "c1")
    (is (release/readings-prepared? ps "c1"))
    (is (= {:groups nil :onto nil} (release/readings-prepared ps "c1")) "with none to wait for")
    (is (not (release/readings-prepared? ps "c2")) "a newer landing's is not made yet")
    (testing "and only while the store it named stands"
      (let [store (io/file (:core ps) "readings-next" "groups-1-aa.db")
            mark  (io/file (:core ps) "readings-next" "groups-1-aa.db.whole")]
        (release/readings-prepared! (assoc ps :readings "groups-1-aa.db" :onto "c4") "c3")
        (is (not (release/readings-prepared? ps "c3")))
        (spit store "") (spit mark "")
        (is (release/readings-prepared? ps "c3"))
        (is (= {:groups "groups-1-aa.db" :onto "c4"} (release/readings-prepared ps "c3")))
        ;; as another release's making deletes it, which leaves the file that names the commit
        (io/delete-file mark) (io/delete-file store)
        (is (not (release/readings-prepared? ps "c3")))))))

(deftest what-readings-go-on-from-is-tried-once-more-where-the-release-is-not-to-blame
  (let [run (fn [& answers]
              (let [left (atom answers) said (atom [])
                    call (fn [& _] (let [a (first @left)] (swap! left rest) (if (instance? Throwable a) (throw a) a)))]
                [(release/make-readings! call #(swap! said conj %)) (count @left) @said]))
        made  {:exit 0 :out "{:prepared :made, :groups \"g.db\"}\n" :err ""}
        said  (fn [why then] (str "The board's data could not be prepared (" why "). The current release goes on; " then))
        once  "nido tries once more." later "nothing says the release is at fault." fault "the release is at fault."]
    (is (= [{:ready "g.db"} 0 []] (run made)))
    (is (= [{:ready "g.db" :stood? true} 0 []] (run (assoc made :out "{:prepared :stands, :groups \"g.db\"}\n")))
        "one found standing is told from one made")
    (is (= [{:ready "g.db"} 0 [(said "memory over budget" once)]] (run {:exit 3 :out "memory over budget\n" :err "trace"} made)))
    (is (= [{:ready "g.db"} 0 [(said "it exited 137" once)]] (run {:exit 137 :out "" :err ""} made)) "a kill")
    (testing "one its deadline ended, and one that could not be started, as the launcher answers them"
      (doseq [[why answer] [["it did not end within 45 min" {:timed-out true}]
                            ["it could not be started: Cannot run program \"clojure\"" {:not-started true :message "Cannot run program \"clojure\""}]]]
        (is (= [{:failed why :again? true} 0 [(said why once) (said why later)]] (run answer answer)))))
    (is (= 0 (second (run {:exit 1 :err "" :out "# There is insufficient memory for the Java Runtime Environment to continue.\n"} made)))
        "a JVM the machine had no memory for says so on its stdout")
    (is (= [{:ready "g.db"} 0 [(said "it exited 1" once)]] (run {:exit 1 :out "\n" :err ""} made)) "one that says nothing says nothing of the release")
    (is (= [{:failed "it threw" :again? true} 0 [(said "it threw" once) (said "it threw" later)]] (run (ex-info "it threw" {}) (ex-info "it threw" {}))))
    (is (= [{:failed "no such relation"} 1 [(said "no such relation" fault)]] (run {:exit 1 :out "no such relation\n" :err "trace"} made))
        "the release's own code would fail again")
    (doseq [[left err] [[0 "Error occurred during initialization of VM\nCould not reserve enough space for 4194304KB object heap"]
                        [0 "Execution error (OutOfMemoryError) at java.util.Arrays/copyOf"]
                        [0 "Error building classpath. Unable to clone https://github.com/x/y.git"]
                        [1 "Error building classpath. Error reading edn, delimiter unmatched (deps.edn)"]
                        [1 "Error building classpath. The following artifacts could not be resolved: a:b:jar:9 (absent): Could not find artifact a:b:jar:9 in central"]
                        [1 "Syntax error compiling at (nido/core/fold.clj:1:1)."]]]
      (is (= left (second (run {:exit 1 :out "" :err err} made))) err))))

(deftest a-failure-is-told-with-what-caused-it-in-one-line
  (let [told #'release/whole-message]
    (is (= "Syntax error compiling at (a.clj:1:1).: Unable to resolve symbol: foo"
           (told (ex-info "Syntax error compiling at (a.clj:1:1)." {} (ex-info "Unable to resolve symbol: foo" {})))))
    (is (= "one two" (told (ex-info "one\n\n  two\n" {}))))
    (is (= "java.lang.Exception: why" (told (RuntimeException. (Exception. "why")))) "a cause already told is not told twice")
    (is (= "class java.lang.StackOverflowError" (told (StackOverflowError.))))))

(deftest a-start-holds-the-lane-for-an-upgrade-a-closed-workstream-s-landing-is-owed
  (let [now    (System/currentTimeMillis)
        ready  {:units {"u" {:status :open :session {:status :ready}}}
                :queued-landing {:unit "u" :place 5 :step :ready :interrupted 0}}
        landed (fn [at] {:closed? true
                         :unpaid-landings [{:commit "c" :at at :place 1 :dashboard-only false}]})
        due    (- now (policy/of [:landing :upgrade-after-ms]))
        seeded (fn [& wss]
                 (into {} (map (juxt :ws :state))
                       (#'release/rules-seed (comp not :closed? :state) wss)))
        all    [{:ws "p/ready" :pos 1 :state ready}
                {:ws "p/landed" :pos 2 :state (landed due)}
                {:ws "p/over" :pos 3 :state {:closed? true}}]
        states (apply seeded all)]
    (is (= #{"p/ready" "p/landed"} (set (keys states))) "a closed one nothing is owed for stays out")
    (is (= :full (when (landing/upgrade-due states now (constantly true)) :full)))
    (is (= [] (landing/owed states now (constantly true))) "no landing starts while the upgrade is due")
    (is (= [{:ws "p/ready" :unit "u" :step :land}]
           (landing/owed (seeded (first all) {:ws "p/landed" :pos 2 :state (landed now)}) now (constantly false)))
        "one not yet due holds nothing back")))

(deftest a-start-goes-on-with-a-question-asked-between-phases
  ;; [start-is-recovery] nothing else commits on a workstream closed between phases, so what its rules
  ;; owed when the core was killed is issued by the start or by nobody
  (let [db     (str (tmp) "/core.db")
        ;; a core's life: `f` over its store and submit, the rules running only where `rules?`
        life   (fn [rules? f]
                 (let [s (store/open db) b (atom nil)
                       w (writer/start s {:committed (fn [cs] (some-> @b (buffer/changed! cs)))})
                       submit #(writer/submit! w %)
                       owes-session? (comp seq d/sessions-owed :state)]
                   (try
                     (when rules?
                       (reset! b (buffer/start {:submit submit :spec-fn (constantly nil)}))
                       (buffer/changed! @b (#'release/rules-seed #(or (not (:closed? (:state %))) (owes-session? %))
                                                                 (store/changed-since s 0))))
                     (f s submit)
                     (finally (some-> @b buffer/stop!) (writer/stop! w) (store/close s)))))
        done!  (fn [submit k command]
                 (let [o (deref (submit {:key k :ws "p/w" :command command}) 60000 :late)]
                   (is (seq (:events o)) (pr-str k o))))
        job    #(get-in (store/state % "p/w") [:jobs "t"])]
    (life false
          (fn [_ submit]
            (done! submit "k0" {:command :open-unit :unit "u" :project "p" :goal "g"})
            (done! submit "k1" {:command :record-provision-outcome :unit "u" :attempt "u up 1" :want :up
                                :outcome :done :cwd "/w"})
            (done! submit "k2" {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i" :cwd "/w"}})
            (done! submit "k3" {:command :record-merge :unit "u"})
            (done! submit "k4" {:command :close-workstream :outcome :between-phases})
            (done! submit "k5" {:command :record-outcome :job "t" :outcome :asked
                                :call {:id "c" :question "Which date did you announce?"}})))
    (testing "killed before the question was raised, the next start raises it"
      (life true
            (fn [s _]
              (is (await-until #(seq (d/awaiting-person (store/state s "p/w"))) 10000)
                  (pr-str (job s))))))
    (life false
          (fn [s submit]
            ;; raised here where the start did not, so the resume is shown on its own
            (when (empty? (d/awaiting-person (store/state s "p/w")))
              (done! submit "k6" {:command :raise-operator-ask :ask "ask t c" :binds ["t"] :concerns nil
                                  :content {:question "Which date did you announce?"}}))
            (done! submit "k7" {:command :answer-operator-ask :ask "ask t c" :answer "the 9th" :by :person})
            (is (= :resolved (:status (job s))))))
    (testing "killed before the answered job was resumed, the next start resumes it"
      (life true
            (fn [s _]
              (is (await-until #(= [:running 2] ((juxt :status :attempt) (job s))) 10000)
                  (pr-str (job s))))))
    (testing "one closed for good is still not handed over"
      (is (= [] (#'release/rules-seed (comp not :closed? :state)
                                      [{:ws "p/over" :pos 3 :state {:closed? true :jobs {"t" {:id "t" :status :completed}}}}]))))))

(deftest a-failed-bring-up-reaches-the-conductor
  (let [dir (tmp) s (store/open (str dir "/core.db")) w (writer/start s {:publish (fn [_])})
        p (provision/start {:submit #(writer/submit! w %) :control (control s w) :nido-dir "/n"
                            :run-verb (fn [_ _] {:exit 1 :out "{:error \"no such project\"}"})})]
    (try
      @(writer/submit! w {:key "k1" :ws "ws" :command {:command :open-unit :unit "u1" :project "p" :goal "g"}})
      (provision/changed! p (store/changed-since s 0))
      (is (await-until #(= :failed (get-in (store/state s "ws") [:units "u1" :session :status])) 60000))
      (is (= [{:kind :session-failed :unit "u1" :want :up :detail "no such project"}]
             (map #(dissoc % :id) (vals (:inbox (store/state s "ws"))))))
      (is (nil? (store/attempt s "ws" "u1")) "a failed up keeps nothing in control: the conductor retries it")
      (finally (writer/stop! w) (store/close s)))))

(deftest one-upgrade-at-a-time
  ;; [the upgrade lock is the kernel's]: another process holding an OS lock on core/upgrade.lock
  ;; refuses this one, naming the holder its file names; once that process ends the lock is free —
  ;; no pid is read, nothing goes stale.
  (let [ps    (release/paths (tmp))
        file  (io/file (:core ps) "upgrade.lock")
        _     (io/make-parents file)
        ready (io/file (:core ps) "holder-ready")
        other (.start (ProcessBuilder.
                       ["python3" "-c"
                        (str "import fcntl,time\n"
                             "f=open('" file "','a+')\n"
                             "fcntl.lockf(f,fcntl.LOCK_EX)\n"
                             "f.seek(0); f.truncate(); f.write('nido-x-cli\\n'); f.flush()\n"
                             "open('" ready "','w').close()\n"
                             "time.sleep(30)\n")]))]
    (try
      (is (= :ran (release/with-upgrade-lock ps #(release/with-upgrade-lock ps (constantly :ran))))
          "a free lock is taken, and its holder runs under its own hold")
      (let [end (+ (System/currentTimeMillis) 10000)]
        (while (and (not (.exists ready)) (< (System/currentTimeMillis) end)) (Thread/sleep 50)))
      (let [r (release/with-upgrade-lock ps (fn [] (throw (ex-info "must not run" {}))))]
        (is (= "nido-x-cli" (:held-by r)) "the refusal names the holder's container")
        (is (re-find #"another upgrade" (str (:refused r)))))
      (.destroyForcibly other)
      (.waitFor other)
      (is (= :ran (release/with-upgrade-lock ps (constantly :ran))) "an ended holder's lock is free at once")
      (finally (.destroyForcibly other)))))

(deftest setting-up-a-clutch-opens-its-store-and-records-its-operator-first
  ;; [operator-enclosure]: the setup verb opens the store — creating it — and records the :operator
  ;; Owner, and writes what a verb run with no core confirms it by, before anything else runs.
  (let [home (tmp)]
    (is (nil? (release/operator-of home)) "a home set up by no one records no operator")
    (with-redefs [release/nido-home (constantly home)]
      (with-out-str (release/-main "setup")))
    (let [op (release/operator-of home)]
      (is (= "operator:clutch" (:id op)))
      (is (pos-int? (:at op))))
    (let [s (store/open (:db (release/paths home)))]
      (try (is (= "operator:clutch" (get-in (store/state s "operator:clutch") [:operator-stream :id])))
           (finally (store/close s))))))

(deftest an-import-relocates-the-store-only-where-no-process-has-it-open-to-write
  ;; [one-process-writes-the-store]
  (let [home  (tmp)
        moves {"/Users/p/Code/brian" "/nido/code/brian"}
        dir   (:core (release/paths home))
        held  #(if-let [ch (#'release/lock-of (release/paths home) "serving.lock")] (do (.close ^java.io.Closeable ch) false) true)
        did   (atom [])]
    (with-redefs [store/relocate! (fn [d m] (swap! did conj [d m (held)]) {"murmur.db" {"murmur_change" 1}})]
      (testing "beside a process that has it open, a core or a setup, it refuses and rewrites nothing"
        (with-open [_ (#'release/lock-of (release/paths home) "serving.lock")]
          (is (thrown-with-msg? Exception #"open to write" (release/relocate-store! home moves))))
        (is (= [] @did)))
      (is (= {"murmur.db" {"murmur_change" 1}} (release/relocate-store! home moves)))
      (is (= [[dir moves true]] @did) "the lock is held while it rewrites")
      (is (not (held)) "and let go once it has"))))

(deftest a-start-resumes-the-leases-that-held-at-the-last-stop-once
  (let [dir (tmp)
        f   (io/file dir "stopped.edn")
        s   (store/open (str dir "/core.db"))
        commit! (fn [ws key c]
                  (let [st (store/state s ws)
                        [st' evs refused] (d/step st (assoc c :stream ws))]
                    (is (nil? refused) (pr-str refused))
                    (store/commit! s [{:key key :ws ws :events evs :outcome {:events evs} :state st'}])))
        now (System/currentTimeMillis)]
    (try
      ;; the stop came 10s ago: one lease then had 10 minutes left, the other had ended
      (doseq [[ws at lease-ms] [["p/live" now 600000] ["p/expired" (- now 20000) 1]]]
        (commit! ws (str "create/" ws) {:command :create-workstream :identity {:project :p :created-at "t"}})
        (commit! ws (str "take/" ws) {:command :take-review-claim :loop ws :kind :diff-review :target nil
                                      :now at :lease-ms lease-ms}))
      ;; resumed by renewals the writer decides, as every write to the store is
      (let [w (writer/start s {})
            submit #(writer/submit! w %)
            before (store/leases s)]
        (try
          (#'release/resume-claims! f s submit)
          (is (= before (store/leases s)) "a stop that left no record — a crash — resumes nothing")
          (spit f (pr-str {:at (- now 10000)}))
          (#'release/resume-claims! f s submit)
          (is (> (:until (store/lease s "p/live")) (+ now 600000))
              "a lease unexpired at the stop is given the time it had left then")
          (is (= (get before "p/expired") (store/lease s "p/expired")) "one that had ended is not")
          (is (not (.exists f)) "the record is read once")
          (let [resumed (store/leases s)]
            (#'release/resume-claims! f s submit)
            (is (= resumed (store/leases s))))
          (finally (writer/stop! w))))
      (finally (store/close s)))))

(deftest the-host-boot-a-start-accounts-for-is-the-kernel-s-own
  ;; on the JVM, which the core runs on: babashka reads a /proc file otherwise
  (let [f "/proc/sys/kernel/random/boot_id"]
    (if-not (.exists (io/file f))
      (println "nido.core.release-test: this machine has no" f "- reading the real one checked nothing")
      (let [said (.trim ^String (:out (launch/call! ["cat" f] {:timeout-ms 5000})))]
        (is (re-matches #"[0-9a-f-]{36}" said))
        (is (= said (#'release/host-boot-id)))))))
