(ns nido.bench.memory-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.bench.memory :as bench]
   [nido.platform.admission :as admission]
   [nido.platform.host :as host]
   [nido.platform.lock :as lock]
   [nido.session.engine :as engine]
   [nido.session.lifecycle :as lifecycle]))

(deftest a-boot-is-not-measured-on-a-runtime-another-session-is-on
  ;; With a still on the workstream's runtime, b's down/up would only leave and rejoin a's JVM:
  ;; the lever is refused before any deps file is patched or any session moved.
  (let [tmp     (fs/create-temp-dir)
        touched (atom [])]
    (try
      (with-redefs [lock/locks-dir                         (constantly (fs/path tmp "locks"))
                    nido.session.lifecycle/resolve-project (constantly ["p" {}])
                    nido.session.lifecycle/with-context
                    (fn [_ _] {:project-name "p" :instance-id "p--ws-1" :on "p--ws-1"
                               :runtime-key "ws-1" :wt-path (str tmp)})
                    engine/sessions-on                     (fn [rt] (if (= "p--ws-1" rt) ["a" "b"] []))
                    engine/sessions-backed-by              (fn [_ _] [])
                    bench/backup-deps!                     (fn [& _] (swap! touched conj :patch))
                    lifecycle/down!                        (fn [& _] (swap! touched conj :down))
                    lifecycle/up!                          (fn [& _] (swap! touched conj :up))
                    bench/wait-for-repl-pid                (constantly nil)]
        (is (= :runtime-shared
               (try (#'bench/run-boot-lever! {:project-name "p" :session-name "b"
                                               :worktree-dir (str tmp) :runtime-key "ws-1"}
                                              {:name :baseline})
                    nil
                    (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
        (is (empty? @touched)))
      (finally (fs/delete-tree tmp)))))

(deftest the-agent-run-bench-is-an-agent-session-under-its-lease
  ;; Its claude -p is a real agent session, so it waits for memory like any other; and only what
  ;; the wrapper runs is sampled, so the wrapper's own memory is not in the measured cost.
  (let [seen (atom nil)]
    (with-redefs-fn {#'bench/run-sampled! (fn [argv dir & opts] (reset! seen {:argv argv :opts (apply hash-map opts)})
                                            {:peak-bytes 1 :exit 0 :ms 1})}
      #((get-in (#'bench/cost-benches "/tmp" {}) [:agent-run :run])))
    (let [{:keys [argv opts]} @seen]
      (is (= ["run" ":kind" ":agent-run"] (take 3 (drop-while #(not= "run" %) argv))))
      (is (= "claude" (second (drop-while #(not= "--" %) argv))))
      (is (true? (:wrapped? opts))))))

(deftest a-sample-counts-only-what-runs-under-its-own-lease
  ;; A session start's briefing runs a fukan reading through an admission wrapper, under a lease
  ;; of its own: neither the wrapper nor the reading it covers is in the session's cost.
  (with-redefs [host/read-host     (constantly {:processes [{:pid 10 :ppid 1 :argv ["java" "repl"] :rss-bytes 7}
                                                            {:pid 20 :ppid 1 :rss-bytes 100
                                                             :argv ["bb" "-m" "tasks.nido-admission" "run"]}
                                                            {:pid 21 :ppid 20 :argv ["java" "fukan"] :rss-bytes 1000}
                                                            {:pid 22 :ppid 21 :argv ["child"] :rss-bytes 50}
                                                            {:pid 11 :ppid 10 :argv ["sh"] :rss-bytes 3}]})
                admission/status   (constantly {:leases [{:id "s" :kind :session-start :holder 1 :covers #{}}
                                                         {:id "f" :kind :fukan :holder 1 :covers #{21}}]})]
    (is (= 10 (#'bench/tree-rss [10 20] #(= :session-start (:kind %)))))))

(deftest a-reading-not-taken-fails-the-bench-and-writes-nothing
  ;; Where the host gives no process table (macOS) a sample is no measurement: a zero peak written
  ;; over the table would make the gate refuse every start of every kind.
  (with-redefs [host/read-host   (constantly {:processes nil})
                admission/status (constantly {:leases []})]
    (is (thrown-with-msg? Exception #"no process table" (#'bench/tree-rss [10] (constantly true)))))
  (let [tmp  (fs/create-temp-dir)
        file (fs/file tmp "resources" "nido" "admission" "costs.edn")
        old  "{:costs []}\n"]
    (try
      (fs/create-dirs (fs/parent file))
      (spit file old)
      (with-redefs-fn {#'bench/cost-benches (fn [_ _] {:fukan {:bench "b" :run (constantly {:peak-bytes 0 :ms 1})}})}
        #(is (thrown-with-msg? Exception #"nothing written"
                               (with-out-str (bench/measure-costs! {:kinds [:fukan] :samples 1 :nido-dir (str tmp)})))))
      (is (= old (slurp file)) "the table it had is left as it was")
      (finally (fs/delete-tree tmp)))))
