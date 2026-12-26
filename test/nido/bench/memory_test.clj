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

(deftest each-bench-runs-its-sample-as-a-job-of-its-kind
  ;; A fukan reading and an agent run are each a Job of their own, in a :job Enclosure, as nido
  ;; starts them [jobs-by-type] — a fukan check capped as every one is [fukan-runs-as-a-capped-job]
  ;; — and the bench samples that Enclosure, never a bounded call's tree.
  (let [seen (atom [])
        runner (fn [type] (fn [argv opts]
                            (swap! seen conj {:type type :argv argv :opts opts})
                            ((:on-start opts) {:enclosure "nido-enc-job-0123456789abcdef"})
                            {:exit 0 :out "" :err ""}))]
    (with-redefs [nido.design.check/*runner*              (runner :fukan-check)
                  nido.design.check/design-of             (constantly {:cmd ["clojure" "-M:fukan" "-m" "fukan.cli"]
                                                                       :src "src" :spec-dirs ["canvas"]})
                  nido.session.service-job/command-runner runner
                  nido.platform.enclosure/sample          (constantly {:usage {:mem-peak {:value 42}}})]
      (let [benches (#'bench/cost-benches "/tmp" {})]
        (is (= 42 (:peak-bytes ((get-in benches [:fukan :run])))))
        (is (= 42 (:peak-bytes ((get-in benches [:agent-run :run])))))))
    (let [[fukan agent] @seen]
      (is (= :fukan-check (:type fukan)))
      (is (= nido.design.check/fukan-caps (get-in fukan [:opts :caps])))
      (is (= "check" (nth (:argv fukan) 4)))
      (is (= :agent-run (:type agent)))
      (is (= "claude" (first (:argv agent))) "the agent itself, never an admission wrapper's argv"))))

(deftest a-sample-counts-only-what-runs-under-its-own-lease
  ;; A session start's briefing runs a fukan reading through an admission wrapper, under a lease
  ;; of its own: neither the wrapper nor the reading it covers is in the session's cost.
  (with-redefs [host/read-host     (constantly {:processes [{:pid 10 :ppid 1 :argv ["java" "repl"] :rss-bytes 7}
                                                            {:pid 20 :ppid 1 :rss-bytes 100
                                                             :argv ["bb" "-m" "tasks.nido-admission" "run"]}
                                                            {:pid 21 :ppid 20 :argv ["java" "fukan"] :rss-bytes 1000}
                                                            {:pid 22 :ppid 21 :argv ["child"] :rss-bytes 50}
                                                            {:pid 11 :ppid 10 :argv ["sh"] :rss-bytes 3}]})
                admission/status   (constantly {:leases [{:id "s" :kind :session-start :holder 1}
                                                         {:id "f" :kind :fukan :holder 1 :container {:pid 21}}
                                                         ;; The script a container's room is reserved for stays the session's.
                                                         {:id "c" :kind :container :holder 1 :pool "containers"
                                                          :container {:pid 11}}]})]
    (is (= 10 (#'bench/tree-rss [10 20] #(= :session-start (:kind %)))))
    (is (= 7 (with-redefs-fn {#'bench/*in-a-job?* #{11}} (fn [] (#'bench/tree-rss [10 20] #(= :session-start (:kind %))))))
        "a Job started beneath the sample is another's, though its lease names no process")))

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

(deftest a-session-is-measured-under-a-lease-of-its-own-or-not-at-all
  ;; inside another start's allocation the session's start would run on that, taking no lease
  (let [tasks (:tasks (clojure.edn/read-string {:default (fn [_ v] v)} (slurp "bb.edn")))]
    (is (= [:light :light] (map #(get-in tasks [% :admission]) '[nido:bench:memory nido:bench:costs]))
        "the verb itself is no start, or every session it starts would run on it"))
  (let [touched (atom [])
        reason  (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
    (with-redefs [admission/covered? (fn [kind] (= :session-start kind))
                  lifecycle/up!      (fn [& _] (swap! touched conj :up))
                  lifecycle/down!    (fn [& _] (swap! touched conj :down))]
      (is (= :inside-allocation (reason #(bench/run-all! "p"))))
      (is (= :inside-allocation
             (reason (get-in (#'bench/cost-benches "/tmp" {:session-project "p" :session-name "s"}) [:session-start :run])))))
    (is (empty? @touched))))
