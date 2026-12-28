(ns tasks.nido-bench-census-test
  "The census reports every page the dashboard lists, each by the median of its loads, and
   never drops one whose loads missed a deadline or that the budget cut."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.ui.server :as server]
   [tasks.nido-bench :as bench]))

(def ^:private pages
  {:pages [{:path "/a"} {:path "/b"} {:path "/p/:id" :instance (constantly "/p/1")}
           {:path "/q/:id" :instance (constantly nil)}]
   :left-out []})

(deftest the-median-is-the-middle-load
  (is (= 20 (bench/median [30 10 20])))
  (is (= 15.0 (bench/median [10 20])))
  (is (nil? (bench/median []))))

(deftest every-page-is-reported
  (with-redefs [server/page-routes (constantly pages)]
    (let [loads (atom [])
          rows  (bench/census* {:base "http://h" :loads 3 :project "nido"
                                :deadline-ms 1000 :budget-ms 60000}
                               (fn [url ms]
                                 (swap! loads conj [url ms])
                                 (if (= url "http://h/b")
                                   (if (= 1 (count (filter #(= url (first %)) @loads)))
                                     {:error :timed-out}
                                     {:ms 50})
                                   {:ms (count @loads)})))
          by    (into {} (map (juxt :path identity)) rows)]
      (is (= ["/a" "/b" "/p/:id" "/q/:id"] (mapv :path rows)) "every listed page, none dropped")
      (is (every? #(<= (second %) 1000) @loads) "every load has the deadline")
      (testing "each measured page has its loads and their median"
        (is (= 3 (count (:samples (by "/a")))))
        (is (= (bench/median (:samples (by "/a"))) (:median (by "/a"))))
        (is (= :ok (:status (by "/a"))))
        (is (= "http://h/p/1" (:url (by "/p/:id")))))
      (testing "a load that missed its deadline is reported, with the samples it has"
        (is (= :timed-out (:status (by "/b"))))
        (is (= [50 50] (:samples (by "/b"))))
        (is (nil? (:median (by "/b"))) "two loads are too few to be the page's figure"))
      (testing "a parameterised page with no instance is reported, not dropped"
        (is (= :no-instance (:status (by "/q/:id"))))))))

(deftest a-spent-budget-reports-what-it-did-not-measure
  (with-redefs [server/page-routes (constantly pages)]
    (let [rows (bench/census* {:base "http://h" :loads 3 :project "nido"
                               :deadline-ms 1000 :budget-ms 0}
                              (fn [_ _] (throw (ex-info "no load may start" {}))))]
      (is (= 4 (count rows)))
      (is (= #{:not-measured} (set (map :status rows))) "a parameterised page not sought is not measured"))))

(deftest no-round-starts-once-the-budget-is-spent
  ;; however many loads are asked for: the rounds left are not walked, and a page that failed is told
  (let [clock (atom 0)]
    (with-redefs [bench/now-ms       (fn [] @clock)
                  server/page-routes (constantly {:pages [{:path "/a"} {:path "/b"}] :left-out []})]
      (let [rows (deref (future (bench/census* {:base "http://h" :loads Long/MAX_VALUE :project "nido"
                                                :deadline-ms 1000 :budget-ms 5000}
                                               (fn [url _] (swap! clock + 600)
                                                 (if (= url "http://h/b") {:error "500"} {:ms 5}))))
                        20000 nil)]
        (is (= [:not-measured :failed] (mapv :status rows)))
        (is (= 4 (count (:samples (first rows)))))
        (is (= "1 of 2 pages did not load: /b" (some-> rows bench/census-failure)))))))

(deftest a-load-never-waits-past-its-deadline
  (let [asked (atom [])]
    (with-redefs [bench/browser (fn [_ ms & args]
                                  (swap! asked conj [(first args) ms])
                                  (Thread/sleep 60)
                                  "")]
      (is (= {:error :timed-out} (#'bench/load-once {:name "s"} "http://h/a" 40)))
      (is (every? #(<= (second %) 40) @asked) "the timing read waits only for what the load left"))))

(deftest the-whole-census-fits-one-wall-clock
  (let [clock (atom 0)
        steps (atom [])
        wall  @#'bench/census-wall-ms
        spend (fn [step ms] (swap! steps conj step) (swap! clock + ms))]
    ;; Every wait takes all it is allowed: the census still ends within its wall clock.
    (with-redefs [bench/now-ms       (fn [] @clock)
                  bench/browser      (fn [_ ms & args] (spend (first args) ms) "")
                  bench/browser-installed? (constantly true)
                  bench/census*      (fn [{:keys [budget-ms]} _] (spend :loads budget-ms) [])
                  server/page-routes (constantly {:pages [] :left-out []})]
      (with-out-str (bench/census))
      (is (= ["open" :loads "close"] @steps))
      (is (<= @clock wall)
          "starting the browser, the loads and closing it share the one wall clock"))))

(deftest finding-an-instance-is-bounded-by-the-budget
  ;; A lookup that never answers (a core that stopped replying) is reported, not waited on.
  (with-redefs [server/page-routes (constantly {:pages [{:path "/a"}
                                                        {:path "/p/:id" :instance (fn [_] @(promise))}]
                                                :left-out []})]
    (let [rows (deref (future (bench/census* {:base "http://h" :loads 3 :project "nido"
                                              :deadline-ms 100 :budget-ms 300}
                                             (fn [_ _] {:ms 1})))
                      5000 ::hung)]
      (is (not= ::hung rows) "the census ends within its budget")
      (when (vector? rows)
        (is (= :timed-out (:status (first (filter #(= "/p/:id" (:path %)) rows)))))
        (is (= 2 (count rows)) "no page is dropped")))))

(deftest outside-the-runtime-with-no-browser-no-census
  ;; with no browser and no runtime to run its image in, the census says so rather than failing a launch.
  (let [exited (atom nil)]
    (with-redefs [bench/browser-installed? (constantly false)
                  nido.platform.enclosure.container/runtime? (constantly false)
                  bench/browser            (fn [& _] (throw (ex-info "no browser may start" {})))]
      (is (re-find #"agent-browser is not on PATH"
                   (let [w (java.io.StringWriter.)]
                     (binding [*err* w]
                       (try (bench/census) (catch clojure.lang.ExceptionInfo e (reset! exited (ex-data e)))))
                     (str w))))
      (is (= {:babashka/exit 1} @exited)))))

(deftest in-the-runtime-with-no-browser-the-census-runs-as-a-job-in-its-own-image
  ;; review3 #8: the release carries no browser; the census's image, built FROM it by the core, does
  (let [asked (atom []) ran (atom nil)]
    (with-redefs [bench/browser-installed? (constantly false)
                  nido.platform.enclosure.container/runtime? (constantly true)
                  nido.core.client/runtime! (fn [verb arg & _]
                                              (swap! asked conj verb)
                                              (if (= 1 (count @asked)) {:building "nido-census:0123456789ab"}
                                                  {:image "nido-census:0123456789ab"}))
                  nido.boot.jobs/command-runner (fn [type]
                                                  (fn [argv opts] (reset! ran {:type type :argv argv :opts opts})
                                                    {:exit 0 :out "" :err ""}))
                  bench/browser (fn [& _] (throw (ex-info "no browser may start here" {})))]
      (with-out-str (with-redefs-fn {#'tasks.nido-bench/census-poll-ms 1} #(bench/census ":loads" "3")))
      (is (= [:census-image :census-image] @asked) "asked until it is built")
      (is (= :census (:type @ran)))
      (is (= {:image "nido-census:0123456789ab"} (get-in @ran [:opts :caps])) "its Job runs in the census's image")
      (is (= "1" (get-in @ran [:opts :env "NIDO_CENSUS_JOB"])) "the Job is the census, which does not delegate again")))
  (is (= ["bb" "--config" "/opt/nido/src/bb.edn" "nido:census" ":loads" "3" ":host" "nido-b-dashboard" ":port" "8800"]
         (bench/census-job-argv [":loads" "3"] "b")))
  (is (= ["bb" "--config" "/opt/nido/src/bb.edn" "nido:census" ":host" "x" ":port" "1"]
         (bench/census-job-argv [":host" "x" ":port" "1"] "b"))))

(deftest a-census-that-builds-its-image-or-waits-its-turn-ends-within-ten-minutes
  (let [clock (atom 0) ran (atom nil)
        run   (fn [builds-until runner & args]
                (reset! clock 0) (reset! ran nil)
                (let [ex (atom nil)]
                  [(with-out-str
                     (with-redefs [bench/now-ms (fn [] @clock)
                                   bench/browser-installed? (constantly false)
                                   nido.platform.enclosure.container/runtime? (constantly true)
                                   nido.core.client/runtime! (fn [& _]
                                                               (swap! clock + 60000)
                                                               (if (< @clock builds-until) {:building "img"} {:image "img"}))
                                   nido.boot.jobs/command-runner (fn [_] runner)]
                       (with-redefs-fn {#'tasks.nido-bench/census-poll-ms 1}
                         #(try (apply bench/census args)
                               (catch clojure.lang.ExceptionInfo e (reset! ex e))))))
                   @ex]))]
    (testing "an image not built in that time ends it, saying to run it again"
      (let [[_ e] (run (* 60 60000) (fn [& _] (reset! ran true) {:exit 0}))]
        (is (<= @clock (* 10 60000)))
        (is (nil? @ran))
        (is (= 1 (:babashka/exit (ex-data e))))
        (is (re-find #"run it again" (str (ex-message e))))))
    (testing "what its image took is off what its Job may take, which ends by the same clock"
      (run (* 4 60000) (fn [_ opts] (reset! ran opts) {:exit 0}))
      (is (<= (+ @clock (:timeout-ms @ran)) (* 10 60000)))
      (is (= @#'bench/census-wall-ms (parse-long (get-in @ran [:env "NIDO_CENSUS_UNTIL"])))))
    (testing "a Job that never gets its turn is not waited for past it"
      (with-redefs [bench/census-wall-ms 200 bench/census-end-ms 100 bench/least-left-ms 1]
        (is (= 1 (:babashka/exit (ex-data (deref (future (second (run 0 (fn [& _] (reset! clock 0) @(promise)))))
                                                 5000 nil)))))))))

(deftest a-census-ends-by-the-time-it-is-given
  (let [clock (atom 1000) asked (atom [])]
    (with-redefs [bench/now-ms (fn [] @clock)
                  bench/census-until (constantly 61000)
                  bench/browser (fn [_ ms & args] (swap! asked conj [(first args) ms]) "")
                  bench/browser-installed? (constantly true)
                  bench/census* (fn [{:keys [budget-ms]} _] (swap! asked conj [:loads budget-ms]) [])
                  server/page-routes (constantly {:pages [] :left-out []})]
      (with-out-str (bench/census))
      (is (= [["open" 30000] [:loads 30000] ["close" 60000]] @asked))
      (testing "one that starts after it opens nothing for longer than a moment"
        (reset! asked []) (reset! clock 70000)
        (with-out-str (bench/census))
        (is (= [["open" 1] ["close" 1]] (remove (comp #{:loads} first) @asked)))))))

(deftest an-instance-that-could-not-be-sought-is-a-failure-not-an-absence
  (with-redefs [server/page-routes (constantly {:pages [{:path "/p/:id" :instance (fn [_] (throw (ex-info "the core does not answer" {})))}
                                                        {:path "/q/:id" :instance (constantly nil)}]
                                                :left-out []})]
    (let [[lost none] (bench/census* {:base "http://h" :loads 3 :project "nido" :deadline-ms 1000 :budget-ms 60000}
                                     (fn [& _] {:ms 1}))]
      (is (= :failed (:status lost)))
      (is (re-find #"the core does not answer" (first (:errors lost))) "it says why")
      (is (= :no-instance (:status none)) "a project that has none is still told apart"))))

(deftest a-census-file-goes-where-its-caller-can-read-it
  (is (= [":loads" "3" ":out" "/nido/code/nido/x/c.edn"]
         (bench/shared-out [":loads" "3" ":out" "x/c.edn"] "/nido/code/nido"))
      "a relative path is the caller's, not the Job's")
  (is (= [":out" "/nido/machine/c.edn"] (bench/shared-out [":out" "/nido/machine/c.edn"] "/opt/nido/src")))
  (is (= [":loads" "3"] (bench/shared-out [":loads" "3"] "/opt/nido/src")))
  (doseq [[out cwd] [["c.edn" "/opt/nido/src"] ["/tmp/c.edn" "/nido/code/x"] ["../../../tmp/c.edn" "/nido/code/x"]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"lies on no volume" (bench/shared-out [":out" out] cwd)) out)))

(deftest a-census-whose-pages-did-not-load-exits-non-zero
  (let [row  (fn [path status] {:path path :status status :samples [] :errors []})
        run  (fn [load]
               (let [ex (atom nil)
                     out (with-out-str
                           (with-redefs [server/page-routes       (constantly pages)
                                         bench/browser-installed? (constantly true)
                                         bench/browser            (constantly "")
                                         bench/load-once          load]
                             (try (bench/census) (catch clojure.lang.ExceptionInfo e (reset! ex (ex-data e))))))]
                 [(:babashka/exit @ex) out]))]
    (testing "one that failed or timed out is named; none loaded is a failure whatever the reason"
      (is (= "1 of 2 pages did not load: /b" (bench/census-failure [(row "/a" :ok) (row "/b" :timed-out)])))
      (is (= "none of 1 pages loaded" (bench/census-failure [(row "/a" :not-measured)])))
      (is (nil? (bench/census-failure [(row "/a" :ok) (row "/p/:id" :no-instance) (row "/b" :not-measured)]))))
    (testing "the verb exits by it, its overview printed first"
      (let [[exit out] (run (fn [_ _ _] {:error "HTTP 500"}))]
        (is (= 1 exit))
        (is (re-find #"(?s)HTTP 500.*census FAILED" out)))
      (is (nil? (first (run (fn [_ _ _] {:ms 5}))))))))
