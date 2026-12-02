(ns tasks.nido-nrepl
  "CLI entry point for nido:nrepl — a worktree's development nREPL, on a port platform-process
   picked for it."
  (:require [clojure.edn :as edn]
            [nido.platform.process :as proc]))

(defn ^{:malli/schema [:=> [:cat :map :string] [:tuple :int [:maybe :string]]]}
  bind-port
  "The port nido:nrepl started with `opts` in directory `dir` binds, and the owner it picked it
   for — nil when it was handed one. Handed `:port` with `:owner`, as a session's start hands it
   the port it picked for its runtime, it binds that port only when the clutch's port ledger holds
   it for that owner (`held-port!`); without `:port` it picks one from the clutch's band, held for
   \"nido:nrepl <dir>\" until release-ports! of it."
  [{:keys [port owner] :as opts} dir]
  (if (contains? opts :port)
    [(proc/held-port! port owner) nil]
    (let [owner (str "nido:nrepl " dir)]
      [(binding [proc/*port-owner* owner] (proc/find-available-port 7888 2000)) owner])))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run
  "Bind the worktree's nREPL on its port (`bind-port`), write .nrepl-port, and block. A port it
   picked is released when it exits. Usage: bb nido:nrepl [:port <n> :owner <owner>]"
  [& args]
  (let [opts   (apply hash-map (map #(try (edn/read-string %) (catch Exception _ %)) args))
        owner  (str "nido:nrepl " (System/getProperty "user.dir"))
        _      (.addShutdownHook (Runtime/getRuntime) (Thread. #(proc/release-ports! owner)))
        [port] (bind-port opts (System/getProperty "user.dir"))
        start! (requiring-resolve 'babashka.nrepl.server/start-server!)]
    (start! {:host "127.0.0.1" :port port})
    (spit ".nrepl-port" (str port))
    (println (str "nREPL on 127.0.0.1:" port " (.nrepl-port written)"))
    ;; Block on a promise of our own, never on a key of the server map:
    ;; its keys are babashka's internals and change between releases.
    (deref (promise))))
