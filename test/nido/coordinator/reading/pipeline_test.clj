(ns nido.coordinator.reading.pipeline-test
  "The position read over a ledger built here — from the core's index rows and each entry's own text,
   beside the binding, the standings and the positions its caller holds — is what the work plane's
   reader of the same name answers for that workstream."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.lane.landing :as landing]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.establish :as establish-reading]
   [nido.coordinator.reading.goals :as goals]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.pipeline :as reading]
   [nido.coordinator.reading.standing :as standing-reading]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.old-records :as old-records]
   [nido.test.units :as units]))

(use-fixtures :each old-records/writes-old-records)

(defn- under
  "Call `f` in a home of its own, over a project that lands by `landing` and declares `qa`."
  [landing qa f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root  (constantly (str tmp))
                       project/landing (constantly landing)
                       project/qa      (constantly qa)]
           (f))
         (finally (fs/delete-tree tmp)))))

(defn- read-by-text
  "The reader of `w`'s entries, each parsed from its own text, nil when it does not read."
  [w]
  (fn [n]
    (let [{:keys [kind seq at]} (some #(when (= n (:seq %)) %) (:entries w))]
      (try (some-> (entry/text w seq) edn/read-string (->> (report/parse-event kind))
                   (assoc :seq seq :at at))
           (catch Throwable _ nil)))))

(defn- handings
  "The ledger of `id` both ways it may be handed: read as asked for, and already parsed by kind."
  [project id]
  (let [w    (ws/read-ws project id)
        rows (some-> w :entries vec)
        read (read-by-text w)
        by   (group-by :kind rows)]
    [(ledger/read-by project id rows read)
     (ledger/handed project id rows
                    (into {} (map (fn [k] [k (into [] (keep #(read (:seq %))) (by k))]))
                          (into #{} (concat (keys report/event-schemas) (keys by)))))]))

(defn- held
  "What the ledger of `id` does not say, each read from what owns it."
  [project id]
  (let [w (ws/read-ws project id)]
    {:binding         (ws/recipe-binding project id)
     :standings       (into {} (for [{:keys [kind seq]} (:entries w)
                                     :when (= :design kind)
                                     :let [d (ws/entry-at-seq project id seq)]
                                     :when d]
                                 [seq (standing/of-design project id d)]))
     :recipe-position (cond
                        (nil? w)         nil
                        (drain/drain? w) {:position (drain/drain-position project w)
                                          :proposal (:seq (last (drain/pending-proposals w)))
                                          :claim    (:seq (drain/pending-claim w))
                                          :census   (:seq (drain/newest-census w))}
                        (drain/slice? w) {:position (drain/slice-position project w)})
     :sessions        (map :name (ws/sessions project id))}))

(defmacro ^:private said
  "What `body` answers, or the message and data it throws."
  [& body]
  `(try [:answers (do ~@body)]
        (catch clojure.lang.ExceptionInfo e# [:throws (ex-message e#) (ex-data e#)])))

(defn- wrappers
  "What the work plane's reader of each name answers for workstream `id`, `w` its record."
  [project id w goals]
  (cond-> {:of                (said (pipeline/of project id))
           :status            (said (pipeline/status project id))
           :qa                (said (pipeline/qa project id))
           :owed-blocker      (said (pipeline/owed-blocker project id))
           :settled-in-notion (said (pipeline/settled-in-notion project id w))
           :closure           (said (ws/closure w))
           :activation        (said (ws/activation w))
           :pause             (said (ws/pause w))
           :unspent-grants    (said (ws/unspent-grants project id))
           :governing-design  (said (standing/governing-design project id))
           :amendment-owed    (mapv #(said (pipeline/amendment-owed project id %)) goals)
           :goal-amendment    (mapv #(said (ws/goal-amendment w %)) goals)}
    w (assoc :activated?                    (said (pipeline/activated? w))
             :implementation-review-passed? (said (pipeline/implementation-review-passed? w))
             :establish-position            (said (establish/establish-position w)))))

(defn- readings
  "What each pure reading answers over ledger `l` and `h`, what the ledger does not say."
  [l h w goals]
  (cond-> {:of                (said (reading/of l h))
           :status            (said (reading/status l h))
           :qa                (said (reading/qa l (:binding h)))
           :owed-blocker      (said (reading/owed-blocker l))
           :settled-in-notion (said (reading/settled-in-notion l))
           :closure           (said (standing-reading/closure l))
           :activation        (said (standing-reading/activation l))
           :pause             (said (standing-reading/pause l))
           :unspent-grants    (said (standing-reading/unspent-grants l))
           :governing-design  (said (standing-reading/governing-design l))
           :amendment-owed    (mapv #(said (reading/amendment-owed l %)) goals)
           :goal-amendment    (mapv #(said (goals/amendment l %)) goals)}
    w (assoc :activated?                    (said (reading/activated? l))
             :implementation-review-passed? (said (reading/implementation-review-passed? l))
             :establish-position            (said (establish-reading/establish-position l)))))

(defn- agree!
  "Every reading of workstream `id` equals its wrapper's answer, however its ledger is handed.
   Returns the position's :at, or :throws."
  [project id]
  (let [w        (ws/read-ws project id)
        h        (held project id)
        goals    (vec (keep #(when (= :intent (:kind %)) (:seq %)) (:entries w)))
        expected (wrappers project id w goals)
        [how at] (:of expected)]
    (doseq [l (handings project id)]
      (is (= expected (readings l h w goals)) (str (mapv :kind (:entries w)))))
    (if (= :answers how) (:at at) :throws)))

(def ^:private a-baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "order totalling" :bounded-by "money on an order" :shape "one summing path"
   :model {:elements [{:id "agg" :sort :module :hides "the summing order" :interface "an order's total"}]
           :claims [{:id "c1" :about ["agg"] :statement "the aggregate is the only summing path"
                     :falsified-by "a second path that sums lines"
                     :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
   :read ["src/a.clj"]})

(def ^:private a-design
  {:format :design :strata [] :summary "s" :shape "sh"
   :model {:elements [{:id "agg" :sort :module}]
           :claims [{:id "one-summing-path" :about ["agg"] :statement "one summing path"
                     :falsified-by "a second path that sums lines" :evidence {:by :round}}]}
   :standing {:relation :conforms} :baseline {:seq 2 :relation :within} :intent {:seq 1} :effort :S})

(defn- a-review [status d]
  [:review {:format :fabric-review :status status :base "main" :rounds 1 :at-stake [] :live []
            :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0 :design {:seq d}}])

(defn- built [d]
  [:implementation-completed {:format :implementation-completed :summary "s" :artifacts [] :design {:seq d}}])

(defn- opened [d] [:pr-opened {:format :pr-opened :url "https://x/1" :title "t" :design {:seq d}}])

(def ^:private to-a-cleared-design
  "Seqs 1 to 6: a goal, a verified survey, and a design decided and cleared at 4."
  [[:intent {:format :intent :goal "g" :done-when ["d"]}]
   [:baseline a-baseline]
   [:baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "ok"}]
   [:design a-design]
   [:design-decision {:format :design-decision :recommend :proceed :design-seq 4 :reason "r"
                      :checks [{:check :relation-honest :status :held :note "n"}] :asks "worth it?"}]
   [:design-cleared {:format :design-cleared :design {:seq 4}}]])

(def ^:private refused [:landing {:format :landing :step :refused :words "it conflicts"}])

(def ^:private halted-and-landed
  "A blocker, its answer, a layer, a build, a review owed the agent, a passing one, a PR, a grant, a
   refused landing and its renewals, a send-back, the landing, and a findings round after it."
  (into to-a-cleared-design
        [[:blocker {:format :blocker :summary "s" :needs "n?" :after "It resumes once you answer."}]     ; 7
         [:blocker-answered {:format :blocker-answered :blocker-seq 7 :summary "go"}]                    ; 8
         [:layer-completed {:format :layer-completed :design {:seq 4} :layer 1 :of 2}]                   ; 9
         (built 4)                                                                                       ; 10
         (a-review :agent 4)                                                                             ; 11
         (a-review :converged 4)                                                                         ; 12
         (opened 4)                                                                                      ; 13
         [:grant {:format :grant :grants [:merge] :words "Land"}]                                        ; 14
         refused refused refused                                                                         ; 15-17
         [:landing {:format :landing :step :renewed}]                                                    ; 18
         [:sent-back {:format :sent-back :words "rework" :from :release-candidate}]                      ; 19
         (built 4) (a-review :converged 4) (opened 4)                                                    ; 20-22
         [:notion-status {:format :notion-status :page-id "abc" :status "Done" :by :poller}]             ; 23
         [:merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq 4}}]                    ; 24
         [:closed {:format :closed :outcome :done :by :nido}]                                            ; 25
         [:reopened {:format :reopened :stage :in-progress :by :person}]                                 ; 26
         [:findings {:format :findings :round 1 :items [{:id "f1" :summary "a" :severity :tweak}]}]      ; 27
         [:findings-resolved {:format :findings-resolved :round 1 :items ["f1"] :by "PR #1"}]            ; 28
         [:paused {:format :paused :by :person}]
         [:activated {:format :activated :by :person}]]))

(def ^:private amended-and-recut
  "A goal replaced under a design, each stage redone, a retraction, and a new generation."
  (into to-a-cleared-design
        [[:intent {:format :intent :goal "g2" :done-when ["d"] :supersedes {:seq 1 :why "moved"}}]       ; 7
         [:baseline (assoc a-baseline :intent {:seq 7} :supersedes {:seq 2 :why "restated"})]            ; 8
         [:baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 8 :reason "ok"}] ; 9
         [:design (assoc a-design :intent {:seq 7} :baseline {:seq 8 :relation :within}                  ; 10
                         :supersedes {:seq 4 :why "the goal moved"})]
         [:design-verdict {:format :design-verdict :verdict :invalidated :round 1 :design-seq 10         ; 11
                           :reason "a second path sums lines"
                           :invariants-broken [{:invariant "one summing path" :finding "it does not"}]
                           :needs "redesign"}]
         [:retraction {:format :retraction :retracts {:seq 8} :because "untrue" :evidence ["src/a.clj:1"]}]
         [:generation {:format :generation :recut {:seq 7} :words "w" :ids ["agg"] :base-rev "abc"}]
         [:retraction {:format :retraction :retracts {:seq 7} :because "untrue" :evidence ["src/a.clj:1"]}]]))

(def ^:private walked
  "QA owed over a passed review, planned, and failed."
  (into to-a-cleared-design
        [(built 4) (a-review :converged 4) (opened 4)                                                    ; 7-9
         [:qa-plan {:format :qa-plan :design {:seq 4} :surface :none :reason "a background job only"}]   ; 10
         [:qa-plan {:format :qa-plan :design {:seq 4} :surface :product :what-changed "The total."       ; 11
                    :before-you-start "Staging."
                    :roles [{:id "teacher" :kind "teacher" :needs "owns a course"}]
                    :steps [{:id "open" :role "teacher" :action "Open." :expected "It opens."}]}]]))

(def ^:private published-over-a-retracted-survey
  "A PR opened before any review of it, then the survey under its design retracted."
  (into to-a-cleared-design
        [(built 4) (opened 4)
         [:retraction {:format :retraction :retracts {:seq 2} :because "untrue" :evidence ["src/a.clj:1"]}]]))

(defn- walk! [{:keys [landing qa]} entries]
  (under landing qa
         (fn []
           (let [id (:id (ws/create! :brian {:external-refs []}))]
             (reduce (fn [seen [kind record]]
                       (history/append-past-the-refusal! :brian id kind record)
                       (let [n (count (:entries (ws/read-ws :brian id)))]
                         (is (some? (ws/entry-at-seq :brian id n)) (str kind " reads")))
                       (conj seen (agree! :brian id)))
                     #{(agree! :brian id)} entries)))))

(deftest the-position-is-the-wrappers-at-each-step-of-a-workstream
  (let [seen (into #{} (mapcat (fn [[p es]] (walk! p es)))
                   [[{:landing :push-main} halted-and-landed]
                    [{:landing :pr-auto} halted-and-landed]
                    [{:landing {:error :unknown-landing}} halted-and-landed]
                    [{:landing :push-main} amended-and-recut]
                    [{:landing :pr-auto} published-over-a-retracted-survey]
                    [{:landing :pr-auto :qa :browser} walked]
                    [{:landing :push-main :qa {:error :unknown-qa}} walked]])]
    (is (empty? (remove seen
                        [:intake :intent-stated :baselined :design-cleared :blocked :implementing
                         :implemented :review-owed :release-candidate :published :land-granted
                         :landing-refused :shipped :findings-open :goal-superseded :design-invalidated
                         :premise-retracted :intent-retracted :qa-owed :qa-unplanned]))
        "and the steps reach the halts, the trail and the terminals, so none agreed only on intake")))

(deftest an-entry-that-does-not-read-is-answered-as-the-wrapper-answers-it
  (doseq [[landing entries] [[:push-main halted-and-landed] [:push-main (vec (take 17 halted-and-landed))]
                             [:push-main amended-and-recut] [:pr-auto walked]]]
    (under landing :browser
           (fn []
             (let [id (:id (ws/create! :brian {:external-refs []}))]
               (doseq [[k r] entries] (history/append-past-the-refusal! :brian id k r))
               (doseq [[kind rows] (group-by :kind (:entries (ws/read-ws :brian id)))
                       :let [n (:seq (last rows))]]
                 (testing (str kind " at " n)
                   (history/rewrite! :brian id n (str "{:format " kind " :this-will-not"))
                   (is (nil? (ws/entry-at-seq :brian id n)))
                   (agree! :brian id)
                   (history/rewrite! :brian id n (pr-str (second (nth entries (dec n))))))))))))

(deftest a-workstream-that-is-not-there-or-is-bound-to-nothing-is-unplaceable-both-ways
  (under :push-main nil
         (fn []
           (is (= :unplaceable (agree! :brian "ws-none")))
           (let [id (:id (with-redefs [ws/registry-binding (constantly nil)] (ws/create! :brian {})))]
             (is (nil? (ws/recipe-binding :brian id)))
             (is (= :unplaceable (agree! :brian id)))))))

(deftest the-units-sessions-are-named-both-ways
  (under :push-main nil
         (fn []
           (let [id (:id (ws/create! :brian {:external-refs []}))]
             (units/open-unit! :brian id "s-one")
             (is (seq (get-in (pipeline/of :brian id) [:read :sessions])))
             (agree! :brian id)))))

(def ^:private a-recipe
  {:steps ["s"] :ready-gates ["bb test"] :standing-orders [] :counter {:command "bb countdown"}})

(defn- entries-in [project id] (count (:entries (ws/read-ws project id))))

(defn- a-claim [intent]
  {:format :design :envisioned true :intent {:seq intent} :summary "It holds everywhere." :scope ["app"]
   :serves {} :argue [] :establishes {"rule" [1]} :design {:elements {"rule" {:doc "The rule."}}}})

(deftest a-drain-and-its-slice-are-placed-both-ways
  (under :push-main nil
         (fn []
           (let [p    :nido
                 seen (atom #{})
                 at!  (fn [id] (swap! seen conj (agree! p id)))
                 d    (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})]
             (at! d)
             (ws/append-entry! p d {:kind :intent}
                               (pr-str {:format :intent :goal "It holds everywhere." :done-when ["d"]}))
             (ws/append-entry! p d {:kind :design} (pr-str (a-claim (entries-in p d))))
             (at! d)
             (drain/approve-claim! p d {:design (entries-in p d) :commit "c1a1m00000"})
             (at! d)
             (let [prop (drain/propose-recipe! p d {:reason "r" :recipe a-recipe})
                   _    (at! d)
                   v    (drain/approve-recipe! p d prop)
                   _    (at! d)
                   c    (drain/record-census! p d {:recipe v :remaining 4 :due ["g@a"]})
                   _    (at! d)
                   s    (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
               (at! s)
               (ws/append-entry! p s {:kind :implementation-completed}
                                 (pr-str {:format :implementation-completed :summary "done" :artifacts []}))
               (at! s)
               (drain/clear-slice! p d s)
               (at! s)
               (drain/record-census! p d {:recipe v :remaining 0 :due []})
               (at! d)
               (is (empty? (remove @seen [:claim-owed :claim-proposed :drain-chartered :recipe-proposed :awaiting-census
                                          :draining :slice-started :slice-implemented :slice-cleared
                                          :drain-exhausted]))))))))

(deftest an-establish-workstream-is-placed-both-ways
  (under :push-main nil
         (fn []
           (let [outcome {:outcome :established :pattern "every reader goes through the door"
                          :edge-cases ["a reader inside the door"]
                          :leverages {:own-landing? true :commits []} :counter {:command "bb countdown"}}
                 id      (establish/start-establish! :nido "readers go through the door")]
             (is (= :intake (agree! :nido id)))
             (establish/propose-outcome! :nido id outcome)
             (is (= :intake (agree! :nido id)))
             (ws/append-entry! :nido id {:kind :merged}
                               (pr-str {:format :merged :commit "abcdef1234" :url "u" :title "t"}))
             (is (= :establish-proposed (agree! :nido id)))))))

(deftest a-design-whose-standing-was-not-handed-over-is-refused-by-name
  (let [rows [{:kind :intent :seq 1} {:kind :baseline :seq 2} {:kind :design :seq 4}]
        l    (ledger/read-by :brian "ws" rows #(when (= 4 %) (assoc a-design :seq 4)))]
    (is (= {:reason :standing-not-handed :design 4}
           (select-keys (try (reading/of l {:binding {:qa nil :landing :push-main} :standings {}})
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))
                        [:reason :design])))))

(deftest of-the-decisions-only-the-newest-naming-its-design-is-read
  (let [entries {1  {:kind :intent} 2 {:kind :baseline :intent {:seq 1}}
                 3  (assoc a-design :kind :design :baseline {:seq 2} :intent {:seq 1})
                 4  {:kind :design-decision :design-seq 3 :recommend :recut}
                 5  {:kind :design-decision :design-seq 3 :recommend :proceed}
                 6  {:kind :intent :supersedes {:seq 1}} 7 {:kind :baseline :intent {:seq 6} :supersedes {:seq 2}}
                 8  (assoc a-design :kind :design :baseline {:seq 7} :intent {:seq 6})
                 9  {:kind :design-decision :design-seq 8 :recommend :recut}
                 10 {:kind :design-decision :design-seq 8 :recommend :proceed}}
        asked   (atom [])
        l       (ledger/read-by :brian "ws" (vec (for [[n e] (sort-by key entries)] {:seq n :kind (:kind e)}))
                                (fn [n] (swap! asked conj n) (assoc (dissoc (entries n) :kind) :seq n)))
        placed  (reading/of l {:binding {:qa nil :landing :push-main} :standings {8 {:decidable? true}}})]
    (is (keyword? (:at placed)))
    (is (= [] (reading/amendment-owed l 6)) "the goal's amendment was decided, which is asked of the decisions too")
    (is (= #{10} (set (filter #(= :design-decision (:kind (entries %))) @asked))))))

;; [one-rendering-of-an-owed-amendment]
(deftest what-an-amendment-owes-rides-beside-its-first-stage-unless-a-retraction-chose-it
  (let [amended [:intent {:format :intent :goal "g2" :done-when ["d"] :supersedes {:seq 1 :why "moved"}}]
        next-at (fn [entries]
                  (under :push-main nil
                         (fn []
                           (let [id (:id (ws/create! :brian {:external-refs []}))]
                             (doseq [[k r] entries] (history/append-past-the-refusal! :brian id k r))
                             (agree! :brian id)
                             (select-keys (pipeline/of :brian id) [:at :next])))))]
    (testing "a design a review invalidated, its goal then amended, carries what the amendment owes"
      (let [{:keys [at next]}
            (next-at (conj to-a-cleared-design
                           [:design-verdict {:format :design-verdict :verdict :invalidated :round 1 :design-seq 4
                                             :reason "a second path sums lines"
                                             :invariants-broken [{:invariant "one summing path" :finding "it does not"}]
                                             :needs "redesign"}]
                           amended))]
        (is (= [:design-invalidated :design] [at (:stage next)]))
        (is (= [{:stage :design :intent 8 :supersedes 4} {:stage :decide-design :intent 8 :design nil}]
               (:owed next)))))
    (testing "a retracted one names the same stage, and carries none"
      (let [{:keys [at next]}
            (next-at (conj to-a-cleared-design
                           [:retraction {:format :retraction :retracts {:seq 4} :because "untrue"
                                         :evidence ["src/a.clj:1"]}]
                           amended))]
        (is (= [:design-retracted :design] [at (:stage next)]))
        (is (not (contains? next :owed)))))))

(deftest whether-a-landing-opens-a-pr-is-read-both-ways
  (doseq [[l lands?] [[:push-main false] [:pr-auto true] [:pr-squash true] [{:error :x} {:error :x}]]]
    (is (= lands? (reading/lands-pr? l) (landing/lands-pr? l)))))

(deftest only-a-landing-position-with-its-qa-settled-has-nothing-unsettled
  ;; [unsettled-is-the-one-landing-rule]
  (let [landings #{:release-candidate :land-granted :slice-reviewed :slice-cleared :slice-autonomous :slice-landing}]
    (doseq [at reading/positions]
      (is (= (or (= :shipped at) (contains? landings at)) (nil? (reading/unsettled {:at at})))
          (str at)))
    (doseq [at [:qa-failed :qa-owed :qa-unplanned]]
      (is (re-find #"QA" (str (reading/unsettled {:at at}))) (str at)))
    (doseq [at landings, qa [{:state :off} {:state :not-applicable} {:state :passed}]]
      (is (nil? (reading/unsettled {:at at :qa qa})))))
  (testing "a refused landing waits on its review alone"
    (is (nil? (reading/unsettled {:at :landing-refused :refusal {:review-passed? true}})))
    (is (= "its review has not passed" (reading/unsettled {:at :landing-refused :refusal {:review-passed? false}}))))
  (testing "a reviewed change with no pull request is held by its review only while that has not passed"
    (is (re-find #"pull request" (reading/unsettled {:at :reviewed :review-passed? true})))
    (is (= "its review has not passed" (reading/unsettled {:at :reviewed :review-passed? false}))))
  (testing "a design that no longer stands is named, not the review that may have passed over it"
    (doseq [at [:premise-retracted :design-retracted :intent-retracted :design-invalidated
                :goal-superseded :survey-predates-merge
                :intake :intent-stated :baselined :designed :design-predates-fabric]]
      (is (re-find #"design|goal" (reading/unsettled {:at at})) (str at))))
  (testing "a proposed outcome waits for the person, not for a review that may have passed"
    (is (re-find #"person's decision" (reading/unsettled {:at :establish-proposed}))))
  (testing "a ticket settled in Notion closes no workstream: what its own records leave holds it"
    (is (= "its QA failed" (reading/unsettled {:at :shipped :beneath {:at :qa-failed}})))
    (is (nil? (reading/unsettled {:at :shipped :beneath {:at :release-candidate}})))
    (is (nil? (reading/unsettled {:at :shipped})))))

(deftest a-slice-whose-newest-walk-failed-owes-its-fix-wherever-its-recipe-would-place-it
  ;; [newest-walk-decides-placement]
  (let [place #(#'reading/place {:qa-state %1 :class-position %2 :qa-product? true})]
    (doseq [at [:slice-started :implementing :slice-implemented :slice-reviewed :slice-cleared
                :slice-autonomous :slice-landing]]
      (is (= :qa-failed (place :failed at)) (str at)))
    (is (= :slice-implemented (place :owed :slice-implemented)) "one whose batch owes its review is reviewed first")
    (is (= :draining (place :failed :draining)) "a drain is no slice")))
