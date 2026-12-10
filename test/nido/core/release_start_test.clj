(ns nido.core.release-start-test
  (:require [clojure.test :refer [deftest is]]
            [nido.core.release :as release]))

(deftest a-start-hands-the-executor-a-job-running-on-a-closed-workstream
  ;; A landing job's own land:record closes its workstream while the job still runs; a start
  ;; that took back only open workstreams left that job reading running forever.
  (let [wss [{:ws "open-idle"      :state {:closed? false :jobs {"t" {:status :completed :attempt 1 :exited 1}}}}
             {:ws "open-running"   :state {:closed? false :jobs {"t" {:status :running :attempt 1}}}}
             {:ws "closed-running" :state {:closed? true  :jobs {"t" {:status :completed :attempt 1 :exited 1}
                                                                  "u" {:status :running :attempt 1}}}}
             {:ws "closed-idle"    :state {:closed? true  :jobs {}}}]]
    (is (= ["open-running" "closed-running"] (map :ws (#'release/with-awaited-attempts wss))))))

(def ^:private wss
  [{:ws "brian/a" :state {:units {"u" {:id "u" :status :open :session {:status :ready :cwd "/w/u"}}
                                  "v" {:id "v" :status :open :session {:status :failed}}
                                  "f" {:id "f" :status :finished :session {:status :ready :cwd "/w/f"}}}}}
   {:ws "brian/b" :state {:closed? true
                          :units {"x" {:id "x" :status :open :session {:status :ready :cwd "/w/x"}}}}}])

(deftest a-host-boot-loses-every-ready-session-of-an-open-unit
  (is (= [{:key "boot/B2/brian/a/u" :ws "brian/a" :command {:command :record-session-lost :unit "u"}}]
         (release/sessions-lost "B2" wss))))

(deftest the-boot-is-accounted-for-once
  (let [f (java.io.File/createTempFile "host-boot" ".edn")
        sent (atom [])
        submit (fn [c] (swap! sent conj c) (doto (promise) (deliver {:events []})))]
    (try
      (.delete f)
      (with-redefs-fn {#'release/host-boot-id (constantly "B1")}
        #(#'release/account-for-boot! f submit wss))
      (is (empty? @sent) "a home with no boot recorded assumes nothing")
      (with-redefs-fn {#'release/host-boot-id (constantly "B1")}
        #(#'release/account-for-boot! f submit wss))
      (is (empty? @sent) "nor does a start within the same boot")
      (with-redefs-fn {#'release/host-boot-id (constantly "B2")}
        #(#'release/account-for-boot! f submit wss))
      (is (= ["boot/B2/brian/a/u"] (map :key @sent)) "a start after a host boot records the loss")
      (is (= "B2" (:id (read-string (slurp f)))))
      (finally (.delete f)))))

(deftest a-start-hands-the-executor-a-job-the-store-cancelled-until-it-has-exited
  ;; A store-cancelled run lives on until its process ends; a start that took back only running
  ;; jobs left it unwatched, and its stuck mark standing forever.
  (let [wss [{:ws "cancelled-live"   :state {:jobs {"t" {:status :cancelled :ended-by :takeover :attempt 1}}}}
             {:ws "cancelled-exited" :state {:jobs {"t" {:status :cancelled :ended-by :takeover :attempt 1 :exited 1}}}}
             {:ws "deadline"         :state {:jobs {"t" {:status :cancelled :attempt 1 :exited 1}}}}]]
    (is (= ["cancelled-live"] (map :ws (#'release/with-awaited-attempts wss))))))

;; ── the start sweep ──────────────────────────────────────────────────────────

(deftest the-sweep-takes-only-what-nothing-claims
  (let [tree {10 [11 12] 20 [21] 30 [] 40 [41] 50 []}]
    (is (= [30 50]
           (release/leftovers {:own 10 :in-cgroup [10 11 12 20 21 30 40 41 50]
                               :claimed [20 40] :descendants #(get tree % [])}))
        "the core and its children, a running run's wrapper and a live session's service with
         theirs are spared; the rest — a renderer, a stale shell — are taken")
    (is (= [] (release/leftovers {:own 10 :in-cgroup [10] :claimed [] :descendants (constantly [])})))))

(deftest a-live-sessions-services-and-every-cluster-are-claimed
  (let [home (str (java.nio.file.Files/createTempDirectory "sweep-home" (make-array java.nio.file.attribute.FileAttribute 0)))
        put! (fn [rel s] (let [f (java.io.File. (str home "/" rel))] (.mkdirs (.getParentFile f)) (spit f s)))]
    (put! "state/brian--a/session.edn" (pr-str {:service-states {:repl {:pid 101 :pid-file "x"} :pg {}}
                                               :member-states {"/w" {:local-edn {:path "p"}}}}))
    (put! "state/brian--b/session.edn" "not edn {")
    (put! "state/brian--c/worktree.edn" (pr-str {:pid 999}))
    (put! "state/brian--c/pg-data/postmaster.pid" "202\n/data\n")
    (put! "shared/brian/pg-data/postmaster.pid" "303\n/data\n")
    (put! "test-pg/brian/pg-data/postmaster.pid" "404\n/data\n")
    (is (= #{101 202 303 404} (release/session-claimed-pids home))
        "a record's service pids and every postmaster; a down session's worktree.edn claims nothing")
    (is (= {101 {:kind :service :parts ["brian--a" "repl"]}
            202 {:kind :pg :parts ["state" "brian--c"]}
            303 {:kind :pg :parts ["shared" "brian"]}
            404 {:kind :pg :parts ["test-pg" "brian"]}}
           (release/session-claims home))
        "each claimed root with the owner its claiming record names")))

(deftest a-core-outside-its-unit-sweeps-nothing
  ;; This JVM is no nido-core.service: its cgroup is a test runner's, which the sweep must never take.
  (is (nil? (release/sweep! {:home "/nonexistent"} []))))

(deftest a-start-resumes-the-claims-that-held-at-the-last-stop-once
  (let [f      (java.io.File/createTempFile "stopped" ".edn")
        sent   (atom [])
        submit (fn [c] (swap! sent conj c) (doto (promise) (deliver {:events []})))
        claims [{:ws "p/live"     :state {:review-claim {:loop "r1" :lease-until 1100}}}
                {:ws "p/expired"  :state {:review-claim {:loop "r2" :lease-until 900}}}
                {:ws "p/released" :state {}}]]
    (try
      (.delete f)
      (#'release/resume-claims! f submit claims)
      (is (empty? @sent) "a stop that left no record — a crash — resumes nothing")
      (spit f (pr-str {:at 1000}))
      (#'release/resume-claims! f submit claims)
      (is (= ["resume-claim/1000/p/live"] (map :key @sent))
          "only a claim whose lease was unexpired at the stop")
      (is (= {:command :resume-review-claim :stopped-at 1000} (dissoc (:command (first @sent)) :now)))
      (is (not (.exists f)) "the record is read once")
      (#'release/resume-claims! f submit claims)
      (is (= 1 (count @sent)))
      (finally (.delete f)))))

(deftest an-attempt-s-end-is-metered-from-its-conversation-s-transcript
  ;; [every-attempt-is-metered]
  (let [sent   (atom nil)
        reads  (atom [])
        state  {:jobs {"j" {:launch {:attempt 2 :at 200 :executor-state {:conversation "c2"}}
                            :machine {:attempts [{:started-at 100 :executor-state {:conversation "c1"}}
                                                 {:started-at 200 :executor-state {:conversation "c2"}}]}}}}
        submit (#'release/transcript-metered #(reset! sent %) {"ws" state}
                                             (fn [conv since] (swap! reads conj [conv since])
                                               (if (= "none" conv) {} {"m" {:output 7}})))
        ended  (fn [cmd] {:ws "ws" :key "k" :command (merge {:command :record-outcome :job "j"} cmd)})]
    (submit (ended {:attempt 2 :measured {:tokens {"m" {:output 1}}}}))
    (is (= {"m" {:output 7}} (get-in @sent [:command :measured :tokens])) "the transcript's count, not the executor's")
    (submit (ended {:attempt 1 :measured {:tokens {}}}))
    (is (= ["c1" 100] (last @reads)) "a late report of an earlier Attempt reads its own conversation from its own start")
    (submit (ended {:attempt 2 :measured {:conversation "none" :tokens {"m" {:output 1}}}}))
    (is (= {"m" {:output 1}} (get-in @sent [:command :measured :tokens]))
        "where the host holds no transcript, the executor's read stands")
    (submit {:ws "ws" :key "k2" :command {:command :open-job :job "x"}})
    (is (= {:command :open-job :job "x"} (:command @sent)) "a command that reports no end is passed on as it is")))
