(ns nido.coordinator.work-expire-test
  "expire-stale!: a penned workstream still at :incoming past its age is dropped in the core and
   then closed on its ledger, decided on the ledger read under its append lock — so a move that
   lands after the sweep listed it, and before its close, keeps it open in both."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]))

(defn- with-store [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root        (constantly (str tmp))
                    project/list-projects (constantly {:p {}})]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- penned!
  "A workstream nido put at :incoming, as a fire the pen held back is."
  []
  (let [id (:id (workstream/create! :p {:external-refs []}))]
    (workstream/advance-stage! :p id :incoming :nido)
    id))

(defn- later
  "A moment every workstream made by now is older than the age the sweep is given — read when the
   test runs, since a time taken when the file loaded can precede the workstreams it made."
  []
  (+ (System/currentTimeMillis) 60000))

(deftest a-stale-penned-workstream-is-dropped-in-the-core-then-closed
  (with-store
    #(let [id      (penned!)
           dropped (atom [])]
       (is (= :incoming (standing/chosen-stage :p id (workstream/read-ws :p id))))
       (with-redefs [work/core-open?    (constantly true)
                     work/core-resolve! (fn [_ ws-id action _] (swap! dropped conj [ws-id action]) {:decision :dropped})]
         (is (= [id] (work/expire-stale! :p 1000 (later)))))
       (is (= [[id :drop]] @dropped))
       (is (= :dropped (:outcome (workstream/closure (workstream/read-ws :p id))))))))

(deftest an-expiry-closes-only-what-the-core-dropped-first
  ;; [an-expiry-is-the-core-s-drop-first]
  (with-store
    #(let [id      (penned!)
           closure (fn [] (workstream/closure (workstream/read-ws :p id)))
           asked   (atom [])
           sweep!  (fn [decision]
                     (with-redefs [work/core-open?    (constantly true)
                                   work/core-resolve! (fn [_ ws-id _ _] (swap! asked conj [ws-id (closure)]) {:decision decision})]
                       (work/expire-stale! :p 1000 (later))))]
       (is (= [] (sweep! :core-refused)))
       (is (nil? (closure)) "refused by the core, it stays open in both")
       (is (= [id] (sweep! :dropped)))
       (is (= [[id nil] [id nil]] @asked) "the core is asked before the ledger is closed")
       (is (= [] (sweep! :dropped)))
       (is (= 2 (count @asked)) "one its ledger holds closed is left alone"))))

(deftest a-move-landing-after-the-listing-keeps-it-open-in-both
  (with-store
    #(let [id      (penned!)
           dropped (atom [])
           listed  workstream/project-records]
       (with-redefs [workstream/project-records
                     (fn [& args]
                       (let [ws (apply listed args)]
                         ;; the person's promote, landing once the sweep has read the records
                         (workstream/advance-stage! :p id :ready :person)
                         ws))
                     work/core-open?    (constantly true)
                     work/core-resolve! (fn [_ ws-id action _] (swap! dropped conj [ws-id action]) {:decision :dropped})]
         (is (= [] (work/expire-stale! :p 1000 (later)))))
       (is (empty? @dropped) "the core is not asked to drop it")
       (is (nil? (workstream/closure (workstream/read-ws :p id))) "nor is its ledger closed"))))
