(ns nido.coordinator.record.fabric-test
  "The project's fabric ledger: many review runs writing at once, in this process and others, each
   its own file, and a reader that sees every whole write and never part of one."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.state :as state]))

(defn- evidence [id]
  {:id id :subject "design:c" :aspect :truth :verdict :holds :by "judge"
   :at (java.util.Date. 1000) :trace [["design:c" "d1"]]})

(deftest concurrent-writers-never-share-a-file-and-every-record-reads-back
  (let [home (str (fs/create-temp-dir {:prefix "nido-fabric-ledger"}))]
    (try
      (with-redefs [state/nido-root (constantly home)]
        (testing "runs writing at once, on threads, each appending to its own file five times"
          (let [writers (for [w (range 16)]
                          (future (doseq [b (range 5)]
                                    (rf/write-project-records!
                                     "p" (str "run-" w) (for [r (range 3)] (evidence (str "t" w "-" b "-" r)))))))]
            (run! deref (doall writers))
            (let [rs (rf/read-project-records "p")]
              (is (= 240 (count rs)))
              (is (= 240 (count (set (map :id rs)))) "no record lost, none twice")
              (is (= 16 (count (rf/project-ledger-files "p"))) "every run a file of its own, appended to whole"))))
        (testing "a record already there is not written again"
          (is (= [] (rf/write-project-records! "p" "run-x" [(evidence "t0-0-0")])))
          (is (= [(evidence "fresh")] (rf/write-project-records! "p" "run-x" [(evidence "t0-0-0") (evidence "fresh")]))))
        (testing "other processes writing at once, each a file of its own"
          (let [dir   (rf/project-ledger-dir "p")
                procs (for [w (range 4)]
                        (p/process ["bb" "-e"
                                    (str "(require '[babashka.fs :as fs])"
                                         "(dotimes [b 5]"
                                         "  (let [nm (format \"%013d-%s.edn\" (System/currentTimeMillis) (random-uuid))"
                                         "        tmp (fs/path \"" dir "\" (str \".\" nm \".tmp\"))]"
                                         "    (spit (str tmp) (pr-str {:id (str \"proc" w "-\" b) :subject \"design:c\""
                                         "                             :aspect :truth :verdict :holds :by \"judge\""
                                         "                             :at (java.util.Date. 1000) :trace [[\"design:c\" \"d1\"]]}))"
                                         "    (fs/move tmp (fs/path \"" dir "\" nm) {:atomic-move true})))")]
                                   {:out :string :err :string}))
                reader (future (loop [n 0]
                                 (when (< n 200)
                                   (doseq [r (rf/read-project-records "p")] (assert (string? (:id r))))
                                   (recur (inc n)))))]
            (is (every? #(zero? (:exit @%)) procs) (str/join (map (comp :err deref) procs)))
            @reader
            (is (= 20 (count (filter #(str/starts-with? (:id %) "proc") (rf/read-project-records "p")))))
            (is (empty? (fs/glob dir ".*.tmp")) "no temporary file is left behind"))))
      (finally (fs/delete-tree home)))))
