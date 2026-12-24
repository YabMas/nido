(ns nido.coordinator.record.fork-test
  "A fork writes a child and nothing else: the parent reads exactly as it did, and the child holds
   its goal and its lineage, and envisions its own design over the one it was forked from."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.fork :as fork]
   [nido.coordinator.record.workstream :as ws]
   [nido.review.envision :as envision]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private a-delta
  {:elements {"totals" {:doc "Sums an order's lines." :code "shop.totals"}}
   :claims   {"one-path" {:doc "Totals are summed on one path." :owner "totals" :reads ["totals"]}}})

(defn- a-design
  ([] (a-design a-delta))
  ([delta]
   (cond-> {:format :design :envisioned true :intent {:seq 1} :summary "one summing path"
            :scope ["shop.totals"]
            :serves {"totals" [1]}
            :argue [{:element "totals" :part 1 :premises ["one-path"] :because "one path agrees with itself"}]}
     delta (assoc :design delta))))

(defn- clear! [id d]
  (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                       (pr-str {:format :design-cleared :design {:seq d}
                                :fabric {:fukan "pin" :records 0} :claims []})))

(defn- parent
  "A parent: intent 1, envisioned design 2, cleared at 3 unless `clear?` is false. Its id."
  ([] (parent true))
  ([clear?]
   (let [id (:id (ws/create! :brian {:external-refs []}))]
     (ws/append-entry! :brian id {:kind :intent}
                       (pr-str {:format :intent :goal "one summing path" :done-when ["totals agree"]}))
     (ws/append-entry! :brian id {:kind :design} (pr-str (a-design)))
     (when clear? (clear! id 2))
     id)))

(defn- parent-on-disk
  "Everything a reader of `id` could see: the record, and every entry's content by seq."
  [id]
  (let [w (ws/read-ws :brian id)]
    {:record  w
     :entries (into (sorted-map) (map (fn [e] [(:seq e) (ws/entry-text w (:seq e))]))
                    (:entries w))}))

(def ^:private goal {:goal "store totals once" :done-when ["one stored total per order"]})

(deftest a-fork-writes-its-child-and-leaves-the-parent-as-it-was
  (with-tmp
    (fn [_]
      (let [p      (parent)
            before (parent-on-disk p)
            child  (fork/fork! :brian p goal)]
        (testing "the parent's ledger and record are identical before and after"
          (is (= before (parent-on-disk p))))
        (testing "the child is another workstream, holding its goal and its lineage — no design yet"
          (is (not= p (:id child)))
          (is (= [:intent :fork] (mapv :kind (:entries child))))
          (is (= {:parent p :design-seq 2} (fork/lineage child)))
          (is (= "store totals once" (:goal (ws/latest-entry :brian (:id child) :intent)))))
        (testing "what the child's design is laid over is the delta of the design it was forked from"
          (is (= a-delta (ws/inherited-delta :brian child)))
          (is (= {:elements {"totals" (get-in a-delta [:elements "totals"])
                             "store" {:doc "Stores a total." :code "shop.store"}}
                  :claims   {"one-path" nil}}
                 (envision/design-delta :brian (:id child)
                                        {:design {:elements {"store" {:doc "Stores a total." :code "shop.store"}}
                                                  :claims {"one-path" nil}}}))
              "its own delta over it, a removal included"))))))

(deftest a-childs-work-record-names-a-claim-its-parent-established
  ;; [child-envisions-over-its-fork-delta-overlaid]
  (with-tmp
    (fn [_]
      (let [child (:id (fork/fork! :brian (parent) goal))
            names (fn [delta]
                    (let [n (inc (count (:entries (ws/read-ws :brian child))))]
                      (ws/append-entry! :brian child {:kind :design}
                                        (pr-str {:format :design :envisioned true :intent {:seq 1}
                                                 :summary "one stored total" :scope ["shop.store"]
                                                 :serves {"store" [1]}
                                                 :argue [{:element "store" :part 1 :premises ["stored-once"]
                                                          :because "one write"}]
                                                 :design delta}))
                      (ws/design-claim-ids (ws/read-ws :brian child) n)))
            own   {:claims {"stored-once" {:doc "A total is stored once." :owner "store" :reads ["store"]}}}]
        (is (= #{"one-path" "stored-once"} (names own))
            "what the parent established, beside what the child adds")))))

(deftest a-design-that-does-not-stand-is-not-forked
  (with-tmp
    (fn [_]
      (let [p        (parent false)
            existing (count (ws/list-ids :brian))
            e        (try (fork/fork! :brian p goal) nil
                          (catch clojure.lang.ExceptionInfo e e))]
        (is (= :fork (:refused (ex-data e))))
        (is (str/includes? (ex-message e) "does not stand"))
        (is (= existing (count (ws/list-ids :brian))) "and a refused fork leaves no workstream behind")))))

(deftest a-goal-the-ledger-would-refuse-says-why
  (with-tmp
    (fn [_]
      (let [p (parent)
            e (try (fork/fork! :brian p {:goal "store totals once" :done-when []}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= :fork (:refused (ex-data e))))
        (is (str/includes? (ex-message e) "would not be accepted"))))))

(deftest a-design-with-no-delta-leaves-its-child-nothing-to-inherit
  (with-tmp
    (fn [_]
      (let [p     (:id (ws/create! :brian {:external-refs []}))
            _     (ws/append-entry! :brian p {:kind :intent}
                                    (pr-str {:format :intent :goal "g" :done-when ["d"]}))
            _     (ws/append-entry! :brian p {:kind :design} (pr-str (a-design nil)))
            _     (clear! p 2)
            child (fork/fork! :brian p goal)]
        (is (nil? (ws/inherited-delta :brian child))
            "a design kept in a canvas carries no delta: the child reads the canvas")))))

(deftest the-ledger-holds-a-fork-to-one-origin-on-another-workstream
  (with-tmp
    (fn [_]
      (let [p     (parent)
            child (:id (fork/fork! :brian p goal))
            fork  (fn [ws-id parent-ws d]
                    (try (ws/append-entry! :brian ws-id {:kind :fork}
                                           (pr-str {:format :fork
                                                    :parent {:ws-id parent-ws :design {:seq d}}}))
                         nil
                         (catch clojure.lang.ExceptionInfo e (ex-message e))))
            fresh (:id (ws/create! :brian {:external-refs []}))]
        (is (str/includes? (fork child p 2) "already a fork") "a unit has one origin")
        (is (str/includes? (fork fresh fresh 2) "is this one") "a fork's parent is another workstream")
        (is (str/includes? (fork fresh p 1) "expected a :design") "the cited design is one")
        (is (str/includes? (fork fresh "ws-nowhere" 2) "does not exist"))
        (is (some? (try (ws/append-entry! :brian fresh {:kind :fork}
                                          (pr-str {:format :fork
                                                   :parent {:ws-id p :baseline {:seq 1} :design {:seq 2}}}))
                        nil
                        (catch clojure.lang.ExceptionInfo e e)))
            "a fork citing a baseline is no longer written")
        (is (nil? (fork fresh p 2)) "and a fork naming a real design is accepted")))))
