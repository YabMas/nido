(ns nido.coordinator.lane.session-members-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.lane.session-members :as members]
            [nido.core.client :as client]
            [nido.platform.core :as core]
            [nido.session.state :as sstate]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (reset! @#'members/last-held nil)
           (reset! @#'members/refused #{}) (reset! @#'members/newer {})
           (reset! @#'members/offered #{})
           (f))
         (finally (reset! @#'members/last-held nil) (reset! @#'members/refused #{}) (reset! @#'members/newer {}) (reset! @#'members/offered #{})
                  (fs/delete-tree tmp)))))

(defn- entry [session instance & {:as more}]
  (merge {:project-name "p" :instance-id instance :session-name session :created-at (str (java.time.Instant/now))}
         more))

(defn- members-of [project instance]
  (update-vals (:members (client/value! (client/state (client/session-key project instance)) :state))
               #(dissoc % :at)))

(deftest every-session-of-one-runtime-is-handed-the-casualty-record
  (let [handed (atom [])
        reg    {"/wt/a" (entry "a" "p--ws-1") "/wt/b" (entry "b" "p--ws-1")}]
    (reset! @#'members/offered #{})
    (with-redefs [nido.session.casualties/record! (fn [es] (swap! handed into (map :session-name es)) {:outcome :held})]
      (#'members/hold-casualties! (select-keys reg ["/wt/a"]))
      (#'members/hold-casualties! reg)
      (#'members/hold-casualties! reg))
    (is (= ["a" "b"] @handed) "each once, though both name one instance")
    (reset! @#'members/offered #{})))

(deftest the-registry-s-membership-is-recorded-on-each-runtime
  (with-tmp
    (fn []
      (let [registry (atom {"/wt/a" (entry "a" "p--a" :nrepl-port 7001 :url "http://localhost:3101")
                            "/wt/b" (entry "b" "p--a" :runtime-key "ws-1")
                            "/wt/c" (entry "c" "p--c" :boot-pid 99)
                            "/wt/old" (entry "old" "p--o" :nrepl-port 7009 :created-at "2000-01-01T00:00:00Z")})]
        (with-redefs [sstate/read-registry (fn [] @registry)
                      ;; this boot's start as the runtime's kernel gives it (/proc), whatever host runs it
                      sstate/boot-began    (delay (.minusSeconds (java.time.Instant/now) 3600))]
          (is (= #{["a" :joined] ["b" :joined]} (set (map (juxt :name :op) (members/observe!)))))
          (is (= {"a" {:worktree "/wt/a" :lite? false :nrepl-port 7001 :url "http://localhost:3101"
                       :registered-at (get-in @registry ["/wt/a" :created-at])}
                  "b" {:worktree "/wt/b" :lite? true :runtime-key "ws-1"
                       :registered-at (get-in @registry ["/wt/b" :created-at])}}
                 (members-of "p" "p--a"))
              "a serving session and a lite one on one runtime; a boot still starting and one from before
               this host boot are no members")
          (is (= [] (members/observe!)) "nothing moved, nothing recorded")
          (testing "a member that leaves, and one whose ports move"
            (swap! registry dissoc "/wt/b")
            (swap! registry assoc-in ["/wt/a" :nrepl-port] 7002)
            (is (= #{["a" :joined] ["b" :left]} (set (map (juxt :name :op) (members/observe!)))))
            (is (= #{"a"} (set (keys (members-of "p" "p--a")))))
            (is (= 7002 (get-in (members-of "p" "p--a") ["a" :nrepl-port]))))
          (testing "another process that has seen nothing records nothing the core already holds"
            (reset! @#'members/last-held nil)
            (is (= [] (members/observe!)))))))))

(deftest one-another-process-recorded-is-seen-to-leave
  (with-tmp
    (fn []
      (let [registry (atom {}) e (entry "a" "p--a" :nrepl-port 7001) k (client/session-key "p" "p--a")
            record!  (fn [e] (nido.coordinator.agent/record-session-member!
                              {:session k :project "p" :instance-id "p--a" :name "a" :member (sstate/member "/wt/a" e) :up? true}))]
        (with-redefs [sstate/read-registry (fn [] @registry)]
          (is (= [] (members/observe!)))
          (record! e)
          (is (= [] (members/observe!)) "brought up and stopped between two passes, by a verb")
          (with-redefs [members/reread-ms 0]
            (is (= [["a" :left]] (map (juxt :name :op) (members/observe!)))))
          (is (= {} (members-of "p" "p--a")))
          (testing "and a newer registration is not taken out by the leaving of the one before"
            (reset! registry {"/wt/a" e})
            (members/observe!)
            (record! (assoc e :created-at (str (.plusSeconds (java.time.Instant/now) 5))))
            (reset! registry {})
            (is (= [] (members/observe!)))
            (is (= #{"a"} (set (keys (members-of "p" "p--a")))))
            (is (= [["a" :left]] (map (juxt :name :op) (members/observe!))) "read again at once, not in a minute")))))))

(deftest a-change-the-core-refuses-for-good-is-said-once-and-not-sent-again
  (with-tmp
    (fn []
      (let [sent (atom 0)
            err  (java.io.StringWriter.)]
        (with-redefs [sstate/read-registry (constantly {"/wt/a" (entry "a" "p--a" :nrepl-port 7001)})
                      nido.coordinator.agent/record-session-member!
                      (fn [_] (swap! sent inc) {:answer :core-refused :reason :not-a-session})]
          (binding [*err* err]
            (is (= [] (members/observe!)))
            (is (= [] (members/observe!)))))
        (is (= 1 @sent) "sent once")
        (is (= 1 (count (re-seq #"refused" (str err)))) "and said once")))))

(deftest a-registration-the-core-holds-a-newer-one-of-is-said-once-and-asked-again-a-minute-on
  ;; the clock was set back, so what runs was registered earlier than what the core holds
  (with-tmp
    (fn []
      (let [k       (client/session-key "p" "p--a")
            record! #(nido.coordinator.agent/record-session-member!
                      {:session k :project "p" :instance-id "p--a" :name "a" :member (sstate/member "/wt/a" %) :up? true})
            e       (entry "a" "p--a" :nrepl-port 7001)
            reads   (atom 0) sent (atom 0) err (java.io.StringWriter.)
            states  client/states send nido.coordinator.agent/record-session-member!]
        (record! (assoc e :created-at (str (.plusSeconds (java.time.Instant/now) 3600))))
        (with-redefs [sstate/read-registry (constantly {"/wt/a" e})
                      client/states        (fn [& a] (swap! reads inc) (apply states a))
                      nido.coordinator.agent/record-session-member! (fn [o] (swap! sent inc) (send o))]
          (binding [*err* err]
            (dotimes [_ 20] (is (= [] (members/observe!))))
            (is (= [2 2] [@reads @sent]) "read again at once, once, and then not for a minute")
            (reset! @#'members/read-at 0)
            (dotimes [_ 20] (members/observe!))
            (is (= [3 3] [@reads @sent]))))
        (is (= 1 (count (re-seq #"refused joined a on session:p/p--a — :newer-registration" (str err)))))))))

(deftest a-change-the-core-did-not-answer-is-made-on-the-next-pass
  (with-tmp
    (fn []
      (let [answer (atom {:answer :unreachable :cause "away"})]
        (with-redefs [sstate/read-registry (constantly {"/wt/a" (entry "a" "p--a" :nrepl-port 7001)})
                      nido.coordinator.agent/record-session-member! (fn [_] @answer)]
          (is (= [] (members/observe!)))
          (reset! answer {:answer :recorded})
          (is (= ["a"] (map :name (members/observe!)))))))))

(deftest who-is-up-is-read-from-the-core-and-asked-of-nothing-else
  (with-tmp
    (fn []
      (let [up    (requiring-resolve 'nido.coordinator.work/live-session-names)
            asked (atom 0)]
        (with-redefs [sstate/read-registry (constantly {"/wt/l" (entry "lite-1" "p--l")
                                                        "/wt/a" (entry "mine" "p--w" :nrepl-port 1)
                                                        "/wt/b" (entry "beside" "p--w" :nrepl-port 2)})
                      sstate/session-live? (fn [& _] (swap! asked inc) true)]
          (members/observe!)
          (is (= #{"lite-1"} (up "p")) "one that runs services has not been seen up by being registered")
          (client/value! (client/command! (client/session-key "p" "p--w") "b1"
                                          {:command :record-session-beat :name "mine" :beat-at (System/currentTimeMillis)})
                         :events)
          (is (= #{"lite-1" "mine"} (up "p")))
          (is (= #{"mine"} (up "p" #{"mine" "beside" "unknown"})) "of those named, whichever runtime holds each")
          (is (= #{} (up "q")))
          (is (= 0 @asked) "no session's heartbeat or port is asked"))))))

(deftest the-sessions-a-reboot-stopped-are-held-for-their-revive-once
  (with-tmp
    (fn []
      (let [held (atom [])]
        (with-redefs [sstate/read-registry (constantly {"/wt/old" (entry "old" "p--o" :nrepl-port 7009
                                                                          :created-at "2000-01-01T00:00:00Z")})
                      nido.session.casualties/record! (fn [es] (swap! held conj (mapv :instance-id es)) {:outcome :held})]
          (members/observe!)
          (members/observe!))
        (is (= [["p--o"]] @held) "handed the casualty record once, and not made a member")))))
