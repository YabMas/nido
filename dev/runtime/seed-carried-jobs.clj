;; Write two command Jobs into a COPY of a clutch's core log, as the old machine's core would have
;; left them, for the cutover rehearsal (verify-cutover.sh) to see what the runtime's core makes of
;; each once imported. Run on the old side, before the export, with no core serving the copy:
;;   clojure -M dev/runtime/seed-carried-jobs.clj <copy home> <project> <old cwd> <old host>
;; - rehearsal-pending: admitted by no machine, never started — the runtime's core starts it, in
;;   the directory its spec names relocated (it prints where it ran);
;; - rehearsal-ended: its Attempt recorded as started by a launcher on the old host, and ended with
;;   its exit written while the host was retired (launch/jobs/<job>/attempt-<n>/exit) — the runtime's
;;   core reads its outcome from that exit, never fails it as gone with its launcher.
;; Prints {:pending <stream/job> :ended <stream/job>}. A command Job runs no agent.
(require '[nido.core.store :as store]
         '[nido.core.writer :as writer]
         '[nido.core.client :as client]
         '[clojure.java.io :as io])
(let [[home project cwd old-host] *command-line-args*
      st (store/open (str home "/core/core.db"))
      w  (writer/start st {})
      submit! (fn [env] (let [o (deref (writer/submit! w env) 60000 {:error :timeout})]
                          (when-not (seq (:events o)) (throw (ex-info (str "refused: " (pr-str o)) {:env env})))
                          o))
      spec  (fn [argv] {:executor :command :argv argv :cwd cwd})
      open! (fn [id argv]
              (let [ws (client/unit-of-work-key project id)]
                (submit! {:key (str "rehearsal/open/" id) :ws ws
                          :command {:command :start-unit-of-work
                                    :unit-of-work {:id id :project project :goal (str "rehearsal: " id)}
                                    :spec (spec argv)}})
                ws))
      report "echo \"NIDO-REPORT {:ran-in \\\"$(pwd)\\\" :host \\\"$(hostname)\\\"}\""
      pws  (open! "rehearsal-pending" ["sh" "-c" report])
      ews  (open! "rehearsal-ended" ["sh" "-c" report])
      ejob "rehearsal-ended first"]
  ;; the ended one's first Job started, admitted and its Attempt recorded, as the old core did
  (submit! {:key "rehearsal/start/ended" :ws ews
            :command {:command :start-job :job ejob :unit "rehearsal-ended" :spec (spec ["sh" "-c" report])}})
  (submit! {:key "rehearsal/admit/ended" :ws ews :command {:command :admit-job :job ejob}})
  (let [n (:attempt (get-in (store/state st ews) [:jobs ejob]))]
    (submit! {:key "rehearsal/attempt/ended" :ws ews
              :command {:command :record-attempt :job ejob :attempt n
                        :enclosure (str "rehearsal-host-" n)
                        :bound {:launcher {:host old-host :pid 999999 :process-started 1}}}})
    ;; what the host's launcher wrote of that Attempt, its exit among it (the pid and lock an export
    ;; leaves behind are not written)
    (let [d (io/file home "launch" "jobs" (java.net.URLEncoder/encode (str ews "/" ejob) "UTF-8") (str "attempt-" n))]
      (.mkdirs d)
      (spit (io/file d "spec.edn") (pr-str {:enclosure {:id (str "rehearsal-host-" n) :driver :host}}))
      (spit (io/file d "out") (str "NIDO-REPORT {:ran-in \"" cwd "\" :host \"" old-host "\"}\n"))
      (spit (io/file d "err") "")
      (spit (io/file d "exit") "0\n")))
  (writer/stop! w)
  (store/close st)
  (prn {:pending (str pws "/rehearsal-pending first") :ended (str ews "/" ejob)})
  (shutdown-agents)
  (System/exit 0))
