(ns nido.session.service-job
  "A session service's Job, as the Session band reaches it (the factory design,
   ws-20261205-0d3cbd): each service a Session declares that starts a program of its own runs as
   its own Job, owned by the Session — the runtime it is part of — its Attempt started through
   platform-launch's `start-service!` in a :session Enclosure of its own, awaited by nobody
   [service-jobs] [service-launch-unawaited]. And the Session's chat, which is no Job: the
   Enclosure it runs in, recorded on the Session, and the conversations it runs, recorded on the
   Session or, for a chat run for no Session, on its clutch's operator [session-enclosure]
   [session-row].

   The Session band reaches neither the core nor the job-client, so both arrive through `*port*`,
   which the composition root of every process that brings Sessions up or down binds (bb.edn's
   :init, for every task and the services they start). Unbound, nothing starts and no down is
   committed: a program never starts unowned by omission.

   HIDES the Session's key, how its service Job and its chat's Enclosure are opened and recorded,
   and the Enclosure a service Job runs in."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]))

(def ^:dynamic *port*
  "The job port — a map, or a delay of one, of:
     :session-key (fn [project instance-id]) -> the Session's key, its Owner's id
     :open        (fn [{:session :project :instance-id :type :spec}]) -> the job-client's Handed
     :recorder    (fn [session job]) -> the recorder port its Attempt is started under
     :fail        (fn [session job why]) -> records a handed Job whose Attempt never started failed
     :down        (fn [{:session :dirs :chat}]) -> the job-client's DownCommitted, its chat metered
                  over the directories `:dirs`; committed, it names under :chats the Enclosures of
                  the chat it held, which `:chat` ends, keeps or leaves to another Session, and
                  under :held those of them one that ends it leaves running, since another Session
                  holds them still (`commit-down!`)
     :carry-chat  (fn [{:from :to :dirs}]) -> the job-client's answer recording on Session `:to`
                  the chat it takes over from Session `:from`, naming under :chats the Enclosures
                  that chat runs in (`carry-chat!`)
     :runner      (fn [type]) -> a runner of a command as a Job of JobType `type`
                  (`command-runner`)
     :chat-enclosure    (fn [{:session :project :instance-id}]) -> the job-client's answer naming
                        the Enclosure the Session's chat runs in until its next down
     :chat-conversation (fn [{:session :conversation}]) -> the job-client's answer recording a
                        chat's conversation on that Session, or on its clutch's operator where
                        :session is nil
   nil until a composition root binds it."
  nil)

(defn- port []
  (let [p *port*]
    (or (if (delay? p) @p p)
        (throw (ex-info (str "No job port is bound in this process: a session service starts only "
                             "as a Job its Session owns")
                        {:reason :no-job-port})))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  start!
  "Start `argv` as service `service`'s Job of runtime `instance-id` of `project`: open it under
   the Session, then start its Attempt in a :session Enclosure of its own, in `dir` with `env`
   added. Answers at once, never awaiting it: {:job :session :enclosure :launch-id} — the launch
   id names its run directory, where `exit-of` reads how it ended. Throws, nothing started, when
   the core refuses the Job or the launcher starts nothing; a Job opened whose Attempt did not
   start is recorded failed. It is told no Job of its starter's: it is the Session's, not theirs."
  [{:keys [project instance-id service argv dir env]}]
  (let [{:keys [session-key open recorder fail]} (port)
        session (session-key project instance-id)
        handed  (open {:session session :project project :instance-id instance-id
                       :type (keyword "service" (name service))
                       :spec {:service (name service) :argv (vec argv)}})]
    (when-not (= :admitted (:answer handed))
      (throw (ex-info (str "The core did not open " (name service) "'s Job: "
                           (or (some-> (:reason handed) name) (:cause handed) (pr-str handed)))
                      {:reason :service-job-refused :service service :handed handed})))
    (let [job (:job handed)
          lid (str session "/" job)
          enc (enclosure/make {:kind :session :id session} :session {})
          st  (binding [launch/*recorder* (recorder session job)]
                (launch/start-service! {:id lid :attempt 1 :argv (vec argv) :dir (some-> dir str)
                                        :env (merge {"NIDO_CORE_JOB" nil "NIDO_CORE_WS" nil "NIDO_CORE_WORK" nil} env)
                                        :session session}
                                       enc))]
      (if (:started st)
        {:job job :session session :enclosure (:id enc) :launch-id lid}
        (do (when-not (= :unrecorded (:refused st))
              (try (fail session job (:because st)) (catch Throwable _ nil)))
            (throw (ex-info (str (name service) " did not start: " (:because st))
                            {:reason :service-not-started :service service :refused (:refused st)})))))))

(defn ^{:malli/schema [:=> [:cat :map] :Exit]}
  exit
  "How a service Job's process ended, from the exit its wrapper kept: `job` is `start!`'s answer."
  [{:keys [launch-id]}]
  (launch/exit-of (str "attempt:1:" launch-id)))

(defn- session-of
  "Runtime `instance-id` of `project`'s Session, as port `p` records one."
  [p project instance-id]
  {:session ((:session-key p) project instance-id) :project project :instance-id instance-id})

(defn ^{:malli/schema [:function [:=> [:cat :any :string] :map]
                       [:=> [:cat :any :string [:sequential :string]] :map]
                       [:=> [:cat :any :string [:sequential :string] :any] :map]]}
  commit-down!
  "Commit a down of runtime `instance-id`'s Session before anything of it is stopped
   [service-launch-unawaited], its chat metered over `chat-dirs`, the directories it ran in
   [session-row]: {:answer :committed …}, the core's refusal, or that it was not
   reached — :no-port where no port is bound, :no-session where no project names it. `chat` says
   what becomes of the Session's chat [session-enclosure]: nil ends it, :kept leaves it running
   through a restart, and {:to instance-id} leaves it running on that runtime's Session."
  ([project instance-id] (commit-down! project instance-id []))
  ([project instance-id chat-dirs] (commit-down! project instance-id chat-dirs nil))
  ([project instance-id chat-dirs chat]
   (let [p *port*
         p (if (delay? p) @p p)]
     (cond
       (not p)       {:answer :no-port}
       (nil? project) {:answer :no-session}
       :else
       ((:down p) {:session ((:session-key p) project instance-id) :dirs (vec chat-dirs)
                   :chat (if-let [to (:to chat)] (session-of p project to) chat)})))))

(defn ^{:malli/schema [:=> [:cat :any :string :string [:sequential :string]] :any]}
  carry-chat!
  "Record the chat that ran on runtime `from`'s Session, in `dirs`, on runtime `to`'s, which its
   session has moved to: what `to`'s row meters it from [session-row]. Answers as the port does,
   or nil where no port is bound."
  [project from to dirs]
  (let [p *port*
        p (if (delay? p) @p p)]
    (when (and p project)
      ((:carry-chat p) {:from ((:session-key p) project from) :to (session-of p project to)
                        :dirs (vec dirs)}))))

(def ^:private probe-ms 10000)

(defn ^{:malli/schema [:=> [:cat [:sequential :string] [:sequential :string]] :boolean]}
  chat-may-run-in?
  "Whether a process in one of `enclosures`, which the sessions on one runtime share, sits in one of
   `dirs`, the directories of one of them: that its own chat runs. True too where that could not be
   read, so a caller that says nothing of a chat knows there is none."
  [enclosures dirs]
  (let [read  (mapv #(:members (enclosure/members launch/call! %)) enclosures)
        pids  (into [] (mapcat identity) read)
        dirs  (map #(str (fs/canonicalize %)) dirs)]
    (cond
      (some nil? read) true
      (empty? pids)    false
      :else
      (let [out  (:out (launch/sh! {:timeout-ms probe-ms} "lsof" "-a" "-d" "cwd" "-F" "n"
                                   "-p" (str/join "," pids)))
            cwds (keep #(when (str/starts-with? % "n") (subs % 1)) (str/split-lines (or out "")))]
        (or (empty? cwds)
            (boolean (some (fn [c] (some #(or (= c %) (str/starts-with? c (str % "/"))) dirs)) cwds)))))))

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe fn?]]}
  command-runner
  "The port's runner of a command as a Job of JobType `type` — (fn [argv {:dir :env :timeout-ms
   :echo?}]) answered as a CallResult [jobs-by-type] — or nil where no port is bound."
  [type]
  (let [p *port*
        p (if (delay? p) @p p)]
    (some-> (:runner p) (as-> r (r type)))))

(defn ^{:malli/schema [:=> [:cat :any :string] :Enclosure]}
  chat-enclosure
  "The Enclosure the chat of runtime `instance-id` of `project`'s Session runs in until the
   Session's next down, which ends it: recorded on the Session, made now when none was since its
   latest down [session-enclosure]. Throws, naming why, where no port is bound or the core refused
   it or could not be reached: a Session's chat runs nowhere else."
  [project instance-id]
  (let [{:keys [session-key chat-enclosure]} (port)
        a (chat-enclosure {:session (session-key project instance-id) :project project
                           :instance-id instance-id})]
    (or (:enclosure a)
        (throw (ex-info (str "The Session's chat Enclosure was not recorded: "
                             (or (some-> (:reason a) name) (:cause a) (pr-str a)))
                        {:reason :chat-enclosure-not-recorded :answer a})))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :any :string]] :string] :nil]}
  record-chat-conversation!
  "Record that a chat runs conversation `conversation` — the id its agent keeps its transcript
   under — on the Session of `[project instance-id]`, else, where that is nil, on its clutch's
   operator: what the Session's row, or the operator's day, is metered from [session-row].
   Throws, naming why, where no port is bound or the core refused it or could not be reached."
  [[project instance-id :as of] conversation]
  (let [{:keys [session-key chat-conversation]} (port)
        a (chat-conversation {:session (when of (session-key project instance-id))
                              :conversation conversation})]
    (when-not (= :recorded (:answer a))
      (throw (ex-info (str "The chat's conversation was not recorded: "
                           (or (some-> (:reason a) name) (:cause a) (pr-str a)))
                      {:reason :chat-conversation-not-recorded :answer a})))
    nil))
