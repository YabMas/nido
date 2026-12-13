(ns nido.design.explorer
  "fukan's explorer over a project's declared design, run as a process nido owns.

   The explorer is fukan's: it draws the declaration, and the viewer picks what to nest and what to
   link in the page. This namespace only starts one over a directory holding a declaration, says
   where it is listening once it is, and stops it. Like `nido.design.check` it shells to the
   project's fukan command and never reads the model itself.

   A directory rather than a revision, for the reason `nido.design.check/diff` takes one: the
   caller holds the revision, materializes it and hands the result down."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.design.check :as design]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]
            [nido.platform.process :as proc]))

(def ^:private announcement
  "The one line `fukan.cli explore` prints to stdout once it is listening."
  #"fukan explorer: http://localhost:(\d+)/")

(def ^:dynamic *runner*
  "The job port: (fn [argv {:dir :caps :budget :out-file :err-file}]) starting a fukan process as a
   :fukan-check Job in a :job Enclosure with `:caps` — owned by the calling Job, else its clutch's
   operator — and returning at once {:enclosure p :answer f}: `p` delivered its Enclosure once it
   runs (nil if it never does), `f` a future of how its Job ended. The Design band reaches no
   job-client, so it arrives here, bound by every composition root (bb.edn's :init). Unbound, no
   explorer starts: it never runs as no Job by omission [fukan-runs-as-a-capped-job]."
  nil)

(def ^:private explorer-budget
  "How long an explorer's Job may run: a day, after which it ends and the next visit starts one."
  "24h")

(defn- read-announcement
  "Wait for the announcement in `out-file`, the explorer's stdout as its Job runs, until `done`
   is realized with none: the port it announced, as a string, or nil."
  [out-file done]
  (loop []
    (let [said (some->> (try (slurp out-file) (catch Exception _ ""))
                        str/split-lines
                        (some #(second (re-find announcement %))))]
      (cond said            said
            (realized? done) (some->> (try (slurp out-file) (catch Exception _ ""))
                                      str/split-lines (some #(second (re-find announcement %))))
            :else           (do (Thread/sleep 200) (recur))))))

(defn- end-job!
  "End explorer Job `job` ({:enclosure :answer}): its Enclosure where it runs, else its launch,
   still waiting to be admitted, cancelled."
  [job]
  (if-let [enc (deref (:enclosure job) 0 nil)]
    (enclosure/end! launch/call! enc)
    (do (future-cancel (:answer job))
        (when-let [enc (deref (:enclosure job) 10000 nil)] (enclosure/end! launch/call! enc)))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :string [:? [:maybe :map]]] [:maybe :map]]}
  start!
  "Start fukan's explorer over the declaration in `dir`, read the way `project-name` configures,
   and answer the handle `address` and `stop!` take — nil when `dir` declares no design.

   Returns at once: the process takes seconds to build the model, and until it announces its port
   `address` answers `:starting` — and while its Job waits to be admitted. It listens on a port
   platform-process picked for it in the clutch's band and holds in the port ledger until its Job
   ends — it exits, `stop!` ends it or its budget runs out — or fails to launch, passed as fukan's
   --port, so two explorers, or an explorer and another server, never contend for one. It runs as
   a :fukan-check Job of its own (`*runner*`), owned by the calling Job or its clutch's operator,
   in a :job Enclosure capped as every fukan verb is (`nido.design.check/fukan-caps`)
   [fukan-runs-as-a-capped-job].

   `:plane` in `opts` names a plane fukan's producers read from the code under `dir`'s source root
   — `\"domain\"`, the Lexicon vocabulary — and builds the model with it, so a request may draw
   that plane; `dir` must then hold the code as well as the declaration."
  ([project-name dir] (start! project-name dir nil))
  ([project-name dir {:keys [plane]}]
   (when-let [{:keys [cmd spec-dirs]} (design/design-of project-name dir)]
     (let [owner  (str "explorer:" (name project-name) ":" (when plane (str plane ":")) dir)
           port   (binding [proc/*port-owner* owner]
                    (proc/find-available-port (proc/deterministic-port owner 20000 30000) 200))
           tmp    (str (fs/create-temp-dir {:prefix "nido-explorer-"}))
           out    (str (fs/path tmp "out"))
           err    (str (fs/path tmp "err"))
           ;; in `dir`, which the configured command reads its deps from
           argv   (into ["sh" "-c" "cd \"$0\" && exec \"$@\"" (str dir)]
                        (design/fukan-argv cmd (str dir) "explore"
                                           (cond-> ["--spec-dirs" (str/join "," spec-dirs)
                                                    "--port" (str port)]
                                             plane (into ["--plane" plane]))))
           job    (if-let [run *runner*]
                    (try (run argv {:dir (str dir) :caps design/fukan-caps :budget explorer-budget
                                    :out-file out :err-file err})
                         (catch Exception e {:because (or (ex-message e) (str e))}))
                    {:because "no job port is bound in this process: the explorer runs only as a Job"})
           status (atom (if (:answer job)
                          {:status :starting}
                          {:status :failed :error (str "the explorer could not be started: " (:because job))}))]
       (if-not (:answer job)
         (do (proc/release-ports! owner) (fs/delete-tree tmp))
         (future
           (let [said    (read-announcement out (:answer job))
                 failure (cond
                           (nil? said) nil
                           (= port (parse-long said)) (do (reset! status {:status :serving :port port}) nil)
                           ;; a port it chose itself lies outside what the clutch's ledger holds for it
                           :else (do (end-job! job)
                                     (str "fukan announced port " said ", not " port ", the port it was given")))
                 ;; once its Job has ended nothing listens on its port any more; a failure is said
                 ;; only then, so a start the failure prompts never has its own pick released here
                 a       (try @(:answer job) (catch Exception e {:answer :cancelled :because (ex-message e)}))]
             (proc/release-ports! owner)
             (when (or failure (nil? said))
               (reset! status {:status :failed
                               :error  (or failure
                                           (let [e (str/trim (try (slurp err) (catch Exception _ "")))]
                                             (if (str/blank? e)
                                               (str "fukan's Job ended: " (pr-str (select-keys a [:answer :state :outcome :refused :because])))
                                               e)))}))
             (try (fs/delete-tree tmp) (catch Exception _ nil)))))
       {:job (when (:answer job) job) :status status :owner owner}))))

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
    (when-let [job (:job handle)]
      (when-not (realized? (:answer job)) (end-job! job)))
    (some-> (:owner handle) proc/release-ports!))
  nil)
