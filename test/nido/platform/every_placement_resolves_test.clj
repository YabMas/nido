(ns nido.platform.every-placement-resolves-test
  "Every process nido places sits in an Enclosure its driver names; no call site under src/ places
   through platform-process's `place` or `adopt!` any more [host-protections-kept]. The census
   fails on a call site of either, and the upgrade's adoption — the one site that moved a live
   process — is exercised here over the Enclosure port: each tree it moves goes into a :session
   Enclosure owned by the Session its record names, or its clutch's operator for a cluster."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.core.client :as client]
   [nido.core.release :as release]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.process :as proc]
   [tasks.nido-core :as nido-core]))

(deftest no-call-site-places-through-platform-process
  (let [found (set (for [f (fs/glob "src" "**.clj")
                         :let [rel (str f) text (slurp (str f))
                               alias (second (re-find #"\[nido\.platform\.process\s+:as\s+([\w.-]+)\]" text))]
                         :when (and alias (not= rel "src/nido/platform/process.clj"))
                         :when (re-find (re-pattern (str "\\(" (java.util.regex.Pattern/quote alias)
                                                         "/(?:place|adopt!|placement-argv)\\s"))
                                        text)]
                     rel))]
    (is (= #{} found)
        "a process is placed in an Enclosure through the Enclosure port, never through platform-process")))

(deftest the-upgrade-adopts-each-tree-into-a-session-enclosure-of-its-owner
  (let [home (str (fs/create-temp-dir {:prefix "adopt-home"}))
        claims {101 {:kind :service :parts ["brian--a" "repl"]}
                202 {:kind :pg :parts ["test-pg" "brian"]}
                303 {:kind :service :parts ["brian--b" "repl"]}}
        adopted (atom {})]
    (try
      (fs/create-dirs (fs/path home "state" "brian--a"))
      (spit (str (fs/path home "state" "brian--a" "session.edn")) (pr-str {:project-name "brian"}))
      (with-redefs [release/session-claims (constantly claims)
                    proc/cgroup-of (fn [pid] (if (= 303 pid)
                                               "/user.slice/app.slice/session-3.scope"
                                               "/u/nido.slice/nido-jobs.slice/nido-jobs-job:x_0123456789abcdef.slice/nido-in-0123456789abcdef.scope"))
                    enclosure/adopt! (fn [_ enc pids] (swap! adopted assoc (first pids) enc)
                                       {:adopted (vec pids) :failed []})]
        (let [tried (nido-core/adopt-live-sessions! {:home home})]
          (is (= #{101 202} (set (map :pid tried))) "only what sits in a Job's Enclosure or nido's units")
          (testing "each tree goes into a :session Enclosure of its own"
            (is (every? #(= :session (:class %)) (vals @adopted)))
            (is (= (count (distinct (map :id (vals @adopted)))) 2)))
          (testing "owned by the Session its record names, or the operator for a cluster"
            (is (= {:kind :session :id (client/session-key "brian" "brian--a")} (:owner (@adopted 101))))
            (is (= {:kind :operator :id (client/operator-key)} (:owner (@adopted 202)))))))
      (finally (fs/delete-tree home)))))
