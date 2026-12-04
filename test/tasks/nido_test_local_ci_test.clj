(ns tasks.nido-test-local-ci-test
  "The /local-ci skill starts brian's full CI through `nido test`, holding the slot for its whole
   run: read from the skill as it lands in nido's tree, and the route it names followed through
   the verb from a brian session declaring {:project-command :ci}."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.platform.test-slot :as test-slot]
   [nido.session.run :as session-run]
   [tasks.nido-test]))

(defn- skill-commands
  "Every command line inside a fenced block of the /local-ci skill in nido's tree, its trailing
   `# …` comment dropped."
  []
  (let [lines (str/split-lines (slurp (str (fs/path (core/nido-source-dir)
                                                    ".claude" "skills" "local-ci" "SKILL.md"))))]
    (->> (reduce (fn [{:keys [in? out]} l]
                   (if (str/starts-with? (str/trim l) "```")
                     {:in? (not in?) :out out}
                     {:in? in? :out (cond-> out in? (conj l))}))
                 {:in? false :out []} lines)
         :out
         (map #(str/trim (str/replace % #"\s#\s.*$" "")))
         (remove str/blank?))))

(defn- full-ci?
  "Whether `cmd` starts brian's full CI: a `nido:run … ci` — not ci-light — anywhere in it."
  [cmd]
  (boolean (re-find #"nido:run\b.*\sci(\s|$)" cmd)))

(deftest local-ci-starts-the-full-ci-through-the-test-verb
  (let [cmds (skill-commands)]
    (testing "the full run is `bb nido:test`, from the session home"
      (is (some #{"bb nido:test"} cmds) (pr-str cmds)))
    (testing "no full CI starts by `bb nido:run … ci` but under the verb"
      (doseq [c (filter full-ci? cmds)]
        (is (str/starts-with? c "bb nido:test -- ") c)))
    (testing "light mode, which runs no tests, is unchanged"
      (is (not (full-ci? "bb nido:run :project p s ci-light"))))))

(deftest brians-declared-ci-runs-through-the-session-holding-the-slot
  (let [seen (atom {:held 0})]
    (with-redefs [tasks.nido-test/session-here (constantly {:project "brian" :session "feat"
                                                           :worktree "/w"})
                  project/get-project          (fn [n] (when (= "brian" n)
                                                         {:test-command {:project-command :ci}}))
                  test-slot/with-slot          (fn [_ _ f] (swap! seen update :held inc)
                                                 (f {:id "h-1" :pid 1 :arrival 1 :workstream nil
                                                     :worktree "/w" :command "c" :state :holding
                                                     :since 1}))
                  session-run/run-command-in-session!
                  (fn [p s ref env] (swap! seen assoc :ran [p s ref (get env "NIDO_TEST_SLOT_LEASE")])
                    {:exit 0})]
      (is (= 0 (binding [*err* (java.io.StringWriter.)] (#'tasks.nido-test/dispatch []))))
      (is (= 1 (:held @seen)) "the whole :ci run is inside one hold")
      (is (= ["brian" "feat" :ci "h-1"] (:ran @seen))
          "brian's existing :ci project-command, for that session, handed the hold"))))
