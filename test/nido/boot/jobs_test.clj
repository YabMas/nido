(ns nido.boot.jobs-test
  (:require [clojure.test :refer [deftest is]]
            [nido.boot.jobs :as jobs]
            [nido.core.client :as client]
            [nido.metrology.sample :as sample]))

(deftest a-sessions-row-carries-only-its-chats-recorded-conversations
  ;; A headless Job run in the Session's worktree — finished or still running at the down — is
  ;; counted on its own AccountingRow; the Session's row carries the conversations its chat
  ;; recorded since its latest down, and no other [session-row] [tokens-only-from-the-store].
  (let [since (atom nil)]
    (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}
                                                    :down-at 1000
                                                    :chat-conversations {"chat-1" 5000 "chat-before" 500}}})
                  sample/dir-conversations (fn [_ _ s & _] (reset! since s)
                                             {"chat-1"      {"m" {:input 5}}
                                              "chat-before" {"m" {:input 9}}
                                              "job-conv"    {"m" {:input 70}}})]
      (is (= {"chat-1" {"m" {:input 5}}}
             (#'jobs/chat-conversations "session:nido/i" ["/w"])))
      (is (= 1000 @since) "its tokens are read from its latest down on"))))

(deftest a-session-whose-chat-recorded-nothing-carries-no-tokens
  (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}}})
                sample/dir-conversations (fn [& _] {"job-conv" {"m" {:input 70}}})]
    (is (= {} (#'jobs/chat-conversations "session:nido/i" ["/w"])))))

(deftest with-no-core-answering-the-operator-is-confirmed-by-its-store-record-alone
  ;; [owned-before-it-exists] [operator-enclosure]: no process is started to learn it, and a clutch
  ;; whose store records no operator — set up by no one — is refused, naming the setup command.
  (let [home (str (babashka.fs/create-temp-dir {:prefix "jobs-operator"}))
        ask  #((:owner (:recorder (jobs/launcher-ports))) {:kind :operator :id "operator:clutch"})]
    (try
      (with-redefs [client/open-operator! (constantly {:unavailable {:message "not running"}})
                    nido.core.release/nido-home (constantly home)]
        (let [r (ask)]
          (is (= :refused (:recorded r)))
          (is (re-find #"nido.core.release setup" (:cause r))))
        (babashka.fs/create-dirs (babashka.fs/path home "core"))
        (spit (str (babashka.fs/path home "core" "operator.edn")) (pr-str {:id "operator:clutch" :at 7}))
        (is (= {:recorded :committed :position 0 :committed-at 7} (ask))))
      (finally (babashka.fs/delete-tree home)))))
