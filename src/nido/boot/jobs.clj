(ns nido.boot.jobs
  "The job port a composition root binds for the Session band (`nido.session.service-job`): a
   Session's service Jobs opened, recorded and failed, and its downs committed, through the
   job-client and the core client. bb.edn's :init installs it, lazily, in every task's process —
   with the launcher's own ports for an owned process that is no Job's Attempt: the recorder that
   confirms its Owner durable, and its clutch's operator Enclosure (`launcher-ports`)."
  (:require [babashka.fs :as fs]
            [nido.coordinator.agent :as agent]
            [nido.core.client :as client]
            [nido.metrology.sample :as sample]))

(defn- up-since
  "When Session `session` last came up, as its stream records it: its first service Job opened
   after its previous down — the window its chat is metered over at the next down. Nil where the
   core cannot say."
  [session]
  (let [st (:state (client/state session))
        prev (or (:down-at st) 0)
        opened (keep #(let [at (get-in % [:machine :opened-at])] (when (and at (> at prev)) at))
                     (vals (:jobs st)))]
    (when (seq opened) (apply min opened))))

(defn- chat-tokens
  "What Session `session`'s chat spent in `dirs` since it came up, by model and kind — the tokens
   its AccountingRow carries [session-row]; none where nothing could be read."
  [session dirs]
  (or (when (seq dirs)
        (try (sample/dir-tokens (str (fs/path (fs/home) ".claude" "projects")) dirs (up-since session))
             (catch Exception _ nil)))
      {}))

(defn ^{:malli/schema [:=> [:cat] :map]}
  port
  "The job port, over this process's core client."
  []
  {:session-key client/session-key
   :open        agent/open-handed!
   :recorder    agent/recorder
   :fail        (fn [session job why]
                  (client/command! session (str "outcome/" session "/" job "/1")
                                   {:command :record-outcome :job job :attempt 1 :outcome :failed
                                    :detail {:reason :not-started :because (str why)}}))
   :down        (fn [{:keys [session dirs]}]
                  (agent/commit-session-down!
                   {:session session
                    :measured {:tokens (chat-tokens session dirs)}}))})

(defn ^{:malli/schema [:=> [:cat] :map]}
  launcher-ports
  "platform-launch's ports in a process that reaches the core through its client: :recorder, the
   job-client's `owner-recorder`, and :operator, its clutch's operator Enclosure."
  []
  {:recorder (agent/owner-recorder)
   :operator agent/operator-enclosure})

(defn- slurp-quietly [f] (try (slurp (str f)) (catch Exception _ "")))

(defn ^{:malli/schema [:=> [:cat :keyword] fn?]}
  command-runner
  "(fn [argv {:dir :env :timeout-ms :echo? :caps}]) running `argv` to its end as a Job of JobType
   `type`, in a :job Enclosure with `:caps` over its class's (a fukan check's memory cap),
   opened through the job-client under the calling Job, else its clutch's :operator Owner, its
   :timeout-ms its budget; answered as platform-launch's CallResult — its exit and output, that
   its budget ended it, or that it did not start and why. Its output is echoed as it runs only
   when `:echo?` says so. What a band that may not reach the job-client is handed to run a fukan
   check, a test suite or a landing as the Job it is [jobs-by-type]."
  [type]
  (fn [argv {:keys [dir env timeout-ms echo? caps]}]
    (let [tmp (fs/create-temp-dir {:prefix (str "nido-" (name type) "-")})
          out (str (fs/path tmp "out"))
          err (str (fs/path tmp "err"))]
      (try
        (let [a (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :env env :job-type type
                                :caps caps
                                :or-operator? true :quiet? (not echo?) :fresh-log? true
                                :out-file out :err-file err
                                :budget (str (max 1 (quot (long (+ timeout-ms 999)) 1000)) "s")})]
          (case (:answer a)
            :succeeded {:exit 0 :out (slurp-quietly out) :err (slurp-quietly err)}
            :ended     (let [o (:outcome a)]
                         (cond (= :exited (:ended o)) {:exit (:exit o) :out (slurp-quietly out) :err (slurp-quietly err)}
                               (= :clock (:ended o))  {:timed-out true}
                               :else {:exit -1 :out (slurp-quietly out)
                                      :err (str "its Job ended " (name (:state a)))}))
            {:not-started true
             :message (str "its Job did not run: " (name (:answer a)) " "
                           (or (some-> (:reason a) name) (:cause a) (:because a)
                               (some-> (:refused a) name) ""))}))
        (finally (try (fs/delete-tree tmp) (catch Exception _ nil)))))))
