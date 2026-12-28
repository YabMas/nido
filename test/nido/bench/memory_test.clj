(ns nido.bench.memory-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.bench.memory :as bench]))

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

(deftest an-explorer-is-measured-once-it-has-drawn
  (let [asked (atom 0) stopped (atom 0)
        run   #((get-in (#'bench/cost-benches "/tmp" {}) [:explorer :run]))]
    (with-redefs [nido.design.explorer/start!    (fn [_ _ opts] {:opts opts :job {:enclosure (deliver (promise) "nido-ctr-0123456789abcdef")}})
                  nido.design.explorer/address   (constantly {:status :serving :host "h" :port 1})
                  nido.design.explorer/stop!     (fn [_] (swap! stopped inc) nil)
                  babashka.http-client/get       (fn [_ _] (swap! asked inc) {:status 200})
                  nido.platform.enclosure/sample (fn [_ _] {:usage {:mem-peak {:value (* 100 @asked)}}})]
      (is (= 600 (:peak-bytes (run))) "its Enclosure's peak, read after its last drawing")
      (is (= 1 @stopped) "and it is ended")
      (testing "one that never serves is no measurement"
        (with-redefs [nido.design.explorer/address (constantly {:status :failed :error "no canvas"})]
          (is (thrown-with-msg? Exception #"no canvas" (run)))
          (is (= 2 @stopped)))))))

(deftest a-reading-not-taken-fails-the-bench-and-writes-nothing
  ;; A sample whose container's memory was never read is no measurement: a zero peak written over
  ;; the table would make the gate refuse every start of every kind.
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

(deftest a-session-start-is-measured-from-its-container-and-its-verb-container
  ;; review3 #11: the :session-start figure is measured by the bench at the end of a fresh
  ;; session's bring-up, never written by hand: the session container's own peak and that of the
  ;; verb container that made the bring-up, whose script runs outside the session's
  (is (nil? (:session-start (#'bench/cost-benches "/tmp" {}))) "only with a project whose sessions it starts")
  (let [home  (fs/create-temp-dir)
        calls (atom [])]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly (str home))
                    nido.session.lifecycle/up!   (fn [n o]
                                                   (swap! calls conj [:up n (:project o)])
                                                   (let [d (nido.session.state/instance-state-dir
                                                            (nido.session.state/session-key (:project o) n))]
                                                     (fs/create-dirs d)
                                                     (future (Thread/sleep 50) (spit (fs/file d "memory-peak") "2385907712\n")))
                                                   {:session n :verb-memory-peak 300000000})
                    nido.session.lifecycle/destroy! (fn [n o] (swap! calls conj [:destroy n (:delete-branch? o)]))]
        (let [r ((get-in (#'bench/cost-benches "/tmp" {:project "brian"}) [:session-start :run]))
              [[_ up-n p] [_ down-n del?]] @calls]
          (is (= 2685907712 (:peak-bytes r)) "both containers', added")
          (is (= "brian" p))
          (is (= up-n down-n) "the session it started is the one it destroys")
          (is (true? del?))))
      (testing "a bring-up whose container wrote no peak is no measurement, and the session is destroyed all the same"
        (reset! calls [])
        (with-redefs [nido.platform.core/nido-home (constantly (str home))
                      nido.session.lifecycle/up!   (fn [n _] (swap! calls conj [:up n]) {:verb-memory-peak 300000000})
                      nido.session.lifecycle/destroy! (fn [n _] (swap! calls conj [:destroy n]))]
          (with-bindings {#'bench/*peak-wait-ms* 100}
            (is (thrown-with-msg? Exception #"wrote no memory peak"
                                  ((get-in (#'bench/cost-benches "/tmp" {:project "brian"}) [:session-start :run])))))
          (is (= [:up :destroy] (map first @calls)))))
      (testing "nor is one whose verb container's peak is not known: the script's memory is never left out unsaid"
        (reset! calls [])
        (with-redefs [nido.platform.core/nido-home (constantly (str home))
                      nido.session.lifecycle/up!   (fn [n o]
                                                     (swap! calls conj [:up n])
                                                     (let [d (nido.session.state/instance-state-dir
                                                              (nido.session.state/session-key (:project o) n))]
                                                       (fs/create-dirs d)
                                                       (future (Thread/sleep 50) (spit (fs/file d "memory-peak") "2385907712\n")))
                                                     {:session n})
                      nido.session.lifecycle/destroy! (fn [n _] (swap! calls conj [:destroy n]))]
          (is (thrown-with-msg? Exception #"verb container"
                                ((get-in (#'bench/cost-benches "/tmp" {:project "brian"}) [:session-start :run]))))
          (is (= [:up :destroy] (map first @calls)))))
      (finally (fs/delete-tree home)))))
