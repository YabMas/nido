(ns nido.core.fold-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint]
            [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.fold :as fold]))

(deftest a-family-a-newer-release-recorded-folds-to-nothing
  ;; A release rolled back to replays every row of the log a newer one wrote to: a family it does
  ;; not know must fold to no event rather than stop the core from opening.
  (is (= [] (fold/row-events {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0 :x 1})))
  (let [acc (fold/apply-row nil {:f :a-family-from-a-newer-release :ws "s" :tx 1 :i 0})]
    (is (= [] (:events acc)) "and a row of it changes nothing the stream holds")))

(deftest the-facts-the-readings-need-fold-back-to-the-events-that-recorded-them
  (is (= [{:event :recipe-bound :qa :browser :landing :push-main :by :backfill}]
         (fold/row-events {:f :recipe-bound :ws "p/w" :tx 1 :i 0 :qa :browser :landing :push-main :by :backfill})))
  (is (= [{:event :recipe-bound :landing :pr-auto :by :opened}]
         (fold/row-events {:f :recipe-bound :ws "p/w" :tx 1 :i 0 :landing :pr-auto :by :opened}))
      "a binding declaring no QA keeps none")
  (is (= [{:event :running-release-recorded :release "r1"}]
         (fold/row-events {:f :running-release :ws "core:release" :tx 1 :i 0 :release "r1"})))
  (is (= [{:event :triggers-recorded :project "nido" :triggers [{:name "nightly" :enabled? true :schedule {:at "00:00"}}]}]
         (fold/row-events {:f :triggers-loaded :ws "core:triggers" :tx 1 :i 0 :project "nido"
                           :triggers [{:name "nightly" :enabled? true :schedule {:at "00:00"}}]})))
  (is (= [{:event :session-named :unit "u" :name "feat"}]
         (fold/row-events {:f :session-name :ws "p/w" :tx 1 :i 0 :unit "u" :name "feat"}))))

(deftest a-chat-that-moved-between-sessions-is-read-from-the-log-that-holds-it
  ;; Rows a release from before nido's runtime wrote, where a chat could outlive its Session's down
  ;; on another Session: every down ends the chats before it, one that came is held until the next
  ;; down, and a record that one left opened no Enclosure.
  (let [enc  (fn [id] {:id id :class :session :owner {:kind :session :id "session:p/j"}})
        rows (fn [ws rs] (map-indexed (fn [i r] (merge {:ws ws :tx (inc i) :i 0} r)) rs))
        fold (fn [ws rs] (:state (reduce fold/apply-row nil (rows ws rs))))
        came {:from {:session "session:p/j" :left-at 36} :dirs ["/a"] :windows [{:since 15 :conversations #{"c"}}]}
        from (fold "session:p/j" [{:f :chat-enclosure :at 15 :enclosure (enc "e3")}
                                  {:f :chat-enclosure :at 35 :enclosure (enc "e3") :moved (-> came (dissoc :from) (assoc :to "session:p/i"))}
                                  {:f :session-down :at 36 :chat "session:p/i" :dirs ["/a"]}])
        to   (fold "session:p/i" [{:f :chat-enclosure :at 20 :enclosure (enc "e1")}
                                  {:f :session-down :at 30 :chat :kept}
                                  {:f :chat-enclosure :at 40 :enclosure (enc "e3") :moved came}])]
    (is (= [{:enclosure (enc "e3") :at 15}] (:chat-enclosures from)))
    (is (nil? (d/session-chat-enclosure from)) "the Session it left holds it no more")
    (is (= 30 (:down-at to)))
    (is (= ["e1" "e3"] (map (comp :id :enclosure) (:chat-enclosures to))))
    (is (= "e3" (:id (d/session-chat-enclosure to))))))

(deftest a-closes-outcome-is-kept-by-its-fact
  (is (= [{:event :workstream-closed :outcome :between-phases}]
         (fold/row-events {:f :ws-lifecycle :ws "p/w" :tx 1 :i 0 :how :closed :outcome :between-phases})))
  (is (= [{:event :workstream-closed}] (fold/row-events {:f :ws-lifecycle :ws "p/w" :tx 1 :i 0 :how :closed}))
      "a row an older release wrote names none"))

(deftest a-repeat-names-an-entry-without-its-content
  ;; [commands-are-keyed]
  (doseq [k [:closed :landing :note :rebased]
          :let [row {:f :ledger-entry :ws "p/w" :tx 1 :i 0 :seq 3 :kind k :at "t" :ext "edn" :row {} :content "digest"
                     :step (when (= :landing k) :submitted) :unit (when (= :rebased k) "u") :onto (when (= :rebased k) "c")}
                told (binding [fold/*fetch* {"digest" "{:format :closed :outcome :done}"}] (fold/row-events row))]]
    (is (= {:event :entry-appended :row {:seq 3 :kind k :at "t" :ext "edn"}} (last told)))
    (is (not-any? :content told))))

(deftest a-close-is-folded-from-the-log-with-the-outcome-its-entry-names
  (let [row  {:f :ledger-entry :ws "p/w" :tx 1 :i 0 :seq 1 :kind :closed :at "t" :row {} :content "digest"}
        read (fn [content] (binding [fold/*fetch* {"digest" content}] (:state (fold/apply-row nil row))))]
    (is (= :between-phases (:closed-as (read "{:format :closed :outcome :between-phases}"))))
    (is (nil? (:closed-as (read "closed, in words"))) "an entry that is no record names none")))

;; ── what a release says it folds (resources/nido/core/fold-values.edn) ───────

(defn- fold-values
  "Each family `nido.core.fold/events-of` names, with every value its reading is told apart by where
   any other value is refused — read off its source."
  []
  (let [form (with-open [r (java.io.PushbackReader. (io/reader (io/resource "nido/core/fold.clj")))]
               (->> (repeatedly #(read {:eof ::end :read-cond :allow} r))
                    (take-while #(not= ::end %))
                    (some #(when (and (seq? %) (= 'defn- (first %)) (= 'events-of (second %))) %))))
        case-of (fn [x] (and (seq? x) (= 'case (first x))))
        by-family (some #(when (and (case-of %) (= 'f (second %))) %) (tree-seq coll? seq form))
        consts (fn [k] (if (seq? k) k [k]))]
    (into (sorted-map)
          (for [[k reading] (partition 2 (drop 2 by-family)) family (consts k)]
            [family (vec (sort (for [c (tree-seq coll? seq reading)
                                     :when (and (case-of c) (even? (count c)))
                                     [v _] (partition 2 (drop 2 c)) value (consts v)]
                                 value)))]))))

;; the constants are read off the source: the store itself needs a JVM's SQLite
(deftest a-release-says-the-store-format-it-writes-and-reads
  (let [src (slurp (io/resource "nido/core/store.clj"))
        said #(parse-long (second (re-find (re-pattern (str "(?m)^\\(def " % " (\\d+)\\)")) src)))]
    (is (= {:writes (said "format-version") :reads (said "reads-format")}
           (:nido.core.store/format (edn/read-string (slurp (io/resource "nido/core/fold-values.edn"))))))))

(deftest a-release-says-every-value-its-fold-tells-apart
  ;; what an upgrade compares before it stops the running core (nido.platform.runtime/unfoldable)
  (let [f "resources/nido/core/fold-values.edn"
        now (fold-values)]
    (is (< 20 (count now)))
    (is (= [:admitted :asked :ended :exhausted :expired :resumed :starved :unadmitted] (:job-step now)))
    (is (= [] (:notice now)))
    (is (= now (dissoc (edn/read-string (slurp (io/resource "nido/core/fold-values.edn"))) :nido.core.store/format))
        (str f " is to hold:\n" (with-out-str (clojure.pprint/pprint now))))
    (testing "and the fold refuses any other"
      (is (thrown? IllegalArgumentException (fold/row-events {:f :job-step :op :brand-new :job "j"}))))))
