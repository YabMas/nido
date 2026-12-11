(ns nido.review.merge-test
  "A merge derives the parent's next design from its own and the child's envisioned designs,
   combining their design deltas by name and naming every conflict, and a parent is given a merged
   design only while none stands — whichever path appends it."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.fork :as fork]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.review.merge :as unit-merge]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private totals {:doc "Sums an order's lines." :code "shop.totals"})
(def ^:private store  {:doc "Stores a total." :code "shop.store"})
(def ^:private one-path {:doc "Totals are summed on one path." :owner "totals" :reads ["totals"]})

(defn- a-design [intent-seq scope delta & {:as more}]
  (merge (cond-> {:format :design :envisioned true :intent {:seq intent-seq} :summary "s"
                  :scope scope
                  :serves {"totals" [1]}
                  :argue [{:element "totals" :part 1 :premises ["one-path"] :because "b"}]}
           delta (assoc :design delta))
         more))

(defn- add! [ws-id kind record]
  (ws/append-entry! :brian ws-id {:kind kind} (pr-str record))
  (:seq (ws/latest-entry :brian ws-id kind)))

(defn- clear! [id d]
  (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                       (pr-str {:format :design-cleared :design {:seq d}
                                :fabric {:fukan "pin" :records 0} :claims []})))

(def ^:private base-delta {:elements {"totals" totals} :claims {"one-path" one-path}})

(defn- parent-and-child
  "A parent: intent 1, design 2 (cleared at 3); and a child forked from it: intent 1, fork 2."
  []
  (let [p (:id (ws/create! :brian {:external-refs []}))]
    (add! p :intent {:format :intent :goal "one summing path" :done-when ["totals agree"]})
    (add! p :design (a-design 1 ["shop.totals"] base-delta))
    (clear! p 2)
    [p (:id (fork/fork! :brian p {:goal "store totals once" :done-when ["one stored total"]}))]))

(defn- parent-restates! [p delta]
  (add! p :design (a-design 1 ["shop.totals"] delta :supersedes {:seq 2 :why "the parent moved on"})))

(defn- child-designs! [c delta]
  (add! c :design (a-design 1 ["shop.store"] delta)))

(deftest a-change-only-the-child-made-merges-and-the-parent-carries-the-rest
  (with-tmp
    (fn [_]
      (let [[p c] (parent-and-child)
            _     (parent-restates! p (assoc-in base-delta [:claims "rounded"]
                                                {:doc "A total is rounded once." :owner "totals" :reads ["totals"]}))
            cd    (child-designs! c {:elements {"store" store}})
            prop  (unit-merge/proposal :brian c)
            d     (:design prop)]
        (is (= [] (:conflicts prop)))
        (testing "the merged design is the parent's current one, superseded, naming the child it combined"
          (is (true? (:envisioned d)))
          (is (= {:seq 1} (:intent d)))
          (is (= {"totals" [1]} (:serves d)))
          (is (= 4 (get-in d [:supersedes :seq])))
          (is (= {:ws-id c :design {:seq cd}} (:merges d))))
        (testing "with both scopes, and each side's change in its delta"
          (is (= ["shop.totals" "shop.store"] (:scope d)))
          (is (= #{"totals" "store"} (set (keys (get-in d [:design :elements])))))
          (is (= #{"one-path" "rounded"} (set (keys (get-in d [:design :claims]))))))
        (testing "appended, it is the parent's design, owing its convergence"
          (let [{:keys [appended]} (unit-merge/merge! :brian c {:summary "the child's storage comes home"})]
            (is (some? appended))
            (is (= "the child's storage comes home"
                   (:summary (ws/latest-entry :brian p :design))))))))))

(deftest each-kind-of-conflict-is-named-and-nothing-is-appended
  (with-tmp
    (fn [_]
      (let [[p c] (parent-and-child)
            ds    #(count (ws/entries-of :brian p :design))]
        (child-designs! c {:claims {"one-path" nil}
                           :elements {"totals" (assoc totals :doc "Sums and rounds.")}})
        (parent-restates! p (-> base-delta
                                (assoc-in [:claims "one-path"] (assoc one-path :doc "Two paths."))
                                (assoc-in [:elements "totals"] (assoc totals :doc "Only sums."))))
        (let [before (ds)
              {:keys [proposal appended]} (unit-merge/merge! :brian c nil)]
          (is (nil? appended))
          (is (= before (ds)) "nothing is appended while a conflict stands")
          (is (= #{{:kind :claim-diverged :names ["one-path"]}
                   {:kind :element-diverged :names ["totals"]}}
                 (set (:conflicts proposal))))
          (let [text (unit-merge/conflicts-text proposal)]
            (is (str/includes? text "a claim each side changed differently: one-path"))
            (is (str/includes? text "an element each side changed differently: totals"))))))))

(deftest a-design-from-before-the-design-stage-is-refused-by-entry
  (with-tmp
    (fn [_]
      (let [[_ c] (parent-and-child)]
        (testing "a child holding no design yet has nothing to merge"
          (let [e (try (unit-merge/proposal :brian c) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :merge (:refused (ex-data e))))
            (is (str/includes? (ex-message e) "holds no design to merge"))))
        (testing "a design that is not envisioned is named, to be envisioned again"
          (let [cd (child-designs! c {:elements {"store" store}})
                governing standing/governing-design]
            (with-redefs [standing/governing-design (fn [project ws-id]
                                                      (cond-> (governing project ws-id)
                                                        (= c ws-id) (dissoc :envisioned)))]
              (let [e (try (unit-merge/proposal :brian c) nil
                           (catch clojure.lang.ExceptionInfo e e))]
                (is (= :merge (:refused (ex-data e))))
                (is (= cd (:seq (ex-data e))))
                (is (str/includes? (ex-message e) "envision it again"))))))))))

(deftest only-what-is-worded-may-be-authored
  (with-tmp
    (fn [_]
      (let [[_ c] (parent-and-child)
            _     (child-designs! c {:elements {"store" store}})
            e     (try (unit-merge/merge! :brian c {:scope ["anything"]}) nil
                       (catch clojure.lang.ExceptionInfo e e))]
        (is (= :merge (:refused (ex-data e))))
        (is (str/includes? (ex-message e) "derived"))))))

(deftest a-child-forked-in-an-earlier-generation-is-refused
  (with-tmp
    (fn [_]
      (let [[_ c] (parent-and-child)
            _     (child-designs! c {:elements {"store" store}})
            gen   generation/current]
        (with-redefs [generation/current (fn [entries] (if (some #(= :fork (:kind %)) entries) (gen entries) 2))]
          (let [e (try (unit-merge/proposal :brian c) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :merge (:refused (ex-data e))))
            (is (= {:generation 1 :current 2} (select-keys (ex-data e) [:generation :current])))))))))

(deftest the-ledger-appends-a-merged-design-only-as-the-combination
  (with-tmp
    (fn [_]
      (let [[p c]  (parent-and-child)
            cd     (child-designs! c {:elements {"store" store}})
            append #(try (ws/append-entry! :brian p {:kind :design} (pr-str %)) nil
                         (catch clojure.lang.ExceptionInfo e (ex-message e)))
            merged (fn [delta merges]
                     (a-design 1 ["shop.totals" "shop.store"] delta
                               :supersedes {:seq 2 :why "merge"} :merges merges))]
        (is (str/includes? (str (append (merged base-delta {:ws-id c :design {:seq cd}})))
                           "not the combination")
            "a design claiming to merge the child while leaving its change out")
        (is (str/includes? (str (append (merged (assoc-in base-delta [:elements "store"] store)
                                                {:ws-id p :design {:seq 2}})))
                           "no fork of")
            "a merge names a child of this workstream")
        (is (nil? (append (merged (assoc-in base-delta [:elements "store"] store)
                                  {:ws-id c :design {:seq cd}})))
            "and a design whose delta is the combination is accepted")))))
