(ns tasks.nido-rebase-test
  "The core's rebase step: what it tells bring-onto!, and that it reports the answer unchanged."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.lane.rebase :as lrebase]
            [nido.core.client :as core-client]
            [nido.executor.command :as command]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]
            [tasks.nido-rebase :as sut]))

(def ^:private unit {:base "c0" :session {:name "s1" :cwd "/w/s1"}})

(defn- step
  "What the step asked of bring-onto! and reported, with `outcome` its answer."
  [outcome & {:keys [states enclosures live members] :or {live #{} members {}}}]
  (let [asked (atom nil)
        out (with-redefs [core-client/state      (fn [k] (is (= "nido/ws-1" k)) {:state {:units {"u1" unit}}})
                          core-client/states     (fn [_] (or states {:states {}}))
                          core-client/enclosures (fn [_ _] (or enclosures {:enclosures []}))
                          enclosure/live         (fn [_] (if live {:live live} {:unavailable true :why "ps"}))
                          enclosure/members      (fn [_ id] (if-let [ms (members id)] {:members ms} {:unavailable true :why "ps"}))
                          launch/call!           (fn [& _] (throw (ex-info "nothing is run" {})))
                          lrebase/bring-onto!    (fn [p u c] (reset! asked [p u c]) outcome)]
              (with-out-str (sut/step-cmd ":project" "nido" ":ws-id" "ws-1" ":unit" "u1" ":onto" "c1")))]
    {:asked @asked :report (command/read-report out)}))

(deftest every-outcome-is-reported-as-it-was-answered
  (doseq [o [{:outcome :rebased :onto "c1" :from "c0"}
             {:outcome :conflicted :onto "c1" :paths ["a b.txt" "c.clj"]}
             {:outcome :occupied :onto "c1" :words "somebody is in /w/s1"}
             {:outcome :failed :onto "c1" :words "git said \"no\"\nand stopped"}]]
    (let [{[p u c] :asked :keys [report]} (step o)]
      (is (= o report))
      (is (= [:nido {:name "s1" :path "/w/s1"} "c0" "c1"] [p (:session u) (:base u) c])))))

(deftest a-step-that-cannot-read-its-unit-reports-a-failure
  (with-redefs [core-client/state (fn [_] {:unavailable {:socket "x" :message "the core is not running"}})]
    (let [r (command/read-report (with-out-str (sut/step-cmd ":project" "nido" ":ws-id" "ws-1" ":unit" "u1" ":onto" "c1")))]
      (is (= [:failed "c1"] [(:outcome r) (:onto r)]))
      (is (str/includes? (:words r) "not running")))))

(deftest what-nido-runs-itself-is-told-from-a-person-and-from-work-under-way
  (let [own (fn [& kvs] (get-in (apply step {:outcome :occupied :onto "c1" :words "x"} kvs) [:asked 1 :own-pids]))
        me  (.pid (java.lang.ProcessHandle/current))
        id  (fn [class n] (str "nido-enc-" (name class) "-" (format "%016x" n)))
        svc (id :session 1) chat (id :session 2) mine (id :job 3) other (id :job 4) done (id :job 5) op (id :operator 6)
        world [:live #{svc chat mine other done op}
               :members {svc [1] chat [2] mine [3] other [4] done [5] op [6]}
               :states {:states {"session:nido/i" {:chat-enclosures [{:enclosure {:id chat} :at 1}]}}}
               :enclosures {:enclosures [{:enclosure svc :job "svc" :owners [{:kind :session :id "session:nido/i"}]}
                                         {:enclosure mine :job "me" :owners [{:kind :workstream :id "nido/ws-1"}]}
                                         {:enclosure other :job "review" :owners [{:kind :workstream :id "nido/ws-1"}]}]}]]
    (testing "a Session's services and what an ended Job left are nobody; a chat, the operator's and a running Job's are not"
      (is (= #{me 1 5} (disj (apply own world) 3)))
      (is (not-any? (apply own world) [2 4 6])))
    (testing "what cannot be read is no answer"
      (is (nil? (own :live nil)))
      (is (nil? (own :states {:unavailable {:socket "x" :message "m"}})))
      (is (nil? (own :enclosures {:unavailable {:socket "x" :message "m"}})))
      (is (nil? (own :live #{svc} :members {}))))))

(deftest a-job-is-the-steps-own-only-in-its-own-stream
  ;; a Job's id is its stream's alone: the same id running in another stream is work under way
  (let [running [{:enclosure "e-mine" :ws "nido/ws-1" :job "j1" :owners [{:kind :workstream :id "nido/ws-1"}]}
                 {:enclosure "e-other" :ws "nido/ws-2" :job "j1" :owners [{:kind :workstream :id "nido/ws-2"}]}]
        own     (set (#'sut/own-enclosures #{"e-mine" "e-other"}
                                           {:ws "nido/ws-1" :job "j1" :chats #{} :running running}))]
    (is (contains? own "e-mine"))
    (is (not (contains? own "e-other")))))

(deftest the-figures-are-printed-with-what-they-count
  (let [lines (#'sut/figure-lines {:project "nido" :from 0 :to 86400000 :since 3600000
                                   :turns {:all 773 :moved-main-alone 408}
                                   :delay {:rebases 104 :median-ms 1500000 :p90-ms 6000000}
                                   :owed {:all 439 :rebased 104 :failed 2 :overtaken 322 :dropped 1 :open 10
                                          :answered 106 :agent 53 :agent-share (/ 53 439.0)}})]
    (is (some #(str/includes? % "408 of 773") lines))
    (is (some #(str/includes? % "median 25 min, p90 100 min, over 104") lines))
    (is (some #(str/includes? % "53 of 439 owed (12%)") lines) "the fraction and its percentage over all owed")
    (is (str/includes? (last lines) "nothing before it is counted"))))

(deftest the-figures-jvm-is-told-the-callers-clutch
  ;; [across-clutches-by-owner]: it runs in nido's source, whose clutch may be another
  (when (System/getProperty "babashka.version")
    (let [env (atom nil)]
      (with-redefs [clutch/child-env (fn [] {"NIDO_HOME" "/homes/mine"})
                    launch/sh!       (fn [opts & _] (reset! env (:env opts)) {:exit 0 :out "FIGURES {:project \"p\"}" :err ""})]
        (is (= {:project "p"} (#'sut/figures "p" 0 1)))
        (is (= {"NIDO_HOME" "/homes/mine"} @env))))))
