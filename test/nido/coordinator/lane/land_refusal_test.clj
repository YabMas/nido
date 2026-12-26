(ns nido.coordinator.lane.land-refusal-test
  "Once the person presses Land, the landing is nido's to finish. A refused landing is recorded, takes
   the workstream off release candidate, and is cleared by a unit that rebases and lands again under
   the person's standing Land — back to the person only at the third refusal in a row, with Try again
   or Send back, never Land again."
  (:require
   [nido.test.old-records :as old-records]
   [nido.test.sessions :as sessions]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.lane.github-merge :as github-merge]
   [nido.coordinator.lane.pipeline :as p]
   [nido.coordinator.record.sent-back-test :as fixture]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.reading.pipeline :as reading]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.core.buffer :as buffer]
   [nido.core.domain :as d]
   [nido.core.policy :as policy]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.review.cwd :as rcwd]
   [tasks.nido-owed :as owed]
   [tasks.nido-workstream :as task]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root  (constantly (str tmp))
                    project/landing (constantly :push-main)]
        (cstate/ensure-dirs!)
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def eight-files
  "ws-20261202-851db1's refusal, as bb nido:land reported it."
  (str "land REFUSED · the copy conflicts with origin's main over 8 files\n"
       "How to clear it:\n"
       "jj rebase -b @ -d main@origin in the worktree, resolve the conflicts, then run it again"))

(defn- refuse! [id words]
  (ws/append-landing-refused! :brian id {:format :landing :step :refused :words words}))

(defn- renew! [id]
  (ws/append-entry! :brian id {:kind :landing} (pr-str {:format :landing :step :renewed})))

;; ── the position ─────────────────────────────────────────────────────────────

(deftest a-refused-candidate-leaves-release
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (is (= :release-candidate (:at (p/of :brian id))))
        (refuse! id eight-files)
        (let [pos (p/of :brian id)]
          (is (= :landing-refused (:at pos)))
          (is (= {:stage :clear-refusal :mode :working-copy} (:next pos)))
          (is (= eight-files (get-in pos [:refusal :words])) "the words it was refused in")
          (is (= 1 (get-in pos [:refusal :in-a-row])))
          (is (= (get-in pos [:refusal :seq]) (:placed-by pos)) "placed by the refusal"))))))

(deftest the-third-refusal-in-a-row-is-the-persons
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (refuse! id "one")
        (refuse! id "two")
        (is (= :clear-refusal (get-in (p/of :brian id) [:next :stage])) "two in a row: nido clears it")
        (refuse! id "three")
        (let [pos (p/of :brian id)]
          (is (= {:stage :answer-refusal :mode :human} (:next pos)))
          (is (= ["one" "two" "three"] (mapv :words (get-in pos [:refusal :row]))))
          (is (= {:stage :answer-refusal :seq (get-in pos [:refusal :seq])} (:owes pos))))
        (testing "Try again starts the row again, and the refusal still places it"
          (renew! id)
          (let [pos (p/of :brian id)]
            (is (= :landing-refused (:at pos)))
            (is (= 0 (get-in pos [:refusal :in-a-row])))
            (is (= :clear-refusal (get-in pos [:next :stage])))))
        (testing "the refusals after Try again count again"
          (refuse! id "four") (refuse! id "five") (refuse! id "six")
          (is (= :answer-refusal (get-in (p/of :brian id) [:next :stage]))))))))

(deftest a-refusal-outside-the-current-landing-places-nothing
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (refuse! id eight-files)
        (is (= :landing-refused (:at (p/of :brian id))))
        (testing "a send-back from the refused landing restarts the trail and spends the grant"
          (let [r (task/send-back* {:project "brian" :ws-id id :words "rework the totals"})]
            (is (= :landing-refused (:from r)) (pr-str r)))
          (let [pos (p/of :brian id)]
            (is (not= :landing-refused (:at pos)) "the refusal before it is history")
            (is (= :implement (get-in pos [:next :stage])))))))))

(deftest the-current-landing-is-read-off-the-ledger
  (let [refusal #'p/landing-refusal
        rows    (fn [& kinds] (vec (map-indexed (fn [i k] {:seq (inc i) :kind k}) kinds)))]
    (testing "a :submitted after the refusal unseats it"
      (is (nil? (refusal (rows :review :landing :landing)
                         [{:seq 2 :format :landing :step :refused :words "w"} {:seq 3 :format :landing :step :submitted :pr "o/r#1" :via :auto}]
                         []))))
    (testing "a refusal before the newest :merged is history"
      (is (nil? (refusal (rows :review :landing :merged)
                         [{:seq 2 :format :landing :step :refused :words "w"}] []))))
    (testing "an unspent ledger grant newer than the refusal unseats it"
      (is (nil? (refusal (rows :review :landing :grant) [{:seq 2 :format :landing :step :refused :words "w"}] [3]))))
    (testing "an ejection of the PR the current landing submitted places it, quoted in one reading"
      (let [r (refusal (rows :review :landing :landing)
                       [{:seq 2 :format :landing :step :submitted :pr "o/r#1" :via :queue}
                        {:seq 3 :format :landing :step :ejected :pr "o/r#1" :event-id "e" :event-at "t" :reason "CI failed"}]
                       [])]
        (is (= 3 (:seq r)))
        (is (= "The merge queue removed o/r#1 without merging it. GitHub's reason: CI failed" (:words r)))))
    (testing "an ejection of a PR no submission of the current landing names is history"
      (is (nil? (refusal (rows :review :landing :merged :landing :landing)
                         [{:seq 2 :format :landing :step :submitted :pr "o/r#1" :via :queue}
                          {:seq 4 :format :landing :step :submitted :pr "o/r#2" :via :queue}
                          {:seq 5 :format :landing :step :ejected :pr "o/r#1" :event-id "e" :event-at "t"}]
                         []))))
    (testing "a :submitted between refusals does not start the row again"
      (is (= 2 (:in-a-row (refusal (rows :review :landing :landing :landing)
                                   [{:seq 2 :format :landing :step :refused :words "a"}
                                    {:seq 3 :format :landing :step :submitted :pr "o/r#1" :via :auto}
                                    {:seq 4 :format :landing :step :refused :words "b"}]
                                   [])))))))

;; ── what the conductor is told ──────────────────────────────────────────────

(defn- grant! [id] (wcore/act! :brian id {:command :give-grant :grant :merge :by "person"}))

(defn- brief-of
  "The conductor brief workstream `id` gets now: the core's state and what `bb nido:owed` answers."
  [id]
  (buffer/brief (str "brian/" id) (wcore/state :brian id) []
                (assoc (owed/owed :brian id) :project :brian :ws-id id)))

(deftest the-conductor-is-told-the-refusal-and-directs-it-cleared
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (ws/activate! :brian id nil)
        (grant! id)
        (refuse! id eight-files)
        (let [b (brief-of id)]
          (testing "the refusal's words, verbatim"
            (is (re-find #"land REFUSED · the copy conflicts with origin's main over 8 files" b))
            (is (re-find #"jj rebase -b @ -d main@origin in the worktree, resolve the conflicts, then run it again" b)))
          (testing "never a candidate, never owed nothing"
            (is (not (re-find #"Owed: nothing" b)))
            (is (not (re-find #"the workstream is a release candidate, and the person lands it" b))))
          (testing "a unit rebases, re-checks and lands again, without asking the person"
            (is (re-find #"Owed now: clear the refused landing" b))
            (is (re-find #"without asking the person, the unit whose working copy holds the change" b))
            (is (re-find #"main@origin" b))
            (is (re-find #"`bb nido:test` and `bb nido:land:check`" b))
            (is (re-find #"nido:workstream:pr:land` again" b))
            (is (re-find #"only when it can name, by id, the intent's done-when condition or the design claim" b))))
        (testing "at the third refusal in a row the move is the person's, and no unit is directed"
          (refuse! id "two") (refuse! id "three")
          (let [b (brief-of id)]
            (is (re-find #"Owed: the person — at landing-refused" b))
            (is (re-find #"refused 3 times in a row" b))
            (is (re-find #"Direct no unit" b))
            (is (not (re-find #"Owed now: clear the refused landing" b)))))))))

(deftest with-no-land-held-a-refusal-is-the-persons
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (ws/activate! :brian id nil)
        (refuse! id eight-files)
        (let [b (brief-of id)]
          (is (re-find #"no Land of the person's is held" b))
          (is (re-find #"Direct no unit" b))
          (is (re-find #"land REFUSED · the copy conflicts" b)))))))

(deftest a-refusal-on-a-workstream-the-recipe-is-not-running-on-is-told-all-the-same
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id eight-files)
        (is (#'buffer/owed-wanted? (wcore/state :brian id)) "what is owed is read for it")
        (let [b (brief-of id)]
          (is (re-find #"Recipe: not running" b))
          (is (re-find #"land REFUSED · the copy conflicts with origin's main over 8 files" b))
          (is (re-find #"Owed now: clear the refused landing" b)))))))

(deftest a-refusal-waits-on-a-reopened-design
  ;; A :pr-opened recorded with no design cleared can be refused at the landing's gate: the
  ;; recipe runs and holds the code. The refusal is told, and worked only once the design clears.
  (let [state {:ledger [{:seq 1 :kind :activated} {:seq 2 :kind :pr-opened} {:seq 3 :kind :landing}]
               :grants {:merge {:by "person" :occurrence 1}}}
        owed  {:at :landing-refused :stage :clear-refusal :mode :working-copy
               :refusal {:seq 3 :words "land:check REFUSED · no-design" :in-a-row 1
                         :row [{:seq 3 :words "land:check REFUSED · no-design"}]}}
        b     (buffer/brief "brian/ws-x" state [{:kind :landing-granted}] owed)]
    (is (some? (d/code-held state)) "the recipe holds the code")
    (is (#'buffer/owed-wanted? state))
    (is (re-find #"Recipe: running, and the design is NOT cleared" b))
    (is (re-find #"land:check REFUSED · no-design" b) "the refusal's words")
    (is (re-find #"worked only once the design clears" b))
    (is (not (re-find #"Owed now: clear the refused landing" b)) "no unit is directed to clear it")
    (is (not (re-find #"start_unit_job on the open unit" b)) "nor to land it, whatever the Land")))

;; A Land pressed at the third refusal in a row, made with no grant held, gives the core its
;; grant while the pipeline still owes :answer-refusal. The brief that tells the conductor of that
;; Land must not direct a landing beside the refusal's direction saying to direct no unit.
(deftest a-land-at-a-refusal-the-person-owns-directs-no-unit
  (let [row   [{:seq 3 :words "land REFUSED · conflict"} {:seq 4 :words "land REFUSED · conflict"}
               {:seq 5 :words "land REFUSED · conflict"}]
        state {:ledger [{:seq 1 :kind :activated} {:seq 2 :kind :design} {:seq 3 :kind :design-cleared}
                        {:seq 4 :kind :pr-opened}
                        {:seq 5 :kind :landing} {:seq 6 :kind :landing} {:seq 7 :kind :landing}]
               :grants {:merge {:by "person" :occurrence 1}}}
        owed  {:at :landing-refused :stage :answer-refusal :mode :person
               :refusal {:seq 5 :words "land REFUSED · conflict" :in-a-row 3 :row row}}
        b     (buffer/brief "brian/ws-x" state [{:kind :landing-granted}] owed)]
    (is (re-find #"the person pressed Land" b) "the Land is told")
    (is (re-find #"Direct no unit" b) "the refusal's direction holds")
    (is (not (re-find #"start_unit_job on the open unit" b)) "and no landing is directed beside it"))
  (testing "with no refusal standing, a Land directs the landing"
    (let [b (buffer/brief "brian/ws-x" {:ledger [{:seq 1 :kind :pr-opened}]} [{:kind :landing-granted}] nil)]
      (is (re-find #"start_unit_job on the open unit" b)))))

;; ── what the person sees ────────────────────────────────────────────────────

(defn- row [id] (first (filter #(= id (:ws-id %)) (work/list-workstreams :brian))))
(defn- card [id] (#'work/row-gate :brian (row id)))
(defn- offers [id] (set (map :id (:actions (card id)))))
(defn- notices [id] (set (:notices (wcore/state :brian id))))

(defn- with-board [f]
  (with-tmp (fn [tmp] (with-redefs [reading/activated? (constantly true)] (f tmp)))))

(deftest with-the-land-held-the-row-reads-nido-clearing-the-refusal
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id eight-files)
        (let [r (row id)]
          (is (= :landing-refused (get-in r [:position :at])) "never :land-granted or :release-candidate")
          (is (= eight-files (get-in r [:position :refusal :words])) "the refusal's words, verbatim")
          (is (not (:needs-you r)) "nido clears it: the person is not needed")
          (is (nil? (card id)))
          (is (not (contains? (offers id) :land)) "Land is not offered while their Land is held"))))))

(deftest while-only-the-core-s-rebase-runs-a-refused-landing-is-no-stall
  ;; [person-sees-the-refusal]: the row does not need the person while the core works on it
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)
            act! (fn [& cs] (doseq [c cs] (let [r (wcore/act! :brian id c)] (is (not (:refused r)) (pr-str c r)))))
            now  (System/currentTimeMillis)
            note (fn [commit at] {:command :note-main-moved :project "brian" :commit commit :observed-at at :holding []})]
        (grant! id)
        (refuse! id eight-files)
        (apply act! (note "c0" 1)
               (sessions/expand [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}]))
        (act! {:command :start-job :job "k" :unit nil :hears (vec (keys (:inbox (wcore/state :brian id))))
               :spec {:executor :fake :instructions "i"}})
        (act! {:command :record-outcome :job "k" :attempt 1 :outcome :completed})
        (is (= :system-error (:needs (row id))) "with the core idle it is stalled")
        (act! (note "c1" 2)
              {:command :start-job :job "u rebase 1" :unit "u" :now now
               :spec {:executor d/command-executor :job-type d/core-rebase :argv ["step"] :cwd "/w" :rebase-onto "c1"}})
        (let [r (row id)]
          (is (= :landing-refused (get-in r [:position :at])))
          (is (= {:source :core :activity :working :job "u rebase 1" :unit "u" :rebase? true} (:doing r)))
          (is (not (:needs-you r)))
          (is (not (get-in r [:status :stalled])))
          (is (nil? (card id))))))))

(deftest at-the-third-refusal-the-person-tries-again-or-sends-it-back
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (let [r (row id) c (card id)]
          (is (= :ask (:needs r)) "it needs the person")
          (is (= #{:try-again :send-back} (offers id)) "Try again and Send back — never Land")
          (is (= ["Refused: one" "Refused: two" "Refused: three"]
                 (get-in c [:ask :questions 0 :context]))
              "quoting the words of each refusal in the row"))
        (testing "Try again records the person's :renewed, keeps their Land and wakes the conductor"
          (let [at (get-in (row id) [:position :placed-by])
                r  (work/resolve-gate! :brian id :try-again {:seq at})]
            (is (= :renewed (:decision r)) (pr-str r))
            (let [renewed (last (ws/entries-of :brian id :landing))]
              (is (= :renewed (:step renewed)))
              (is (contains? (:grants (wcore/state :brian id)) :merge) "the grant stands")
              (is (contains? (notices id) (str "landing-renewed/" (:seq renewed))) "a notice keyed by it"))
            (is (not (:needs-you (row id))) "the refusals in a row start again: nido clears it")))
        (testing "a stale Try again is refused"
          (refuse! id "four") (refuse! id "five") (refuse! id "six")
          (is (= :option-stale (:decision (work/resolve-gate! :brian id :try-again {:seq 1})))))
        (testing "Send back passes the person's word to the conductor"
          (is (= :posted (:decision (work/resolve-gate! :brian id :send-back nil))))
          (is (re-find #"Send it back for rework" (:text (last (:chat (wcore/state :brian id)))))))))))

(deftest try-again-starts-no-landing-while-something-is-left-unsettled
  ;; [landing-held-by-the-one-rule]: what was raised is answered first, and the press is not spent
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (let [at (get-in (row id) [:position :placed-by])
              n  (count (ws/entries-of :brian id :landing))]
          (ws/append-entry! :brian id {:kind :findings}
                            (pr-str {:format :findings :round 1 :items [{:id "f1" :summary "off" :severity :tweak}]}))
          (is (= :findings-open (:at (p/of :brian id))))
          (is (not (contains? (offers id) :try-again)) "it is not offered")
          (is (= :core-refused (:decision (work/resolve-gate! :brian id :try-again {:seq at}))))
          (is (= n (count (ws/entries-of :brian id :landing))) "and starts nothing")
          (is (contains? (:grants (wcore/state :brian id)) :merge) "the Land still stands"))))))

(deftest a-try-again-whose-notice-committed-nothing-still-wakes-the-conductor
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (let [at   (get-in (row id) [:position :placed-by])
              act! wcore/act!
              r    (with-redefs [wcore/act! (fn [p w c & more]
                                              (if (= :post-notice (:command c))
                                                {:error :timeout}
                                                (apply act! p w c more)))]
                     (work/resolve-gate! :brian id :try-again {:seq at}))
              n    (:seq (last (ws/entries-of :brian id :landing)))]
          (is (= :core-refused (:decision r)) "the post committed nothing")
          (is (= :renewed (:step (last (ws/entries-of :brian id :landing)))) "the :renewed is recorded")
          (is (not (contains? (notices id) (str "landing-renewed/" n))))
          (testing "the person's Try again pressed again posts the notice of that :renewed"
            (is (= :renewed (:decision (work/resolve-gate! :brian id :try-again {:seq at}))))
            (is (contains? (notices id) (str "landing-renewed/" n)))
            (is (= 1 (count (filter #(= :renewed (:step %)) (ws/entries-of :brian id :landing))))
                "and records no second :renewed")))))))

(deftest the-renewal-wakes-pass-posts-a-try-agains-lost-notice
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (let [n (renew! id)
              k (str "landing-renewed/" (:seq (last (ws/entries-of :brian id :landing))))]
          (is (not (contains? (notices id) k)))
          (work/renewal-wakes! :brian)
          (is (contains? (notices id) k) "the notice keyed by the :renewed is posted")
          (work/renewal-wakes! :brian)
          (is (= 1 (count (filter #{k} (notices id)))) "once")
          n)))))

(deftest a-third-refusal-needs-the-person-whether-or-not-the-recipe-runs
  (with-tmp
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (is (:needs-you (row id)) "it needs the person")
        (is (= #{:try-again :send-back} (offers id)))))))

(deftest a-try-again-read-against-a-moved-ledger-appends-nothing
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (grant! id)
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (let [at    (get-in (row id) [:position :placed-by])
              stale (p/of :brian id)
              of    p/of
              calls (atom 0)]
          ;; Another Try again renewed it, and nido was refused three times more, between this
          ;; click's read and its append.
          (renew! id) (refuse! id "four") (refuse! id "five")
          (let [r (with-redefs [p/of (fn [& args] (if (= 1 (swap! calls inc)) stale (apply of args)))]
                    (work/resolve-gate! :brian id :try-again {:seq at}))]
            (is (= :option-stale (:decision r)) (pr-str r))
            (is (= 1 (count (filter #(= :renewed (:step %)) (ws/entries-of :brian id :landing))))
                "no second :renewed resets the refusals in a row")))))))

(deftest with-no-land-held-the-person-is-offered-land
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (refuse! id eight-files)
        (let [r (row id)]
          (is (= :landing-refused (get-in r [:position :at])))
          (is (= :landing (:needs r)) "a landing the person ran themselves is theirs to land again")
          (is (= #{:land} (offers id)))
          (is (re-find #"refused: land REFUSED" (:note (card id)))))
        (testing "Land grants it, and then the refusal is nido's to clear"
          (is (= :granted (:decision (work/resolve-gate! :brian id :land nil))))
          (is (not (:needs-you (row id))))
          (is (not (contains? (offers id) :land))))))))

(defn- build-again!
  "A build recorded after candidate `id`'s review, so that review no longer passes."
  [id]
  (let [d (last (filter #(= :design (:kind %)) (:entries (ws/read-ws :brian id))))]
    (ws/append-entry! :brian id {:kind :implementation-completed}
                      (pr-str {:format :implementation-completed :summary "again" :artifacts []
                               :design {:seq (:seq d)}}))))

(deftest no-land-is-offered-before-the-review-passes
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (is (= #{:land} (offers id)) "a candidate offers Land")
        (build-again! id)
        (testing "a change built since its review owes the review, and offers no Land"
          (let [r (row id)]
            (is (= :published (get-in r [:position :at])))
            (is (= :review-implementation (get-in r [:position :next :stage])))
            (is (not= :landing (:needs r)))
            (is (not (contains? (offers id) :land)))
            (is (= :review-not-passed (:decision (work/resolve-gate! :brian id :land nil))))
            (is (not (contains? (:grants (wcore/state :brian id)) :merge)))))
        (testing "a landing refused there with no Land held owes the review too"
          (ws/activate! :brian id nil)
          (refuse! id eight-files)
          (is (= :review-implementation (get-in (row id) [:position :next :stage])))
          (is (not (contains? (offers id) :land)))
          (is (= :review-not-passed (:decision (work/resolve-gate! :brian id :land nil))))
          (let [b (brief-of id)]
            (is (re-find #"Owed now: the implementation review — at landing-refused" b))
            (is (re-find #"nido:review:loop" b))
            (is (not (re-find #"nido:workstream:pr:land" b)))))))))

(deftest a-land-already-given-stands-through-a-fix-made-while-landing
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (is (= :granted (:decision (work/resolve-gate! :brian id :land nil))))
        (build-again! id)
        (let [r (row id)]
          (is (= :land-granted (get-in r [:position :at])))
          (is (nil? (get-in r [:position :stage])) "past the spine, as any landing")
          (is (= :working-copy (get-in r [:position :next :mode])) "the seat's, never the person's again"))))))

(deftest a-land-at-the-third-refusal-starts-the-row-again
  ;; Three refusals of landings the person ran themselves: their Land renews the landing as Try
  ;; again does, so the grant meets a row that starts again and a unit clears it.
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)]
        (refuse! id "one") (refuse! id "two") (refuse! id "three")
        (is (= :answer-refusal (get-in (p/of :brian id) [:next :stage])))
        (is (= #{:land} (offers id)) "with no Land held the person is offered Land")
        (is (= :granted (:decision (work/resolve-gate! :brian id :land nil))))
        (is (= :renewed (:step (last (ws/entries-of :brian id :landing)))) "Land recorded the :renewed")
        (let [pos (p/of :brian id)]
          (is (= :landing-refused (:at pos)))
          (is (= 0 (get-in pos [:refusal :in-a-row])) "the refusals in a row start again")
          (is (= :clear-refusal (get-in pos [:next :stage])) "nido clears it, as nido:owed says"))
        (is (not (:needs-you (row id))) "and the row no longer needs the person")))))

(deftest an-ejection-under-the-land-wakes-the-conductor-once
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)
            _    (ws/append-entry! :brian id {:kind :landing}
                                   (pr-str {:format :landing :step :submitted :pr "o/r#5" :via :queue}))
            posted (atom [])
            core {:granted? (fn [p w] (contains? (:grants (wcore/state p w)) :merge))
                  :notice!  (fn [p w k text]
                              (swap! posted conj k)
                              (wcore/act! p w {:command :post-notice :notice k :text text}))}
            step {:repo "o/r" :pr "o/r#5" :number 5 :step "removed" :queue-event "QE_1"
                  :at "2026-12-04T00:00:00Z" :reason "CI failed"}]
        (do
          (testing "no grant held: the ledger alone"
            (github-merge/on-queue-step! :brian step core)
            (is (empty? @posted)))
          (grant! id)
          (testing "under the grant: a notice keyed by GitHub's event id, held once"
            (github-merge/on-queue-step! :brian (assoc step :queue-event "QE_2") core)
            (github-merge/on-queue-step! :brian (assoc step :queue-event "QE_2") core)
            (is (contains? (notices id) "landing-ejected/QE_2"))
            (is (= 1 (count (filter #(= "landing-ejected/QE_2" %) (notices id)))))
            (is (= 1 (count (filter #(= :ejected (:step %)) (filter #(= "QE_2" (:event-id %))
                                                                       (ws/entries-of :brian id :landing))))))))))))

;; ── the refusal that prompted this, replayed ────────────────────────────────

(def ^:private conflicting-files
  ["src/nido/coordinator/work.clj" "src/nido/coordinator/lane/pipeline.clj" "src/nido/core/buffer.clj"
   "src/nido/ui/views.clj" "src/tasks/nido_workstream.clj" "test/nido/coordinator/work_test.clj"
   "canvas/coordinator/work.clj" "canvas/claims/land_status.clj"])

(def ^:private conflict-words
  (str "the change conflicts with origin's main: " (str/join ", " conflicting-files) "\n"
       "jj rebase -b @ -d main@origin in the worktree, resolve the conflicts, then run it again"))

(deftest a-land-refused-on-eight-conflicting-files-is-rebased-and-landed-again
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)
            act  (fn [c] (wcore/act! :brian id c))
            at   #(get-in (wcore/state :brian id) [:queued-landing :step])
            turns #(filter (comp #{:landing-granted} :kind) (vals (:inbox (wcore/state :brian id))))]
        (ws/activate! :brian id nil)
        (with-redefs [project/landing            (constantly :push-main)
                      rcwd/project+ws-from-cwd (fn [_] [:brian id])]
          (act {:command :open-unit :unit "u" :project "brian" :goal "g"})
          (act {:command :record-provision-outcome :unit "u" :attempt "up" :want :up :outcome :done :cwd "/wt/u"})
          (testing "the person presses Land on the release candidate: it is queued, and nobody is told to land it"
            (is (= :release-candidate (get-in (row id) [:position :at])))
            (is (= :granted (:decision (work/resolve-gate! :brian id :land nil))))
            (is (= :waiting (at)))
            (is (empty? (turns)))
            (is (= {:step :waiting :position 1 :of 1}
                   (select-keys (:queued-landing (row id)) [:step :position :of])) "its row says where it stands")
            (is (not (re-find #"nido:workstream:pr:land" (brief-of id)))))
          (testing "its preparation conflicts over eight files: recorded in those words, the Land still held"
            (act {:command :start-job :job "p1" :unit "u" :landing :prepare
                  :spec {:executor :command :argv ["bb"] :cwd "/wt/u" :job-type :landing-prepare}})
            (act {:command :end-landing :unit "u" :job "p1"
                  :outcome {:outcome :needs-work :cause :conflict :words conflict-words :ms {:prepare 5}}})
            (act {:command :record-outcome :job "p1" :outcome :completed})
            (let [refused (last (ws/entries-of :brian id :landing))]
              (is (= [:refused :conflict conflict-words] ((juxt :step :cause :words) refused))))
            (is (= :needs-work (at)))
            (is (contains? (:grants (wcore/state :brian id)) :merge)))
          (testing "the next conductor brief directs a unit to rebase, resolve, re-check and land again"
            (let [b (brief-of id)]
              (is (re-find #"Owed now: clear the refused landing" b))
              (is (re-find #"rebase onto main@origin" b))
              (is (re-find #"resolve the conflicts" b))
              (is (re-find #"`bb nido:test` and `bb nido:land:check`" b))
              (is (re-find #"nido:workstream:pr:land` again" b))
              (is (re-find #"the change conflicts with origin's main: src/nido/coordinator/work\.clj" b)
                  "quoting the refusal's words")
              (is (not (re-find #"(?i)ready to land" b)))
              (is (not (re-find #"Owed: nothing" b)))))
          (testing "the board neither reads it ready nor offers Land"
            (let [r (row id)]
              (is (= :landing-refused (get-in r [:position :at])))
              (is (not (contains? (offers id) :land)))
              (is (not (:needs-you r)))))
          (testing "the unit's landing verb queues it again, and the direction is gone"
            (is (= :queued (:via (binding [*out* (java.io.StringWriter.)] (task/pr-land* {})))))
            (is (= :waiting (at)))
            (is (not (re-find #"Owed now: clear the refused landing" (brief-of id))))))))))

(deftest a-position-counts-the-whole-queue
  (let [q      (fn [place] {:queued-landing {:unit "u" :place place :step :waiting :interrupted 0}})
        held   (atom {"brian" {"brian/ws-b" (q 7) "brian/ws-x" {}} "fukan" {"fukan/ws-f" (q 3)}})
        placed #((juxt :position :of) (#'work/in-queue :brian "ws-b" (:queued-landing (q 7))))]
    (with-redefs [project/list-projects (constantly {"fukan" {}})
                  nido.core.replica/project (fn [p _] {:states (get @held (name p))})]
      (is (= [2 2] (placed)) "another project's earlier Land stands before it")
      (swap! held update "fukan" dissoc "fukan/ws-f")
      (is (= [1 1] (placed)) "and it moves up as that one leaves")
      (with-redefs [nido.core.replica/project (fn [_ _] (throw (ex-info "down" {:core :unreachable})))]
        (is (= [nil nil] (placed)) "a core that cannot say gives no position")))))

(deftest a-try-again-at-a-change-the-queue-left-needing-work-tells-the-conductor
  (with-board
    (fn [_]
      (let [[id] (fixture/candidate!)
            act  (fn [c] (wcore/act! :brian id c))]
        (ws/activate! :brian id nil)
        (act {:command :open-unit :unit "u" :project "brian" :goal "g"})
        (act {:command :record-provision-outcome :unit "u" :attempt "up" :want :up :outcome :done :cwd "/wt/u"})
        (work/resolve-gate! :brian id :land nil)
        (doseq [n [1 2 3]]
          (when (> n 1) (act {:command :queue-landing :unit "u"}))
          (act {:command :start-job :job (str "p" n) :unit "u" :landing :prepare
                :spec {:executor :command :argv ["bb"] :cwd "/wt/u" :job-type :landing-prepare}})
          (act {:command :end-landing :unit "u" :job (str "p" n)
                :outcome {:outcome :needs-work :cause :tests-red :words (str "red " n) :ms {}}})
          (act {:command :record-outcome :job (str "p" n) :outcome :completed}))
        (is (= #{:try-again :send-back} (offers id)) "the third in a row is the person's")
        (testing "a Land pressed while one is held is refused, and renews and queues nothing"
          (is (not= :granted (:decision (work/resolve-gate! :brian id :land nil))))
          (is (= :needs-work (get-in (wcore/state :brian id) [:queued-landing :step])))
          (is (not-any? #(= :renewed (:step %)) (ws/entries-of :brian id :landing))))
        (is (= :renewed (:decision (work/resolve-gate! :brian id :try-again
                                                       {:seq (get-in (row id) [:position :placed-by])}))))
        (testing "one the queue left at :needs-work is the conductor's: the Try again tells it"
          (is (= :needs-work (get-in (wcore/state :brian id) [:queued-landing :step])) "the queue does not take it back by itself")
          (is (seq (filter #(str/starts-with? (str %) "landing-renewed/") (notices id))))
          (is (not-any? #(re-find #"(?i)land again|clear the refusal" (str (:text %)))
                        (filter #(= :notice (:kind %)) (vals (:inbox (wcore/state :brian id)))))
              "and directs nothing itself: a change queued again since is not told to be landed over"))
        (testing "queued again — the conductor's pr:land — the queue moves it on, and the pass tells nobody more"
          (act {:command :queue-landing :unit "u"})
          (is (= :waiting (get-in (wcore/state :brian id) [:queued-landing :step])))
          (let [before (set (notices id))]
            (work/renewal-wakes! :brian)
            (is (= before (set (notices id))))))
        (testing "its landing reads failed only once it is the person's, by the mark of the Land held"
          (doseq [n (range (policy/of [:landing :max-interruptions]))
                  :let [j (str "i" n)]]
            (is (false? (:landing-failed? (first (ws/units :brian id)))))
            (act {:command :start-job :job j :unit "u" :landing :prepare
                  :spec {:executor :command :argv ["bb"] :cwd "/wt/u" :job-type :landing-prepare}})
            ;; this core decides by the wall clock, which waits out no delay here
            (with-redefs [policy/backoff-ms (constantly 0)]
              (act {:command :record-outcome :job j :outcome :failed})))
          (is (= :asks-person (get-in (wcore/state :brian id) [:queued-landing :step])))
          (is (true? (:landing-failed? (first (ws/units :brian id))))))))))
