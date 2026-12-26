(ns tasks.nido-intake
  "`bb nido:intake:run` — the intake host in the foreground, as its supervised service runs it."
  (:require [nido.boot.intake :as intake]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]
            [nido.platform.task-args :as task-args]))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} run
  "Run the intake host until the process ends. [:poll-ms <n>]"
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    ;; In nido's runtime intake reaches the runtime and outlives an upgrade that cut off its core:
    ;; it puts such a core back — at once as it starts, before anything that needs the core, and
    ;; every five minutes after — and the core, serving again, recovers the rest of the upgrade
    ;; (`runtime/watch-cut-off-upgrades!`). Intake starts no upgrader: only the core does.
    (when (and (container/runtime?) (not (container/delegated?))
               (seq (System/getenv "NIDO_CTL_SOCKET")))
      (try (runtime/restore-cut-off-core! launch/call!) (catch Throwable _ nil))
      (runtime/watch-cut-off-upgrades! launch/call! 300000 {:core-only? true}))
    (intake/run! :poll-ms (or (some-> (:poll-ms opts) str parse-long) 1000))))
