(ns nido.boot.launcher-test
  (:require [babashka.fs]
            [clojure.test :refer [deftest is]]
            [nido.boot.launcher :as launcher]
            [nido.core.client :as client]
            [nido.core.release]))

(deftest with-no-core-answering-the-operator-is-confirmed-by-its-store-record-alone
  ;; [owned-before-it-exists] [operator-enclosure]: no process is started to learn it, and a clutch
  ;; whose store records no operator — set up by no one — is refused, naming the setup command.
  (let [home (str (babashka.fs/create-temp-dir {:prefix "jobs-operator"}))
        ask  #((:owner (:recorder (launcher/launcher-ports))) {:kind :operator :id "operator:clutch"})]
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

(deftest a-core-that-takes-the-question-and-says-nothing-holds-nobody
  ;; what puts a cut-off upgrade back runs beside a new core that may be stuck: its first command
  ;; would wait for that core's word for ever
  (let [home (str (babashka.fs/create-temp-dir {:prefix "jobs-operator"}))
        ask  #((:owner (:recorder (launcher/launcher-ports))) {:kind :operator :id "operator:clutch"})]
    (try
      (babashka.fs/create-dirs (babashka.fs/path home "core"))
      (spit (str (babashka.fs/path home "core" "operator.edn")) (pr-str {:id "operator:clutch" :at 7}))
      (with-redefs [client/open-operator! (fn [] @(promise))
                    nido.core.release/nido-home (constantly home)
                    launcher/operator-ms 50]
        (is (= {:recorded :committed :position 0 :committed-at 7} (deref (future (ask)) 5000 :held))))
      (finally (babashka.fs/delete-tree home)))))
