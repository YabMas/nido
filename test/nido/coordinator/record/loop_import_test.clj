(ns nido.coordinator.record.loop-import-test
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.loop-import :as loop-import]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.config :as config]
   [nido.platform.core :as core]))

(defn- old-loop!
  "A run dir from before loops had streams, holding `report` as report.json."
  [run-id report]
  (let [d (cstate/run-dir run-id)]
    (fs/create-dirs d)
    (spit (str (fs/path d "report.json")) (json/generate-string (assoc report :run-id run-id)))))

(deftest every-old-loop-is-imported-once-naming-the-workstream-only-where-the-ledger-does
  (let [tmp (str (fs/create-temp-dir {:prefix "nido-loop-import"}))]
    (try
      (with-redefs [core/nido-root      (constantly tmp)
                    config/read-projects (constantly {:brian {:directory "/x/brian"}})
                    ws/list-ids          (constantly ["ws-1" "ws-2"])
                    ws/entries-of        (fn [_ id kind]
                                           (case [id kind]
                                             ["ws-1" :review]
                                             [{:run-id "review-a"}]
                                             ["ws-2" :review-settled]
                                             [{:report-path (str (cstate/run-dir "review-c") "/report.json")}]
                                             []))]
        (old-loop! "review-a" {:status "converged" :started-at "2026-10-01T10:00:00Z"
                               :ended-at "2026-10-01T10:30:00Z" :rounds [{} {}]
                               :target {:cwd "/x/brian-worktrees/s1" :base "main"}})
        (old-loop! "review-c" {:status "running" :started-at "2026-10-02T10:00:00Z" :rounds [{}]
                               :target {:cwd "/x/brian-worktrees/s2" :base "main"}})
        (old-loop! "design-loop-d" {:status "cleared" :started-at "2026-10-03T10:00:00Z" :rounds []
                                    :target {:code-cwd "/x/brian"}})
        (old-loop! "design-loop-x" {:status "asked" :target {:cwd "/elsewhere/thing"}})
        (old-loop! "baseline-loop-e" {:status "cleared" :rounds [{}]
                                      :target {:cwd "/x/brian-worktrees/s3"
                                               :code-cwd (str (cstate/run-dir "baseline-loop-e") "/tree")}})
        (fs/create-dirs (cstate/run-dir "nido-session-recovery-1"))
        (let [{:keys [imported skipped]} (loop-import/import-all! (cstate/runs-dir))]
          (is (= ["baseline-loop-e" "design-loop-d" "review-a" "review-c"] imported)
              "a record loop whose :code-cwd is its reading tree resolves from the worktree it ran for")
          (is (= ["design-loop-x"] (map first skipped))
              "a worktree no registered project holds has no project to key the stream by"))
        (testing "each carries its kind, status, rounds, end time and the report, in one record"
          (let [a (records/loop-of (records/loop-key :brian "review-a"))]
            (is (= :converged (:status a)))
            (is (= 2 (:rounds a)))
            (is (= "2026-10-01T10:30:00Z" (:ended-at a)))
            (is (= {:ws "brian/ws-1" :kind :diff-review :imported? true}
                   (select-keys (:loop a) [:ws :kind :imported?])))
            (is (= 1 (:record-count a)))
            (is (= "converged" (:status (records/sealed-report :brian "review-a"))))))
        (testing "a report still running was left by a process that is gone"
          (let [c (records/loop-of (records/loop-key :brian "review-c"))]
            (is (= :abandoned (:status c)))
            (is (= "brian/ws-2" (get-in c [:loop :ws]))
                "recovered from the report path a ledger entry cites")))
        (testing "where no ledger entry cites the run the stream names no workstream"
          (let [d (records/loop-of (records/loop-key :brian "design-loop-d"))]
            (is (= :design-round (get-in d [:loop :kind])))
            (is (nil? (get-in d [:loop :ws])))))
        (testing "importing again adds nothing"
          (let [again (loop-import/import-all! (cstate/runs-dir))]
            (is (empty? (:imported again)))
            (is (= ["design-loop-x"] (map first (:skipped again)))
                "only what could not be imported is looked at again"))
          (is (= 1 (:record-count (records/loop-of (records/loop-key :brian "review-a")))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-worktree-path-names-its-project
  (with-redefs [config/read-projects (constantly {:brian {:directory "/x/brian"}
                                                  :inner {:directory "/x/brian/vendor/inner"}})]
    (is (= :brian (loop-import/project-of-path "/x/brian-worktrees/fix")))
    (is (= :brian (loop-import/project-of-path "/x/brian")))
    (is (= :inner (loop-import/project-of-path "/x/brian/vendor/inner/src")) "the longest match wins")
    (is (nil? (loop-import/project-of-path "/x/brianna")))
    (is (nil? (loop-import/project-of-path nil)))))

(deftest a-loop-whose-citations-cannot-be-read-waits-for-the-next-pass
  (let [tmp (str (fs/create-temp-dir {:prefix "nido-loop-import"}))]
    (try
      (with-redefs [core/nido-root       (constantly tmp)
                    config/read-projects (constantly {:brian {:directory "/x/brian"}})]
        (old-loop! "review-a" {:status "converged" :rounds [{}] :target {:cwd "/x/brian-worktrees/s1"}})
        (with-redefs [ws/list-ids (fn [_] (throw (ex-info "core unreachable" {})))]
          (let [{:keys [imported skipped]} (loop-import/import-all! (cstate/runs-dir))]
            (is (empty? imported) "imported now it would lose its workstream for good")
            (is (= ["review-a"] (map first skipped)))))
        (with-redefs [ws/list-ids   (constantly ["ws-1"])
                      ws/entries-of (fn [_ id kind] (if (= ["ws-1" :review] [id kind]) [{:run-id "review-a"}] []))]
          (is (= ["review-a"] (:imported (loop-import/import-all! (cstate/runs-dir)))))
          (is (= "brian/ws-1" (get-in (records/loop-of (records/loop-key :brian "review-a")) [:loop :ws]))
              "the next pass reads the citations and names the workstream")))
      (finally (fs/delete-tree tmp)))))
