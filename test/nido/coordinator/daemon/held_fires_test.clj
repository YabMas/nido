(ns nido.coordinator.daemon.held-fires-test
  "The held-fires store: one record per (project, trigger, identity), written once; a person's
   decision only on a :held record; a newer identity supersedes an item's awaiting records."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.daemon.held-fires :as held]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.core :as core]))

(defn- with-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- fire [identity & {:keys [ref] :or {ref "BR-9"}}]
  {:project :brian :trigger :watch :identity identity :ref ref :payload {:id ref}})

(deftest a-held-fire-is-stored-once-under-its-identity
  (with-home
    (fn []
      (is (= :held (held/hold! (fire "E1"))))
      (let [r (held/record :brian :watch "E1")]
        (is (= {:project :brian :trigger :watch :identity "E1" :ref "BR-9" :payload {:id "BR-9"}
                :state :held}
               (dissoc r :held-at)))
        (is (string? (:held-at r))))
      (testing "the same identity again stores nothing, in any state"
        (is (= :repeat (held/hold! (assoc (fire "E1") :payload {:other true}))))
        (is (= {:id "BR-9"} (:payload (held/record :brian :watch "E1"))))
        (held/decide! :brian :watch "E1" :discard)
        (is (= :repeat (held/hold! (fire "E1"))))
        (is (= :discarded (:state (held/record :brian :watch "E1")))))
      (testing "the store sits apart from the retry store and the queue"
        (is (fs/exists? (fs/path (cstate/coordinator-dir) "held")))))))

(deftest a-person-decides-only-a-held-record
  (with-home
    (fn []
      (held/hold! (fire "E1" :ref "BR-1"))
      (held/hold! (fire "E2" :ref "BR-2"))
      (is (= #{"E1" "E2"} (set (map :identity (held/awaiting)))))
      (is (= :firing (:state (held/decide! :brian :watch "E1" :fire))))
      (is (= #{"E1" "E2"} (set (map :identity (held/awaiting)))) ":firing still awaits its release")
      (is (:refused (held/decide! :brian :watch "E1" :discard)) "a :firing record is decided already")
      (is (= :discarded (:state (held/decide! :brian :watch "E2" :discard))))
      (is (:refused (held/decide! :brian :watch "E2" :fire)))
      (is (= :discarded (:state (held/record :brian :watch "E2"))) "a refusal writes nothing")
      (is (:refused (held/decide! :brian :watch "nope" :fire)))
      (is (nil? (held/record :brian :watch "nope")) "nor makes a record")
      (held/fired! (held/record :brian :watch "E1"))
      (is (= :fired (:state (held/record :brian :watch "E1"))))
      (is (empty? (held/awaiting))))))

(deftest a-newer-identity-supersedes-the-items-awaiting-records
  (with-home
    (fn []
      (held/hold! (fire "E1"))
      (held/hold! (fire "F1" :ref "BR-10"))
      (held/hold! (fire "N1" :ref nil))
      (held/supersede! :brian :watch "BR-9" "E2")
      (is (= :superseded (:state (held/record :brian :watch "E1"))))
      (is (= "E2" (:superseded-by (held/record :brian :watch "E1"))))
      (is (= :held (:state (held/record :brian :watch "F1"))) "another item is untouched")
      (testing "an item with no ref supersedes nothing"
        (held/supersede! :brian :watch nil "N2")
        (is (= :held (:state (held/record :brian :watch "N1")))))
      (testing "the newer identity's own record is not superseded"
        (held/hold! (fire "E2"))
        (held/supersede! :brian :watch "BR-9" "E2")
        (is (= :held (:state (held/record :brian :watch "E2"))))))))
