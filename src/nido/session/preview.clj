(ns nido.session.preview
  "A session's code served as a dashboard, by a process of its own: how a person sees what an
   agent changed before it lands.

   HIDES how a preview is built and kept: its classpath — the `src`, the `resources` and
   the libraries of the session's worktree, then the dependencies of the process asking from outside
   nido's own tree — where it runs, the port it
   holds until it stops, and that a refresh is a restart of it. In nido's runtime it runs in a
   container of its own, a Job's, which mounts neither the clutch's secrets nor its control volume:
   a session's code never runs in the dashboard's container, which holds both. On a host it is a
   process of the dashboard's Enclosure.

   A caller that frames the preview inside a page of its own reaches it by `forward!`; a caller that
   opens a whole page of the preview asks for its `url`, so the page and every request it makes —
   its stream, its links — are the preview's own. In nido's runtime that is a host name of its own on
   the dashboard's published port, which the dashboard joins to the preview (`running-at`,
   `nido.ui.session-route`). Only `url`, `ensure!` and `refresh!` start one, which their callers ask
   for a request that carries the person's key; `forward!` and `running-at` answer for one that
   runs. A preview's own process is a dashboard that drives no side chat (`previewing?`).

   A restart rather than a reload: a fresh process reads the worktree as it is, so what the preview
   shows never depends on what an earlier version of the code left loaded. It costs under a second,
   and it is why the preview cannot hold anything that must outlive a turn — a conversation lives
   in `nido.session.chat`, in the long-lived process, for exactly that reason.

   A preview takes a lease of its kind (`nido.platform.admission`), its start waiting in its own
   process until its memory fits, a person waiting on it. A start that waits past `wait-told-ms`
   is answered so (`waiting?`) and goes on waiting: whoever asks again finds it, and
   `await-started!` says when it has come up.

   It ends with whatever it was opened for: its chat's close (`stop!`), its session's down and
   destroy, which any container of the clutch may run (`stop!` reads the record) and which first
   say that no preview starts from then on (`hold!`, until a later up's `allow!`), its clutch's down,
   which removes every container of the clutch; and by itself once nobody has used it for `idle-ms`,
   which this process watches: a request forwarded to it, a connection joined to it for as long as
   it is open (`joined!`), and a start or a refresh are its uses.

   Only nido can be previewed this way: the process runs nido's own dashboard task out of the
   checkout. What a preview runs as is written under nido's home — its Enclosure, or its pid with the
   host it is a process of and when it started — so one left by a dashboard that has since been
   replaced is reached until it is started anew, and is then stopped rather than leaked. A recorded
   pid that is no longer that process is forgotten, never signalled. Its port is never reused from
   the record: every start takes the port platform-process picks for the preview. A start given up
   whose container could not be confirmed ended keeps its record, marked so, and the watch tries
   again until it is."
  (:require [babashka.classpath :as cp]
            [org.httpkit.client :as http]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.admission :as admission]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.lock :as lock]
            [nido.platform.process :as proc]
            [nido.session.container :as csession]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.state :as state])
  (:import (java.net Socket)))

(defonce ^:private previews
  ;; [project session] -> {:port int, and :enclosure its Job container's id or :pid its process}
  (atom {}))

(defonce ^:private starts
  ;; [project session] -> how the last start stands: {} while it runs, {:waited true} once it was left
  ;; waiting for memory (with :admitted ms, when the watch first found it admitted), {:why str} once it
  ;; failed; none once it came up, or its preview was stopped.
  ;; Written only holding `previews`' monitor, as every start and stop does.
  (atom {}))

(def ^:private start-timeout-ms
  "How long a preview is given to answer once it was admitted."
  30000)

(def ^:private wait-told-ms
  "How long a start waits for memory before whoever asked for it is told so."
  3000)

(def ^:private idle-ms
  "How long a preview nobody uses is kept, as an idle chat's agent is."
  (* 30 60 1000))

(defonce ^:private uses
  ;; [project session] -> {:last ms, when it was last used, :open n, the connections joined to it now}
  ;; Written only holding its own monitor, which `reap-idle!` holds from finding a preview unused until it
  ;; has ended it: a use comes before the stop, which it prevents, or after it, and finds none running.
  ;; Not `previews`' monitor, which a start holds for as long as it takes. Taken after that one, never before.
  (atom {}))

(defn- used!
  "Record a use of preview `k` at `now`."
  ([k] (used! k (System/currentTimeMillis)))
  ([k now] (locking uses (swap! uses assoc-in [k :last] now)) nil))

(def ^:private preview-memory
  "The cap of a preview's own container, in bytes: a dashboard's, which serves one person."
  (* 2 1024 1024 1024))

(def ^:private preview-env
  "Set in a preview's own process, to the names it is reached by. A preview is a dashboard, so without
   it the catalog it serves would forward to a preview of its own."
  "NIDO_PREVIEW")

(defn- port-owner [[project session]] (str "preview:" project "/" session))

(defn- free-port
  "A port for preview `k`, which platform-process picks in the clutch's band and holds in the port
   ledger for the preview until it stops, so nothing else is handed it between the pick and the
   bind."
  [k]
  (binding [proc/*port-owner* (port-owner k)]
    (proc/find-available-port (proc/deterministic-port (port-owner k) 20000 30000) 200)))

(defn- host-of
  "The host name the preview `running` ({:enclosure} or {:pid}) is reached at from this process."
  [{:keys [enclosure]}]
  (if enclosure (enclosure/reached-at enclosure) "127.0.0.1"))

(defn- listening? [{:keys [port] :as running}]
  (try (with-open [s (Socket.)]
         (.connect s (java.net.InetSocketAddress. ^String (host-of running) (int port)) 2000)
         true)
       (catch Exception _ false)))

(defn- in-tree
  "Where `entry`, a classpath entry, lies in the tree at `root`, relative to it (\"\" for the root
   itself); nil for one outside it. The two may spell the tree differently: a dashboard runs its
   release through a link (`core/dashboard`), so its own paths name the link, while a library's
   are resolved to the release itself."
  [root entry]
  (some (fn [spell]
          (let [root (spell root) entry (spell entry)]
            (when (fs/starts-with? entry root) (str (fs/relativize root entry)))))
        [(comp fs/normalize fs/absolutize) fs/canonicalize]))

(defn- classpath
  "The worktree's own `src` and `resources`, then every other entry of this process's classpath: one
   in the tree this process runs (`core/loaded-root`, a release's copy in a dashboard running
   one) — a library nido keeps beside its own code — as the worktree has it, and every dependency
   from outside it, jar or directory, as it is. The worktree shares those unless it changed
   `bb.edn`."
  [code-dir]
  (let [root (core/loaded-root)]
    (->> (str/split (or (cp/get-classpath) "") #":")
         (remove str/blank?)
         (map #(if-let [path (in-tree root %)] (str (fs/path code-dir path)) %))
         (concat [(str (fs/path code-dir "src")) (str (fs/path code-dir "resources"))])
         distinct
         (str/join ":"))))

(defn- code-dir
  "Where a session's code is read from: its worktree, which its own container runs out of."
  [project session]
  (str (:wt-path (lifecycle/session-coords session {:project (name project)}))))

(defn- pid-file [[project session]]
  (str (fs/path (core/nido-home) "previews" (str project "--" session ".edn"))))

(defn- wait-file
  "The file that is there while the preview of `k` waits to be admitted: beside its record, on the
   machine volume, so this process reads it whatever container it waits in."
  [k]
  (str/replace (pid-file k) #"\.edn$" ".wait"))

;; ── whether one may start at all ──────────────────────────────────────────────

(defn- held-file
  "The file that is there from a session's down or destroy until its next up, holding which."
  [k]
  (str/replace (pid-file k) #"\.edn$" ".down"))

(defn- held-by
  "The verb that ended session `k` and no up has followed, :down or :destroy, or nil."
  [k]
  (when (fs/exists? (held-file k))
    (if (= "destroy" (try (str/trim (slurp (held-file k))) (catch Exception _ nil))) :destroy :down)))

(defonce ^:private standing-locks (atom {}))

(def ^:private standing-wait-ms
  "How long a down waits for a start's container to be made: longer than a start waits for it."
  90000)

(defn- with-standing
  "`f` run while no other thread or container of the clutch reads or says whether previews of `k` may
   start. A start holds it until its container is made and recorded, so a down that has said so finds
   the record of every preview that started before it. Takes no other lock while it is held."
  [k f]
  (let [l ^java.util.concurrent.locks.ReentrantLock
        (get (swap! standing-locks update k #(or % (java.util.concurrent.locks.ReentrantLock.))) k)]
    (.lock l)
    (try (if (> (.getHoldCount l) 1)
           (f)
           (lock/with-lock* (str "preview-" (first k) "--" (second k)) (str "the preview of " (str/join "/" k))
             {:wait-ms standing-wait-ms :poll-ms 200} f))
         (finally (.unlock l)))))

(defn ^{:malli/schema [:=> [:cat :any :string [:enum :down :destroy]] :any]}
  hold!
  "Say that `session` ends by `verb`, :down or :destroy: no preview of it starts from here on, whoever
   asks, until `allow!`. It is said even where a start still holds the lock past its time, which
   throws: such a start may have to be ended again."
  [project session verb]
  (let [k [(name project) session]
        say! #(do (fs/create-dirs (fs/parent (held-file k))) (spit (held-file k) (name verb)))]
    (try (with-standing k say!) (catch Exception e (say!) (throw e)))
    nil))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  allow!
  "Say that previews of `session` may start again: an up of it, or its worktree gone, without which
   none starts anyway."
  [project session]
  (fs/delete-if-exists (held-file [(name project) session]))
  nil)

(defn ^{:malli/schema [:=> [:cat :any :string fn?] :any]}
  unless-destroyed
  "What `f`, a function of nothing that acts on `session`'s worktree, answers; nil, `f` not run, once
   the session's destroy has begun or its worktree is gone. A destroy waits for one that runs."
  [project session f]
  (let [k [(name project) session]]
    (with-standing k #(when-not (or (= :destroy (held-by k)) (not (fs/directory? (code-dir project session)))) (f)))))

(defn- ended-why
  "That session `k`, its code at `dir`, has ended, so no preview of it starts, which would outlive it:
   `:why`, and `:run`, the verb of nido's that changes that, where one does; or nil."
  [k dir]
  (when-let [why (cond (= :destroy (held-by k)) "is being destroyed"
                       (held-by k) "is down"
                       (not (fs/directory? dir)) "has no worktree")]
    (cond-> {:why (str "No preview starts: session " (str/join "/" k) " " why ".")}
      (= :down (held-by k)) (assoc :run (str "session:up :project " (first k) " " (second k))))))

(defn- handle ^java.lang.ProcessHandle [pid]
  (some-> pid long java.lang.ProcessHandle/of (.orElse nil)))

(defn- identity-of
  "What tells process `pid` of this host from any other that is given its pid: the host's name and
   when it started — in the kernel's ticks where there is a /proc, else on the clock; nil where it
   is gone."
  [pid]
  (when-let [h (handle pid)]
    (when-let [started (or (launch/start-ticks (long pid))
                           (some-> (.. h info startInstant (orElse nil)) .toEpochMilli))]
      {:host (:host (launch/launcher)) :started started})))

(defn- same-process?
  "Whether the process of the pid preview `running` names is still the one it was started as."
  [{:keys [pid started] :as running}]
  (boolean (and pid started (= (select-keys running [:host :started]) (identity-of pid)))))

(defn- recorded
  "What the record of `k` says its preview runs as, or nil: its Enclosure; or its pid, only while
   the process of that pid is the one recorded (`identity-of`) — a replaced container's pids start
   from 1 again, so another process may have it."
  [k]
  (let [m (try (edn/read-string (slurp (pid-file k))) (catch Exception _ nil))]
    (cond (not (map? m)) nil
          (or (:enclosure m) (same-process? m)) m)))

(defn- end-tree!
  "End process `pid` and every process below it, and wait up to 5 s for it to exit."
  [pid]
  (when-let [h (handle pid)]
    (doseq [^java.lang.ProcessHandle d (cons h (iterator-seq (.iterator (.descendants h))))]
      (.destroy d))
    (deref (.onExit h) 5000 nil)))

(defn- end!
  "End the preview `running`: its container, confirmed stopped and then removed, or its process and
   every one below it, never another given its pid since. What still starts its container (`:starter`)
   ends first; the core, asked for that container's end, ends one it makes late itself. Throws where
   a container could not be ended and removed, so none is forgotten."
  [{:keys [enclosure pid starter] :as running}]
  (if enclosure
    (do (when starter (end-tree! starter))
        (let [{:keys [ended why]} (enclosure/end! launch/call! enclosure)]
          (when-not ended (throw (ex-info (str "The preview's container could not be stopped: " why) {:enclosure enclosure}))))
        (let [{:keys [removed why]} (enclosure/remove! launch/call! enclosure)]
          (when-not removed (throw (ex-info (str "The preview's container could not be removed: " why) {:enclosure enclosure})))))
    (when (same-process? running) (end-tree! pid)))
  nil)

(defn- gone?
  "Whether the preview `running` has ended. A container nobody could be asked of has not."
  [{:keys [enclosure] :as running}]
  (if enclosure
    (let [s (enclosure/exit-status launch/call! enclosure)] (boolean (or (:gone s) (:exit s))))
    (not (same-process? running))))

(def ^:private late-ms
  "How long after a start was given up the runtime may still make its container."
  (* 5 60 1000))

(defn- may-come-late?
  "Whether the preview `r`, given up without the core having confirmed its end, may still get a
   container: the runtime holds none yet, and this process is not one that asks the core, which alone
   knows of a start under way. It protects only a record already marked given up: one whose start
   this process saw fail. A dashboard replaced while its start was under way marked nothing, and the
   next one forgets that record where no container of it runs yet."
  [{:keys [enclosure given-up]}]
  (boolean (and given-up (not (container/delegated?))
                (< (- (System/currentTimeMillis) given-up) late-ms)
                (:gone (enclosure/exit-status launch/call! enclosure)))))

(defn- stop-recorded!
  "Stop the preview a previous dashboard recorded for `k`, where the record still names it
   (`recorded`) and it is not the one held here, which `stop-running!` ends, and forget the record —
   but one that `may-come-late?`, which the dashboard's watch goes on ending."
  [k]
  (let [r (recorded k) ids (juxt :enclosure :pid) other? (and r (not= (ids r) (ids (get @previews k))))]
    (when-not (and other? (may-come-late? r))
      (when other? (end! r))
      (fs/delete-if-exists (pid-file k))))
  nil)

(defn- preview-enclosure
  "The Enclosure a preview is started in: in nido's runtime a Job's container of its own, capped,
   owned by the clutch's operator; on a host the operator's."
  []
  (let [op (launch/operator-enclosure)]
    (if (container/runtime?)
      (enclosure/make (:owner op) :job {:caps {:memory preview-memory}})
      op)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  waiting?
  "Whether `e`, thrown by a start here, says the preview waits for memory: it starts by itself once
   admitted, and nothing of it was ended."
  [e]
  (boolean (::waiting (ex-data e))))

(defn- exited-why
  "That the preview `running` exited while it started, with the end of what its start said (`:said`):
   the core's reason for making no container, or its own."
  [running]
  (str "The preview exited while starting"
       (when-let [t (some-> (:said running) (as-> f (try (slurp f) (catch Exception _ nil))) str/trim not-empty)]
         (str ": " (subs t (max 0 (- (count t) 600)))))))

(defn- await-up!
  "Wait until the preview `running` of `k` answers; throws where it has ended, has not answered
   within `start-timeout-ms` of its admission, or still waits for memory after `wait-told-ms`
   (`waiting?`)."
  [k running]
  (let [began (System/currentTimeMillis) wait (wait-file k)]
    (loop [admitted began]
      (let [now (System/currentTimeMillis) held? (fs/exists? wait)]
        (cond
          (listening? running) nil
          (gone? running)
          (throw (ex-info (exited-why running) (select-keys running [:port])))
          (and held? (> now (+ began wait-told-ms)))
          (throw (ex-info "The preview waits for memory, and starts by itself once other work has ended. Open it again then."
                          {::waiting true}))
          (> now (+ admitted start-timeout-ms))
          (throw (ex-info "The preview did not start in time" (select-keys running [:port])))
          :else (do (Thread/sleep 100) (recur (if held? now admitted))))))
    running))

(defn- await-made!
  "Wait until `starter`, the pid of what has the core make the container of the preview `running`,
   has ended; throws where it has not within `start-timeout-ms`."
  [running starter]
  (let [began (System/currentTimeMillis)]
    (while (some-> (handle starter) .isAlive)
      (when (> (System/currentTimeMillis) (+ began start-timeout-ms))
        (throw (ex-info "The preview did not start in time" (select-keys running [:port]))))
      (Thread/sleep 50))))

(defn- preview-host
  "The host name a browser opens the preview of `k` by, in nido's runtime."
  [[project session]]
  (str (csession/host-of (name project) session) ".preview.localhost"))

(defn- names-of
  "The host names the preview of `k` started in Enclosure `enc` is reached by: in a container of its
   own the one a browser opens (`url`) and its container's, by which the dashboard asks it; on a host
   the loopback's."
  [k enc]
  (if (= :job (:class enc)) [(preview-host k) (enclosure/reached-at (:id enc))] ["127.0.0.1"]))

(defn- launch!
  "Start the process of `start!`, holding `k`'s standing: refused where the session has ended.
   Answers it as recorded, its container made."
  [k dir port]
  (when-let [{:keys [why run]} (ended-why k dir)]
    (throw (ex-info (str why (when run (str " Bring it up first: nido " run))) {::ended true})))
  (let [enc (preview-enclosure)
        own? (= :job (:class enc))
        _   (fs/create-dirs (fs/parent (pid-file k)))
        _   (fs/delete-if-exists (wait-file k))
        sp  (launch/start-owned! enc
                                 (launch/argv-in dir (assoc (clutch/child-env) preview-env (str/join " " (names-of k enc))
                                                            "NIDO_UI_BIND" (if own? "0.0.0.0" "127.0.0.1")
                                                            "NIDO_ADMISSION_WAIT_FILE" (wait-file k))
                                                 (admission/wrap-command
                                                  :preview
                                                  ["bb" "--classpath" (classpath dir) "-e"
                                                   (str "(require 'tasks.nido-ui) (tasks.nido-ui/start \":port\" \"" port
                                                        "\" \":owner\" " (pr-str (pr-str (port-owner k))) ")")]
                                                  ;; it outlives whatever asked for it, so it is nested in no lease of that,
                                                  ;; and it ends when nobody uses it: no end to wait for
                                                  {:class :person :nest? false :endless? true}))
                                 {:in :kept :out :kept :err :kept} :enclosure)
        _   (when-not (:started sp)
              (throw (ex-info (str "The preview could not be started: " (:because sp)) {:dir dir :port port})))
        running (assoc (if own?
                         {:enclosure (:id enc) :port port}
                         (merge {:pid (:pid sp) :port port} (identity-of (:pid sp))))
                       :said (:start-log sp))]
    (swap! previews assoc k (cond-> running own? (assoc :starter (:pid sp))))
    (used! k)
    (spit (pid-file k) (pr-str (dissoc running :said)))
    (when own?
      (await-made! running (:pid sp))
      (swap! previews assoc k running))
    running))

(defn- start!
  "Start the preview of `k` from `dir` on `port`, admitted first as a :preview a person waits on,
   outliving this dashboard: the next one finds it by its record, written before it is waited for. In a container of its own it listens on its every
   address, reached by the clutch's network alone; on a host, on the loopback alone, whatever
   interface this dashboard does."
  [k dir port]
  (await-up! k (with-standing k #(launch! k dir port))))

(defn- stop-running! [k]
  (some-> (get @previews k) end!))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  previewing?
  "Whether this process is a preview: a dashboard serving a session's code, which drives no side
   chat and forwards to no preview of its own."
  []
  (boolean (System/getenv preview-env)))

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  own-names
  "The host names this process, a preview, was started to be reached by; none in any other."
  []
  (vec (remove str/blank? (str/split (or (System/getenv preview-env) "") #" "))))

(defn- release!
  "Give up preview `k`'s port: stop its process — the one cached here, which a start that threw
   after caching it has recorded nowhere else, and the one a previous dashboard recorded — and
   forget every copy of the port kept here, the cached entry and the recorded one, before the
   ledger lets it go, so no later start binds a port another owner may since have picked."
  [k]
  (stop-running! k)
  (stop-recorded! k)
  (swap! previews dissoc k)
  (swap! starts dissoc k)
  (locking uses (swap! uses update k dissoc :last))
  (fs/delete-if-exists (wait-file k))
  (proc/release-ports! (port-owner k)))

(defn- running
  "The preview of `k` that answers now, or nil: this dashboard's, or one a dashboard since replaced
   left in a container of its own."
  [k]
  (let [r (or (get @previews k) (let [m (recorded k)] (when (:enclosure m) m)))]
    (when (and r (listening? r)) r)))

(defn- given-up?
  "Whether the preview recorded for `k` is to be ended (`give-up!`), so none to use again."
  [k]
  (some? (:given-up (recorded k))))

(defn- give-up!
  "Mark in its record that preview `k`, which could not be ended, is to be: the watch tries again at each
   pass until it is (`reap-idle!`), and whoever wants a preview meanwhile has another started."
  [k]
  (when-let [r (or (get @previews k) (recorded k))]
    (spit (pid-file k) (pr-str (assoc (dissoc r :starter) :given-up (System/currentTimeMillis))))))

(defn- started!
  "What `start` answers, a preview of `k` it started, `starts` saying meanwhile and after how that start
   stands; one that throws leaves none running, so its
   port goes back to the ledger — but where it waits for memory, which starts by itself, and where its
   container could not be confirmed ended: its record then stays, marked given up, its port held,
   and the watch tries again (`reap-idle!`)."
  [k start]
  (swap! starts assoc k {})
  (try (let [r (start)] (swap! starts dissoc k) r)
       (catch Exception e
         (let [e (if (waiting? e)
                   e
                   (try (release! k)
                        e
                        (catch Exception why
                          (give-up! k)
                          (ex-info (str (ex-message e) ". " (ex-message why) " Nido goes on trying to end it.")
                                   (or (ex-data e) {}) e))))]
           (if (::ended (ex-data e))
             (swap! starts dissoc k)
             (swap! starts assoc k (if (waiting? e) {:waited true} {:why (or (ex-message e) (str e))})))
           (throw e)))))

(defn ^{:malli/schema [:=> [:cat :any :string]
                       [:map [:status [:enum :serving :starting :waiting :failed :ended :stopped]] [:why {:optional true} :string] [:run {:optional true} :string]]]}
  standing
  "How `session`'s preview stands now: it answers; its start is under way, or waits for memory; its last
   start failed, `:why`; none starts, since the session has ended, `:why`, with the verb that brings it
   up, `:run`, where one does; or none runs. One that was left waiting and then exited has failed. Starts none, and is no use of it."
  [project session]
  (let [k [(name project) session] start (get @starts k) r (get @previews k)]
    (cond
      (running k)                           {:status :serving}
      (:why start)                          {:status :failed :why (:why start)}
      (and (:waited start) (or (nil? r) (gone? r))) {:status :failed :why (exited-why r)}
      start                                 {:status (if (fs/exists? (wait-file k)) :waiting :starting)}
      :else (if-let [ended (ended-why k (code-dir project session))]
              (assoc ended :status :ended)
              {:status :stopped}))))

(defn- start-if-none!
  "The preview of `session` this dashboard runs, started where none answers — one that is still
   starting is waited for, and one a dashboard since replaced left, or one that is to be ended, is
   stopped, and started from the code as it is now."
  [project session]
  (let [k [(name project) session]]
    (locking previews
      (let [r (get @previews k)]
        (used! k)
        (cond
          (and r (listening? r) (not (given-up? k))) r
          (and r (not (gone? r)) (not (given-up? k))) (started! k #(await-up! k r))
          :else (started! k (fn []
                              (stop-running! k)
                              (stop-recorded! k)
                              (start! k (code-dir project session) (free-port k)))))))))

(def ^:private answer-limit
  "The most bytes of a preview's answer `forward!` holds, which it reads whole."
  (* 32 1024 1024))

(def ^:private forwarded-headers ["content-type" "accept" "datastar-request"])

(def ^:private guest-header
  "What `forward!` says of each request it passes on, and a request to the preview's own host name
   does not: that it is a guest frame's. Whoever sends it is answered less for it, never more."
  "x-nido-guest")

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  for-a-guest?
  "Whether request `req` reached this process, a preview, by a dashboard's `forward!`, and so is asked
   by the frame that shows it; one that came under the preview's own name is a person's, who has it
   open whole. Pure."
  [{:keys [headers]}]
  (= "1" (get headers guest-header)))

(defn ^{:malli/schema [:=> [:cat :any :string :map] [:maybe :map]]}
  forward!
  "Answer ring request `req` as `session`'s running preview answers it: its status, its content type
   and its whole body, with the URL asked as `:asked`; a redirect is not followed, and comes with its
   Location. nil in a preview's own process, where there is nothing further to forward to
   and the caller answers itself. Starts none: where none runs it is a 503 saying so, and one that
   does not answer is a 502 saying why — never the caller's own answer, which would show the
   dashboard's code as if it were the session's. Those two carry no `:asked`; `standing` says why. An
   answer of more than `answer-limit` bytes is given up, and is a 502 saying so."
  [project session {:keys [request-method uri query-string headers body]}]
  (when-not (previewing?)
    ;; the use first, so that the preview found running is not stopped as idle under it
    (if-let [{:keys [port] :as r} (do (used! [(name project) session]) (running [(name project) session]))]
      (let [asked (str "http://" (host-of r) ":" port uri (when query-string (str "?" query-string)))
            resp @(http/request {:method  request-method
                                 :url     asked
                                 :follow-redirects false
                                 :headers (assoc (select-keys headers forwarded-headers) guest-header "1")
                                 :body    (some-> body slurp)
                                 :as      :text
                                 :filter  (http/max-body-filter answer-limit)
                                 :timeout 15000})]
        (if-let [e (:error resp)]
          ;; what the filter refuses comes as http-kit's AbortException, a class babashka does not name
          (if (str/ends-with? (.getName (class e)) "AbortException")
            {:status 502 :asked asked :headers {"Content-Type" "text/plain; charset=utf-8"}
             :body (str "The preview answered more than " (quot answer-limit (* 1024 1024)) " MB, which nido does not pass on.")}
          {:status 502 :headers {"Content-Type" "text/plain; charset=utf-8"}
           :body (str "The preview did not answer: " (ex-message e))})
          {:status  (:status resp)
           :asked   asked
           :headers (cond-> {}
                      (get-in resp [:headers :location])
                      (assoc "Location" (get-in resp [:headers :location]))
                      (get-in resp [:headers :content-type])
                      (assoc "Content-Type" (get-in resp [:headers :content-type])))
           :body    (:body resp)}))
      {:status 503 :headers {"Content-Type" "text/plain; charset=utf-8"}
       :body "No preview of this session runs."})))

(defn ^{:malli/schema [:=> [:cat :any :string] :boolean]}
  ensure!
  "Start `session`'s preview where none answers, and answer whether it started one. False in a
   preview's own process. Throws when the preview will not start. For a request that carries the
   person's key: it runs the session's code."
  [project session]
  (if (or (previewing?) (let [k [(name project) session]] (and (running k) (not (given-up? k)))))
    false
    (do (start-if-none! project session) true)))

(defn- up?
  "Whether `session` is up, or going down: neither down nor a background up's placeholder."
  [project session]
  (let [opts {:project (name project)}]
    (boolean (and (lifecycle/runtime-of session opts)
                  (not= :booting (state/entry-phase (get (state/read-registry) (:wt-path (lifecycle/session-coords session opts)))))))))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  refresh!
  "Restart `session`'s preview on the port platform-process picks for it — the one it held, while
   that is still free — returning once the new process answers, so it reads the worktree as it is.
   Throws when the new process does not start, leaving none running but one that could not be ended,
   which the watch goes on ending. Starts nothing for a session
   that has ended, and says nothing of one that is down or still coming up again: what its last turn
   left is on nobody's screen. One that is up all the same throws why: a down or destroy cut short,
   and also one still under way, which ends the chat's turn before the session reads as down."
  [project session]
  (let [k [(name project) session]]
    (locking previews
      (let [dir (code-dir project session)]
        (try (started! k (fn []
                           (stop-running! k)
                           (stop-recorded! k)
                           (start! k dir (free-port k))))
             (catch clojure.lang.ExceptionInfo e (when-not (and (::ended (ex-data e)) (not (up? project session)))
                                                         (throw e))))
        nil))))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :string]]}
  url
  "The URL the person's browser reaches `session`'s preview on, for a page opened whole in a tab of
   its own — its every request then the preview's — starting the preview when it is not running: in
   nido's runtime `<s>.<p>.preview.localhost` on the dashboard's published port (NIDO_PORT), which
   joins it to the preview (`running-at`); elsewhere the preview's own loopback port. nil in a
   preview's own process. Throws when the preview will not start. For a request that carries the
   person's key: it runs the session's code."
  [project session]
  (when-not (previewing?)
    (let [{:keys [port]} (start-if-none! project session)]
      (if (container/runtime?)
        (str "http://" (preview-host [project session])
             (some->> (not-empty (System/getenv "NIDO_PORT")) (str ":")))
        (str "http://127.0.0.1:" port)))))

(defn- keys-known
  "Every [project session] this dashboard runs a preview of, or finds one recorded for."
  []
  (distinct
   (concat (keys @previews)
           (for [f (let [d (fs/path (core/nido-home) "previews")] (when (fs/directory? d) (fs/list-dir d)))
                 :let [[_ p s] (re-matches #"(.+?)--(.+)\.edn" (str (fs/file-name f)))]
                 :when s]
             [p s]))))

(defn- known-as
  "The [project session] of the preview a host name's `part` and `project` name, in any case."
  [part project]
  (filter (fn [[p s]] (and (= (str/lower-case p) (str/lower-case project))
                           (= (csession/session-part s) (str/lower-case part))))
          (keys-known)))

(defn ^{:malli/schema [:=> [:cat :string :string fn?] :any]}
  joined!
  "What `f`, a function of nothing, answers: a connection joined to the preview `running-at` finds
   for `part` and `project`, which keeps it in use until `f` returns. `f` is what asks where it runs:
   from then on no idle preview is stopped, and one being stopped is waited for."
  [part project f]
  (let [count! (fn [d ks]
                 (locking uses
                   (doseq [k ks]
                     (swap! uses update k #(-> % (update :open (fnil + 0) d) (assoc :last (System/currentTimeMillis)))))))
        ks     (vec (known-as part project))]
    (count! 1 ks)
    (try (f) (finally (count! -1 ks)))))

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe [:map [:host :string] [:port :int]]]]}
  running-at
  "Where the preview of the session whose container name part is `part`
   (`nido.session.container/session-part`) in `project`, both in any case, is reached from this
   process; nil where none answers, as in a preview's own process. Starts none."
  [part project]
  (when-not (previewing?)
    (some (fn [k] (when-let [r (running k)] {:host (host-of r) :port (:port r)}))
          (known-as part project))))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  stop!
  "Stop `session`'s preview — the process this dashboard started, or one another process of the
   clutch recorded — and give its port back to the ledger, so none serves it until the next
   `url`, `ensure!` or `refresh!` starts one on a port picked then. Throws where it could not be
   ended, which the watch then tries again (`give-up!`)."
  [project session]
  (let [k [(name project) session]]
    (locking previews
      (try (release! k) (catch Exception e (give-up! k) (throw e)))
      nil)))

(defn- over?
  "Whether the preview of `k` is to end whoever uses it: its start was given up or a stop of it failed,
   or its session has ended since."
  [[project session :as k]]
  (boolean (or (given-up? k) (held-by k)
               (try (not (fs/directory? (code-dir project session))) (catch Exception _ false)))))

(defn- settle-waited!
  "Say how a start of `k` left waiting for memory went, as `now` finds it: it came up, or was admitted
   more than `start-timeout-ms` ago and does not answer, which ends it as any start that fails."
  [k now]
  (locking previews
    (let [{:keys [waited admitted]} (get @starts k)]
      (when (and waited (not (fs/exists? (wait-file k))))
        (cond
          (running k)                              (swap! starts dissoc k)
          (some-> (get @previews k) gone?)         nil
          (nil? admitted)                          (swap! starts assoc-in [k :admitted] now)
          (< start-timeout-ms (- now admitted))
          (started! k #(throw (ex-info "The preview did not start in time" {}))))))))

(defn- unused?
  "Whether nobody has used preview `k` for `idle-ms` at `now` and no connection is joined to it."
  [k now]
  (let [{:keys [last open]} (get @uses k)]
    (and last (not (pos? (or open 0))) (<= idle-ms (- now last)))))

(defn- reap-idle!
  "Stop every preview nobody has used for `idle-ms` at `now` and no connection is joined to, and,
   used or not, every one that could not be ended before or whose session has ended (`over?`). One this
   process has not seen used — a dashboard since replaced started it — counts from now. One that
   could not be ended keeps its record for the next pass and holds up no other; why its start failed
   is kept once it is ended."
  [now]
  (doseq [[project session :as k] (keys-known)]
    (try
      (settle-waited! k now)
      (let [{:keys [last]} (get @uses k)]
        (cond
          (over? k) (locking previews
                      (when (over? k)
                        (let [start (get @starts k)]
                          (stop! project session)
                          (when (and (:why start) (not (ended-why k (code-dir project session))))
                            (swap! starts assoc k start)))))
          (nil? last) (used! k now)
          (unused? k now)
          (locking previews
            (locking uses
              ;; a use since the reading above keeps it, a connection joined since among them
              (when (unused? k now) (stop! project session))))))
      (catch Exception e
        (binding [*out* *err*] (println (str "preview " (str/join "/" k) ": " (ex-message e))))))))

(defonce ^:private reaper
  (delay (doto (Thread. #(loop []
                           (Thread/sleep 60000)
                           (try (reap-idle! (System/currentTimeMillis)) (catch Throwable _ nil))
                           (recur))
                        "preview-reaper")
           (.setDaemon true)
           (.start))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  watch!
  "Have this process, a clutch's dashboard, end the previews nobody uses (`idle-ms`), those a
   dashboard it replaced left included. Not in a preview's own process."
  []
  (when-not (previewing?) @reaper)
  nil)
