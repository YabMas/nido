(ns nido.boot.jobs-test
  (:require [clojure.test :refer [deftest is]]
            [nido.boot.jobs :as jobs]
            [nido.coordinator.record.accounting :as accounting]
            [nido.metrology.sample :as sample]))

(deftest a-sessions-chat-leaves-out-what-its-directories-jobs-spent
  ;; A headless Job run in the Session's worktree is counted on its own AccountingRow; the
  ;; Session's down does not count it again as chat [tokens-only-from-the-store].
  (with-redefs [nido.boot.jobs/up-since                (constantly 1000)
                sample/dir-conversations      (fn [_ _ _ & _] {"chat-1" {"m" {:input 5}}
                                                               "job-conv" {"m" {:input 70}}})
                accounting/job-conversations (fn [_ _] {:conversations #{"job-conv"}})]
    (is (= {"chat-1" {"m" {:input 5}}}
           (#'jobs/chat-conversations "nido/s" ["/w"])))))
