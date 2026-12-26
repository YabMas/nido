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

(deftest a-claim-s-standing-survives-a-rollback
  (let [newer   (vocabulary vocab/declaration)
        ;; the release before knew every family but this one
        older   (vocabulary (-> vocab/declaration
                                (update :base dissoc :claim-on-main)
                                (update-in [:derived :fact :union] (partial filterv (complement #{:claim-on-main})))))
        dir     (str (Files/createTempDirectory "rolled-back" (make-array FileAttribute 0)))
        blobs   (blob/memory)
        world   {:blobs blobs :states (atom {}) :contents (atom {}) :records (atom {}) :told (atom nil) :ctx (atom {}) :n (atom 0)}
        svc     (parse/declare-readers! (parse/service 50000000) derived/entry-readers)
        fetch   #(vocab/blob-value (blob/fetch blobs %))
        paths   #(clutch/resolve-home-refs r/home %)
        ;; one log and one store of relations through every opening, as a home has them
        opened  (fn [voc f]
                  (let [lg (log/open (str dir "/log.db") voc {:blobs blobs})
                        g  (groups/open-store (str dir "/groups.db"))]
                    (try
                      (let [e (:ok (store/cold-start {:log lg :vocab voc :store g :policies {}}))
                            w (assoc world :log lg :parses svc :engine e)]
                        (is (nil? (:failed (engine/step! e))))
                        (f w))
                      (finally (groups/close-store! g) (log/close! lg)))))
        note    {:command :note-claim-on-main :design 2 :standing :missing :main "c1" :looked-at 5}
        design  {:format :design :summary "s" :scope ["a"] :serves {} :argue [] :establishes {"rule" [1]}
                 :design {:elements {"rule" {:doc "The rule."}}
                          :generics {"pure" {:doc "Pure." :owner "rule" :select "[(plays ?r ?n)]"}}}}
        noted   #(get-in @(:states world) ["p/d" :claim-on-main])]
    (binding [fold/*fetch* fetch
              aspects/*resolve* paths
              entry/*read* (fn [kind digest read-as] (parse/parsed svc kind digest #(read-as (paths (fetch digest)))))]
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
                    (is (= [] (r/differences w))))))))))
