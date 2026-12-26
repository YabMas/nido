(ns nido.core.read
  "The read side of the core: every read and the change feed, served in the core's process on a
   socket of its own (`<home>/core/read.sock`), apart from the command socket, so no read runs on
   the writer's thread or waits behind a command [read-cannot-stall-write].

   It reads the store the writer holds, at the value the writer last published — an immutable
   snapshot, taken without the writer's lock — and is handed each commit's changes to publish to
   its feed. The writer publishes before it answers a command, so a read naming `:at-least` the
   position a command was answered with finds it held. At most `:concurrent` reads are answered
   at once, so a burst of large replies cannot take the writer's memory with it.

   What is derived of the log it does not read: a client that follows a derived relation is handed to
   whoever keeps it (`:follow`), and no other read waits for that."
  (:require [nido.core.api :as api]
            [nido.core.feed :as feed]
            [nido.core.policy :as policy]
            [nido.core.store :as store])
  (:import [java.util.concurrent Semaphore]))

(defn ^{:malli/schema [:=> [:cat :map] :map]} serve!
  "Serve the reads of `:store` — the writer's store, or one opened read-only — on `:socket`.
   Options :wait-ms and :concurrent default to the policy's [:read …]; :follow, (fn [rel where from]),
   subscribes to a derived relation (`nido.core.derivation/subscribe!`). Answers
   {:publish (fn [changes]) :close (fn [])}: `publish` offers a commit's changes, [{:ws :pos
   :state}], to the read side's subscribers — the writer's `:publish` calls it."
  [{:keys [store socket follow wait-ms concurrent] :or {wait-ms (policy/of [:read :wait-ms])
                                                 concurrent (policy/of [:read :concurrent])}}]
  (let [f (feed/create)
        gate (Semaphore. (int concurrent) true)
        await (fn [pos]
                (let [end (+ (System/currentTimeMillis) wait-ms)]
                  (loop []
                    (cond (>= (store/position store) pos) true
                          (>= (System/currentTimeMillis) end) false
                          :else (do (Thread/sleep 5) (recur))))))
        srv (api/serve! {:socket socket
                         :open-session #(cond-> (feed/session f store) follow (assoc :follow follow))
                         :position #(store/position store)
                         :await await
                         :admit (fn [answer] (.acquire gate) (try (answer) (finally (.release gate))))})]
    {:publish #(feed/publish! f %)
     :close #(api/close! srv)}))
