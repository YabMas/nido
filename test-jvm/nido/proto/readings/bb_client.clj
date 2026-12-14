(ns nido.proto.readings.bb-client
  "R4 item 9: the portable subscription client (`nido.libraries.murmur.client`) applying a real
   subscription's messages under babashka.

   Reads the messages one subscriber to the board rows took during the bench's read stampede
   (`nido.proto.readings.measure`, written one EDN form per line after a header naming the board's
   digest at the end), applies each through `client/apply-message`, checks every :digest the server
   sent against the view as it goes (as `apply-message` does), and compares the final view's digest
   with the engine's. Prints the outcome as EDN and exits 0 when the view ends as the engine's, at
   the engine's position, 1 otherwise. Plain Clojure: it loads under the JVM too.

     bb --classpath src:test-jvm -m nido.proto.readings.bb-client <messages file>"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [nido.libraries.murmur.client :as client]))

(defn check
  "Apply every message of the file `f` to a fresh view; answers what happened."
  [f]
  (with-open [r (io/reader f)]
    (let [[header & msgs] (map edn/read-string (line-seq r))
          t0 (System/nanoTime)
          {:keys [view applied digests resyncs malformed]}
          (reduce (fn [{:keys [view] :as st} m]
                    (let [o (client/apply-message view m)]
                      (cond
                        (:ok o) (cond-> (-> st (assoc :view (:ok o)) (update :applied inc))
                                  (= :digest (:type m)) (update :digests inc))
                        (:resync o) (update st :resyncs conj o)
                        :else (update st :malformed conj o))))
                  {:view {:pos 0 :rows {}} :applied 0 :digests 0 :resyncs [] :malformed []}
                  msgs)
          final (client/digest (:rows view))]
      {:runtime (if (System/getProperty "babashka.version") (str "babashka " (System/getProperty "babashka.version")) "jvm")
       :messages (count msgs) :applied applied :digests-checked digests
       :by-type (frequencies (map :type msgs))
       :resyncs (count resyncs) :malformed (count malformed)
       :rows (count (:rows view)) :pos (:pos view)
       :final-digest-matches (= final (:final-digest header))
       :expected-pos (:pos header)
       :ms (/ (Math/round (/ (- (System/nanoTime) t0) 1e4)) 100.0)})))

(defn -main [& [f]]
  (let [r (check f)]
    (prn r)
    (System/exit (if (and (:final-digest-matches r) (= (:pos r) (:expected-pos r))
                          (zero? (:resyncs r)) (zero? (:malformed r)))
                   0 1))))
