(ns tasks.nido-commit-gate-core-test
  "A person's act run in a turn the core runs is refused unless an unspent grant in that
   workstream's core state admits it; a turn the core does not run is the person's."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [nido.coordinator.record.drain :as drain]
            [nido.coordinator.record.state :as cstate]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.work :as work]
            [nido.coordinator.work.core :as wcore]
            [nido.core.client :as client]
            [nido.core.buffer :as buffer]
            [nido.core.domain :as domain]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.project :as project]
            [nido.session.agent-guidance :as agent-guidance]
            [nido.session.launcher :as launcher]
            [nido.test.fake-core :as fake-core]
            [tasks.nido-commit-gate :as gate]
            [tasks.nido-drain :as drain-task]))

(defn- bash [command cwd] {:tool_name "Bash" :tool_input {:command command} :cwd cwd})

(def ^:private land "bb --config /n/bb.edn nido:workstream:pr:land")
(def ^:private runtime-lands ["nido workstream:pr:land" "nido nido:workstream:pr:land" "/usr/local/bin/nido workstream:pr:land"])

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
          (doseq [cmd runtime-lands]
            (is (nil? (gate/refusal (bash cmd *wt*) unit-env)) cmd)
            (is (some? (gate/refusal (bash cmd "/elsewhere") unit-env)) cmd))
          (is (some? (gate/refusal (bash land "/elsewhere") unit-env)) "not from another directory")
          (let [other (str (fs/create-dirs (fs/path (fs/parent *wt*) "other" "sub")))
                sub   (str (fs/create-dirs (fs/path *wt* "src")))
                out   (str (fs/create-sym-link (fs/path *wt* "out") other))
                in    (str (fs/create-sym-link (fs/path (fs/parent *wt*) "in") *wt*))]
            (is (nil? (gate/refusal (bash land sub) unit-env)))
            (is (some? (gate/refusal (bash land in) unit-env)) "a link leading in is not the working copy as written")
            (is (some? (gate/refusal (bash land out) unit-env)) "a link out of it is another directory")
            (is (some? (gate/refusal (bash (str "cd " out " && " land) *wt*) unit-env)))
            (is (some? (gate/refusal (bash (str "cd gone && " land) *wt*) unit-env)) "nor one it cannot resolve")))
        (testing "a granted landing is admitted however its output is kept"
          (doseq [after ["" " 2>&1" " > /tmp/l.log 2>&1; echo \"EXIT=$?\" >> /tmp/l.log; tail -30 /tmp/l.log" " 2>&1 | tee /tmp/l | tail -40"
                         " 2>&1; echo \"EXIT=$?\"" "; echo \"EXIT STATUS: $?\"" " >~/l 2>&1; echo rc=$?; cat ~/l"]]
            (is (nil? (gate/refusal (bash (str land after) *wt*) unit-env)) after)))
        (testing "one the gate cannot match to the grant is told how to run it, not to ask again"
          (let [why (gate/refusal (bash (str "cd \"$D\" && " land) *wt*) unit-env)]
            (is (re-find #"Do not ask them again" why))
            (is (str/includes? why *wt*))))
        (testing "a landing after a cd that may not run, or not first, is not known to be the unit's own"
          (doseq [before ["f(){ cd %s; };" "false && cd %s;" "if false; then cd %s; fi;"]]
            (is (re-find #"only where it is written plainly.*nothing before it but the `cd`"
                         (or (gate/refusal (bash (str (format before *wt*) " " land) "/elsewhere") unit-env) ""))
                before))
          (doseq [dir [*wt* (str "'" *wt* "'") (str "\"" *wt* "\"")]]
            (is (nil? (gate/refusal (bash (str "cd " dir " && " land) "/elsewhere") unit-env)) dir)))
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
        (is (re-find #"nido workstream:pr:land" (or (gate/refusal (bash "bb nido:land" *wt*) env) "")) "by that verb alone")))))

(deftest a-landing-refused-without-a-grant-says-how-one-comes
  ;; A unit still reading a skill from before landings waited for Land runs nido:land itself: the
  ;; refusal alone must tell it to stop, and by which verb nido will have it land.
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :nido "ws-1" [{:command :open-unit :unit "u" :project "nido" :goal "g" :session-cwd *wt*}])
      (doseq [cmd ["bb nido:land" "bb nido:ship" "gh pr merge 7 --squash" land]
              :let [why (str (gate/refusal (bash cmd *wt*) {"NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_UNIT" "u"}))]]
        (is (str/includes? why "Land button") cmd)
        (is (str/includes? why "nido workstream:pr:land") cmd)
        (is (str/includes? why "Do not ask them") cmd)))))

(defn- with-pending-claim
  "Call `(f core drain seq)` in a fresh nido home where brian's drain `drain` holds a claim, its :design
   at `seq`, that waits on the person."
  [f]
  (fs/with-temp-dir [tmp {}]
    (with-redefs [core/nido-root        (constantly (str tmp))
                  project/list-projects (fn [] {"brian" {:directory (str tmp)}})]
      (cstate/ensure-dirs!)
      (fake-core/with-fake-core
        (fn [c]
          (let [d (drain/start-drain! :brian {:established-by {:ws-id "ws-pattern"} :exit "every renderer pure"})]
            (ws/append-entry! :brian d {:kind :intent}
                              (pr-str {:format :intent :goal "Pure." :done-when ["Pure."]}))
            (ws/append-entry! :brian d {:kind :design}
                              (pr-str {:format :design :envisioned true
                                       :intent {:seq (:seq (last (:entries (ws/read-ws :brian d))))}
                                       :summary "Pure." :scope ["app.render"]
                                       :serves {} :argue [] :establishes {"rule" [1]}
                                       :design {:elements {"rule" {:doc "The rule."}}
                                                :generics {"pure" {:doc "Pure." :owner "rule" :select '[(plays ?r ?n)]}}}}))
            (f c d (:seq (drain/pending-claim (assoc (ws/read-ws :brian d) :project :brian))))))))))

(defn- ask-claim!
  "The coordinator of `d` asking the person `content`, as its turn's ask reaches them."
  [c d content]
  (fake-core/seed! c :brian d
                   [{:command :start-job :job "c1" :unit nil :spec {:executor :fake :instructions "i"}}
                    {:command :record-outcome :job "c1" :attempt 1 :outcome :asked :call (assoc content :id "call-1")}
                    {:command :raise-operator-ask :ask "a1" :binds #{"c1"} :content content}]))

(defn- claim-ask [n]
  {:question "Approve the drain's claim?" :explored "Every renderer is pure."
   :options [{:option (str "Approve claim #" n) :consequence "The drain works towards it."}
             {:option (str "Do not approve claim #" n) :consequence "It is reworded."}]})

(deftest a-drains-claim-is-approved-by-the-persons-answer
  ;; the coordinator carries out the answer; the person has the card's own button besides
  (let [verb  (fn [n & more] (str "bb --config /n/bb.edn nido:drain:claim :design " n (apply str more)))
        claim (fn [d n] (verb n " :project brian :drain " d))
        seat  (fn [d] {"NIDO_CORE_WS" (str "brian/" d)})
        why   (fn [cmd env] (or (gate/refusal (bash cmd "/x") env) ""))]
    (testing "chosen: the coordinator records it, and the drain goes on"
      (with-pending-claim
        (fn [c d n]
          (is (re-find #"Approve claim #" (why (claim d n) (seat d))) "unasked, it is told what to ask")
          (ask-claim! c d (claim-ask n))
          (is (not= "" (why (claim d n) (seat d))) "asked is not answered")
          (is (= {:decision :answered} (work/resolve-gate! :brian d :option-a nil)))
          (is (= "" (why (claim d n) (seat d))))
          (is (= "" (why (str (claim d n) " 2>&1 | tail -5") (seat d))) "as coordinators write it")
          (doseq [[cmd env] [[(claim d (inc n)) (seat d)] [(claim d "\"$N\"") (seat d)] [(claim "ws-other" n) (seat d)]
                             [(verb n " :project fukan :drain " d) (seat d)] [(claim d n) (seat "ws-other")]
                             ;; left out, the drain is the one the command's own environment or directory says
                             [(verb n) (seat d)] [(verb n " :project brian") (seat d)] [(verb n " :drain " d) (seat d)]
                             [(str "NIDO_CORE_WS=brian/ws-other " (verb n)) (seat d)]
                             [(claim d n) (assoc (seat d) "NIDO_CORE_UNIT" "u")] [(claim d n) {"NIDO_CORE_WORK" "work:brian/r"}]
                             [(claim d n) {"NIDO_CORE_WS" (client/operator-key)}] [(str "python3 -c 'run(\"" (claim d n) "\")'") (seat d)]]]
            (is (re-find #"^Blocked: " (why cmd env)) (pr-str cmd env)))
          (with-out-str (drain-task/claim-cmd ":project" "brian" ":drain" d ":design" (str n)))
          (is (= n (:design (drain/claim-approval (assoc (ws/read-ws :brian d) :project :brian)))))
          (is (= :drain-chartered (drain/drain-position :brian (ws/read-ws :brian d))))
          (is (not= "" (why (claim d n) (seat d))) "and an answer spent is not carried out again"))))
    (testing "any other answer approves nothing"
      (doseq [answer! [#(work/resolve-gate! :brian % :option-b nil)
                       #(work/resolve-gate! :brian % :reply "Maybe later")
                       #(work/resolve-gate! :brian % :withdraw "no")]]
        (with-pending-claim
          (fn [c d n]
            (ask-claim! c d (claim-ask n))
            (answer! d)
            (is (not= "" (why (claim d n) (seat d))))))))
    (testing "in the person's own words, or as one of several decisions"
      (with-pending-claim
        (fn [c d n]
          (ask-claim! c d (claim-ask n))
          (work/resolve-gate! :brian d :reply (str "approve claim #" n))
          (is (= "" (why (claim d n) (seat d))))))
      (with-pending-claim
        (fn [c d n]
          (ask-claim! c d {:question "Two decisions?" :explored "x"
                           :questions [{:question "Which mode?" :options [{:option "One" :consequence "c"} {:option "Two" :consequence "c"}]}
                                       {:question "Approve the claim?" :options (:options (claim-ask n))}]})
          (work/resolve-gate! :brian d :answer-questions {:answers [{:letter "A"} {:letter "A" :note "Go.\n\nSoon."}]})
          (is (= "" (why (claim d n) (seat d)))))))
    (testing "words that only quote it approve nothing"
      (doseq [said ["Not yet, reword it before you run:\nApprove claim #%s" "Approve claim #%s\nbut reword it first"
                    "1. Which? — Not yet — approve claim #%s" "Not yet:\n1. Approve the drain's claim? — Approve claim #%s"
                    "1. Approve the drain's claim? — Approve claim #%s\nNo, not this one"]]
        (with-pending-claim
          (fn [c d n]
            (ask-claim! c d (claim-ask n))
            (work/resolve-gate! :brian d :reply (format said n))
            (is (re-find #"^Blocked: " (why (claim d n) (seat d))) said)))))
    (testing "and it stands when the same turn asks again, whatever becomes of that ask"
      (doseq [close! [#(work/resolve-gate! :brian % :reply "Commit abc") #(work/resolve-gate! :brian % :withdraw "no")]]
        (with-pending-claim
          (fn [c d n]
            (ask-claim! c d (claim-ask n))
            (work/resolve-gate! :brian d :option-a nil)
            (let [content {:question "Which commit?" :explored "Main holds two."
                           :options [{:option "One" :consequence "c"} {:option "Two" :consequence "c"}]}]
              (fake-core/seed! c :brian d
                               [{:command :resume-job :job "c1"}
                                {:command :record-outcome :job "c1" :attempt 2 :outcome :asked :call (assoc content :id "call-2")}
                                {:command :raise-operator-ask :ask "a2" :binds #{"c1"} :content content}])
              (is (= "" (why (claim d n) (seat d))) "while it waits")
              (close! d)
              (is (= "" (why (claim d n) (seat d))) "and once it is closed"))
            ;; the next conductor turn hears the answer, which leaves the inbox
            (let [st (get @(:states c) (str "brian/" d))]
              (fake-core/seed! c :brian d
                               [{:command :resume-job :job "c1"}
                                {:command :record-outcome :job "c1" :attempt 3 :outcome :completed}
                                {:command :start-job :job "c2" :unit nil :spec {:executor :fake :instructions "i"}
                                 :hears (vec (keys (:inbox st)))}])
              (is (= "" (why (claim d n) (seat d))) "and in the turn that hears it"))))))
    (testing "the conductor's own answer to a unit is not the person's"
      (with-pending-claim
        (fn [c d n]
          (let [content {:question "Which way?" :explored "x"
                         :options [{:option "One" :consequence "c"} {:option "Two" :consequence "c"}]}]
            (fake-core/seed! c :brian d
                             [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                              {:command :start-job :job "t1" :unit "u" :spec {:executor :fake :instructions "i"}}
                              {:command :record-outcome :job "t1" :attempt 1 :outcome :asked :call (assoc content :id "call-1")}
                              {:command :raise-operator-ask :ask "a1" :binds #{"t1"} :content content}])
            (work/resolve-gate! :brian d :option-a nil)
            (fake-core/seed! c :brian d
                             [{:command :resume-job :job "t1"}
                              {:command :record-outcome :job "t1" :attempt 2 :outcome :asked :call (assoc content :id "call-2")}
                              {:command :answer-call :job "t1" :answer (str "Approve claim #" n)}])
            (is (not= "" (why (claim d n) (seat d))))))))
    (testing "on the dashboard, with nothing asked, where the drain's workstream is activated"
      (with-pending-claim
        (fn [_ d n]
          (ws/append-entry! :brian d {:kind :activated} (pr-str {:format :activated :by :person}))
          (let [act (some #(when (= :approve-claim (:id %)) %) (mapcat :actions (work/gates :brian)))]
            (is (= ["Approve claim" n] [(:label act) (:seq act)]) "the drain's card offers it")
            (is (= {:decision :done} (work/resolve-gate! :brian d :approve-claim (str (:seq act)))))
            (is (= n (:design (drain/claim-approval (assoc (ws/read-ws :brian d) :project :brian)))))))))
    (testing "from the person's own session, as before"
      (is (= "" (why (claim "ws-1" 3) {"HOME" "/h"}))))))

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
        (is (re-find #"(?s)in the command itself.*nido workstream:pr:land" (why env))
            "and, under a grant, how it lands")
        (doseq [cmd ["sh -c 'R=\"o/r/pulls/1/merge -X PUT\"; gh api repos/$R'"
                     (str "for R in " (str/join " " (map #(str "'o/r pr view " % "'") (range 64)))
                          " 'o/r pr merge 1'; do gh -R $R; done")
                     (str "for R in " (str/join " " (for [a "abcdefghi" b "abcdefghi"] (str "o/" a b)))
                          " 'o/r/pulls/7/merge -X PUT'; do gh api repos/$R; done")]]
          (is (re-find #"nido workstream:pr:land" (or (gate/refusal (bash cmd *wt*) env) ""))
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
                 "bb nido:workstream:tell :text go :grants, intent" ; read as :grants by the verb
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
          (testing "it is the command's one landing, written plainly: by no program, prefix or list that may run it elsewhere"
            (doseq [cmd [(str "find /other/unit -execdir " land " \\;") (str "find . -exec " land " \\;") (str "env -vC /other " land)
                         (str "sh -c '" land "'") (str "env -C /other sh -c '" land "'") (str "eval '" land "'") (str "timeout 60 " land) (str "(" land ")")
                         (str "HOME=/other; cd ~/u && " land) (str "HOME=/other " land) (str "cd " *wt* "; " land) (str "cd src && " land)
                         (str "true && " land) (str "if true; then " land "; fi") (str land "; cd /other && " land)
                         (str land "; cd /other && bb nido:workstream:'pr':land") (str land " {:pr,8}") (str land " :pr \"$P\"")
                         "bb --config \"$(cat c)\" nido:workstream:pr:land" "bb --config \"$@\" nido:workstream:pr:land" "bb -e x nido:workstream:pr:land"]]
              (is (re-find #"^Blocked: the person granted this landing" (str (refused cmd))) cmd)))
          (testing "nor by another program of that name, or with what is set for it"
            (doseq [cmd ["/tmp/nido workstream:pr:land" "./nido workstream:pr:land" "bin/nido workstream:pr:land" "PATH=/x nido workstream:pr:land"
                         "nido  workstream:pr:land" "nido workstream:pr:land; cd /other && nido workstream:pr:land"
                         "nido \"workstream:pr:land\"" "/usr/local/bin/../nido workstream:pr:land"]]
              (is (some? (refused cmd)) cmd)))
          (testing "`..` in the cd's directory is read as the shell reads it, not through a link"
            (doseq [d [(fs/path *wt* "a" "b") (fs/path *wt* "other") (fs/path (fs/parent *wt*) "other")]] (fs/create-dirs d))
            (let [l (str (fs/create-sym-link (fs/path *wt* "l") (fs/path *wt* "a" "b")))]
              (is (some? (refused (str "cd " l "/../../other && " land))))
              (fs/create-dirs (fs/path *wt* "a" "x"))
              (fs/create-sym-link (fs/path *wt* "x") (fs/path (fs/parent *wt*) "other"))
              (is (some? (refused (str "cd " l "/../x && " land))) "where the shell goes, not where the link's own parent is")
              (is (nil? (refused (str "cd " *wt* "/a/.. && " land))))))
          (testing "a word after a redirection is the landing's own, and is not passed over"
            (doseq [after [" :pr #8" " #:pr 8" " > out.log :pr 8" " 2>&1 :pr o/other#7" " :pr 7&>/tmp/l :pr 8" " >/tmp/l 2>&1 :ws-id ws-2" " <<<x :pr 8" " :pr 7>/tmp/l"]]
              (is (re-find #"^Blocked: the person granted this landing" (str (refused (str land after)))) after))
            (is (nil? (refused (str land " :pr 7 >/tmp/l 2>&1")))))
          (testing "as nido's own words write it"
            (doseq [cmd [(str domain/nido-cli " workstream:pr:land") (str domain/nido-cli " workstream:pr:land :pr \"o/r#7\" 2>&1")
                         "nido nido:workstream:pr:land :pr 7"
                         "bb --config \"${NIDO_HOME:-$HOME/.nido}/core/current/bb.edn\" nido:workstream:pr:land :pr 7"
                         "bb --config ~/Code/nido/bb.edn nido:workstream:pr:land :pr 7"
                         "bb nido:workstream:pr:land" (str land " :project brian :ws-id ws-1")]]
              (is (nil? (refused cmd)) cmd)))
          (testing "what is refused under a grant says how the grant lands"
            (doseq [cmd ["T=nido:landx; bb ${T%x}" "python3 -c 'run(\"gh pr merge 7\")'" "gh pr merge 7"]]
              (is (re-find #"`nido workstream:pr:land`" (str (refused cmd))) cmd))))))))

(defn- admitted-landings
  "Landings the gate admits under a grant, run in the working copy `wt` with their output kept in `log`."
  [wt log]
  [(str "cd " wt " && NIDO_HOME='/m/h' NIDO_MACHINE=/m bb --config '/n/bb.edn' nido:workstream:pr:land :pr \"o/r#7\" > " log " 2>&1; echo \"EXIT=$?\" >> " log "; tail -3 " log)
   (str "cd '" wt "' && " domain/nido-cli " workstream:pr:land :pr 7 :ws-id ws-1 2>&1 | tee " log " | tail -40; echo rc=$?")])

(deftest a-landing-line-holds-no-character-but-its-own
  (let [read-as #(#'gate/plain-landing % "/w")
        own     (set "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/._-:=~#'\" >&|;$?{}")
        others  (remove own (concat (map char (range 0 256)) [\u2003 \u2028 \u200b \uff0f]))]
    (with-redefs [clutch/child-env (constantly {"NIDO_HOME" "/m/h" "NIDO_MACHINE" "/m"})]
      (doseq [line (admitted-landings "/w" "/tmp/l")]
        (is (some? (read-as line)) line)
        (is (= [] (for [i (range (inc (count line))) c others
                        :when (read-as (str (subs line 0 i) c (subs line i)))]
                    [i c]))
            "wherever it stands, a word's middle included")))))

(deftest a-shell-runs-an-admitted-line-as-the-gate-reads-it
  ;; One character of the line's own, put in at any place: where the gate still admits the line, a
  ;; real shell must land once, from the directory and with the arguments the gate read.
  (fs/with-temp-dir [d {}]
    (let [d       (str (fs/real-path d))
          wt      (str (fs/create-dirs (fs/path d "wt")))
          runs    (str (fs/path d "runs"))
          bb      (str (fs/path (fs/create-dirs (fs/path d "bin")) "bb"))
          env     {"NIDO_HOME" "/m/h" "NIDO_MACHINE" "/m"}
          nido    (str (fs/path d "bin" "nido"))
          ;; the nido command takes the verb with or without its nido:
          dropped (fn [args] (let [[v & more] (if (= "--config" (first args)) (drop 2 args) args)]
                               (into [(str "nido:" (str/replace-first (str v) #"^nido:" ""))] more)))]
      (spit bb (str "#!/bin/sh\n{ printf '%s\\n' \"$PWD\" \"$NIDO_HOME\" \"$NIDO_MACHINE\" \"$@\"; echo .; } >> \"$RUN\"\n"))
      (fs/copy bb nido)
      (doseq [f [bb nido]] (fs/set-posix-file-permissions f "rwxr-xr-x"))
      (fs/create-dirs runs)
      (with-redefs [clutch/child-env (constantly env)]
        (let [lines  (vec (distinct (for [line (admitted-landings wt (str d "/log")), i (range (inc (count line)))
                                          ;; not inside the temp directory's own path, which is long
                                          :let [at (str/last-index-of line d i)]
                                          :when (or (nil? at) (= i at) (<= (+ at (count d)) i))
                                          c "a7/._-:=~#'\" >&|;$?{}"
                                          :let [l (str (subs line 0 i) c (subs line i))]
                                          :when (#'gate/plain-landing l wt)]
                                      l)))
              landed (fn [shell]
                       (let [script (str (fs/path d "script"))]
                         ;; a changed word may name a place outside `d`: nothing is written there
                         (spit script (str/join (map-indexed (fn [i l] (str "(cd " wt "; RUN=" runs "/" i "; export RUN; eval " "'" (str/replace l "'" "'\\''") "'" ") </dev/null >/dev/null 2>&1\n")) lines)))
                         (doseq [f (fs/list-dir runs)] (fs/delete f))
                         (p/sh {:extra-env (assoc env "PATH" (str (fs/parent bb) ":/usr/bin:/bin") "HOME" d) :dir wt} shell script)
                         (vec (for [i (range (count lines))]
                                (let [f (fs/path runs (str i))] (when (fs/exists? f) (str/split-lines (slurp (str f)))))))))]
          (is (< 100 (count lines)))
          (doseq [shell ["bash" "zsh"] :when (fs/which shell)
                  :let [all (landed shell)]]
            (is (< 50 (count (remove nil? all))) (str shell " landed most of them"))
            (doseq [[l ran] (map vector lines all) :when ran]
              (let [{:keys [dir args]} (#'gate/plain-landing l wt)]
                (is (= (concat [(str (fs/normalize dir)) "/m/h" "/m" "nido:workstream:pr:land"] args ["."])
                       (concat [(str (fs/normalize (first ran)))] (take 2 (rest ran)) (dropped (drop 3 ran))))
                    (str shell ": " l))))))))))

(deftest every-landing-nido-hands-out-is-one-its-gate-admits
  (doseq [clutch [{"NIDO_HOME" "/m/homes/mothership" "NIDO_MACHINE" "/m"} {"NIDO_HOME" "/m/homes/brian" "NIDO_MACHINE" "/m"} {"NIDO_HOME" "/h/.nido"}]]
    (with-redefs [clutch/child-env (fn [& _] clutch)]
      (fake-core/with-fake-core
        (fn [c]
          (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                            {:command :give-grant :grant :merge :by "person"}])
          (let [refused #(gate/refusal (bash % *wt*) {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"})
                named   (fn [text] (filter #(re-find #"(?:^|&& )nido " %) (map second (re-seq #"`([^`]*workstream:pr:land[^`]*)`" text))))
                held    {:units  {}
                         :ledger [{:seq 1 :kind :activated} {:seq 2 :kind :design} {:seq 3 :kind :design-cleared} {:seq 4 :kind :review}]
                         :grants {:merge {:by "person" :occurrence 1}}}
                owed    {:project :nido :ws-id "ws-1" :mode :working-copy}
                briefs  (for [[heard at stage] [[[] :release-candidate :land] [[{:kind :landing-granted :by "person"}] :release-candidate :land] [[] :landing-refused :clear-refusal]]]
                          (buffer/brief "nido/ws-1" held heard
                                        (assoc owed :at at :stage stage :refusal {:words "main moved" :in-a-row 1 :row [{:words "main moved"}]})))
                skills  (for [f (fs/glob ".claude/skills" "*/SKILL.md"), l (str/split-lines (slurp (str f)))
                              :when (re-find #"^\s*(?:cd .*)?nido workstream:pr:land" l)]
                          (str/replace l "<owner/repo>#<top-pr-number>" "o/r#7"))
                told    (named (str (refused (str "true; " land))))]
            (with-redefs [ws/read-ws (constantly {:id "ws-1" :external-refs [{:adapter :github :id "o/r#7"}]})]
              (doseq [[from cmds] {"a brief" (mapcat named briefs) "a skill" skills "the gate's own refusal" told
                                   "a briefing's way of writing a command" [(#'launcher/nido-task "nido:workstream:pr:land")
                                                                            (#'agent-guidance/nido-task "nido:workstream:pr:land")]}]
                (is (seq cmds) from)
                (doseq [cmd cmds] (is (nil? (refused cmd)) (str from ": " cmd))))
              (is (every? #(seq (named %)) briefs) "each brief that directs a landing says how")
              (doseq [sets ["NIDO_HOME=/m/homes/other" "NIDO_MACHINE=/other" "HOME=/m" "NIDO_HOME=\"$H\"" (str "NIDO_HOME=" (get clutch "NIDO_HOME") " PATH=/x")]]
                (is (some? (refused (str sets " " land))) sets)))))))))

(deftest each-form-the-claims-list-is-refused-as-a-command-of-its-own
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                        {:command :give-grant :grant :merge :by "person"}])
      (let [forms {"raw-merge-never-granted"
                   ["gh pr merge 7" "gh pr merge --squash --auto 7" "gh -R o/r pr merge 7" "gh pr merge -R o/r 7" "gh pr merge"
                    "gh api -X PUT repos/o/r/pulls/7/merge" "gh api --method PUT /repos/o/r/pulls/7/merge -f merge_method=squash"
                    "gh api graphql -f query='mutation{mergePullRequest(input:{pullRequestId:\"x\"}){clientMutationId}}'"
                    "gh api graphql -f query='mutation{enqueuePullRequest(input:{pullRequestId:\"x\"}){clientMutationId}}'"
                    "gh api graphql -f query='mutation{enablePullRequestAutoMerge(input:{pullRequestId:\"x\"}){clientMutationId}}'"]
                   "a-drains-claim-is-approved-by-the-persons-answer"
                   ["nido drain:claim :project brian :drain ws-1 :design 3"
                    "bb nido:drain:claim :project brian :drain ws-1 :design 3" "bb --config /n/bb.edn nido:drain:claim :design 3"]
                   "a-written-start-of-a-review-apply-is-refused"
                   (for [bb ["bb nido:" "bb --config /n/bb.edn nido:" "nido "] verb ["trigger:fire" "trigger:held:fire"]
                         args [":project brian review-queue-apply" "review-queue-apply :id x" ":project brian \"$T\""]]
                     (str bb verb " " args))}
            env   {"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"}]
        (doseq [[claim cmds] forms, cmd cmds
                as [identity #(str "cd " *wt* " && " %) #(str "echo a; " %) #(str "true && " %) #(str "echo a\n" %)
                    #(str % "; echo b") #(str % " && echo b") #(str % "\necho b")]]
          (is (re-find #"^Blocked: " (str (gate/refusal (bash (as cmd) *wt*) env))) (str claim ": " (as cmd))))
        (testing "a merge's refusal names the verb the grant lands by, whatever else the command does"
          (doseq [cmd   (forms "raw-merge-never-granted")
                  other ["echo a" "bb nido:workstream:close :ws-id ws-1" "bb nido:drain:claim :design 3"
                         "bb nido:workstream:entry:add :ws-id ws-2 :kind intent :file /tmp/i.edn"
                         "bb nido:land" "bb \"$T\"" "python3 -c 'run(\"bb nido:activate\")'" land]
                  sep   ["; " " && " "\n"]
                  whole [(str other sep cmd) (str cmd sep other)]
                  turn  [env (dissoc env "NIDO_CORE_UNIT")]]
            (is (re-find #"^Blocked: (?s:.*)nido workstream:pr:land" (str (gate/refusal (bash whole *wt*) turn)))
                whole)))))))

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
                       "python3 -c 'run(\"nido nido:land\")'"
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
(deftest a-review-queue-plan-is-applied-from-no-turns-command
  ;; the person decided (2026-12-25): agents do not start the clean-up of the Review tickets
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd *wt*}
                                        {:command :give-grant :grant :merge :by "person"}])
      (doseq [env [{"NIDO_CORE_WS" "brian/ws-1" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WS" "brian/ws-1"}
                   {"NIDO_CORE_WORK" "work:brian/run-1"} {"NIDO_CORE_WS" (client/operator-key)}]
              :let [why #(gate/refusal (bash % *wt*) env)]]
        (doseq [cmd ["bb nido:trigger:fire :project brian review-queue-apply :plan-run r1 :id a"
                     "nido trigger:fire review-queue-apply :project brian :plan-run r1"
                     "bb --config /n/bb.edn nido:trigger:held:fire :project brian review-queue-apply :identity i"
                     "T=review-queue-apply; bb nido:trigger:fire :project brian $T :plan-run r1"
                     "for T in triage-new review-queue-apply; do bb nido:trigger:fire :project brian $T; done"
                     "bash -c 'bb nido:trigger:fire :project brian review-queue-apply'"
                     "bb nido:trigger:fire :project brian \"$T\" :plan-run r1"]]
          (is (re-find #"Operations page under Review queue" (str (why cmd))) (pr-str env cmd)))
        (is (re-find #"hands a program a text that names nido:trigger:fire of review-queue-apply"
                     (str (why "python3 -c 'run([\"bb\", \"nido:trigger:fire\", \":project\", \"brian\", \"review-queue-apply\"])'"))))
        (doseq [cmd ["bb nido:trigger:fire :project brian review-queue :id x" "bb nido:trigger:fire :project brian triage-new :title \"$T\""
                     "bb nido:trigger:list :project brian" "bb nido:trigger:held"
                     "python3 -c 'run(\"bb nido:trigger:fire :project brian triage-new\")'"
                     "echo review-queue-apply-24b3c2bc > by" "echo 'bb nido:trigger:fire review-queue-apply'"]]
          (is (nil? (why cmd)) (pr-str env cmd))))
      (is (nil? (gate/refusal (bash "bb nido:trigger:fire :project brian review-queue-apply :plan-run r1" *wt*) {}))
          "the person's own shell starts it"))))

