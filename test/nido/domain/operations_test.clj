(ns nido.domain.operations-test
  "The core held to its declared operations: verdict generates operations from
   `nido.domain.operations` alone — inputs from their value shapes, references drawn from the
   workstream as it stands — enacts each as the core's command, and checks four things of every
   step: the core admits it exactly when its `requires` holds, its `ensures` holds after, every
   declared invariant holds and agrees with `nido.core.domain/violations`, and the state is the
   fold of its events."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.domain.operations :as ops]
            [nido.domain.projection :as p]
            [nido.domain.vocabulary :as v]
            [verdict.check :as check]
            [verdict.coverage :as cov]
            [verdict.generate :as gen]
            [verdict.operation :as op]))

(def adapter
  {:init (fn [] d/empty-state)
   :step (fn [state command]
           (let [[s es refused] (d/step state command)]
             {:state s :admitted? (nil? refused) :refusal refused :events es}))
   :project p/world
   :enact (fn [o input state] (p/command o input state))
   :consistent? (fn [state events] (= state (d/fold events)))
   :violations (fn [state] (set (map :violation (d/violations state))))})

(def weights
  "How many times more often than the rest an operation is drawn. Drawn uniformly, a unit's job
   is rare: its unit must be open, released, settled, free of asks and its session up, and the
   other forty-odd operations each undo one of those, so a run reaches a unit's call and its
   resumption in about 2 of 400 cases. Drawn by these weights it reaches it in over 30."
  {:job/start-in-unit 6 :session/came-up 3 :unit/settle-unknown 3 :unit/release 2
   :job/asked 3 :job/answer-call 3 :job/return-call 2 :job/resume 4 :job/ended 3
   :operator-ask/raise 2 :operator-ask/answer 3})

(def spec
  (let [s (check/spec {:vocab ops/operations-vocabulary
                       :operations ops/operations
                       :invariants ops/invariants
                       :adapter adapter})]
    ;; verdict draws uniformly from the spec's :operations and checks against the operations it
    ;; was built from (by name), so an operation repeated in the list is drawn that much more
    ;; often and checked the same. verdict has no weight of its own yet.
    (assoc s :operations (vec (mapcat #(repeat (weights (:operation/name %) 1) %) ops/operations)))))

(deftest the-declarations-are-well-formed
  (is (= [] (op/problems ops/operations-vocabulary ops/operations ops/invariants))))

(deftest the-declarations-name-what-the-core-names
  (testing "every invariant names one of the core's violations, and every violation has one"
    (is (= #{:ask-without-asked-job :status-disagrees-with-machine :unit-has-two-active-jobs
             :conductor-has-two-running-jobs :open-ask-binds-resolved-call :open-ask-binds-nothing
             :unit-job-outside-its-session :call-bound-twice :held-unit-has-active-job
             :landed-before-predecessor :closed-with-open-unit :ask-concerns-a-running-unit
             :heard-twice :closed-with-open-watch :too-many-watches :two-readiness-watches
             :watch-lapse-out-of-bounds :main-moved-twice}
           (set (map :invariant/system ops/invariants)))))
  (testing "the policy numbers a condition writes as literals are the core's"
    (is (= 8 d/max-watches))
    (is (= 604800000 d/max-lapse-ms)))
  (testing "every command the core decides is declared or left out by name"
    (let [declared (set (map (comp :command :operation/enacts) ops/operations))
          declared (cond-> declared (declared :record-rebase) (conj :record-rebase-failed))
          left (set (mapcat :commands (vals ops/left-out)))]
      (is (= (disj (set (keys (methods d/decide))) :default)
             (into declared left))))))

(def known-findings
  "Failures the property finds in the core that are not fixed yet, by verdict's signature, each
   with the shrunk trace that shows it. Both are the core breaking its OWN invariant (its
   `violations` agree), not a declaration out of step with it. A failure outside this map fails
   the run; a finding here that no longer occurs is reported, so it is removed once fixed.

   - :job/runs-in-its-units-session (`:unit-job-outside-its-session`): a unit's job asks, its
     session is lost (`:record-session-lost` refuses only a RUNNING job), the ask is answered and
     `:resume-job` resumes the job into a session that is not up — `:resume-job` checks the unit
     is released, free of asks and settled, but not that its session is ready, as `:start-job`
     does. Shrunk: open-unit, provision :up done, start-job, record-outcome :asked,
     record-session-lost, raise-operator-ask, answer-operator-ask, resume-job.
   - :project/main-moved-heard-once (`:main-moved-twice`): main moves, a conductor job hears the
     :main-moved item, main moves again (a new item, the heard one being out of the inbox), and the
     conductor job fails or is cancelled: `evolve :job-ended` merges what it heard back into the
     inbox beside the newer item, so the conductor is told of the old main too. `:job-exhausted`
     merges back the same way. Shrunk: open-unit p2, note-main-moved c1, start-job (conductor,
     hears it), note-main-moved c3, record-outcome :cancelled."
  {{:kind :invariant :invariant :job/runs-in-its-units-session}
   "resume-job does not require the unit's session ready"
   {:kind :invariant :invariant :project/main-moved-heard-once}
   "a failed conductor job puts a stale :main-moved back beside a newer one"})

(def cases
  "How many generated workstreams this suite's run checks, under babashka on every `bb nido:test`;
   `nido.domain.operations-jvm-test` checks many more on the JVM."
  150)

(defn unknown-failures
  "The failures of verdict run `result` that `known-findings` does not name."
  [result]
  (remove #(contains? known-findings (check/signature (:failure %))) (:failures result)))

(defn- run [seed] (check/run spec {:cases cases :seed seed}))

(deftest the-core-keeps-its-declared-operations
  (let [{:keys [failures coverage]} (run 1)
        counts (vals (:operations coverage))
        admitted (reduce + (map #(:admitted % 0) counts))
        steps (+ admitted (reduce + (map #(:refused % 0) counts)))
        sig #(check/signature (:failure %))
        unknown (unknown-failures {:failures failures})]
    (is (empty? unknown) (pr-str (mapv #(select-keys % [:failure :shrunk]) unknown)))
    (doseq [k (keys known-findings) :when (not-any? #(= k (sig %)) failures)]
      (println "known finding no longer found — remove it from known-findings:" k))
    (testing "most generated operations are admitted, so a case goes somewhere"
      (is (< 0.8 (/ admitted steps)) (str admitted " of " steps " admitted")))))

(defn- resumed-and-completed?
  "Whether `trace` ends with a job completed on its second Attempt or later: asked, answered,
   resumed and completed."
  [trace]
  (some #(and (= :completed (:status %)) (<= 2 (:attempt %)))
        (vals (:jobs (:state (check/replay spec trace))))))

(deftest generated-workstreams-reach-every-operation
  ;; The property is only as good as what it reaches: every operation admitted and, where its
  ;; `requires` can refuse it, refused; every invariant checked; asks answered that resume and
  ;; complete. A fixed seed keeps this deterministic.
  (let [{:keys [coverage]} (check/run spec {:cases cases :seed 42})
        missing (cov/missing coverage ops/operations-vocabulary ops/operations ops/invariants)
        traces (for [i (range 400)] (:trace (check/run-case spec (gen/engine (+ 42 i)) {})))
        n (count (filter resumed-and-completed? traces))]
    (is (empty? (:never-admitted missing)) (pr-str missing))
    (is (empty? (:invariants-never-checked missing)) (pr-str missing))
    (is (<= 20 n) (str n " of 400 generated workstreams reached an answered call that resumed and completed"))))
