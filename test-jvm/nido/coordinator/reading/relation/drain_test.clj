(ns nido.coordinator.reading.relation.drain-test
  "Where drains and their slices stand, as the relations hold it, against the readings asked over the
   whole ledgers."
  (:require
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.reading.drain :as reading]
   [nido.test.relations :as r]))

(def ^:private d "p/d")
(def ^:private a "p/a")
(def ^:private b "p/b")
(def ^:private rels [:slice-position :drain-position :open-slice])

(def ^:private recipe {:steps ["s"] :ready-gates ["g"] :standing-orders [] :counter {:command "c"}})

(defn- drained!
  "A drain with its claim approved, a recipe and a census, and two slices of it: `a`, whose plan rests on
   `b`'s. The slices land as `landing` says, by pushing main where it is not given, their recipe asking for `qa`."
  [w & [landing qa]]
  (r/commit! w d (r/born "p" {:qa nil :landing :push-main})
             (r/append {:format :drain :established-by {:commit "abcdef1"} :exit "x" :by :person})               ; 1
             (r/append {:format :intent :goal "g" :done-when ["d"]})                                             ; 2
             (r/append {:format :design :envisioned true :intent {:seq 2} :summary "It holds." :scope ["app"]    ; 3
                        :serves {} :argue [] :establishes {"rule" [1]} :design {:elements {"rule" {:doc "R."}}}})
             (r/append {:format :claim-approved :design 3 :commit "c1a1m00" :by :person})                        ; 4
             (r/append {:format :recipe-proposed :reason "r" :recipe recipe :claim 4 :by :coordinator})          ; 5
             (r/append {:format :recipe :proposal 5 :recipe recipe :by :person})                                 ; 6
             (r/append {:format :census :recipe 6 :remaining 3 :due ["x" "y" "z"] :by :nido})                    ; 7
             (r/append {:format :slice-planned :instances ["x"] :rests-on [] :start :on-top :census 7 :by :coordinator}) ; 8
             (r/append {:format :slice-planned :instances ["y" "z"] :rests-on [8] :start :on-top :census 7 :by :coordinator}) ; 9
             (r/append {:format :slice-started :plan 8 :ws-id "b" :by :nido})
             (r/append {:format :slice-started :plan 9 :ws-id "a" :by :nido}))
  (doseq [[k plan] {a 9 b 8}]
    (r/commit! w k (r/born "p" {:qa qa :landing (or landing :push-main)})
               (r/append {:format :slice :drain "d" :recipe 6 :plan plan}))))

(defn- position [w k] (get-in (first (r/rows w :slice-position {:ws k})) [:position]))
(defn- passed [plan instances] (r/append (r/review :converged {:batch {:plan plan :instances instances}})))
(def ^:private autonomy (r/append {:format :autonomy-granted :claim 4 :recipe 6 :by :person}))

(deftest a-slice-moves-as-its-drain-speaks-of-it
  (r/call-in-world
   (fn [w]
     (drained! w)
     (doseq [[what k c owed]
             [["reviewed" a (passed 9 ["y" "z"]) :slice-reviewed]
              ["an instance moved off its batch" d (r/append {:format :moved :instance "z" :from 9 :to :out :by :coordinator}) :slice-reviewed]
              ["and another onto it" d (r/append {:format :moved :instance "x" :from 8 :to {:plan 9} :by :coordinator}) nil]
              ["and off it" d (r/append {:format :moved :instance "x" :from 9 :to :out :by :coordinator}) :slice-reviewed]
              ["cleared" d (r/append {:format :slice-cleared :slice "a" :by :coordinator}) :slice-cleared]
              ["autonomous, what it rests on not landed" d autonomy :slice-cleared]
              ["what it rests on landed" b (r/append {:format :merged :commit "abcdef1" :url "u" :title "t"}) :slice-autonomous]
              ["returned" d (r/append {:format :slice-returned :slice "a" :note "It owes a test." :by :coordinator}) :slice-reviewed]
              ["closed" a (r/append {:format :closed :outcome :dismissed :note "n"}) :slice-closed]
              ["cleared once closed" d (r/append {:format :slice-cleared :slice "a" :by :coordinator}) :slice-closed]
              ["opened again" a (r/append {:format :reopened :stage :in-progress :by :nido}) :slice-autonomous]
              ["supervised" d (r/append {:format :autonomy-revoked :by :person}) :slice-cleared]]]
       (testing what
         (r/commit! w k c)
         (when owed (is (= owed (:at (position w a) (position w a)))))
         (is (= [] (r/differences w rels)))))
     (is (empty? (r/undeclared w))))))

(deftest a-slice-whose-batch-grew-since-its-review-reads-the-same-on-the-board-and-on-its-drain
  ;; [newest-walk-decides-placement]: the batch is on the drain's ledger, so the slice's row carries whether its review covers it
  (doseq [qa [nil :browser]]
    (testing (pr-str qa)
      (r/call-in-world
       (fn [w]
         (drained! w nil qa)
         (r/commit! w d (r/append {:format :moved :instance "z" :from 9 :to :out :by :coordinator}))
         (r/commit! w a (passed 9 ["y"]))
         (r/commit! w d (r/append {:format :slice-cleared :slice "a" :by :coordinator}))
         (let [at #(get-in (first (r/rows w :pipeline {:ws a})) [:status :position :at])]
           (is (= (if qa :qa-unplanned :slice-cleared) (at)))
           (r/commit! w d (r/append {:format :moved :instance "z" :to {:plan 9} :by :coordinator}))
           (is (= :slice-implemented (at)))
           (is (= [] (r/differences w (conj rels :pipeline))))
           (r/commit! w d (r/append {:format :moved :instance "z" :from 9 :to :out :by :coordinator}))
           (is (= (if qa :qa-unplanned :slice-cleared) (at)))
           (is (= [] (r/differences w (conj rels :pipeline))))))))))

;; ── a row an older release made ──────────────────────────────────────────────

(deftest a-slice-row-that-does-not-say-whether-its-review-passed-reads-as-not-known
  ;; A row made before :review-passed? was carried has none: the slice stays where its recipe places
  ;; it, told neither that its review is owed again nor that it passed.
  (let [placement reading/slice-placement]
    (with-redefs [reading/slice-placement (fn [l h] (dissoc (placement l h) :review-passed?))]
      (doseq [qa [nil :browser]]
        (testing (pr-str qa)
          (r/call-in-world
           (fn [w]
             (drained! w nil qa)
             (r/commit! w d (r/append {:format :moved :instance "z" :from 9 :to :out :by :coordinator}))
             (r/commit! w a (passed 9 ["y"]))
             (r/commit! w d (r/append {:format :slice-cleared :slice "a" :by :coordinator}))
             (r/commit! w d (r/append {:format :moved :instance "z" :to {:plan 9} :by :coordinator}))
             (let [row (first (r/rows w :slice-position {:ws a}))
                   pos (get-in (first (r/rows w :pipeline {:ws a})) [:status :position])]
               (is (= :slice-cleared (:position row)))
               (is (not (contains? row :review-passed?)))
               (is (= (if qa :qa-unplanned :slice-cleared) (:at pos)) "not owed its review again")
               (is (not (contains? pos :review-passed?)) "nor said to have passed it")))))))))

;; ── a slice that lands in phases ─────────────────────────────────────────────

(defn- at-minute [n] (format "2026-01-01T%02d:%02d:00Z" (quot n 60) (rem n 60)))

(defn- phased
  "A design of two phases over the intent at `goal`."
  [goal]
  {:format :design :envisioned true :intent {:seq goal} :summary "It moves." :scope ["app"] :serves {"rule" [1]}
   :argue [{:element "rule" :part 1 :premises ["kept"] :because "one reader agrees"}] :holds {"kept" :on-completion}
   :phases [{:claim "both writers hold it" :habitable "nothing reads it" :exit {:kind :observation :criterion "flat"}
             :undo {:how :revert :by "stop"}}
            {:claim "the old one is gone" :habitable "one writer" :exit {:kind :completion :criterion "nothing"}
             :undo {:how :none :why "gone"}}]})

(defn- gate [design] {:format :phase-gate :design {:seq design} :phase 2 :opens "the old one is gone" :evidence "flat"})

(deftest a-slice-in-phases-has-landed-once-its-last-has
  ;; [landed-means-its-last-phase]: what `a` rests on is `b`, in two phases
  (r/call-in-world
   (fn [w]
     (drained! w)
     (r/commit! w a (passed 9 ["y" "z"]))
     (r/commit! w d (r/append {:format :slice-cleared :slice "a" :by :coordinator}) autonomy)
     (r/commit! w b (r/append {:format :intent :goal "g" :done-when ["d"]}) (r/append (phased 2)))
     (let [merged {:format :merged :commit "abcdef1" :url "u" :title "t"}]
       (doseq [[what c landed? of-a]
               [["its first phase merged" (r/append merged) false :slice-cleared]
                ["closed between phases" (r/append {:format :closed :outcome :between-phases :design {:seq 3} :by :nido}) false :slice-cleared]
                ["its second opened" (r/append (gate 3)) false :slice-cleared]
                ["its second merged" (r/append merged) true :slice-autonomous]
                ["reopened, it stands landed" (r/append {:format :reopened :stage :in-progress :by :nido}) true :slice-autonomous]]]
         (testing what
           (r/commit! w b c)
           (is (= landed? (boolean (seq (r/rows w :landed {:ws b})))))
           (is (= of-a (position w a)))
           (is (= [] (r/differences w rels))))))
     (is (empty? (r/undeclared w))))))

(deftest what-was-said-of-an-earlier-phase-places-no-slice
  (r/call-in-world
   (fn [w]
     (drained! w)
     (let [minute  (atom 0)
           said    #(r/append % (at-minute (swap! minute inc)))
           cleared {:format :slice-cleared :slice "b" :by :coordinator}
           review  (r/review :converged {:batch {:plan 8 :instances ["x"]} :design {:seq 3}})]
       (r/commit! w b (said {:format :intent :goal "g" :done-when ["d"]}) (said (phased 2)))
       (doseq [[what k e at]
               [["built" b {:format :implementation-completed :summary "s" :artifacts [] :design {:seq 3}} :slice-implemented]
                ["reviewed" b review :slice-reviewed]
                ["cleared" d cleared :slice-cleared]
                ["its first phase merged" b {:format :merged :commit "abcdef1" :url "u" :title "t"} nil]
                ["closed between phases" b {:format :closed :outcome :between-phases :design {:seq 3} :by :nido} nil]
                ["its second opened" b (gate 3) :slice-started]
                ["reviewed again" b review :slice-reviewed]
                ["cleared again" d cleared :slice-cleared]]]
         (testing what
           (r/commit! w k (said e))
           (when at (is (= at (position w b))))
           (is (= [] (r/differences w rels))))))
     (is (empty? (r/undeclared w))))))

(deftest a-record-whose-time-does-not-read-counts-for-the-phase-the-slice-is-in
  ;; the core admits any string as an entry's time and refuses one with none; a throw in a relation
  ;; would stop its readings
  (doseq [[what cleared opened] [["the clearance's" "soon" (at-minute 5)] ["the gate's" (at-minute 1) "soon"]
                                 ["both" "" "soon"]]]
    (testing what
      (r/call-in-world
       (fn [w]
         (drained! w)
         (r/commit! w b (r/append {:format :intent :goal "g" :done-when ["d"]}) (r/append (phased 2))
                    (r/append {:format :merged :commit "abcdef1" :url "u" :title "t"}))
         (r/commit! w d (r/append {:format :slice-cleared :slice "b" :by :coordinator} cleared)
                    (r/append {:format :landing-granted :slice "b" :by :nido} cleared))
         (r/commit! w b (r/append {:format :closed :outcome :between-phases :design {:seq 3} :by :nido})
                    (r/append (gate 3) opened)
                    (r/append (r/review :converged {:batch {:plan 8 :instances ["x"]} :design {:seq 3}})))
         (is (= :slice-cleared (position w b)))
         (is (= [] (r/differences w rels))))))))

(deftest nothing-written-on-a-drain-reaches-a-slice-its-ledger-closed
  (r/call-in-world
   (fn [w]
     (drained! w)
     (r/commit! w a (passed 9 ["y" "z"]))
     (r/commit! w d (r/append {:format :slice-cleared :slice "a" :by :coordinator}))
     (let [joined    [:slice-in-play :slice-drain-mode :slice-rests :slice-moves :slice-siblings-landed
                      :slice-clearance :slice-request]
           place     reading/slice-position
           computed  (fn [c]
                       (let [ids (atom #{})]
                         (with-redefs [reading/slice-position (fn [l held] (swap! ids conj (:id l)) (place l held))]
                           (r/commit! w d c))
                         @ids))
           clears    (r/append {:format :slice-cleared :slice "a" :by :coordinator})
           said      [clears autonomy
                      (r/append {:format :moved :instance "z" :from 9 :to :out :by :coordinator})
                      (r/append {:format :slice-returned :slice "a" :note "It owes a test." :by :coordinator})
                      clears]]
       (is (contains? (computed clears) "a") "while it is in play, a clearance places it again")
       (is (seq (r/rows w :slice-clearance {:ws a})))
       (r/commit! w a (r/append {:format :closed :outcome :dismissed :note "n"}))
       (doseq [c said]
         (testing (:kind c)
           (is (not (contains? (computed c) "a")))
           (is (= {} (into {} (for [rel joined :let [rows (r/rows w rel {:ws a})] :when (seq rows)] [rel rows]))))
           (is (= :slice-closed (position w a)))))
       (is (= [] (r/differences w rels)))))))

(defn- looked
  "The command noting how the claim of the :design at `design` stands on main, looked for at `at`."
  [design at standing]
  (merge {:command :note-claim-on-main :design design :looked-at at :standing standing}
         (case standing
           :held    {:generics [{:says "It holds." :held-by "rule"}]}
           :landed  {:main "m" :commits ["c1a1m00"] :generics [{:says "It holds." :held-by "rule"}]}
           :several {:main "m" :commits ["c1a1m00" "c1a1m01"]}
           :missing {:main "m"}
           :unread  {:main "m" :why "no fetch"})))

(deftest a-drain-nobody-activated-needs-the-person-where-only-they-can-decide
  (r/call-in-world
   (fn [w]
     (r/commit! w d (r/born "p" {:qa nil :landing :push-main})
                (r/append {:format :drain :established-by {:commit "abcdef1"} :exit "x" :by :person})
                (r/append {:format :intent :goal "g" :done-when ["d"]}))
     (doseq [[what at c]
             [["its claim envisioned" :claim-proposed
               {:format :design :envisioned true :intent {:seq 2} :summary "It holds." :scope ["app"]
                :serves {} :argue [] :establishes {"rule" [1]} :design {:elements {"rule" {:doc "R."}}}}]
              ["approved, a recipe is the coordinator's" nil {:format :claim-approved :design 3 :commit "c1a1m00" :by :person}]
              ["a recipe proposed" :recipe-proposed {:format :recipe-proposed :reason "r" :recipe recipe :claim 4 :by :coordinator}]
              ["approved, the census is nido's" nil {:format :recipe :proposal 5 :recipe recipe :by :person}]
              ["something left to drain" nil {:format :census :recipe 6 :remaining 1 :due ["x"] :by :nido}]
              ["nothing left" :drain-exhausted {:format :census :recipe 6 :remaining 0 :due [] :by :nido}]]]
       (testing what
         (r/commit! w d (r/append c))
         ;; intake found main to hold the claim
         (when (= :design (:format c)) (r/commit! w d (looked 3 1 :landed)))
         (let [row (get-in (first (r/rows w :board-row {:ws d})) [:entry :row])]
           (is (= (some? at) (boolean (get-in row [:status :needs-you]))))
           (when at (is (= at (get-in row [:position :at]))))
           (is (= (if at [["d" :ask]] []) (map (juxt :about :kind) (r/rows w :project-gate {:project "p"}))))
           (is (= (if at [1] []) (map :n (r/rows w :gate-tally {:project "p"})))))
         (is (= [] (r/differences w)))))
     (testing "a blocker its coordinator raised, till it is answered"
       (let [needs? (fn [] (boolean (get-in (first (r/rows w :board-row {:ws d})) [:entry :row :status :needs-you])))]
         (r/commit! w d (r/append {:format :census :recipe 6 :remaining 1 :due ["x"] :by :nido}))
         (is (false? (needs?)))
         (r/commit! w d (r/append {:format :blocker :summary "s" :needs "In the claim?" :after "The drain goes on."}))
         (is (true? (needs?)))
         (is (= [["d" :ask]] (map (juxt :about :kind) (r/rows w :project-gate {:project "p"}))))
         (is (= [1] (map :n (r/rows w :gate-tally {:project "p"}))))
         (is (= [] (r/differences w)))
         (r/commit! w d (r/append {:format :blocker-answered :blocker-seq (last (r/seqs w d :blocker)) :summary "Yes."}))
         (is (false? (needs?)))
         (is (= [] (r/differences w)))))
     (is (empty? (r/undeclared w))))))

(deftest a-waiting-claim-is-the-person-s-only-once-main-was-found-to-hold-it
  (let [design {:format :design :envisioned true :intent {:seq 2} :summary "It holds." :scope ["app"]
                :serves {} :argue [] :establishes {"rule" [1]} :design {:elements {"rule" {:doc "R."}}}}
        born!  (fn [w]
                 (r/commit! w d (r/born "p" {:qa nil :landing :push-main})
                            (r/append {:format :drain :established-by {:commit "abcdef1"} :exit "x" :by :person})
                            (r/append {:format :intent :goal "g" :done-when ["d"]})))
        says   (fn [w]
                 (let [row  (get-in (first (r/rows w :board-row {:ws d})) [:entry :row])
                       gate (first (r/rows w :ws-gate {:ws d}))]
                   {:standing (get-in row [:position :claim-landing :standing])
                    :next     (get-in row [:position :next :mode])
                    :stalled  (get-in row [:status :stalled])
                    :kind     (get-in gate [:gate :needs])
                    :approve? (boolean (some #(re-find #"(?i)approve" (pr-str %)) (get-in gate [:gate :actions])))
                    :counted  (reduce + (map :n (r/rows w :gate-tally {:project "p"})))}))
        none   {:stalled false :kind nil :approve? false :counted 0}
        asks   {:stalled false :kind :ask :next :human :counted 1}]
    (testing "on a drain nobody activated"
      (r/call-in-world
       (fn [w]
         (born! w)
         (r/commit! w d (r/append design))
         (is (= (merge none {:standing :not-looked :next :mechanical}) (says w)))
         (doseq [[at standing want] [[1 :missing (assoc none :next :authoring)]
                                     [2 :unread  (assoc none :next :mechanical)]
                                     [3 :several (assoc asks :approve? false)]
                                     [4 :landed  (assoc asks :approve? true)]
                                     [5 :held    (assoc asks :approve? true)]]]
           (testing (name standing)
             (r/commit! w d (looked 3 at standing))
             (is (= (assoc want :standing standing) (says w)))
             (is (= [] (r/differences w)))))
         (testing "a claim written anew was not looked for, whatever was found of the one before it"
           (r/commit! w d (r/append (assoc design :summary "It holds, better.")))
           (is (= (merge none {:standing :not-looked :next :mechanical}) (says w)))
           (is (= [] (r/differences w))))
         (is (empty? (r/undeclared w))))))
    (testing "on an activated one, where a move of nido's nobody makes is a stall: a look is intake's to make"
      (r/call-in-world
       (fn [w]
         (born! w)
         (r/commit! w d (r/append {:format :activated :by :person}) (r/append (assoc design :intent {:seq 2})))
         (is (= [:not-looked false nil] ((juxt :standing :stalled :kind) (says w))))
         (r/commit! w d (looked 4 1 :missing))
         (is (= [:missing true :system-error] ((juxt :standing :stalled :kind) (says w))) "landing the claim is an agent's")
         (is (= [] (r/differences w))))))))

(deftest what-is-noted-of-a-claim-approved-meanwhile-changes-nothing-shown
  ;; a look begun while the claim waited may end after the person approved it: the core takes the note
  (let [design {:format :design :envisioned true :intent {:seq 2} :summary "It holds." :scope ["app"]
                :serves {} :argue [] :establishes {"rule" [1]} :design {:elements {"rule" {:doc "R."}}}}
        shown  [:board-row :ws-gate :project-gate :gate-tally :board]
        all    (fn [w] (into {} (for [rel shown] [rel (set (r/rows w rel))])))]
    (doseq [activated? [false true]]
      (testing (if activated? "on an activated drain" "on a drain nobody activated")
        (r/call-in-world
         (fn [w]
           (r/commit! w d (r/born "p" {:qa nil :landing :push-main})
                      (r/append {:format :drain :established-by {:commit "abcdef1"} :exit "x" :by :person})
                      (r/append {:format :intent :goal "g" :done-when ["d"]})
                      (r/append design)
                      (looked 3 1 :landed))
           (is (= 1 (reduce + (map :n (r/rows w :gate-tally {:project "p"})))) "it waits on the person")
           (when activated? (r/commit! w d (r/append {:format :activated :by :person})))
           (r/commit! w d (r/append {:format :claim-approved :design 3 :commit "c1a1m00" :by :person}))
           (let [before (all w)]
             (is (seq (:board-row before)))
             (doseq [[at standing] [[2 :missing] [3 :unread] [4 :several] [5 :held] [6 :landed]]]
               (testing (name standing)
                 (r/commit! w d (looked 3 at standing))
                 (is (= standing (get-in (r/state w d) [:claim-on-main :standing])) "the core has it")
                 (is (= {} (into {} (for [rel shown :let [t (r/told w rel)] :when t] [rel t]))) "no reader is told a thing")
                 (is (= before (all w)))
                 (is (= [] (r/differences w))))))))))))

(deftest a-claim-stands-as-last-noted-of-it-whatever-is-written
  (let [seen (atom #{})]
    (doseq [seed [1 2 3]]
      (r/call-in-world
       (fn [w]
         (r/commit! w d (r/born "p" {:qa nil :landing :push-main})
                    (r/append {:format :drain :established-by {:commit "abcdef1"} :exit "x" :by :person})
                    (r/append {:format :intent :goal "g" :done-when ["d"]}))
         (r/a-walk w seed 80
                   (fn [rng _]
                     [d (case (int (r/pick rng (range 8)))
                          0 (r/append {:format :design :envisioned true :intent {:seq 2} :summary (str (r/pick rng (range 99))) :scope ["app"]
                                       :serves {} :argue [] :establishes {"rule" [1]} :design {:elements {"rule" {:doc "R."}}}})
                          1 (r/append {:format :claim-approved :design (or (last (r/seqs w d :design)) 1) :commit "c1a1m00" :by :person})
                          ;; of any design it holds or held, and as often late as in turn
                          (looked (r/pick rng (or (seq (r/seqs w d :design)) [1])) (r/pick rng (range 40))
                                  (r/pick rng [:held :landed :several :missing :unread])))])
                   (fn [i]
                     (swap! seen conj (get-in (first (r/rows w :board-row {:ws d})) [:entry :row :position :claim-landing :standing]))
                     (is (= [] (r/differences w)) (str "seed " seed " at " i))))
         (is (empty? (r/undeclared w))))))
    (is (= #{nil :not-looked :held :landed :several :missing :unread} @seen) "every standing was met")))

(defn- a-word [rng w]
  (let [slice (r/pick rng ["a" "b"])
        k     (str "p/" slice)
        plan  (r/pick rng [8 9])
        ;; the design its ledger holds, or one it does not
        about (or (r/pick rng (r/seqs w k :design)) 3)]
    (case (int (r/pick rng (range 18)))
      14    [k (r/append {:format :intent :goal "g" :done-when ["d"]})]
      15    [k (r/append (phased (or (last (r/seqs w k :intent)) 2)))]
      16    [k (r/append (gate about))]
      17    [k (r/append {:format :merged :commit "abcdef1" :url "u" :title "t"})]
      (0 1) [d (r/append {:format :slice-cleared :slice slice :by :coordinator})]
      2     [d (r/append {:format :slice-returned :slice slice :note "n" :by :coordinator})]
      3     [d (r/append {:format :landing-granted :slice slice :by :nido})]
      4     [d (r/pick rng [autonomy (r/append {:format :autonomy-revoked :by :person})])]
      (5 6) [d (r/append {:format :moved :instance (r/pick rng ["x" "y" "z"]) :from plan
                          :to (r/pick rng [:out :closing {:plan 8} {:plan 9}]) :by :coordinator})]
      7     [d (r/append {:format :census :recipe 6 :remaining 0 :due [] :by :nido})]
      8     [d (r/append {:format :closed :outcome :dismissed :note "n"})]
      (9 10) [k (passed plan (r/pick rng [["x"] ["y"] ["y" "z"] ["x" "y" "z"]]))]
      11    [k (r/append {:format :closed :outcome (r/pick rng [:done :dismissed :between-phases]) :by :nido})]
      12    [(r/pick rng [k d]) (r/append {:format :reopened :stage :in-progress :by :nido})]
      13    [k (r/pick rng [{:command :open-unit :unit "u" :project "p" :goal "g"}
                            {:command :give-grant :grant :merge :by "nido" :position 1}
                            (when (zero? (r/pick rng (range 10))) {:command :close-workstream :by "person"})
                            (r/append {:format :implementation-completed :summary "s" :artifacts []})])])))

(defn- timed
  "`a-word`, written a minute after everything before it."
  [rng w]
  (let [[k c] (a-word rng w)]
    [k (cond-> c (:entry c) (assoc :at (at-minute (reduce + (map #(count (r/seqs w % :slice-cleared :merged :phase-gate :review :slice-returned :landing-granted :moved :closed :reopened)) [d a b])))))]))

(deftest a-drain-and-its-slices-stand-as-the-readings-say-whatever-is-written
  (doseq [seed [1 2 3 4]]
    (r/call-in-world
     (fn [w]
       (drained! w)
       (let [seen (atom #{})]
         (r/a-walk w seed 200 timed
                   (fn [i]
                     (swap! seen conj (position w a))
                     (is (= [] (r/differences w rels)) (str "seed " seed " at " i))))
         (is (< 2 (count @seen))))
       (is (empty? (r/undeclared w)))))))

;; ── a landing's steps, by GitHub's times ─────────────────────────────────────

(defn- landing-steps
  "The landing steps slice `a`'s ledger holds, oldest first, as they were written, each with its :seq."
  [w]
  (for [n (r/seqs w a :landing)] (assoc (edn/read-string (get @(:contents w) [a n])) :seq n)))

(defn- before? [x y] (< (:seq x) (:seq y)))
(defn- later? [x y] (pos? (compare (:event-at x) (:event-at y))))

(defn- fails?
  "Whether step `e` fails the landing: a refusal does, and a removal of a PR no add recorded before it is
   later than [late-removal-fails-no-landing]."
  [steps e]
  (case (:step e)
    :refused true
    :ejected (not-any? #(and (= :queued (:step %)) (= (:pr e) (:pr %)) (before? % e) (later? % e)) steps)
    false))

(defn- clears?
  "Whether step `e` clears what failed before it: a hand-over does, and an add that no removal recorded
   under a grant before it, `removals`, is later than [submitted-clears-the-failures-before-it]."
  [removals e]
  (case (:step e)
    :submitted true
    :queued (not-any? #(and (before? % e) (later? % e)) removals)
    false))

(defn- landing-failed?
  "Whether the landing whose grant was given after entry `from` stands failed, said of `steps` whole
   rather than folded one after the other."
  [steps removals from]
  (let [mine (filter #(< from (:seq %)) steps)]
    (boolean (some (fn [e] (and (fails? steps e) (not-any? #(and (before? e %) (clears? removals %)) mine))) mine))))

(deftest a-landing-stands-failed-as-the-times-of-its-steps-say
  (let [seen (atom #{})]
    (doseq [seed (range 1 7)]
      (r/call-in-world
       (fn [w]
         (drained! w :pr-auto)
         (r/commit! w a {:command :open-unit :unit "u" :project "p" :goal "g"} (passed 9 ["y" "z"]))
         (r/commit! w d (r/append {:format :slice-cleared :slice "a" :by :coordinator}))
         (let [granted  (atom nil)                       ; [the grant held, the newest entry when it was given]
               removals (atom [])]
           (r/a-walk w seed 150
                     (fn [rng _]
                       [a (case (int (r/pick rng (range 12)))
                            (0 1) {:command :give-grant :grant :merge :by "nido"}
                            2     {:command :spend-grant :grant :merge}
                            (r/append (r/a-landing-step rng)))])
                     (fn [i]
                       (let [held   (get-in (r/state w a) [:grants :merge :occurrence])
                             steps  (landing-steps w)
                             newest (last steps)
                             _      (when (not= held (first @granted)) (reset! granted [held (:seq newest 0)]))
                             from   (second @granted)
                             new?   (and held newest (< from (:seq newest)) (not= (:seq newest) (:seq (peek @removals))))
                             _      (when (and new? (= :ejected (:step newest))) (swap! removals conj newest))
                             failed (boolean (and held (landing-failed? steps @removals from)))
                             [unit] (:units (first (r/rows w :ws-units {:ws a})))]
                         (when new?
                           (swap! seen conj [(:step newest) (or (fails? steps newest) (clears? @removals newest))]))
                         (is (= failed (:landing-failed? unit)) (str "seed " seed " at " i))
                         (is (= [] (r/differences w rels)) (str "seed " seed " at " i)))))
           (is (empty? (r/undeclared w)))))))
    (testing "the walk met removals and adds that count, and ones told too late to"
      (is (every? @seen [[:ejected true] [:ejected false] [:queued true] [:queued false] [:submitted true] [:refused true]])
          (pr-str @seen)))))
