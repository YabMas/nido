(ns nido.design.explorer
  "fukan's explorer over a project's declared design, run as a process nido owns.

   The explorer is fukan's: it draws the declaration, and the viewer picks what to nest and what to
   link in the page. This namespace only starts one over a directory holding a declaration, says
   where it is listening once it is, and stops it. Like `nido.design.check` it shells to the
   project's fukan command and never reads the model itself.

   A directory rather than a revision, for the reason `nido.design.check/diff` takes one: the
   caller holds the revision, materializes it and hands the result down."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.design.check :as design]
            [nido.platform.admission :as admission]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]
            [nido.platform.process :as proc]))

(defn- end-tree!
  "End process `pid` and every descendant it has."
  [pid]
  (when-let [h (.orElse (java.lang.ProcessHandle/of pid) nil)]
    (let [ds (vec (iterator-seq (.iterator (.descendants h))))]
      (.destroy h)
      (doseq [^java.lang.ProcessHandle d ds] (.destroy d)))))

(def ^:private announcement
  "The one line `fukan.cli explore` prints to stdout once it is listening."
  #"fukan explorer: http://localhost:(\d+)/")

(defn ^{:malli/schema [:=> [:cat :ProjectName :string] [:maybe :map]]}
  start!
  "Start fukan's explorer over the declaration in `dir`, read the way `project-name` configures,
   and answer the handle `address` and `stop!` take — nil when `dir` declares no design.

   Returns at once: the process takes seconds to build the model, and until it announces its port
   `address` answers `:starting` — and while it waits for memory, under its lease of the fukan
   kind, held for the process's life. It listens on a port platform-process picked for it in the
   clutch's band and holds in the port ledger until the process ends — it exits, `stop!` destroys
   it or this JVM shuts down — or fails to launch, passed as fukan's --port, so two
   explorers, or an explorer and another server, never contend for one. It is an owned process,
   started through platform-launch's start-owned! in a :job Enclosure of its own owned by its
   clutch's operator and capped as every fukan verb is (`nido.design.check/fukan-caps`), and dies
   with this one."
  [project-name dir]
  (when-let [{:keys [cmd spec-dirs]} (design/design-of project-name dir)]
    (let [owner  (str "explorer:" (name project-name) ":" dir)
          port   (binding [proc/*port-owner* owner]
                   (proc/find-available-port (proc/deterministic-port owner 20000 30000) 200))
          ;; the reservation ends with the process, however it ends: its exit, on its own or by
          ;; `stop!`, or this JVM's end, which ends it with its caller; a launch that starts
          ;; nothing gives it back at once
          argv   (admission/wrap-command
                  :fukan (vec (design/fukan-argv cmd (str dir) "explore"
                                                 ["--spec-dirs" (str/join "," spec-dirs)
                                                  "--port" (str port)])))
          sp     (try (launch/start-owned! (enclosure/make (:owner (launch/operator-enclosure)) :job
                                                           {:caps design/fukan-caps})
                                           ;; in `dir`, which the configured command reads its
                                           ;; deps from
                                           (into ["sh" "-c" "cd \"$0\" && exec \"$@\"" (str dir)] argv)
                                           {:in :kept :out :pipe :err :pipe} :caller)
                      (catch Exception e {:started false :because (or (ex-message e) (str e))}))
          _      (when-not (:started sp) (proc/release-ports! owner))
          status (atom (if (:started sp)
                         {:status :starting}
                         {:status :failed :error (str "the explorer could not be started: " (:because sp))}))
          pid    (:pid sp)
          err    (when (:started sp) (future (slurp (:err sp))))]
      ;; stdout carries the announcement and nothing else; stderr is kept for when it never comes
      (when (:started sp)
        (future
          ;; the reader is left open: closing stdout under a live server would fail its next write
          (let [line    (some #(when (re-find announcement %) %) (line-seq (io/reader (:out sp))))
                [_ said] (some->> line (re-find announcement))
                failure (cond
                          (nil? said) nil
                          (= port (parse-long said)) (do (reset! status {:status :serving :port port}) nil)
                          ;; a port it chose itself lies outside what the clutch's ledger holds for it
                          :else (do (end-tree! pid)
                                    (str "fukan announced port " said ", not " port ", the port it was given")))]
            ;; once the process has exited nothing listens on its port any more — waited for on the
            ;; process itself, not its streams, which a child it left may hold open; a failure is
            ;; said only then, so a start the failure prompts never has its own pick released here
            (some-> (.orElse (java.lang.ProcessHandle/of pid) nil) .onExit deref)
            (proc/release-ports! owner)
            (when (or failure (nil? said))
              (reset! status {:status :failed
                              :error  (or failure
                                          (let [e (str/trim (str (deref err 5000 "")))
                                                x (:exit (launch/exit-of (str (:enclosure sp) "/" pid)))]
                                            (if (str/blank? e) (str "fukan exited " x) e)))})))))
      {:pid pid :status status :owner owner})))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :map]}
  address
  "Where an explorer `start!` returned is, as far as it has said: `{:status :starting}`,
   `{:status :serving :port p}`, or `{:status :failed :error e}` when it exited without serving.
   An explorer that dies after serving keeps answering `:serving`; a request to it is refused, and
   the caller learns it there."
  [handle]
  (if handle @(:status handle) {:status :failed :error "no explorer was started"}))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :nil]}
  stop!
  "Stop an explorer `start!` returned. Stopping one that already exited is a no-op."
  [handle]
  (when handle
    (some-> (:pid handle) end-tree!)
    (some-> (:owner handle) proc/release-ports!))
  nil)
