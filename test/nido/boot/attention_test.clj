(ns nido.boot.attention-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.boot.attention :as attention]))

(def ^:private gate {:project "brian" :ws-id "ws-1" :stage :in-progress :label "BR-1 · Fix it"})

(deftest items-key-each-kind-of-attention
  (let [its (attention/items {:gates    [gate]
                              :halt     {:source :auto :note "auto-halt: fail-rate" :halted-at "t0"}
                              :breakers [{:project :brian :trigger :triage
                                          :info {:consecutive-failures 3}}]})]
    (is (= #{[:gate "brian" "ws-1"] [:halt "t0"] [:breaker "brian" "triage"]}
           (set (keys its))))
    (is (= "BR-1 · Fix it" (:message (its [:gate "brian" "ws-1"]))))
    (is (= "brian · in-progress" (:subtitle (its [:gate "brian" "ws-1"]))))
    (is (= "auto-halt: fail-rate" (:message (its [:halt "t0"]))))
    (is (= "triage tripped after 3 consecutive failures"
           (:message (its [:breaker "brian" "triage"]))))))

(deftest first-look-summarises-instead-of-replaying
  (testing "nothing waiting — nothing posted"
    (is (= [] (attention/arrivals nil {}))))
  (testing "something waiting — one summary"
    (let [current (attention/items {:gates [gate (assoc gate :ws-id "ws-2")]})]
      (is (= ["2 things need your attention"]
             (map :message (attention/arrivals nil current)))))))

(deftest a-boot-s-casualties-are-one-item-named-in-the-first-look
  (let [cs      [{:boot-id "b1" :instance-id "brian--a" :project "brian"}
                 {:boot-id "b1" :instance-id "brian--b" :project "brian"}]
        current (attention/items {:gates [gate] :casualties cs})]
    (is (= #{[:gate "brian" "ws-1"] [:casualties "b1"]} (set (keys current))))
    (is (= ["2 things need your attention — 2 workstreams to revive"]
           (map :message (attention/arrivals nil current)))
        "one summary, counting the boot as one thing and naming its workstreams")
    (is (= ["2 workstreams died with the host — run `nido session:revive`"]
           (map :message (attention/arrivals #{[:gate "brian" "ws-1"]} current))))))

(deftest a-failed-upgrade-is-announced-once
  (let [current (attention/items {:failed-upgrade {:commit "0123456789ab" :words "the host path is gone"}})]
    (is (= ["nido's services are not on 01234567: the host path is gone"] (map :message (attention/arrivals #{} current))))
    (is (= [] (attention/arrivals (set (keys current)) current))))
  (is (= {} (attention/items {:failed-upgrade nil}))))

(deftest an-upgrade-nido-could-not-put-back-is-announced-once
  (let [current (attention/items {:cut-off-upgrade {:id "u1" :words "core set aside, and 5 recoveries failed: no space"}})]
    (is (= ["an upgrade was cut off with core set aside, and 5 recoveries failed: no space — run `nido core:upgrade`"]
           (map :message (attention/arrivals #{} current))))
    (is (= [] (attention/arrivals (set (keys current)) current)))))

(deftest only-new-keys-are-announced
  (let [current (attention/items {:gates [gate (assoc gate :ws-id "ws-2" :label "new one")]})]
    (is (= ["new one"]
           (map :message (attention/arrivals #{[:gate "brian" "ws-1"]} current))))
    (is (= [] (attention/arrivals (set (keys current)) current)))))

(deftest a-gate-that-leaves-and-returns-is-announced-again
  (let [current (attention/items {:gates [gate]})]
    (is (= 1 (count (attention/arrivals #{} current))))))

(deftest a-burst-is-coalesced
  (let [ns (mapv #(hash-map :message (str "g" %) :subtitle "brian") (range 10))
        out (attention/coalesce ns)]
    (is (= 4 (count out)))
    (is (= "and 7 more — brian" (:message (last out)))))
  (testing "up to limit+1 passes through untouched"
    (let [ns (mapv #(hash-map :message (str "g" %)) (range 4))]
      (is (= ns (attention/coalesce ns))))))

(deftest a-blocked-session-gets-a-notification-of-its-own
  (let [ns (attention/blocked-notifications (for [i (range 6)] {:project :brian :ws-id "w" :session (str "s" i)}))]
    (is (= 6 (count ns)) "never folded into an overflow count, however many at once")
    (is (every? #(re-find #"blocked" (:message %)) ns))))

(deftest a-turn-end-no-conductor-reads-is-announced-to-the-person
  (let [end (fn [m] (merge {:project :brian :ws-id "w" :session "plain" :run nil :instruction nil
                            :activated? false :conductor? false :event {:last-message "  all\n done  "}}
                           m))
        ns  (attention/turn-end-notifications
             [(end {})
              (end {:session "on" :activated? true})
              (end {:session "run" :run "r-1" :instruction {:for "r-1"}})
              (end {:session "c" :conductor? true})])]
    (is (= ["plain finished its turn — all done"] (map :message ns))
        "one on a workstream not activated; the activated one's is the conductor's, a Run's its Run's")))
