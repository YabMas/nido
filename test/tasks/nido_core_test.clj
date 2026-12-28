(ns tasks.nido-core-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.core.client :as client]
   [nido.core.release :as release]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [tasks.nido-container :as nido-container]
   [tasks.nido-core :as nido-core]))

(defn- run-verb
  "What verb `f` prints and the exit it asks for, its exit redefined to end it."
  [f]
  (let [code (atom nil)
        out  (with-out-str
               (with-redefs-fn {#'nido-core/exit! (fn [c] (reset! code c) (throw (ex-info "exit" {::exit c})))}
                 #(try (f) (catch clojure.lang.ExceptionInfo e (when-not (::exit (ex-data e)) (throw e))))))]
    {:out out :exit @code}))

(deftest every-host-service-verb-refuses-naming-the-runtime
  (with-redefs [container/runtime? (constantly true)]
    (doseq [[verb f] [["nido:core:install" nido-core/install] ["nido:core:start" nido-core/start]
                      ["nido:core:stop" nido-core/stop] ["nido:core:update" nido-core/update]]]
      (testing verb
        (let [{:keys [out exit]} (run-verb f)]
          (is (= 1 exit))
          (is (str/includes? out (str verb " REFUSED")))
          (is (str/includes? out "bb nido:runtime:up")))))))

(deftest outside-the-runtime-upgrade-and-status-refuse
  (with-redefs [container/runtime? (constantly false)
                nido-container/follow-upgrade (fn [_] (throw (ex-info "no upgrade outside the runtime" {})))]
    (doseq [[verb f] [["nido:core:upgrade" nido-core/upgrade] ["nido:core:status" nido-core/status]]]
      (testing verb
        (let [{:keys [out exit]} (run-verb f)]
          (is (= 1 exit))
          (is (str/includes? out (str verb " REFUSED"))))))))

(deftest in-the-runtime-upgrade-follows-the-runtime-upgrade
  (let [asked (atom nil)]
    (with-redefs [container/runtime? (constantly true)
                  nido-container/follow-upgrade (fn [o] (reset! asked o) 0)]
      (is (= {:exit nil :out ""} (run-verb #(nido-core/upgrade ":image" "nido:abc"))))
      (is (= {:image "nido:abc"} @asked)))
    (with-redefs [container/runtime? (constantly true)
                  nido-container/follow-upgrade (fn [_] 1)]
      (is (= 1 (:exit (run-verb #(nido-core/upgrade))))))
    (with-redefs [container/runtime? (constantly true)
                  nido-container/follow-upgrade (fn [_] (throw (ex-info "boom" {})))]
      (let [{:keys [out exit]} (run-verb #(nido-core/upgrade))]
        (is (= 1 exit))
        (is (str/includes? out "core upgrade FAILED — the upgrade failed: boom"))))))

(deftest status-says-what-the-readings-engine-last-said
  (fs/with-temp-dir [root {}]
    (let [ps   (release/paths (str root))
          now  (System/currentTimeMillis)
          line #(with-redefs [container/runtime? (constantly true)
                              release/paths (fn [& _] ps)
                              release/serving? (constantly true)
                              nido-core/read-model-answers? (constantly true)
                              launch/call! (constantly {:exit 0 :out "signs"})
                              client/runtime! (constantly {:containers []})]
                  (re-find #"(?m)^readings:.*$" (:out (run-verb nido-core/status))))
          say! #(spit (str root "/core/derivation.edn") (pr-str (merge {:at now :pid 7 :mark "m1" :lag 0} %)))]
      (fs/create-dirs (:core ps))
      (spit (:release-file ps) (pr-str {:rev "r" :pid 7 :mark "m1" :sqlite "3.53.2.1, nido's build (fdatasync)"}))
      (is (re-find #"never started here" (line)))
      (say! {:state :starting})
      (is (re-find #"starting at 0, 0 behind" (line)) "before it stepped or counted anything")
      (say! {:state :running :position 42 :lag 3 :caught-up-s 1.3 :step-ms {:p50-ms 1.0 :p99-ms 15.0}
             :commit-ms {:p50-ms 3.0 :p99-ms 16.0} :resident 12 :evicted 900 :store-bytes 0 :halts 2
             :failure {:why "a step failed" :in-a-row 4}})
      (is (re-find #"running at 42, 3 behind · caught up in 1.3 s · step 1.0/15.0 ms · commit 3.0/16.0 ms" (line)))
      (is (re-find #"halted 2x for memory · last failure 4 in a row: a step failed" (line)))
      (is (not (re-find #"not declared" (line))) "every read of an entry was a declared one")
      (say! {:state :running :undeclared {:standing 3}})
      (is (re-find #"entries read by relations not declared to: \{:standing 3\}" (line)))
      (testing "another core's word is not this one's"
        ;; a core's container gives its core the pid the last one's had
        (say! {:state :running :mark "m0"})
        (is (re-find #"not started since the core did" (line)) "told by its mark, whatever its pid")
        (say! {:state :running :mark nil})
        (is (re-find #"not started since the core did" (line)) "and one that carries none is not said to be its own")
        (spit (:release-file ps) (pr-str {:rev "r" :pid 7}))
        (say! {:state :running :mark nil})
        (is (re-find #"not started since the core did" (line)) "nor where neither carries one")))))

(deftest status-says-which-sqlite-the-core-says-it-loaded
  (fs/with-temp-dir [root {}]
    (let [ps    (release/paths (str root))
          said  #(with-redefs [container/runtime? (constantly true)
                               release/paths (fn [& _] ps)
                               release/serving? (constantly true)
                               nido-core/read-model-answers? (constantly true)
                               launch/call! (constantly {:exit 0 :out "signs"})
                               client/runtime! (constantly {:containers []})]
                   (re-find #"(?m)^sqlite:.*$" (:out (run-verb nido-core/status))))]
      (fs/create-dirs (:core ps))
      (spit (:release-file ps) (pr-str {:rev "r" :pid 7 :sqlite "3.53.2.1, nido's build (fdatasync)"}))
      (is (= "sqlite:   3.53.2.1, nido's build (fdatasync)" (said)))
      (spit (:release-file ps) (pr-str {:rev "r" :pid 7}))
      (is (nil? (said)) "a core that said nothing of it: no line"))))

(deftest status-prints-the-tag-of-the-release-the-core-runs
  ;; [status-prints-the-tag]: not of this container's, which may be a cli kept through an upgrade
  (fs/with-temp-dir [root {}]
    (let [ps   (release/paths (str root))
          said (fn [m]
                 (spit (:release-file ps) (pr-str m))
                 (with-redefs [container/runtime? (constantly true)
                               release/paths (fn [& _] ps)
                               release/release-tag (constantly "release/2026-12-01-1")
                               release/serving? (constantly true)
                               nido-core/read-model-answers? (constantly true)
                               launch/call! (constantly {:exit 0 :out "signs"})
                               client/runtime! (constantly {:containers []})]
                   (re-find #"(?m)^tag:.*$" (:out (run-verb nido-core/status)))))]
      (fs/create-dirs (:core ps))
      (is (= "tag:      release/2026-12-20-1" (said {:rev "r" :pid 7 :tag "release/2026-12-20-1"})))
      (is (re-find #"none" (said {:rev "r" :pid 7 :tag nil})))
      (is (re-find #"unknown" (said {:rev "r" :pid 7})) "a core that said nothing of it"))))

(deftest an-upgrade-goes-without-the-board-s-data-only-where-the-person-says-so
  (let [run (fn [& args]
              (let [asked (atom nil)]
                (with-redefs [container/runtime? (constantly true)
                              nido-container/follow-upgrade (fn [o] (reset! asked o) 0)]
                  [(:out (run-verb #(apply nido-core/upgrade args))) @asked])))]
    (is (= ["" {}] (run)))
    (is (= [(str "Upgrading without the board's data: the board shows no rows for some minutes, "
                 "until the new release has made them.\n")
            {:without-data true}]
           (run ":without-data" "true")))
    (is (= ["" {}] (run ":without-data" "false")))))

(deftest the-releases-are-said-to-be-unread-where-the-core-says-nothing
  (with-redefs [client/runtime! (fn [& _] (Thread/sleep 60000))
                nido-core/listing-ms 50]
    (let [out (deref (future (with-out-str (#'nido-core/role-releases!))) 5000 "held")]
      (is (re-find #"roles: .*unread — the core did not answer within" out)))))

(deftest a-dashboard-s-move-never-begun-is-said-as-the-dashboard-s
  (let [said (fn [o answer] (with-redefs [container/delegated? (constantly true) client/runtime! (fn [& _] answer)]
                              (with-out-str (is (= 1 (nido-container/follow-upgrade o))))))]
    (is (= "dashboard move REFUSED — an upgrade runs — nothing was stopped\n" (said {:only :dashboard} {:refused "an upgrade runs"})))
    (is (= "dashboard move FAILED — no word\n" (said {:only :dashboard} {:silent true :unavailable {:message "no word"}})))
    (is (= "core upgrade REFUSED — an upgrade runs — nothing was stopped\n" (said {} {:refused "an upgrade runs"})))))

(deftest an-upgrade-the-core-never-answered-is-followed-where-it-began
  (let [dir (str (fs/create-temp-dir {:prefix "nido-silent-upgrade"}))]
    (try
      (doseq [began? [false true]]
        (with-redefs [container/delegated? (constantly true)
                      nido-container/upgrade-dir (constantly dir)
                      client/runtime! (fn [_ {:keys [id]} & _]
                                        (when began?
                                          (spit (str (fs/path dir (str id ".log"))) "core upgraded: release b is live\n")
                                          (spit (str (fs/path dir (str id ".exit"))) "0"))
                                        {:silent true :unavailable {:socket "s" :message "the core did not say"}})]
          (let [code (atom nil)
                out  (with-out-str (reset! code (nido-container/follow-upgrade {})))]
            (if began?
              (is (= [0 "core upgraded: release b is live\n"] [@code out]))
              (do (is (= 1 @code))
                  (is (= "core upgrade FAILED — the core did not say\n" out) "never that nothing was stopped"))))))
      (finally (fs/delete-tree dir)))))
