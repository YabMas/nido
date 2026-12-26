(ns nido.core.start-gate-test
  "What a core asks before it serves: the commit gate every run carries, and each command its gate
   probes, found on the PATH it is given."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.release :as release]
            [nido.executor.registry :as registry]
            [nido.platform.launch :as launch]
            [tasks.nido-commit-gate]))

(deftest a-core-hands-its-runs-the-commit-gate-or-does-not-serve
  (let [asked (atom nil)
        with  (fn [r] (with-redefs [launch/call! (fn [argv _] (reset! asked argv) (if (fn? r) (r) r))]
                        (release/commit-gate-hooks "/n" nil)))
        doc   (with-out-str (tasks.nido-commit-gate/settings-cmd))]
    (testing "what nido's own verb prints is what every run carries"
      (let [h (with {:exit 0 :out doc})]
        (is (= ["bb" "--config" "/n/bb.edn" "nido:commit:gate:settings"] @asked))
        (is (= "Bash" (get-in h [:PreToolUse 0 :matcher])))
        (is (str/includes? (get-in h [:PreToolUse 0 :hooks 0 :command]) "nido:commit:gate"))))
    (testing "no gate is nil, never an empty one"
      (is (nil? (with {:exit 1 :out doc})))
      (is (nil? (with {:exit 0 :out ""})))
      (is (nil? (with {:exit 0 :out "{\"hooks\":{}}"})))
      (is (nil? (with {:timed-out true})))
      (is (nil? (with #(throw (ex-info "not started" {}))))))
    (is (= @asked (:commit-gate (release/gate-probes "/n" nil))) "an upgrade asks for it before it stops anything")))

(deftest a-core-that-reads-no-gate-refuses-to-serve
  (let [start-gate @#'release/start-gate]
    (is (= {:refused [{:problem :no-commit-gate}]} (start-gate [] (constantly nil))))
    (is (= {:hooks {:PreToolUse [1]}} (start-gate [] (constantly {:PreToolUse [1]}))))
    (is (= {:refused [:p]} (start-gate [:p] #(throw (ex-info "never asked" {})))))))

(deftest the-gate-under-a-path-finds-each-command-on-that-path
  (let [bin  (str (fs/create-temp-dir {:prefix "bin"}))
        exe! (fn [n] (let [f (str (fs/path bin n))] (spit f "#!/bin/sh\nexit 0\n") (.setExecutable (io/file f) true) f))
        ran  (atom [])]
    (exe! "claude")
    (with-redefs [launch/call! (fn [argv opts] (swap! ran conj [argv (get-in opts [:env "PATH"])]) {:exit 0})]
      (testing "a command not on the PATH is named, and never run"
        (is (= [{:problem :not-on-path :what :codex :command "codex"}]
               (release/gate nil {:probes {:claude ["claude" "--version"] :codex ["codex" "--version"]}
                                  :path-env (str "/nowhere:" bin)})))
        (is (= [[[(str bin "/claude") "--version"] (str "/nowhere:" bin)]] @ran)
            "the one found runs by its path on that PATH, with that PATH"))
      (testing "a command found that does not answer"
        (with-redefs [launch/call! (fn [_ _] {:exit 1})]
          (is (= [{:problem :does-not-answer :what :claude}]
                 (release/gate nil {:probes {:claude ["claude" "--version"]} :path-env bin}))))))
    (testing "on-path"
      (is (= (str bin "/claude") (release/on-path "claude" (str "::/nowhere:" bin))))
      (is (nil? (release/on-path "claude" "/nowhere")))
      (spit (str (fs/path bin "plain")) "not executable")
      (is (nil? (release/on-path "plain" bin)) "a file that is not executable is not found"))))

(deftest the-settings-of-a-units-turn-refuse-a-raw-merge
  ;; From the verb that prints the gate to the settings the executor writes, run as the host runs
  ;; them: a verb left out of any step would let the merge through, and nothing else would say so.
  (let [doc  (with-out-str (tasks.nido-commit-gate/settings-cmd))
        gate (with-redefs [launch/call! (fn [_ _] {:exit 0 :out doc})] (release/commit-gate-hooks "/n" nil))
        dir  (str (fs/create-temp-dir))]
    (try
      (let [{:keys [files argv]} ((:launch (:claude (registry/executors {:hooks gate})))
                                  {:job-dir dir :dir dir :attempt 1 :spec {:instructions "i"}})
            settings (json/read-str (get files (second (drop-while #(not= "--settings" %) argv))) :key-fn keyword)
            commands (for [{:keys [matcher hooks]} (get-in settings [:hooks :PreToolUse])
                           :when (= "Bash" matcher), h hooks] (:command h))
            run      (fn [env command]
                       (let [r (p/shell {:in (json/write-str {:tool_name "Bash" :cwd dir :tool_input {:command command}})
                                         :out :string :err :string :continue true :extra-env env}
                                        "sh" "-c" (first commands))]
                         [(:exit r) (:err r)]))
            unit     {"NIDO_CORE_WS" "nido/ws-none" "NIDO_CORE_UNIT" "u"}]
        (is (= 1 (count commands)) "the gate is the one hook on Bash")
        (let [[exit why] (run unit "gh pr merge 12 --squash")]
          (is (= 2 exit) "the code that blocks a command")
          (is (str/includes? why "gh pr merge is the person's to do")))
        (is (= 2 (first (run unit "bb nido:land"))))
        (is (= 0 (first (run unit "gh pr view 12"))) "a read runs"))
      (finally (fs/delete-tree dir)))))
