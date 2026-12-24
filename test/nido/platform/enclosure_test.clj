(ns nido.platform.enclosure-test
  "What the Enclosure port lists on a host whose driver changed between two starts [reap-converges]
   [owner-ends-enclosure-ends]."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.platform.enclosure.systemd :as systemd]))

(def ^:private darwin-id "nido-enc-job-0123456789abcdef")
(def ^:private systemd-id "nido-jobs-job:x_0123456789abcdef.slice")

(defn- on
  "`f` called on a host with a systemd to ask, `driver` enclosing there now."
  [driver f]
  (with-redefs-fn {#'enclosure/host-driver  (constantly driver)
                   #'enclosure/systemd-host? (constantly true)
                   #'container/driver (assoc container/driver :present? (constantly false))} f))

(defn- answers
  "A bounded call answering `ps` and `systemctl`, `:silent` for one that lapses."
  [{:keys [ps systemctl]}]
  (fn [argv opts]
    (assert (pos-int? (:timeout-ms opts)) "asked under a limit")
    (let [out (case (first argv) "ps" ps "systemctl" systemctl)]
      (if (= :silent out) {:timed-out true} {:exit 0 :out out :err ""}))))

(def ^:private ps-line (str "  7  1  7  100  0.0 sleep 9 NIDO_ENCLOSURE=" darwin-id "\n"))
(def ^:private unit-line (str systemd-id " loaded active active x\n"))

(deftest both-drivers-that-may-have-enclosed-here-are-listed
  (doseq [driver [:systemd :darwin]]
    (on driver #(is (= {:live #{darwin-id systemd-id}}
                       (enclosure/live (answers {:ps ps-line :systemctl unit-line})))))))

(deftest a-driver-that-does-not-answer-is-never-read-as-listing-none
  (testing "fallen back from a systemd that is silent"
    (on :darwin #(let [r (enclosure/live (answers {:ps ps-line :systemctl :silent}))]
                   (is (= #{darwin-id} (:live r)))
                   (is (string? (:partial r)))
                   (is (enclosure/another-drivers? systemd-id))
                   (is (not (enclosure/another-drivers? darwin-id))))))
  (testing "the userland one silent, on systemd"
    (on :systemd #(let [r (enclosure/live (answers {:ps :silent :systemctl unit-line}))]
                    (is (= #{systemd-id} (:live r)))
                    (is (string? (:partial r)))
                    (is (enclosure/another-drivers? darwin-id)))))
  (testing "the one enclosing here now"
    (on :systemd #(is (:unavailable (enclosure/live (answers {:ps ps-line :systemctl :silent})))))
    (on :darwin #(is (:unavailable (enclosure/live (answers {:ps :silent :systemctl unit-line})))))))

(deftest a-systemd-gone-from-the-host-it-enclosed-on-is-still-asked
  (let [live (fn [linux?]
               (with-redefs-fn {#'enclosure/host-driver (constantly :darwin)
                                #'systemd/linux?        (constantly linux?)
                                #'systemd/systemd-run   (constantly nil)
                                #'container/driver (assoc container/driver :present? (constantly false))}
                 (fn [] (enclosure/live (fn [argv _]
                                          (if (= "ps" (first argv))
                                            {:exit 0 :out ps-line :err ""}
                                            {:not-started true :message "no systemctl"}))))))]
    (testing "its bus and its systemd-run gone, what it made is unread, not absent"
      (let [r (live true)]
        (is (= #{darwin-id} (:live r)))
        (is (string? (:partial r)))))
    (testing "a host systemd never encloses on has nothing of its to miss"
      (is (= {:live #{darwin-id}} (live false))))))

(deftest an-id-no-driver-made-is-no-other-drivers
  (is (false? (enclosure/another-drivers? "e1"))))
