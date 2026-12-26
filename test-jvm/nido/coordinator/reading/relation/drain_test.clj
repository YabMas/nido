(ns nido.coordinator.reading.relation.drain-test
  "Where drains and their slices stand, as the relations hold it, against the readings asked over the
   whole ledgers."
  (:require
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing]]
   [nido.test.relations :as r]))

(def ^:private d "p/d")
(def ^:private a "p/a")
(def ^:private b "p/b")
(def ^:private rels [:slice-position :drain-position :open-slice])

(def ^:private recipe {:steps ["s"] :ready-gates ["g"] :standing-orders [] :counter {:command "c"}})

(defn- drained!
  "A drain with its claim approved, a recipe and a census, and two slices of it: `a`, whose plan rests on
   `b`'s. The slices land as `landing` says, by pushing main where it is not given."
  [w & [landing]]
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
    (r/commit! w k (r/born "p" {:qa nil :landing (or landing :push-main)})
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
         (let [row (get-in (first (r/rows w :board-row {:ws d})) [:entry :row])]
           (is (= (some? at) (boolean (get-in row [:status :needs-you]))))
           (when at (is (= at (get-in row [:position :at]))))
           (is (= (if at [["d" :ask]] []) (map (juxt :about :kind) (r/rows w :project-gate {:project "p"}))))
           (is (= (if at [1] []) (map :n (r/rows w :gate-tally {:project "p"})))))
         (is (= [] (r/differences w)))))
     (is (empty? (r/undeclared w))))))

(defn- a-word [rng w]
  (let [slice (r/pick rng ["a" "b"])
        k     (str "p/" slice)
        plan  (r/pick rng [8 9])]
    (case (int (r/pick rng (range 14)))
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

(deftest a-drain-and-its-slices-stand-as-the-readings-say-whatever-is-written
  (doseq [seed [1 2 3 4]]
    (r/call-in-world
     (fn [w]
       (drained! w)
       (let [seen (atom #{})]
         (r/a-walk w seed 150 a-word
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
