(ns tasks.nido-ui
  "CLI entry point for the nido dashboard."
  (:require [clojure.edn :as edn]
            [nido.platform.clutch :as clutch]
            [nido.platform.process :as proc]
            [nido.ui.server :as server]))

(defn- dashboard-port
  "The port the dashboard binds: the first of the current clutch's band, which no pick or
   reservation answers, so it is the dashboard's by construction; 8800 on a machine not yet
   adopted."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :clutch  (first (:band c))
      :legacy  8800
      :refused (throw (ex-info (:why c) (assoc c :refused :no-clutch))))))

(defn- bind-port
  "The port a dashboard started with `opts` binds: its clutch's band's first; or, for a session's
   preview, the port given with `:owner`, the preview the clutch's port ledger holds it for — any
   other given port is refused, since platform-process picked it for nobody."
  [{:keys [port owner]}]
  (cond
    owner (proc/held-port! port owner)
    port  (throw (ex-info (str "the dashboard binds its clutch's band's first port, " (dashboard-port)
                               " — it takes no :port")
                          {:port port}))
    :else (dashboard-port)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  start
  "Start the nido dashboard on its clutch's band's first port. Usage: bb nido:ui. A session's
   preview is started with `:port <p> :owner <preview owner>`, the port its ledger holds for it.
   Exits 1 on a port it may not bind."
  [& args]
  (let [opts (if (seq args)
               (apply hash-map (map #(try (edn/read-string %)
                                          (catch Exception _ %)) args))
               {})
        port (try (bind-port opts)
                  (catch clojure.lang.ExceptionInfo e
                    (println (str "nido:ui REFUSED · " (ex-message e)))
                    (System/exit 1)))]
    (server/start! {:port port})
    ;; Keep the process alive
    @(promise)))
