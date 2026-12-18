(ns nido.libraries.murmur.engine-test
  "The step: early cutoff, fold retraction, tiers and broadcasts, whole positions, what a derivation
   is handed, the materialization policies, explain and staleness, and the keyed operators."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.trace :as trace]
            [nido.libraries.murmur.vocab :as vocab]))

(def checked (:ok (vocab/vocabulary fns/decl)))

(use-fixtures :each (fn [t] (reset! fns/standing-calls []) (reset! fns/fold-calls []) (reset! fns/extract-calls []) (t)))

(defn- fresh
  ([] (fresh checked {}))
  ([v policies]
   (let [lg (log/in-memory v)]
     {:log lg :engine (engine/engine {:log lg :vocab v :policies policies})})))

(defn- tx! [{:keys [log engine]} & changes]
  (let [a (log/append! log (vec changes))]
    (assert (:ok a) (pr-str a))
    (engine/step! engine)))

(defn- rows [{:keys [engine]} rel & [where]] (:ok (engine/read-rel engine rel (or where {}))))
(defn- group [{:keys [engine]} rel gkey] (get-in @(:db engine) [:state :rels rel gkey]))
(defn- deltas [step-result] (:deltas (peek (:ok step-result))))

(defn- unit [s project closed] {:op :assert :rel :unit :key [s] :row {:project project :closed closed}})
(defn- ask [s id open v] {:op :assert :rel :ask :key [s id] :row {:open open :v v}})
(defn- main [project rev] {:op :assert :rel :main :key [project] :row {:rev rev}})

(deftest early-cutoff
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (ask "a" 1 true 5))
    (let [standing-at (:changed-at (:trace (group w :standing ["a"])))
          summary-verified (:verified-at (:trace (group w :summary ["a"])))
          r (tx! w (ask "a" 1 true 6))]
      (testing "the fold below it changed"
        (is (contains? (deltas r) :open-asks)))
      (testing "a group repaired to an equal output emits no delta and keeps its changed-at"
        (is (not (contains? (deltas r) :standing)))
        (is (= standing-at (:changed-at (:trace (group w :standing ["a"])))))
        (is (= 2 (:verified-at (:trace (group w :standing ["a"]))))))
      (testing "and dirties nothing downstream"
        (is (not (contains? (deltas r) :summary)))
        (is (= summary-verified (:verified-at (:trace (group w :summary ["a"])))))))))

(deftest fold-retraction
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (ask "a" 1 true 3) (ask "a" 2 true 7) (ask "a" 3 true 5))
    (is (= #{1 2 3} (set (map second (keys (rows w :open-asks))))))
    (reset! fns/fold-calls [])
    (testing "a retraction on a fold's input is undone by its :retract, not by re-reducing the group"
      (tx! w {:op :retract :rel :ask :key ["a" 2]})
      (is (= [[:retract 2]] @fns/fold-calls))
      (is (= #{1 3} (set (map second (keys (rows w :open-asks)))))))
    (testing "a changed row is its old row retracted and its new row added"
      (reset! fns/fold-calls [])
      (tx! w (ask "a" 3 false 5))
      (is (= [[:retract 3] [:add 3]] @fns/fold-calls))
      (is (= #{1} (set (map second (keys (rows w :open-asks)))))))
    (testing "a :needs-rows fold stays correct under retraction"
      (is (= 5 (:max (get (rows w :max-ask) ["a"]))))
      (tx! w {:op :retract :rel :ask :key ["a" 3]})
      (is (= 3 (:max (get (rows w :max-ask) ["a"]))))
      (tx! w (ask "a" 1 true 9))
      (is (= 9 (:max (get (rows w :max-ask) ["a"]))))
      (tx! w {:op :retract :rel :ask :key ["a" 1]})
      (is (= {} (rows w :max-ask)) "a group whose input is gone holds nothing"))))

(deftest fold-output-by-touched-keys
  (let [w (fresh)]
    (apply tx! w (unit "a" "p" false) (for [i (range 1 41)] (ask "a" i true i)))
    (is (= 40 (count (rows w :open-asks))))
    (reset! fns/extract-calls [])
    (testing "a step extracts and diffs only the output keys its rows touch, whatever else the group holds"
      (let [r (tx! w (ask "a" 7 true 70))]
        (is (= [["a" 7]] @fns/extract-calls))
        (is (= {["a" 7] {:op :changed :change [{:s "a" :id 7 :v 7} {:s "a" :id 7 :v 70}]}}
               (get (deltas r) :open-asks)))))
    (testing "a row leaving touches its key alone"
      (reset! fns/extract-calls [])
      (let [r (tx! w {:op :retract :rel :ask :key ["a" 9]})]
        (is (= [["a" 9]] @fns/extract-calls))
        (is (= #{["a" 9]} (set (keys (get (deltas r) :open-asks)))))
        (is (= 39 (count (rows w :open-asks))))))))

(deftest broadcasts-skip-cold-groups
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (unit "b" "p" false) (main "p" 1))
    (is (= 1 (:rev (get (rows w :standing) ["a"]))))
    (tx! w (unit "a" "p" true))
    (testing "a cold group is handed no broadcast slice"
      (is (nil? (:rev (get (rows w :standing) ["a"]))))
      (is (= #{:unit :asks} (second (last (filter #(= {:s "a"} (first %)) @fns/standing-calls))))))
    (reset! fns/standing-calls [])
    (let [r (tx! w (main "p" 2))]
      (testing "a broadcast's change repairs only hot groups"
        (is (= [{:s "b"}] (map first @fns/standing-calls)))
        (is (= {["b"] {:op :changed :change [{:s "b" :open 0 :unit? true :rev 1}
                                              {:s "b" :open 0 :unit? true :rev 2}]}}
               (:standing (deltas r)))))
      (testing "and its trace records no position for the withheld slice"
        (is (not-any? #(= :main (first %)) (keys (:reads (:trace (group w :standing ["a"]))))))))
    (testing "a fact of the cold group's own repairs it, still without the broadcast"
      (tx! w (ask "a" 1 true 4))
      (is (= {:s "a" :open 1 :unit? true :rev nil} (get (rows w :standing) ["a"]))))
    (testing "its tier waking it hands it the broadcast's current value"
      (tx! w (unit "a" "p" false))
      (is (= 2 (:rev (get (rows w :standing) ["a"])))))))

(deftest a-failed-position-leaves-the-engine-before-it
  (let [{v :ok} (vocab/vocabulary {:base (:base fns/decl)
                                   :derived {:b {:group [:s] :key [:s] :fn `fns/boom :reads {:u {:rel :unit :bounded 1}}}
                                             :n {:group [:s] :key [:s] :fn `fns/summary :reads {:a {:rel :ask :bounded 1}}}}})
        w (fresh v {})]
    (log/append! (:log w) [(ask "a" 1 true 1)])
    (log/append! (:log w) [(unit "a" "p" false)])
    (log/append! (:log w) [(ask "a" 2 true 1)])
    (let [r (engine/step! (:engine w))]
      (is (= {:pos 2 :rel :b :rule :threw} (select-keys (:failed r) [:pos :rel :rule])))
      (is (= [1] (map :pos (:applied r))) "the positions before it applied")
      (is (= 1 (get-in @(:db (:engine w)) [:state :pos])))
      (is (= {} (rows w :b)) "nothing of the failed position is visible"))
    (testing "a slice over its declared bound fails the step, naming the relation and the rule"
      (let [{v :ok} (vocab/vocabulary {:base (:base fns/decl)
                                       :derived {:n {:group [:s] :key [:s] :fn `fns/summary
                                                     :reads {:a {:rel :ask :bounded 1}}}}})
            w (fresh v {})]
        (tx! w (ask "a" 1 true 1))
        (log/append! (:log w) [(ask "a" 2 true 1)])
        (is (= {:pos 2 :rel :n :rule :bound-exceeded}
               (select-keys (:failed (engine/step! (:engine w))) [:pos :rel :rule])))
        (is (= 1 (get-in @(:db (:engine w)) [:state :pos])))))))

(deftest a-derivation-is-handed-its-group-key-and-declared-slices-only
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (ask "a" 1 true 2) (main "p" 3))
    (let [[gkey inputs] (last @fns/standing-calls)]
      (is (= {:s "a"} gkey))
      (is (= #{:unit :asks :main} inputs)))))

(deftest materialization-policies
  (testing "a :lazy group is computed when read, never read as empty, and kept until stale"
    (let [w (fresh checked {:summary {:policy :lazy :evict {:max-groups 1}}})]
      (tx! w (unit "a" "p" false) (unit "b" "p" false) (ask "a" 1 true 1))
      (is (nil? (group w :summary ["a"])) "not computed by the step")
      (is (= {:s "a" :busy true} (get (rows w :summary {:s "a"}) ["a"])))
      (is (some? (group w :summary ["a"])) "kept once read")
      (tx! w {:op :retract :rel :ask :key ["a" 1]})
      (is (= {:s "a" :busy false} (get (rows w :summary {:s "a"}) ["a"])) "computed again once stale")
      (is (= 2 (count (rows w :summary))))
      (is (<= (count (get-in @(:db (:engine w)) [:state :rels :summary])) 1) "evicted down to its bound")))
  (testing "a :none relation is computed when read and never kept"
    (let [w (fresh checked {:summary {:policy :none}})]
      (tx! w (unit "a" "p" false))
      (is (= {["a"] {:s "a" :busy false}} (rows w :summary)))
      (is (nil? (group w :summary ["a"])))))
  (testing "a relation another one reads is maintained whatever its policy"
    (let [w (fresh checked {:standing {:policy :lazy}})]
      (tx! w (unit "a" "p" false))
      (is (some? (group w :standing ["a"])))))
  (testing "the policy is no part of any definition hash"
    (is (= (:hashes checked) (:hashes (:vocab @(:db (:engine (fresh checked {:summary {:policy :none}})))))))))

(deftest explain-and-staleness
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (ask "a" 1 true 2) (main "p" 3))
    (testing "explain answers the rows of each slice the group's derivation read, its tier's included"
      (is (= {:ok {:unit {["a"] {:s "a" :project "p" :closed false}}
                   :asks {["a" 1] {:s "a" :id 1 :v 2}}
                   :main {["p"] {:project "p" :rev 3}}
                   :murmur/tier {}}}
             (trace/explain (:engine w) :standing ["a"]))
          "a hot group: its tier holds no row, and it was handed the broadcast")
      (tx! w (unit "b" "p" true))
      (is (= {:ok {:unit {["b"] {:s "b" :project "p" :closed true}}
                   :asks {}
                   :murmur/tier {["b"] {:s "b" :project "p" :closed true}}}}
             (trace/explain (:engine w) :standing ["b"]))
          "a cold group: the tier row that withheld the broadcast")
      (is (= (set (keys (:reads (:trace (group w :standing ["b"])))))
             #{[:unit [:s] ["b"]] [:open-asks [:s] ["b"]] [:closed [:s] ["b"]]})
          "every slice the trace records, and no other, is one explain answers"))
    (testing "that no row holds at a key"
      (is (= {:absent ["z"]} (trace/explain (:engine w) :standing ["z"]))))
    (testing "a group is stale exactly when a slice it read moved past its trace"
      (let [{t :trace} (group w :standing ["a"])
            moved (get-in @(:db (:engine w)) [:state :moved])
            h (get-in checked [:hashes :standing])]
        (is (not (trace/stale? t moved h)))
        (is (trace/stale? t (assoc moved (key (first (:reads t))) 99) h))
        (is (trace/stale? t moved "another hash"))
        (is (trace/stale? nil moved h))))))

(deftest keyed-operators
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (unit "b" "p" true) (unit "c" "q" false) (main "p" 1))
    (is (= {["p"] {:project "p" :units 2} ["q"] {:project "q" :units 1}} (rows w :by-project)))
    (is (= #{["a"] ["b"] ["c"]} (set (keys (rows w :units)))))
    (is (= #{["p" "a"] ["p" "b"]} (set (keys (rows w :unit-main)))))
    (tx! w {:op :retract :rel :unit :key ["c"]} (main "q" 4))
    (is (= {["p"] {:project "p" :units 2}} (rows w :by-project)) "a group-by retracts its count")
    (is (= #{["a"] ["b"]} (set (keys (rows w :units)))))
    (is (= #{["p" "a"] ["p" "b"]} (set (keys (rows w :unit-main)))))
    (tx! w (unit "c" "q" true))
    (is (= 4 (:rev (get (rows w :unit-main) ["q" "c"]))) "a join row arrives with its left side")))

(deftest anti-join
  (let [w (fresh)]
    (tx! w (unit "a" "p" false) (unit "b" "q" false) (main "p" 1))
    (is (= {["q" "b"] {:s "b" :project "q" :closed false}} (rows w :unit-no-main))
        "the left rows whose join values the right side holds no row at")
    (testing "a right row arriving retracts the left rows it matches"
      (let [r (tx! w (main "q" 2))]
        (is (= {} (rows w :unit-no-main)))
        (is (= {["q" "b"] {:op :removed :before {:s "b" :project "q" :closed false}}}
               (get (deltas r) :unit-no-main))
            "as a removal of the row it answered")))
    (testing "the right side's last row leaving asserts them again"
      (tx! w {:op :retract :rel :main :key ["p"]})
      (is (= #{["p" "a"]} (set (keys (rows w :unit-no-main))))))
    (testing "a left row leaving or arriving moves only its own row"
      (tx! w {:op :retract :rel :unit :key ["a"]} (unit "c" "p" true))
      (is (= #{["p" "c"]} (set (keys (rows w :unit-no-main))))))
    (testing "keyed by its left's key when it declares none"
      (tx! w (ask "z" 1 true 1) (ask "b" 1 true 2))
      (is (= #{["z" 1]} (set (keys (rows w :ask-no-unit)))))
      (tx! w (unit "z" "q" false))
      (is (= {} (rows w :ask-no-unit))))))

(deftest group-by-aggregates-are-kept-apart-from-its-bookkeeping
  (let [v (:ok (vocab/vocabulary {:base (:base fns/decl)
                                  :derived {:g {:group-by {:from :unit :by [:project] :agg {:n :count :by :count}}}}}))
        w (fresh v {})]
    (tx! w (unit "a" "p" false))
    (is (= {["p"] {:project "p" :n 1 :by 1}} (rows w :g)))
    (tx! w {:op :retract :rel :unit :key ["a"]})
    (is (= {} (rows w :g)))))

(deftest a-float-and-the-double-it-equals-are-one-key
  ;; Nine groups and more, so the index and group maps hash their keys rather than compare them.
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :string :g :number}}}
                                  :derived {:t {:group-by {:from :m :by [:g] :agg {:n :count}}}}}))
        w (fresh v {})
        batch (fn [] (let [e (engine/engine {:log (:log w) :vocab v})] (engine/batch! e) (:ok (engine/read-rel e :t))))]
    (apply tx! w (for [i (range 10)] {:op :assert :rel :m :key [(str i)] :row {:g (+ 0.5 i)}}))
    (tx! w {:op :assert :rel :m :key ["f"] :row {:g (float 1.5)}})
    (is (= {:g 1.5 :n 2} (get (rows w :t) [1.5])) "the Float joins the Double's group")
    (is (= 10 (count (rows w :t))))
    (is (= (batch) (rows w :t)) "as recomputing the log gives")
    (is (= {[1.5] {:g 1.5 :n 2}} (rows w :t {:g (float 1.5)})) "a slice asked for by a Float")
    (is (contains? (:ok (trace/explain (:engine w) :t [(float 1.5)])) :from) "explained at a Float key")
    (tx! w {:op :retract :rel :m :key ["f"]})
    (is (= {:g 1.5 :n 1} (get (rows w :t) [1.5])) "and leaves it on retraction")))

(deftest a-group-by-row-is-its-group-key-not-a-kept-row
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :string :g :any}}}
                                  :derived {:t {:group-by {:from :m :by [:g] :agg {:n :count}}}}}))
        w (fresh v {})
        batch (fn [] (let [e (engine/engine {:log (:log w) :vocab v})] (engine/batch! e) (:ok (engine/read-rel e :t))))]
    (tx! w {:op :assert :rel :m :key ["a"] :row {}})
    (tx! w {:op :assert :rel :m :key ["b"] :row {:g nil}})
    (tx! w {:op :retract :rel :m :key ["b"]})
    (is (= {[nil] {:g nil :n 1}} (rows w :t)) "every :by attribute, nil where the rows hold none")
    (is (= (batch) (rows w :t)) "as recomputing the log gives, whichever row arrived last")
    (is (:ok (trace/explain (:engine w) :t [nil])) "and explain reproduces it")))

(deftest a-sum-retracts-exactly
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :string :g :string :x :number}}}
                                  :derived {:t {:group-by {:from :m :by [:g] :agg {:sum [:sum :x]}}}}}))
        w (fresh v {})
        batch (fn [] (let [e (engine/engine {:log (:log w) :vocab v})] (engine/batch! e) (:ok (engine/read-rel e :t))))]
    (tx! w {:op :assert :rel :m :key ["a"] :row {:g "p" :x 1.0e16}} {:op :assert :rel :m :key ["b"] :row {:g "p" :x 1.0}})
    (tx! w {:op :retract :rel :m :key ["a"]})
    (is (= {["p"] {:g "p" :sum 1.0}} (rows w :t)) "the float rounding of the first addition is undone")
    (is (= (batch) (rows w :t)))
    (testing "integers past a long, and decimals, keep their sums exact too"
      (tx! w {:op :assert :rel :m :key ["c"] :row {:g "q" :x Long/MAX_VALUE}} {:op :assert :rel :m :key ["d"] :row {:g "q" :x 1}})
      (tx! w {:op :retract :rel :m :key ["c"]})
      (is (= {:g "q" :sum 1} (get (rows w :t) ["q"])))
      (tx! w {:op :assert :rel :m :key ["e"] :row {:g "r" :x 0.1M}} {:op :assert :rel :m :key ["f"] :row {:g "r" :x 1/4}})
      (tx! w {:op :retract :rel :m :key ["f"]})
      (is (= {:g "r" :sum 0.1M} (get (rows w :t) ["r"])))
      (is (= (batch) (rows w :t))))))

(deftest a-derivation-answering-a-record-fails
  (let [v (:ok (vocab/vocabulary {:base (:base fns/decl)
                                  :derived {:r {:group [:s] :key [:s] :fn `fns/as-record
                                                :reads {:u {:rel :unit :bounded 1}}}}}))
        w (fresh v {})]
    (log/append! (:log w) [(unit "a" "p" false)])
    (is (= :shape (get-in (engine/step! (:engine w)) [:failed :rule])))))

(deftest a-restored-state-is-made-the-state-of-the-policies-given
  (let [w (fresh checked {})
        _ (tx! w (unit "a" "p" false) (ask "a" 1 true 1))
        st (:state @(:db (:engine w)))
        restore (fn [policies] (engine/engine {:log (:log w) :vocab checked :policies policies :state st}))]
    (testing "a relation now :none is no longer kept"
      (let [e (restore {:summary {:policy :none}})]
        (is (not (contains? (get-in @(:db e) [:state :maintained]) :summary)))
        (is (nil? (get-in @(:db e) [:state :rels :summary])))
        (is (= {["a"] {:s "a" :busy true}} (:ok (engine/read-rel e :summary))))))
    (testing "a relation kept lazily before is maintained once restored :eager"
      (let [lazy (fresh checked {:summary {:policy :lazy}})
            _ (tx! lazy (unit "a" "p" false) (ask "a" 1 true 1))
            e (engine/engine {:log (:log lazy) :vocab checked :policies {}
                              :state (:state @(:db (:engine lazy)))})]
        (is (contains? (get-in @(:db e) [:state :maintained]) :summary))
        (is (= {:s "a" :busy true} (get-in @(:db e) [:state :rels :summary ["a"] :out ["a"]])))))))

(defn- entry [s n] {:op :assert :rel :entry :key [s n] :row {:kind :k}})

(deftest an-ordered-fold-is-handed-its-rows-in-order
  (let [v (:ok (vocab/vocabulary fns/ordered-decl))
        w (fresh v {})]
    (testing "one step's rows, in order whatever order they came in"
      (tx! w (unit "a" "p" false) (entry "a" 3) (entry "a" 1) (entry "a" 2))
      (is (= [1 2 3] (:seen (get (rows w :entries-seen) ["a"])))))
    (testing "later steps after them, and no row is kept"
      (tx! w (entry "a" 5))
      (is (= [1 2 3 5] (:seen (get (rows w :entries-seen) ["a"]))))
      (is (nil? (:ms (group w :entries-seen ["a"])))))
    (testing "the accumulator is read whole at an engine value"
      (is (= [1 2 3 5] (engine/fold-accumulator (engine/value (:engine w)) :entries-seen ["a"])))
      (is (nil? (engine/fold-accumulator (engine/value (:engine w)) :entries-seen ["b"])))
      (is (nil? (engine/fold-accumulator (engine/value (:engine w)) :standing ["a"])) "not a fold"))
    (testing "a row ordered before one already handed is refused"
      (let [r (tx! w (entry "a" 4))]
        (is (= :out-of-order (get-in r [:failed :rule])) (pr-str r))))
    (testing "an engine started over the log computes the group in order"
      (let [lg (log/in-memory v)]
        (log/append! lg [(unit "b" "p" false) (entry "b" 2)])
        (log/append! lg [(entry "b" 9) (entry "b" 7)])
        (let [e (engine/engine {:log lg :vocab v :policies {}})]
          (engine/step! e)
          (is (= [2 7 9] (:seen (get (:ok (engine/read-rel e :entries-seen {})) ["b"])))))))))

(deftest an-ordered-fold-refuses-a-tie-and-keeps-its-place
  (testing "an :order value already reached is refused, as a later step or a whole computation would order it differently"
    (let [v2 (:ok (vocab/vocabulary (assoc-in fns/ordered-decl [:derived :entries-seen :fold :order] `fns/entry-kind)))
          w2 (fresh v2 {})]
      (tx! w2 (unit "a" "p" false) (entry "a" 9))
      (is (= :out-of-order (get-in (tx! w2 (entry "a" 1)) [:failed :rule])) "every entry orders at :k")))
  (testing "the place reached survives a persisted state"
    (let [w (fresh (:ok (vocab/vocabulary fns/ordered-decl)) {})]
      (tx! w (unit "a" "p" false) (entry "a" 5))
      (is (= 5 (get-in (engine/persisted (:state @(:db (:engine w)))) [:rels :entries-seen (log/admitted ["a"]) :last]))))))

(deftest an-ordered-fold-reads-only-what-never-retracts
  (is (= :ordered-fold-needs-append-only
         (:refused (vocab/vocabulary
                    (assoc-in fns/decl [:derived :asks-seen]
                              {:group [:s] :key [:s] :reads {:a {:rel :ask}}
                               :fold {:init [] :add `fns/seen-add :retract `fns/seen-add
                                      :extract `fns/seen-extract :order `fns/ask-v}}))))))

(deftest an-ordered-fold-refuses-a-tie-within-a-step-and-a-whole-computation
  (let [v (:ok (vocab/vocabulary (assoc-in fns/ordered-decl [:derived :entries-seen :fold :order] `fns/entry-kind)))]
    (testing "two rows at one :order value in one step"
      (is (= :out-of-order (get-in (tx! (fresh v {}) (unit "a" "p" false) (entry "a" 1) (entry "a" 2)) [:failed :rule]))))
    (testing "and an engine computing them whole from the log"
      (let [lg (log/in-memory v)]
        (log/append! lg [(unit "a" "p" false) (entry "a" 1)])
        (log/append! lg [(entry "a" 2)])
        (let [r (engine/step! (engine/engine {:log lg :vocab v :policies {}}))]
          (is (= :out-of-order (get-in r [:failed :rule])) (pr-str r)))))))

(deftest a-select-keeps-a-group-only-for-a-row-it-admits
  (let [w (fresh)
        groups (fn [rel] (set (keys (get-in @(:db (:engine w)) [:state :rels rel]))))]
    (tx! w (unit "a" "p" true) (unit "b" "p" false) (unit "c" "p" false))
    (testing "a refused row holds no group"
      (is (= #{["a"]} (groups :closed)))
      (is (= #{["b"] ["c"]} (groups :live))))
    (testing "a row the predicate comes to admit gains a group; one it comes to refuse loses it"
      (tx! w (unit "b" "p" true))
      (is (= #{["a"] ["b"]} (groups :closed)))
      (is (= #{["c"]} (groups :live)))
      (is (= #{["a"] ["b"]} (set (map (comp vector :s) (vals (rows w :closed)))))))
    (testing "a row leaving its input takes its group"
      (tx! w {:op :retract :rel :unit :key ["a"]})
      (is (= #{["b"]} (groups :closed)))
      (is (= #{["b"] ["c"]} (set (keys (rows w :units))))))))

(deftest a-union-of-base-relations-passes-through-holding-no-group
  (let [w (fresh)
        entry (fn [s n] {:op :assert :rel :entry :key [s n] :row {:kind :note}})
        mark (fn [s n] {:op :assert :rel :mark :key [s n] :row {}})]
    (is (= [:entry :mark] (get-in checked [:plans :history :pass-through])))
    (let [r (tx! w (entry "a" 1) (mark "a" 10) (entry "b" 2))]
      (testing "the inputs' deltas are the union's"
        (is (= #{["a" 1] ["a" 10] ["b" 2]} (set (keys (:history (deltas r))))))))
    (testing "it holds no group, and its rows are its inputs'"
      (is (empty? (get-in @(:db (:engine w)) [:state :rels :history])))
      (is (= #{["a" 1] ["a" 10] ["b" 2]} (set (keys (rows w :history)))))
      (is (= {["a" 10] {:s "a" :n 10}} (rows w :history {:s "a" :n 10}))))
    (testing "a fold over it is folded from the deltas"
      (is (= {["a"] {:s "a" :count 2} ["b"] {:s "b" :count 1}} (rows w :history-count))))
    (testing "two inputs holding one key fail the step, as a union's group would"
      (is (= {:rel :history :rule :duplicate-key}
             (select-keys (:failed (tx! w (mark "b" 2))) [:rel :rule]))))))

(deftest a-pass-through-union-answers-its-inputs-rows-under-any-policy
  (doseq [policy [:eager :lazy :none]]
    (let [v (:ok (vocab/vocabulary (update fns/decl :derived dissoc :history-count)))
          w (fresh v {:history {:policy policy}})]
      (tx! w (entry "a" 1) {:op :assert :rel :mark :key ["a" 2] :row {}})
      (is (= #{["a" 1] ["a" 2]} (set (keys (rows w :history)))) (str policy))
      (is (= :duplicate-key (get-in (tx! w {:op :assert :rel :mark :key ["a" 1] :row {}}) [:failed :rule])) (str policy)))))

(deftest a-key-may-leave-one-input-of-a-pass-through-union-for-another
  (let [attrs {:k :string :v :int}
        v (:ok (vocab/vocabulary {:base {:a {:key [:k] :attrs attrs} :b {:key [:k] :attrs attrs}}
                                  :derived {:u {:union [:a :b] :key [:k]}
                                            :n {:group-by {:from :u :by [:v] :agg {:n :count}}}}}))
        w (fresh v {})]
    (tx! w {:op :assert :rel :a :key ["x"] :row {:v 1}})
    (let [r (tx! w {:op :assert :rel :b :key ["x"] :row {:v 2}} {:op :retract :rel :a :key ["x"]})]
      (is (= {["x"] {:op :changed :change [{:k "x" :v 1} {:k "x" :v 2}]}} (:u (deltas r)))))
    (is (= {[2] {:v 2 :n 1}} (rows w :n)))
    (testing "holding the row it held, it has no entry"
      (is (not (contains? (deltas (tx! w {:op :retract :rel :b :key ["x"]} {:op :assert :rel :a :key ["x"] :row {:v 2}})) :u))))))

(deftest a-union-whose-inputs-order-its-key-otherwise-holds-groups
  (let [v (:ok (vocab/vocabulary {:base {:a {:key [:x :y] :attrs {:x :string :y :string}}
                                         :b {:key [:y :x] :attrs {:x :string :y :string}}}
                                  :derived {:u {:union [:a :b] :key [:x :y]}}}))
        w (fresh v {})]
    (is (nil? (get-in v [:plans :u :pass-through])))
    (tx! w {:op :assert :rel :b :key ["2" "1"] :row {}})
    (is (= #{["1" "2"]} (set (keys (rows w :u)))))
    (is (= :duplicate-key (get-in (tx! w {:op :assert :rel :a :key ["1" "2"] :row {}}) [:failed :rule])))))
