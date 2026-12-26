(ns nido.core.rolled-back-test
  "A log a newer release wrote to, opened by the release before it, and by the newer one again."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.reading.entry :as entry]
   [nido.core.aspects :as aspects]
   [nido.core.derived :as derived]
   [nido.core.fold :as fold]
   [nido.core.vocab :as vocab]
   [nido.libraries.murmur.blob :as blob]
   [nido.libraries.murmur.engine :as engine]
   [nido.libraries.murmur.groups :as groups]
   [nido.libraries.murmur.log :as log]
   [nido.libraries.murmur.parse :as parse]
   [nido.libraries.murmur.store :as store]
   [nido.libraries.murmur.vocab :as mvocab]
   [nido.platform.clutch :as clutch]
   [nido.test.relations :as r])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(defn- vocabulary [declaration]
  (let [{:keys [ok] :as v} (mvocab/vocabulary declaration)]
    (or ok (throw (ex-info "the vocabulary is refused" v)))))

(defn- reopening
  "Call `(f {:keys [opened newer older world]})`: one log and one store of relations, which `(opened
   vocabulary g)` opens as a home has them and calls `g` with, by this release's vocabulary, `newer`,
   or by the one before it, `older`, which knew every family but `family`."
  [family f]
  (let [newer   (vocabulary vocab/declaration)
        older   (vocabulary (-> vocab/declaration
                                (update :base dissoc family)
                                (update-in [:derived :fact :union] (partial filterv (complement #{family})))))
        dir     (str (Files/createTempDirectory "rolled-back" (make-array FileAttribute 0)))
        blobs   (blob/memory)
        world   {:blobs blobs :states (atom {}) :contents (atom {}) :records (atom {}) :told (atom nil) :ctx (atom {}) :n (atom 0)}
        svc     (parse/declare-readers! (parse/service 50000000) derived/entry-readers)
        fetch   #(vocab/blob-value (blob/fetch blobs %))
        paths   #(clutch/resolve-home-refs r/home %)
        opened  (fn [voc f]
                  (let [lg (log/open (str dir "/log.db") voc {:blobs blobs})
                        g  (groups/open-store (str dir "/groups.db"))]
                    (try
                      (let [e (:ok (store/cold-start {:log lg :vocab voc :store g :policies {}}))
                            w (assoc world :log lg :parses svc :engine e)]
                        (is (nil? (:failed (engine/step! e))))
                        (f w))
                      (finally (groups/close-store! g) (log/close! lg)))))]
    (binding [fold/*fetch* fetch
              aspects/*resolve* paths
              entry/*read* (fn [kind digest read-as] (parse/parsed svc kind digest #(read-as (paths (fetch digest)))))]
      (f {:opened opened :newer newer :older older :world world}))))

(deftest a-claim-s-standing-survives-a-rollback
  (reopening
   :claim-on-main
   (fn [{:keys [opened newer older world]}]
     (let [note    {:command :note-claim-on-main :design 2 :standing :missing :main "c1" :looked-at 5}
           design  {:format :design :summary "s" :scope ["a"] :serves {} :argue [] :establishes {"rule" [1]}
                    :design {:elements {"rule" {:doc "The rule."}}
                             :generics {"pure" {:doc "Pure." :owner "rule" :select "[(plays ?r ?n)]"}}}}
           noted   #(get-in @(:states world) ["p/d" :claim-on-main])]
         (opened newer
                 (fn [w]
                   (r/commit! w "p/d" (r/born "p" {:qa nil :landing :push-main})
                              (r/append {:format :intent :goal "g" :done-when ["d"]}) (r/append design) note)
                   (is (= :missing (:standing (noted))))
                   (is (= [] (r/differences w)))))
         (let [held (noted)]
           (testing "the older release opens the log, says nothing of what it does not know, and goes on"
             (opened older
                     (fn [w]
                       (swap! (:states w) update "p/d" dissoc :claim-on-main)
                       (is (= [] (r/differences w)))
                       (r/commit! w "p/d" (r/append {:format :activated :by :person}))
                       (is (= [] (r/differences w))))))
           (testing "the newer one, back again, holds the standing noted before, and takes the next"
             (swap! (:states world) assoc-in ["p/d" :claim-on-main] held)
             (opened newer
                     (fn [w]
                       (is (= [] (r/differences w)))
                       (r/commit! w "p/d" (assoc note :standing :several :commits ["c1" "c2"] :main "c2" :looked-at 6))
                       (is (= [] (r/differences w)))))))))))

(deftest who-is-up-survives-a-rollback
  (reopening
   :session-presence
   (fn [{:keys [opened newer older world]}]
     (let [k     "session:p/s"
           up    (fn [w] (into #{} (map :name) (r/rows w :live-session)))
           joins (fn [n up?] (cond-> {:command :record-session-member :name n
                                      :member {:lite? false :registered-at "2026-12-26T00:00:00Z"}}
                               up? (assoc :up? true)))
           held  #(get-in @(:states world) [k :presence])]
       (opened newer
               (fn [w]
                 (r/commit! w k {:command :open-session :session {:id k :project "p" :instance-id "s"}} (joins "a" true) (joins "b" true))
                 (is (= #{"a" "b"} (up w)))))
       (let [before (held)]
         (testing "the older release opens the log, says nothing of who is up, and goes on"
           (opened older
                   (fn [w]
                     (swap! (:states w) update k dissoc :presence)
                     (is (= #{} (up w)))
                     (r/commit! w k {:command :record-session-member-left :name "b" :registered-at "2026-12-31T00:00:00Z"})
                     (is (= [] (r/differences w))))))
         (testing "the newer one, back again, holds up who was, but one the older let go"
           (swap! (:states world) assoc-in [k :presence] (dissoc before "b"))
           (opened newer
                   (fn [w]
                     (is (= #{"a"} (up w)))
                     (is (= [] (r/differences w)))
                     (r/commit! w k {:command :commit-session-down})
                     (is (= #{} (up w)))
                     (is (= [] (r/differences w)))))))))))
