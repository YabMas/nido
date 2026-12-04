(ns nido.platform.admission-isolation-test
  "The suite never goes through the machine-wide admission gate: `bb nido:test` gives the run a
   gate of its own (`tasks.nido-test/test-gate-env`), and every wrapped launch a test makes takes
   its lease there.

   Each launch here runs a command that looks, while it holds its lease, for that lease's lock: in
   the suite's gate, and not in the host's. A launch that dropped the variable naming the suite's
   gate would take its lease at `/tmp/nido-admission` and say so. The proof only reads the host's
   gate, so a real start on the host never waits behind this namespace. The stderr the tests
   compare carries no admission line either."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.state :as cstate]
   [nido.design.explorer :as explorer]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.project :as project]))

(def ^:private host-gate "/tmp/nido-admission")

(def ^:private bound-ms
  "How long one launch may take before the test reads it as stuck. Generous: a loaded host spawns
   slowly, and a launch stuck at a gate never ends at all."
  60000)

(defn- suite-gate [] (System/getenv "NIDO_ADMISSION_ROOT"))

(def ^:private in-suite-gate "lease in the suite gate")

(defn- where-the-lease-is
  "sh that prints, while its lease holds, `in-suite-gate` — or where the lease is not — to fd `fd`."
  [fd]
  (str "L=\"$NIDO_ADMISSION_LEASE\"; "
       "if [ -n \"$L\" ] && [ -e \"" (suite-gate) "/$L.lock\" ] && [ ! -e \"" host-gate "/$L.lock\" ]; "
       "then echo '" in-suite-gate "' >&" fd "; "
       "else echo \"lease '$L' not in the suite gate\" >&" fd "; fi"))

(defn- bounded
  "`(f)`, or ::stuck when it has not answered within `bound-ms` — its thread then interrupted, and
   `on-stuck` run to end whatever it started."
  ([f] (bounded f (fn [])))
  ([f on-stuck]
   (let [fut (future (f))
         r   (deref fut bound-ms ::stuck)]
     (when (= ::stuck r) (future-cancel fut) (on-stuck))
     r)))

(defn- no-admission-line? [s] (not (str/includes? (str s) "nido admission")))

(deftest the-suite-s-gate-is-not-the-host-s
  (is (some? (suite-gate)) "bb nido:test names one")
  (is (not (#'admission/host-gate? (str (suite-gate)))) "and it is another directory"))

(deftest a-wrapped-command-takes-its-lease-in-the-suite-s-gate
  (let [proc (p/process (admission/wrap-command :fukan ["sh" "-c" (str (where-the-lease-is 1) "; echo said >&2")])
                        {:out :string :err :string})
        r    (bounded #(deref proc) #(p/destroy-tree proc))]
    (is (not= ::stuck r) "admitted at once")
    (is (= 0 (:exit r)))
    (is (= (str in-suite-gate "\n") (:out r)))
    (is (= "said\n" (:err r)) "nothing but the command's own stderr")))

(deftest the-explorer-s-failure-is-the-stand-in-s-own-words
  (let [d (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path d "canvas"))
      (spit (str (fs/path d "canvas" "bands.clj")) "(ns canvas.bands)")
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" (str (where-the-lease-is 2) "; exit 2") "--"]}})]
        (let [h (explorer/start! "p" d)
              a (bounded (fn []
                           (loop []
                             (let [a (explorer/address h)]
                               (if (= :starting (:status a)) (do (Thread/sleep 50) (recur)) a)))))]
          (try
            (is (not= ::stuck a) "it ends")
            (is (= :failed (:status a)))
            (is (= in-suite-gate (:error a)) "its lease was the suite's, and its error its own")
            (is (no-admission-line? (:error a)))
            (finally (explorer/stop! h)))))
      (finally (fs/delete-tree d)))))

(deftest an-agent-takes-its-lease-in-the-suite-s-gate
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [bin (str (fs/path tmp "agent"))
              _   (spit bin (str "#!/bin/sh\n" (where-the-lease-is 2) "\n"))
              _   (fs/set-posix-file-permissions bin "rwxr-xr-x")
              call {:cwd (str tmp) :first-message "/x" :bin bin :budget "5m"}]
          (testing "stderr to its own file"
            (fs/create-dirs (cstate/run-dir "r-err"))
            (let [err (str (fs/path tmp "agent.err.log"))
                  r   (bounded #(agent/launch! (assoc call :run-id "r-err" :err-file err)))]
              (is (not= ::stuck r) "launched at once")
              (is (= (str in-suite-gate "\n") (slurp err)))))
          (testing "stderr into the log"
            (fs/create-dirs (cstate/run-dir "r-log"))
            (let [r (bounded #(agent/launch! (assoc call :run-id "r-log")))]
              (is (not= ::stuck r))
              (is (str/includes? (slurp (cstate/run-agent-log "r-log")) in-suite-gate))
              (is (no-admission-line? (slurp (cstate/run-agent-log "r-log"))))))))
      (finally (fs/delete-tree tmp)))))
