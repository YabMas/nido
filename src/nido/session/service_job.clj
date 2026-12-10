(ns nido.session.service-job
  "A session service's Job, as the Session band reaches it (the factory design,
   ws-20261205-0d3cbd): each service a Session declares that starts a program of its own runs as
   its own Job, owned by the Session — the runtime it is part of — its Attempt started through
   platform-launch's `start-service!` in a :session Enclosure of its own, awaited by nobody
   [service-jobs] [service-launch-unawaited].

   The Session band reaches neither the core nor the job-client, so both arrive through `*port*`,
   which the composition root of every process that brings Sessions up or down binds (bb.edn's
   :init, for every task and the services they start). Unbound, nothing starts and no down is
   committed: a program never starts unowned by omission.

   HIDES the Session's key, how its service Job is opened and recorded, and the Enclosure it runs
   in."
  (:require [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]))

(def ^:dynamic *port*
  "The job port — a map, or a delay of one, of:
     :session-key (fn [project instance-id]) -> the Session's key, its Owner's id
     :open        (fn [{:session :project :instance-id :type :spec}]) -> the job-client's Handed
     :recorder    (fn [session job]) -> the recorder port its Attempt is started under
     :fail        (fn [session job why]) -> records a handed Job whose Attempt never started failed
     :down        (fn [{:session :dirs}]) -> the job-client's DownCommitted, its chat metered
                  over the directories `:dirs`
     :runner      (fn [type]) -> a runner of a command as a Job of JobType `type`
                  (`command-runner`)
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

(defn ^{:malli/schema [:function [:=> [:cat :any :string] :map]
                       [:=> [:cat :any :string [:sequential :string]] :map]]}
  commit-down!
  "Commit a down of runtime `instance-id`'s Session before anything of it is stopped
   [service-launch-unawaited], its chat metered over `chat-dirs`, the directories it ran in
   [session-row]: {:answer :committed …}, the core's refusal, or that it was not
   reached — :no-port where no port is bound, :no-session where no project names it."
  ([project instance-id] (commit-down! project instance-id []))
  ([project instance-id chat-dirs]
   (let [p *port*
         p (if (delay? p) @p p)]
     (cond
       (not p)       {:answer :no-port}
       (nil? project) {:answer :no-session}
       :else
       ((:down p) {:session ((:session-key p) project instance-id) :dirs (vec chat-dirs)})))))

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe fn?]]}
  command-runner
  "The port's runner of a command as a Job of JobType `type` — (fn [argv {:dir :env :timeout-ms
   :echo?}]) answered as a CallResult [jobs-by-type] — or nil where no port is bound."
  [type]
  (let [p *port*
        p (if (delay? p) @p p)]
    (some-> (:runner p) (as-> r (r type)))))
