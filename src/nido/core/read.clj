(ns nido.core.read
  "The read model: the fourth supervised service of a clutch, beside the core, the intake host and
   the dashboard. It answers every read and the change feed, on its own socket
   (`<home>/core/read.sock`), so no read runs in the process that writes [read-cannot-stall-write].

   It holds the store read-only (`nido.core.store/open-reader`) and follows the log: every
   `:tail-ms` it folds the transactions the core appended since (`store/catch-up!`) and publishes
   what they changed to its feed, as the core's writer once did. It never writes. A read naming
   `:at-least` a position — the one a command was answered with — waits until it holds that
   position, so whoever sent a command reads what it wrote; past `:wait-ms` it answers
   {:error :behind}."
  (:require [nido.core.api :as api]
            [nido.core.feed :as feed]
            [nido.core.policy :as policy]
            [nido.core.store :as store]))

(defn- log [& xs]
  (binding [*out* *err*] (apply println "nido.core.read:" xs)))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Open the store named `:path` read-only and serve its reads on `:socket`, following the log.
   Options :tail-ms, :wait-ms and :stuck-after default to the policy's [:read …]; :on-stuck is
   called once the log has failed to fold :stuck-after times running. Answers {:stop (fn [])}."
  [{:keys [path socket tail-ms wait-ms on-stuck stuck-after]
    :or {tail-ms (policy/of [:read :tail-ms]) wait-ms (policy/of [:read :wait-ms])
         stuck-after (policy/of [:read :stuck-after])}}]
  (let [s (store/open-reader path)
        f (feed/create)
        held (Object.)
        stop? (atom false)
        failures (atom 0)
        tail (doto (Thread. ^Runnable
                    (fn []
                      (while (not @stop?)
                        (try (let [cs (store/catch-up! s)]
                               (reset! failures 0)
                               (when (seq cs)
                                 (feed/publish! f cs)
                                 (locking held (.notifyAll held))))
                             (catch Throwable t
                               ;; a transaction it cannot fold stops it at that position for good:
                               ;; it says so once, and past `stuck-after` tries asks to be restarted
                               (when (= 1 (swap! failures inc)) (log "following the log failed:" (.getMessage t)))
                               (when (and on-stuck (= stuck-after @failures))
                                 (log "following the log failed" stuck-after "times running; stopping")
                                 (on-stuck))))
                        (Thread/sleep (long tail-ms))))
                    "nido-read-tail")
               (.setDaemon true)
               (.start))
        await (fn [pos]
                (let [end (+ (System/currentTimeMillis) wait-ms)]
                  (locking held
                    (loop []
                      (let [left (- end (System/currentTimeMillis))]
                        (cond (>= (store/position s) pos) true
                              (<= left 0) false
                              :else (do (.wait held (long left)) (recur))))))))
        srv (api/serve! {:socket socket
                         :open-session #(feed/session f s)
                         :position #(store/position s)
                         :await await})]
    {:stop (fn []
             (reset! stop? true)
             (api/close! srv)
             (.join tail 1000)
             (store/close s))}))
