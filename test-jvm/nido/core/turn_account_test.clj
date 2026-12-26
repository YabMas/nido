(ns nido.core.turn-account-test
  "r4-core 8: the account a refused Attempt charges is the one the core handed it — never one a file
   in its run directory (on the machine volume, which the Job writes) names."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [nido.core.turn :as turn]
            [nido.platform.claude-accounts :as accounts]))

(deftest a-refused-attempt-charges-the-account-the-core-handed-it
  (let [dir     (io/file (System/getProperty "java.io.tmpdir") (str "nido-turn-account-" (random-uuid)))
        charged (atom [])
        report  (constantly {:status :failed :api-error {:status 401 :type "authentication_error"}})]
    (.mkdirs dir)
    ;; what a Job could write beside its own output, naming another account
    (spit (io/file dir "claude-account") "victim")
    (with-redefs [accounts/spent! (fn [a until why] (swap! charged conj [a until why]) nil)]
      (#'turn/charge-account! {:report report} "ws-1" "job-1" 1 "handed" {:stdout "x"})
      (#'turn/charge-account! {:report report} "ws-1" "job-2" 1 nil {:stdout "x"}))
    (is (= [["handed" nil "the token was refused"]] @charged)
        "only the handed account is charged; with none handed, none is")))

(deftest no-account-record-is-kept-outside-the-runtime
  ;; no control socket here: nothing is written where a Job could rewrite it
  (when-not (System/getenv "NIDO_CTL_SOCKET")
    (is (nil? (#'turn/account-file "ws-1" "job-1" 1)))
    (is (nil? (#'turn/handed-account "ws-1" "job-1" 1)))))

(deftest an-attempt-that-never-starts-leaves-no-account-record
  ;; r8-sessions N4: the record written before a launch is removed when the launch is refused or
  ;; throws, not only once an Attempt's refusal is charged
  (let [f (io/file (System/getProperty "java.io.tmpdir") (str "nido-handed-" (random-uuid)))]
    (spit f "acct-a")
    (with-redefs-fn {#'turn/account-file (fn [_ _ _] f)}
      #(#'turn/forget-account! "ws-1" "job-1" 1))
    (is (not (.exists f)) "forgotten")
    (with-redefs-fn {#'turn/account-file (fn [_ _ _] nil)}
      #(is (nil? (#'turn/forget-account! "ws-1" "job-1" 1)) "outside the runtime there is none to forget"))))
