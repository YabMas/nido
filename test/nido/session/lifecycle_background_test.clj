(ns nido.session.lifecycle-background-test
  "up! :wait false makes a session addressable and hands its bring-up to a background process;
   that process is the ordinary blocking up!."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.io :as io]
   [nido.platform.lock :as lock]
   [nido.platform.process :as proc]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as state]
   [nido.test.lifecycle :refer [with-session]]
   [nido.platform.task-args :as task-args]))

(deftest wait-false-returns-addressable-without-bringing-the-container-up
  ;; a machine that gives its boot an id, and one that gives none
  (doseq [boot [{:id "B1" :began-at "2020-01-01T00:00:00Z"} nil]]
    (with-session {}
      (fn [wt {:keys [up spawned homes]}]
        (with-redefs [proc/host-boot (constantly boot)]
          (let [r (lifecycle/up! "feat" {:project "brian" :wait false})]
            (is (= {:session "feat" :boot-pid 4321} (dissoc r :log))
                "it returns the handoff of the bring-up it spawned")
            (is (re-find #"/state/brian--feat/logs/up\.log$" (:log r))
                "whose output is the session's own state directory's"))
          (is (empty? @up) "no container comes up in the calling process")
          (is (= ["feat"] @spawned) "one background bring-up is spawned")
          (is (= (cond-> {:project-dir wt :project-name "brian" :instance-id "brian--feat"
                          :runtime-key "feat" :session-name "feat" :boot-pid 4321}
                   boot (assoc :host-boot (:id boot)))
                 (dissoc (get (state/read-registry) wt) :created-at))
              (str "the placeholder names the bring-up and no container, so cwd resolution finds the session,"
                   " and the boot it was made in exactly where that has an id"))
          (is (= :booting (state/entry-phase (get (state/read-registry) wt))))
          (is (= [false] (map :design? @homes)) "the home is written, without the design"))))))

(deftest a-start-handed-over-carries-what-a-failed-start-keeps
  ;; the background up! is the one that keeps the failure, so what it is not told is lost
  (let [tmp  (fs/create-temp-dir)
        argv (atom nil)
        opts {:runtime-key "ws-1" :origin {:kind :unit :ws "ws-1" :unit "u"} :session-profile :full
              :profile {:services :all} :run-dir "/runs/r" :base "origin/main" :branch "b"}]
    (try
      (with-redefs [nido.platform.core/nido-home            (constantly (str tmp))
                    nido.platform.launch/operator-enclosure (constantly {:id "op"})
                    nido.platform.launch/start-owned!       (fn [_ a _ _] (reset! argv a) {:started true :pid 1})]
        (#'lifecycle/spawn-boot! "feat" {:project-name "brian"} (assoc opts :project "brian" :wait false)))
      (is (= [["feat"] (assoc opts :project "brian" :wait true)]
             (task-args/split-args (rest (drop-while #(not= "nido:session:up" %) @argv)))))
      (finally (fs/delete-tree tmp)))))

(deftest wait-false-hands-no-session-over-without-its-home
  ;; [addressable-before-services]
  (doseq [verb [nil "nido-b-verb-1"]]
    (with-session {}
      (fn [wt {:keys [up spawned kept]}]
        (with-redefs [lifecycle/verb-id (constantly verb)
                      nido.session.launcher/write-artifacts! (fn [& _] (throw (ex-info "no home can be made" {})))]
          (is (thrown-with-msg? Exception #"no home can be made"
                                (lifecycle/up! "feat" {:project "brian" :wait false})))
          (is (= [[] []] [@up @spawned]) "nothing is started behind it")
          (is (not (contains? (state/read-registry) wt)) "nothing says it is coming up")
          (is (= 1 (count @kept))))))))

(deftest a-placeholder-whose-registration-fails-is-not-left
  ;; the registry held the entry before the state directory's record was written, which can throw
  (doseq [stale? [false true]]
    (with-session {}
      (fn [wt {:keys [up kept]}]
        (when stale?
          (state/upsert-registry! wt {:instance-id "brian--feat" :container "c" :project-dir wt
                                      :project-name "brian" :created-at "2026-12-20T09:00:00Z"}))
        (with-redefs [state/container-alive? (constantly false)
                      lifecycle/verb-id (constantly "nido-b-verb-1")
                      nido.session.container/gone? (constantly false)
                      state/write-session! (fn [& _] (throw (ex-info "disk full" {})))]
          (is (thrown-with-msg? Exception #"disk full" (lifecycle/up! "feat" {:project "brian" :wait false}))))
        (is (= (when stale? "c") (:container (get (state/read-registry) wt))))
        (is (not= :booting (some-> (get (state/read-registry) wt) state/entry-phase)))
        (is (empty? @up))
        (is (= 1 (count @kept)))))))

(deftest a-registry-that-cannot-be-cleaned-hides-no-cause
  (with-session {:up (fn [_] (throw (ex-info "the app did not answer healthy" {})))}
    (fn [wt _]
      (state/upsert-registry! wt {:instance-id "brian--feat" :boot-pid 4321})
      (with-redefs [state/remove-from-registry! (fn [_] (throw (ex-info "disk full" {})))]
        (is (thrown-with-msg? Exception #"did not answer healthy"
                              (lifecycle/up! "feat" {:project "brian" :wait true})))))))

(deftest a-start-handed-over-briefs-no-services-an-earlier-up-recorded
  ;; [briefing-never-claims-unstarted-services]: a container that stopped without a down, by a
  ;; reboot, leaves its services record behind
  (doseq [verb [nil "nido-b-verb-1"]]
    (with-session {}
      (fn [_ _]
        (let [dir     (str (fs/create-dirs (state/instance-state-dir (state/session-key "brian" "feat"))))
              briefed (atom [])]
          (spit (str (fs/path dir "services.edn")) (pr-str {:container "c" :exports {}}))
          (with-redefs [lifecycle/verb-id (constantly verb)
                        launcher/write-artifacts! (fn [& _]
                                                    (swap! briefed conj (launcher/session-services "brian" "feat")))]
            (lifecycle/up! "feat" {:project "brian" :wait false}))
          (is (= [nil] (take 1 @briefed)) "its services are briefed as starting"))))))

(deftest wait-false-spawns-no-second-bring-up
  (testing "while a bring-up is running"
    (with-session {}
      (fn [wt {:keys [spawned up]}]
        (state/upsert-registry! wt {:instance-id "brian--feat" :boot-pid 4321})
        (with-redefs [proc/process-alive? #(= 4321 %)]
          (is (= 4321 (:boot-pid (lifecycle/up! "feat" {:project "brian" :wait false})))))
        (is (empty? @spawned))
        (is (empty? @up)))))
  (testing "for a profile that provisions no services, which is made in place"
    (with-session {:profile {:services [] :worktree {:strategy :jj}}}
      (fn [wt {:keys [spawned up]}]
        (lifecycle/up! "feat" {:project "brian" :wait false})
        (is (empty? @spawned))
        (is (empty? @up) "nothing to bring up")
        (is (some? (get (state/read-registry) wt)) "and it is registered"))))
  (testing "for a session up already, which is brought up again in place"
    (with-session {}
      (fn [wt {:keys [spawned up]}]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (with-redefs [state/container-alive? (constantly true)]
          (lifecycle/up! "feat" {:project "brian" :wait false}))
        (is (empty? @spawned))
        (is (= 1 (count @up))))))
  (testing "but not for one whose container stopped without a down (r5-sessions I1)"
    (with-session {}
      (fn [wt {:keys [spawned up]}]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (with-redefs [state/container-alive? (constantly false)]
          (lifecycle/up! "feat" {:project "brian" :wait false}))
        (is (= ["feat"] @spawned) "it is brought up in the background like any session that is down")
        (is (empty? @up))
        (is (= :booting (state/entry-phase (get (state/read-registry) wt)))
            "and its stale entry gives way to a placeholder, so no reader takes it for running")))))

(deftest the-bring-up-replaces-the-placeholder-whole
  (with-session {}
    (fn [wt {:keys [homes]}]
      (state/upsert-registry! wt {:instance-id "brian--feat" :boot-pid 4321})
      (lifecycle/up! "feat" {:project "brian" :wait true})
      (let [e (get (state/read-registry) wt)]
        (is (= "c" (:container e)))
        (is (= "r" (:route e)))
        (is (nil? (:boot-pid e)) "no pid is left to read the session as still starting"))
      (is (some? (get-in (last @homes) [:app :url])) "the home names its app"))))

(deftest a-failed-bring-up-removes-its-placeholder
  (with-session {:up (fn [_] (throw (ex-info "the app did not answer healthy" {})))}
    (fn [wt {:keys [kept]}]
      (state/upsert-registry! wt {:instance-id "brian--feat" :boot-pid 4321})
      (is (thrown? Exception (lifecycle/up! "feat" {:project "brian" :wait true})))
      (is (not (contains? (state/read-registry) wt))
          "the session reads down, not starting, once its bring-up has failed")
      (is (= 1 (count @kept)) "and the failure is kept"))))

(deftest a-start-that-fails-before-its-bring-up-removes-its-placeholder
  ;; outside nido's runtime the background up! finds its parent's placeholder already there
  (doseq [step [#'lifecycle/forget-kept! #'lifecycle/make-worktree!]]
    (with-session {}
      (fn [wt {:keys [kept]}]
        (state/upsert-registry! wt {:instance-id "brian--feat" :boot-pid 4321})
        (with-redefs-fn {step (fn [& _] (throw (ex-info "disk full" {})))
                         #'proc/process-alive? (constantly true)}
          (fn []
            (is (thrown-with-msg? Exception #"disk full" (lifecycle/up! "feat" {:project "brian" :wait false})))
            (is (contains? (state/read-registry) wt) "a start beside a live boot leaves that boot's placeholder")
            (is (thrown-with-msg? Exception #"disk full" (lifecycle/up! "feat" {:project "brian" :wait true})))))
        (is (not (contains? (state/read-registry) wt)) (str step))
        (is (= 2 (count @kept)) "and each failure is kept"))))
  (testing "a full entry is never touched"
    (with-session {}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (with-redefs-fn {#'lifecycle/make-worktree! (fn [& _] (throw (ex-info "disk full" {})))}
          #(is (thrown? Exception (lifecycle/up! "feat" {:project "brian"}))))
        (is (= "c" (:container (get (state/read-registry) wt))))))))

(deftest no-session-starts-in-anothers-worktree
  ;; [session-own-working-copy]: B given A's worktree ran its services there, and read A's entry as
  ;; its own, so started without admission
  (with-session {}
    (fn [wt {:keys [up kept homes]}]
      (let [base    (str (fs/parent wt))
            at      #(str (fs/path base %))
            admits  (atom 0)
            start!  (fn [s & [opts]]
                      (binding [lifecycle/*admit* (delay (swap! admits inc))]
                        (lifecycle/up! s (merge {:project "brian"} opts))))
            refused (fn [s path] (try (start! s {:path path}) nil
                                      (catch clojure.lang.ExceptionInfo e (select-keys (ex-data e) [:reason :held-by]))))
            anothers {:reason :anothers-worktree :held-by "brian/feat"}]
        (with-redefs [lifecycle/worktree-path (fn [_ _ n] (at n))]
          (start! "feat" {:runtime-key "ws-1"})
          (let [entry (get (state/read-registry) wt)
                quiet (fn [what]
                        (is (= entry (get (state/read-registry) wt)) what)
                        (is (= [1 1 1 0] [(count @up) (count @homes) @admits (count @kept)])
                            (str what ": nothing is brought up, briefed, admitted or kept"))
                        (is (not (fs/exists? (state/instance-state-dir "brian--b"))) what))]
            (is (= anothers (refused "b" wt)))
            (quiet "one that is up")
            (fs/create-sym-link (at "link") wt)
            (is (= anothers (refused "b" (at "link"))))
            (quiet "one reached through a link")
            (doseq [verb [lifecycle/restart! lifecycle/reset!]]
              (is (thrown-with-msg? Exception #"brian/feat" (verb "b" {:project "brian" :path wt}))))
            (quiet "a restart or a reset"))
          (testing "one that is down is its own still"
            (lifecycle/down! "feat" {:project "brian"})
            (is (= anothers (refused "b" wt)))
            (fs/delete (state/session-state-file "brian--feat"))
            (is (= {:reason :anothers-worktree :held-by "the session of brian--feat"} (refused "b" wt))
                "named by its worktree record alone"))
          (testing "what goes on working"
            (reset! up [])
            (doseq [d ["c" "plain"]] (fs/create-dirs (at d)))
            (start! "feat" {:path wt :runtime-key "ws-1"})
            (start! "feat" {:path wt :runtime-key "ws-1"})
            (start! "c" {:runtime-key "ws-1"})
            (start! "d" {:path (at "plain")})
            (start! "d" {:path (at "plain")})
            (is (= ["feat" "feat" "c" "d" "d"] (map :session @up)))
            (is (= {:reason :anothers-worktree :held-by "brian/d"} (refused "b" (at "plain")))
                "a plain directory is its first session's from then on"))
          (testing "a directory a destroyed session had is nobody's"
            (state/remove-from-registry! wt)
            (fs/delete-tree (state/instance-state-dir "brian--feat"))
            (start! "b" {:path wt})
            (is (= "b" (:session-name (get (state/read-registry) wt))))))))))

(deftest a-failed-bring-up-puts-back-the-stale-entry-it-replaced
  ;; r6-sessions N2: a background up of a session whose container stopped without a down (a reboot,
  ;; a dockerd restart) replaces its entry with a placeholder; when that bring-up fails, the entry
  ;; comes back — so the stopped container is still held as a casualty of its stop, and revived.
  (with-session {:up (fn [_] (throw (ex-info "the template is in use" {})))}
    (fn [wt _]
      (state/upsert-registry! wt {:instance-id "brian--feat" :container "c" :project-dir wt
                                  :project-name "brian" :created-at "2026-12-20T09:00:00Z"})
      (with-redefs [state/container-alive? (constantly false)
                    lifecycle/verb-id (constantly "nido-b-verb-1")
                    nido.session.container/gone? (constantly false)]
        (is (thrown? Exception (lifecycle/up! "feat" {:project "brian" :wait false}))))
      (let [e (get (state/read-registry) wt)]
        (is (= "c" (:container e)) "the stale entry is back, naming its stopped container")
        (is (not= :booting (state/entry-phase e)) "not the failed bring-up's placeholder")))))

(deftest a-stale-entry-comes-back-on-every-failure-and-only-while-its-container-is-there
  ;; r7-sessions N1: an admission that threw left the placeholder, and an entry naming a container
  ;; the bring-up had removed was put back.
  (testing "an admission that throws puts the stale entry back"
    (with-session {}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c" :project-dir wt
                                    :project-name "brian" :created-at "2026-12-20T09:00:00Z"})
        (with-redefs [state/container-alive? (constantly false)
                      lifecycle/verb-id (constantly "nido-b-verb-1")
                      nido.session.container/gone? (constantly false)]
          (binding [lifecycle/*admit* (delay (throw (ex-info "not entered" {:outcome :not-entered})))]
            (is (thrown? Exception (lifecycle/up! "feat" {:project "brian" :wait false})))))
        (let [e (get (state/read-registry) wt)]
          (is (= "c" (:container e)) "the stale entry is back")
          (is (not= :booting (state/entry-phase e)))))))
  (testing "a container the failed bring-up removed is not named again"
    (with-session {:up (fn [_] (throw (ex-info "run failed after rm -f" {})))}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c" :project-dir wt
                                    :project-name "brian" :created-at "2026-12-20T09:00:00Z"})
        (with-redefs [state/container-alive? (constantly false)
                      lifecycle/verb-id (constantly "nido-b-verb-1")
                      nido.session.container/gone? (constantly true)]
          (is (thrown? Exception (lifecycle/up! "feat" {:project "brian" :wait false}))))
        (is (nil? (get (state/read-registry) wt))
            "neither the placeholder nor an entry naming a removed container is left"))))
  (testing "a runtime that did not answer whether the container is there keeps the stale entry (r8-sessions N1)"
    (with-session {:up (fn [_] (throw (ex-info "the gate did not answer" {})))}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c" :project-dir wt
                                    :project-name "brian" :created-at "2026-12-20T09:00:00Z"})
        (with-redefs [state/container-alive? (constantly false)
                      lifecycle/verb-id (constantly "nido-b-verb-1")
                      nido.platform.launch/call! (fn [& _] {:exit 1 :err "error during connect: dial tcp: connection refused" :out ""})]
          (is (thrown? Exception (lifecycle/up! "feat" {:project "brian" :wait false}))))
        (is (= "c" (:container (get (state/read-registry) wt)))
            "the entry naming the stopped container stays, to be held as a casualty and revived")))))

(deftest a-failed-start-leaves-a-full-entry-alone
  (with-session {:up (fn [_] (throw (ex-info "boom" {})))}
    (fn [wt _]
      (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
      (is (thrown? Exception (lifecycle/up! "feat" {:project "brian"})))
      (is (contains? (state/read-registry) wt) "only a placeholder is the failed start's to remove"))))

(deftest a-session-keeps-a-state-directory-of-its-own
  ;; Two sessions of one workstream are on one runtime key, and are two containers: each copy of
  ;; each service is recorded in the session's own state directory, never the workstream's.
  (with-session {}
    (fn [_ {:keys [up]}]
      (lifecycle/up! "feat" {:project "brian" :runtime-key "ws-1"})
      (is (re-find #"/state/brian--feat$" (:state-dir (first @up))))
      (is (some? (io/read-edn (state/session-state-file "brian--feat")))
          "and the directory records whose it is, so no reclaim takes it while the session is down"))))

(deftest a-bring-up-s-state-dir-names-its-worktree-before-anything-is-provisioned
  ;; r2-sessions 12: a first up past the reclaim's grace had its copies released under it
  (let [seen (atom nil)]
    (with-session {:up (fn [ctx]
                         (reset! seen (state/read-instance-worktrees "brian--feat"))
                         {:container "c" :route "r"})}
      (fn [wt _]
        (lifecycle/up! "feat" {:project "brian" :wait true})
        (is (= [wt] @seen) "the reclaim reads it as a session down, not gone, while the container comes up")))))

(deftest a-start-waits-in-admission-holding-the-session
  ;; r4-sessions I1: a verb container's up queued in host admission must already hold the session,
  ;; so a destroy asked meanwhile waits behind it instead of being undone once it is admitted.
  (with-session {}
    (fn [wt {:keys [up]}]
      (let [seen (atom nil)]
        (with-redefs [lifecycle/verb-id (constantly "v-1")]
          (binding [lifecycle/*admit* (delay (reset! seen {:entry (get (state/read-registry) wt)
                                                           :held  (some? (lock/holder "session-brian--feat"))}))]
            (lifecycle/up! "feat" {:project "brian" :wait false})))
        (is (= "v-1" (get-in @seen [:entry :boot-verb]))
            "the placeholder naming this verb is written before admission is waited on")
        (is (:held @seen) "and the session's lock is held while it waits")
        (is (= 1 (count @up)) "then the container comes up"))))
  (testing "a session up already is briefed again without queueing in admission (N4)"
    (with-session {}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (let [admitted (atom false)]
          (with-redefs [state/container-alive? (constantly true)]
            (binding [lifecycle/*admit* (delay (reset! admitted true))]
              (lifecycle/up! "feat" {:project "brian" :wait true})))
          (is (false? @admitted))))))
  (testing "a session whose container stopped without a down is admitted: a revive after a reboot (r5-sessions I1)"
    (with-session {}
      (fn [wt {:keys [up]}]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (let [admitted (atom false)]
          (with-redefs [state/container-alive? (constantly false)]
            (binding [lifecycle/*admit* (delay (reset! admitted true))]
              (lifecycle/up! "feat" {:project "brian" :wait true})))
          (is (true? @admitted) "its start takes host admission like any other")
          (is (= 1 (count @up)))))))
  (testing "a background up in a verb container of such a session writes its placeholder before admission"
    (with-session {}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (let [seen (atom nil)]
          (with-redefs [state/container-alive? (constantly false)
                        lifecycle/verb-id (constantly "v-2")]
            (binding [lifecycle/*admit* (delay (reset! seen (get (state/read-registry) wt)))]
              (lifecycle/up! "feat" {:project "brian" :wait false})))
          (is (= "v-2" (:boot-verb @seen)))
          (is (nil? (:container @seen)) "the stale entry is replaced, so the caller's wait sees this verb take it")))))
  (testing "a caller's wait for a background up does not take a stale entry for the session taken"
    (with-session {}
      (fn [wt _]
        (state/upsert-registry! wt {:instance-id "brian--feat" :container "c"})
        (with-redefs [state/container-alive? (constantly false)
                      lifecycle/verb-state (fn [_] {})
                      lifecycle/taken-wait-ms 600]
          (let [t0 (System/currentTimeMillis)]
            (#'lifecycle/await-taken! {:started "v-3"} "feat" {:project "brian"})
            (is (>= (- (System/currentTimeMillis) t0) 600)
                "it waits for the verb to take the session, not returning on the stale entry")))))))

(deftest a-destroy-takes-the-sessions-hooks-out-of-the-worktree-it-points-at
  ;; r4-sessions N1: a :lite session's home points at the project's own checkout, whose
  ;; settings.local.json kept hooks that cd into the deleted home
  (with-session {}
    (fn [_ _]
      (let [removed (atom [])]
        (with-redefs [nido.session.launcher/remove-artifacts! (fn [p n] (swap! removed conj [p n]))
                      nido.session.lifecycle/remove-jj-workspace! (fn [& _] nil)
                      nido.session.lifecycle/remove-git-worktree! (fn [_ wt & _] (babashka.fs/delete-tree wt) nil)
                      nido.session.lifecycle/refuse-not-owned! (fn [& _] nil)
                      nido.session.lifecycle/keep-uncommitted-work! (fn [& _] nil)]
          (lifecycle/destroy! "feat" {:project "brian"}))
        (is (= [["brian" "feat"]] @removed))))))

(deftest a-start-whose-record-cannot-be-written-stops-the-container-it-made
  (doseq [[started? stops] [[true 1] [false 0]]]
    (testing (if started? "a container this bring-up made or started" "one that ran before")
      (with-session {:up (fn [_] {:container "c" :started? started?})}
        (fn [_ {:keys [down]}]
          (with-redefs [nido.session.lifecycle/register! (fn [& _] (throw (ex-info "disk full" {})))]
            (is (thrown-with-msg? Exception #"disk full" (lifecycle/up! "feat" {:project "brian"}))))
          (is (= stops (count @down)))))))
  (testing "one whose state directory could not be recorded has no entry naming the stopped container"
    (with-session {:up (fn [_] {:container "c" :started? true})}
      (fn [wt {:keys [down]}]
        (let [n (atom 0)]
          ;; the first write is before anything is provisioned, the second the registration's
          (with-redefs [state/write-session! (fn [& _] (when (= 2 (swap! n inc)) (throw (ex-info "disk full" {}))))]
            (is (thrown-with-msg? Exception #"disk full" (lifecycle/up! "feat" {:project "brian"})))))
        (is (= 1 (count @down)))
        (is (not (contains? (state/read-registry) wt))))))
  (testing "one whose home could not be written is up and recorded, and the start says it has none"
    (with-session {:up (fn [_] {:container "c" :started? true})}
      (fn [wt {:keys [down kept]}]
        (with-redefs [nido.session.launcher/write-artifacts! (fn [& _] (throw (ex-info "disk full" {})))]
          (is (thrown-with-msg? Exception #"brian/feat is up, but its session home could not be made: disk full"
                                (lifecycle/up! "feat" {:project "brian"}))))
        (is (= 1 (count @kept)))
        (is (empty? @down))
        (is (= "c" (:container (get (nido.session.state/read-registry) wt))))))))
