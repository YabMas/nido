(ns nido.boot.jobs
  "The job port a composition root binds for the Session band (`nido.session.service-job`): a
   Session's service Jobs opened, recorded and failed, and its downs committed, through the
   job-client and the core client. bb.edn's :init installs it, lazily, in every task's process —
   with the launcher's own ports for an owned process that is no Job's Attempt: the recorder that
   confirms its Owner durable, and its clutch's operator Enclosure (`launcher-ports`)."
  (:require [babashka.fs :as fs]
            [nido.coordinator.agent :as agent]
            [nido.coordinator.record.accounting :as accounting]
            [nido.core.client :as client]
            [nido.core.domain :as domain]
            [nido.metrology.sample :as sample]))

(defn- up-since
  "When Session `session` last came up, as its stream records it (`domain/session-up-since`) — the
   window its chat is metered over at the next down. Nil where the core cannot say."
  [session]
  (some-> (:state (client/state session)) domain/session-up-since))

(defn- chat-conversations
  "What Session `session`'s chat spent in `dirs` since it came up, by conversation, model and kind
   — what its AccountingRow carries [session-row]: every conversation run there but those a Job's
   AccountingRow names, which are counted on that row [tokens-only-from-the-store]; none where
   nothing could be read, or where which conversations are Jobs' could not be."
  [session dirs]
  (or (when (seq dirs)
        (try (let [since (up-since session)
                   jobs  (accounting/job-conversations (or since 0) (inc (System/currentTimeMillis)))]
               (when-let [owned (:conversations jobs)]
                 (apply dissoc
                        (sample/dir-conversations (str (fs/path (fs/home) ".claude" "projects")) dirs since)
                        owned)))
             (catch Exception _ nil)))
      {}))

(declare command-runner)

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
                    :measured {:conversations (chat-conversations session dirs)}}))
   :runner      (fn [type] (command-runner type))})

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

(defn ^{:malli/schema [:=> [:cat :keyword] fn?]}
  background-runner
  "(fn [argv {:dir :caps :budget :out-file :err-file}]) starting `argv` as a Job of JobType `type`
   — opened through the job-client under the calling Job, else its clutch's :operator Owner, in a
   :job Enclosure with `:caps` over its class's, its :budget its budget — and returning at once:
   {:enclosure p :answer f}, `p` a promise delivered the Enclosure its Attempt runs in once it is
   admitted and started (nil if it never is), `f` a future of the launch's JobAnswer. Its stdout
   goes to `:out-file` as it runs. Interrupting `f` while it waits to be admitted cancels its Job.
   What a band that may not reach the job-client is handed to run a long-lived fukan verb, the
   explorer, as the Job it is [fukan-runs-as-a-capped-job]."
  [type]
  (fn [argv {:keys [dir caps budget out-file err-file]}]
    (let [enc (promise)]
      {:enclosure enc
       :answer (future
                 (try (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :job-type type
                                      :caps caps :or-operator? true :quiet? true :fresh-log? true
                                      :out-file out-file :err-file err-file :budget budget
                                      :on-start #(deliver enc (:enclosure %))})
                      (finally (deliver enc nil))))})))
