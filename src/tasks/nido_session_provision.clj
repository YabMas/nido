(ns tasks.nido-session-provision
  "`bb nido:session:provision` — the session verb core-provision calls for a unit's session.

   Brings the named session's working copy and services up, stops them, or destroys the session,
   through session-lifecycle alone: no workstream is recorded, no conductor or seat is carried, no
   agent is started. Idempotent, so an attempt made twice does the work once.

     bb nido:session:provision :project <p> :want up|stopped|destroyed <session> [:path <worktree>]
                               [:profile <session-profile>] [:runtime-key <ws-id>]
                               [:for-ws <core key> :for-unit <unit>]
     bb nido:session:provision :check true

   `:profile` names the session profile to bring the session up with (default :full).

   A session an open workstream holds comes up on that workstream's runtime, as every other
   starting verb brings it: under its own name it would be a fresh runtime, without the database
   the workstream's was isolated onto. The core names the workstream as `:runtime-key`; a call
   made by hand, which names none, asks the core which workstream holds the session. A stop goes to
   the runtime the session's registry entry names; where it has no entry any more — a down made
   while the core was away removed it — to the one the core names, which still owes its down.

   The core names the unit a start is for (`:for-ws`, its workstream's core key, and `:for-unit`),
   so a start that fails is kept with that unit as its origin rather than as a person's. The two
   count only together, and are read verbatim. A destroy is told `:for-ws` alone: the workstream
   that work the session leaves uncommitted is kept under. The session's starts wait in the admission class of
   the stream named: :unit for a workstream's, :background for a UnitOfWork's.

   Its last line of output is an EDN map: {:cwd <worktree>} for up — with `:writable`, the
   absolute dirs of the project's design declaration in that worktree, when it declares one: what a
   turn held read-only until its design clears may still edit — and `:session`, the core's name for
   the Session it came up on, whose Enclosures its removal waits on — {:stopped true} with that
   `:session` too, the Session it was brought down on,
   {:destroyed true}, {:ok true} for :check — or {:error <message>} with exit 1, carrying
   `:refused` and the `:path` kept when session-lifecycle refused to remove a directory: :not-owned
   for one that is not the session's own, :uncommitted-work for one whose work would go with it."
  (:require [babashka.fs :as fs]
            [nido.coordinator.record.workstream :as cws]
            [nido.core.client :as client]
            [nido.design.check :as design-check]
            [nido.platform.admission :as admission]
            [nido.platform.task-args :as task-args]
            [nido.session.lifecycle :as lifecycle]))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string] [:maybe [:vector :string]]]}
  writable-dirs
  "The absolute dirs `project`'s design declaration lives in under `worktree`, or nil when the
   project declares none there. Read here, outside the core, so the core carries them as opaque
   paths and never learns what a declaration is."
  [project worktree]
  (when-let [{:keys [spec-dirs]} (and project (design-check/design-of project worktree))]
    (not-empty (vec (for [d spec-dirs] (str (fs/canonicalize (fs/path worktree d))))))))

(defn- on-its-workstream
  "`lopts` naming the runtime `session` comes up on: `runtime-key` when the caller gave one, else
   the open workstream that holds the session. Unchanged when none does, or when the core does
   not answer — the start then goes ahead under the session's own name, as it did before it
   asked."
  [lopts session runtime-key]
  (if-let [k (or (some-> runtime-key str not-empty)
                 (try (cws/of-session (keyword (:project lopts)) session)
                      (catch Exception _ nil)))]
    (assoc lopts :runtime-key k)
    lopts))

(defn- session-key
  "The core's name for the Session runtime `instance-id` of `lopts`'s project is, or nil."
  [lopts instance-id]
  (try (some->> instance-id ((requiring-resolve 'nido.core.client/session-key) (:project lopts)))
       (catch Throwable _ nil)))

(defn- unit-class
  "The admission class a session the core brings up for the unit of stream `for-ws` starts in, read
   from the stream the core named [order-is-class-then-arrival]: a workstream's unit is :unit, a
   UnitOfWork's — a trigger's fire — :background; nil where the core named none (a call made by
   hand, which keeps its own)."
  [for-ws]
  (when (some? for-ws)
    (if (client/unit-of-work-key? (str for-ws)) :background :unit)))

(defn- result! [m code]
  (prn m)
  (flush)
  (System/exit code))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  provision
  "The verb. See the namespace doc."
  [& args]
  (let [[positionals opts] (task-args/split-args args #{:for-ws :for-unit})
        session (first positionals)
        lopts (cond-> {:project (some-> (:project opts) str)}
                (:path opts)    (assoc :path (str (:path opts)))
                (and (:for-ws opts) (:for-unit opts))
                (assoc :origin {:kind :unit :ws (str (:for-ws opts)) :unit (str (:for-unit opts))})
                (:profile opts) (assoc :session-profile (keyword (name (:profile opts)))))]
    (try
      (cond
        (:check opts) (result! {:ok true} 0)
        (nil? session) (result! {:error "a session name is required"} 1)
        :else
        (case (some-> (:want opts) name)
          "up"        (do ;; The verb enters admission itself, only where it brings something up — a
                          ;; stop, a destroy or the core's :check probe takes no lease — and where the
                          ;; start asks for it (`lifecycle/*admit*`): holding the session's lock, once
                          ;; what waits for another start's admission is had [no-hold-and-wait] — in
                          ;; the class of the stream the core named [order-is-class-then-arrival].
                          (binding [admission/*stated-class* (unit-class (:for-ws opts))
                                    lifecycle/*admit*
                                    (delay
                                      (admission/enter! :session-start
                                                        (cond-> {:owner   {:kind :verb :id "nido:session:provision"}
                                                                 :on-wait #(binding [*out* *err*]
                                                                             (println (str "nido admission: waiting to bring " session " up — " %)))}
                                                          (unit-class (:for-ws opts)) (assoc :class (unit-class (:for-ws opts))))))]
                            (lifecycle/up! session (on-its-workstream lopts session (:runtime-key opts))))
                          (let [cwd      (str (:wt-path (lifecycle/session-coords session lopts)))
                                writable (try (writable-dirs (:project lopts) cwd)
                                              (catch Throwable _ nil))
                                runtime  (session-key lopts (:instance-id (lifecycle/runtime-of session lopts)))]
                            (result! (cond-> {:cwd cwd}
                                       writable (assoc :writable writable)
                                       runtime  (assoc :session runtime))
                                     0)))
          "stopped"   (let [lopts   (cond-> lopts
                                      (and (:runtime-key opts) (nil? (:on (lifecycle/session-coords session lopts))))
                                      (assoc :runtime-key (str (:runtime-key opts))))
                            runtime (session-key lopts (:instance-id (lifecycle/session-coords session lopts)))]
                        (lifecycle/down! session lopts)
                        (result! (cond-> {:stopped true} runtime (assoc :session runtime)) 0))
          "destroyed" (do (lifecycle/destroy! session (cond-> lopts (:for-ws opts) (assoc :workstream (str (:for-ws opts)))))
                          (result! {:destroyed true} 0))
          (result! {:error (str "unknown :want " (:want opts))} 1)))
      (catch Throwable t
        (result! (cond-> {:error (or (ex-message t) (str t))}
                   (#{:not-owned :uncommitted-work} (:reason (ex-data t)))
                   (merge {:refused (:reason (ex-data t))} (select-keys (ex-data t) [:path :why-kept])))
                 1)))))
