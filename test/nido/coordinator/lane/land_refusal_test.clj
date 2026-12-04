(ns nido.coordinator.lane.land-refusal-test
  "Once the person presses Land, the landing is nido's to finish. A refused landing is recorded, takes
   the workstream off release candidate, and is cleared by a unit that rebases and lands again under
   the person's standing Land — back to the person only at the third refusal in a row, with Try again
   or Send back, never Land again."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.landing :as landing]
   [nido.coordinator.lane.pipeline :as p]
   [nido.coordinator.record.sent-back-test :as fixture]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work.core :as wcore]
   [nido.core.buffer :as buffer]
   [nido.platform.core :as core]
   [tasks.nido-owed :as owed]
   [tasks.nido-workstream :as task]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root    (constantly (str tmp))
                    landing/names-pr? (constantly false)]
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
