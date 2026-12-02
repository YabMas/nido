(ns nido.design.explorer
  "fukan's explorer over a project's declared design, run as a process nido owns.

   The explorer is fukan's: it draws the declaration, and the viewer picks what to nest and what to
   link in the page. This namespace only starts one over a directory holding a declaration, says
   where it is listening once it is, and stops it. Like `nido.design.check` it shells to the
   project's fukan command and never reads the model itself.

   A directory rather than a revision, for the reason `nido.design.check/diff` takes one: the
   caller holds the revision, materializes it and hands the result down."
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.design.check :as design]
            [nido.platform.admission :as admission]
            [nido.platform.process :as proc]))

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
   explorers, or an explorer and another server, never contend for one. It runs placed as a capped
   job, as every fukan verb does (`nido.design.check/fukan-argv`). The process dies with this
   one."
  [project-name dir]
  (when-let [{:keys [cmd spec-dirs]} (design/design-of project-name dir)]
    (let [owner  (str "explorer:" (name project-name) ":" dir)
          port   (binding [proc/*port-owner* owner]
                   (proc/find-available-port (proc/deterministic-port owner 20000 30000) 200))
          ;; the reservation ends with the process, however it ends: its exit, on its own or by
          ;; `stop!`, or this JVM's shutdown, which destroys it; a launch that throws starts none
          proc   (try (process/process (admission/wrap-command
                                        :fukan (vec (design/fukan-argv cmd (str dir) "explore"
                                                                       ["--spec-dirs" (str/join "," spec-dirs)
                                                                        "--port" (str port)])))
                                       {:dir (str dir) :err :string
                                        :shutdown (fn [p]
                                                    (process/destroy-tree p)
                                                    ;; released once it has gone: a port still
                                                    ;; listened on stays held
                                                    (.waitFor ^Process (:proc p) 5 java.util.concurrent.TimeUnit/SECONDS)
                                                    (proc/release-ports! owner))})
                      (catch Exception e (proc/release-ports! owner) (throw e)))
          status (atom {:status :starting})]
      ;; stdout carries the announcement and nothing else; stderr is kept for when it never comes
      (future
        ;; the reader is left open: closing stdout under a live server would fail its next write
        (let [line    (some #(when (re-find announcement %) %) (line-seq (io/reader (:out proc))))
              [_ said] (some->> line (re-find announcement))
              failure (cond
                        (nil? said) nil
                        (= port (parse-long said)) (do (reset! status {:status :serving :port port}) nil)
                        ;; a port it chose itself lies outside what the clutch's ledger holds for it
                        :else (do (process/destroy-tree proc)
                                  (str "fukan announced port " said ", not " port ", the port it was given")))]
          ;; once the process has exited nothing listens on its port any more — waited for on the
          ;; process itself, not its streams, which a child it left may hold open; a failure is
          ;; said only then, so a start the failure prompts never has its own pick released here
          (.waitFor ^Process (:proc proc))
          (proc/release-ports! owner)
          (when (or failure (nil? said))
            (reset! status {:status :failed
                            :error  (or failure
                                        (let [{:keys [exit err]} @proc
                                              e (str/trim (str err))]
                                          (if (str/blank? e) (str "fukan exited " exit) e)))}))))
      {:proc proc :status status :owner owner})))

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
    (process/destroy (:proc handle))
    (some-> (:owner handle) proc/release-ports!))
  nil)
