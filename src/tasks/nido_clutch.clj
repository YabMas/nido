(ns tasks.nido-clutch
  "`bb nido:clutch:*` — the machine's clutches: listing them, making the mothership, splitting a
   project group out of a clutch into a new one, and phoning home.

     bb nido:clutch:list
     bb nido:clutch:adopt [:band [lo hi]]
     bb nido:clutch:split :name <clutch> :projects [<p> …] [:band [lo hi]]
     bb nido:clutch:export :to <dir> [:user-home <dir>] [:source-machine <dir>]
     bb nido:clutch:import — a step of bb nido:runtime:import, which alone runs it
     bb nido:clutch:moved-away :name <clutch> [:host <ssh host> :home <its home there>]
     bb nido:phonehome :kind defect :body <text> [:asked <the person's words>]

   A COMPOSITION ROOT. What adopt and split change that another module keeps, they change through
   that module: the list of clutches through platform-clutch's register!, credentials through
   platform-secrets, registry entries through platform-project,
   session registry entries, breakers and casualties through their own operations, runtime
   checkouts through session-checkout's remove!, and the images the moved chats name through
   core-images' put!. What belongs to the clutch they create is added by a child
   whose NIDO_HOME is that clutch's home; between homes these verbs themselves only move whole
   files and directories."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.pprint]
   [clojure.string :as str]
   [clojure.walk]
   [nido.boot.intake :as intake]
   [nido.core.api :as api]
   [nido.core.client :as client]
   [nido.core.images :as images]
   [nido.core.release :as release]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.control :as control]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.lane.restore :as restore]
   [nido.coordinator.source.start-failures :as sf]
   [nido.metrology.store :as metrology]
   [nido.platform.clutch :as clutch]
   [nido.ui.side-chat :as side-chat]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.platform.phonehome :as phonehome]
   [nido.platform.presence :as presence]
   [nido.platform.process :as process]
   [nido.platform.project :as project]
   [nido.platform.secrets :as secrets]
   [nido.platform.task-args :as task-args]
   [nido.review.tree :as review-tree]
   [nido.session.casualties :as casualties]
   [nido.session.failure :as failure]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as sstate]))

;; ── seams: what touches the machine, redefined by tests ─────────────────────

(def ^:private probe-ms 30000)
(def ^:private vcs-read-ms 120000)
(def ^:private vcs-write-ms 600000)
(def ^:private verb-ms
  "How long a synchronous bb or clojure child this namespace runs may take."
  1800000)
(def ^:private copy-ms
  "How long a copy or size of a whole home may take."
  14400000)

(defn- machine
  "The machine directory this process's clutch list lives in."
  []
  (str (fs/parent (clutch/clutches-file))))

(defn- exit! [code] (System/exit code))

(def ^:private roles [:core :intake :dashboard])

(defn- dashboard-port
  "The port the current clutch's dashboard binds: its band's first, 8800 in the legacy home."
  []
  (let [[tag c] (clutch/current)] (if (= :clutch tag) (first (:band c)) 8800)))

(def ^:private heartbeat-fresh-ms
  "How recent an intake host's heartbeat reads as one that still runs where its process cannot be
   seen: a pass writes one every few seconds."
  (* 2 60 1000))

(defn- heartbeat-ms
  "When the intake host of the current clutch last wrote its heartbeat, in epoch ms, or nil."
  []
  (try (some-> (edn/read-string (slurp (cstate/status-path))) :heartbeat-at str
               java.time.Instant/parse .toEpochMilli)
       (catch Exception _ nil)))

(defn- fresh-heartbeat?
  "Whether the intake host of the current clutch wrote its heartbeat within `heartbeat-fresh-ms`:
   how an export run in nido's runtime image, with an old machine's home bound in, sees an intake
   whose process runs outside the container."
  []
  (let [at (heartbeat-ms)]
    (boolean (and at (< (- (System/currentTimeMillis) at) heartbeat-fresh-ms)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :int] [:maybe :int] :int] :int]}
  heartbeat-wait-ms
  "How long an export of a host's retired home waits before its intake's heartbeat, written at
   `heartbeat` (epoch ms, or nil), reads stale at `now`: 0 where there is none, it is stale
   already, or it was written after the retire recorded at `retired` (epoch ms, or nil: no retire) —
   a heartbeat newer than the retire is an intake that still runs, which the export refuses rather
   than waits out. Pure."
  [heartbeat retired now]
  (if (and heartbeat retired (<= heartbeat (+ retired 1000)))
    (max 0 (- (+ heartbeat heartbeat-fresh-ms 1000) now))
    0))

(defn- services-running
  "The roles of the current clutch's services that run, read from what runs: a core answering on
   the clutch's socket, an intake host whose heartbeat names a live process or is fresh, and a
   dashboard answering on the clutch's dashboard port (`dashboard-port`).
   Run in a container with a host's home bound in it sees the heartbeat alone: a host's socket does
   not answer through a bind and its ports are not the container's."
  []
  (let [answers? #(and (fs/exists? %) (try (api/disconnect (api/connect %)) true (catch Exception _ false)))
        port (dashboard-port)
        live {:core      #(answers? (client/socket))
              :intake    #(or (some? (control/coordinator-pid)) (fresh-heartbeat?))
              :dashboard #(process/tcp-open? port)}]
    (filterv #((live %)) roles)))

(defn- run-child!
  "Run `form` (a string of Clojure) in a bb child acting for clutch `c` ({:home :machine}), with
   `in` on its stdin, from nido's checkout. Throws when it fails."
  [c form in]
  (let [root (core/nido-source-dir)
        r    (launch/sh! {:timeout-ms verb-ms :dir root :in (or in "")
                          :env (clutch/child-env c)}
                         "bb" "--config" (str (fs/path root "bb.edn")) "-e" form)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "the child acting for " (:home c) " failed: " (str/trim (str (:err r) (:out r))))
                      {:refused :child-failed})))
    (:out r)))

(declare refuse!)

(defn- set-up!
  "A setup verb's act before its first bounded call, once it has read what it is refused on: where
   the store under `home` — the existing home the verb's calls are confirmed against — records no
   operator yet, open it and record its operator (`release/set-up!`), so those calls run in that
   operator's Enclosure with it durable. The setup acts for `c`, whose home that is, as `clutch/child-env`
   takes it: this process may act for no clutch, a new one's home being none it was started for. Refuses,
   saying why, when the setup fails."
  [home c]
  (try (release/set-up! home (str (core/nido-source-dir)) (clutch/child-env c))
       (catch clojure.lang.ExceptionInfo e (refuse! (ex-message e)))))

(defn- runtime-up!
  "Say how clutch `c`'s services come up: as containers on nido's runtime, which this verb does not
   start. Run by `bb nido:runtime:import` (in nido's runtime), which brings them up next; else by
   the person — `bb nido:runtime:up`, in the runtime image."
  [c]
  (if (= "1" (System/getenv "NIDO_RUNTIME"))
    (println "  its services: brought up next by nido:runtime:import")
    (println (str "  its services: bb nido:runtime:up :clutch " (:name c)
                  " :user $(id -u):$(id -g) :port " (first (:band c)) " "
                  @(requiring-resolve 'nido.platform.runtime/zone-arg)
                  " — in the runtime image, with the runtime's own socket"))))

(def ^:private image-roots
  "The image stores a home keeps by digest, relative to it: the core's, the side chat's and the QA
   walks' screenshots — each nido-core-images' `put!` and `fetch` keep and read."
  ["core/images" "chats/images" "qa/screenshots"])

(defn- images-named
  "Each image `home` keeps by one of `digests`, by the root it is kept under: {root [image …]}."
  [home digests]
  (into {} (for [root image-roots
                 :let [imgs (vec (keep #(images/fetch (str home "/" root) %) digests))]
                 :when (seq imgs)]
             [root imgs])))

(defn- moved-side-chats
  "The side chat directories `home` keeps for `projects`: each chat whose anchor, as the side chat
   reads it now, names one of them."
  [home projects]
  (let [ps (set projects) root (fs/path home "side-chats")]
    (when (fs/directory? root)
      (for [d (fs/list-dir root)
            :let [log (fs/path d "anchor.log")]
            :when (and (fs/exists? log) (contains? ps (side-chat/kept-for (slurp (str log)))))]
        d))))

(defn- chat-digests
  "Every digest-shaped string in the chat files `home` keeps for `projects`, and in the side chats
   kept for them, whose state records the images a person attached — what the images a chat names
   are named by. A moved side chat whose state records none may predate the record: what it was
   sent is kept only in its agent's transcript, outside the home, so every image the side chat
   store keeps is carried for it rather than any it names lost."
  [home projects]
  (let [chats (moved-side-chats home projects)
        unrecorded? (some #(not (contains? (try (edn/read-string (slurp (str (fs/path % "state.edn"))))
                                                (catch Exception _ nil))
                                           :images))
                          chats)
        store (fs/path home "chats" "images")]
    (into (if (and unrecorded? (fs/directory? store))
            (into #{} (keep #(re-find #"[0-9a-f]{64}" (str (fs/file-name %)))) (fs/glob store "**"))
            #{})
          (for [d (concat (for [p projects] (fs/path home "chats" p)) chats)
                :when (fs/directory? d)
                f (fs/glob d "**") :when (fs/regular-file? f)
                dg (re-seq #"[0-9a-f]{64}" (try (slurp (str f)) (catch Exception _ "")))]
            dg))))

(defn- store-recorder
  "The recorder port a verb binds while the core of `home` is stopped, so no core client answers:
   its clutch's operator Owner confirmed durable by the record the core writes once the store under
   `home` holds it (`release/operator-of`), read in this process, so no process is started to learn
   it — and no other Owner; it commits no Attempt and records nothing [owned-before-it-exists]."
  [home]
  {:attempt (fn [_] {:recorded :refused :reason :not-a-job-attempt})
   :owner   (fn [{:keys [kind id]}]
              (let [op (release/operator-of home)]
                (cond
                  (not (and (= :operator kind) (= id (client/operator-key))))
                  {:recorded :refused :reason :not-an-owned-process}
                  (and op (= id (:id op))) {:recorded :committed :position 0 :committed-at (:at op)}
                  :else {:recorded :refused :reason :owner-not-held})))})

(defn- with-store-served
  "Call `f` while a JVM serves reads of the core store under `home` on that home's read socket
   (`client/read-socket`), read-only, so this process's client reads the clutch's durable records as
   its core would answer them; the server is stopped on every exit. Only while no core of that
   home runs — split refuses otherwise — so the reader's start is confirmed against that store
   (`store-recorder`), never a core client. With no store under `home`, `f` is called with none served,
   and answers nil — a home whose core never ran has no records to read."
  [home f]
  (let [db (str home "/core/core.db")]
    (if-not (or (fs/exists? db) (fs/exists? (str home "/core/murmur.db")))
      nil
      (let [sock (client/read-socket)
            form (pr-str `(do (require 'nido.core.api 'nido.core.feed 'nido.core.store)
                              (let [~'s ((resolve 'nido.core.store/open-reader) ~db)]
                                ((resolve 'nido.core.api/serve!)
                                 {:socket ~sock
                                  :position #((resolve 'nido.core.store/position) ~'s)
                                  :open-session #((resolve 'nido.core.feed/session)
                                                  ((resolve 'nido.core.feed/create)) ~'s)}))
                              @(promise)))
            ;; an owned process in the clutch's operator Enclosure, ended with this one — its
            ;; Owner confirmed by the store itself, since no core of `home` runs to answer
            sp   (binding [launch/*recorder* (store-recorder home)]
                   (launch/start-owned! (launch/operator-enclosure)
                                        (launch/argv-in (str (core/nido-source-dir)) nil
                                                        ["clojure" "-M" "-e" form])
                                        {:in :kept :out :kept :err :pipe} :caller))
            _    (when-not (:started sp)
                   (throw (ex-info (str "the store reader for " home " could not be started: " (:because sp))
                                   {:refused :store-read-failed})))
            h    (.orElse (java.lang.ProcessHandle/of (:pid sp)) nil)
            err  (future (slurp (:err sp)))]
        (try
          (loop [waited 0]
            (cond
              (not (and h (.isAlive ^java.lang.ProcessHandle h)))
              (throw (ex-info (str "the store reader for " home " exited: " (str/trim (str (deref err 5000 ""))))
                              {:refused :store-read-failed}))
              (and (fs/exists? sock)
                   (try (api/disconnect (api/connect sock)) true (catch Exception _ false)))
              nil
              (< waited 180000) (do (Thread/sleep 250) (recur (+ waited 250)))
              :else (throw (ex-info (str "the store reader for " home " did not serve in 3m")
                                    {:refused :store-read-failed}))))
          (f)
          (finally
            (when h
              (doseq [^java.lang.ProcessHandle d (cons h (iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle h))))]
                (.destroy d))
              (deref (.onExit ^java.lang.ProcessHandle h) 10000 nil))
            (fs/delete-if-exists sock)))))))

;; ── reading a home ───────────────────────────────────────────────────────────

(defn- with-store-read
  "Call `f` while the core store under `home` answers this process's client: its own core
   where one serves on the read socket, else a read-only JVM of `with-store-served`."
  [home f]
  (let [sock (client/read-socket)]
    (if (and (fs/exists? sock) (try (api/disconnect (api/connect sock)) true (catch Exception _ false)))
      (f)
      (with-store-served home f))))

(defn- legacy-first-turns
  "The first turns still waiting in the open workstreams and runs of `projects` in the store this
   process's client reads, whose spec a release before specs kept their paths beside the text made:
   no `:paths`, and the text naming `home` — a run's briefing, a payload's path. The text is kept as
   written wherever it is carried, and nothing can render it again, so a turn carried into another
   home before it starts would act on this one's files. Answers \"<key> <unit>\" for each; throws
   when the store cannot be read."
  [home projects]
  (let [homes (distinct [(str home) (str (fs/canonicalize home))])]
    (vec (for [p projects
               k [(str p) (str "work:" p)]
               :let [r (client/project-states k {:open? true})
                     _ (when (client/unavailable? r)
                         (throw (ex-info (str "reading " k " from " home "'s store failed")
                                         {:refused :store-read-failed})))]
               [ws state] (:states r)
               u (vals (:units state))
               :let [{:keys [paths instructions]} (get-in u [:first-job :spec])]
               :when (and (= :open (:status u)) (string? instructions) (empty? paths)
                          (not-any? #(= (:id u) (:unit %)) (vals (:jobs state)))
                          (some #(str/includes? instructions %) homes))]
           (str ws " " (:id u))))))

(defn- legacy-refusal
  "Why `legacy-first-turns` refuses carrying `home`'s store for `projects` into another home, or nil."
  [turns]
  (when (seq turns)
    (str "turns queued before specs kept their paths still wait, naming this home's files in their text: "
         (str/join ", " turns) " — let them run, or close their workstreams, first")))

(defn- owner-of
  "The registered project (of `known`, every project the clutch registers) whose key `name` is:
   the project itself, or `<project><sep><rest>`; nil when it names none. A runtime's or a
   session's key (`--`) is its project's by the text before its first `--`, which no project's
   name holds (platform-project refuses one), so it names one project at most; a run directory's
   (`-`), whose project names may hold `-`, by the longest project it starts with."
  [known sep name]
  (if (= "--" sep)
    (let [p (first (str/split name #"--" 2))] (some #{p} known))
    (->> known
         (filter #(or (= name %) (str/starts-with? name (str % sep))))
         (sort-by count >)
         first)))

(defn- of-project?
  "Whether `name`, a session's or a runtime's key (`<project>--<key>`), or a project's own name, is
   one of `projects`' — its owner among `known`, the projects the clutch registers."
  [known projects name]
  (contains? (set projects) (owner-of known "--" name)))

(defn- instance-dirs
  "The runtime directories under `home`'s state/ of `projects`, every project when nil: each a
   directory keyed `<project>--<key>` for a project of `known`. The files beside them are other
   modules' — session-state's registry, the port ledger, start-failures' kept records — and so is a
   directory keyed for no project (the bench's), so none is ever one project's."
  [home known projects]
  (let [root (fs/path home "state")]
    (vec (for [d (when (fs/directory? root) (fs/list-dir root))
               :let [inst (str (fs/file-name d)) owner (owner-of known "--" inst)]
               :when (and (fs/directory? d) owner (not= inst owner)
                          (or (nil? projects) (contains? (set projects) owner)))]
           d))))

(def ^:private entry-times
  "The keys a record says under when it was written, or its process started."
  [:process-started :started-ms :started-at :created-at :at])

(defn- instant-ms
  "Epoch milliseconds of a record's time `v` — written so, or as an ISO instant — else nil."
  [v]
  (cond (and (int? v) (> v 1000000000000)) v
        (string? v) (try (.toEpochMilli (java.time.Instant/parse v)) (catch Exception _ nil))))

(defn- pid-entries
  "Every pid the EDN record `v` holds — each value under a key named `pid` or `…-pid`, wherever it is
   nested — as {:pid} with what the maps around it say of the process, the nearest first: :at when
   the entry was written or its process started (`entry-times`), :dirs the directories it names (under
   a key `…dir`, or as the key the entry is kept under), and its :instance-id and :project-name."
  [v]
  (letfn [(about [ctx m]
            (cond-> (merge ctx (select-keys m [:instance-id :project-name]))
              (some instant-ms (map m entry-times)) (assoc :at (some instant-ms (map m entry-times)))
              true (update :dirs into (for [[k x] m :when (and (keyword? k) (str/ends-with? (name k) "dir")
                                                               (string? x) (str/starts-with? x "/"))]
                                        x))))
          (walk [ctx x]
            (cond
              (map? x) (let [ctx (about ctx x)]
                         (mapcat (fn [[k v]]
                                   (if (and (keyword? k) (int? v) (or (= "pid" (name k)) (str/ends-with? (name k) "-pid")))
                                     [(assoc ctx :pid v)]
                                     (walk (cond-> ctx (and (string? k) (str/starts-with? k "/")) (update :dirs conj k)) v)))
                                 x))
              (coll? x) (mapcat #(walk ctx %) x)))]
    (vec (walk {:dirs #{}} v))))

(defn- recorded-pids
  "The pids file `f` records, whatever its format, each as `pid-entries` answers it: a pid file
   (`*.pid`, a turn's `pid`) holds one alone, so when the file was written is its entry's :at; any other record — an `.edn` or
   `.lock` file small enough to be one, read as EDN — holds one wherever `pid-entries` finds it: a
   preview's {:pid :port}, a lock's owner, a boot placeholder's :boot-pid, a runtime's service
   states. No other file is read: a home holds hundreds of thousands (a cluster's data, blobs, logs,
   transcripts), none a record."
  [f]
  (let [n (str (fs/file-name f))]
    (if (or (= "pid" n) (str/ends-with? n ".pid"))
      (for [pid [(some-> (try (slurp (str f)) (catch Exception _ nil)) str/trim str/split-lines first parse-long)] :when pid]
        {:pid pid :dirs #{} :at (.toMillis (fs/last-modified-time f))})
      (when (and (re-find #"\.(edn|lock)$" n) (< (fs/size f) 65536))
        (pid-entries (try (edn/read-string (slurp (str f))) (catch Exception _ nil)))))))

(defn- own-processes
  "The pids of every process of this user's on this machine — every one, where the user is root — from one
   listing: what a clutch started runs as its person. Refused where the host did not list them, this
   process itself among them: that nothing runs is then not known."
  []
  (let [{:keys [exit out err]} (launch/sh! {:timeout-ms 60000} "ps" "-axo" "pid=,uid=")
        uids (into {} (keep #(when-let [[_ pid uid] (re-matches #"\s*(\d+)\s+(\d+)\s*" %)] [(parse-long pid) uid]))
                   (str/split-lines (str out)))
        me   (get uids (.pid (java.lang.ProcessHandle/current)))]
    (when-not (and (= 0 exit) me)
      (throw (ex-info (str "this host's processes could not be listed (ps exited " exit
                           (when-not (str/blank? err) (str ": " (str/trim err)))
                           "), so whether one a record names still runs is not known")
                      {:refused :ps})))
    (into #{} (keep (fn [[pid uid]] (when (or (= "0" me) (= me uid)) pid))) uids)))

(defn- held-against
  "Entry `e`, whose file was last written at :written and whose pid the host listed a process under, or nil
   where that process has ended since: :younger? where it started after that write, and so cannot be the
   one recorded. Of an entry that does not say when it was written, that write is then the latest it can
   have been, its :at."
  [{:keys [written] :as e}]
  (when-let [h (.orElse (java.lang.ProcessHandle/of (:pid e)) nil)]
    (let [started (some-> h .info .startInstant (.orElse nil))
          e       (dissoc e :written)]
      (when (.isAlive h)
        (if (and started (> (.toEpochMilli ^java.time.Instant started) (+ 2000 written)))
          (merge {:at written} e {:younger? true})
          e)))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :any]] [:vector :map]]}
  recorded-processes
  "Every pid recorded under `paths` (of home `home`) that a process holds now, as {:dir :file :pid},
   :dir and :file relative to `home`, with what its entry says of it (`pid-entries`' :at, :dirs,
   :instance-id, :project-name): each pid a file records, whatever its format (`recorded-pids`),
   :younger? where its process started after the file was written (`held-against`). One that did not is not
   shown to be the one recorded — a file of many entries is written again for any of them — so what
   ends a process on its word asks more (`tasks.nido-retire/standing-of`). Each path is
   walked to the depth a turn's pid lies at under core/turns/, without following links (a session
   home's `worktree` link leads out of the home), and not into a repository's working copy (one
   holding `.jj` or `.git`), where nido keeps no record. The records are read first and then held against
   one listing of the host's processes (`own-processes`, refused where it gives none), so a record is
   never read of a process the listing is too old to hold."
  [home paths]
  (let [found (atom [])
        rel   #(str (fs/relativize home %))]
    (doseq [p paths :when (fs/exists? p)]
      (fs/walk-file-tree p {:max-depth 6
                            :pre-visit-dir (fn [d _]
                                             (cond
                                               (or (fs/exists? (fs/path d ".jj")) (fs/exists? (fs/path d ".git")))
                                               :skip-subtree
                                               :else :continue))
                            ;; a link is never a record — a session home's `.claude/` mirror holds
                            ;; links whose target may be gone, which a size read would throw on
                            :visit-file (fn [f _]
                                          (when (fs/regular-file? f {:nofollow-links true})
                                            (when-let [es (seq (recorded-pids f))]
                                              (let [written (.toMillis (fs/last-modified-time f))]
                                                (swap! found into (map #(assoc % :written written :dir (rel (fs/parent f)) :file (rel f)))
                                                       (distinct es)))))
                                          :continue)
                            :visit-file-failed (fn [_ _] :continue)}))
    (if (empty? @found)
      []
      (let [own (own-processes)]
        (into [] (comp (filter (comp own :pid)) (keep held-against) (distinct)) @found)))))

(defn- running-in
  "What runs out of `paths` under `home`, each named by its directory relative to `home`: every
   directory holding a record of a process that still runs — any file recording a pid, whatever
   its format (`recorded-pids`), whose process is no younger than the record: a pid the host gave out
   again is no reason to refuse. Read from the processes alone — never
   from the session registry, a project's key or the projects registered, which a failed start, an
   unregistered project or a stale record leaves saying nothing of a process still running out of
   the files. Each path is walked to the depth a turn's pid lies at under core/turns/, without
   following links (a session home's `worktree` link leads out of the home), and not into a
   repository's working copy (one holding `.jj` or `.git`), which split and adopt remove rather than
   move and nido keeps no record in."
  [home paths]
  (vec (distinct (map :dir (remove :younger? (recorded-processes home paths))))))

(defn- running-sessions
  "The session registry entries of sessions up or booting, for `projects` (every project when nil):
   up as session-state's session-live? reads it — a lite session of this boot included, which runs
   no process — or a boot placeholder, whose services a boot may still be starting. What runs out
   of the home's files is `running-in`'s."
  [projects]
  (vec (for [[k e] (sstate/read-registry)
             :when (or (nil? projects) (contains? projects (str (:project-name e))))
             :when (or (sstate/session-live? e) (= :booting (sstate/entry-phase e)))]
         (str k))))

(defn- slack-app-key
  "The source a clutch's Slack app is known by: a fingerprint of its app-level token, which is
   never written itself."
  []
  (when-let [t (secrets/read-secret "nido-slack-app")]
    (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str t) "UTF-8"))]
      {:slack-app (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 16)})))

(defn- sources-and-secrets
  "The Slack sources intake would start for `projects` in a home of their own, and the credential services the sources it would start read: every source
   boot-intake's sources-for answers, and Notion's for a project that declares Notion views
   (`notion-views.edn`), which it reads on demand. Every declared trigger counts as enabled — what
   a split hands over — unless `enabled-only?`, which answers only the sources those projects
   would start today."
  ([projects] (sources-and-secrets projects false))
  ([projects enabled-only?]
   (reduce (fn [acc {:keys [type channel]}]
             (case type
               :slack-channel (-> acc (update :sources conj {:slack-channel (str channel)})
                                  (update :secrets conj "nido-slack"))
               :slack-events  (-> acc (update :sources into (some-> (slack-app-key) vector))
                                  (update :secrets into ["nido-slack" "nido-slack-app"]))
               :notion-view   (update acc :secrets conj "nido-notion")
               :notion-pages  (update acc :secrets conj "nido-notion")
               acc))
           {:sources #{}
            :secrets (if (some #(fs/exists? (core/project-file % "notion-views.edn")) projects)
                       #{"nido-notion"}
                       #{})}
           (intake/sources-for (mapv keyword projects) enabled-only?))))

(defn- refuse! [why] (throw (ex-info why {:refused :clutch})))

(defn- shared-sources-refusal
  "Why a split of `moved` must not run, or nil: a project it leaves behind (`kept`) would start a
   Slack source the moved projects would, which the split would hand to the new clutch and so
   silence for that project. A trigger the kept project has switched off starts nothing, so it
   shares nothing; every source the moved projects declare is handed over, switched off or not.
   Names each shared source's projects and the two ways out."
  [moved kept]
  (let [handed (:sources (sources-and-secrets moved))
        shared (for [p kept
                     :let [s (filter handed (:sources (sources-and-secrets [p] true)))]
                     :when (seq s)]
                 [p s])]
    (when (seq shared)
      (str "a Slack source the moved projects use is used by "
           (str/join ", " (map (fn [[p s]] (str p " (" (str/join ", " (map pr-str s)) ")")) shared))
           ", which the split would leave behind without it — add "
           (str/join ", " (map first shared))
           " to :projects, or disable their trigger on that source, and split again"))))

(defn- canonical [path] (str (fs/canonicalize path)))

(defn- canonical-or-self [path] (try (canonical path) (catch Exception _ (str path))))

(declare prune-worktrees!)

(defn- remove-checkout!
  "Remove runtime `inst`'s checkout under `home` (state/<inst>/checkout), a checkout a host session
   left: forget every jj workspace project repository `from` records at it, abandoning its
   working-copy commit, prune git's record where the repository is colocated, and delete the
   directory. Refuses when the repository's record could not be forgotten: the checkout must go
   with it. With no `from`, the directory alone is deleted."
  [home inst from]
  (let [dir (str (fs/path home "state" inst "checkout"))]
    (when (and from (fs/exists? (fs/path from ".jj")))
      (let [jj! (fn [& args]
                  (let [r (apply launch/sh! {:dir (str from) :timeout-ms vcs-write-ms} "jj" "--ignore-working-copy" args)]
                    (when-not (zero? (:exit r))
                      (refuse! (str "forgetting " inst "'s checkout workspace failed: " (str/trim (str (:err r))))))
                    (:out r)))
            target (canonical-or-self dir)]
        (doseq [l (str/split-lines (jj! "workspace" "list" "-T" "name ++ \"\\t\" ++ self.root() ++ \"\\n\""))
                :let [[n root] (str/split l #"\t" 2)]
                :when (and root (= target (canonical-or-self root)))]
          (let [copy (str/trim (jj! "log" "-r" (str n "@") "--no-graph" "-T" "change_id"))]
            (jj! "workspace" "forget" n)
            (when (seq copy) (jj! "abandon" copy))))
        (when (fs/exists? (fs/path from ".git")) (prune-worktrees! from))))
    (when (fs/exists? dir) (fs/delete-tree dir))))


(defn- recorded-checkouts
  "The checkouts project repository `dir` records under `home`, as [kind name root]: :jj for a jj
   workspace, :git for a git worktree no jj workspace is. Refuses when the repository cannot say."
  [dir home]
  (let [h     (str (canonical home) "/")
        under (fn [root] (str/starts-with? (str (canonical root) "/") h))
        list! (fn [& args]
                (let [r (apply launch/sh! {:dir (str dir) :timeout-ms 120000} args)]
                  (when-not (zero? (:exit r))
                    (refuse! (str "listing the checkouts " dir " records failed: " (str/trim (str (:err r))))))
                  (:out r)))
        jjs   (when (fs/exists? (fs/path dir ".jj"))
                (vec (for [l (str/split-lines (list! "jj" "--ignore-working-copy" "workspace" "list"
                                                     "-T" "name ++ \"\\t\" ++ self.root() ++ \"\\n\""))
                           :let [[n root] (str/split l #"\t" 2)]
                           :when (and root (under root))]
                       [:jj n root])))
        roots (set (map #(canonical (nth % 2)) jjs))
        gits  (when (fs/exists? (fs/path dir ".git"))
                (for [l (str/split-lines (list! "git" "worktree" "list" "--porcelain"))
                      :let [root (second (re-find #"^worktree (.+)$" l))]
                      :when (and root (under root) (not (roots (canonical root))))]
                  [:git nil root]))]
    (concat jjs gits)))

(defn- remove-recorded-checkouts!
  "Remove every checkout the repositories of `dirs` (project → its directory) record under `home`,
   each through the module that makes it, with its repository's record: a runtime's
   state/<instance>/checkout through session-checkout's remove!, any other jj workspace — a
   review's or a probe's reading tree — through review-tree's remove-reading!, and a git worktree,
   a run's committed checkout, deleted and pruned. Refuses on the first that fails."
  [home dirs]
  (doseq [[_ dir] dirs
          :when (and dir (fs/directory? dir))
          [kind n root] (recorded-checkouts dir home)
          :let [[a inst c] (str/split (str (fs/relativize (canonical home) (canonical root))) #"/")]]
    (cond
      (and (= :jj kind) (= "state" a) (= "checkout" c)) (remove-checkout! home inst dir)
      (= :jj kind) (try (review-tree/remove-reading! dir n root)
                        (catch Exception e
                          (refuse! (str "removing the reading tree " root " failed: " (ex-message e)))))
      :else (do (fs/delete-tree root) (prune-worktrees! dir)))))

(defn- remove-found-checkouts!
  "Remove every checkout that lies under `paths` of `home`, whatever repository records it — one
   of a project since removed, or never registered, included: read from the tree itself, not from
   the projects registered. A jj workspace (a `.jj` whose `repo` is a pointer to another's store)
   is named by its own repository's list, run in the tree, and removed through review-tree's
   remove-reading! run there, or deleted when that list no longer names it; a git worktree (a `.git` file) is deleted and pruned in the repository
   its common directory is. A runtime's checkout is session-checkout's, removed before this runs.
   A repository itself (a `.jj/repo` or `.git` directory) is no checkout: it moves with the rest.
   Links are not followed. Refuses on the first that fails."
  [home paths]
  (doseq [p paths :when (fs/directory? p)]
    (fs/walk-file-tree
     p {:pre-visit-dir
        (fn [d _]
          (let [jj  (fs/path d ".jj" "repo")
                git (fs/path d ".git")]
            (cond
              (fs/regular-file? jj)
              (let [r    (launch/sh! {:timeout-ms vcs-read-ms :dir (str d)}
                                 "jj" "--ignore-working-copy" "workspace" "list"
                              "-T" "name ++ \"\\t\" ++ self.root() ++ \"\\n\"")
                    here (canonical d)
                    n    (when (zero? (:exit r))
                           (some (fn [l] (let [[n root] (str/split l #"\t" 2)]
                                           (when (and root (= here (canonical root))) n)))
                                 (str/split-lines (:out r))))]
                (when-not (zero? (:exit r))
                  (refuse! (str "the jj workspace at " d " names no workspace of its repository: "
                                (str/trim (str (:err r))))))
                (if n
                  (try (review-tree/remove-reading! (str d) n (str d))
                       (catch Exception e
                         (refuse! (str "removing the reading tree " d " failed: " (ex-message e)))))
                  ;; its repository, read whole, has already forgotten it: no record names the
                  ;; tree, so only its files are left to delete
                  (fs/delete-tree d))
                :skip-subtree)
              (fs/regular-file? git)
              (let [r (launch/sh! {:timeout-ms vcs-read-ms :dir (str d)}
                                  "git" "rev-parse" "--path-format=absolute" "--git-common-dir")]
                (when-not (zero? (:exit r))
                  (refuse! (str "the git worktree at " d " names no repository: " (str/trim (str (:err r))))))
                (fs/delete-tree d)
                (prune-worktrees! (str/trim (:out r)))
                :skip-subtree)
              (or (fs/directory? jj) (fs/directory? git)) :skip-subtree
              :else :continue)))
        :visit-file-failed (fn [_ _] :continue)})))

(defn- prune-worktrees!
  "git worktree prune in repository `dir`, refusing when it fails: the repository would keep its
   record of a checkout that is gone."
  [dir]
  (let [r (launch/sh! {:timeout-ms vcs-write-ms :dir dir} "git" "worktree" "prune")]
    (when-not (zero? (:exit r))
      (refuse! (str "git worktree prune in " dir " failed: " (str/trim (str (:err r))))))))

;; ── list ─────────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-cmd
  "`bb nido:clutch:list`: the machine's clutches, and which one this process acts for."
  [& _]
  (let [cs (clutch/clutches)
        [tag cur] (clutch/current)]
    (if (nil? (clutch/mothership))
      (println (str "not yet adopted: " (clutch/clutches-file) " does not exist; this process acts for "
                    (if (= :legacy tag) cur "nothing") " — run bb nido:clutch:adopt"))
      (do
        (doseq [{:keys [name home band mothership?]} cs]
          (println (format "%s %-12s %-40s band %s%s" (if (and (= :clutch tag) (= name (:name cur))) "*" " ")
                           name home (pr-str band) (if mothership? "  mothership" ""))))
        (let [[where m] (clutch/mothership)]
          (when (= :remote where)
            (println (str "  mothership on " (:host m) " at " (:home m)
                          " — phoned home through each clutch's phonehome/outbox/, which it fetches"))))
        (doseq [{:keys [host machine]} (clutch/remotes)]
          (println (str "  phoned by the clutches of " host " (" machine ")")))))
    (when (= :refused tag) (println (:why cur)))))

;; ── adopt ────────────────────────────────────────────────────────────────────

(def ^:private default-mothership-band
  "The mothership's band when adopt is given none: 4000 ports from 8800, both ends in it."
  [8800 12799])

(def ^:private carried-secrets
  "The credentials an export carries with a clutch's home."
  ["nido-notion" "nido-slack" "nido-slack-app" "nido-github"])

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  whole-credential
  "Credential `svc`'s value `v` as it is carried: as it was read, but that one of nido's ssh files
   (`nido-ssh-…`), which OpenSSH refuses without its last newline, is given it where an earlier
   release kept it without. Pure."
  [svc v]
  (cond-> v (and (str/starts-with? svc "nido-ssh-") (not (str/ends-with? v "\n"))) (str "\n")))

(defn- adopt-checks
  "Why the legacy home `home` may not be adopted now, or nil."
  [home]
  (let [sessions (running-sessions nil)]
    (when (seq sessions)
      (str "sessions run: " (str/join ", " sessions) " — bring them down first"))))

(defn- remove-runtime-checkouts!
  "Remove every runtime's checkout under `home`'s state/ with session-checkout's remove!, which
   forgets its workspace in the project's repository — every registered project's, its checkout's directory
   gone or not, so a forget an earlier adopt was refused on is made now — and then every other
   checkout a registered project's repository records under `home`
   (remove-recorded-checkouts!), and every other checkout found under `home`
   (remove-found-checkouts!)."
  [home]
  (let [projects (project/list-projects)]
    ;; one of a project since unregistered is removed below: which repository records it only the
    ;; checkout itself says
    (doseq [d (when (fs/directory? (fs/path home "state")) (fs/list-dir (fs/path home "state")))
            :let [inst (str (fs/file-name d))
                  from (:directory (get projects (first (str/split inst #"--" 2))))]
            :when (and from (fs/directory? d))]
      (remove-checkout! home inst from))
    (remove-recorded-checkouts! home (update-vals projects :directory))
    ;; and every one the home holds that no registered project's repository records
    (remove-found-checkouts! home [home])))

(defn- remove-session-homes!
  "Remove the session homes under `home` — of `projects`, every project when nil — through the
   launcher's remove-artifacts!, which also takes their hooks out of the worktrees they point at.
   No session of them runs, so each is what a stop left behind; its next start writes it again,
   pinned to the clutch it then belongs to, where a home moved whole would stay pinned to this one."
  [home projects]
  (doseq [pd (when (fs/directory? (fs/path home "sessions")) (fs/list-dir (fs/path home "sessions")))
          :let [p (str (fs/file-name pd))]
          :when (and (fs/directory? pd) (or (nil? projects) (contains? (set projects) p)))
          sd (fs/list-dir pd)
          :when (fs/directory? sd)]
    (launcher/remove-artifacts! p (str (fs/file-name sd)))))

(defn- move-home!
  "Move every file of the legacy home `from` to `to`, a directory under projects/ whose project
   `registered` does not hold to archive/projects/ instead. `to` lies inside `from` (the machine
   directory's homes/), so the entry holding it stays where it is, and every move is a rename on
   one filesystem."
  [from to registered]
  (fs/create-dirs to)
  (doseq [f (fs/list-dir from)
          :let [n (str (fs/file-name f))]
          :when (not= "clutches.edn" n)
          :when (not (str/starts-with? (str (fs/canonicalize to) "/") (str (fs/canonicalize f) "/")))]
    (if (= "projects" n)
      (do (fs/create-dirs (fs/path to "projects"))
          (doseq [d (fs/list-dir f)
                  :let [pn (str (fs/file-name d))]]
            (if (or (not (fs/directory? d)) (contains? registered pn))
              (fs/move d (fs/path to "projects" pn))
              (do (fs/create-dirs (fs/path to "archive" "projects"))
                  (fs/move d (fs/path to "archive" "projects" pn)))))
          (fs/delete-tree f))
      (fs/move f (fs/path to n)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  adopt
  "`bb nido:clutch:adopt`: make the machine's mothership at <machine directory>/homes/mothership — from
   the legacy ~/.nido where there is one, else as a new home whose registry holds the nido project
   at the checkout adopt runs in. Refused once clutches.edn exists, while any session or turn
   of the legacy home runs, and while a first turn queued before specs kept their
   paths waits (`legacy-first-turns`). It hands over no credential: those the home keeps
   under secrets/ move with it as its other files do, any other the host hands into the clutch's file
   backend (`bb nido:runtime:secret:put`). Once it has read what it is
   refused on, and before its first bounded call, it records the operator of the home those calls
   are confirmed against — the legacy home, or the fresh one once made — where its store records
   none (`set-up!`), so they run in its operator Enclosure with that Owner durable. Exits 1 on a
   refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (do
      (try
        (let [m      (machine)
              band   (or (:band opts) default-mothership-band)
              home   (clutch/home-of m "mothership")
              legacy (and (fs/exists? m) m)]
          (do
              (when (fs/exists? (clutch/clutches-file m))
                (refuse! (str (clutch/clutches-file m) " exists: this machine is already adopted")))
              (let [[_ cur] (clutch/current)]
                (when (not= (str (fs/canonicalize cur)) (str (fs/canonicalize m)))
                  (refuse! (str "NIDO_HOME names " cur ", not the machine directory " m
                                " — adopt moves the machine directory's home; run it without NIDO_HOME"))))
              (when (fs/exists? home) (refuse! (str home " already exists — move it aside first")))
              (if legacy
                (let [_        (set-up! legacy legacy)
                      registry (project/list-projects)
                      srcs     (:sources (sources-and-secrets (keys registry)))]
                  (when-not (contains? registry "nido")
                    (refuse! (str "the legacy home's registry lacks the nido project — bb nido:project:add nido <checkout> first")))
                  (when-let [why (adopt-checks legacy)] (refuse! why))
                  (when-let [why (legacy-refusal (or (with-store-read legacy #(legacy-first-turns legacy (keys registry))) []))]
                    (refuse! why))
                  ;; what register! would refuse, refused before anything is undone
                  (clutch/check-registration! {:name "mothership" :band band :sources srcs} m)
                  ;; a service still running acts on the legacy home, and must not have it moved
                  ;; under it
                  (when-let [running (seq (services-running))]
                    (refuse! (str "services still run on the legacy home: "
                                  (str/join ", " (map name running))
                                  " — stop them, then run bb nido:clutch:adopt again")))
                  ;; what runs out of the home, read from the processes its records name
                  (when-let [running (seq (running-in legacy [legacy]))]
                    (refuse! (str "processes run out of " (str/join ", " running)
                                  " — bring their sessions down and let their turns end, then run bb nido:clutch:adopt again")))
                  (remove-runtime-checkouts! legacy)
                  (remove-session-homes! legacy nil)
                  (move-home! legacy home (set (keys registry)))
                  (println "adopt · the legacy home moved to" home)
                  (let [c (clutch/register! {:name "mothership" :band band :sources srcs} m)]
                    (println "adopt · registered the mothership, band" (pr-str band))
                    (runtime-up! c)))
                (let [dir (str (fs/canonicalize (System/getProperty "user.dir")))
                      _   (clutch/check-registration! {:name "mothership" :band band :sources #{}} m)
                      c   (do (fs/create-dirs home)
                              (clutch/register! {:name "mothership" :band band :sources #{}} m))]
                  (println "adopt · a fresh mothership at" home)
                  ;; Its calls are the new home's: set up once that home exists, and confirmed
                  ;; against its store, never a home the machine directory would then read as legacy.
                  (set-up! home c)
                  (binding [launch/*recorder* (store-recorder home)]
                    (print (run-child! c (pr-str `(do (require 'nido.platform.core 'nido.platform.project)
                                                      ((resolve 'nido.platform.core/ensure-nido-home!))
                                                      ((resolve 'nido.platform.project/add!) "nido" ~dir)))
                                       nil))
                    (runtime-up! c))))
              (println "adopt ok")))
        (catch clojure.lang.ExceptionInfo e
          (if (:refused (ex-data e))
            (do (println (str "adopt REFUSED · " (ex-message e))) (exit! 1))
            (throw e)))))))

;; ── split ────────────────────────────────────────────────────────────────────

(defn- homeless-lines
  "What an export says of each of `clutches`, as platform-clutch answers them, whose home is known not
   to exist: a name left in the registry, which the runtime this clutch moves into never hears of."
  [clutches]
  (for [{:keys [name home band]} clutches :when (presence/absent? home)]
    (str "export · clutch " name " is not carried into the runtime: the registry lists it, band " (pr-str band)
         ", and it has no home at " home ". The runtime's own registry will not list it, nor hold its band")))

(defn- next-band
  "The 4000 ports above the highest band registered, as a Band: both ends in it."
  []
  (let [top (reduce max 0 (map (comp second :band) (clutch/clutches)))]
    [(inc top) (+ top 4000)]))

(defn- project-roots
  "The directories in which a cwd is one of `projects`' (with checkouts `dirs`), as the session
   readers place a cwd: the project's checkout and its worktrees directory, as
   lifecycle/worktrees-dir resolves it. Read before anything of the projects moves, since it
   reads their session.edn."
  [projects dirs]
  (vec (for [p projects :let [dir (get dirs p)] :when dir
             r [dir (lifecycle/worktrees-dir p dir)]]
         (str (fs/canonicalize r)))))

(defn- in-roots?
  "Whether `cwd` is one of `roots` or lies under one — the one test every cwd split attributes to a
   project is put to."
  [roots cwd]
  (let [c (str (fs/canonicalize (str cwd)))]
    (boolean (some #(or (= c %) (str/starts-with? c (str % "/"))) roots))))

(defn- run-dir-project?
  "Whether run directory `d` is a moved project's: the project its run.edn names, as the run's own
   reader takes it, where it has one; else named for it, or its report's target cwd is in one of
   the projects' `roots`."
  [known projects roots d]
  (let [n   (str (fs/file-name d))
        run (fs/path d "run.edn")]
    (cond
      (fs/exists? run)
      (contains? (set projects)
                 (some-> (try (:project (edn/read-string (slurp (str run)))) (catch Exception _ nil)) name))
      :else
      (or (contains? (set projects) (owner-of known "-" n))
          (when-let [cwd (try (get-in (json/parse-string (slurp (str (fs/path d "report.json")))) ["target" "cwd"])
                              (catch Exception _ nil))]
            (in-roots? roots cwd))))))

(defn- whole-moves
  "Every file and directory the source `home` keeps for `projects` alone, which split moves whole: their
   definitions, chats, caches, per-instance state, links,
   profiles, session MCP files, preview records, run directories and their runs' reading trees, turn and workstream
   directories, source state, waiting and fired envelopes, side chats, session event logs and
   unsettled kept failures. The settled ones stay, kept settled. Their session homes are not
   among them: split removes those first (`remove-session-homes!`), as session:up writes them again.
   Read whole before any of them moves; `known` is every project the source registers."
  [home known projects dirs settled]
  (let [roots (project-roots projects dirs)
        ps    (set projects)]
    (vec
     (concat
    (for [kind ["projects" "sessions" "chats" "archive/projects" "cache"
                "state/bench"]
          p projects
          :let [f (fs/path home kind p)] :when (fs/exists? f)]
      f)
    ;; a runtime's directory under state/ — never a file beside it, which another module keeps for
    ;; every project — and a session's file, each keyed for its project
    (instance-dirs home known projects)
    (for [kind ["links" "profiles" "session-mcp" "previews"]
          :let [root (fs/path home kind)] :when (fs/directory? root)
          f (fs/list-dir root)
          :when (of-project? known projects (str (fs/strip-ext (fs/file-name f))))]
      f)
    ;; a run directory, with the reading trees produced for its run beside it
    (when (fs/directory? (fs/path home "runs"))
      (for [d (fs/list-dir (fs/path home "runs")) :when (run-dir-project? known projects roots d)
            f [d (fs/path home "review-trees" (fs/file-name d))]
            :when (fs/exists? f)]
        f))
    ;; a turn directory is named for its core key, URL-encoded; a workstream directory for its project
    (for [[kind project-of] [["core/turns" client/key-project] ["core/workstreams" identity]]
          :let [root (fs/path home kind)] :when (fs/directory? root)
          d (fs/list-dir root)
          :let [n (java.net.URLDecoder/decode (str (fs/file-name d)) "UTF-8")]
          :when (contains? ps (project-of n))]
      d)
    ;; a source's state file is kept for the project its config names; a queued or fired envelope
    ;; for the project it targets, or whose source's config names it
    (for [kind ["coordinator/sources" "coordinator/queue" "coordinator/fired-keys"]
          :let [root (fs/path home kind)] :when (fs/directory? root)
          f (fs/glob root "*.edn")
          :let [v  (try (edn/read-string (slurp (str f))) (catch Exception _ nil))
                pr (some-> (or (get-in v [:source-config :project])
                               (get-in v [:target :project])
                               (get-in v [:broadcast :source-config :project]))
                           name)]
          :when (contains? ps pr)]
      f)
    ;; a side chat is kept for the project its anchor names now, as the side chat reads it; a
    ;; session's event log for the project whose checkout or worktrees its agent ran in
    (moved-side-chats home projects)
    (when (fs/directory? (fs/path home "session-events"))
      ;; as record-session's owner-of reads a cwd: in a session's home, or its worktree
      (let [roots (into roots (for [p projects] (str (fs/canonicalize (fs/path home "sessions" p)))))]
        (for [f (fs/glob (fs/path home "session-events") "*.edn")
              ;; its cwd named home-relatively, or written before that whole, resolved under
              ;; this home as the log's reader resolves it
              :let [cwd (try (some->> (str f) slurp str/split-lines first edn/read-string :cwd
                                      (clutch/resolve-home-refs (str home)) str)
                             (catch Exception _ nil))]
              :when (and cwd (in-roots? roots cwd))]
          f)))
    (when (fs/directory? (fs/path home "failures"))
      (for [f (fs/glob (fs/path home "failures") "*.edn")
            :let [id (str (fs/strip-ext (fs/file-name f)))
                  pr (try (str (:project (edn/read-string (slurp (str f))))) (catch Exception _ nil))]
            :when (and (contains? ps pr) (not (contains? settled id)))]
        f))))))

(defn- move-whole!
  "Move to `to` what `whole-moves` answers for `projects`, read whole before anything moves, every
   checkout under it removed first (`remove-found-checkouts!`). A
   moved side chat's conversation id, where a chat not read since the operator became the clutch's
   still keeps it under chats/nido/operator/, goes into the chat's directory first, so it moves
   with the chat."
  [home to known projects dirs settled]
  (let [moves (whole-moves home known projects dirs settled)]
    ;; any split's check did not see: made since it looked
    (remove-found-checkouts! home moves)
    (doseq [d (moved-side-chats home projects)
            :let [legacy (fs/path home "chats" "nido" "operator" (str (fs/file-name d) ".edn"))
                  conv   (fs/path d "conversation.edn")]
            :when (and (fs/exists? legacy) (not (fs/exists? conv)))]
      (fs/move legacy conv {:atomic-move true}))
    (doseq [f moves
            :let [dst (fs/path to (fs/relativize home f))]]
      (fs/create-dirs (fs/parent dst))
      (fs/move f dst))))

(defn- apply-child!
  "The child's half of a split, acting for the new clutch: add what split took out of the source's
   shared files, through each one's module, read from stdin as EDN."
  []
  (let [{:keys [projects registry breakers casualties secrets images holds]} (edn/read-string (slurp *in*))]
    (core/ensure-nido-home!)
    (doseq [[root imgs] images img imgs
            :let [r (images/put! (str (core/nido-home) "/" root) img)]]
      (when-not (string? r) (throw (ex-info (str "keeping image " (:digest img) " failed: " (pr-str r)) {}))))
    (doseq [[n e] projects] (project/add! n (:directory e) (dissoc e :directory)))
    (doseq [[k e] registry] (sstate/upsert-registry! k e))
    (when (seq breakers) (breakers/put-records! (vec breakers)))
    (when (seq casualties) (casualties/put! (vec casualties)))
    ;; the holds of moved failures whose recovery stayed in the source clutch
    (when (seq holds) (sf/keep-held! (vec holds)))
    (doseq [[svc v] secrets]
      (let [r (secrets/store-secret! svc v)]
        (when-not (zero? (:exit r)) (throw (ex-info (str "storing " svc " failed: " (:err r)) {})))))
    (println "split · the new clutch holds" (count projects) "project(s)")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  split
  "`bb nido:clutch:split :name <clutch> :projects [<p> …]`: move a project group out of the current
   clutch into a new one with a band of its own. Refused for a clutch whose home holds a
   core store, and before adoption (naming nido:clutch:adopt), for a group holding the nido project or a project the clutch does not
   register, while the source clutch's services run, while any of the group's sessions or turns
   run, and while an open recovery and a failure it owes would end on different sides, and
   while a moved project's first turn queued before specs kept their paths waits
   (`legacy-first-turns`). With no service serving the source home, its recoveries are read from its own
   store, which a JVM of split's serves read-only meanwhile: kept start failures they settle are
   kept settled there first, and those that stay held by a moved recovery's phone-home kept held
   there — as those that move, held by a recovery that stays, are kept held in the new clutch —
   then its files are moved, the images the moved chats
   name kept again in the new clutch's image stores, the new clutch registered with the group's
   Slack sources and given their credentials, and both clutches started. The credentials that are no
   project's — the GitHub token, the committer, the Claude accounts — stay, and the end names each to
   store in the new clutch. Exits 1 on a refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (try
      (let [[tag src] (clutch/current)
            _        (case tag
                       :legacy  (refuse! "this machine is not yet adopted — run bb nido:clutch:adopt first")
                       :refused (refuse! (:why src))
                       nil)
            nm       (some-> (:name opts) name)
            projects (mapv name (:projects opts))
            ps       (set projects)
            registry (project/list-projects)
            known    (map str (keys registry))
            home     (:home src)
            to-home  (clutch/home-of (:machine src) nm)]
        (when (or (nil? nm) (empty? projects)) (refuse! "name the clutch and its projects: :name <clutch> :projects [<p> …]"))
        (when (ps "nido") (refuse! "the nido project stays in the mothership"))
        (when-let [missing (seq (remove registry projects))]
          (refuse! (str "this clutch registers no " (str/join ", " missing))))
        ;; what the new clutch's add! would refuse, refused here, before anything is removed or moved:
        ;; a registry can hold a name from before add! refused it. And a registered name holding
        ;; `--` makes a runtime's key two projects', so no runtime can be told whose it is.
        (when-let [whys (seq (concat (keep #(project/add-refusal % (str (:directory (registry %)))) projects)
                                     (keep #(when-not (ps %) (project/add-refusal %)) known)))]
          (refuse! (str (str/join "; " whys)
                        " — remove the project and add it again under a name add! takes, then split again")))
        (when (fs/exists? to-home) (refuse! (str to-home " already exists")))
        ;; before anything is removed or moved: no operation carries a core's streams to another
        ;; home yet, whichever file its store keeps them in
        (when (some #(fs/exists? (fs/path home "core" %)) ["murmur.db" "core.db"])
          (refuse! (str (:name src) "'s core holds a store, whose streams are not moved between clutches yet")))
        (when-let [running (seq (services-running))]
          (refuse! (str (:name src) "'s services run: " (str/join ", " (map name running))
                        " — stop them first (bb nido:runtime:down :clutch " (:name src) ")")))
        ;; what runs out of the files split would move — those it removes first included — read
        ;; from the processes
        (let [sessions (running-sessions ps)
              dirs0    (into {} (map (fn [[k v]] [(str k) (:directory v)])) registry)
              running  (running-in home (whole-moves home known projects dirs0 #{}))]
          (cond
            (seq sessions) (refuse! (str "sessions run: " (str/join ", " sessions) " — bring them down first"))
            (seq running)  (refuse! (str "processes run out of " (str/join ", " running)
                                         " — bring their sessions down and let their turns end first"))))
        (when-let [why (shared-sources-refusal projects (remove ps (map str (keys registry))))]
          (refuse! why))
        ;; what register! would refuse, refused before anything is kept, removed or moved
        (clutch/check-registration! {:name nm :band (or (:band opts) (next-band))
                                     :sources (:sources (sources-and-secrets projects))})
        ;; Settled failures that stay must read settled from records that stay, so this runs
        ;; before anything moves — read from the source's own store, served read-only here, as no
        ;; core serves the source home now.
        ;; Likewise a failure that stays must stay held under the release the defect it failed on
        ;; was phoned home under, though the recovery that recorded the hold is filed under a
        ;; moved project and moves with it — and a failure that moves stays held in the new
        ;; clutch, though the record holding it stays here (`:holds`, kept there by the child).
        (let [dirs*   (into {} (map (fn [[k v]] [(str k) (:directory v)])) registry)
              [recs waiting] (or (with-store-served home
                                   #(vector (sf/recoveries)
                                            (legacy-first-turns home projects)))
                                 [[] []])
              _       (when-let [why (legacy-refusal waiting)] (refuse! why))
              settled (sf/discharged-ids recs)
              stays?  (fn [id] (not (ps (some-> (failure/failure id) :project name))))
              moves?  (fn [id] (not (or (stays? id) (contains? settled id))))
              narrow  (fn [keep? rs] (vec (for [r rs
                                                p (get-in r [:entries :session-phoned-home])
                                                :let [fs* (filterv keep? (:failures p))]
                                                :when (seq fs*)]
                                            (assoc p :failures fs*))))
              moving? (fn [r] (ps (some-> (:project r) name)))
              ;; an open recovery reads the failures it owes in the home it runs in: the two may
              ;; not end on different sides
              owing   (vec (for [r recs
                                 :when (and (:project r) (nil? (:closed r)))
                                 :let [apart (->> (:named r) (remove (into (set settled) (:settled r)))
                                                  (filter #(not= (boolean (moving? r)) (moves? %))))]
                                 :when (seq apart)]
                             (str (:ws-id r) " (" (name (:project r)) ") owes " (str/join ", " (sort apart)))))
              _       (when (seq owing)
                        (refuse! (str "open recoveries owe failures the split would part them from: "
                                      (str/join "; " owing) " — let them finish first")))
              holds   (narrow stays? (filter moving? recs))
              carried (narrow moves? (remove moving? recs))]
          (sf/keep-settled! (set settled))
          (sf/keep-held! holds)
          (println "split · kept" (count settled) "settled failure(s) settled and"
                   (count (mapcat :failures holds)) "held failure(s) held in" (:name src))
          (let [{:keys [sources secrets]} (sources-and-secrets projects)
                creds   (into {} (keep (fn [s] (some->> (secrets/read-secret s) (vector s)))) secrets)
                entries (into {} (map (fn [p] [p (project/get-project p)])) projects)
                regs    (into {} (filter (fn [[_ e]] (ps (str (:project-name e))))) (sstate/read-registry))
                band    (or (:band opts) (next-band))]
            ;; runtime checkouts, which a session's next start makes again
            (doseq [[_ e] regs :when (:instance-id e)]
              (remove-checkout! home (:instance-id e) (some-> (get entries (str (:project-name e))) :directory)))
            (doseq [d (instance-dirs home known projects)
                    :let [inst (str (fs/file-name d))]]
              (remove-checkout! home inst (some-> (get entries (owner-of known "--" inst)) :directory)))
            (remove-session-homes! home projects)
            ;; every other checkout the group's repositories record under the home, and every one
            ;; found under what moves, whatever repository records it
            (remove-recorded-checkouts! home (update-vals entries :directory))
            (remove-found-checkouts! home (whole-moves home known projects dirs* (set settled)))
            (let [c (clutch/register! {:name nm :band band :sources sources})]
              (println "split · registered" nm "at" (:home c) "band" (pr-str band))
              ;; the rows of shared files, taken here and added in the child
              (let [taken {:projects   entries
                           :registry   regs
                           :breakers   (breakers/take-projects! (map keyword projects))
                           :casualties (casualties/take-projects! projects)
                           :secrets    creds
                           :holds      carried}]
                (when (seq regs) (sstate/remove-many-from-registry! (vec (keys regs))))
                (doseq [p projects] (project/remove! p))
                (doseq [owner (keep :instance-id (vals regs))]
                  (process/release-ports! owner))
                (let [chat-named (chat-digests home projects)
                      dirs       (into {} (map (fn [[k v]] [k (:directory v)])) entries)]
                  (move-whole! home (:home c) known projects dirs (set settled))
                  (let [imgs (images-named home chat-named)]
                  (println "split ·" (reduce + (map count (vals imgs))) "image(s)")
                  (print (run-child! c "(require 'tasks.nido-clutch) (#'tasks.nido-clutch/apply-child!)"
                                     (pr-str (assoc taken :images imgs)))))))
              (runtime-up! src)
              (runtime-up! c)
              (println (str "split · " nm " has none of " (:name src) "'s own credentials: store nido-github and"
                            " nido-committer (nido:runtime:secret:put) and a Claude account"
                            " (nido:container:token:add) in it"))
              (println "split ok ·" (str/join ", " projects) "now in" nm)))))
      (catch clojure.lang.ExceptionInfo e
        (if (:refused (ex-data e))
          (do (println (str "split REFUSED · " (ex-message e))) (exit! 1))
          (throw e))))))

;; ── export / import: carrying a clutch to another machine ────────────────────

(def ^:private dropped-on-export
  "What of a home is machine-local and made again where it runs, relative to the home: export
   leaves it behind. Session homes (session:up writes them), the core's sockets and its record of the release that served and of the host's
   boot, the casualties of this host's boots, locks, the desk's record of where the person sits
   relative to this host, and what an older release wrote and nothing reads now (the tab titles, the cold starts). And what nido's runtime retired: a host's release
   directories (a release is an image there), the per-session state directories of host sessions
   (their Postgres data among them) and the shared, template and test Postgres clusters — a
   project's services are its own declared containers there, seeded by their :refresh steps. And
   the snapshots of projects' main (snapshots/), a cache a reader makes again where it finds none,
   and the temporary paths a live process hands its Jobs (handed/). Of a landing, only what nothing
   reads again: what its judge was asked and said (landings/judged — the verdicts are in the fabric's
   ledger), and the outputs of the upgrades a host's landings owed of the runs that settled a
   push and of those that had their data made (core/landing-upgrades, core/landing-settles, core/landing-prepares), whose processes were the host's — what is owed
   is in the core's log. What a queued landing holds (landings/prepared: the revision it fixed, which
   no newer tip of the worktree may replace, and what an unanswered push landed with) and which
   landings were recorded (landings/recorded) are carried. Which runtime a session moved to with its
   chat running (chat-runtimes.edn) names host runtimes the retire ended. And what a core folds from
   its log again where it finds none (core/readings/, core/derivation.edn), with what was made for a
   release that never ran (core/readings-next/): a store is one home path's, so none is any good elsewhere.
   Credentials leave the home separately (`export`'s secrets/), for the target's own backend."
  ["sessions" "core/core.sock" "core/read.sock" "core/release.edn"
   "core/host-boot.edn" "casualties" "locks" "desk" "secrets" "tab-titles.tsv" "cold-starts"
   "core/releases" "core/current" "core/previous" "core/upgrade.lock" "core/upgrade.lock.guard"
   "state" "shared" "templates" "test-pg" "snapshots" "handed"
   "landings/judged" "core/landing-upgrades" "core/landing-settles" "core/landing-prepares" "chat-runtimes.edn"
   "core/readings" "core/readings-next" "core/derivation.edn" "core/swap.lock" "core/prepared.lock" "core/serving.lock"])

(def ^:private dropped-beside-log
  "What of a home whose core runs on its Murmur log export also leaves behind: the store the log
   was migrated from, which nothing reads once the migration finished (`nido.core.store` refuses
   to open a home whose core.db was written after it), and which a relocation would rewrite."
  ["core/core.db" "core/core.db-wal" "core/core.db-shm"])

(defn- export-readings!
  "Copy machine directory `machine`'s fukan readings log (`<machine>/fukan-gate/readings/`, one
   EDN file per UTC day) to `to`/fukan-readings, so `nido:design:readings` keeps its history on the
   machine the clutch moves to. Answers how many days it copied."
  [machine to]
  (let [src (fs/path machine "fukan-gate" "readings")
        fs  (when (fs/directory? src) (filter #(str/ends-with? (str %) ".edn") (fs/list-dir src)))]
    (when (seq fs)
      (fs/create-dirs (fs/path to "fukan-readings"))
      (doseq [f fs] (fs/copy f (fs/path to "fukan-readings" (fs/file-name f)) {:replace-existing true})))
    (count fs)))

(defn- merged-readings
  "Day file `here`'s lines with every line of `carried` it does not already hold appended: the
   readings log of one machine and a clutch's carried from another, merged without a line twice."
  [here carried]
  (let [have  (set (str/split-lines here))
        extra (remove #(or (str/blank? %) (have %)) (str/split-lines carried))]
    (str here (when (and (seq extra) (seq here) (not (str/ends-with? here "\n"))) "\n")
         (apply str (map #(str % "\n") extra)))))

(defn- import-readings!
  "Merge an export's carried readings log (`from`/fukan-readings) into machine directory
   `machine`'s, day by day (`merged-readings`). Answers how many days it carried."
  [from machine]
  (let [src (fs/path from "fukan-readings")
        dst (fs/path machine "fukan-gate" "readings")
        fs  (when (fs/directory? src) (fs/list-dir src))]
    (when (seq fs) (fs/create-dirs dst))
    (doseq [f fs :let [t (fs/path dst (fs/file-name f))]]
      (spit (str t) (merged-readings (if (fs/exists? t) (slurp (str t)) "") (slurp (str f)))))
    (count fs)))

(defn- export-machine-dir!
  "Copy machine directory `machine`'s directory `sub` (machine-level, beside the homes) whole to
   `to`/machine/`sub`, for the import to place in the machine directory it arrives on. Answers how
   many files it copied: 0 where there is none."
  [machine sub to]
  (let [src (fs/path machine sub)]
    (if-not (fs/directory? src)
      0
      (do (fs/copy-tree src (fs/path to "machine" sub) {:replace-existing true})
          (count (filter fs/regular-file? (file-seq (fs/file (fs/path to "machine" sub)))))))))

(defn- place-absent!
  "Copy every file under directory `src` to the same relative path under `dst`, a file already
   there kept. Answers how many files it placed: 0 where `src` is no directory."
  [src dst]
  (let [n (atom 0)]
    (when (fs/directory? src)
      (doseq [f (file-seq (fs/file (str src))) :when (.isFile ^java.io.File f)
              :let [rel (fs/relativize src f) t (fs/path dst rel)]
              :when (not (fs/exists? t))]
        (fs/create-dirs (fs/parent t))
        (fs/copy f t)
        (swap! n inc)))
    @n))

(defn- import-machine-dirs!
  "Place each directory an export carried of its machine directory (`export-machine-dir!`) in
   machine directory `machine`, a file already there kept. Answers how many files it placed."
  [from machine]
  (place-absent! (fs/path from "machine") machine))

(defn- import-declared-machine-dir!
  "Place declarations directory `decl`'s directory `sub` (the cutover's own playwright-mcp/, for a
   machine that carries none) in machine directory `machine` as `sub`, a file already there — the
   one the export carried — kept. Answers how many files it placed."
  [decl sub machine]
  (place-absent! (fs/path decl sub) (fs/path machine sub)))

(def ^:private agent-file-max
  "The largest agent file `relocate-agent-files!` rewrites: the person's ~/.claude.json runs to a
   few MiB; a transcript or a cache is never rewritten."
  (* 8 1024 1024))

(def ^:private transcripts-aside
  "The directory beside ~/.claude/projects an import sets transcripts aside in (`merge-transcripts!`):
   outside projects/, where alone Claude Code, revive and Spend look for conversations, so nothing
   there is read as one; each keeps its own name under its project directory's, to be put back by hand."
  "projects-set-aside")

(defn- relocate-agent-files!
  "Rewrite, in place, every text file of the person's agent directories under `user-home` (the
   runtime's /nido/user: its .claude and .codex, the claude volume's) that names a path `moves`
   relocates — settings, hooks, plugin records, ~/.claude.json carried as .claude/nido-claude.json
   — less the conversations (.claude/projects and the ones set aside from it, `transcripts-aside`,
   .codex/sessions and archived_sessions, which `relocate-transcripts!` renames rather than rewrites) and any file over `agent-file-max` or
   holding a NUL in its first 8 KiB. Links are not followed. Answers how many it rewrote."
  [user-home moves]
  (let [r (clutch/relocator moves)
        n (atom 0)]
    (doseq [[dir skip] [[".claude" #{"projects" transcripts-aside}] [".codex" #{"sessions" "archived_sessions"}]]
            :let [root (fs/path user-home dir)]
            :when (fs/directory? root)]
      (fs/walk-file-tree
       root {:pre-visit-dir (fn [d _] (if (and (not= d root) (= root (fs/parent d)) (skip (str (fs/file-name d))))
                                        :skip-subtree :continue))
             :visit-file (fn [f _]
                           (when (and (fs/regular-file? f {:nofollow-links true}) (<= (fs/size f) agent-file-max))
                             (let [bs (fs/read-all-bytes f)]
                               (when-not (some zero? (take 8192 bs))
                                 (let [s (String. ^bytes bs "UTF-8")]
                                   (let [s' (r s)]
                                     (when (not= s s') (spit (str f) s') (swap! n inc)))))))
                           :continue)
             :visit-file-failed (fn [_ _] :continue)}))
    @n))

(def copied-file
  "The record a copy of a live home carries at its root (dev/runtime/copy-home.sh): {:home <the
   home it copies> :machine <that home's machine directory>}. Its records name that home, so an
   export of the copy names it as where the clutch was, and the host-side cutover steps treat the
   copy as a rehearsal: they read no credential of the host for it and touch no service of the
   host's."
  "copied-from.edn")

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  copied-from
  "What home `home` is a copy of ({:home :machine}), from its `copied-file`, or nil for a home that
   is no copy."
  [home]
  (let [f (fs/path home copied-file)]
    (when (fs/exists? f)
      (let [{h :home m :machine} (try (edn/read-string (slurp (str f))) (catch Exception _ nil))]
        (when (string? h)
          {:home h :machine (or m (str (fs/parent (fs/parent h))))})))))

(def ^:private history-recent-ms
  "How recently an Attempt must have ended for its logs to be carried with it: one that ended within
   this of the export may not have had its outcome recorded by the core that stopped, which the
   runtime's core reads from its `out` once imported."
  (* 24 60 60 1000))

(defn ^{:malli/schema [:=> [:cat [:maybe :int] :int] :boolean]}
  attempt-logs-left?
  "Whether an Attempt whose exit was written at `exit-ms` (epoch ms, or nil: none written) leaves its
   logs (its `out` and `err`) in the history on the host at an export whose cutoff is `cutoff-ms`:
   only one that ended before the cutoff. One that wrote no exit, or ended after it, is carried
   whole: its outcome may still be read from them. Pure."
  [exit-ms cutoff-ms]
  (boolean (and exit-ms (< exit-ms cutoff-ms))))

(def history-patterns
  "What of a home an export leaves on the host as history, as rsync patterns anchored at the home —
   read in nido's runtime through read-only mounts of exactly the trees that hold it
   (`nido.platform.launch/history-trees`, `history-of`), never copied: every Attempt's logs
   (launch/jobs/<job>/attempt-<n>/out and err; the Attempt's record itself is carried, and so are
   the logs of one that ended lately, `carried-logs`) and every run's logs (runs/**/*.log). Nothing
   else the export leaves behind is read again (`dropped-on-export`)."
  ["/launch/jobs/*/attempt-*/out" "/launch/jobs/*/attempt-*/err" "/runs/**.log"])

(defn ^{:malli/schema [:=> [:cat :string :int] [:vector :string]]}
  carried-logs
  "The Attempt logs of home `home`, relative to it, an export carries although `history-patterns`
   leaves Attempt logs on the host: those of every Attempt that wrote no exit or ended at or after
   `cutoff-ms` (`attempt-logs-left?`)."
  [home cutoff-ms]
  (let [jobs (fs/path home "launch" "jobs")]
    (vec (when (fs/directory? jobs)
           (for [d (fs/glob jobs "*/attempt-*")
                 :let [exit (fs/path d "exit")
                       ms (when (fs/exists? exit) (.toMillis (fs/last-modified-time exit)))]
                 :when (not (attempt-logs-left? ms cutoff-ms))
                 f ["out" "err"]
                 :let [lf (fs/path d f)]
                 :when (fs/exists? lf)]
             (str (fs/relativize home lf)))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:vector :string]]}
  stream-filter
  "The rsync exclude lines the import streams a home with, from `excludes` (`export-exclusions`,
   relative to the home): each directory or file it names anchored at the home, but every pid, lock
   and socket file by one pattern each rather than path by path — a home's launch/ holds two per
   Attempt, tens of thousands, which rsync would test every file against — and every Attempt's
   lock, then `history-patterns`. Pure."
  [excludes]
  (vec (concat (for [e excludes
                     :let [n (last (str/split e #"/"))]
                     :when (not (or (= "pid" n) (re-find #"\.(pid|lock|sock)$" n)))]
                 (str "/" e))
               ["pid" "*.pid" "*.lock" "*.sock" "/launch/jobs/*/attempt-*/lock"]
               history-patterns)))

(defn- gib [n] (format "%.1f GiB" (/ (double n) 1073741824)))

(defn- measurements-left
  "The files of `home`'s metrology store, relative to it, a move leaves on the host
   (`nido.metrology.store/left-by-a-move`): their units are that machine's, and they are most of it."
  [home]
  (mapv #(str "metrology/" %) (metrology/left-by-a-move (str (fs/path home "metrology")))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  measurements-line
  "What an import says of the measurements the export of manifest `man` left on its host, or nil
   where it left none. Pure."
  [{:keys [measurements-left from-home]}]
  (when-let [{:keys [files bytes]} measurements-left]
    (str files " file(s) of measurements finer than an hour (" (gib bytes) ") stay in " from-home
         "/metrology: the hourly figures are carried, with what they do not hold yet; a reading by the"
         " minute or finer begins at the move")))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :string]]}
  export-exclusions
  "Every path under `home` export leaves behind, relative to it: `dropped-on-export`, every
   checkout found under it (a jj workspace's or git worktree's root, which its repository on this
   machine records and none on another would), every pid, lock and socket file, and the measurements
   the hour tier holds already (`measurements-left`). Read by walking the home without following links."
  [home]
  (let [found (atom (into (into (set dropped-on-export) (measurements-left home))
                          (when (fs/exists? (fs/path home "core" "murmur.db")) dropped-beside-log)))
        rel   #(str (fs/relativize home %))]
    (fs/walk-file-tree
     home {:pre-visit-dir (fn [d _]
                            (let [r (when (not= (str d) (str home)) (rel d))]
                              (cond
                                (and r (@found r)) :skip-subtree
                                (or (fs/regular-file? (fs/path d ".jj" "repo")) (fs/regular-file? (fs/path d ".git")))
                                (do (swap! found conj r) :skip-subtree)
                                (or (fs/directory? (fs/path d ".jj")) (fs/directory? (fs/path d ".git"))) :skip-subtree
                                :else :continue)))
           :visit-file (fn [f _]
                         (let [n (str (fs/file-name f))]
                           (when (or (= "pid" n) (re-find #"\.(pid|lock|sock)$" n))
                             (swap! found conj (rel f))))
                         :continue)
           :visit-file-failed (fn [_ _] :continue)})
    (vec (sort @found))))

(defn- under-dir? [dir path]
  (let [d (str (fs/canonicalize dir)) p (str (fs/canonicalize path))]
    (or (= d p) (str/starts-with? p (str d "/")))))

(defn- hostname []
  (str/trim (:out (launch/sh! {:timeout-ms probe-ms} "hostname"))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :int]]}
  rsync-total-bytes
  "The bytes rsync's `--stats` output `out` counts as the total file size, or nil where it names
   none: GNU rsync writes `Total file size: 3,000,003 bytes`, the Mac's openrsync
   `Total file size: 3000003 B`. Pure."
  [out]
  (some-> (re-find #"Total file size: ([\d,.]+) (?:bytes|B)\b" (str out)) second
          (str/replace #"[,.]" "") parse-long))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] [:maybe :int]]}
  copy-bytes
  "How many bytes copying directory `from`'s contents with rsync exclude lines `filter`
   (`stream-filter`'s) would write, as rsync's dry run counts them; nil, rsync's own words
   printed, where it does not answer or could not read all of it."
  [from filter]
  (let [ex (fs/create-temp-file {:prefix "nido-export-" :suffix ".txt"})
        to (fs/create-temp-dir {:prefix "nido-export-dry-"})]
    (try
      (spit (str ex) (str/join "\n" filter))
      (let [r (launch/sh! {:timeout-ms copy-ms} "rsync" "-a" "-n" "--stats" (str "--exclude-from=" ex)
                          (str from "/") (str to "/"))]
        ;; 24: a file that went while it was read is not one to copy. 23: what could not be read would not
        ;; be carried either, so the copy cannot be measured, or made
        (if (#{0 24} (:exit r))
          (rsync-total-bytes (:out r))
          (binding [*out* *err*] (println (str "measuring " from ": " (str/trim (str (:err r))))))))
      (finally (fs/delete-if-exists ex) (fs/delete-tree to)))))

(defn- free-bytes
  "The bytes free on the filesystem directory `dir` lies on, as `df` counts them for its user."
  [dir]
  (some-> (launch/sh! {:timeout-ms probe-ms} "df" "-Pk" (str dir)) :out str/split-lines last
          (str/split #"\s+") (nth 3 nil) parse-long (* 1024)))

(defn- du [dir]
  (some-> (launch/sh! {:timeout-ms copy-ms} "du" "-sh" (str dir)) :out
          str/trim (str/split #"\s+") first))

(def ^:private service-traces
  "What each service writes under its home whenever it runs, however briefly and whoever starts it:
   its supervised log; the core's store, which it opens first, its sockets and its records of
   serving and stopping; the intake host's heartbeat, the first thing each pass of its loop writes.
   A dashboard run in the foreground writes none."
  {:core      (into ["core/core.log" "core/read.sock" "core/core.sock" "core/release.edn" "core/stopped.edn"
                     "core/operator.edn"]
                    (for [db ["core.db" "murmur.db" "control.db"] suffix ["" "-wal" "-shm"]]
                      (str "core/" db suffix)))
   :intake    ["core/intake.log" "coordinator/status.edn"]
   :dashboard ["core/dashboard.log"]})

(defn- traces
  "Each service's traces under `home` as they stand now, {role [stamp …]}: two readings differ for
   a role whose service ran between them, though it runs at neither."
  [home]
  (update-vals service-traces (fn [fs] (mapv #(io/file-stamp (str (fs/path home %))) fs))))

(defn- ran-since
  "The roles of the services that run now or have run since `before`, a `traces` reading."
  [home before]
  (let [running (set (services-running)) now (traces home)]
    (filterv #(or (running %) (not= (before %) (now %))) roles)))

(defn- trace-lines
  "`service-traces` under `home` as `home-in-argv`'s container reads them again (`stat -c '%n %s %Y'`),
   one line each file there: its path, its size and the second it was last written."
  [home]
  (vec (for [f (mapcat service-traces roles)
             :let [p (fs/path home f)] :when (fs/exists? p)]
         (str f " " (fs/size p) " " (quot (.toMillis (fs/last-modified-time p)) 1000)))))

(defn ^{:malli/schema [:=> [:cat] :boolean]} runtime?
  "Whether this process runs in nido's runtime."
  []
  (= "1" (System/getenv "NIDO_RUNTIME")))

(defn- host-home-in-runtime?
  "Whether `home` is a host's home bound into nido's runtime — not on its machine volume."
  [home]
  (and (runtime?) (not (under-dir? "/nido/machine" home))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  host-export-refusal
  "Why an export of home `home` is refused for want of the host's retire, or nil: run in nido's
   runtime on a home that is not on its machine volume — a host's home bound in, whose services and
   turns no check in a container can see — with no record of `bb nido:runtime:retire-host` at its
   root."
  [home]
  (when (and (host-home-in-runtime? home)
             (not (fs/exists? (fs/path home "retired-host.edn"))))
    (str home " is a host's home and nothing records its services retired: run `bb nido:runtime:retire-host"
         " :clutch <c>` on that host first — from here its processes cannot be seen")))

(defn- credential-file?
  "Whether `f`, in a home's secrets/, is named as a credential: not as what a store keeps beside them."
  [f]
  (let [n (str (fs/file-name f))] (not (or (str/starts-with? n ".") (str/ends-with? n ".tmp")))))

(defn- linked-credentials-refusal
  "Why an export of home `home` is refused for a link in place of its secrets/ or of a credential there,
   or nil: what one leads to may be another clutch's, as for `read-secret`."
  [home]
  (let [dir (fs/path home "secrets")]
    (if (fs/sym-link? dir)
      (str dir " is a link, and may lead to another clutch's credentials: put the directory itself there, then export again")
      (when-let [ls (seq (when (fs/directory? dir) (filter #(and (credential-file? %) (fs/sym-link? %)) (fs/list-dir dir))))]
        (str (str/join ", " (sort (map str ls))) (if (next ls) " are links" " is a link")
             ", and may lead to another clutch's credential: put the file itself there, then export again")))))

(defn ^{:malli/schema [:=> [:cat :string :string [:maybe :string] :string] :string]}
  worktrees-of
  "Project `p`'s worktrees directory, its checkout at `dir`, as its session.edn's :worktrees-dir
   `configured` (or nil) names it — `nido.session.lifecycle/worktrees-dir`'s rule, for a home whose
   person's home directory is `user-home`: absolute or ~ as given, relative under the checkout, else
   <parent>/<p>-worktrees. Pure."
  [p dir configured user-home]
  (cond
    (nil? configured) (str (fs/path (str (fs/parent dir)) (str p "-worktrees")))
    (str/starts-with? configured "~") (str user-home (subs configured 1))
    (str/starts-with? configured "/") configured
    :else (str (fs/path dir configured))))

(defn- session-edn-of
  "Project `p`'s session.edn in home `home`, or nil where there is none that reads."
  [home p]
  (try (edn/read-string (slurp (str (fs/path home "projects" p "session.edn")))) (catch Exception _ nil)))

(declare retired-kinds-in)

(defn- manifest-projects
  "What an export's manifest says of each project home `home` registers: its checkout's :directory,
   its :worktrees directory, and, where its session.edn holds them, the :worktrees-dir it names that
   by and the :retired-kinds it still declares — which an import refuses for before it copies."
  [home user-home]
  (into (sorted-map)
        (for [[pn e] (project/list-projects)
              :let [p (str pn) dir (str (:directory e)) cfg (session-edn-of home p)
                    wd (some-> (:worktrees-dir cfg) str) ks (retired-kinds-in cfg)]]
          [p (cond-> {:directory dir :worktrees (worktrees-of p dir wd user-home)}
               wd       (assoc :worktrees-dir wd)
               (seq ks) (assoc :retired-kinds ks))])))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :boolean] [:maybe :string]]}
  user-home-refusal
  "Why an export told user home `told` (or nil), run `in-container?`, is refused, or nil: in a
   container the process's own home directory is the container's, never that of the person whose
   records the home holds, so it must be told. Pure."
  [told in-container?]
  (cond
    (and told (not (str/starts-with? told "/"))) (str ":user-home is an absolute directory, not " (pr-str told))
    (and (nil? told) in-container?)
    (str "name the home directory of the person the clutch ran as on the machine it leaves, :user-home <dir>"
         " — from in here only the container's own can be read, and what the records name under that person's"
         " ~/.claude and ~/.codex would keep pointing there")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  export-cmd
  "`bb nido:clutch:export :to <dir> [:user-home <dir>] [:source-machine <dir>]`, acting for the clutch to carry (NIDO_HOME): write into `dir`,
   a new or empty directory, everything another machine's import needs to run this clutch there —
   but the home itself, which the import streams from where it lies (`home-in-argv`): the rsync
   filter it streams it with (home-filter.txt: what is machine-local and made again where it runs,
   `export-exclusions`, and the history left on this host, `history-patterns`) and the logs of
   Attempts that ended lately it carries anyway (home-recent-logs.txt); what the services last wrote
   (home-traces.txt), by which the import refuses a home one ran in since; `secrets/`, each credential
   the clutch keeps, one 0600 file per service; the session registry, the machine's fukan readings
   and playwright MCP files; and `manifest.edn`, the clutch's name, band, sources and whether it is
   the mothership, where it was (host, user home, machine directory, home), the history trees the
   runtime mounts (:history-trees), the home's size to stream and each project's checkout and
   worktrees directory here. The user home is told, :user-home — required in a container, whose own
   it would else name (`user-home-refusal`) — and so, for a home first copied over from another
   machine, is the machine directory it lay in there, which its records name: :source-machine.
   Changes nothing of the clutch itself: it keeps running here until
   another machine's import is verified and `bb nido:clutch:moved-away` records it gone. Refused
   while the clutch's services, sessions or any process recorded under its home run — and, run in
   nido's runtime on a host's home, whose processes it cannot see, until that host's
   `bb nido:runtime:retire-host` has recorded them ended (`host-export-refusal`), which also took
   the services out of that host, so no boot or login starts one there. Refused, too, for a link in
   place of the home's secrets/ or of a credential there. Exits 1 on a refusal, and when
   a service ran at any time since the export began — one that has stopped again included
   (`ran-since`): asked once everything is written, right before the manifest is given its name, so no
   import takes what a refused export leaves."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:to :user-home :source-machine})
        told      (some-> (:user-home opts) (str/replace #"(?<=.)/+$" ""))
        user-home (or told (System/getProperty "user.home"))
        src-m     (some-> (:source-machine opts) (str/replace #"(?<=.)/+$" ""))]
    (try
      (when-let [why (user-home-refusal told (runtime?))] (refuse! why))
      (when (and src-m (not (str/starts-with? src-m "/")))
        (refuse! (str ":source-machine is an absolute directory, not " (pr-str src-m))))
      (let [[tag c] (clutch/current)
            _    (case tag
                   :legacy  (refuse! "this machine is not yet adopted — adopt it first (bb nido:clutch:adopt), or set NIDO_HOME to the clutch to carry")
                   :refused (refuse! (:why c))
                   nil)
            to   (some-> (:to opts) str fs/absolutize str)
            home (:home c)
            ;; read before what runs is, so a service that starts after that reading shows in it
            before (traces home)]
        (when-not to (refuse! "name where the export goes: :to <dir>"))
        ;; an empty directory is one a bind mount made for it (`docker run -v <dir>:<dir>`)
        (when (and (fs/exists? to) (not (and (fs/directory? to) (empty? (fs/list-dir to)))))
          (refuse! (str to " exists and is not empty — name a new or empty directory")))
        (when (under-dir? home (fs/parent to)) (refuse! (str to " lies inside the home it would copy")))
        ;; in the release image a host's home bound in shows none of the host's processes: only
        ;; the host's own retire, recorded in the home, says its services and turns are gone
        (when-let [why (host-export-refusal home)] (refuse! why))
        (when-let [why (linked-credentials-refusal home)] (refuse! why))
        ;; a host's intake stopped by the retire left a heartbeat that reads fresh for a while:
        ;; waited out, never refused for — one written after the retire is an intake still running
        (when (host-home-in-runtime? home)
          (let [retired (try (some-> (edn/read-string (slurp (str (fs/path home "retired-host.edn")))) :at str
                                     java.time.Instant/parse .toEpochMilli)
                             (catch Exception _ nil))
                w (heartbeat-wait-ms (heartbeat-ms) retired (System/currentTimeMillis))]
            (when (pos? w)
              (println "export · the host's intake wrote its last heartbeat before its retire; it reads fresh for"
                       (quot (+ w 999) 1000) "s more — waiting it out")
              (Thread/sleep w))))
        (when-let [running (seq (services-running))]
          (refuse! (str (:name c) "'s services run: " (str/join ", " (map name running))
                        (if (host-home-in-runtime? home)
                          (str " — on the host: run its retire again (bb nido:runtime:retire-host :clutch " (:name c)
                               "), which ends them, then this")
                          (str " — bb nido:halt, then stop them (bb nido:runtime:down :clutch " (:name c) ")")))))
        ;; a host's home seen from the runtime: no process of the host can be read from here, so
        ;; the host's retire — which ended its sessions and awaited its turns — stands for both
        ;; checks below; the registry it kept is carried for revive
        (when-let [sessions (when-not (host-home-in-runtime? home) (seq (running-sessions nil)))]
          (refuse! (str "sessions run: " (str/join ", " sessions) " — bring them down first")))
        (when-let [running (when-not (host-home-in-runtime? home) (seq (running-in home [home])))]
          (refuse! (str "processes run out of " (str/join ", " running)
                        " — bring their sessions down and let their turns end first")))
        (let [projects (manifest-projects home user-home)
              ;; the named ones from wherever this process keeps credentials, and every one the
              ;; home's own secrets/ holds — what an export run in the release image, the old home
              ;; bound in, finds there: the Claude accounts', the ssh key, whatever was kept
              ;; each as `whole-credential` has it: a file's own bytes where it is one, else as read-secret
              ;; answers, trimmed, as every reader of it reads it
              creds    (merge (into (sorted-map) (keep (fn [svc] (some->> (secrets/read-secret svc) (vector svc)))) carried-secrets)
                              (into (sorted-map)
                                    (for [f (when (fs/directory? (fs/path home "secrets")) (fs/list-dir (fs/path home "secrets")))
                                          :when (and (fs/regular-file? f) (credential-file? f))
                                          :let [svc (str (fs/file-name f)) v (slurp (str f))] :when (not (str/blank? v))
                                          :let [_ (when-not (java.util.Arrays/equals (fs/read-all-bytes f) (.getBytes ^String v "UTF-8"))
                                                    (refuse! (str "the credential " svc " is not text, and would not be carried as it is: " f)))]]
                                      [svc (whole-credential svc v)])))
              excludes (export-exclusions home)
              filter   (stream-filter excludes)
              measured (let [fs (keep #(when (str/starts-with? % "metrology/") (fs/path home %)) excludes)]
                         (when (seq fs) {:files (count fs) :bytes (reduce + (map #(if (fs/exists? %) (fs/size %) 0) fs))}))
              recent   (carried-logs (str home) (- (System/currentTimeMillis) history-recent-ms))
              need     (some-> (copy-bytes (str home) filter)
                               (+ (reduce + 0 (map #(fs/size (fs/path home %)) recent))))
              _        (when-not need
                         (refuse! (str "the home could not be read whole (rsync's words above), so the import could not copy it: " home)))
              owned    (vec (for [[src owner] (:sources (edn/read-string (slurp (clutch/clutches-file (:machine c)))))
                                  :when (= owner (:name c))]
                              src))]
          (println "export ·" (:name c) "from" home "→" to)
          (doseq [l (homeless-lines (clutch/clutches))] (println l))
          ;; nothing of the home is copied here: the import streams it from where it lies straight
          ;; into the runtime's machine volume, less what export leaves behind and less the history
          ;; it leaves on this host (`left-in-history`), which the runtime reads through a read-only
          ;; mount of this home — so the export is small and the home is written once
          (fs/create-dirs to)
          (spit (str (fs/path to "home-filter.txt")) (str (str/join "\n" filter) "\n"))
          (spit (str (fs/path to "home-recent-logs.txt")) (str (str/join "\n" recent) "\n"))
          ;; the copy is made at the import, so that is where a service run since is looked for again
          (spit (str (fs/path to "home-traces.txt")) (apply str (map #(str % "\n") (trace-lines home))))
          (println "export · the home's history stays on this host, read in the runtime through a read-only mount:"
                   (str/join " " history-patterns) "·" (count recent) "log(s) of Attempts ended lately carried"
                   (if need (str "· " (gib need) " of the home to stream into the runtime at import") ""))
          ;; the registry of the sessions the home ran, beside the home rather than in it: the
          ;; import records each as a casualty of the move, so revive offers it again there
          (when (fs/exists? (fs/path home "state" "sessions.edn"))
            (fs/copy (fs/path home "state" "sessions.edn") (fs/path to "sessions.edn")))
          ;; the machine's readings log, which nido:design:readings summarizes over 120 days
          (println "export ·" (export-readings! (str (:machine c)) to) "day(s) of fukan readings")
          ;; the machine's playwright MCP configs, which a project's :mcp-servers name
          (println "export ·" (export-machine-dir! (str (:machine c)) "playwright-mcp" to) "playwright MCP file(s)")
          (let [sd (fs/path to "secrets")]
            (fs/create-dirs sd {:posix-file-permissions (fs/str->posix "rwx------")})
            (doseq [[svc v] creds]
              (fs/create-file (fs/path sd svc) {:posix-file-permissions (fs/str->posix "rw-------")})
              (spit (str (fs/path sd svc)) v)))
          (when-let [l (measurements-line {:measurements-left measured :from-home (str home)})] (println "export ·" l))
          (println "export ·" (- (count excludes) (:files measured 0)) "machine-local path(s) left behind ·" (count creds) "credential(s)")
          ;; written whole beside its name, which an import takes an export by
          (spit (str (fs/path to "manifest.edn.part"))
                (with-out-str
                  (clojure.pprint/pprint
                   {:clutch      (:name c)
                    :band        (:band c)
                    :mothership? (boolean (:mothership? c))
                    ;; where the clutch phones home when that is another machine, kept by import
                    :remote-mothership (let [[w v] (clutch/mothership)] (when (= :remote w) v))
                    :sources     owned
                    ;; a copy of a home (a rehearsal) names the home it copies: its records do
                    :source      (merge {:host      (hostname)
                                         :user-home user-home
                                         :machine   (or src-m (str (:machine c)))
                                         :home      (if src-m (str src-m "/homes/" (:name c)) (str home))}
                                        (copied-from home))
                    ;; a copy's export is a rehearsal's: the host's credentials are never read for it
                    :rehearsal   (boolean (copied-from home))
                    :projects    projects
                    :secrets     (vec (keys creds))
                    :left-behind filter
                    ;; the home is not in the export: the import streams it from here, less
                    ;; home-filter.txt (what is left behind, and the history left on this host)
                    :from-home   (str home)
                    :history     history-patterns
                    :measurements-left measured
                    ;; the trees of the home the runtime mounts read-only as that history
                    :history-trees (vec (for [[n rel] launch/history-trees
                                              :when (fs/directory? (fs/path home rel))]
                                          n))
                    :home-bytes  need
                    :exported-at (str (java.time.Instant/now))})))
          ;; the last look, with nothing between it and the name: a refused export is none an import takes
          (when-let [ran (seq (ran-since home before))]
            (refuse! (str (:name c) "'s services ran while it was exported: " (str/join ", " (map name ran))
                          " — " to " may miss what they wrote; stop them, remove it and export again")))
          (fs/move (fs/path to "manifest.edn.part") (fs/path to "manifest.edn") {:atomic-move true})
          (when (= "1" (System/getenv "NIDO_RUNTIME"))
            (println "export · the clutch's signing key is not carried: it stays in its signer's volume here, and the"
                     "machine that imports this makes one of its own, whose public half goes to GitHub as a signing key"))
          (println "export ok ·" (du to) "in" to "· the home streams from" (str home) "at import")))
      (catch clojure.lang.ExceptionInfo e
        (if (:refused (ex-data e))
          (do (println (str "export REFUSED · " (ex-message e))) (exit! 1))
          (throw e))))))

(defn- rebased-dir
  "Directory `dir` of the source machine as it lies on this one: the same path under this user's
   home where it lay under the source user's home `src-user-home`, else the same path."
  [src-user-home dir]
  (let [here (System/getProperty "user.home")]
    (if (or (= dir src-user-home) (str/starts-with? dir (str src-user-home "/")))
      (str here (subs dir (count src-user-home)))
      dir)))

(defn- moves-for
  "The relocation an import makes, {source directory → directory here}: the source home to `home`,
   each project's checkout to `dirs`' (project → its checkout here) and its worktrees directory to
   the one session.edn's default or relative form names here — any other, under this user's home as
   it lay under the source user's — and the source machine directory to `home` too — a path written
   before the home had a clutch's name, as the source's rehomer reads it — less its homes/, which
   holds other clutches' homes, kept as written. `copied` ({directory → where it was copied to
   here}, `code-plan`'s) says where each directory the runtime's import copied lies, a project's or
   not: what copied it is what relocates the paths under it, before any rule above."
  [{:keys [source projects]} home dirs copied]
  (let [{src-home :home src-machine :machine} source
        lies (clutch/relocator copied)]
    (into (merge {(str src-machine "/homes") (str src-machine "/homes")
                  src-machine                home
                  src-home                   home}
                 copied)
          (for [[pn {:keys [directory worktrees]}] projects
                :let [to (get dirs pn)]
                :when (and directory to)
                [from dst] [[directory to]
                            [worktrees
                             (cond
                               (and worktrees (not= worktrees (lies worktrees))) (lies worktrees)
                               ;; the default, <parent>/<project>-worktrees, beside the checkout here
                               (= worktrees (str (fs/path (fs/parent directory) (str pn "-worktrees"))))
                               (str (fs/path (fs/parent to) (str pn "-worktrees")))
                               (or (= worktrees directory) (str/starts-with? worktrees (str directory "/")))
                               (str to (subs worktrees (count directory)))
                               :else (rebased-dir (:user-home source) worktrees))]]
                :when from]
            [from dst]))))

(def ^:private kept-binary
  "Directories under a home whose files are never text: the image stores and the core's store, which
   `relocate-log!` rewrites row by row."
  #{"core/images" "chats/images" "qa/screenshots" "core"})

(def ^:private kept-as-measured
  "Directories under a home whose text records what was measured where, as it was named then, and
   is never relocated: the metrology store's series, whose units are named for the directories and
   scopes they measured (on the devbox, tens of GiB of TSV that a relocation would read whole for
   nothing a reader joins by)."
  #{"metrology"})

(defn- relocate-files!
  "Rewrite, in place, every text file under `home` that names a path `moves` relocates, through
   platform-clutch's relocator: a regular file, not under `kept-binary`'s image stores or
   `kept-as-measured`'s series, not the core store, not in a .git, whose files `relocate-checkouts!` reads as
   git does, holding no NUL in its first 8 KiB. Its
   modification time is kept. Answers how many it rewrote."
  [home moves]
  (let [r     (clutch/relocator moves)
        n     (atom 0)
        skip? (fn [f] (let [rel (str (fs/relativize home f))]
                        (or (some #(str/starts-with? rel (str % "/")) (into kept-as-measured (disj kept-binary "core")))
                            (re-find #"(^|/)\.git(/|$)" rel)
                            (re-find #"^core/(core\.db|murmur\.db|control\.db|blobs/)" rel))))]
    (fs/walk-file-tree
     home {:visit-file
           (fn [f _]
             (when (and (fs/regular-file? f {:nofollow-links true}) (not (skip? f)))
               (let [bs (fs/read-all-bytes f)]
                 (when-not (some zero? (take 8192 bs))
                   (let [s (String. ^bytes bs "UTF-8")]
                     (let [s' (r s)]
                       (when (not= s s')
                         (let [t (fs/last-modified-time f)]
                           (spit (str f) s')
                           (fs/set-last-modified-time f t)
                           (swap! n inc))))))))
             :continue)
           :visit-file-failed (fn [_ _] :continue)})
    @n))

(defn- relocate-log!
  "Rewrite, in a JVM — the only process the core's store opens in — every path `moves` relocates in
   the core store under `home`: its Murmur log and what control keeps, holding that store's lock
   (`release/relocate-store!`). Answers {database {table rows}}."
  [home moves]
  (let [form (pr-str `(do (require 'nido.core.release)
                          (prn ((resolve 'nido.core.release/relocate-store!) ~(str home) ~moves))))
        r    (launch/sh! {:timeout-ms verb-ms :dir (core/nido-source-dir)}
                         "clojure" "-M" "-e" form)]
    (when-not (zero? (:exit r))
      (refuse! (str "relocating the core's log failed: " (str/trim (str (:err r))))))
    (edn/read-string (last (str/split-lines (str/trim (:out r)))))))

(defn- store-secrets-child!
  "The child's half of an import, acting for the imported clutch: store each credential read from
   stdin ({service value}) through platform-secrets, in this machine's backend."
  []
  (doseq [[svc v] (edn/read-string (slurp *in*))]
    (if-let [account (second (re-matches #"claude-token-(.+)" svc))]
      ;; a Claude account's token is kept AND listed, so the core's agents run under it
      (let [r ((requiring-resolve 'nido.platform.claude-accounts/add!) account v)]
        (when (:refused r) (throw (ex-info (str "keeping Claude account " account " failed: " (:refused r)) {}))))
      (let [r (secrets/store-secret! svc v)]
        (when-not (zero? (:exit r)) (throw (ex-info (str "storing " svc " failed: " (:err r)) {}))))))
  (println "import · stored the clutch's credentials"))

(def ^:private moved-file
  "What an import writes, in the home it moved in and in the export it moved it from, once the home
   is in, relocated and registered: the export's :exported-at. A run of the same import that finds it resumes
   after the move — the registration, the credentials, the cutover's settling and the clutch's
   start — rather than refusing the home it made."
  "import-moved.edn")

(defn- moved-by?
  "Whether home `home` was moved in by an import of the export manifest `man` names (`moved-file`)."
  [home man]
  (= (:exported-at man)
     (try (:exported-at (edn/read-string (slurp (str (fs/path home moved-file))))) (catch Exception _ ::none))))

(defn- mark-moved! [home from man]
  (let [v (pr-str {:exported-at (:exported-at man) :at (str (java.time.Instant/now))})]
    (spit (str (fs/path home moved-file)) v)
    (try (spit (str (fs/path from moved-file)) v) (catch Exception _ nil))))

(defn ^{:malli/schema [:=> [:cat fn? :string :string :string] [:maybe :string]]}
  volume-moved-at
  "The export (:exported-at) that moved clutch `nm`'s home onto machine volume `machine-vol`, as the
   home's own `moved-file` records it, read through a container of `image` — or nil where there is no
   such volume, or it holds no home an import moved in. Any other answer — a runtime that does not
   answer, a container that does not start, a record that does not read — throws: it says nothing of
   what the volume holds."
  [call image machine-vol nm]
  ;; a volume that is gone holds no home — and mounting it would make it again, empty
  (let [unread! (fn [r] (throw (ex-info (str "could not read what machine volume " machine-vol " holds of " nm ": "
                                             (or (:message r) (str "exit " (:exit r) " " (str/trim (str (:err r))))))
                                        {:unread true})))
        v (call ["docker" "volume" "inspect" machine-vol] {:timeout-ms 60000})]
    (cond
      (= 0 (:exit v))
      (let [r (call ["docker" "run" "--rm" "--label" "nido.role=import-check"
                     "--mount" (str "type=volume,src=" machine-vol ",dst=/v/machine,readonly")
                     "--entrypoint" "cat" image (str "/v/machine/homes/" nm "/" moved-file)]
                    {:timeout-ms 120000})]
        (cond
          (= 0 (:exit r))
          (or (try (some-> (:out r) str edn/read-string :exported-at str) (catch Exception _ nil))
              (unread! {:message (str moved-file " there names no export")}))
          ;; cat's own words alone: the runtime's errors say "no such file" of its socket too
          (re-find #"(?m)^cat: .*No such file" (str (:err r))) nil
          :else (unread! r)))
      (re-find #"(?i)no such volume" (str (:err v))) nil
      :else (unread! v))))

(defn ^{:malli/schema [:=> [:cat :string :boolean [:maybe :string]] [:enum :fresh :resume :stale :held]]}
  import-standing
  "What a run of the runtime's import finds of the clutch it imports, from the export's
   `exported-at`, whether the export records its home as moved in (`marked?`), and the export whose
   home the machine volume holds (`held`, `volume-moved-at`): :resume — this export's own, moved in by
   an earlier run; :held — another export's, a clutch whose code, ledgers and sessions the import would
   overwrite; :stale — none, though the export says its own went in; else :fresh. Pure."
  [exported-at marked? held]
  (cond (= exported-at held) :resume
        held                 :held
        marked?              :stale
        :else                :fresh))

(defn- registered?
  "The clutch named `nm` this machine registers, or nil."
  [nm]
  (some #(when (= nm (:name %)) %) (clutch/clutches)))

(defn- cutover-child!
  "The child's half of an import, after its credentials, acting for the imported clutch: every
   start failure the home carried is kept settled by the move (`sf/keep-settled!`) — read where it
   was kept, owed nothing, so no recovery fires for a session of the old machine — and its intake
   starts halted: nothing fires toward Notion, Slack or GitHub until the person, having checked the
   clutch, resumes it (`bb nido:coordinator:resume`)."
  []
  (let [ids (failure/ids)]
    (when (seq ids) (sf/keep-settled! (set ids)))
    (halt/halt! {:source :user :reason :cutover
                 :note "a cutover starts halted: resume once the clutch is checked (nido coordinator:resume)"})
    (println "import ·" (count ids) "carried start failure(s) settled by the move · intake halted until resumed")))

(def ^:private retired-kinds
  "The built-in service kinds nido's runtime retired: a session.edn declaring one cannot come up."
  #{:postgresql :test-pg :process})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :keyword]]}
  retired-kinds-in
  "The retired built-in kinds (`retired-kinds`) session.edn `cfg` still declares, in order. Pure."
  [cfg]
  (vec (distinct (keep #(retired-kinds (:type %)) (:services cfg)))))

(defn- declarations-dir
  "The directory an import's `:declarations` names: as given when absolute, else under nido's
   source (a release image's /opt/nido/src, where the cutover's declarations are committed)."
  [d]
  (when d
    (let [d (str d)]
      (if (str/starts-with? d "/") d (str (fs/path (core/nido-source-dir) d))))))

(defn- declared-projects
  "{project dir} of declarations directory `d`: each subdirectory holding a session.edn."
  [d]
  (into (sorted-map) (for [p (when (and d (fs/directory? d)) (fs/list-dir d))
                           :when (fs/exists? (fs/path p "session.edn"))]
                       [(str (fs/file-name p)) (str p)])))

(defn ^{:malli/schema [:=> [:cat [:map-of :string [:sequential :keyword]] [:maybe :string] [:sequential :string]] [:maybe :string]]}
  declarations-refusal
  "Why the import of a home whose session.edn files still declare the retired kinds `carried`
   ({project [kind …]}) with declarations directory `decl` is refused, or nil: a project of
   `projects` whose session.edn — the declaration's where `decl` holds one, else the carried one —
   still declares a retired kind, which no session of it could come up on."
  [carried decl projects]
  (let [declared (declared-projects decl)
        bad (for [p projects
                  :let [ks (if-let [d (get declared p)]
                             (retired-kinds-in (try (edn/read-string (slurp (str (fs/path d "session.edn")))) (catch Exception _ nil)))
                             (get carried p))]
                  :when (seq ks)]
              (str p " (" (str/join ", " (map pr-str ks)) ")"))]
    (when (seq bad)
      (str "session.edn still declares a kind the runtime retired for " (str/join "; " bad)
           " — name the runtime's declarations, :declarations cutover/<clutch> (docs/reference/cutover.md)"))))

(defn- install-declarations!
  "Install declarations directory `decl` into home `home`: each project's files over its
   projects/<p>/ (a project the home does not register is named and skipped), and the entries of
   its projects-entries.edn ({project {key value}}) merged key by key over the home's projects.edn.
   Answers [installed-projects skipped-projects merged-projects]."
  [home decl]
  (let [reg-f (fs/path home "projects.edn")
        reg   (if (fs/exists? reg-f) (edn/read-string (slurp (str reg-f))) {})
        known (set (map name (keys reg)))
        decl-projects (declared-projects decl)
        installed (vec (for [[p d] decl-projects :when (known p)]
                         (do (fs/create-dirs (fs/path home "projects" p))
                             (doseq [f (fs/list-dir d) :when (fs/regular-file? f)]
                               (fs/copy f (fs/path home "projects" p (fs/file-name f)) {:replace-existing true}))
                             p)))
        entries-f (fs/path decl "projects-entries.edn")
        entries (when (fs/exists? entries-f) (edn/read-string (slurp (str entries-f))))
        k-of (into {} (map (fn [k] [(name k) k])) (keys reg))
        merged (vec (for [[p m] entries :let [k (k-of (name p))] :when k] (name p)))]
    (when (seq merged)
      (spit (str reg-f)
            (with-out-str (clojure.pprint/pprint
                           (reduce (fn [r [p m]] (if-let [k (k-of (name p))] (update r k merge m) r)) reg entries)))))
    [installed (vec (remove known (keys decl-projects))) merged]))

(defn- move-in!
  "Move `from` to `to`: renamed where they share a filesystem, else copied whole — times, modes and
   links kept — and then removed. Copied in this process, never by a bounded call: it runs before
   the home it moves in is set up (`set-up!`), when no Owner can be confirmed for one."
  [from to]
  (try (fs/move from to {:nofollow-links true})
       (catch java.io.IOException _
         (try (if (and (fs/directory? from {:nofollow-links true}))
                (fs/copy-tree from to {:copy-attributes true :nofollow-links true})
                (fs/copy from to {:copy-attributes true :nofollow-links true}))
              (catch Exception e
                (refuse! (str "copying " from " into " to " failed: " (ex-message e)))))
         (fs/delete-tree from))))

(defn- moved-to
  "Where the path `p`, whole, lies once `moves` ({old directory → new}) are made, or nil where it is under
   none of them. The longest wins."
  [moves p]
  (some (fn [[from to]]
          (cond (= p from) to
                (str/starts-with? p (str from "/")) (str to (subs p (count from)))))
        (sort-by (comp - count key) moves)))

(def ^:private repository-files
  "Every file by which a repository or a workspace names another directory by its path, as
   gitrepository-layout(5) and jj's store lay them out. jj's: a workspace's .jj/repo and its settings,
   and of a store its git_target, its settings and the index of where its workspaces lie. git's: a
   worktree's or a submodule's .git file, and in a git directory — the group, which is one only where
   what holds it is (`git-directory?`) — its configuration (remotes, core.worktree, core.hooksPath, what
   it includes), the directory it shares (commondir), the worktree it is of (gitdir), the objects it
   borrows, and the remotes git kept as files."
  #"/(?:\.git|\.jj/repo|\.jj/workspace-config\.toml|\.jj/repo/(?:store/git_target|config\.toml|workspace_store/index)|(config|config\.worktree|commondir|gitdir|objects/info/(?:http-)?alternates|(?:branches|remotes)/[^/]+))$")

(defn- in-dot-git?
  "Whether `p` is named .git or lies below what is: where no VCS tracks anything."
  [p]
  (boolean (re-find #"/\.git(/|$)" (str p))))

(defn- git-directory?
  "Whether `d` is a git directory: a .git or a jj store's own, or one by what git asks of one — a
   submodule's, a worktree's, a bare repository."
  [d]
  (or (boolean (re-find #"/(\.git|\.jj/repo/store/git)$" (str d)))
      (and (fs/regular-file? (fs/path d "HEAD"))
           (or (fs/directory? (fs/path d "objects")) (fs/regular-file? (fs/path d "commondir"))))))

(defn- own-of-a-repository?
  "Whether `f`, where it lies below a directory named .jj, is a workspace's own: jj keeps the state of
   its working copy there. Without it the directory is none jj reads (a fixture)."
  [f]
  (let [[_ dir] (re-find #"^(.*/\.jj)/" (str f))]
    (or (nil? dir) (fs/exists? (fs/path dir "working_copy" "tree_state")))))

(defn- latin1 "The bytes of `s` in UTF-8, a character for each." [s] (String. (.getBytes (str s) "UTF-8") "ISO-8859-1"))

(defn- utf8
  "The text whose bytes `s` holds, a character for each; nil where they are no UTF-8."
  [s]
  (let [t (String. (.getBytes ^String s "ISO-8859-1") "UTF-8")] (when (= s (latin1 t)) t)))

(defn- normal-path
  "The path `t`, as something in the directory `dir` writes it, whole and by its words alone: no `.`, `..`
   or empty name left in it, a link in it not followed."
  [dir t]
  (str "/" (str/join "/" (reduce (fn [out n] (case n ("" ".") out ".." (if (seq out) (pop out) out) (conj out n)))
                                 [] (str/split (if (str/starts-with? t "/") t (str dir "/" t)) #"/")))))

(defn- path-from
  "The relative path that leads from the directory `dir` to `to`, both whole."
  [dir to]
  (let [[a b] (map #(remove str/blank? (str/split % #"/")) [dir to])
        n (count (take-while true? (map = a b)))
        p (str/join "/" (concat (repeat (- (count a) n) "..") (drop n b)))]
    (if (= "" p) "." p)))

(defn- workspaces-moved
  "jj's index of a store's workspaces, `s` — its bytes as characters: protobuf, one {1: name, 2: path}
   for each — with each path as `move` answers it. Throws where it is not that."
  [s move]
  (let [fields (fn [s] (loop [i 0 out []]
                         (if (= i (count s))
                           out
                           (let [[n j] (loop [j (inc i) shift 0 n 0]
                                         (let [b (int (nth s j)) n (+ n (bit-shift-left (bit-and b 0x7f) shift))]
                                           (if (< b 0x80) [n (inc j)] (recur (inc j) (+ shift 7) n))))]
                             (when-not (= 2 (bit-and 7 (int (nth s i)))) (throw (ex-info "not an index of workspaces" {})))
                             (recur (+ j n) (conj out [(int (nth s i)) (subs s j (+ j n))]))))))
        field  (fn [[tag v]] (str (char tag)
                                  (loop [n (count v) out ""] (if (< n 0x80) (str out (char n)) (recur (quot n 0x80) (str out (char (+ 0x80 (rem n 0x80)))))))
                                  v))]
    (apply str (for [[tag v] (fields s)]
                 (field [tag (if (= 0x0a tag)
                               (apply str (for [[t p] (fields v)] (field [t (if (= 0x12 t) (latin1 (move (or (utf8 p) (throw (ex-info "not an index of workspaces" {}))))) p)])))
                               v)])))))

(def ^:private config-paths
  "What a line of a repository's settings holds that is not read as text is: an address on another
   machine as a remote is written, `host:/x` or `user@host:/x`, which is no path here; or, its groups,
   what a file URL puts before its path, and a path not written straight, with `.`, `..` or an empty name
   in it — as `git clone ../q` records one."
  (let [bent "(?:/(?=/)|/\\.\\.?(?=[/\\s\"']|$))"]
    (re-pattern (str "(?<![^\\s\"'=])(?!(?:gitdir|file|URL|Push|Pull):)(?:[^\\s\"'=/:@]+@)?(?:\\[[^\\]\\s]*\\]|[^\\s\"'=/:\\[\\]$!]+):/[^\\s\"']*"
                     "|(?<![^\\s\"'=!(\\[,:])(file:(?://(?:localhost)?)?)?(/(?!/)(?=[^\\s\"']*?" bent ")[^\\s\"']*)"))))

(defn- settings-line
  "The line `l` of a repository's settings with each path it names as it is here: one that is the
   whole value of a setting that is a path, no command, and not written straight, spaces and all, by `move` (path → where it is here, or nil); any other
   by `relocate`, clutch's relocator, but what `config-paths` says is not read as text."
  [relocate move l]
  (let [moved (fn [url p]
                (if (and url (str/includes? p "%"))
                  (try (some->> (move (.getPath (java.net.URI. (str "file://" p)))) (#(.toASCIIString (java.net.URI. nil nil % nil))))
                       (catch Exception _ nil))
                  (move p)))
        [_ pre url p post] (re-find #"(?i)^(\s*(?:(?:url|pushurl|path|worktree|hookspath|directory|\w*insteadof|\w*file)\s*=\s*|url:\s*)?\"?)(file://(?:localhost)?)?(/(?!/)[^#;]*?)(\"?\s*(?:[#;].*)?)$" l)]
    (if-let [p' (when (and p (re-find #"//|/\.\.?(/|$)" p)) (moved url p))]
      (str pre url p' post)
      (let [m (re-matcher config-paths l)]
        (loop [i 0 out ""]
          (if (.find m)
            (recur (.end m) (str out (relocate (subs l i (.start m)))
                                 (if-let [p (.group m 2)]
                                   (str (.group m 1) (or (moved (.group m 1) p) p))
                                   (.group m))))
            (str out (relocate (subs l i)))))))))

(defn- pointer-text
  "What `s`, the text of `f`, one of `repository-files` but jj's index, says once each path in it is as
   `here` (path as `f`'s directory writes it → where it is here, or nil) and `relocate` answer it. A file
   that is one path is read whole; a list of alternates by its lines, each as the objects directory
   writes it; the rest is settings."
  [f s relocate here]
  (let [n (str (fs/file-name f))
        parent (str (fs/file-name (fs/parent f)))
        lines (fn [g] (str/join "\n" (map g (str/split s #"\n" -1))))
        line (fn [l]
               ;; the one relative path of git's settings that git writes itself: a submodule's
               (let [[_ pre p post] (when (#{"config" "config.worktree"} n) (re-find #"(?i)^(\s*worktree\s*=\s*\"?)([^\s\"/~][^\"#;]*?)(\"?\s*)$" l))]
                 (if-let [p' (when p (here (fs/parent f) p))]
                   (str pre p' post)
                   (settings-line relocate (fn [p] (here nil p)) l))))]
    (cond
      (#{".git" "repo" "git_target" "gitdir" "commondir"} n)
      (let [[_ pre p post] (re-find (if (= ".git" n) #"(?s)\A(gitdir: )(.+?)([\r\n]*)\z" #"(?s)\A()(.+?)([\r\n]*)\z") s)]
        (if-let [p' (when p (here (fs/parent f) p))] (str pre p' post) s))

      (= "alternates" n)
      (lines (fn [l] (let [[_ q p post] (re-find #"^(\"?)([^\"#].*?)(\"?\r?)$" l)]
                       (cond (nil? p) l
                             (and (seq q) (str/includes? p "\\")) (relocate l)
                             :else (if-let [p' (here (fs/parent (fs/parent f)) p)] (str q p' post) l)))))

      ;; git reads what follows a # there as the branch
      (= "branches" parent)
      (let [[u frag] (str/split s #"(?=#)" 2)] (str (line u) frag))

      :else (lines line))))

(defn- tracked
  "What the repository of working copy `wc` says of the path `f` in it, asking git's index where `wc`
   holds a .git, jj's working-copy commit where it holds a .jj, both where it holds both: :yes where one
   tracks it, :no where none does, nil where one does not answer."
  [wc f]
  (let [rel  (str (fs/relativize wc f))
        asks (cond-> []
               (fs/exists? (fs/path wc ".git"))
               (conj ["git" "-c" "safe.directory=*" "-c" "core.fsmonitor=false" "--literal-pathspecs" "ls-files" "--" rel])
               (fs/exists? (fs/path wc ".jj"))
               (conj ["jj" "--ignore-working-copy" "file" "list" (str "root-file:" (pr-str rel))]))
        said (for [argv asks]
               (try (let [{:keys [exit out]} (apply launch/sh! {:dir (str wc) :timeout-ms vcs-write-ms} argv)]
                      (when (= 0 exit) (if (str/blank? out) :no :yes)))
                    (catch Exception _ nil)))]
    (cond (some #{:yes} said) :yes
          (and (seq said) (every? #{:no} said)) :no)))

(defn- writing!
  "Call `f`, which writes in the directory `p`: where that is refused, once more with its owner
   given leave to write there, which is taken back after."
  [p f]
  (try (f)
       (catch java.io.IOException e
         (let [was (try (fs/posix->str (fs/posix-file-permissions p)) (catch Exception _ (throw e)))]
           (when (= \w (nth was 1)) (throw e))
           (fs/set-posix-file-permissions p (str (subs was 0 1) "w" (subs was 2)))
           (try (f) (finally (fs/set-posix-file-permissions p was)))))))

(defn- put-in-place!
  "Have `make`, given a path beside `f`, make there what `f` is to be, and only then give it `f`'s name:
   whatever fails, `f` is whole, as it was or as it is to be. Throws, naming `f`, where that could not be done."
  [f make]
  (let [t (fs/path (fs/parent f) (str ".nido-" (random-uuid)))]
    (try (writing! (fs/parent f)
                   (fn [] (try (make t) (fs/move t f {:replace-existing true :atomic-move true})
                               (finally (fs/delete-if-exists t)))))
         (catch Exception e
           (throw (ex-info (str f " could not be written, so what the import copied does not all lead to where it lies now: "
                                (.getSimpleName (class e)) " " (ex-message e))
                           {:refused :not-relocated :file (str f)} e))))))

(defn- relocate-checkouts!
  "In every directory `moves` ({old directory → new}) carried here, however deep, rewrite what names a
   moved directory by its path: `repository-files`, so a worktree carried in still finds its repository
   here; and every symbolic link outside a working copy, so a session whose worktree is a link to the
   checkout still reaches it. One walk collects them all and changes nothing. A path written relative to where
   its file or link lay follows too, read from the source's own path of the directory it is in: `lay`
   ({directory here → there}, `code-plan`'s) where that is not the one it was copied from.

   Inside a working copy — below a carried directory that holds a .git or a .jj — a file or a link may be
   one a repository tracks, and a session's change would then hold it. So one is rewritten only where every
   working copy it is in says it does not track it (`tracked`), a link only where it is a session's worktree besides: it
   lies where one of `sessions` lay, or directly in one of `worktrees` (each named by the source's path).
   Not asked about is what lies in a .git, which none tracks; and the .jj of the very workspace, or the
   git directory its .git leads to, is rewritten where nobody answers. These go first, the outer before the inner: a repository answers only once it
   finds its parts. In nido's runtime a worktree is asked only where its repository is a registered
   project's: `projects` answers the registry those are read from, the imported home's own.

   No link is followed, and none written through: a repository's file that is one is left. A git
   directory's objects and a jj one's operations hold neither and are not read. Answers {:files :links
   :kept}: how many of each it rewrote, and {working copy → the links in it left leading to where a moved
   directory was}; and, where there are any, :left, [file or directory, why] for each that was left or
   could not be read. Throws at the first that could not be written (`put-in-place!`). Asks git and jj, by bounded calls."
  [moves & [{:keys [lay sessions worktrees projects]}]]
  (binding [launch/*projects* (or projects launch/*projects*)]
  (let [files (atom 0) links (atom 0) kept (atom (sorted-map)) left (atom [])
        at     (fn [ds] (into #{} (keep #(when % (or (moved-to moves %) %))) ds))
        [sessions worktrees] (map at [sessions worktrees])
        leave! (fn [f why] (swap! left conj [(str f) why]))
        trying (fn [f g] (try (g) (catch Exception e (leave! f (str (.getSimpleName (class e)) " " (ex-message e))) nil)))
        came  (sort-by (juxt (comp - count second) (comp - count first))
                       (for [[from to] moves :when (and (not= from to) (string? to) (not= "/" to) (fs/directory? to))] [from to]))
        roots (distinct (map second came))
        roots (remove (fn [d] (some #(str/starts-with? d (str % "/")) roots)) roots)
        ;; the moves as `enc` writes a path: {:relocate, :here (the path `t`, as something in the
        ;; directory `dir` writes it, written for here; nil where it holds)}
        reading (fn [enc]
                  (let [moves (into {} (for [[a b] moves] [(enc a) (if (string? b) (enc b) b)]))
                        ;; a relative path leads from where a directory really is, not from a link to it
                        real  (into {} (for [[_ to] came] [(enc to) (enc (fs/canonicalize to))]))
                        there (into {} (for [[from to] (reverse came)] [(enc to) (enc (get lay to from))]))]
                    {:relocate (clutch/relocator moves)
                     :here (fn [dir t]
                             (let [dir  (some-> dir str enc)
                                   t'   (if (str/starts-with? t "/")
                                          (moved-to moves (normal-path nil t))
                                          (when-let [d (and dir (moved-to there dir))]
                                            (let [dir (moved-to real dir)
                                                  to  (moved-to moves (normal-path d t))
                                                  to  (when to (or (moved-to real to) to))]
                                              (when (and to (not= to (normal-path dir t))) (path-from dir to)))))
                                   t'   (when t' (cond-> t' (and (str/ends-with? t "/") (not (str/ends-with? t' "/"))) (str "/")))]
                               (when (not= t t') t')))}))
        text  (reading str)
        raw   (delay (reading latin1))
        here  (:here text)
        ;; collected, by the walk alone
        inside  (atom ())              ; the working copies the walk is in, the innermost first
        found   (atom [])              ; [kind, path, the working copies it is in, the innermost first]
        found!  (fn [kind f] (swap! found conj [kind f @inside]))
        pointer (fn [f] (re-find repository-files (str f)))
        _ (doseq [d roots]
            (fs/walk-file-tree
             d {:pre-visit-dir (fn [d _]
                                 (cond (and (= "objects" (str (fs/file-name d)))
                                            (or (empty? @inside) (re-find #"/(\.git|\.jj/repo/store/git)(/|$)" (str (fs/parent d))))
                                            (own-of-a-repository? d)
                                            (git-directory? (fs/parent d)))
                                       (do (trying d #(doseq [in (cons d (when (fs/directory? (fs/path d "info") {:nofollow-links true}) [(fs/path d "info")]))
                                                               f  (fs/list-dir in)]
                                                         (cond (fs/sym-link? f) (found! :link f)
                                                               (and (pointer f) (fs/regular-file? f)) (found! :file f))))
                                           :skip-subtree)
                                       (re-find #"/\.jj/repo/(op_store|index|store/extra)$" (str d)) :skip-subtree
                                       :else (do (when (some #(fs/exists? (fs/path d %) {:nofollow-links true}) [".git" ".jj"])
                                                   (swap! inside conj (str d)))
                                                 :continue)))
                :post-visit-dir (fn [d e]
                                  (when e (leave! d (str "could not be read whole: " (.getSimpleName (class e)))))
                                  (when (= (str d) (first @inside)) (swap! inside rest)) :continue)
                :visit-file (fn [f ^java.nio.file.attribute.BasicFileAttributes at]
                              (cond (.isSymbolicLink at) (found! :link f)
                                    (and (.isRegularFile at) (pointer f)) (found! :file f))
                              :continue)
                :visit-file-failed (fn [f e] (leave! f (str "could not be read: " (.getSimpleName (class e)))) :continue)}))
        git?  (memoize git-directory?)
        ;; what `f`, a repository's own file, is to hold, a character for each byte; nil where it holds that
        text' (fn [f]
                (let [[_ in-git] (pointer f)
                      gd (when in-git (subs (str f) 0 (- (count (str f)) (count in-git) 1)))]
                  (when (and (own-of-a-repository? f) (or (nil? gd) (git? gd)))
                    (let [s  (String. ^bytes (fs/read-all-bytes f) "ISO-8859-1")
                          s' (if (= "index" (str (fs/file-name f)))
                               (workspaces-moved s (fn [p] (or (here (fs/parent (fs/parent f)) p) p)))
                               (if-let [t (utf8 s)]
                                 (latin1 (pointer-text f t (:relocate text) here))
                                 ;; one that is no UTF-8 whole: matched by its bytes, which are all kept
                                 (pointer-text f s (:relocate @raw) (:here @raw))))]
                      (when (not= s s') s')))))
        ;; the git directory in working copy `wc` that its .git, a file or a link, leads to
        led-to (memoize (fn [wc]
                          (let [g (fs/path wc ".git")
                                p (try (if (fs/sym-link? g) (str (fs/read-link g)) (second (re-find #"\A(?:gitdir: )(.+?)[\r\n]*\z" (slurp (str g))))) (catch Exception _ nil))]
                            (when p (or (here wc p) (normal-path wc p))))))
        ;; whether `f` is what the very working copy it lies in is found by: its workspace's .jj, its repository
        own?  (fn [f [wc]]
                (boolean (and wc (some #(str/starts-with? (str f) (str % "/"))
                                       (cond-> [] (own-of-a-repository? f) (conj (str wc "/.jj")) (led-to wc) (conj (led-to wc)))))))
        ;; why `f`, in the working copies `wcs`, is not to be touched; nil where it may be
        held  (fn [f wcs]
                (when-not (in-dot-git? f)
                  (let [said (map (juxt identity #(tracked % f)) wcs)
                        by   (fn [a] (some (fn [[wc t]] (when (= a t) wc)) said))]
                    (if-let [wc (by :yes)]
                      (str "tracked by " wc)
                      (when-let [wc (when-not (own? f wcs) (by nil))]
                        (str "in " wc ", which did not say whether it tracks it"))))))
        file! (fn [f wcs]
                (when-let [s' (trying f #(text' f))]
                  (if-let [why (held f wcs)]
                    (leave! f why)
                    (do (put-in-place! f (fn [t]
                                           (fs/write-bytes t (.getBytes ^String s' "ISO-8859-1"))
                                           (fs/set-posix-file-permissions t (fs/posix-file-permissions f))))
                        (swap! files inc)))))
        {fs* :file ls :link} (group-by first @found)
        ;; what a repository finds its parts by, before what it is asked about
        turn  (fn [[_ f wcs]] (cond (or (empty? wcs) (in-dot-git? f)) 0 (own? f wcs) (count wcs) :else Long/MAX_VALUE))]
    (doseq [[_ f wcs] (sort-by turn fs*)] (file! f wcs))
    (doseq [[_ f [wc :as wcs]] ls
            :let [t (here (fs/parent f) (str (fs/read-link f)))] :when t]
      (if (or (nil? wc) (in-dot-git? f)
              (and (or (sessions (str f)) (worktrees (str (fs/parent f)))) (nil? (held f wcs))))
        (do (put-in-place! f #(fs/create-sym-link % t)) (swap! links inc))
        (swap! kept update wc (fnil conj []) (str f))))
    (doseq [[_ f] ls :when (and (pointer f) (fs/regular-file? f) (trying f #(text' f)))]
      (leave! f "a link, and what it leads to is not written"))
    (cond-> {:files @files :links @links :kept @kept} (seq @left) (assoc :left @left)))))

(defn- dirs-to-checkouts
  "Every directory below `d`, down to a working copy's root (its .jj or .git), into which it does
   not look; a link is answered and not followed. So under a worktrees directory a session named
   `feat/x` is reached as one named `x` is."
  [d]
  (mapcat (fn [c]
            (cons c (when-not (or (fs/sym-link? c) (fs/exists? (fs/path c ".jj")) (fs/exists? (fs/path c ".git")))
                      (dirs-to-checkouts c))))
          (filter fs/directory? (fs/list-dir d))))

(defn- rekey-rebases!
  "Rename, under home `home`'s rebases/<project>/, every record kept for a working copy `moves`
   relocates to the name its reader looks for it under here: both kinds are named by a digest of the
   working copy's path, which relocating the text of files does not reach — session-change's record of
   its last rebase, the only thing naming the arc and the uncommitted edits it had before, and, under
   core/, the mark of a rebase the core was cut off in. A working copy is a moved directory itself, one directly in it, or one
   at any depth below one of `worktrees`, the projects' worktrees directories there; and it exists here.
   Answers how many it renamed."
  [home moves worktrees]
  (let [sha16  (fn [p] (subs (->> (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str p) "UTF-8"))
                                  (map #(format "%02x" (bit-and % 0xff)))
                                  (apply str))
                             0 16))
        record (fn [p] (str (fs/file-name p) "-" (sha16 p) ".edn"))
        mark   (fn [p] (str "core/" (java.util.UUID/nameUUIDFromBytes (.getBytes (str p) "UTF-8")) ".edn"))
        root   (fs/path home "rebases")
        n      (atom 0)]
    (doseq [pd (when (fs/directory? root) (fs/list-dir root)) :when (fs/directory? pd)
            [from to deep?] (concat moves (for [w worktrees :let [h (moved-to moves w)] :when h] [w h true]))
            :when (and (not= from to) (fs/directory? to))
            here (if deep?
                   (dirs-to-checkouts (fs/path to))
                   (cons (fs/path to) (filter fs/directory? (fs/list-dir to))))
            :let [there (str from (subs (str here) (count (str to))))
                  here  (str (fs/canonicalize here))]
            named [record mark]
            :let [f (fs/path pd (named there)) t (fs/path pd (named here))]
            :when (and (fs/exists? f) (not (fs/exists? t)))]
      (fs/move f t)
      (swap! n inc))
    @n))

(defn- legacy-home?
  "Whether machine directory `m` holds a home not yet adopted: the legacy home's own files at its
   root — its core, its project registry — rather than only homes/ and the machine's own records."
  [m]
  (and (fs/exists? m)
       (some #(fs/exists? (fs/path m %)) ["core" "projects.edn" "projects"])))

(defn- remote-of
  "A mothership on another machine as a verb's argument names it — {:host :home} — or nil."
  [v]
  (when (and (map? v) (:host v) (:home v)) {:host (str (:host v)) :home (str (:home v))}))

(defn- asked-mothership-refusal
  "Why the mothership `asked`, which an import of manifest `man` names (`remote-of`), cannot be the one
   its clutch phones on a machine whose mothership is `here` (`clutch/mothership`), or nil."
  [asked man here]
  (let [to (remote-of asked)]
    (cond
      (not (and to (not (str/blank? (:host to))) (str/starts-with? (:home to) "/")))
      (str ":mothership is {:host <ssh host> :home <its home there>}, not " (pr-str asked))
      (:mothership? man)
      (str (:clutch man) " was the mothership where it came from and phones no other: leave :mothership out")
      (and here (not= here [:remote to]))
      (str "this machine already has a mothership (" (pr-str here) "), which every clutch here phones: leave :mothership out"))))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :string] :string] :map]}
  cutover-casualties
  "The casualty record an import writes for the sessions registry `sessions` an export carried
   ({key entry}, the source's state/sessions.edn): every entry, its paths relocated by `moves`,
   held as a casualty of the move, a boot whose id names the export and which began at
   `exported-at` — so `session:revive` offers each session whose worktree is here and none of
   which came back up since. Pure."
  [sessions moves exported-at]
  (let [r (clutch/relocator moves)
        id (str "cutover-" (str/replace (str exported-at) #"[^0-9A-Za-z]" ""))]
    {:boot       {:id id :began-at (str exported-at) :cutover true}
     :casualties (vec (for [[_ e] (sort-by key sessions) :when (and (map? e) (string? (:instance-id e)))]
                        {:instance-id (:instance-id e)
                         :entry       (into {} (map (fn [[k v]] [k (if (string? v) (r v) v)])) e)}))
     :settled    #{}}))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string] :string] :string]}
  transcript-dir-name
  "The directory a Claude transcript of a session that ran in a moved directory is kept under here:
   `name` — Claude's name for the directory it ran in, each character not a letter or digit
   written `-` — with the longest prefix that names a key of `moves` ({old directory → new}),
   ending there or at a `-`, named for that key's new directory instead; `name` where none does.
   Pure."
  [moves name]
  (let [enc #(str/replace (str %) #"[^A-Za-z0-9]" "-")]
    (or (some (fn [[from to]]
                (let [e (enc from)]
                  (when (and (str/starts-with? name e)
                             (or (= (count name) (count e)) (= \- (nth name (count e)))))
                    (str (enc to) (subs name (count e))))))
              (sort-by (comp - count key) moves))
        name)))

(defn- same-file?
  "Whether files `a` and `b` hold the same bytes."
  [a b]
  (and (fs/regular-file? a) (fs/regular-file? b) (= (fs/size a) (fs/size b))
       (= -1 (java.nio.file.Files/mismatch (fs/path a) (fs/path b)))))

(defn- later?
  "Whether `a` was modified after `b`; of two modified at one instant, the longer."
  [a b]
  (let [ms   #(.toMillis (fs/last-modified-time % {:nofollow-links true}))
        size #(try (fs/size %) (catch java.io.IOException _ 0))]   ; a link whose target is not there
    (pos? (compare [(ms a) (size a)] [(ms b) (size b)]))))

(defn- set-aside!
  "Move `f` into directory `aside` under its own name, or, where one is there already, the first free
   `<name>.<n>`."
  [f aside]
  (fs/create-dirs aside)
  (let [nm (str (fs/file-name f))]
    (fs/move f (->> (cons nm (map #(str nm "." %) (iterate inc 2)))
                    (map #(fs/path aside %))
                    (remove #(fs/exists? % {:nofollow-links true}))
                    first))))

(defn- merge-transcripts!
  "Move everything under transcript directory `src` into `dst`, directories merged. Where both hold
   a file of one name with other bytes, the one modified last is kept there and the other set aside
   under `aside` (`set-aside!`); one byte-identical to `dst`'s stays in `src`, a copy. Answers how
   many files it set aside."
  [src dst aside]
  (reduce
   (fn [n f]
     (let [t    (fs/path dst (fs/file-name f))
           dir? #(fs/directory? % {:nofollow-links true})]
       (cond
         (not (fs/exists? t {:nofollow-links true})) (do (fs/move f t) n)
         (and (dir? f) (dir? t)) (+ n (merge-transcripts! f t (fs/path aside (fs/file-name f))))
         (same-file? f t) n
         (later? f t) (do (set-aside! t aside) (fs/move f t) (inc n))
         :else (do (set-aside! f aside) (inc n)))))
   0 (fs/list-dir src)))

(defn- relocate-transcripts!
  "Rename every transcript directory under `projects` (Claude's ~/.claude/projects, on the claude
   volume in the runtime) whose name `transcript-dir-name` moves, merging into one already there —
   an earlier try of the cutover's, whose clutch and whose host each went on since
   (`merge-transcripts!`) — so `claude --resume <id>` run from the moved directory finds the
   conversation it ran before the move, as it was last written. Answers {:moved directories
   :set-aside files}."
  [projects moves]
  (let [n (atom 0) aside (atom 0)]
    (doseq [d (when (fs/directory? projects) (fs/list-dir projects))
            :when (fs/directory? d)
            :let [nm (str (fs/file-name d)) to (transcript-dir-name moves nm)]
            :when (not= nm to)]
      (let [dst (fs/path projects to)]
        (if (fs/exists? dst)
          (do (swap! aside + (merge-transcripts! d dst (fs/path (fs/parent projects) transcripts-aside to)))
              (fs/delete-tree d))
          (fs/move d dst))
        (swap! n inc)))
    {:moved @n :set-aside @aside}))

(defn- runtime-moves
  "What an import into nido's runtime relocates besides the home and the checkouts: the source
   user's Claude and Codex directories, which the runtime holds at its containers' HOME
   (/nido/user) on the claude volume."
  [{:keys [source]}]
  (when (= "1" (System/getenv "NIDO_RUNTIME"))
    (let [uh (:user-home source) here (or (not-empty (System/getenv "HOME")) (System/getProperty "user.home"))]
      (when (and uh (not= uh here))
        {(str uh "/.claude") (str here "/.claude")
         (str uh "/.codex")  (str here "/.codex")}))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  import-cmd
  "`bb nido:clutch:import :from <dir> :claim <id> [:name <c>] [:band [lo hi]] [:projects {<p> <checkout> …}]
   [:declarations <dir>] [:mothership {:host :home}] [:remote-host <ssh host>]`: the step of `bb nido:runtime:import` that runs in a
   container of the clutch, refused unless handed as :claim what that verb took for this one import
   (`claim-import!`): that verb alone sees that one import writes at a time and that the old home was not
   used since its export. Run here a clutch another machine's
   `bb nido:clutch:export` wrote into `dir` (copied here whole). Its home is moved into this machine
   directory's homes/ — under its own name unless given another — every path its files and core
   store name under the source's home or a project's checkout or worktrees relocated to this
   machine's (`moves-for`; each checkout here is given, else the source's under this user's home),
   the clutch registered with its band and sources — as the mothership where it was one and this
   machine has none — its credentials stored in this machine's backend; its services are brought up as
   containers by the person (`bb nido:runtime:up`), as it says. With :mothership, a clutch that was none
   phones that one, on another machine, instead of the one its export names; one that cannot be is refused
   (`asked-mothership-refusal`). With :remote-host, the host this machine reaches the
   source by, an imported mothership lists the source machine as one whose clutches phone it home.
   A core on its Murmur log is carried whole and its rows relocated (`relocate-log!`). With
   :declarations (`declarations-dir`: the cutover's cutover/<clutch>, committed with nido's
   source), each project's session files there replace the carried ones and its
   projects-entries.edn is merged over projects.edn (`install-declarations!`), its playwright-mcp/
   placed in the machine directory where absent. In nido's runtime the person's carried agent files
   (the claude volume's ~/.claude and ~/.codex, nido-claude.json among them) have their paths
   relocated too. Every start failure the home carried is kept settled by the move, and intake
   starts halted (`cutover-child!`).
   With :copied ({directory there → directory here}, `code-plan`'s, which the runtime's import
   gives), what is named under each is relocated to where it was copied; with :lay ({directory here →
   there}, also its), a relative link in one is read from where it lay at the source. With :check true nothing is
   changed: it answers every refusal below that can be known from the manifest and this machine
   before the home and the checkouts are here, which is when the runtime's import asks it.
   Refused on a machine whose directory still holds a home not yet adopted, where the home or the
   name exists, for a band register! would refuse, for a checkout that does not exist here, and for
   a project whose session.edn (the declared one, else the carried one) still declares a kind the
   runtime retired (`declarations-refusal`).
   Once the home is moved here, and before its first bounded call, it records that home's operator
   where its store records none (`set-up!`), its calls confirmed against that store, so they run in
   its operator Enclosure with that Owner durable. Exits 1 on a refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:from :home :claim :remote-host :remote-machine :remote-volume :name :declarations})]
    (do
      (try
        (when (str/blank? (str (:claim opts)))
          (refuse! (str "this is a step of bb nido:runtime:import, which first sees that no other import of the clutch runs"
                        " and that its old home was not used since the export: run that (docs/reference/cutover.md)")))
        (let [from (some-> (:from opts) str fs/absolutize str)
              ;; the home: where the runtime's import streamed it (:home, on this machine volume),
              ;; else an export's own home/ (one written by an earlier release)
              ehome (or (some-> (:home opts) str) (some-> from (fs/path "home") str))
              _    (when-not (and from (fs/exists? (fs/path from "manifest.edn")))
                     (refuse! (str "name an export: :from <dir> holding manifest.edn, and its home streamed in (:home <dir>) or under home/ (bb nido:clutch:export)")))
              man  (edn/read-string (slurp (str (fs/path from "manifest.edn"))))
              m    (machine)
              nm   (or (some-> (:name opts) name) (:clutch man))
              band (or (:band opts) (:band man))
              decl (declarations-dir (:declarations opts))
              home (clutch/home-of m nm)
              resume? (moved-by? home man)
              check?  (true? (:check opts))
              adopted? (fs/exists? (clutch/clutches-file m))
              given (into {} (map (fn [[k v]] [(name k) (str v)])) (:projects opts))
              dirs  (into (sorted-map) (for [[pn {:keys [directory]}] (:projects man)]
                                         [pn (or (get given pn)
                                                 ;; in nido's runtime every checkout is on the code volume
                                                 (when (= "1" (System/getenv "NIDO_RUNTIME"))
                                                   (str "/nido/code/" (fs/file-name directory)))
                                                 (rebased-dir (get-in man [:source :user-home]) directory))]))]
          (when (and (not adopted?) (legacy-home? m))
            (refuse! (str m " holds a home not yet adopted — adopt it (bb nido:clutch:adopt), or move it aside, first")))
          ;; an empty home is one nido's runtime made ready for the clutch's user, never one in use;
          ;; one this export's own import already moved in (`moved-file`) is resumed past the move
          (when (and (fs/exists? home) (seq (fs/list-dir home)) (not resume?))
            (refuse! (str home " exists — an import of this export that failed before it moved the home in"
                          " left it: take it out (bb nido:runtime:down :clutch " nm " :volumes true, in the release image)"
                          " and run the import again")))
          (if resume?
            (println "import ·" nm "was moved in by an earlier run of this import, which did not finish: resuming after the move")
            (when-not (or check? (and ehome (fs/directory? ehome)))
              (refuse! (str "name an export: :from <dir> holding manifest.edn, and its home streamed in (:home <dir>) or under home/ (bb nido:clutch:export)"))))
          (when-let [missing (when-not check? (seq (for [[pn d] dirs :when (not (fs/directory? d))] (str pn " (" d ")"))))]
            (refuse! (str "no checkout here for " (str/join ", " missing) " — clone it, or name it with :projects {<p> <dir>}")))
          (when (and (:mothership? man) adopted? (clutch/mothership) (not (registered? nm)))
            (refuse! (str "this machine already has a mothership (" (pr-str (clutch/mothership)) ")")))
          (when-let [why (when (some? (:mothership opts))
                           (asked-mothership-refusal (:mothership opts) man (when adopted? (clutch/mothership))))]
            (refuse! why))
          (when (and decl (not (fs/directory? decl)))
            (refuse! (str "no declarations at " decl " — :declarations cutover/<clutch> (nido's source) or an absolute directory")))
          (when-let [why (when-not resume?
                           (declarations-refusal
                            (into {} (for [p (keys (:projects man))]
                                       [p (if check? (vec (get-in man [:projects p :retired-kinds]))
                                              (retired-kinds-in (session-edn-of ehome p)))]))
                            decl (vec (keys (:projects man)))))]
            (refuse! why))
          (when-not (registered? nm)
            (clutch/check-registration! {:name nm :band band :sources (set (:sources man))} m))
          (when (and check? (not (or (:mothership? man) (:mothership opts) (:remote-mothership man)
                                     (and adopted? (clutch/mothership)))))
            (println "import · NOTE" nm "was no mothership where it came from and becomes this machine's, the first clutch here:"
                     "to have it phone one on another machine, stop this and name it, :mothership {:host <ssh host> :home <its home there>}"))
          (if check?
          (println "import check ok ·" nm "can be imported here")
          (let [strs  (fn [m] (into {} (map (fn [[k v]] [(str k) (str v)])) m))
                moves (merge (runtime-moves man) (moves-for man home dirs (strs (:copied opts))))]
           (when-not resume?
            (fs/create-dirs (fs/parent home))
            (if (fs/exists? home)
              ;; made ready, empty, by nido's runtime (`nido.platform.runtime/prepare!`): moved
              ;; into, file by file — across filesystems where the export is bound into the runtime
              (doseq [f (fs/list-dir ehome)] (move-in! f (fs/path home (fs/file-name f))))
              (move-in! ehome home))
            ;; the staging directory the runtime's import streamed the home into, emptied by the move
            (when (and (:home opts) (= ".imports" (str (fs/file-name (fs/parent (fs/parent ehome))))))
              (fs/delete-tree (fs/parent ehome)))
            (println "import ·" (:clutch man) "moved to" home "(a run again resumes only once it is also relocated and registered)")
            (println "import · relocating the paths in the files under" (str home))
            (println "import · relocated" (relocate-files! home moves) "file(s)")
            (when-let [ss (some-> (fs/path from "sessions.edn") (as-> f (when (fs/exists? f) (edn/read-string (slurp (str f))))))]
              (let [rec (cutover-casualties ss moves (or (:exported-at man) (str (java.time.Instant/now))))
                    f   (fs/path home "casualties" (str (get-in rec [:boot :id]) ".edn"))]
                (fs/create-dirs (fs/parent f))
                (spit (str f) (pr-str rec))
                (println "import ·" (count (:casualties rec)) "session(s) of the old machine held for revive (nido session:revive)")))
            (println "import ·" (import-readings! from (str m)) "day(s) of fukan readings merged into this machine's")
            (println "import ·" (import-machine-dirs! from (str m)) "machine file(s) placed (playwright MCP configs)")
            (when decl
              (let [[installed skipped merged] (install-declarations! home decl)]
                (println "import · declarations from" decl "· session files of" (pr-str installed)
                         "· projects.edn entries merged for" (pr-str merged)
                         (if (seq skipped) (str "· not registered here, skipped: " (pr-str skipped)) ""))
                (when (fs/directory? (fs/path decl "playwright-mcp"))
                  (println "import ·" (import-declared-machine-dir! decl "playwright-mcp" (str m))
                           "declared playwright MCP file(s) placed where absent"))))
            (when (= "1" (System/getenv "NIDO_RUNTIME"))
              (let [uh (fs/path (or (System/getenv "HOME") (System/getProperty "user.home")))
                    {:keys [moved set-aside]} (relocate-transcripts! (fs/path uh ".claude" "projects") moves)]
                (println "import · renamed" moved "transcript director(ies) to the runtime's paths ·" set-aside
                         "transcript file(s) set aside, one of the same name modified later kept in place"
                         (if (pos? set-aside) (str "(under ~/.claude/" transcripts-aside "/, on the claude volume)") ""))
                (println "import · relocated" (relocate-agent-files! uh moves) "agent file(s) (~/.claude, ~/.codex, nido-claude.json)"))))
            ;; Its calls are the imported home's: set up once that home is here, and confirmed
            ;; against its store, never the machine directory's.
            (set-up! home {:home home :machine m})
            (binding [launch/*recorder* (store-recorder home)]
            (when-not resume?
              (let [ss (fs/path from "sessions.edn")
                    {:keys [files links kept left]}
                    (relocate-checkouts! moves {:lay (strs (:lay opts))
                                                :sessions (when (fs/exists? ss) (keep :project-dir (filter map? (vals (edn/read-string (slurp (str ss)))))))
                                                :worktrees (keep :worktrees (vals (:projects man)))
                                                ;; no clutch is registered yet: its own registry, moved in and relocated above
                                                :projects #(io/read-edn (str (fs/path home "projects.edn")))})]
                (println "import · relocated" files "checkout pointer(s) and" links "link(s)")
                (doseq [[wc ls] kept]
                  (println "import ·" (count ls) "link(s) inside" wc "left as they are, tracked there or not known to be a session's, though they lead to where a moved directory was:"
                           (str/join " " (map #(str (fs/relativize wc %)) ls))))
                (doseq [[f why] left]
                  (println "import · LEFT AS IT IS, and it may still name where a moved directory was:" f "—" why)))
              (println "import · renamed" (rekey-rebases! home moves (keep :worktrees (vals (:projects man)))) "rebase record(s) for the working copies' paths here")
              ;; `core.db` alone is no store a core of this release opens
              (when (fs/exists? (fs/path home "core" "murmur.db"))
                (println "import · relocated the log's rows" (pr-str (relocate-log! home moves)))))
            (let [c (if-let [c (registered? nm)] c (clutch/register! (cond-> {:name nm :band band :sources (set (:sources man))}
                                        ;; one that phoned a mothership on another machine keeps
                                        ;; phoning it, never made this machine's by coming first
                                        (and (not (:mothership? man)) (or (:mothership opts) (:remote-mothership man)))
                                        (assoc :remote-mothership (or (some-> (:mothership opts) remote-of)
                                                                      (:remote-mothership man))))
                                      m))]
              (println "import · registered" nm "band" (pr-str band) (if (:mothership? c) "as the mothership" ""))
              ;; from here a failure is resumed, never begun again: the home is in, relocated and
              ;; registered — a run that resumes acts for it (NIDO_HOME, `runtime-import-cmd`)
              (when-not resume? (mark-moved! home from man))
              (println "import ·" nm "is in, relocated and registered — from here a run again resumes")
              (when (and (:mothership? man) (not (:mothership? c)))
                (println "import · NOTE" nm "was the mothership where it came from, and is not one here"))
              (let [creds (into {} (for [svc (:secrets man)
                                         :let [f (fs/path from "secrets" svc)] :when (fs/exists? f)]
                                     [svc (whole-credential svc (slurp (str f)))]))]
                (cond
                  (seq creds)
                  (do (print (run-child! c "(require 'tasks.nido-clutch) (#'tasks.nido-clutch/store-secrets-child!)" (pr-str creds)))
                      (fs/delete-tree (fs/path from "secrets")))
                  ;; stored by the run this one resumes, which removed them from the export
                  (and resume? (seq (:secrets man)) (not (fs/exists? (fs/path from "secrets"))))
                  (println "import · the credentials were stored by the earlier run")
                  :else
                  (println "import · NOTE the export carries no credential: the clutch runs no work toward Notion, Slack, GitHub or Claude until they are stored (bb nido:runtime:carry-credentials, before the import)")))
              ;; before anything of the clutch runs: what the old machine kept failing is owed nothing
              ;; here, and intake waits for the person
              (print (run-child! c "(require 'tasks.nido-clutch) (#'tasks.nido-clutch/cutover-child!)" nil))
              (when-let [host (some-> (:remote-host opts) str)]
                (if (:mothership? c)
                  (do (clutch/add-remote! (cond-> {:host host :machine (or (some-> (:remote-machine opts) str)
                                                                            (get-in man [:source :machine]))}
                                            (:remote-volume opts) (assoc :volume (str (:remote-volume opts))))
                                          m)
                      (println "import · the clutches of" host (str "(" (or (some-> (:remote-machine opts) str) (get-in man [:source :machine]))
                                                                    (some->> (:remote-volume opts) (str ", volume ")) ")")
                               "phone this mothership"))
                  (println "import · :remote-host ignored —" nm "is not this machine's mothership")))
              (runtime-up! c)
              (println "import ok ·" nm "at" home))))))
        (catch clojure.lang.ExceptionInfo e
          (if (:refused (ex-data e))
            (do (println (str "import REFUSED · " (ex-message e))) (exit! 1))
            (throw e)))))))

(defn- code-volume-name
  "The name project `p`'s checkout goes under on the code volume, for an import of manifest `man`:
   the base name of the directory the export recorded for it, which is where the import looks for
   it (a project may be named apart from its checkout), else the project's name."
  [man p]
  (or (some-> (get-in man [:projects p :directory]) fs/file-name str not-empty) p))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] [:map-of :string [:maybe :string]]] :map]}
  code-plan
  "Where the runtime's import of manifest `man` copies each directory its :code names (`code`, {name
   dir}), decided before a byte of any is: {:copies [{:name :dir :to}] — :to the name under
   /nido/code — and :copied {dir /nido/code/<to>}}, which both copies them and relocates what the
   clutch's records name under them (`moves-for`), and, where a copy is not made from where the source
   had the directory, :lay {/nido/code/<to> the source's path of it}, and, where a project's default
   worktrees directory has no copy named and no recorded session in it, :uncopied [said …], one line
   each — whether it holds anything only the host the clutch left can see, where the preflight refuses
   for it (`tasks.nido-retire/code-gaps`); or {:refused [why …]}, one sentence each: two
   directories that would land in one place, never renamed apart; one directory named twice; a
   project whose checkout none is; and a directory whose recorded paths would point elsewhere than
   where its copy lies — a checkout, or a worktrees directory other than the one the project's
   session.edn names in the runtime. `declared` is the :worktrees-dir of each project the cutover's
   declarations replace the session.edn of ({project dir-or-nil}). A directory may be named by the path
   it had at the source instead, which goes under that path's base name: how one of another machine
   that lies elsewhere here is told. Refused too: a worktrees directory of which no copy is named,
   where a session of the clutch lay in it (the manifest's `:session-dirs`) or it is not the default
   beside its checkout. Pure."
  [{:keys [session-dirs] :as man} code declared]
  (let [code     (for [[p dir] code] [(name p) (str/replace (str dir) #"(?<=.)/+$" "")])
        projects (:projects man)
        ;; a name that is a path names the directory by where it lay at the source
        source   (fn [p] (when (str/starts-with? p "/") (str/replace p #"(?<=.)/+$" "")))
        copies   (vec (for [[p dir] code] {:name p :dir dir :to (code-volume-name man (if-let [s (source p)] (str (fs/file-name s)) p))}))
        at-of    (fn [{:keys [to]}] (str "/nido/code/" to))
        by-dir   (into {} (for [c copies] [(:dir c) (at-of c)]))
        ;; where the source had what is copied, which on another machine is not where it lies: by the
        ;; path it is named by, else a checkout by its base name, a worktrees directory by its project's
        recorded (into {} (concat
                           (for [[p {:keys [directory worktrees]}] projects
                                 {:keys [name to] :as c} copies
                                 [d mine?] [[directory (= to (code-volume-name man p))] [worktrees (= name (str p "-worktrees"))]]
                                 :when (and d mine? (nil? (moved-to by-dir d)))]
                             [d (at-of c)])
                           (for [c copies :let [s (source (:name c))] :when s] [s (at-of c)])))
        copied   (merge by-dir recorded)
        lay      (into {} (for [[d at] recorded] [at d]))
        lies     (fn [d] (or (moved-to copied d) d))
        place    (fn [p] (str "/nido/code/" (code-volume-name man p)))
        said     (fn [xs] (str/join " and " (sort xs)))
        ;; the worktrees no copy accounts for: nothing says where they went. A project may have made
        ;; none — then no session lay there, and the directory is only where the next would
        unnamed  (for [[p {:keys [directory worktrees]}] projects
                       :when (and worktrees (nil? (moved-to copied worktrees)))
                       :let [under? (fn [d] (or (= d worktrees) (str/starts-with? (str d) (str worktrees "/"))))]]
                   {:p p :dir worktrees :sessions (count (filter under? session-dirs))
                    :own? (not= worktrees (worktrees-of p directory nil nil))})
        lost?    (fn [{:keys [sessions own?]}] (or (pos? sessions) own?))
        refused
        (concat
         (for [{:keys [name dir]} copies :when (not (re-matches #"/[^']+" dir))]
           (str ":code names " (pr-str dir) " for " name ", not an absolute directory (without a quote in it)"))
         (for [[to cs] (sort-by key (group-by :to copies)) :when (next cs)]
           (str (said (for [c cs] (str (:name c) " (" (:dir c) ")"))) " would both be copied to /nido/code/" to))
         (for [[dir cs] (sort-by key (group-by :dir copies)) :when (next cs)]
           (str ":code names " dir " twice, as " (said (map :name cs))))
         (for [[to ps] (sort-by key (group-by place (keys projects)))
               :when (next (distinct (map #(get-in projects [% :directory]) ps)))]
           (str "the checkouts of the projects " (said (for [p ps] (str p " (" (get-in projects [p :directory]) ")")))
                " have one name, and both would be " to))
         (for [[p {:keys [directory]}] projects :when (and directory (not-any? #(= (place p) %) (vals copied)))]
           (str ":code names no checkout of project " p " (" directory ")"))
         (for [[p {:keys [directory]}] projects
               :let [at (some-> directory lies)] :when (and at (not= at directory) (not= at (place p)))]
           (str ":code copies the checkout of project " p ", " directory ", to " at ", and the clutch would look for it at " (place p)))
         (for [[p {:keys [worktrees worktrees-dir]}] projects
               :let [at    (some-> worktrees (as-> d (moved-to copied d)))
                     there (worktrees-of p (place p)
                                         (if (contains? declared p) (get declared p) (some-> worktrees-dir lies))
                                         "/nido/user")]
               :when (and at (not= at there))]
           (str "the worktrees of project " p ", " worktrees ", would lie at " at ", and its session.edn has the clutch look for them at " there))
         (for [{:keys [p dir sessions]} (filter lost? unnamed)]
           (str ":code names no copy of the worktrees of project " p ", " dir
                (if (pos? sessions) (str ", where the clutch has " sessions " session(s)") ", a directory of its own")
                " — name the directory that holds them by that path, {" (pr-str dir) " <directory>}"
                " (an empty one where there are none)")))
        uncopied (for [{:keys [p dir]} (remove lost? unnamed)]
                   (str "no copy of the worktrees of project " p ", " dir "; the export records no session there"
                        " — anything in it stays on the host the clutch left"))]
    (if (seq refused)
      {:refused (vec refused)}
      (cond-> {:copies copies :copied copied} (seq lay) (assoc :lay lay) (seq uncopied) (assoc :uncopied (vec uncopied))))))

(def ^:private agent-credentials
  "What of the person's agent directories an import never carries, by agent: the credential files
   — a container's agent is handed its token by env (`nido.platform.claude-accounts`)."
  {:claude [".credentials.json"] :codex ["auth.json"]})

(def agent-carried
  "What of the person's agent directories an import carries onto the claude volume, by agent, each
   an entry at the directory's top: the conversations a resume needs (~/.claude/projects) and the
   person's own setup — CLAUDE.md, skills, agents, commands, hooks, settings, plugins, keybindings;
   for Codex its config, instructions, rules, skills, prompts and plugins. The rest — Claude's
   background jobs, shell snapshots, history and caches, and all of Codex's sessions, databases and
   caches — stays on the host, and nothing in the runtime reads it (no ~/.claude or ~/.codex is
   mounted there: `history-of`)."
  {:claude ["projects" "CLAUDE.md" "skills" "agents" "commands" "hooks" "settings.json"
            "settings.local.json" "plugins" "keybindings.json"]
   :codex  ["AGENTS.md" "config.toml" "rules" "skills" "prompts" "plugins"]})

(defn ^{:malli/schema [:=> [:cat :map :keyword :string] [:vector :string]]}
  agent-dirs-in-argv
  "The argv that copies the person's `agent` (:claude or :codex) directory `dir` — a path the
   runtime's daemon can bind — onto clutch `settings`' claude volume, as its user, in a container
   removed once it ends: what `agent-carried` names — conversations, CLAUDE.md, skills, hooks,
   settings, plugins — never `agent-credentials`, merged into what the volume holds (another clutch's import may have
   carried some already). The directory it lies in is bound at its own path, so a link out of it
   (a skill or settings.json kept in a dotfiles checkout beside it) is copied as what it names; one
   whose target is not there is left behind, rsync naming it, as is one that vanishes meanwhile.
   Anything else rsync could not read or write is named (NOT COPIED), and the container exits 23. Sockets
   and devices are left behind, and whose group a file was."
  [{:keys [clutch image user volumes]} agent dir]
  (let [parent (str (or (fs/parent dir) dir))]
    [(or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker") "run" "--rm" "-u" user "--label" (str "nido.clutch=" clutch) "--label" "nido.role=import-agent-dirs"
     "--mount" (str "type=volume,src=" (:claude volumes) ",dst=/v")
     "--mount" (str "type=bind,src=" parent ",dst=" parent ",readonly")
     "--entrypoint" "sh" image "-c"
     (str "mkdir -p /v/" (name agent) " && e=$(mktemp) || exit 1; LC_ALL=C rsync -a --no-D --no-g --copy-unsafe-links"
          (apply str (map #(str " --exclude=/" %) (agent-credentials agent)))
          (apply str (map #(str " --include='/" % "' --include='/" % "/***'") (agent-carried agent)))
          " --exclude='/*'"
          " '" dir "/' /v/" (name agent) "/ 2> \"$e\"; r=$?; cat \"$e\" >&2; [ $r = 0 ] || [ $r = 24 ] || { [ $r = 23 ] && "
          ;; 23 is said of a link whose target is not there too, which is no loss
          "! grep -v -e '^symlink has no referent: ' -e '^file has vanished: ' -e '^rsync error: some files/attrs were not transferred' -e '^$' \"$e\""
          " | sed 's/^/NOT COPIED · /' | grep . >&2; } || exit $r")]))

(defn ^{:malli/schema [:=> [:cat :map :string] [:vector :string]]}
  claude-json-in-argv
  "The argv that copies the person's ~/.claude.json, `file` (a path the runtime's daemon can bind),
   onto clutch `settings`' claude volume as .claude/nido-claude.json, as its user, in a container
   removed once it ends. Claude Code rewrites that file at every start, so no container shares it:
   each copies it to its own HOME when it has none (the image's entrypoint, nido-home)."
  [{:keys [clutch image user volumes]} file]
  [(or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker") "run" "--rm" "-u" user "--label" (str "nido.clutch=" clutch) "--label" "nido.role=import-agent-dirs"
   "--mount" (str "type=volume,src=" (:claude volumes) ",dst=/v")
   "--mount" (str "type=bind,src=" file ",dst=/claude.json,readonly")
   "--entrypoint" "sh" image "-c" "mkdir -p /v/claude && cp /claude.json /v/claude/nido-claude.json"])

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  import-staging
  "Where on the machine volume the runtime's import streams clutch `clutch`'s home before
   `bb nido:clutch:import` moves it in, on the same volume, by renames: <machine>/.imports/<c>/home."
  [clutch]
  (str "/nido/machine/.imports/" clutch "/home"))

(defn- began-file
  "Where on the machine volume the runtime's import records, before it copies anything of clutch
   `clutch`, which export it copies: beside `import-staging`, taken away with it once the home is in."
  [clutch]
  (str "/nido/machine/.imports/" clutch "/began"))

(defn ^{:malli/schema [:=> [:cat fn? :string :map :string] :map]}
  volumes-hold
  "What clutch `nm`'s home on the machine volume and its code volume (`vols`) hold, read through a
   container of `image`, neither made where missing: {:home? :code? — whether anything is in each —
   :began the export (:exported-at) an import that did not finish was copying, or nil}. What the
   runtime makes ready, an empty home and the code volume's .ci-tmp, is nothing. Any answer but that
   throws: it says nothing of what they hold."
  [call image vols nm]
  (let [unread! (fn [r] (throw (ex-info (str "could not read what the volumes of " nm " hold: "
                                             (or (:message r) (str "exit " (:exit r) " " (str/trim (str (:err r))))))
                                        {:unread true})))
        there?  (fn [v] (let [r (call ["docker" "volume" "inspect" v] {:timeout-ms 60000})]
                          (cond (= 0 (:exit r)) true
                                (re-find #"(?i)no such volume" (str (:err r))) false
                                :else (unread! r))))
        mounts  (for [[k at] [[:machine "/nido/machine"] [:code "/nido/code"]]
                      :let [v (get vols k)] :when (there? v)
                      x ["--mount" (str "type=volume,src=" v ",dst=" at ",readonly")]]
                  x)]
    (if (empty? mounts)
      {:home? false :code? false :began nil}
      (let [r (call (-> ["docker" "run" "--rm" "--label" "nido.role=import-check" "-u" "0"]
                        (into mounts)
                        (into ["--entrypoint" "sh" image "-c"
                               (str "any() { [ -d \"$1\" ] || { echo none; return; }; l=$(ls -A \"$1\") || exit 5; "
                                    "l=$(printf '%s\\n' \"$l\" | grep -vx -e .ci-tmp -e ''); [ -n \"$l\" ] && echo some || echo none; }; "
                                    "echo \"home $(any /nido/machine/homes/" nm ")\"; echo \"code $(any /nido/code)\"; "
                                    "echo \"began $(cat " (began-file nm) " 2>/dev/null)\"; echo read")]))
                    {:timeout-ms 120000})
            said (into {} (map (fn [l] (let [[k v] (str/split l #" " 2)] [k (str v)]))) (str/split-lines (str (:out r))))]
        (if (and (= 0 (:exit r)) (contains? said "read") (every? #{"some" "none"} [(said "home") (said "code")]))
          {:home? (= "some" (said "home")) :code? (= "some" (said "code")) :began (not-empty (str/trim (str (said "began"))))}
          (unread! r))))))

(defn ^{:malli/schema [:=> [:cat :string :map :string] [:maybe :string]]}
  held-refusal
  "Why an import of the export `exported-at` into a clutch `nm` whose volumes hold `held`
   (`volumes-hold`), no import having finished moving a home in there, is refused, or nil: a home, or
   code this export's own import did not begin to copy, is another's, and copying over it would lose
   it. Pure."
  [exported-at {:keys [home? code? began]} nm]
  (let [mine? (and began (= began exported-at))
        out   (str "get out what only it holds, then remove it (docs/reference/cutover.md, The way back: back · code,"
                   " then back · remove; bb nido:runtime:down :clutch " nm " :volumes true, in the release image), and run this again")]
    (cond
      (and home? mine?)
      (str "an earlier run of this import failed while it moved the home of " nm " in, which cannot be taken up again:"
           " take out what it made (bb nido:runtime:down :clutch " nm " :volumes true, in the release image), and run this again")
      home?
      (str "the runtime's machine volume holds a home of " nm " that no import moved in: this would overwrite it — " out)
      (and code? (not mine?))
      (str "the code volume of " nm " holds code this import did not put there: this would overwrite it — " out))))

(defn ^{:malli/schema [:=> [:cat fn? :string :string :string :string] :map]}
  claim-import!
  "Take clutch `nm` for one import, of the export at `from`, run in container `holder`, before anything of
   it is written: {:id …}, to be removed once the import ends, or {:refused why}. The claim is a container
   of `image` that never runs, by a name only one can have, labelled with who holds it. One whose holder
   no longer runs was left by an import cut off: it is taken away and taken over, removed by its id, so that
   of two that find it one takes it. A container an import cut off left copying refuses too: it still
   writes. Any answer of the runtime that says neither refuses."
  [call image nm from holder]
  (let [n     (str "nido-" nm "-importing")
        gone? #(re-find #"(?i)no such (container|object)" (str (:err %)))
        words #(str/split (str/trim (str (:out %))) #" ")
        look  (fn [id] (call ["docker" "inspect" "--type" "container" "-f" "{{.State.Running}} {{.Id}} {{.Name}}" id] {:timeout-ms 60000}))
        bad   (fn [what r] {:refused (str what ": " (or (:message r) (str/trim (str (:err r))) (str "exit " (:exit r)))
                                          " — nothing was changed; run this again once the runtime answers")})
        me    (look holder)
        [up id nme] (words me)]
    (if-not (and (= 0 (:exit me)) (= "true" up) id)
      (bad (str "could not tell which container this import runs in (" holder "), by which another would know it runs") me)
      (loop [tries 3]
        (let [r (call ["docker" "create" "--name" n "--network" "none" "--label" (str "nido.clutch=" nm) "--label" "nido.role=import-claim"
                       "--label" (str "nido.import.holder=" id) "--label" (str "nido.import.by=" nme " " from)
                       "--entrypoint" "true" image]
                      {:timeout-ms 60000})]
          (cond
            (= 0 (:exit r))
            (let [mine (str/trim (last (str/split-lines (str (:out r)))))
                  ps   (call ["docker" "ps" "--filter" (str "label=nido.clutch=" nm) "--format" "{{.Label \"nido.role\"}} {{.Names}}"] {:timeout-ms 60000})
                  busy (for [l (str/split-lines (str (:out ps))) :let [[role c] (str/split l #" ")]
                             :when (#{"copy-in" "import" "import-home" "import-check" "import-agent-dirs"} role)]
                         c)
                  why  (cond (not= 0 (:exit ps)) (:refused (bad (str "could not tell what runs of " nm) ps))
                             (seq busy) (str "an import of " nm " that was cut off left " (str/join ", " busy)
                                             " running, which still writes: wait until it ends, then run this again"))]
              (if why
                (do (call ["docker" "rm" mine] {:timeout-ms 60000}) {:refused why})
                {:id mine}))

            (not (re-find #"(?i)already in use" (str (:err r)))) (bad (str "could not take " nm " for this import") r)
            (zero? tries) (bad (str "could not take " nm " for this import") r)

            :else
            (let [c (call ["docker" "inspect" "--type" "container" "-f"
                           "{{.Id}} {{index .Config.Labels \"nido.import.holder\"}} {{index .Config.Labels \"nido.import.by\"}}" n]
                          {:timeout-ms 60000})
                  [cid hid & by] (words c)
                  h (when (and (= 0 (:exit c)) (seq hid)) (look hid))]
              (cond
                (gone? c) (recur (dec tries))
                (nil? h)  (bad (str "could not read who holds " n) c)
                (and (= 0 (:exit h)) (= "true" (first (words h))))
                {:refused (str "another import of " nm " runs, in the container " (subs (str (first by)) (if (str/starts-with? (str (first by)) "/") 1 0))
                               ", of the export " (str/join " " (rest by)) ": two would write over each other. Wait until it ends, then run this again")}
                (or (gone? h) (= 0 (:exit h)))
                (do (call ["docker" "rm" cid] {:timeout-ms 60000}) (recur (dec tries)))
                :else (bad (str "could not tell whether the import that holds " n " still runs") h)))))))))

(defn- home-checks
  "The shell that refuses, before a byte of the home is written, one a service of clutch `clutch`
   ran on since its export (`trace-lines`), and a machine volume with less free than `need` bytes and
   a tenth more once what a stream that failed left there is removed: [ran short], each a command
   that exits non-zero, saying why. Pure."
  [clutch need]
  [(str "( cd /nido/from-home && stat -c '%n %s %Y' " (str/join " " (mapcat service-traces roles)) " 2>/dev/null; true ) "
        "| cmp -s - /nido/export/home-traces.txt || { echo \"runtime:import REFUSED · a service of " clutch
        " ran on its old home since it was exported, so the copy may miss what it wrote: stop it, and export again\" >&2; exit 4; }; ")
   (str "rm -rf '" (import-staging clutch) "' || exit $?; "
        "free=$(df -Pk /nido/machine | awk 'NR==2{print $4*1024}'); need=" (or need 0) "; "
        "echo \"runtime:import · the home: $((need/1048576)) MiB to write, $((free/1048576)) MiB free on the machine volume\"; "
        "[ \"$free\" -gt $((need + need/10)) ] || { echo \"runtime:import REFUSED · the machine volume has too little free for the home\" >&2; exit 3; }; ")])

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string] :string [:maybe :int] [:sequential :string]] [:vector :string]]}
  sources-argv
  "The argv that asks, before anything is copied, whether the import can read all it copies: a
   container removed once it ends that binds, read-only, each of `sources` (absolute paths of the
   runtime's machine — one that is missing keeps it from starting, and the runtime names it) and the
   home, and makes `home-checks`; then writes on the machine volume which export's import begins
   (`began-file`), so that its own second run is known from a clutch already there. Pure."
  [{:keys [clutch image user volumes]} from-home export need sources]
  (let [[ran short] (home-checks clutch need) b (began-file clutch)]
    (-> [(or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker") "run" "--rm" "-u" user "--label" (str "nido.clutch=" clutch)
         "--label" "nido.role=import-check"]
        (into (mapcat (fn [i src] ["--mount" (str "type=bind,src=" src ",dst=/nido/sources/" i ",readonly")])
                      (range) sources))
        (into (when from-home ["--mount" (str "type=bind,src=" from-home ",dst=/nido/from-home,readonly")]))
        (into ["--mount" (str "type=bind,src=" export ",dst=/nido/export,readonly")
               "--mount" (str "type=volume,src=" (:machine volumes) ",dst=/nido/machine")
               "--entrypoint" "sh" image "-c"
               (str (when from-home (str ran short)) "mkdir -p \"$(dirname " b ")\" && printf %s \"$1\" > " b)
               "sh"]))))

(defn ^{:malli/schema [:=> [:cat :map :string :string [:maybe :int]] [:vector :string]]}
  home-in-argv
  "The argv that streams the home an export names (`from-home`, a path the runtime's daemon can
   bind, read-only) onto clutch `settings`' machine volume at `import-staging`, as its user, in a
   container removed once it ends: rsync from where the home lies, with the export's filter (what
   is left behind, and the history left on the host — `stream-filter`) and then the logs of
   Attempts ended lately it carries all the same (`carried-logs`), both read from the export
   `export` (bound read-only). What a stream that failed left there is removed first, so it is not
   counted as used; then refused, before anything is written, where the machine volume has less free
   than `need` bytes and a tenth more. Refused too, before and once it is copied, where what the
   clutch's services last wrote there is no longer what the export found (`trace-lines`): one ran
   since, and the copy may miss what it wrote. Pure."
  [{:keys [clutch image user volumes]} from-home export need]
  (let [st  (import-staging clutch)
        [ran short] (home-checks clutch need)]
    [(or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker") "run" "--rm" "--name" ((requiring-resolve 'nido.platform.runtime/short-name) clutch "import-home") "-u" user "--label" (str "nido.clutch=" clutch)
     "--label" "nido.role=import-home"
     "--mount" (str "type=bind,src=" from-home ",dst=/nido/from-home,readonly")
     "--mount" (str "type=bind,src=" export ",dst=/nido/export,readonly")
     "--mount" (str "type=volume,src=" (:machine volumes) ",dst=/nido/machine")
     "--entrypoint" "sh" image "-c"
     (str ran short
          "mkdir -p '" st "' && "
          "rsync -a --exclude-from=/nido/export/home-filter.txt /nido/from-home/ '" st "/'; r=$?; "
          "[ $r = 0 ] || [ $r = 24 ] || exit $r; "
          "rsync -a --files-from=/nido/export/home-recent-logs.txt /nido/from-home/ '" st "/'; r=$?; "
          "[ $r = 0 ] || [ $r = 24 ] || exit $r; " ran "true")]))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:map-of :string :string]]]}
  history-of
  "The history a clutch imported from manifest `man` reads in nido's runtime through read-only
   mounts ({name host-path}, `nido.platform.runtime`'s :history): each of
   `nido.platform.launch/history-trees` of the old home it streamed from — its Attempts' and its
   runs' logs — that the export found there (:history-trees), as the exact directory it is. Nothing
   else of the old home, and nothing of the person's ~/.claude or ~/.codex: what of those is read
   is copied (`agent-carried`). Nil where there is none. Pure."
  [man]
  (when-let [fh (some-> (:from-home man) str)]
    (not-empty (into (sorted-map)
                     (for [[n rel] launch/history-trees
                           :when (some #{n} (:history-trees man (keys launch/history-trees)))]
                       [n (str fh "/" rel)])))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  history-drop-cmd
  "`bb nido:runtime:history:drop :clutch <c> [:names [jobs runs]]` — run like `bb nido:runtime:up`,
   in the release image with the runtime's own socket mounted: stop clutch `c` reading the history
   its cutover left on the host (`nido.platform.runtime/drop-history!`) — the names given, else all
   of it. Its gate and role containers are made again without those mounts, as an upgrade makes
   them (the core takes its running turns back); from then on the host directories dropped are read
   by nothing of nido's, and the person may delete them. Old Attempts' and runs' logs read from
   there read as absent. Exits 1 where the clutch has no core or a step fails."
  [& args]
  (let [[_ o] (task-args/split-args args #{:clutch})
        fail! (fn [& m] (binding [*out* *err*] (apply println "runtime:history:drop REFUSED ·" m)) (exit! 1))]
    (when-not (= "1" (System/getenv "NIDO_RUNTIME"))
      (fail! "run it in the release image with the runtime's socket mounted, as bb nido:runtime:up"))
    (let [c  (or (some-> (:clutch o) name) (fail! "name the clutch: :clutch <c>"))
          names-of (requiring-resolve 'nido.platform.runtime/names)
          inspect (requiring-resolve 'nido.platform.runtime/inspect)
          settings-of (requiring-resolve 'nido.platform.runtime/settings-of)
          call (fn [argv opts] (launch/call! argv opts))
          settings (binding [launch/*bootstrapping* true]
                     (settings-of (inspect call (:core (names-of c)))))
          _ (when-not settings (fail! "no core of" c "on this runtime to read its history from"))
          drop (some->> (:names o) (map name) vec)
          _ (when (empty? (:history settings)) (fail! c "reads no history"))
          _ (when-let [bad (seq (remove (set (keys (:history settings))) drop))]
              (fail! c "reads no history named" (str/join ", " bad) "— it reads" (str/join ", " (keys (:history settings)))))
          did (try (binding [launch/*bootstrapping* true]
                     ((requiring-resolve 'nido.platform.runtime/drop-history!) call settings drop))
                   (catch clojure.lang.ExceptionInfo e (fail! (ex-message e))))]
      (doseq [{:keys [name did]} did] (println (str "  " name ": " (clojure.core/name did))))
      (println "runtime:history:drop ok ·" c "no longer reads"
               (str/join ", " (for [[k v] (:history settings) :when (or (empty? drop) (some #{k} drop))] (str k " (" v ")")))
               "— nothing of nido's reads it now; delete it on the host when you will"))))

(defn- why-ended
  "Why a call that answered `r` (`launch/call!`), and did not exit 0, ended."
  [r]
  (cond (:timed-out r) "it was ended at its deadline"
        (:exit r)      (str "exit " (:exit r))
        :else          (or (:message r) "it did not start")))

(defn- clear-left!
  "Take away what an import of clutch `nm` that was interrupted left under container `name`, and is
   labelled that clutch's: one that has ended, or, with `running?`, any. Answers :running where one is
   left because it still runs, else nil."
  [call nm name running?]
  (let [[up c] (some-> (call ["docker" "inspect" "-f" "{{.State.Running}} {{index .Config.Labels \"nido.clutch\"}}" name] {:timeout-ms 60000})
                       :out str str/trim (str/split #" "))]
    (when (= nm c)
      (if (and (= "true" up) (not running?))
        :running
        (do (call ["docker" "rm" "-f" name] {:timeout-ms 60000}) nil)))))

(def ^:private core-serves-ms
  "How long an import waits for the core it brought up to serve: it folds its whole log first."
  600000)

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  runtime-import-cmd
  "`bb nido:runtime:import :from <dir> :user <uid:gid> :zone <zone> [:image sha256:<id>] [:port <p>] [:name <c>]
   [:declarations cutover/<c>] [:code {<p> <dir> …}] [:claude <dir>] [:claude-json <file>]
   [:codex <dir>] [:mothership {:host :home}] [:remote-host <h> :remote-machine <m> :remote-volume <v>]
   [:volumes <spec>]` — the cutover, run like `bb nido:runtime:up` in the release image with the
   runtime's own socket mounted and `dir` (an export, `bb nido:clutch:export`) bound at the same
   path. One import of a clutch runs at a time (`claim-import!`). All that can refuse it is asked before a byte is copied: where each directory :code names
   goes, and that the clutch will look for it there (`code-plan`); that the volumes hold nothing
   another put there (`volumes-hold`, `held-refusal`); that the import itself would take the export
   (`import-cmd`'s :check); and that each source is there, the home unused since its export and the
   volume with room for it (`sources-argv`). Then: make the clutch's volumes ready, copy each directory :code names (a path the runtime's
   daemon can bind) onto the code volume under its name — a project's checkout as <p>, its
   worktrees as <p>-worktrees — copy what `agent-carried` names of the person's ~/.claude and
   ~/.codex (:claude, :codex), never their credential files, onto the claude volume
   (`agent-dirs-in-argv`), and their ~/.claude.json (:claude-json) beside them as nido-claude.json
   (`claude-json-in-argv`); stream the home from where it lies onto the machine volume
   (`home-in-argv`); run the import in a container of the clutch — its home placed on the machine
   volume, registered in the machine's clutches.edn, its paths relocated to the runtime's, its
   credentials stored, the declarations :declarations names installed (`import-cmd`) — have a container
   of the release that will run make what the board goes on from, over that home as its core will see it
   (`nido.core.release/make-readings!`; where it cannot be made that is said, and the core makes it as it
   runs) — and only then bring the clutch up (`nido.platform.runtime/up!`), mounting read-only the history the old
   home keeps (`history-of`). :zone is the zone the clutch runs in from then on, the host's as the
   person's shell reads it (`nido.platform.runtime/zone-arg`), and none named is refused before anything
   is made. Its dashboard port is its band's first unless given; its volumes are
   :volumes, else NIDO_RUNTIME_VOLUMES, else the runtime's own. Run again after a failure that came
   once the import had moved the home in, it resumes after the move (`moved-file`): nothing is
   copied or streamed again. Each repository copied is read before anything goes on
   (`nido.platform.runtime/read-copied-argv`), and the import ends well only once the core answers that
   it serves (`nido.platform.runtime/await-core`). Exits 1 where a step fails."
  [& args]
  (let [[_ o] (task-args/split-args args #{:from :user :image :name :zone :remote-host :remote-machine :remote-volume :volumes :claude :claude-json :codex :declarations})
        claim (atom nil)
        ;; one cut off before it lets go leaves a claim whose holder is gone, which the next takes over
        let-go! (fn [] (when-let [id @claim] (reset! claim nil) (launch/call! ["docker" "rm" id] {:timeout-ms 60000})))
        fail! (fn [& m] (binding [*out* *err*] (apply println "runtime:import REFUSED ·" m)) (let-go!) (exit! 1))]
    (when-not ((requiring-resolve 'nido.platform.enclosure.container/runtime?))
      (fail! "run it in the release image with the runtime's socket mounted, as bb nido:runtime:up"))
    (let [from (some-> (:from o) str)
          _    (when-not (and from (fs/exists? (fs/path from "manifest.edn")))
                 (fail! "name an export bound at the same path: :from <dir> holding manifest.edn"))
          man  (edn/read-string (slurp (str (fs/path from "manifest.edn"))))
          nm   (or (some-> (:name o) str) (:clutch man))
          user (some-> (:user o) str)
          _    (when-not (and user (re-matches #"\d+:\d+" user)) (fail! "name the clutch's user: :user <uid>:<gid>"))
          port (or (some-> (:port o) str parse-long) (first (:band man)) 8800)
          vols ((requiring-resolve 'nido.platform.enclosure.container/volumes)
                (or (some-> (:volumes o) str) (not-empty (System/getenv "NIDO_RUNTIME_VOLUMES"))) nm)
          ;; the release by its content, fixed before anything runs from it
          {:keys [image release]}
          (binding [launch/*bootstrapping* true]
            (try (let [ask (fn [argv opts] (launch/call! argv opts))]
                   ((requiring-resolve 'nido.platform.runtime/pinned-settings) ask
                    {:image ((requiring-resolve 'nido.platform.runtime/bootstrap-image) ask (some-> (:image o) str not-empty)
                             (or (System/getenv "HOSTNAME") (.getHostName (java.net.InetAddress/getLocalHost))))}))
                 (catch clojure.lang.ExceptionInfo e (fail! (ex-message e)))))
          settings (binding [launch/*bootstrapping* true]
                     (try ((requiring-resolve 'nido.platform.runtime/settled-zone) (fn [argv opts] (launch/call! argv opts))
                           (cond-> {:release release :clutch nm :image image :user user :port port :volumes vols
                                    :zone (some-> (:zone o) str)}
                             (history-of man) (assoc :history (history-of man))))
                          (catch clojure.lang.ExceptionInfo e (fail! (ex-message e)))))
          marked? (= (:exported-at man)
                     (try (:exported-at (edn/read-string (slurp (str (fs/path from moved-file))))) (catch Exception _ ::none)))
          prepare! (requiring-resolve 'nido.platform.runtime/prepare!)
          import-argv (requiring-resolve 'nido.platform.runtime/import-argv)
          copy-in-argv (requiring-resolve 'nido.platform.runtime/copy-in-argv)
          up! (requiring-resolve 'nido.platform.runtime/up!)
          ensure-signer! (requiring-resolve 'nido.platform.runtime/ensure-signer!)
          call (fn [argv & [{:keys [said]}]]
                 (let [r (launch/call! argv {:timeout-ms 14400000 :out :inherit :err :inherit})]
                   (when-not (= 0 (:exit r))
                     (fail! (str/join " " (take 4 argv)) "failed:" (why-ended r) (if (and said (= 23 (:exit r))) (str "— " said) "")))
                   r))
          ;; one import of a clutch at a time, from before what is there is looked at
          _    (binding [launch/*bootstrapping* true]
                 (let [{:keys [id refused]} (claim-import! (fn [argv opts] (launch/call! argv opts)) image nm from
                                                           (or (not-empty (System/getenv "HOSTNAME"))
                                                               (.getHostName (java.net.InetAddress/getLocalHost))))]
                   (when refused (fail! refused))
                   (reset! claim id)))
          ;; asked before anything of the clutch is made or copied, so a refusal leaves nothing up
          ;; and overwrites nothing
          held (binding [launch/*bootstrapping* true]
                 (try (volume-moved-at (fn [argv opts] (launch/call! argv opts)) image (:machine vols) nm)
                      (catch clojure.lang.ExceptionInfo e
                        (if (:unread (ex-data e))
                          (fail! (ex-message e) "— nothing was changed; run this again once the runtime answers")
                          (throw e)))))
          standing (import-standing (str (:exported-at man)) marked? held)
          ;; an earlier run of this import moved the home in and failed after: resumed from there —
          ;; nothing is copied or streamed again
          resume? (= :resume standing)
          ask  (fn [argv opts] (launch/call! argv opts))
          decl (declarations-dir (:declarations o))
          plan (code-plan (assoc man :session-dirs
                                 (when (fs/exists? (fs/path from "sessions.edn"))
                                   (keep :project-dir (filter map? (vals (edn/read-string (slurp (str (fs/path from "sessions.edn")))))))))
                          (:code o)
                          (into {} (for [[p d] (declared-projects decl)]
                                     [p (try (some-> (edn/read-string (slurp (str (fs/path d "session.edn")))) :worktrees-dir str)
                                             (catch Exception e (fail! (str (fs/path d "session.edn")) "does not read:" (ex-message e))))])))
          _    (when (and (= :fresh standing) (:refused plan))
                 (fail! (str/join "; " (:refused plan)) "— nothing was copied"))
          sources (vec (concat (map :dir (:copies plan)) (keep #(some-> (get o %) str) [:claude :codex :claude-json])))
          import-args (cond-> [":name" nm ":claim" (str @claim)]
                        (:from-home man) (into [":home" (import-staging nm)])
                        (seq (:copied plan)) (into [":copied" (pr-str (:copied plan))])
                        (seq (:lay plan)) (into [":lay" (pr-str (:lay plan))])
                        (:declarations o) (into [":declarations" (str (:declarations o))])
                        (:mothership o) (into [":mothership" (pr-str (:mothership o))])
                        (:remote-host o) (into [":remote-host" (str (:remote-host o))])
                        (:remote-machine o) (into [":remote-machine" (str (:remote-machine o))])
                        (:remote-volume o) (into [":remote-volume" (str (:remote-volume o))]))]
      (binding [launch/*bootstrapping* true]
        (case standing
          :stale
          (fail! (str from " records its home as moved in, but the runtime's machine volume holds no home of " nm
                      " moved in by an import — the way back's removal took it out. A later try starts from a"
                      " fresh export, of a host retired again: rm -rf " from ", then step 3 again"))
          :held
          (fail! (str "the runtime holds clutch " nm " already, moved in by the export of " held
                      ": this import would overwrite its code, ledgers and sessions. Get out what only it holds,"
                      " then remove it (docs/reference/cutover.md, The way back: back · code, then back · remove), and run this again"))
          nil)
        (when (= :running (clear-left! ask nm (str "nido-" nm "-core-import") false))
          (fail! (str "an import of " nm " still runs, in the container nido-" nm "-core-import: wait until it ends, then run this again")))
        (when-not resume?
          (when-let [why (held-refusal (str (:exported-at man))
                                       (try (volumes-hold ask image vols nm)
                                            (catch clojure.lang.ExceptionInfo e
                                              (if (:unread (ex-data e))
                                                (fail! (ex-message e) "— nothing was changed; run this again once the runtime answers")
                                                (throw e))))
                                       nm)]
            (fail! why)))
        (println "runtime:import ·" (:clutch man) "as" nm "from" from)
        (when-not resume?
          (doseq [u (:uncopied plan)] (println "runtime:import ·" u)))
        (prepare! (fn [argv opts] (launch/call! argv opts)) settings)
        (when-not resume?
          (call (import-argv settings from (into import-args [":check" "true"])))
          (call (conj (sources-argv settings (some-> (:from-home man) str) from (:home-bytes man) sources) (str (:exported-at man)))))
        ;; the import runs jj on the checkouts it relocates, and what jj writes there is signed
        (let [k (try (ensure-signer! (fn [argv opts] (launch/call! argv opts)) settings)
                     (catch clojure.lang.ExceptionInfo e (fail! (ex-message e))))]
          (println (str "runtime:import · signer " (:name k) " signs"
                        (when (:made? k) " with a new key (an export carries none)")
                        "; add its public half to GitHub as a SIGNING key, never an authentication key: " (:public k))))
        (when resume?
          (println "runtime:import · an earlier run moved the home in and did not finish: resuming after the move — nothing is copied again"))
        (when-not resume?
        ;; each named directory onto the code volume where the import looks for it (`code-plan`)
        (doseq [{:keys [dir to]} (:copies plan)]
          (println (str "runtime:import · copying " dir " → /nido/code/" to))
          (call (copy-in-argv settings dir to)))
        ;; what was copied while something wrote it is found here, not by the first session of it
        (when-let [names (seq (map :to (:copies plan)))]
          (let [r (launch/call! ((requiring-resolve 'nido.platform.runtime/read-copied-argv) settings names)
                                {:timeout-ms 3600000 :out :inherit :err :inherit})]
           (when-not (= 0 (:exit r))
            (fail! (if (= 1 (:exit r))
                     (str "a copied repository could not be read, each named above (NOT READ), or none was found: something on"
                          " the host wrote it while it was copied, or :code names a directory that holds none. Stop what writes it"
                          " (an agent, an editor, a jj or git command there) or name the right directory.")
                     (str "reading the copied repositories back was not completed (" (why-ended r) "), so whether they are whole is not known."))
                   "Take out what this run made (docs/reference/cutover.md, step 7, Run again after a failure) and run this again: it copies again."
                   "Nothing of the clutch was started"))))
        ;; the person's conversations, before the import renames their directories to the
        ;; runtime's paths: a turn parked at an ask resumes its conversation once answered
        (doseq [agent [:claude :codex] :let [dir (some-> (get o agent) str)] :when dir]
          (println (str "runtime:import · copying " dir " (less " (str/join ", " (agent-credentials agent)) ") onto " (:claude vols)))
          (call (agent-dirs-in-argv settings agent dir)
                {:said (str "what of " dir " is named NOT COPIED above could not be read, so it would not be carried, and nothing"
                            " would say so later: make it readable to the user " user ", or move it out, and run this again."
                            " Nothing of the clutch was started")}))
        (when-let [f (some-> (:claude-json o) str)]
          (println (str "runtime:import · copying " f " onto " (:claude vols) " as .claude/nido-claude.json"))
          (call (claude-json-in-argv settings f)))
        (when-not (:claude o)
          (println "runtime:import · NOTE no :claude <dir> given — no conversation is carried: a turn parked at an ask cannot resume, and Spend starts empty"))
        ;; the home, streamed from where it lies straight onto the machine volume — never staged
        ;; on the host — less what is left behind and the history left there
        (when-let [fh (some-> (:from-home man) str)]
          (println (str "runtime:import · streaming " fh " → " (import-staging nm)
                        " (its history stays there, mounted read-only: "
                        (str/join ", " (vals (history-of man))) ")"))
          (when-let [l (measurements-line man)] (println "runtime:import ·" l))
          (call (home-in-argv settings fh from (:home-bytes man)))))
        (call (cond->> (import-argv settings from import-args)
                ;; resumed: the clutch is registered, and the import acts for it
                resume? (#(into [(first %) (second %) "-e" (str "NIDO_HOME=" ((requiring-resolve 'nido.platform.runtime/home-path) nm))]
                                (drop 2 %)))))
        ;; before the core first serves, which else makes it while the board waits for its rows
        (println "runtime:import · making the board's data from the log")
        ;; one an interrupted run of this left would hold the name; what it was making is made again
        (clear-left! ask nm (str "nido-" nm "-data-import") true)
        (let [{:keys [failed stood?]}
              (release/make-readings!
               (fn [argv {:keys [timeout-ms]}]
                 (launch/call! ((requiring-resolve 'nido.platform.runtime/data-argv) settings "import" argv (+ timeout-ms 30000))
                               {:timeout-ms timeout-ms}))
               (fn [_]))]
          (println (str "runtime:import · "
                        (cond failed (str "NOTE the board's data could not be made (" failed "): the core makes it once it serves, "
                                          "and the board shows no rows until then")
                              stood? "the board's data stands"
                              :else  "the board's data is made"))))
        (doseq [{:keys [name did why]} (up! (fn [argv opts] (launch/call! argv opts))
                                            (cond-> settings (:zone-asked settings) (assoc :zone (:zone-asked settings))))]
          (println (str "  " name ": " (clojure.core/name did) (some->> why (str " — ")))))
        ;; its containers running says nothing: a core its store refused stays up serving nothing
        (println "runtime:import · waiting for the core to serve")
        (let [{:keys [serves? log]} ((requiring-resolve 'nido.platform.runtime/await-core)
                                     (fn [argv opts] (launch/call! argv opts)) settings {:wait-ms core-serves-ms})]
          (when-not serves?
            (binding [*out* *err*]
              (println (str "runtime:import FAILED · " nm " is in and its containers run, but its core does not serve. "
                            "The last lines it logged:"))
              (doseq [l (str/split-lines (str log))] (println (str "  | " l)))
              (println (str "Go no further in the cutover. Where the lines say it is still starting, run this again: it resumes "
                            "after the move and waits again. Where they say its store refused it, or it does not serve then "
                            "either, take the way back (docs/reference/cutover.md, The way back); `docker logs nido-" nm "-core` says the rest. "
                            "Nothing on the host was changed")))
            (let-go!)
            (exit! 1)))
        (let-go!)
        (println "runtime:import ok ·" nm "serves on http://127.0.0.1:" port)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  moved-away-cmd
  "`bb nido:clutch:moved-away :name <c> [:host <ssh host> :home <its home there>]`: record on this
   machine that clutch <c> now runs on another, once its import there is verified — it leaves
   clutches.edn (platform-clutch's move-away!), and where it was the
   mothership, :host and :home say where it lives now, which every clutch here then phones home to.
   Its home is left on disk; removing it is the person's call. Refused while its services run.
   Exits 1 on a refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (try
      (let [nm (some-> (:name opts) name)
            c  (some #(when (= nm (:name %)) %) (clutch/clutches))
            to (when (:host opts) {:host (str (:host opts)) :home (str (:home opts))})]
        (when-not c (refuse! (str "no clutch named " (pr-str nm) " is registered here")))
        (when (and (:mothership? c) (not (and to (str/starts-with? (:home to) "/"))))
          (refuse! (str nm " is the mothership: say where it runs now, :host <ssh host> :home <its home there>")))
        (let [out (run-child! c "(require 'tasks.nido-clutch) (prn (#'tasks.nido-clutch/services-running))" nil)
              running (edn/read-string (last (str/split-lines (str/trim out))))]
          (when (seq running)
            (refuse! (str nm "'s services run: " (str/join ", " (map name running)) " — stop them first"))))
        (let [r (clutch/move-away! nm to)]
          (println "moved-away ·" nm "left" (clutch/clutches-file)
                   (if (map? (:mothership r)) (str "· the mothership is on " (get-in r [:mothership :host]) " at " (get-in r [:mothership :home])) ""))
          (println "moved-away ok · its home" (:home c) "is left on disk")))
      (catch clojure.lang.ExceptionInfo e
        (if (:refused (ex-data e))
          (do (println (str "moved-away REFUSED · " (ex-message e))) (exit! 1))
          (throw e))))))

;; ── phonehome ────────────────────────────────────────────────────────────────

(defn- turn-env
  "The NIDO_CORE_* variables the core gives every turn's process, as this process holds them —
   empty in a process the core runs no turn in, or one whose variables were removed."
  []
  (into {} (keep (fn [k] (when-let [v (not-empty (System/getenv k))] [k v])))
        ["NIDO_CORE_WORK" "NIDO_CORE_WS" "NIDO_CORE_JOB" "NIDO_CORE_UNIT"]))

(defn- persons-report
  "The :defect message a person's report is sent as: its body, led by a header saying it was
   reported at the person's request, quoting `asked`, and naming the origin clutch and the release
   it runs, then `body` as given; and its id, derived from the origin, the words and the body, so
   the same report sent twice is one message."
  [asked body]
  (let [origin  (phonehome/origin)
        release (sf/running-release)
        d       (.digest (java.security.MessageDigest/getInstance "SHA-256")
                         (.getBytes (pr-str [origin asked body]) "UTF-8"))]
    {:kind :defect
     :id   (str "report-" (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 24))
     :body (str "Reported at the person's request — not a recovery's diagnosis; it holds nothing in "
                "the origin clutch.\n"
                "The person asked: \"" asked "\"\n"
                "Origin clutch: " origin "\n"
                "Release: " (or release "none — the clutch runs no release") "\n\n"
                body)}))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  phonehome-cmd
  "`bb nido:phonehome :kind <k> :body <text> [:asked <the person's words>]`: hand a message to the
   mothership. Which :defect it sends is decided by the environment the process runs in:

   - In a turn the core runs (its NIDO_CORE_* variables set), a :defect is a recovery's:
     lane-restore's phone-home! phones it home for the run the turn runs in and records it on that
     run before it sends anything. A turn that names no run — a conductor's, a unit's — is refused,
     and told to raise the defect to the person, who reports it with :asked from outside every turn.
   - In no turn — the operator chat, the person's own shell — a :defect is a person's report: it
     needs the person's words under :asked and a body, both non-blank, and is handed to send! behind
     a header naming it the person's, their words, the origin clutch and its release, under an id
     derived from those, so sending it twice sends it once. It records nothing and holds no cause, and
     its success line names the message id and says it is the person's report, attached to no run.

   :asked is refused in every turn, and the verb takes no run option. A process whose NIDO_CORE_*
   variables were removed reads as no turn. Exits 1 on any refusal, before anything is sent."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:body :asked})
        kind     (keyword (name (or (:kind opts) "")))
        env      (turn-env)
        refuse   (fn [why] (println (str "phonehome REFUSED · " why)) (exit! 1))]
    (when (contains? opts :run)
      (refuse ":run is not taken — a defect is phoned home from the recovery run's own turn"))
    ;; Before the :asked check, so a run-less turn's :defect is told the way out with or without :asked.
    (when (and (= :defect kind) (seq env) (not (get env "NIDO_CORE_WORK")))
      (refuse (str "a turn phones home only a recovery's defect, from that recovery run's own turn — this turn runs no run. "
                   "Raise the defect to the person: they report it with their words under :asked, from outside every turn")))
    (when (and (seq env) (contains? opts :asked))
      (refuse ":asked is not taken in a turn the core runs — only a person reports a defect, from outside every turn"))
    (when (and (= :defect kind) (empty? env))
      (when (str/blank? (str (:asked opts)))
        (refuse "a person's report needs their words, :asked \"…\" — report a defect only when the person asks"))
      (when (str/blank? (str (:body opts)))
        (refuse "a person's report needs a :body saying what is wrong")))
    (try
      (cond
        (and (= :defect kind) (seq env))
        (let [{:keys [id failures release]} (restore/phone-home! (str (:body opts)))]
          (println "phoned home ·" id "· for" (count failures) "failure(s) under release" release))

        (= :defect kind)
        (let [{:keys [id]} (phonehome/send! (persons-report (str (:asked opts)) (str (:body opts))))]
          (println "phoned home ·" id "· the person's report, attached to no run"))

        :else
        (let [{:keys [id]} (phonehome/send! {:kind kind :body (str (:body opts))})]
          (println "phoned home ·" id)))
      (catch clojure.lang.ExceptionInfo e
        (if (or (:refused (ex-data e)) (:reason (ex-data e)))
          (do (println (str "phonehome REFUSED · " (ex-message e))) (exit! 1))
          (throw e))))))
