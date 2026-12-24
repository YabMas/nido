(ns nido.domain.model-test
  "The core held to its declared domain. verdict draws actions from `nido.domain.model` alone —
   inputs from their value shapes, references from the workstream as it stands, novel paths
   first — enacts each as the core command it names (`nido.domain.projection`), and checks every
   step: the core admits it exactly when its requirements hold and refuses it for the reason the
   first failing one names, the world it leaves is the declared one, every declared invariant
   holds and agrees with `nido.core.domain/violations`, and the state is the fold of its events.
   Every scenario is replayed the same way."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.domain.model :as model]
            [nido.domain.operator-ask :as operator-ask]
            [nido.domain.projection :as p]
            [verdict.check :as check]
            [verdict.model :as vm]))

(def spec
  (check/spec {:domain model/domain :adapter p/adapter :time model/time-decl}))

(deftest the-declarations-are-well-formed
  (is (= [] (vm/problems (check/index-of spec)))))

(def held-elsewhere
  "The core's violations no declared invariant names, by what holds them instead. (The two a
   multiplicity of `:operator-ask/binds` names are invariants verdict derives from it.)"
  {:heard-twice                  "the projection: an inbox item is one entity, unheard or heard by one turn"
   :status-disagrees-with-machine "left out with the Job machine (`model/left-out` :job-machine)"
   :main-moved-twice             "left out with :note-main-moved (`model/left-out` :main-and-rebase)"})

(deftest the-declarations-name-what-the-core-names
  (let [ix (check/index-of spec)
        invariants (set (keep :system (:invariants ix)))
        multiplicities #{:open-ask-binds-nothing :call-bound-twice}]
    (testing "every violation the core names is a declared invariant or is held elsewhere, by name"
      (is (= #{:ask-without-asked-job :status-disagrees-with-machine :unit-has-two-active-jobs
               :conductor-has-two-running-jobs :open-ask-binds-resolved-call :open-ask-binds-nothing
               :unit-job-outside-its-session :call-bound-twice :held-unit-has-active-job
               :landed-before-predecessor :closed-with-open-unit :ask-concerns-a-running-unit
               :heard-twice :closed-with-open-watch :too-many-watches :two-readiness-watches
               :watch-lapse-out-of-bounds :main-moved-twice}
             (into invariants (keys held-elsewhere))))
      (is (empty? (filter invariants (keys held-elsewhere)))))
    (testing "the multiplicities name the core's violations they stand for"
      (is (= multiplicities
             (set (for [e [operator-ask/OperatorAsk] x (tree-seq coll? seq e)
                        :when (and (map? x) (:verdict/system x)) v (vals (:verdict/system x))]
                    v))))))
  (testing "the policy numbers the declarations write as literals are the core's"
    (is (= 8 d/max-watches))
    (is (= 604800000 d/max-lapse-ms))
    (is (= 86400000 d/default-lapse-ms)))
  (testing "every command the core decides is enacted by an action or left out by name"
    (let [ix (check/index-of spec)
          enacted (set (keep #(get-in (vm/action-of ix %) [:enacts :command]) (:action-order ix)))
          left (set (mapcat :commands (vals model/left-out)))]
      (is (empty? (filter enacted left)) "an enacted command is not also left out")
      (is (= (disj (set (keys (methods d/decide))) :default)
             (into enacted left))))))

(deftest every-scenario-holds-of-the-core
  (doseq [r (check/scenarios spec)]
    (is (:ok? r) (pr-str (:name r) (vec (remove :ok? (:steps r))) (vec (remove :holds? (:then r)))))))

(def known-findings
  "Failures the property finds in the core that are not fixed yet, by verdict's signature, each
   with the shrunk trace that shows it. A failure outside this map fails the run; a finding here
   that no longer occurs is reported, so it is removed once fixed."
  {})

(deftest every-known-finding-still-shows-in-its-trace
  (doseq [[sig trace] known-findings]
    (is (= sig (check/signature (:failure (check/replay spec (mapv (fn [[a i]] {:action a :input i}) trace)))))
        (str "fixed? remove it from known-findings: " sig))))

(def cases
  "How many generated workstreams this suite's run checks, under babashka on every `bb nido:test`;
   `nido.domain.model-jvm-test` checks many more on the JVM."
  150)

(defn unknown-failures
  "The failures of verdict run `result` that `known-findings` does not name."
  [result]
  (remove #(contains? known-findings (check/signature (:failure %))) (:failures result)))

(defn- report-gone-findings [result]
  (let [found (set (map #(check/signature (:failure %)) (:failures result)))]
    (doseq [k (keys known-findings) :when (not (found k))]
      (println "known finding no longer found — remove it from known-findings:" k))))

(deftest the-core-keeps-its-declared-domain
  (let [result (check/run spec {:cases cases :seed 1})
        unknown (unknown-failures result)]
    (is (empty? unknown) (pr-str (mapv #(select-keys % [:failure :shrunk]) unknown)))
    (report-gone-findings result)
    (testing "most generated steps are admitted, so a case goes somewhere"
      (is (< 0.8 (/ (:admitted result) (:steps result))) (str (:admitted result) " of " (:steps result) " admitted")))))

(def multi-call-asks
  "Counts, per case, the admitted asks binding the calls of more than one job."
  {:init 0
   :step (fn [n {:keys [action input admitted?]}]
           (cond-> n (and admitted? (= :operator-ask/raise action) (< 1 (count (:js input)))) inc))})

(def rare-paths
  "What the default draws do not reach, in this suite's 400 cases or the JVM suite's 2000, and
   why. Each needs several rare steps in a row that most other actions undo: a unit held while an
   ask binds its job's call. (An ask binding the calls of two units' jobs is not reached either;
   the operator-ask scenario covers it.) A path here that a run comes to reach fails nothing."
  {:consequences-never-fired #{:unit-of-work/hold-withdraws-its-asks}})

(defn of-the-queue?
  "Whether `path`, an entry of a coverage list, is about the landing queue. Its paths are ten steps
   deep and most other actions leave them, so the draws over every action do not reach them all;
   `nido.domain.model-jvm-test` reaches them with draws over the queue's own actions."
  [path]
  (= "landing" (namespace (if (vector? path) (first path) path))))

(deftest generated-workstreams-reach-every-path
  ;; The property is only as good as what it reaches. A fixed seed keeps this deterministic; one
  ;; run of 400 cases answers it, with no weights and no hand-made profile.
  (let [result (check/run spec {:cases 400 :seed 2 :observe multi-call-asks})
        c (update-vals (check/coverage spec result) #(if (map? %) % (vec (remove of-the-queue? %))))]
    (is (empty? (unknown-failures result)))
    (is (empty? (:actions-never-admitted c)) (pr-str c))
    (is (empty? (:cases-never-taken c)) (pr-str c))
    (is (empty? (:edges-never-taken c)) (pr-str c))
    (is (empty? (:consequences-never-triggered c)) (pr-str c))
    (is (every? (:consequences-never-fired rare-paths) (:consequences-never-fired c)) (pr-str c))
    (is (empty? (:obligations-never-discharged c)) (pr-str c))
    (is (empty? (:promises-broken c)) (pr-str c))
    (println "domain coverage, 400 cases at seed 2:" (:steps result) "steps," (:admitted result) "admitted;"
             "asks binding several calls:" (reduce + (:observed result)) ";"
             "never fired:" (:consequences-never-fired c))))
