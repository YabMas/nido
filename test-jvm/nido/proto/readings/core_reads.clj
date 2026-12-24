(ns nido.proto.readings.core-reads
  "The reading process of `core-host`'s `reads`: it asks a core's read socket what the processes
   behind the board and Needs you ask (`nido.core.client`, `nido.core.replica`), a connection each
   and the reply read whole, as the client does, and follows the feed as the dashboard does.

   Appended to the file it is given, a line each: `<kind> <epoch ms it was sent> <ns it took>`, and
   for the feed `feed <position> <epoch ms it arrived>`."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [nido.core.api :as api]
            [nido.core.streams :as streams]))

(def ^:private closure-kinds [:closed :reopened :phase-gate])

(defn -main [socket project out]
  (let [w (io/writer out :append true)
        say! (fn [& xs] (locking w (.write w (str (apply str (interpose " " xs)) "\n")) (.flush w)))
        ask! (fn [kind req]
               (let [at (System/currentTimeMillis) t (System/nanoTime)
                     c (api/connect socket)
                     r (try (api/request c req) (finally (api/disconnect c)))]
                 (say! (name kind) at (- (System/nanoTime) t))
                 (when (or (nil? r) (:error r)) (println kind (pr-str r)))
                 r))
        ks (vec (keys (:stamps (api/request (api/connect socket) {:op :stamps :project project}))))
        _ (when (empty? ks) (println "no stream of" project) (System/exit 1))
        units (str streams/unit-of-work-prefix project)
        every (fn [pause-ms f] (doto (Thread. ^Runnable (fn [] (loop [i 0] (f i) (Thread/sleep (long pause-ms)) (recur (inc i)))))
                                 (.start)))]
    (every 0 (fn [_]
               ;; the dashboard's copy: every commit as it lands; opened again should it be cut off
               (let [c (api/connect socket)]
                 (api/subscribe c 0)
                 (loop []
                   (when-let [l (.readLine ^java.io.BufferedReader (:reader c))]
                     (let [at (System/currentTimeMillis) m (edn/read-string l)]
                       (when (:ws m) (say! "feed" (:pos m) at))
                       (when-not (:cut-off m) (recur)))))
                 (api/disconnect c)
                 (println "the feed ended"))))
    ;; what asks whether anything moved, and one workstream's page
    (every 100 (fn [i]
                 (case (mod i 3)
                   0 (ask! :state {:op :state :ws (nth ks (mod (* 7919 i) (count ks)))})
                   1 (ask! :stamps {:op :stamps :project project})
                   2 (ask! :prefix-stamp {:op :stamp :prefix (str units "/")}))))
    ;; what a process that holds nothing yet asks: the project whole
    (every 700 (fn [i]
                 (case (mod i 4)
                   0 (ask! :project-whole {:op :project-states :project project :newest-of closure-kinds})
                   1 (ask! :asking {:op :asking :project project})
                   2 (ask! :summaries {:op :summaries :project project})
                   3 (ask! :runs {:op :records :prefix (str units "/")}))))
    @(promise)))
