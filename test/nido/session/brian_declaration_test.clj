(ns nido.session.brian-declaration-test
  "brian's declaration for the runtime (cutover/brian/brian), read as nido reads it, and its programs run
   beside stand-ins of brian's own."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.session.commands :as commands]
   [nido.session.commit-gate :as gate]
   [nido.session.container :as container]
   [nido.session.engine :as engine]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.run :as run]
   [nido.session.service-job :as service-job]))

(def ^:private declared "cutover/brian/brian/session.edn")

(defn- service [n]
  (some #(when (= n (:name %)) %) (:services (edn/read-string (slurp declared)))))

(deftest the-app-starts-a-brian-with-start-system-and-one-with-mount
  (let [form (get-in (service :app) [:eval :form])
        said (fn [sources]
               (fs/with-temp-dir [d {}]
                 (doseq [[file text] sources]
                   (fs/create-dirs (fs/parent (fs/path d file)))
                   (spit (str (fs/path d file)) text))
                 (let [{:keys [out err exit]} (p/sh ["bb" "-cp" (str d) "-e" (str "(prn " form ")")])]
                   (is (zero? exit) err)
                   (str/split-lines (str/trim out)))))
        watchers "(defn start-watcher! [] (prn :watcher)) (defn start-po-watcher! [] (prn :po-watcher))"
        fixtures ["fixtures.clj" "(ns fixtures) (defn upsert-baseline-db-fixtures [] (prn :fixtures))"]
        mount    ["mount/core.clj" "(ns mount.core) (defn with-args [m] (prn m)) (defn start [] (prn :mount))"]]
    (testing "brian as it is now: its private start-system!, and no Mount on its classpath"
      (is (= [":system" ":fixtures" ":watcher" ":po-watcher" ":started"]
             (said [["development.clj" (str "(ns development (:require [fixtures])) (defn- start-system! [] (prn :system)) "
                                            "(defn start [] (prn :whole-start)) " watchers)]
                    fixtures]))))
    (testing "a worktree from before, whose own start is not taken for the new one"
      (is (= ["{:firebase-optional? true, :datastar/port 8000}" ":mount" ":fixtures" ":watcher" ":po-watcher" ":started"]
             (said [["development.clj" (str "(ns development (:require [fixtures])) (defn start [] (prn :whole-start)) " watchers)]
                    fixtures
                    mount]))))))

(deftest the-repl-starts-once-its-libraries-are-prepared
  (fs/with-temp-dir [d {}]
    (let [bin    (str (fs/create-dirs (fs/path d "bin")))
          script (container/service-script (service :repl) {})
          run!   (fn [prep-exit]
                   (spit (str (fs/path bin "clojure"))
                         (str "#!/bin/sh\necho \"$1 $2\"\n[ \"$2\" != prep ] || { [ " prep-exit " = 0 ] || echo 'cannot compile X.java' >&2; exit " prep-exit "; }\n"))
                   (spit (str (fs/path bin "flock")) "#!/bin/sh\necho \"held $1\"\nshift\nexec \"$@\"\n")
                   (doseq [f ["clojure" "flock"]] (fs/set-posix-file-permissions (fs/path bin f) "rwxr-xr-x"))
                   (p/sh {:in script :extra-env {"PATH" (str bin ":" (System/getenv "PATH")) "GITLIBS" (str (fs/path d "gitlibs"))}} "sh"))
          held   (str "held " (fs/path d "gitlibs" "nido-prep.lock"))]
      (is (= [held "-X:deps prep" "-J-Xmx2g -Sdeps"] (str/split-lines (:out (run! 0)))) "one session of the clutch at a time")
      (testing "a preparation that fails starts no REPL, and says why in the service's log"
        (let [{:keys [out err exit]} (run! 3)]
          (is (= [held "-X:deps prep"] (str/split-lines out)))
          (is (= [3 "cannot compile X.java\n"] [exit err])))))))

(deftest brians-test-commands-wait-for-their-memory-and-are-known-bare
  (fs/with-temp-dir [d {}]
    (let [wt   (str (fs/create-dirs (fs/path d "wt")))
          jobs (atom [])]
      (fs/create-dirs (fs/path d "projects" "brian"))
      (fs/copy declared (fs/path d "projects" "brian" "session.edn"))
      (with-redefs [core/nido-home          (constantly (str d))
                    config/read-projects    (constantly {"brian" {:directory (str d)}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly (edn/read-string (slurp declared)))]
        (is (= {:unit-tests ["bb" "ci:unit"] :integration-tests ["bb" "ci:integration"]}
               (into {} (map (juxt :ref :words)) (get (commands/jobs) "brian"))))
        (binding [service-job/*port* {:runner (fn [_] (fn [argv opts] (swap! jobs conj (assoc opts :argv argv)) {:exit 0 :out "" :err ""}))}]
          (doseq [[ref bare gib] [[:unit-tests "bb ci:unit" 8] [:integration-tests "bb ci:integration" 6]]]
            (testing ref
              (reset! jobs [])
              (is (zero? (:exit (run/run-command-in-session! "brian" "s" ref {} ["--focus" "a.b-test"]))))
              (let [[{:keys [memory dir caps argv]} & more] @jobs]
                (is (nil? more))
                (is (= [(* gib 1073741824) wt true ["brian" ref]] [memory dir (:ci caps) (:ci-command caps)])
                    "one CI Job in the session's worktree, asking for that memory")
                (is (= ["--focus" "a.b-test"] (take-last 2 argv))))
              (is (str/includes? (str (gate/job-refusal {:tool_name "Bash" :cwd wt :tool_input {:command (str bare " --focus a.b-test")}}
                                                        (constantly "brian")))
                                 (str "nido:run " (name ref) " -- "))))))))))

(deftest the-session-image-hands-a-login-shell-the-token-file-of-brians-image-builds
  (fs/with-temp-dir [d {}]
    (let [text    (slurp "cutover/brian/brian/session.Dockerfile")
          step    (re-find #"(?s)RUN (printf '%s\\n' \\\n.*?) > /etc/profile\.d/brian-git-token\.sh" text)
          profile (str (fs/path d "profile.sh"))
          ask     (fn [env] (:out (p/sh {:env (merge {"PATH" (System/getenv "PATH")} env)} "sh" "-c"
                                        (str ". " profile "; echo \"[$DOCKER_GIT_TOKEN_FILE]\"; [ -z \"$DOCKER_GIT_TOKEN_FILE\" ] || { cat \"$DOCKER_GIT_TOKEN_FILE\"; ls -l \"$DOCKER_GIT_TOKEN_FILE\" | cut -c1-10; }"))))]
      (spit profile (str/replace (:out (p/sh "sh" "-c" (second step))) "/dev/shm" (str d)))
      (is (= 1 (count (re-seq #"brian-git-token\.sh" text))) "written by one step")
      (is (= "[]\n" (ask {})) "no token, no file named")
      (is (re-matches #"\[.*/git-token-\d+\]\nabc-rw-------\n" (ask {"NIDO_GITHUB_TOKEN" "abc"})))
      (is (re-matches #"\[.*/git-token-\d+\]\nabc-rw-------\n" (ask {"NIDO_GITHUB_TOKEN" "abc"})) "and again")
      (is (= [] (filter #(re-find #"git-token-\d+\." (str %)) (fs/list-dir d)))))))
