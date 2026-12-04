(ns nido.core.turn-run-facts-test
  "What `run-facts` reads of a turn from its directory alone: each run's launch, last write and
   whether it ended asking, and the conversation the executor kept — nil for whatever is absent."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.core.turn :as turn]))

(defn- with-root [f]
  (let [tmp (fs/create-temp-dir)]
    (try (f (str tmp)) (finally (fs/delete-tree tmp)))))

(defn- put! [root & parts+content]
  (let [content (last parts+content)
        f (apply io/file root (butlast parts+content))]
    (io/make-parents f)
    (spit f content)
    f))

(deftest a-turn-with-two-runs-the-first-resumed
  (with-root
    (fn [root]
      (put! root "ws-1" "t-1" "claude-session-id" "conv-abc\n")
      (put! root "ws-1" "t-1" "run-1" "launched" "1000")
      (.setLastModified (put! root "ws-1" "t-1" "run-1" "out" "{}") 2000)
      (put! root "ws-1" "t-1" "run-2" "launched" "3000")
      (.setLastModified (put! root "ws-1" "t-1" "run-2" "out" "{}") 4000)
      (put! root "ws-1" "t-1" "run-2" "outcome" "completed")
      (is (= {:conversation "conv-abc"
              :runs [{:run 1 :launched-ms 1000 :last-write-ms 2000 :asked? true}
                     {:run 2 :launched-ms 3000 :last-write-ms 4000 :asked? false}]
              :unreadable []}
             (turn/run-facts root "ws-1" "t-1"))
          "a run a later one resumes asked; the last run asked only as its kept outcome says"))))

(deftest a-last-run-asked-by-its-kept-outcome
  (with-root
    (fn [root]
      (put! root "ws-1" "t-2" "run-1" "launched" "1000")
      (put! root "ws-1" "t-2" "run-1" "outcome" "asked")
      (is (= {:conversation nil
              :runs [{:run 1 :launched-ms 1000 :last-write-ms nil :asked? true}]
              :unreadable []}
             (turn/run-facts root "ws-1" "t-2"))
          "no conversation kept and no output written read nil"))))

(deftest what-the-directory-lacks-reads-nil
  (with-root
    (fn [root]
      (testing "no turn directory at all"
        (is (= {:conversation nil :runs [] :unreadable []} (turn/run-facts root "ws-none" "t-none"))))
      (testing "a run directory holding nothing, beside entries that are not runs"
        (fs/create-dirs (io/file root "ws-1" "t-3" "run-1"))
        (put! root "ws-1" "t-3" "run-x" "launched" "5")
        (put! root "ws-1" "t-3" "launched" "garbage")
        (is (= {:conversation nil
                :runs [{:run 1 :launched-ms nil :last-write-ms nil :asked? false}]
                :unreadable []}
               (turn/run-facts root "ws-1" "t-3"))))
      (testing "an unparseable launch time reads nil rather than throwing"
        (put! root "ws-1" "t-4" "run-1" "launched" "not-a-number")
        (is (nil? (-> (turn/run-facts root "ws-1" "t-4") :runs first :launched-ms))))
      (testing "a kept file that does not read reads nil, and is named with why"
        (fs/create-dirs (io/file root "ws-1" "t-6" "claude-session-id"))
        (put! root "ws-1" "t-6" "run-1" "launched" "9")
        (let [f (turn/run-facts root "ws-1" "t-6")]
          (is (nil? (:conversation f)))
          (is (= ["claude-session-id"] (map :file (:unreadable f))))
          (is (string? (:why (first (:unreadable f))))))))))

(deftest runs-are-in-run-order-not-name-order
  (with-root
    (fn [root]
      (doseq [n [1 2 10]] (put! root "ws-1" "t-5" (str "run-" n) "launched" (str n)))
      (is (= [1 2 10] (mapv :run (:runs (turn/run-facts root "ws-1" "t-5")))))
      (is (= [true true false] (mapv :asked? (:runs (turn/run-facts root "ws-1" "t-5"))))))))

(deftest a-workstream-key-is-read-where-the-runner-lays-it
  (with-root
    (fn [root]
      ;; The runner names a turn's directory by the core's key for its workstream, encoded.
      (put! root "nido%2Fws-1" "t-1" "claude-session-id" "conv-k")
      (put! root "nido%2Fws-1" "t-1" "run-1" "launched" "7")
      (is (= {:conversation "conv-k" :runs [{:run 1 :launched-ms 7 :last-write-ms nil :asked? false}]
              :unreadable []}
             (turn/run-facts root "nido/ws-1" "t-1"))))))

(deftest a-turn-directory-that-does-not-list-is-named-not-read-as-runless
  (with-root
    (fn [root]
      (put! root "ws-1" "t-9" "claude-session-id" "conv-x\n")
      (put! root "ws-1" "t-9" "run-1" "launched" "1000")
      (let [d (io/file root "ws-1" "t-9")]
        ;; its files can still be opened by name, but the directory cannot be listed
        (fs/set-posix-file-permissions d "-wx------")
        (try
          (let [r (turn/run-facts root "ws-1" "t-9")]
            (is (= "conv-x" (:conversation r)))
            (is (= [] (:runs r)))
            (is (= [{:file "." :why "the turn's directory does not list"}] (:unreadable r))
                "its runs could not be told, and it says so"))
          (finally (fs/set-posix-file-permissions d "rwx------")))))))

(deftest a-turn-whose-directory-cannot-be-looked-at-is-named
  ;; File.exists answers false behind an ancestor that denies search: read as absent, the turn
  ;; would have no conversation and no runs and say nothing of it.
  (with-root
    (fn [root]
      (put! root "ws-1" "t-1" "claude-session-id" "conv-abc\n")
      (put! root "ws-1" "t-1" "run-1" "launched" "1000")
      (let [ws (io/file root "ws-1")]
        (fs/set-posix-file-permissions ws "rw-------")
        (try
          (let [facts (turn/run-facts root "ws-1" "t-1")]
            (is (= [] (:runs facts)))
            (is (= #{"." "claude-session-id"} (set (map :file (:unreadable facts))))
                "the directory and the conversation it keeps, named"))
          (finally (fs/set-posix-file-permissions ws "rwx------")))))))

(deftest a-run-whose-directory-cannot-be-looked-at-is-named
  (with-root
    (fn [root]
      (put! root "ws-1" "t-1" "run-1" "launched" "1000")
      (put! root "ws-1" "t-1" "run-2" "launched" "3000")
      (let [t (io/file root "ws-1" "t-1")]
        ;; listable, not searchable: the runs are listed and none can be looked at
        (fs/set-posix-file-permissions t "r--------")
        (try
          (let [facts (turn/run-facts root "ws-1" "t-1")]
            (is (= #{"run-1" "run-2" "claude-session-id"} (set (map :file (:unreadable facts))))))
          (finally (fs/set-posix-file-permissions t "rwx------")))))))
