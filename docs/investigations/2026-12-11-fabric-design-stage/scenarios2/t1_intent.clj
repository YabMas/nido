;; T1 — the Done-when reaches the design through obligations. Each part reaches every element the
;; workstream links until the designer says it is not that element's; a fulfilment justification
;; says which design claims meet it. A small intent change re-asks one justification; a new part
;; goes to the designer; a broken design claim shows which part is at risk.
(require '[sim.h2 :as h] '[sim.fixture :as f])
(h/start! "t1-intent" (first *command-line-args*) (keyword (or (System/getenv "SIM_HOME") "canvas")))
(f/code!)
(h/intent! "w1" {:goal-doc "A person sees the runs nido holds"
                 :done-when ["runs without an id never show" "a new run starts as new" "the board lists runs"]})
(f/affirm! "w1" ["sim.store" "sim.board"])
(h/intent! "w1" {:serves {"store" [1 2] "board" [3]}
                 :argue {["store" 1] ["runs-ids"] ["store" 2] ["add-new"] ["board" 3] ["board-lists"]}})
(h/step! "w1" "designed: claims, forms and three fulfilment arguments to judge"
         {:judge-truth ["add-new" "board-lists" "runs-ids"] :judge-just ["w1:fulfils-board-3" "w1:fulfils-store-1" "w1:fulfils-store-2"]
          :designer [] :cleared? false})
(h/round! "w1")
(h/step! "w1" "one round: everything met" {:judge [] :designer [] :cleared? true
                                           :obligations (fn [m] (and (= 3 (count m)) (every? #{:live} (vals m))))})
(h/intent! "w1" {:done-when ["runs without an id never show" "a new run starts as queued" "the board lists runs"]})
(h/step! "w1" "part 2 reworded: only its argument is asked" {:judge ["w1:fulfils-store-2"] :designer [] :cleared? false})
(h/round! "w1" :verdicts {"w1:fulfils-store-2" :fails})
(h/step! "w1" "the argument no longer holds: the designer" {:judge [] :designer ["w1:fulfils-store-2"]})
(h/code! "sim/store.clj" (clojure.string/replace f/store ":new)))" ":queued)))"))
(h/design! {:claims {"add-new" nil
                     "add-queued" {:doc "add stores a run as :queued unless it says otherwise." :owner "store" :reads ["store-add"]}}})
(h/intent! "w1" {:argue {["store" 1] ["runs-ids"] ["store" 2] ["add-queued"] ["board" 3] ["board-lists"]}})
(h/step! "w1" "redesigned: the new claim and its argument, nothing else"
         {:judge ["add-queued" "w1:fulfils-store-2"] :judge-truth ["add-queued"] :designer []})
(h/round! "w1")
(h/step! "w1" "reconverged" {:judge [] :designer [] :cleared? true})
(h/intent! "w1" {:done-when ["runs without an id never show" "a new run starts as queued" "the board lists runs" "a run can be cleared"]})
(h/step! "w1" "a new part: nothing serves it, the designer places it; nothing else moves"
         {:judge [] :designer ["w1:part-4"] :cleared? false})
(def store2 (str (clojure.string/replace f/store ":new)))" ":queued)))") "(defn clear [db] (assoc db :runs []))\n"))
(h/code! "sim/store.clj" store2)
(h/design! {:elements {"store" {:doc "The run store." :code "sim.store" :children ["store-runs" "store-add" "store-clear"]}
                       "store-clear" {:doc "clear: forget every run." :code "sim.store/clear"}}
            :claims {"clear-empties" {:doc "After clear, runs returns nothing." :owner "store" :reads ["store-clear" "store-runs"]}}})
(h/intent! "w1" {:serves {"store" [1 2 4] "board" [3]}
                 :argue {["store" 1] ["runs-ids"] ["store" 2] ["add-queued"] ["board" 3] ["board-lists"] ["store" 4] ["clear-empties"]}})
(h/step! "w1" "placed on the store with a new operation and claim: only those are asked"
         {:judge ["clear-empties" "w1:fulfils-store-4"] :designer []})
(h/round! "w1")
(h/step! "w1" "reconverged with the new part" {:judge [] :designer [] :cleared? true})
(h/code! "sim/store.clj" (clojure.string/replace store2 "(some? (:id r))" "true"))
(h/round! "w1" :verdicts {"runs-ids" :fails})
(h/step! "w1" "code breaks runs-ids: only part 1 is at risk"
         {:judge ["runs-ids"] :cleared? false
          :obligations (fn [m] (= {:due 1 :live 3} (frequencies (vals m))))})
(h/report! (str (first *command-line-args*) "/report.edn"))
