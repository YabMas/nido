(ns nido.platform.admission-isolation-test
  "The suite never goes through the machine-wide admission gate: `bb nido:test` gives the run a
   gate of its own (`tasks.nido-test/test-gate-env`), and every wrapped launch a test makes takes
   its lease there.

   Each launch here runs a command that looks, while it holds its lease, for that lease's lock: in
   the suite's gate, and not in the host's. A launch that dropped the variable naming the suite's
   gate would take its lease in the machine's directory and say so. The proof only reads the machine's
   gate, so a real start on the host never waits behind this namespace. The stderr the tests
   compare carries no admission line either."
  (:require
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]))

(defn- host-gates
  "Every directory the machine-wide gate has or had: a lease in any of them is not the suite's."
  []
  (#'admission/host-roots))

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
       "if [ -n \"$L\" ] && [ -e \"" (suite-gate) "/$L.edn\" ]"
       (str/join (map #(str " && [ ! -e \"" % "/$L.edn\" ]") (host-gates))) "; "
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
