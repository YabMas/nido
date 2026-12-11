(ns nido.core.read-test
  "The read model: a reader that follows the log the writer appends, served on a socket of its own
   beside the core's commands-only one."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.domain :as d]
            [nido.core.read :as read]
            [nido.core.store :as store]
            [nido.core.writer :as writer])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-read-" (make-array FileAttribute 0))))

(defn- open-unit [ws key unit]
  {:key key :ws ws :command {:command :open-unit :unit unit :project "p" :goal "g"}})

(defn- next-within [conn]
  (deref (future (api/next-message conn)) 10000 ::no-message))

(deftest a-reader-catches-up-on-what-the-writer-appended
  (let [db (str (temp-dir) "/core.db")
        s (store/open db)
        w (writer/start s {})
        r (store/open-reader db)]
    (try
      (is (= [] (store/catch-up! r)) "nothing appended, nothing changed")
      (let [p1 (:position @(writer/submit! w (open-unit "w1" "k1" "u1")))
            p2 (:position @(writer/submit! w (open-unit "w2" "k2" "u2")))
            p3 (:position @(writer/submit! w (open-unit "w1" "k3" "u3")))]
        (is (= [1 2 3] [p1 p2 p3]) "a command's position is its transaction of the log")
        (is (= [["w2" p2] ["w1" p3]] (mapv (juxt :ws :pos) (store/catch-up! r)))
            "one change per stream, at its last new transaction, in position order")
        (is (= (store/state s "w1") (store/state r "w1")))
        (is (= p3 (store/position r)))
        (is (= [] (store/catch-up! r)) "and nothing again until the writer appends")
        (testing "a change only control keeps is read again from control"
          (is (nil? (:position @(writer/submit! w {:key "src" :ws d/sources-stream
                                                   :command {:command :record-running-sources :sources ["a"]}}))))
          (store/catch-up! r)
          (is (= (store/state s d/sources-stream) (store/state r d/sources-stream)))))
      (finally (store/close r) (writer/stop! w) (store/close s)))))

(deftest reads-go-to-the-read-model-and-commands-to-the-core
  (let [dir (temp-dir)
        db (str dir "/core.db")
        s (store/open db)
        w (writer/start s {})
        core-sock (str "/tmp/nido-core-" (System/nanoTime) ".sock")
        read-sock (str "/tmp/nido-read-" (System/nanoTime) ".sock")
        core (api/serve! {:socket core-sock :submit #(writer/submit! w %) :position #(store/position s)})
        rm (read/start {:path db :socket read-sock :tail-ms 5 :wait-ms 3000})]
    (try
      (let [c (api/connect core-sock) rc (api/connect read-sock) sub (api/connect read-sock)]
        (api/subscribe sub 0)
        (is (:caught-up (next-within sub)))
        (testing "the core answers commands and its position, and no read"
          (let [a (api/request c (assoc (open-unit "ws" "k1" "u") :op :command))]
            (is (= 1 (:position a)))
            (is (= {:position 1} (api/request c {:op :position})))
            (is (= {:error :not-served-here :op :state} (api/request c {:op :state :ws "ws"})))
            (testing "a read naming the command's position reads what it wrote"
              (is (= :open (get-in (api/request rc {:op :state :ws "ws" :at-least (:position a)})
                                   [:state :units "u" :status]))))))
        (testing "the read model publishes each transaction it follows"
          (let [m (next-within sub)]
            (is (= ["ws" 1] ((juxt :ws :pos) m)))))
        (testing "the read model refuses commands"
          (is (= {:error :not-served-here :op :command}
                 (api/request rc (assoc (open-unit "ws" "k2" "v") :op :command)))))
        (testing "a read naming a position never written is answered behind once its wait is over"
          (let [t0 (System/currentTimeMillis)]
            (is (= {:error :behind :position 1 :at-least 99}
                   (api/request rc {:op :state :ws "ws" :at-least 99})))
            (is (>= (- (System/currentTimeMillis) t0) 2900))))
        (testing "a subscriber resuming from a position past what it holds is caught up from the start"
          (let [sub2 (api/connect read-sock)]
            (api/subscribe sub2 1000000000)
            (is (= "ws" (:ws (next-within sub2))))
            (api/disconnect sub2)))
        (api/disconnect c) (api/disconnect rc) (api/disconnect sub))
      (finally ((:stop rm)) (api/close! core) (writer/stop! w) (store/close s)))))

(deftest a-core-from-before-position-still-reads-as-serving
  ;; a rollback's restore asks the core it put back whether it serves: one from before `:position`
  ;; refuses it as an unknown op, and serves all the same
  (let [sock (str "/tmp/nido-old-" (System/nanoTime) ".sock")
        srv (api/serve! {:socket sock :submit (fn [_] (promise))})]
    (try (is (= {:error :not-served-here :op :position}
                (let [c (api/connect sock)] (try (api/request c {:op :position}) (finally (api/disconnect c))))))
         (is ((requiring-resolve 'nido.core.release/serving?) {:socket sock} 2000))
         (finally (api/close! srv)))))
