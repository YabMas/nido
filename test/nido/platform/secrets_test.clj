(ns nido.platform.secrets-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.secrets :as secrets]))

(deftest a-host-without-a-keychain-keeps-each-secret-in-an-owner-only-file
  (let [home (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-root (constantly home)
                    secrets/keychain? (constantly false)]
        (testing "nothing stored reads as nil"
          (is (nil? (secrets/read-secret "nido-notion"))))
        (is (zero? (:exit (secrets/store-secret! "nido-notion" "tok-1"))))
        (is (= "tok-1" (secrets/read-secret "nido-notion")))
        (testing "a second store replaces the first"
          (secrets/store-secret! "nido-notion" "tok-2\n")
          (is (= "tok-2" (secrets/read-secret "nido-notion"))))
        (testing "readable by its owner alone"
          (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions (fs/path home "secrets")))))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions (fs/path home "secrets" "nido-notion")))))))
      (finally (fs/delete-tree home)))))

(deftest on-macos-a-secret-is-a-keychain-generic-password
  (let [calls (atom [])]
    (with-redefs [secrets/keychain? (constantly true)
                  clutch/current (constantly [:legacy "/h"])
                  secrets/sh! (fn [args] (swap! calls conj args) {:exit 0 :out " tok \n" :err ""})]
      (is (= "tok" (secrets/read-secret "nido-slack")))
      (is (= ["security" "find-generic-password" "-s" "nido-slack"] (take 4 (first @calls)))))))

(deftest a-keychain-item-carries-its-clutchs-name
  (let [calls (atom [])]
    (with-redefs [secrets/keychain? (constantly true)
                  clutch/current (constantly [:clutch {:name "brian" :home "/m-brian"}])
                  secrets/sh! (fn [args] (swap! calls conj args) {:exit 0 :out "tok" :err ""})]
      (secrets/read-secret "nido-slack")
      (secrets/store-secret! "nido-slack" "v")
      (is (= [["security" "find-generic-password" "-s" "nido-slack@brian@/m-brian"]
              ["security" "add-generic-password" "-s" "nido-slack@brian@/m-brian"]]
             (map #(vec (take 4 %)) @calls))))))

(deftest two-clutches-of-one-name-in-two-machine-directories-keep-two-items
  (let [kc  (atom {})
        sh! (fn [[_ verb _ item & more]]
              (case verb
                "find-generic-password" (if-let [v (get @kc item)] {:exit 0 :out v :err ""} {:exit 44 :out "" :err ""})
                "add-generic-password"  (do (swap! kc assoc item (last more)) {:exit 0 :err ""})))]
    (with-redefs [secrets/keychain? (constantly true) secrets/sh! sh!]
      (with-redefs [clutch/current (constantly [:clutch {:name "t" :home "/home/me/.nido-t"}])]
        (secrets/store-secret! "nido-slack" "the person's"))
      (with-redefs [clutch/current (constantly [:clutch {:name "t" :home "/tmp/nt-1-t"}])]
        (is (nil? (secrets/read-secret "nido-slack")) "a test run's clutch t reads no credential of the person's t")
        (secrets/store-secret! "nido-slack" "the test's"))
      (with-redefs [clutch/current (constantly [:clutch {:name "t" :home "/home/me/.nido-t"}])]
        (is (= "the person's" (secrets/read-secret "nido-slack")) "nor overwrites it")))))

(deftest adopting-moves-each-legacy-item-only-once-its-copy-reads-back
  (let [kc    (atom {"nido-notion" "n-tok" "nido-slack" "s-tok"})
        broken (atom #{"nido-slack@mothership@/m-mothership"})
        sh!   (fn [[_ verb _ item & more]]
                (case verb
                  "find-generic-password" (if-let [v (get @kc item)] {:exit 0 :out v :err ""} {:exit 44 :out "" :err ""})
                  "add-generic-password"  (do (when-not (@broken item) (swap! kc assoc item (last more))) {:exit 0 :err ""})
                  "delete-generic-password" (do (swap! kc dissoc item) {:exit 0 :err ""})))]
    (with-redefs [secrets/keychain? (constantly true)
                  secrets/sh! sh!
                  clutch/current (constantly [:clutch {:name "mothership" :home "/m-mothership" :mothership? true}])]
      (let [[tag r] (secrets/adopt-legacy-secrets! ["nido-notion" "nido-slack" "nido-absent"])]
        (is (= :moved tag) "answered as data, never thrown")
        (is (= ["nido-slack"] (keys (:failed r))) "a copy that does not read back is a failed move, not done")
        (is (str/includes? (get-in r [:failed "nido-slack"]) "did not read back"))
        (is (= ["nido-notion"] (:moved r)) "after moving every other one"))
      (is (= {"nido-notion@mothership@/m-mothership" "n-tok" "nido-slack" "s-tok"} @kc)
          "a copy that does not read back leaves its legacy item where it was")
      (reset! broken #{})
      (is (= [:moved {:moved ["nido-slack"] :failed {}}]
             (secrets/adopt-legacy-secrets! ["nido-notion" "nido-slack"])) "a re-run completes it")
      (is (= {"nido-notion@mothership@/m-mothership" "n-tok" "nido-slack@mothership@/m-mothership" "s-tok"} @kc)))
    (with-redefs [clutch/current (constantly [:clutch {:name "brian" :mothership? false}])]
      (is (= :refused (first (secrets/adopt-legacy-secrets! ["nido-notion"])))
          "refused, as data, outside the mothership"))))

(deftest a-legacy-item-that-will-not-delete-is-a-failed-move
  (let [kc     (atom {"nido-slack" "s-tok"})
        stuck  (atom true)
        sh!    (fn [[_ verb _ item & more]]
                 (case verb
                   "find-generic-password"   (if-let [v (get @kc item)] {:exit 0 :out v :err ""} {:exit 44 :out "" :err ""})
                   "add-generic-password"    (do (swap! kc assoc item (last more)) {:exit 0 :err ""})
                   "delete-generic-password" (if @stuck
                                               {:exit 1 :err "SecKeychainItemDelete: denied"}
                                               (do (swap! kc dissoc item) {:exit 0 :err ""}))))]
    (with-redefs [secrets/keychain? (constantly true)
                  secrets/sh! sh!
                  clutch/current (constantly [:clutch {:name "mothership" :home "/m-mothership" :mothership? true}])]
      (let [[_ r] (secrets/adopt-legacy-secrets! ["nido-slack"])]
        (is (= [] (:moved r)) "a legacy item left behind is not reported as moved")
        (is (contains? (:failed r) "nido-slack")))
      (reset! stuck false)
      (is (= [:moved {:moved ["nido-slack"] :failed {}}] (secrets/adopt-legacy-secrets! ["nido-slack"]))
          "a re-run removes it")
      (is (= {"nido-slack@mothership@/m-mothership" "s-tok"} @kc)))))
