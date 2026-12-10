(ns nido.boot.jobs
  "The job port a composition root binds for the Session band (`nido.session.service-job`): a
   Session's service Jobs opened, recorded and failed, its chat's Enclosure and a chat's
   conversations recorded, and its downs committed, through the job-client and the core client.
   bb.edn's :init installs it, lazily, in every task's process — with the launcher's own ports for an owned process that is no Job's Attempt: the recorder that
   confirms its Owner durable, and its clutch's operator Enclosure (`launcher-ports`)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.coordinator.agent :as agent]
            [nido.core.client :as client]
            [nido.core.domain :as domain]
            [nido.metrology.sample :as sample]))

(defn- chat-conversations
  "What Session `session`'s chat spent in `dirs` since its latest down, by conversation, model and
   kind — what its AccountingRow carries [session-row]: the conversations its chat recorded on it
   since then (`domain/session-chat-conversations`) and no other, so a headless Job run in the
   same directories is counted on its own row alone [tokens-only-from-the-store]; none where
   nothing could be read."
  [session dirs]
  (or (when (seq dirs)
        (try (let [st  (:state (client/state session))
                   ids (some-> st domain/session-chat-conversations)]
               (when (seq ids)
                 (select-keys (sample/dir-conversations (str (fs/path (fs/home) ".claude" "projects")) dirs
                                                        (:down-at st))
                              ids)))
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
   :chat-enclosure    agent/open-chat-enclosure!
   :chat-conversation agent/record-chat-conversation!
   :runner      (fn [type] (command-runner type))})

(defn- operator-in-store
  "Whether its clutch's operator `owner` is durable in the core store when no core answers — a
   verb run while the core is stopped (its start, an upgrade, a split): the :operator-opened its
   stream begins with, read by a bounded `sqlite3 -readonly` call; `unreached`, the client's
   answer, when the store holds none or could not be read [owned-before-it-exists]."
  [{:keys [id]} unreached]
  (let [db (str (:db ((requiring-resolve 'nido.core.release/paths))))]
    (if-not (fs/exists? db)
      unreached
      (let [r  ((requiring-resolve 'nido.platform.launch/call!)
                ["sqlite3" "-readonly" db (str "SELECT data FROM events WHERE ws = '" id "' ORDER BY pos LIMIT 1")]
                {:timeout-ms 30000})
            e  (when (= 0 (:exit r)) (try (some-> (:out r) str/trim not-empty edn/read-string)
                                          (catch Exception _ nil)))
            at (get-in e [:operator :at])]
        (cond
          (not= 0 (:exit r)) unreached
          (and (= :operator-opened (:event e)) (= id (get-in e [:operator :id])))
          {:recorded :committed :position 0 :committed-at (if (int? at) at 0)}
          :else {:recorded :refused :reason :owner-not-held})))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  launcher-ports
  "platform-launch's ports in a process that reaches the core through its client: :recorder, the
   job-client's `owner-recorder` — its clutch's operator, when no core answers, confirmed by its
   store instead (`operator-in-store`) — and :operator, its clutch's operator Enclosure."
  []
  (let [r (agent/owner-recorder)]
    {:recorder (update r :owner (fn [owner-recorded]
                                  (fn [owner]
                                    (let [a (owner-recorded owner)]
                                      (if (and (= :unreachable (:recorded a)) (= :operator (:kind owner)))
                                        (operator-in-store owner a)
                                        a)))))
     :operator agent/operator-enclosure}))

(defn- slurp-quietly [f] (try (slurp (str f)) (catch Exception _ "")))

(defn ^{:malli/schema [:=> [:cat :keyword] fn?]}
  command-runner
  "(fn [argv {:dir :env :timeout-ms :echo? :caps :on-start}]) running `argv` to its end as a Job of JobType
   `type`, in a :job Enclosure with `:caps` over its class's (a fukan check's memory cap),
   opened through the job-client under the calling Job, else its clutch's :operator Owner, its
   :timeout-ms its budget; answered as platform-launch's CallResult — its exit and output, that
   its budget ended it, or that it did not start and why. Its output is echoed as it runs only
   when `:echo?` says so; `:on-start` is handed its Attempt's Started — its :enclosure — once it
   runs. What a band that may not reach the job-client is handed to run a fukan
   check, a test suite or a landing as the Job it is [jobs-by-type]."
  [type]
  (fn [argv {:keys [dir env timeout-ms echo? caps on-start]}]
    (let [tmp (fs/create-temp-dir {:prefix (str "nido-" (name type) "-")})
          out (str (fs/path tmp "out"))
          err (str (fs/path tmp "err"))]
      (try
        (let [a (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :env env :job-type type
                                :caps caps :on-start on-start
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
