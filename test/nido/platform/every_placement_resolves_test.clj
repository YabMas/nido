(ns nido.platform.every-placement-resolves-test
  "Every call site of `place` and `adopt!` under src/ hands platform-process an owner whose scope
   name `scope-owner` gives back — so every scope nido places is attributable from its name. The
   census fails on a call site this file does not know of; each known site is exercised here,
   except a core run's (`nido.core.turn/scope-argv`), which only the JVM loads and
   test-jvm/nido/core/outside_test.clj exercises, and a session service's spawn, which
   nido.session.services.process-test exercises."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.agent :as agent]
   [nido.core.release :as release]
   [nido.platform.admission :as admission]
   [nido.design.check :as design]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.session.services.postgresql :as pg]
   [tasks.nido-core :as nido-core]))

(def ^:private known-sites
  "Each file under src/ that calls place or adopt!, and the test that exercises its owner."
  {"src/nido/core/turn.clj"                   "test-jvm nido.core.outside-test"
   "src/nido/session/services/process.clj"    "nido.session.services.process-test"
   "src/nido/session/services/postgresql.clj" "this file: a cluster in each home"
   "src/nido/design/check.clj"                "this file: fukan-argv"
   "src/nido/coordinator/agent.clj"           "this file: launch!"
   "src/tasks/nido_core.clj"                  "this file: the upgrade's adopt"})

(deftest every-call-site-is-known
  (let [found (set (for [f (fs/glob "src" "**.clj")
                         :let [rel (str f) text (slurp (str f))
                               alias (second (re-find #"\[nido\.platform\.process\s+:as\s+([\w.-]+)\]" text))]
                         :when (and alias (not= rel "src/nido/platform/process.clj"))
                         :when (re-find (re-pattern (str "\\(" (java.util.regex.Pattern/quote alias)
                                                         "/(?:place|adopt!)\\s"))
                                        text)]
                     rel))]
    (is (= (set (keys known-sites)) found)
        "a new call site of place or adopt! needs a test of the owner it passes, here or named above")))

(defn- resolves! [owner]
  (is (some? owner) "the site passed an owner")
  (is (= owner (proc/scope-owner (proc/scope-name owner)))
      (str "the name built for " (pr-str owner) " gives it back")))

(deftest a-cluster-in-each-home-is-placed-for-its-home-and-id
  (let [tmp (fs/create-temp-dir)
        seen (atom [])]
    (try
      (with-redefs [proc/place (fn [placement _ owner] (swap! seen conj [placement owner]) [])
                    babashka.process/shell (fn [& _] {:exit 0 :out "" :err ""})
                    core/log-step (constantly nil)
                    ;; admitted as a session start's own postmaster is; admission is
                    ;; postgresql-start-lease-test's subject, not this one's
                    admission/admitted-start (fn [_ _ f] (f))]
        (binding [pg/*start-leased?* true]
        (doseq [[home id] [["state" "brian--a"] ["shared" "brian"] ["templates" "brian"] ["test-pg" "brian"]]]
          (let [data-dir (str (fs/path tmp home id "pg-data"))]
            (pg/pg-ctl-start! "/bin" data-dir 5555 (str tmp "/pg.log") (str tmp "/sock"))
            (let [[placement owner] (peek @seen)]
              (is (= :session placement))
              (is (= {:kind :pg :parts [home id]} owner))
              (resolves! owner))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-fukan-verb-is-placed-for-the-verb-and-worktree
  (let [seen (atom nil)]
    (with-redefs [proc/place (fn [_ _ owner] (reset! seen owner) [])]
      (is (= ["fukan" "check" "--x"] (vec (design/fukan-argv ["fukan"] "/w/a b" "check" ["--x"]))))
      (is (= {:kind :fukan :parts ["check" "/w/a b"]} @seen))
      (resolves! @seen))))

(deftest a-headless-agent-is-placed-for-its-run-under-a-runs-caps
  (let [tmp (fs/create-temp-dir)
        seen (atom nil)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    proc/place (fn [placement limits owner] (reset! seen [placement limits owner]) [])
                    babashka.process/process (fn [& _] (throw (ex-info "not started in this test" {})))]
        (is (= :failed (:status (agent/launch! {:run-id "run-20261130-x" :cwd (str tmp) :first-message "/x"
                                                 :budget "5m"})))
            "a launch that could not start is a failed call")
        (let [[placement limits owner] @seen]
          (is (= :job placement))
          (is (= proc/run-limits limits) "the caps of a core run")
          (is (= {:kind :agent :parts ["run-20261130-x"]} owner))
          (resolves! owner)))
      (finally (fs/delete-tree tmp)))))

(deftest the-upgrade-adopts-each-tree-for-the-record-that-claims-it
  (let [claims {101 {:kind :service :parts ["brian--a" "repl"]}
                202 {:kind :pg :parts ["test-pg" "brian"]}
                303 {:kind :service :parts ["brian--b" "repl"]}}
        run-scope (proc/scope-name {:kind :run :parts ["nido/ws-1" "t" "1"]})
        adopted (atom {})]
    (with-redefs [release/session-claims (constantly claims)
                  proc/cgroup-of (fn [pid] (if (= 303 pid)
                                             "/user.slice/app.slice/session-3.scope"
                                             (str "/u/nido.slice/nido-jobs.slice/" run-scope)))
                  proc/adopt! (fn [pids placement owner] (swap! adopted assoc (first pids) [placement owner])
                                {:scope (proc/scope-name owner) :adopted pids :failed []})]
      (let [tried (nido-core/adopt-live-sessions! {:home "/h"})]
        (is (= #{101 202} (set (map :pid tried))) "only what sits in a run scope or nido's units")
        (testing "each tree is named by its claiming record"
          (is (= [:session (claims 101)] (@adopted 101)))
          (is (= [:session (claims 202)] (@adopted 202))))
        (doseq [[_ owner] (vals @adopted)] (resolves! owner))))))
