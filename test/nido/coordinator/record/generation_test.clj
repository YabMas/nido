(ns nido.coordinator.record.generation-test
  "A workstream's ledger read as generations: which entry belongs to which, what the current span
   holds, which design governs it and which ids it fixes — and the appends that hold to them."
  (:require
   [nido.test.old-records :as old-records]
   [nido.coordinator.record.history :as history]
 [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.reading.ledger :as reading-ledger]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (f))
         (finally (fs/delete-tree tmp)))))

(def ^:private a-baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "order totalling" :bounded-by "money on an order" :shape "one summing path"
   :model {:elements [{:id "agg" :sort :module :hides "the summing order" :interface "a total"}]
           :claims [{:id "c1" :about ["agg"] :statement "the aggregate is the only summing path"
                     :falsified-by "a second path that sums lines" :evidence {:by :round}
                     :read-at ["src/a.clj:1"]}]}
   :read ["src/a.clj"]})

(defn- a-design
  "A design over the baseline at `b` marking `marked` generation-defining, with `extra` merged in.
   Every marked id is an element of its model."
  [b marked & {:as extra}]
  (let [marked (set marked)
        ids    (into ["agg"] (sort (disj marked "agg")))]
    (merge {:format :design :strata [] :summary "s" :shape "sh"
            :model {:elements (mapv #(cond-> {:id % :sort :module}
                                       (not= "agg" %) (assoc :hides "its part" :interface "its part")
                                       (marked %) (assoc :defines-generation true))
                                    ids)
                    :claims [{:id "one-summing-path" :about ["agg"] :statement "one summing path"
                              :falsified-by "a second path" :evidence {:by :round}}]}
            :standing {:relation :conforms}
            :baseline {:seq b :relation :within}
            :intent {:seq 1} :effort :S}
           extra)))

(def ^:private seat {:as :seat :seat "agg" :session "ws--agg"})

(defn- ledger
  "A workstream holding an intent (1), a baseline (2) and its review (3). Returns
   [id add stamped w] — add and stamped append and return the new entry's seq."
  []
  (let [id      (:id (ws/create! :brian {:external-refs []}))
        seq-now #(count (:entries (ws/read-ws :brian id)))
        add     (fn [kind record] (if (= :design-decision kind) (ws/append-entry! :brian id {:kind :design-decision} (pr-str record)) (ws/append-entry! :brian id {:kind kind} (pr-str record))) (seq-now))
        stamped (fn [record] (ws/append-stamped! :brian id record) (seq-now))]
    (add :intent {:format :intent :goal "g" :done-when ["d"]})
    (add :baseline a-baseline)
    (add :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "ok"})
    [id add stamped #(ws/read-ws :brian id)]))

(defn- recut!
  "A tension raised by the seat, and a re-cut by a person raised from it. Returns the re-cut's seq."
  [stamped ids]
  (let [t (stamped {:format :tension :by seat :to :conductor :about ["agg"] :statement "two secrets"})]
    (stamped {:format :recut :by {:as :person} :ids ids :why "split the aggregate"
              :tensions [{:seq t}]})))

(defn- clear!
  "A proceeding decision round on the design at `d` of workstream `id`, and the clearance it
   earns, written at the position it compares. Returns the clearance's seq."
  [id d]
  (ws/append-entry! :brian id {:kind :design-decision}
                    (pr-str {:format :design-decision :recommend :proceed :design-seq d
                             :reason "r" :asks "worth it?"
                             :checks [{:check :relation-honest :status :held :note "n"}]}))
  (let [at (count (:entries (ws/read-ws :brian id)))]
    (ws/append-entry-at! :brian id at {:kind :design-cleared}
                         (pr-str {:format :design-cleared :design {:seq d}}))
    (inc at)))

(deftest a-ledger-with-no-generation-is-wholly-its-first
  (with-tmp
    (fn []
      (let [[_ add _ w] (ledger)
            d (add :design (a-design 2 []))]
        (is (= 1 (generation/current (:entries (w)))))
        (is (= 1 (generation/generation-of (:entries (w)) d)))
        (is (nil? (generation/generation-of (:entries (w)) 1)) "an intent belongs to none")
        (is (nil? (generation/generation-of (:entries (w)) 2)) "nor a baseline")
        (is (nil? (generation/generation-of (:entries (w)) 3)) "nor its review")
        (is (= d (generation/current-design (w))))
        (is (nil? (generation/fixed-ids (w))) "nothing marked, nothing fixed")))))

(deftest a-first-generation-fixes-its-ids-when-a-marking-design-is-cleared
  (with-tmp
    (fn []
      (let [[_ add _ w] (ledger)
            d (add :design (a-design 2 ["agg"]))]
        (is (nil? (generation/fixed-ids (w))) "a draft's marks bind nothing")
        (is (= #{"agg"} (generation/defining-ids (ws/entry-at-seq :brian (:id (w)) d))))
        (clear! (:id (w)) d)
        (is (= #{"agg"} (generation/fixed-ids (w))))
        (testing "a later design of the generation is held to them"
          (is (thrown-with-msg? Exception #"fixed its generation-defining ids"
                                (add :design (a-design 2 ["agg" "split"] :supersedes {:seq d :why "re-marked"}))))
          (is (thrown-with-msg? Exception #"marks none"
                                (add :design (a-design 2 [] :supersedes {:seq d :why "re-marked"}))))
          (is (pos? (add :design (a-design 2 ["agg"] :supersedes {:seq d :why "re-marked"})))))))))

(deftest the-design-that-fixes-a-generation-is-read-within-its-span
  (with-tmp
    (fn []
      (let [[id add stamped w] (ledger)
            d1 (add :design (a-design 2 ["agg"]))]
        (is (nil? (generation/fixing-design (w))) "a draft fixes nothing")
        (clear! id d1)
        (is (= d1 (generation/fixing-design (w))))
        (let [d2 (add :design (a-design 2 ["agg"] :supersedes {:seq d1 :why "amended"}))]
          (clear! id d2)
          (is (= d1 (generation/fixing-design (w))) "an amendment is held to the design that fixed them"))
        (let [r (recut! stamped ["agg" "split"])]
          (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "split it"
                                          :ids ["agg" "split"] :base-rev "abc"})
          (is (nil? (generation/fixing-design (w))) "no design of the closed generation fixes the open one"))))))

(deftest the-generic-appends-refuse-the-stamped-kinds
  (with-tmp
    (fn []
      (let [[id add] (ledger)]
        (doseq [r [{:format :tension :by seat :to :conductor :about ["agg"] :statement "s"}
                   {:format :recut :by {:as :person} :ids ["agg"] :why "w"}]]
          (is (thrown-with-msg? Exception #"append-stamped!" (add (:format r) r))))
        (is (thrown? Exception (ws/check-entry :brian id {:kind :tension}
                                               (pr-str {:format :tension :by seat :to :conductor
                                                        :about ["agg"] :statement "s"}))))))))

(deftest an-accord-names-a-tension
  (with-tmp
    (fn []
      (let [[_ _ stamped] (ledger)]
        (is (thrown-with-msg? Exception #"expected :tension"
                              (stamped {:format :accord :by seat :tension {:seq 2} :terms "t"})))
        (let [t (stamped {:format :tension :by seat :to :conductor :about ["agg"] :statement "s"})]
          (is (pos? (stamped {:format :accord :by {:as :conductor :session "c"}
                              :tension {:seq t} :terms "t"}))))))))

(deftest opening-a-generation-starts-a-new-span
  (with-tmp
    (fn []
      (let [[id add stamped w] (ledger)
            d1 (add :design (a-design 2 ["agg"]))
            _  (clear! id d1)
            r  (recut! stamped ["agg" "split"])
            _  (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "split it"
                                               :ids ["agg" "split"] :base-rev "abc"})
            g  (count (:entries (w)))
            entries (:entries (w))]
        (is (= 2 (generation/current entries)))
        (is (= 2 (generation/generation-of entries g)) "a :generation belongs to the one it opens")
        (is (= 1 (generation/generation-of entries r)))
        (is (= g (:seq (generation/opened-by entries))))
        (is (= [1 2 3 g] (mapv :seq (generation/current-span entries)))
            "the span holds what belongs to none, and nothing of the first generation")
        (is (nil? (generation/current-design (w))) "no design governs a span that holds none")
        (is (= d1 (generation/closed-design (w) g)))
        (is (= #{"agg" "split"} (generation/fixed-ids (w))))
        (testing "the first design supersedes the design that governed the generation before"
          (is (thrown-with-msg? Exception #"supersedes the design that governed"
                                (add :design (a-design 2 ["agg" "split"]))))
          (is (thrown-with-msg? Exception #"fixed its generation-defining ids"
                                (add :design (a-design 2 ["agg"] :supersedes {:seq d1 :why "re-cut"}))))
          (let [d2 (add :design (a-design 2 ["agg" "split"] :supersedes {:seq d1 :why "re-cut"}))]
            (is (= d2 (generation/current-design (w))))
            (testing "and nothing else of the first generation may be cited"
              (is (thrown-with-msg? Exception #"cites entry .*, of generation 1"
                                    (add :design-decision {:format :design-decision :recommend :proceed
                                                           :design-seq d1 :reason "r" :asks "worth it?"
                                                           :checks [{:check :relation-honest
                                                                     :status :held :note "n"}]}))))))))))

(deftest a-retracted-baseline-belongs-to-every-generation
  (with-tmp
    (fn []
      (let [[id add stamped w] (ledger)
            _ (add :design (a-design 2 []))
            r (recut! stamped ["agg"])
            _ (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "w"
                                              :ids ["agg"] :base-rev "r"})
            x (add :retraction {:format :retraction :retracts {:seq 2} :because "wrong survey" :evidence ["src/a.clj:1"]})]
        (is (nil? (generation/generation-of (:entries (w)) x)))
        (is (some #(= x (:seq %)) (generation/current-span (:entries (w)))))))))

(deftest a-citation-naming-its-own-workstream-is-held-to-the-generation
  (with-tmp
    (fn []
      (let [[id add stamped w] (ledger)
            d1 (add :design (a-design 2 ["agg"]))
            r  (recut! stamped ["agg" "split"])
            _  (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "split it"
                                               :ids ["agg" "split"] :base-rev "abc"})
            check #(#'ws/check-generation-citations! (w) %1 (pr-str %2))]
        (is (thrown-with-msg? Exception #"cites entry .*, of generation 1"
                              (check :design-decision {:overturns [{:id "c1" :seq d1 :ws-id id}]}))
            "a reference carrying this workstream's own :ws-id is one of this ledger's")
        (is (nil? (check :design-decision {:overturns [{:id "c1" :seq d1 :ws-id "another-ws"}]}))
            "one carrying another workstream's names another ledger")
        (is (thrown-with-msg? Exception #"cites entry .*, of generation 1"
                              (check :findings {:format :findings :round 1 :between-phases d1 :items []}))
            "the design a findings round names under :between-phases is a citation")))))

(deftest a-citation-under-any-key-is-held-to-the-generation
  (with-tmp
    (fn []
      (let [[id add stamped w] (ledger)
            b1     (add :blocker {:format :blocker :needs "which one?"
                                  :summary "s" :recommendation "r" :after "a"})
            r      (recut! stamped ["agg"])
            _      (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "w"
                                                  :ids ["agg"] :base-rev "r"})
            b2     (add :blocker {:format :blocker :needs "and now?"
                                  :summary "s" :recommendation "r" :after "a"})
            hold   (fn [n] {:format :conduct-decision :hand-back "h" :position :blocked :by :conductor
                            :decision [:hold {:blocker n}]})
            check  #(#'ws/check-generation-citations! (w) %1 (pr-str %2))
            crosses #"cites entry .*, of generation 1"]
        (testing "a hold's blocker, through the append itself"
          (is (thrown-with-msg? Exception crosses (stamped (hold b1))))
          (is (pos? (stamped (hold b2)))))
        (testing "the answers a design run's questions are settled or ordered by"
          (doseq [[kind record] [[:blocker {:design-ask {:ordered-questions [{:id "q1" :answer b1}]}}]
                                 [:design-decision {:settled-questions [{:id "q1" :settled-by b1}]}]
                                 [:design-decision {:settled-questions [{:id "q1" :settled-by b2 :applied-in b1}]}]
                                 [:design {:held-changes [{:as :applies-answer :answer b1}]}]]]
            (is (thrown-with-msg? Exception crosses (check kind record)) (pr-str record))))
        (testing "a drain's records name its own entries"
          (doseq [[kind record] [[:slice-planned {:rests-on [b2 b1] :census b2}]
                                 [:slice-planned {:rests-on [] :census b1}]
                                 [:slice-started {:plan b1 :ws-id "another-ws"}]
                                 [:moved {:from b2 :to {:plan b1}}]
                                 [:misfit-answered {:misfit b2 :answer {:as :moved :move b1}}]
                                 [:recipe {:proposal b1}]]]
            (is (thrown-with-msg? Exception crosses (check kind record)) (pr-str record))))
        (testing "and a number that names another ledger's entry, or none, is no citation of this one"
          (doseq [[kind record] [[:slice {:drain "another-ws" :recipe b1 :plan b1}]
                                 [:slice-rebased {:recipe b1}]
                                 [:qa-plan {:batch {:plan b1}}]
                                 [:tension {:to b1}]]]
            (is (nil? (check kind record)) (pr-str record))))))))

(deftest a-retired-generations-decisions-do-not-hold-up-a-clearance
  (with-tmp
    (fn []
      (let [[id add stamped w] (ledger)
            decide (fn [d] (add :design-decision {:format :design-decision :recommend :proceed
                                                  :design-seq d :reason "r" :asks "worth it?"
                                                  :checks [{:check :relation-honest :status :held :note "n"}]}))
            d1 (add :design (a-design 2 ["agg"]))
            x1 (decide d1)
            r  (recut! stamped ["agg"])
            _  (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "w"
                                              :ids ["agg"] :base-rev "r"})
            d2 (add :design (a-design 2 ["agg"] :supersedes {:seq d1 :why "re-cut"}))
            _  (decide d2)
            row (some #(when (= x1 (:seq %)) %) (:entries (w)))]
        (history/rewrite! :brian id x1 "{:not")
        (is (nil? (#'ws/check-clearance-owed! (w) :design-cleared
                                              (pr-str {:format :design-cleared :design {:seq d2}})))
            "an unreadable decision of the generation before is not one this clearance rests on")))))

(defn- quadratic-span
  "The span read the plain way — each row's generation counted afresh — to hold the one-pass read
   to."
  [entries g]
  (let [ops      (->> entries (filter #(= :generation (:kind %))) (map :seq) sort)
        gen-at   (fn [n] (inc (count (filter #(<= % n) ops))))
        kind-at  (fn [n] (:kind (some #(when (= n (:seq %)) %) entries)))
        free     #{:intent :baseline :baseline-review}
        spanless (fn [row] (or (free (:kind row))
                               (and (= :retraction (:kind row)) (free (kind-at (:retracts row))))))]
    (filterv #(or (spanless %) (= g (gen-at (:seq %)))) entries)))

(deftest the-current-span-is-every-generations-span-read-in-one-pass
  (let [kinds [:intent :baseline :baseline-review :design :generation :design-decision :retraction :notion-status]
        rng   (java.util.Random. 7)]
    (dotimes [_ 300]
      (let [n       (.nextInt rng 40)
            entries (vec (for [i (range 1 (inc n))
                               :let [k (nth kinds (.nextInt rng (count kinds)))]]
                           (cond-> {:seq i :kind k}
                             (= :retraction k) (assoc :retracts (inc (.nextInt rng (max 1 n)))))))
            gens    (inc (count (filter #(= :generation (:kind %)) entries)))]
        (is (= (quadratic-span entries gens) (generation/current-span entries)) (pr-str entries))
        (doseq [g (range 0 (+ 2 gens))]
          (is (= (quadratic-span entries g) (#'reading-ledger/span-of entries g)) (pr-str [g entries])))))))

(deftest a-long-ledger-reads-its-span-in-linear-time
  (let [entries (vec (for [i (range 1 20001)]
                       {:seq i :kind (if (zero? (mod i 5000)) :generation :notion-status)}))
        t       (System/nanoTime)]
    (is (= 1 (count (generation/current-span entries))))
    ;; A quadratic read of 20k rows takes tens of seconds; 5s leaves room for a loaded suite.
    (is (< (/ (- (System/nanoTime) t) 1e6) 5000) "20k rows read in well under five seconds")))
