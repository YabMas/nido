(ns nido.coordinator.reading.drain-test
  "Where a drain and its slices stand, read over ledgers built here from the core's index rows and
   each entry's own text, is what the work plane's readers of the same names answer; and a slice its
   own ledger closed is moved by nothing its drain does, until that ledger opens it again."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.drain :as reading]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.phase :as phase]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.test.drain-claim :refer [claimed!]]
   [nido.test.phases :as phases]
   [nido.test.reviews :as reviews]
   [nido.test.units :as units]))

(def ^:private p :nido)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (f))
         (finally (fs/delete-tree tmp)))))

(defn- handings
  "The ledger of `id` both ways it may be handed: read as asked for, and already parsed by kind."
  [id]
  (let [w    (ws/read-ws p id)
        rows (vec (:entries w))
        read (fn [n]
               (let [{:keys [kind at]} (some #(when (= n (:seq %)) %) rows)]
                 (try (some-> (entry/text w n) edn/read-string (->> (report/parse-event kind)) (assoc :seq n :at at))
                      (catch Throwable _ nil))))
        by   (group-by :kind rows)]
    [(ledger/read-by p id rows read)
     (ledger/handed p id rows
                    (into {} (map (fn [k] [k (into [] (keep #(read (:seq %))) (by k))]))
                          (into #{} (concat (keys report/event-schemas) (keys by)))))]))

(defn- same-as-the-work-plane
  "Drain `d` and its `slices` read here are what record-drain and record-workstream answer."
  [d slices]
  (let [w (ws/read-ws p d)]
    (doseq [l (handings d)]
      (is (= (drain/drain-placement w) (reading/drain-placement l)))
      (is (= (drain/drain-position p w) (:position (reading/drain-placement l))))
      (is (= (drain/autonomy w) (reading/autonomy l)))
      (is (= (drain/proposals w) (reading/proposals l)))
      (doseq [s slices
              :let [sw (ws/read-ws p s)
                    said (reading/said-of l s (phase/opened-at (:entries sw)) (:plan (drain/slice-birth sw)) #(ws/stands-landed? p %))
                    ;; the same facts as values, as a relation holds them
                    held (update-vals said deref)]
              sl (handings s)
              facts [said held]]
        (is (= (drain/slice-position p sw) (reading/slice-position sl {:units (ws/units p s) :drain facts})))
        (is (= (ws/slice-unlandable p sw) (reading/slice-unlandable sl facts)))
        (is (= (ws/slice-review-passed? sw) (reading/slice-review-passed? sl (:batch held))))))))

(defn- drained
  "A drain with a recipe and a census, and two slices of it: `:a`, whose plan rests on `:b`'s
   and whose batch had g@z moved off it."
  []
  (let [d (claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
        v (drain/approve-recipe! p d (drain/propose-recipe!
                                      p d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders []
                                                                :counter {:command "c"}}}))
        c (drain/record-census! p d {:recipe v :remaining 3 :due ["g@x" "g@y" "g@z"]})
        pb (drain/plan-slice! p d {:instances ["g@x"] :rests-on [] :census c})
        b (drain/start-slice! p d pb :nido)
        pa (drain/plan-slice! p d {:instances ["g@y" "g@z"] :rests-on [pb] :census c})
        a (drain/start-slice! p d pa :nido)]
    (drain/move-instance! p d {:instance "g@z" :from pa :to :out})
    {:d d :b b :plan pa :version v :a a}))

(defn- position [id] (drain/slice-position p (ws/read-ws p id)))
(defn- append! [id kind entry] (ws/append-entry! p id {:kind kind} (pr-str (assoc entry :format kind))))

(deftest a-drain-and-its-slices-read-from-their-ledgers-as-the-work-plane-reads-them
  (with-tmp
    (fn []
      (let [{:keys [d a b plan version]} (drained)]
        (doseq [[what act owed]
                [["started" (fn []) :slice-started]
                 ["implemented" #(append! a :implementation-completed {:summary "s" :artifacts []}) :slice-implemented]
                 ["reviewed" #(reviews/review! p a :converged) :slice-reviewed]
                 ["an instance moved onto its batch" #(drain/move-instance! p d {:instance "g@z" :to {:plan plan}}) :slice-implemented]
                 ["and off it" #(drain/move-instance! p d {:instance "g@z" :from plan :to :out}) :slice-reviewed]
                 ["cleared" #(drain/clear-slice! p d a) :slice-cleared]
                 ["autonomous, what it rests on not landed" #(drain/grant-autonomy! p d) :slice-cleared]
                 ["what it rests on landed" (fn [] (reviews/review! p b :converged) (append! b :merged {:commit "abcdef1" :url "u" :title "t"}))
                  :slice-autonomous]
                 ["returned" #(drain/return-slice! p d a "It still owes a test.") :slice-reviewed]
                 ["a recipe proposed" #(drain/propose-recipe! p d {:reason "r2" :recipe {:steps ["t"] :ready-gates ["g"] :standing-orders []
                                                                                       :counter {:command "c"}}})
                  :slice-reviewed]
                 ["its landing granted"
                  (fn [] (units/open-unit! p a "u1" {:session "s1"})
                    (client/command! (client/ws-key p a) "grant" {:command :give-grant :grant :merge :by "nido"}))
                  :slice-landing]
                 ["closed" #(append! a :closed {:outcome :dismissed :note "n"}) :slice-closed]
                 ["exhausted" #(drain/record-census! p d {:recipe version :remaining 0 :due []}) :slice-closed]]]
          (testing what
            (act)
            (is (= owed (position a)))
            (same-as-the-work-plane d [a b])))))))

(deftest a-phased-slice-reads-from-its-ledger-as-the-work-plane-reads-it
  (with-tmp
    (fn []
      (let [{:keys [d a b]} (drained)
            n (phases/two-phased! p b)]
        (doseq [[what act owed]
                [["reviewed" #(reviews/review! p b :converged) :slice-reviewed]
                 ["cleared" #(drain/clear-slice! p d b) :slice-cleared]
                 ["its first phase landed" #(phases/first-landed! p b n) nil]
                 ["its second opened" #(phases/second-opened! p b n) :slice-started]
                 ["reviewed again" #(reviews/review! p b :converged) :slice-reviewed]
                 ["landed" #(phases/merged! p b n) nil]
                 ["reopened" #(ws/reopen! p b :implementation) nil]]]
          (testing what
            (act)
            (when owed (is (= owed (position b))))
            (same-as-the-work-plane d [a b])))))))

(deftest a-closed-slice-is-moved-by-nothing-its-drain-does
  ;; [a-closed-slice-no-longer-follows-its-drain]
  (with-tmp
    (fn []
      (let [{:keys [d a b plan]} (drained)]
        (reviews/review! p a :converged)
        (append! a :closed {:outcome :dismissed :note "n"})
        (is (= :slice-closed (position a)))
        (doseq [[what act] {"cleared"          #(drain/clear-slice! p d a)
                            "autonomous"       #(drain/grant-autonomy! p d)
                            "moved onto"       #(drain/move-instance! p d {:instance "g@z" :to {:plan plan}})
                            "its rest landed"  (fn [] (reviews/review! p b :converged) (append! b :merged {:commit "abcdef1" :url "u" :title "t"}))}]
          (act)
          (is (= :slice-closed (position a)) what)
          (is (= :shipped (:at (pipeline/of p a))) (str what ": placed where a close is")))
        (testing "neither its drain nor its units are read"
          (doseq [l (handings a)
                  :let [never (delay (throw (ex-info "asked" {})))]]
            (is (= :slice-closed (reading/slice-position l {:units never :drain never})))))
        (testing "opened again, it follows its drain again"
          (append! a :reopened {:stage :in-progress :by :nido})
          (is (= :slice-cleared (position a)) "cleared, with an instance on its batch no review held it to")
          (drain/move-instance! p d {:instance "g@z" :from plan :to :out})
          (is (= :slice-autonomous (position a)))
          (drain/revoke-autonomy! p d)
          (is (= :slice-cleared (position a))))
        (testing "and closed again, it does not"
          (append! a :closed {:outcome :dismissed :note "n"})
          (drain/grant-autonomy! p d)
          (is (= :slice-closed (position a))))))))

(deftest a-slice-its-ledger-did-not-close-for-good-still-follows-its-drain
  ;; [a-closed-slice-no-longer-follows-its-drain]
  (with-tmp
    (fn []
      (let [{:keys [d a b]} (drained)]
        (append! a :closed {:outcome :between-phases})
        (is (= :slice-started (position a)) "closed between phases")
        (drain/clear-slice! p d a)
        (is (= :slice-cleared (position a)))
        (is (not (:refused (client/command! (client/ws-key p b) "close-b" {:command :close-workstream}))))
        (is (ws/shut? p b))
        (is (= :slice-started (position b)) "closed by the core alone")
        (drain/clear-slice! p d b)
        (is (= :slice-cleared (position b)))))))
