(ns tasks.nido-commit-gate-core-test
  "A person's act run in a turn the core runs is refused unless an unspent grant in that
   workstream's core state admits it; a turn the core does not run is the person's."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.work.core :as wcore]
            [nido.core.client :as client]
            [nido.test.fake-core :as fake-core]
            [tasks.nido-commit-gate :as gate]))

(defn- bash [command cwd] {:tool_name "Bash" :tool_input {:command command} :cwd cwd})

(def ^:private land "bb --config /n/bb.edn nido:workstream:pr:land")

;; The unit's working copy, a directory on disk: the gate follows links to where a command runs.
(def ^:dynamic *wt* nil)

(use-fixtures :each
  (fn [t] (fs/with-temp-dir [d {}]
            (binding [*wt* (str (fs/create-dirs (fs/path d "u")))] (t)))))

(deftest a-persons-act-in-a-core-turn-needs-their-grant
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g"
                                         :session-cwd *wt*}])
      (let [unit-env {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"}
            conductor-env {"NIDO_CORE_WS" "brian/ws-1"}]
        (testing "outside any core turn, the person's own session may act"
          (is (nil? (gate/refusal (bash land *wt*) {}))))
        (testing "with no grant, a unit's turn may not land"
          (is (re-find #"person's to do" (gate/refusal (bash land *wt*) unit-env))))
        (fake-core/seed! c :brian "ws-1" [{:command :give-grant :grant :merge :by "person"}])
        (testing "under the person's :merge grant, the unit's turn lands from its own working copy"
          (is (nil? (gate/refusal (bash land *wt*) unit-env)))
          (is (some? (gate/refusal (bash land "/elsewhere") unit-env)) "not from another directory")
          (let [other (str (fs/create-dirs (fs/path (fs/parent *wt*) "other" "sub")))
                sub   (str (fs/create-dirs (fs/path *wt* "src")))
                out   (str (fs/create-sym-link (fs/path *wt* "out") other))
                in    (str (fs/create-sym-link (fs/path (fs/parent *wt*) "in") *wt*))]
            (is (nil? (gate/refusal (bash land sub) unit-env)))
            (is (some? (gate/refusal (bash land in) unit-env)) "a link leading in is not the working copy as written")
            (is (some? (gate/refusal (bash land out) unit-env)) "a link out of it is another directory")
            (is (some? (gate/refusal (bash (str "cd out && " land) *wt*) unit-env)))
            (is (some? (gate/refusal (bash (str "cd gone && " land) *wt*) unit-env)) "nor one it cannot resolve")))
        (testing "a granted landing is admitted however its output is kept"
          (is (nil? (gate/refusal (bash (str "L=$(mktemp); " land " >\"$L\" 2>&1; rc=$?; cat \"$L\"") *wt*) unit-env))))
        (testing "one the gate cannot match to the grant is told how to run it, not to ask again"
          (let [why (gate/refusal (bash (str "cd \"$D\" && " land) *wt*) unit-env)]
            (is (re-find #"Do not ask them again" why))
            (is (str/includes? why *wt*))))
        (testing "a landing after a cd that may not run, or not first, is not known to be the unit's own"
          (doseq [before ["f(){ cd %s; };" "false && cd %s;" "if false; then cd %s; fi;"]]
            (is (re-find #"cannot tell which directory the landing runs in.*a `cd` that opens the command"
                         (or (gate/refusal (bash (str (format before *wt*) " " land) "/elsewhere") unit-env) ""))
                before))
          (is (nil? (gate/refusal (bash (str "cd " *wt* " && " land) "/elsewhere") unit-env))))
        (testing "the conductor is granted nothing, and a raw merge is never granted"
          (is (some? (gate/refusal (bash land *wt*) conductor-env)))
          (is (re-find #"even under their grant" (gate/refusal (bash "gh pr merge 12" *wt*) unit-env))))
        (testing "pushing is not a person's act"
          (is (nil? (gate/refusal (bash "jj git push -b feat" *wt*) conductor-env))))))))

(deftest a-core-that-does-not-answer-admits-no-persons-act
  ;; the host lets a command run once its hook times out, so the gate answers before that
  (with-redefs [wcore/state (fn [_ _] (Thread/sleep 60000))
                gate/core-wait-ms 200]
    (let [env {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"}
          t   (System/currentTimeMillis)]
      (is (re-find #"core did not answer" (or (gate/refusal (bash land "/x") env) "")))
      (is (< (- (System/currentTimeMillis) t) 10000))
      (is (nil? (gate/refusal (bash "bb nido:session:status" "/x") env)) "and holds up nothing else")
      (is (nil? (gate/refusal (bash "bb nido:workstream:entry:add :project brian :ws-id ws-1 :kind intent :file /tmp/i.edn" "/x") env))
          "nor the goal, which needs no grant"))))

(deftest an-agent-writes-the-goal-of-its-own-workstream
  ;; the person decided (2026-12-24): writing down a goal needs no approval, whoever started the work
  (with-redefs [wcore/state (fn [_ _] (throw (ex-info "the core is not asked" {})))]
    (let [goal "bb --config /n/bb.edn nido:workstream:entry:add :project brian :kind intent :file /tmp/i.edn"]
      (doseq [env [{"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WS" "brian/ws-1"}]]
        (testing "its own, named"
          (doseq [cmd [(str goal " :ws-id ws-1")
                       "bb nido:workstream:entry:add :ws-id ws-1 :kind :intent :file \"$F\""
                       (str "cat > /tmp/i.edn <<'EOF'\n{:format :intent}\nEOF\n" goal " :ws-id ws-1")]]
            (is (nil? (gate/refusal (bash cmd "/x") env)) cmd)))
        (testing "no other's, and none the gate cannot tell is its own"
          (doseq [cmd [(str goal " :ws-id ws-2") goal (str goal " :ref BR-9") (str goal " :ws-id \"$W\"")
                       "bb nido:workstream:entry:add :project fukan :ws-id ws-1 :kind intent :file /tmp/i.edn"
                       "bb nido:workstream:entry:add :ws-id ws-1 :kind \"$K\" :file /tmp/i.edn"
                       "bb nido:ticket:append :br BR-9 :kind intent :file /tmp/i.edn"]]
            (is (re-find #"^Blocked: " (or (gate/refusal (bash cmd "/x") env) "")) cmd))
          (is (re-find #":project brian :ws-id ws-1 :kind intent" (or (gate/refusal (bash goal "/x") env) ""))
              "and it is told how to write it"))
        (testing "every other record of the person's stays theirs"
          (doseq [kind ["triage-accepted" "phase-gate" "blocker-answered" "grant" "merged" "closed" "recipe"
                        "autonomy-granted" "establish"]]
            (is (some? (gate/refusal (bash (str "bb nido:workstream:entry:add :project brian :ws-id ws-1 :kind " kind
                                                " :content x") "/x") env)) kind)))))))

(deftest a-slice-lands-under-the-grant-its-drain-earned-and-no-other
  ;; nido gives a cleared slice its grant under the autonomy the person gave the drain
  (fake-core/with-fake-core
    (fn [c]
      (doseq [s ["ws-s1" "ws-s2" "ws-d"]]
        (fake-core/seed! c :brian s [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}]))
      (fake-core/seed! c :brian "ws-s1" [{:command :give-grant :grant :merge :by "nido"}])
      (is (nil? (gate/refusal (bash land *wt*) {"NIDO_CORE_WS" "brian/ws-s1" "NIDO_CORE_UNIT" "u"}))
          "the slice it covers")
      (doseq [env [{"NIDO_CORE_WS" "brian/ws-s2" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WS" "brian/ws-d"}
                   {"NIDO_CORE_WS" "brian/ws-d" "NIDO_CORE_UNIT" "u"}]]
        (is (re-find #"person's to do" (or (gate/refusal (bash land *wt*) env) "")) (pr-str env))
        (is (some? (gate/refusal (bash (str land " :ws-id ws-s1") *wt*) env)) "nor by naming the covered slice"))
      (doseq [act ["nido:drain:land :slice ws-s2" "nido:drain:approve :proposal 3" "nido:drain:mode :mode autonomous"
                   "nido:drain:close"]]
        (is (some? (gate/refusal (bash (str "bb " act) *wt*) {"NIDO_CORE_WS" "brian/ws-d"})) act)))))

(deftest nidos-own-repair-waits-for-land
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :nido "ws-f" [{:command :open-unit :unit "phonehome-defect-1" :project "nido" :goal "g" :session-cwd *wt*}])
      (let [env {"NIDO_CORE_WS" "nido/ws-f" "NIDO_CORE_UNIT" "phonehome-defect-1"}]
        (doseq [cmd [land "bb nido:land" "bb nido:ship"]]
          (is (re-find #"person's to do" (or (gate/refusal (bash cmd *wt*) env) "")) cmd))
        (fake-core/seed! c :nido "ws-f" [{:command :give-grant :grant :merge :by "person"}])
        (is (nil? (gate/refusal (bash land *wt*) env)) "once they press Land it lands")
        (is (re-find #"nido:workstream:pr:land" (or (gate/refusal (bash "bb nido:land" *wt*) env) "")) "by that verb alone")))))

(deftest a-landing-refused-without-a-grant-says-how-one-comes
  ;; A unit still reading a skill from before landings waited for Land runs nido:land itself: the
  ;; refusal alone must tell it to stop, and by which verb nido will have it land.
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :nido "ws-1" [{:command :open-unit :unit "u" :project "nido" :goal "g" :session-cwd *wt*}])
      (doseq [cmd ["bb nido:land" "bb nido:ship" "gh pr merge 7 --squash" land]
              :let [why (str (gate/refusal (bash cmd *wt*) {"NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_UNIT" "u"}))]]
        (is (str/includes? why "Land button") cmd)
        (is (str/includes? why "nido:workstream:pr:land") cmd)
        (is (str/includes? why "Do not ask them") cmd)))))

(deftest a-persons-own-session-lands-as-it-did
  (doseq [cmd ["bb nido:land" "bb nido:land :rev abc" land "bb nido:land:record"]]
    (is (nil? (gate/refusal (bash cmd *wt*) {"HOME" "/h"})) cmd)))

(deftest a-gh-call-the-gate-cannot-read-says-how-to-write-it
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}])
      (let [why #(or (gate/refusal (bash "gh api graphql -f query=\"$q\"" *wt*) %) "")
            env {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"}]
        (is (re-find #"in the command itself" (why env)))
        (is (re-find #"in the command itself" (why {"NIDO_CORE_WORK" "work:brian/r"})))
        (fake-core/seed! c :brian "ws-1" [{:command :give-grant :grant :merge :by "person"}])
        (is (re-find #"(?s)in the command itself.*nido:workstream:pr:land" (why env))
            "and, under a grant, how it lands")
        (doseq [cmd ["sh -c 'R=\"o/r/pulls/1/merge -X PUT\"; gh api repos/$R'"
                     (str "for R in " (str/join " " (map #(str "'o/r pr view " % "'") (range 64)))
                          " 'o/r pr merge 1'; do gh -R $R; done")
                     (str "for R in " (str/join " " (for [a "abcdefghi" b "abcdefghi"] (str "o/" a b)))
                          " 'o/r/pulls/7/merge -X PUT'; do gh api repos/$R; done")]]
          (is (re-find #"nido:workstream:pr:land" (or (gate/refusal (bash cmd *wt*) env) ""))
              "a merge spelled out in a nested line or a long list is refused under a grant"))))))

(deftest what-a-command-spells-out-is-read-or-refused
  (fake-core/with-fake-core
    (fn [_]
      (let [envs [{"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WS" "operator:mothership"}
                  {"NIDO_CORE_WORK" "run-1"}]]
        (doseq [env envs]
          (doseq [[cmd part] {"R='o/r/pulls/1/merge -X PUT-XGET'; gh api repos/${R%-XGET}" "${R%-XGET}"
                              "V=xmerge; gh pr ${V#x} 7"                                   "${V#x}"
                              "L=(gh pr); L+=(merge 7); \"${L[@]}\""                       "${L[@]}"
                              "T=nido:landx; bb ${T%x}"                                    "${T%x}"
                              "T=(nido:); T+=(land); bb \"${T[@]}\""                       "${T[@]}"
                              "gh pr {merge,} 7"                                           "{merge,}"
                              "gh pr $V 7"                                                 "$V"
                              "gh api graphql --input q.json"                              "gh api graphql --input q.json"}]
            (let [why (str (gate/refusal (bash cmd *wt*) env))]
              (is (str/includes? why (str "Blocked: the gate cannot read `" part "`, so this is a")) (str cmd "\n" why)))
            (is (nil? (gate/refusal (bash cmd *wt*) {})) "in the person's own session nothing is refused"))
          (is (some? (gate/refusal (bash "n(){ bb --config /n/bb.edn \"$@\"; }; n nido:land" *wt*) env)))
          (doseq [cmd ["R=o/r; gh api repos/$R/pulls/7" "R=o/r; gh api \"repos/${R%/*}/x\"" "gh api repos/$REQUEST"
                       "n(){ bb --config /n/bb.edn \"$@\"; }; n lint"
                       "a=(); for n in x y; do a+=(--focus $n); done; bb ci:unit \"${a[@]}\""]]
            (is (nil? (gate/refusal (bash cmd *wt*) env)) cmd)))))))

(deftest a-drains-mode-is-never-set-from-a-turn
  ;; [drain-mode-is-the-persons]: the mode verb is a person's task, refused from a drain's
  ;; coordinator turn and a slice's turn alike, and a mode kind through the generic append too.
  (let [mode "bb --config /n/bb.edn nido:drain:mode :drain ws-d :mode autonomous"]
    (is (re-find #"person's to do" (gate/refusal (bash mode "/x") {"NIDO_CORE_WS" "brian/ws-d"})))
    (is (re-find #"person's to do" (gate/refusal (bash mode "/x") {"NIDO_CORE_WS" "brian/ws-s" "NIDO_CORE_UNIT" "u"})))
    (is (re-find #"person's to do"
                 (gate/refusal (bash "bb nido:workstream:entry:add :kind autonomy-granted :content x" "/x")
                               {"NIDO_CORE_WS" "brian/ws-d"})))
    (is (nil? (gate/refusal (bash mode "/x") {})) "outside every turn it is the person's")))

(deftest a-slice-is-returned-from-its-coordinators-turn
  ;; The return carries no grant, so it is no person's act; who may run it is lane-drain's to refuse.
  (is (nil? (gate/refusal (bash "bb --config /n/bb.edn nido:drain:return :slice ws-s :note \"rerun the gate\"" "/x")
                          {"NIDO_CORE_WS" "brian/ws-d"})))
  (is (re-find #"person's to do"
               (or (gate/refusal (bash "bb nido:workstream:entry:add :ws-id ws-s :kind grant :content x" "/x")
                                 {"NIDO_CORE_WS" "brian/ws-d"}) ""))))

(deftest a-landing-is-sent-back-from-no-turns-command
  ;; [sent-back-restarts-gate-refuses]: the conductor's send_back tool runs the verb itself
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                        {:command :give-grant :grant :merge :by "person"}])
      (let [back (bash "bb --config /n/bb.edn nido:workstream:send-back :project brian :ws-id ws-1 :words rework" *wt*)]
        (doseq [env [{"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WS" "brian/ws-1"}
                     {"NIDO_CORE_WORK" "work:brian/run-1"}]]
          (is (re-find #"person's to do" (or (gate/refusal back env) "")) (pr-str env)))
        (is (nil? (gate/refusal back {})) "outside every turn it is the person's")))))

(deftest a-background-runs-turn-lands-nothing-and-sets-no-mode
  (let [env {"NIDO_CORE_WORK" "work:brian/run-1"}]
    (doseq [cmd ["gh pr merge 12 --squash" "gh pr \"$V\" 12" "echo $(( $(gh pr merge 7; echo 0) + 1 ))" "gh api -X PUT repos/o/r/pulls/1/merge"
                 "bb nido:drain:mode :drain ws-d :mode autonomous" "bb nido:drain:land :slice ws-s" "bb nido:establish:confirm :ws-id ws-e"
                 "bb nido:workstream:blocker:answer :answer yes :grants merge"
                 "bb nido:workstream:tell :words go :grants merge"
                 "bb nido:land" "bb nido:land :rev abc" "bb nido:ship" land
                 "bb nido:workstream:entry:add :ws ws-d :kind autonomy-granted :content x"
                 "bb nido:workstream:entry:add :ws ws-e :kind establish-concluded :content x"]]
      (is (re-find #"person's to do" (gate/refusal (bash cmd "/x") env)) cmd))
    (testing "what a run's skill is made to do still runs"
      (doseq [cmd ["bb nido:recovery:restore" "bb nido:land:check" "jj git push -b fix" "gh pr create --title t"
                   "bb nido:workstream:tell :words hello"]]
        (is (nil? (gate/refusal (bash cmd "/x") env)) cmd)))))

(deftest an-establish-outcome-is-confirmed-in-no-turn-nido-runs
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                        {:command :give-grant :grant :merge :by "person"}
                                        {:command :give-grant :grant :intent :by "person"}])
      (doseq [cmd ["bb --config /n/bb.edn nido:establish:confirm :project brian :ws-id ws-1 :proposal 2"
                   "bb nido:workstream:entry:add :project brian :ws-id ws-1 :kind establish-concluded :content x"]]
        (doseq [env [{"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WS" "brian/ws-1"}
                     {"NIDO_CORE_WORK" "work:brian/run-1"}]]
          (is (re-find #"person's to do" (or (gate/refusal (bash cmd *wt*) env) "")) (pr-str cmd env)))
        (is (nil? (gate/refusal (bash cmd *wt*) {})) "outside every turn it is the person's")))))

(deftest an-agent-started-outside-a-workstream-does-no-persons-act
  ;; the environment `agent/launch!` gives the review's fixer when a person's verb runs in no Job
  (let [env {"NIDO_CORE_WS" (client/operator-key) "NIDO_CORE_JOB" "review-fixer-1"}]
    (doseq [cmd ["gh pr merge 12 --squash" "gh api -X PUT repos/o/r/pulls/1/merge" "gh pr \"$V\" 12"
                 "bb nido:land" "bb nido:land :rev abc" "bb nido:ship" land
                 "bb nido:workstream:close :ws-id ws-1" "bb nido:recovery:restore"
                 "bb nido:workstream:entry:add :ws-id ws-1 :kind intent :file g.edn"]]
      (is (re-find #"person's to do" (str (gate/refusal (bash cmd "/x") env))) cmd))
    (testing "what a repair needs still runs"
      (doseq [cmd ["bb nido:test :only x" "bb nido:land:check" "jj diff" "gh pr view 7"]]
        (is (nil? (gate/refusal (bash cmd "/x") env)) cmd)))
    (testing "the person's own chat names no stream, and acts as the person"
      (doseq [env [{} {"NIDO_CORE_WS" "" "NIDO_CORE_WORK" ""}] cmd ["gh pr merge 12 --squash" "bb nido:land"]]
        (is (nil? (gate/refusal (bash cmd "/x") env)) cmd)))))

(deftest a-grant-admits-only-this-workstreams-own-act
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                        {:command :give-grant :grant :merge :by "person"}])
      (with-redefs [ws/read-ws (fn [_ id] (when (= "ws-1" id)
                                            {:id id :external-refs [{:adapter :github :id "o/r#7"}]}))]
        (let [env     {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"}
              refused (fn [cmd] (gate/refusal (bash cmd *wt*) env))]
          (testing "a landing names no PR, or the workstream's own"
            (is (nil? (refused land)))
            (is (nil? (refused (str land " :pr 7"))))
            (is (nil? (refused (str land " :pr o/r#7"))))
            (is (some? (refused (str land " :pr 8"))))
            (is (some? (refused (str land " :pr o/other#7")))))
          (testing "nor does it land in a directory the command does not show"
            (doseq [flag ["-execdir" "-okdir"]]
              (is (some? (refused (str "find /other/unit -name bb.edn " flag " " land " \\;"))) flag))))))))

(deftest a-text-handed-to-another-program-is-refused-when-it-names-a-persons-act
  ;; the gate reads shell; of any other text it knows only what it names
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                        {:command :give-grant :grant :merge :by "person"}])
      (let [env     {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"}
            refused (fn [cmd] (gate/refusal (bash cmd *wt*) env))
            code    "import os; os.system(\"gh pr merge 7\")"]
        (testing "whatever the program, however the text reaches it, and under a grant too"
          (doseq [cmd [(str "python -c '" code "'")
                       (str "nice python3 -c '" code "'")
                       (str "python3 - <<'E'\n" code "\nE")
                       (str "python3 <<< '" code "'")
                       (str "echo '" code "' | python3")
                       (str "(cat <<'E'\n" code "\nE\n) |& python3")
                       (str "python3 <(echo '" code "')")
                       (str "echo '" code "' > >(python3)")
                       (str "python3 -c \"$(cat <<'E'\n" code "\nE\n)\"")
                       (str "S='" code "'; python3 -c \"$S\"")
                       "python3 -c 'run([\"gh\", \"pr\", \"merge\", \"7\"])'"
                       "python3 -c 'import os; os.system(\"gh -R o/r -R o/r pr merge 7 --squash\")'"
                       "python3 - <<'E'\ncmd = ['gh', '-R', repo]\ncmd += ['pr']\nrun(cmd + ['merge', n])\nE"
                       "python3 -c 'run([\"nido\",   \"land\"])'"
                       "node -e 'run([\"gh\", \"api\", \"-X\", \"PUT\", \"repos/o/r/pulls/7/merge\"])'"
                       "perl -e 'system(\"gh api graphql -f query=mutation{enqueuePullRequest(input:{})}\")'"
                       "bb -e '(shell \"bb nido:land\")'"
                       "bb -e '(shell \"gh pr merge 7\")' nido:session:status"
                       "osascript -e 'do shell script \"nido land\"'"
                       "python3 -c 'run(\"bb nido:workstream:pr:land\")'"
                       "python3 -c 'run(\"bb nido:drain:approve :drain ws-d\")'"
                       "python3 -c 'run(\"bb nido:workstream:tell :words go :grants merge\")'"
                       "python3 -c 'run(\"bb nido:workstream:entry:add :kind grant :file f\")'"]]
            (is (re-find #"hands a program a text that names" (str (refused cmd))) cmd)))
        (testing "a shell's text is read: a here-string's, a program's by its path, one an alias stands for"
          (doseq [cmd ["bash <<< 'gh pr merge 7'" "/opt/homebrew/bin/gh pr merge 7" "alias g=gh; g pr merge 7" "/usr/local/bin/bb nido:land" "X='gh pr merge 7'; bash <<< \"$X\"" "nido land"]]
            (is (some? (refused cmd)) cmd)))
        (testing "a text that names none, or that nothing runs, is let through"
          (doseq [cmd ["python3 -c 'x = \"gh\"; print(\"merge the lists\")'"
                       "python3 - <<'E'\nprint('merge')\nrun('gh pr view 7 --json mergeable')\nE"
                       "python3 -c 'run(\"gh pr view 7\"); print(\"automerge auto-merge\")'"
                       "bb -e \"(require 'tasks.nido-land)\""
                       "python3 -c 'run(\"bb nido:land:check\")'"
                       "python3 -c 'run(\"bb nido:workstream:tell :words go\")'"
                       "cat > notes.md <<'E'\nrun `gh pr merge 7`\nE"
                       "cat <<< 'gh pr merge 7'"
                       "echo 'then gh pr merge 7'"
                       "echo gh pr merge 7"
                       "printf %s gh pr merge 7"
                       "grep -rn 'gh pr merge' docs | head"
                       "for t in nido:land nido:ship; do grep $t bb.edn; done"
                       "gh pr create --title x --body 'before gh pr merge'"]]
            (is (nil? (refused cmd)) cmd)))
        (testing "a background run is refused only what it is never granted"
          (let [run {"NIDO_CORE_WORK" "work:brian/run-1"}]
            (is (some? (gate/refusal (bash (str "python -c '" code "'") "/x") run)))
            (is (nil? (gate/refusal (bash "python -c 'run(\"bb nido:recovery:restore\")'" "/x") run)))))
        (testing "and the person's own chat runs what it likes"
          (is (nil? (gate/refusal (bash (str "python -c '" code "'") "/x") {}))))))))
