(ns nido.boot.jobs
  "The job port a composition root binds for the Session band (`nido.session.service-job`): a
   Session's service Jobs opened, recorded and failed, its chat's Enclosure and a chat's
   conversations recorded, and its downs committed, through the job-client and the core client.
   bb.edn's :init installs it, lazily, in every task's process, beside the launcher's own ports
   (`nido.boot.launcher`)."
  (:require [babashka.fs :as fs]
            [nido.coordinator.agent :as agent]
            [nido.core.client :as client]
            [nido.core.domain :as domain]
            [nido.platform.enclosure.container :as container]
            [nido.metrology.sample :as sample]
            [nido.session.state :as sstate]))

(defn- chat-measured
  "What Session `session`'s chat spent since its latest down, in `dirs` and in the worktree and home
   of every session of `project` it carried since then (`domain/session-carried`) — one stopped
   while another was up committed no down of its own — as {:conversations tokens} by conversation,
   model and kind — what its AccountingRow carries [session-row]: the Claude conversations its chat
   recorded on it since then (`domain/session-chat-conversations`) and no other, and the interactive
   Codex conversations run in `dirs` since then (`sample/dir-codex-conversations`) — a terminal Codex
   names its conversation only once it runs, so none is recorded — never a `codex exec` one; so a
   headless Job run in the same directories is counted on its own row alone
   [tokens-only-from-the-store]. What did not read is left out and said in :unread, the first of it:
   a Codex rollout that does not read among them, since only it says whose it is."
  [session project dirs]
  (let [unread  (volatile! nil)
        unread! (fn [why] (vswap! unread #(or % why)))
        reading (fn [f] (try (f) (catch Exception e (unread! (or (ex-message e) (str (class e)))) nil)))
        r       (reading #(client/state session))
        st      (:state r)
        _       (when (client/unavailable? r) (unread! "the core did not say which conversations it had"))
        dirs    (into [] (comp (map str) (distinct))
                      (concat dirs (mapcat (fn [[nm worktree]]
                                             [worktree (sstate/session-home-dir (name project) nm)])
                                           (some-> st domain/session-carried))))
        ids     (some-> st domain/session-chat-conversations set)
        ;; A terminal Codex chat's interactive rollouts in the Session's directories are its
        ;; chat's, from when its chat Enclosure first opened. With no such time there was no
        ;; chat, and a window from nothing would read every rollout the machine ever wrote.
        since   (or (:down-at st) (some->> (:chat-enclosures st) (keep :at) seq (apply min)))
        tokens  (merge
                 (when (seq ids)
                   (reading #(select-keys (sample/dir-conversations
                                           (str (fs/path (fs/home) ".claude" "projects")) dirs (:down-at st) nil
                                           (fn [conv why] (when (or (nil? conv) (ids conv)) (unread! why))))
                                          ids)))
                 (when since
                   (reading #(sample/dir-codex-conversations (str (fs/path (fs/home) ".codex" "sessions")) dirs since nil
                                                             (fn [_ why] (unread! why))))))]
    (cond-> {:conversations (or tokens {})}
      @unread (assoc :unread @unread))))

(declare command-runner)

(def ^:private harness-driver
  "The test harness's Enclosure driver (`nido.test.enclosure-driver`, test support on bb's
   classpath): the one driver that encloses outside nido's runtime."
  'nido.test.enclosure-driver)

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  harness-outside-runtime!
  "Outside nido's runtime, register the harness's Enclosure driver in this process, so the Jobs it
   opens — a landing's own, its check's fukan readings, its suite — run as process groups of this
   host, as `bb nido:test`'s children do; answers true there. In the runtime it registers nothing
   and answers false: there every Job is a container of its own. What lets nido land the change
   that moves it into its runtime from a host checkout, before any clutch runs there
   (`tasks.nido-land`)."
  []
  (if (container/runtime?)
    false
    (do ((requiring-resolve (symbol (str harness-driver) "register!"))) true)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  port
  "The job port, over this process's core client."
  []
  {:session-key client/session-key
   :up          (fn [{:keys [session project instance-id name member]}]
                  (agent/record-session-member! {:session session :project project :instance-id instance-id
                                                 :name name :member member :up? true}))
   :stopped     agent/record-session-stopped!
   :down        (fn [{:keys [session project dirs stopped]}]
                  (agent/commit-session-down!
                   {:session session :stopped stopped
                    :measured (chat-measured session project dirs)}))
   :chat-enclosure    agent/open-chat-enclosure!
   :chat-conversation agent/record-chat-conversation!
   :runner      (fn [type] (command-runner type))
   :session-verb (fn [req] (client/runtime! :session req))
   :session-wait (fn [id] (client/runtime! :session-wait {:id id}))
   :chat-agent   (fn [req] (if (container/runtime?)
                             (client/runtime! :chat req)
                             {:refused "a chat runs only in nido's runtime"}))
   :claude-token (fn [] (client/runtime! :claude-token nil))})

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  ended
  "How the Job `{:stream :job}` a runner's `:on-open` was handed ended, as the core committed it
   (`agent/job-end`); nil while it runs, or where the core did not say."
  [{:keys [stream job]}]
  (agent/job-end stream job))

(defn- slurp-quietly [f] (try (slurp (str f)) (catch Exception _ "")))

(defn ^{:malli/schema [:=> [:cat :keyword] fn?]}
  command-runner
  "(fn [argv {:dir :env :timeout-ms :echo? :caps :cpu :memory :on-start}]) running `argv` to its end as a Job of
   JobType `type`, in a :job Enclosure with `:caps` over its class's (a fukan check's memory cap),
   requesting `:cpu` centicores and `:memory` bytes of the machine where it says (else its JobType's figures),
   opened through the job-client under the calling Job, else its clutch's :operator Owner, its
   :timeout-ms its budget; answered as platform-launch's CallResult — its exit and output, that
   its budget ended it, or that it did not start and why. Its output is echoed as it runs only
   when `:echo?` says so; `:on-start` is handed its Attempt's Started — its :enclosure — once it
   runs. What a band that may not reach the job-client is handed to run a fukan
   check, a test suite or a landing as the Job it is [jobs-by-type]."
  [type]
  (fn [argv {:keys [dir env timeout-ms echo? caps cpu memory on-start]}]
    (let [tmp (fs/create-temp-dir {:prefix (str "nido-" (name type) "-")})
          out (str (fs/path tmp "out"))
          err (str (fs/path tmp "err"))]
      (try
        (let [a (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :env env :job-type type
                                :caps caps :cpu cpu :memory memory :on-start on-start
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
  "(fn [argv {:dir :caps :cpu :job-type :budget :out-file :err-file :on-open}]) starting `argv` as a
   Job of JobType `type`, or of the `:job-type` its caller names, requesting `:cpu` centicores of
   the machine where it says (else its JobType's figure)
   — opened through the job-client under the calling Job, else its clutch's :operator Owner, in a
   :job Enclosure with `:caps` over its class's, its :budget its budget — and returning at once:
   {:enclosure p :answer f}, `p` a promise delivered the Enclosure its Attempt runs in once it is
   admitted and started (nil if it never is), `f` a future of the launch's JobAnswer. Its stdout
   goes to `:out-file` as it runs; `:on-open` is handed the Job once the core took it, {:stream :job}.
   Interrupting `f` while it waits to be admitted
   cancels its Job.
   What a band that may not reach the job-client is handed to run a long-lived fukan verb, the
   explorer, as the Job it is [fukan-runs-as-a-capped-job]."
  [type]
  (fn [argv {:keys [dir caps cpu job-type budget out-file err-file on-open]}]
    (let [enc (promise)]
      {:enclosure enc
       :answer (future
                 (try (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :job-type (or job-type type)
                                      :caps caps :cpu cpu :or-operator? true :quiet? true :fresh-log? true
                                      :out-file out-file :err-file err-file :budget budget
                                      :on-open on-open
                                      :on-start #(deliver enc (:enclosure %))})
                      (finally (deliver enc nil))))})))
