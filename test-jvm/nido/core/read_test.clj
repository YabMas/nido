(ns nido.core.read-test
  "The read side: the reads of the writer's store, served in its process on a socket of its own
   beside the commands-only one."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.read :as read]
            [nido.core.store :as store]
            [nido.core.writer :as writer])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent CountDownLatch TimeUnit]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-read-" (make-array FileAttribute 0))))

(defn- open-unit [ws key unit]
  {:key key :ws ws :command {:command :open-unit :unit unit :project "p" :goal "g"}})

(defn- next-within [conn]
  (deref (future (api/next-message conn)) 10000 ::no-message))

(defmacro with-core
  "A writer over a fresh store, its commands on `core-sock` and its reads on `read-sock`, as the
   core's process serves them."
  [[s w core-sock read-sock opts] & body]
  `(let [~s (store/open (str (temp-dir) "/core.db"))
         ~core-sock (str "/tmp/nido-core-" (System/nanoTime) ".sock")
         ~read-sock (str "/tmp/nido-read-" (System/nanoTime) ".sock")
         rd# (read/serve! (merge {:store ~s :socket ~read-sock} ~opts))
         ~w (writer/start ~s {:publish (:publish rd#)})
         core# (api/serve! {:socket ~core-sock :submit #(writer/submit! ~w %) :position #(store/position ~s)})]
     (try ~@body
          (finally (api/close! core#) ((:close rd#)) (writer/stop! ~w) (store/close ~s)))))

(deftest reads-go-to-the-read-socket-and-commands-to-the-core
  (with-core [s w core-sock read-sock {:wait-ms 300}]
    (let [c (api/connect core-sock) rc (api/connect read-sock) sub (api/connect read-sock)]
      (api/subscribe sub 0)
      (is (:caught-up (next-within sub)))
      (testing "the core answers commands and its position, and no read"
        (let [a (api/request c (assoc (open-unit "ws" "k1" "u") :op :command))]
          (is (= 1 (:position a)) "a command's position is its transaction of the log")
          (is (= {:position 1} (api/request c {:op :position})))
          (is (= {:error :not-served-here :op :state} (api/request c {:op :state :ws "ws"})))
          (testing "a read naming the command's position reads what it wrote, at once"
            (is (= :open (get-in (api/request rc {:op :state :ws "ws" :at-least (:position a)})
                                 [:state :units "u" :status]))))))
      (testing "the read side publishes each commit the writer hands it"
        (is (= ["ws" 1] ((juxt :ws :pos) (next-within sub)))))
      (testing "the read side refuses commands"
        (is (= {:error :not-served-here :op :command}
               (api/request rc (assoc (open-unit "ws" "k2" "v") :op :command)))))
      (testing "a read naming a position never written is answered behind once its wait is over"
        (is (= {:error :behind :position 1 :at-least 99}
               (api/request rc {:op :state :ws "ws" :at-least 99}))))
      (testing "a subscriber resuming from a position past what is held is caught up from the start"
        (let [sub2 (api/connect read-sock)]
          (api/subscribe sub2 1000000000)
          (is (= "ws" (:ws (next-within sub2))))
          (api/disconnect sub2)))
      (api/disconnect c) (api/disconnect rc) (api/disconnect sub))))

(deftest reads-past-the-bound-wait-their-turn-and-commands-do-not
  ;; the read side bounds how many reads run at once; a command is never one of them
  (let [entered (CountDownLatch. 1) release (CountDownLatch. 1)
        orig store/workstreams]
    (with-redefs [store/workstreams (fn [st] (.countDown entered) (.await release 10 TimeUnit/SECONDS) (orig st))]
      (with-core [s w core-sock read-sock {:concurrent 1}]
        (let [slow (future (let [rc (api/connect read-sock)] (try (api/request rc {:op :workstreams}) (finally (api/disconnect rc)))))
              _ (is (.await entered 10 TimeUnit/SECONDS))
              waiting (future (let [rc (api/connect read-sock)] (try (api/request rc {:op :state :ws "ws"}) (finally (api/disconnect rc)))))]
          (Thread/sleep 200)
          (is (not (realized? waiting)) "a second read waits while the first holds the only turn")
          (let [c (api/connect core-sock)]
            (is (:events (api/request c (assoc (open-unit "ws" "k1" "u") :op :command))) "a command is answered meanwhile")
            (api/disconnect c))
          (.countDown release)
          (is (= {:workstreams []} (deref slow 10000 ::none))
              "the slow read answers from the one snapshot it began with, before the command")
          (is (map? (:state (deref waiting 10000 ::none)))))))))

(deftest a-core-from-before-position-still-reads-as-serving
  ;; a rollback's restore asks the core it put back whether it serves: one from before `:position`
  ;; refuses it as an unknown op, and serves all the same
  (let [sock (str "/tmp/nido-old-" (System/nanoTime) ".sock")
        srv (api/serve! {:socket sock :submit (fn [_] (promise))})]
    (try (is (= {:error :not-served-here :op :position}
                (let [c (api/connect sock)] (try (api/request c {:op :position}) (finally (api/disconnect c))))))
         (is ((requiring-resolve 'nido.core.release/serving?) {:socket sock} 2000))
         (finally (api/close! srv)))))
