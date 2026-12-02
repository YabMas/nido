(ns tasks.nido-nrepl-test
  "nido:nrepl binds a port platform-process picked: one it picks and holds itself, or one handed
   it with the owner the clutch's port ledger holds it for — never 0, nor a port held for nobody
   or for another owner."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.process :as proc]
   [tasks.nido-nrepl :as sut]))

(defn- with-ledger [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [proc/port-ledger-path (constantly (str (fs/path tmp "ports.edn")))
                    proc/port-free?       (constantly true)]
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- refused? [opts]
  (try (sut/bind-port opts "/w") false
       (catch clojure.lang.ExceptionInfo _ true)))

(deftest nido-nrepl-binds-only-a-port-held-for-it
  (with-ledger
    (fn []
      (testing "without :port it picks one and holds it for itself"
        (let [[port owner] (sut/bind-port {} "/w")]
          (is (pos-int? port))
          (is (= "nido:nrepl /w" owner (proc/port-holder port)))))
      (testing "a port handed it binds only when held for the owner it names"
        (let [held (binding [proc/*port-owner* "brian--feat"] (proc/find-available-port 7000 50))]
          (is (= [held nil] (sut/bind-port {:port held :owner 'brian--feat} "/w")))
          (is (refused? {:port held :owner "brian--other"}) "another owner's port")
          (is (refused? {:port held}) "no owner named")))
      (is (refused? {:port 0 :owner "brian--feat"}) ":port 0 — the OS's pick, held by nobody")
      (is (refused? {:port 7999 :owner "brian--feat"}) "a port the ledger holds for nobody"))))
