(ns nido.core.start-drill
  "The child of the start drill (start_test): a core run as its service runs it (`release/run!`),
   whose derivation is held until a file named `go` is in the home (`held`), or throws as it is
   started (`fails`). What stood as the derivation was started is written to `<home>/at-start.edn`:
   release.edn, and what the command and the read socket answered."
  (:require [clojure.java.io :as io]
            [nido.core.api :as api]
            [nido.core.derivation :as derivation]
            [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]))

(defn- asked [socket req]
  (try (let [c (api/connect socket)]
         (try (api/request c req) (finally (api/disconnect c))))
       (catch Exception e {:none (str e)})))

(defn -main [home how & [rev]]
  (let [{:keys [socket read-socket release-file]} (release/paths home)
        start derivation/start]
    (alter-var-root
     #'derivation/start
     (constantly
      (fn [opts]
        (spit (io/file home "at-start.edn")
              (pr-str {:release (.isFile (io/file release-file))
                       :command (asked socket {:op :position})
                       :read (asked read-socket {:op :workstreams})}))
        (case how
          "fails" (throw (Error. "no engine"))
          "held"  (start (update opts :code (fn [code]
                                              #(do (while (not (.isFile (io/file home "go"))) (Thread/sleep 20))
                                                   (code)))))))))
    ;; the operator Enclosure, bound as the service's own entry point binds it: outside one the
    ;; reaper's first pass has no answer, and the core never serves
    (alter-var-root #'launch/*enclosure*
                    (constantly (delay (enclosure/make {:kind :operator :id (client/operator-key)} :operator {}))))
    ;; stands in for nido's own verb, which a drill has no checkout to ask
    (alter-var-root #'release/commit-gate-hooks (constantly (constantly {:PreToolUse []})))
    (release/run! {:home home :rev (or rev "drill") :probes {}})))
