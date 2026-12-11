(ns tasks.nido-clutch
  "`bb nido:clutch:*` — the machine's clutches: listing them, making the mothership, splitting a
   project group out of a clutch into a new one, and phoning home.

     bb nido:clutch:list
     bb nido:clutch:adopt [:band [lo hi]] [:install false]
     bb nido:clutch:split :name <clutch> :projects [<p> …] [:band [lo hi]] [:install false]
     bb nido:clutch:export :to <dir>
     bb nido:clutch:import :from <dir> [:name <c>] [:band [lo hi]] [:projects {<p> <dir>}] [:remote-host <h>] [:install false]
     bb nido:clutch:moved-away :name <clutch> [:host <ssh host> :home <its home there>]
     bb nido:phonehome :kind defect|daily-report :body <text> [:asked <the person's words>]

   A COMPOSITION ROOT. What adopt and split change that another module keeps, they change through
   that module: the list of clutches through platform-clutch's register!, units through the
   supervisor, credentials through platform-secrets, registry entries through platform-project,
   session registry entries, breakers and casualties through their own operations, runtime
   checkouts through session-checkout's remove!, the core store's rows through core-store's
   move-workstreams!, run in a JVM, and the images those rows name through core-images' put!. What belongs to the clutch they create is added by a child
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
   [nido.coordinator.daemon.supervisor :as sup]
   [nido.coordinator.lane.restore :as restore]
   [nido.coordinator.source.daily-report :as daily-report]
   [nido.coordinator.source.start-failures :as sf]
   [nido.platform.clutch :as clutch]
   [nido.ui.side-chat :as side-chat]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]
   [nido.platform.phonehome :as phonehome]
   [nido.platform.process :as process]
   [nido.platform.project :as project]
   [nido.platform.secrets :as secrets]
   [nido.platform.task-args :as task-args]
   [nido.review.tree :as review-tree]
   [nido.session.casualties :as casualties]
   [nido.session.checkout :as checkout]
   [nido.session.failure :as failure]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.services.postgresql :as pg]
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

(defn- services-running
  "The roles of the current clutch's services that run, read from what runs and not only from what
   the supervisor reports, which knows nothing of a service run in the foreground (`bb nido:ui`,
   `bb nido:intake:run`, a core started by hand): the supervisor's running units, and besides a core
   answering on the clutch's socket, an intake host whose heartbeat names a live process, and a
   dashboard answering on the clutch's dashboard port — its band's first, 8800 in the legacy home."
  []
  (let [answers? #(and (fs/exists? %) (try (api/disconnect (api/connect %)) true (catch Exception _ false)))
        port (let [[tag c] (clutch/current)] (if (= :clutch tag) (first (:band c)) 8800))
        live {:core      #(answers? (client/socket))
              :intake    #(some? (control/coordinator-pid))
              :dashboard #(process/tcp-open? port)}]
    (filterv #(or (:running? (sup/with-service % sup/status)) ((live %))) roles)))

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
   operator's Enclosure with it durable. Refuses, saying why, when the setup fails."
  [home]
  (try (release/set-up! home (str (core/nido-source-dir)) (clutch/child-env))
       (catch clojure.lang.ExceptionInfo e (refuse! (ex-message e)))))

(defn- install-dir
  "The nido checkout nido:core:install runs in, from `registry`, a registry the caller read for
   the clutch it acts for — before register!, as a process registering a clutch may act for none
   after it."
  [registry]
  (or (some-> (get registry "nido") :directory) (core/nido-source-dir)))

(defn- install-services!
  "nido:core:install run in the nido checkout `dir`, as a child acting for clutch `c`."
  [c dir]
  (let [r   (launch/sh! {:timeout-ms verb-ms :dir dir :env (clutch/child-env c)
                         :out :inherit :err :inherit}
                        "bb" "--config" (str (fs/path dir "bb.edn")) "nido:core:install")]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "nido:core:install for " (:home c) " failed") {:refused :install-failed})))))

(defn- move-store!
  "core-store's move-workstreams! of `projects` from the store under home `from` to the one under
   `to`, in a JVM — the only process a store opens in. Answers {:moved :events :digests :runs},
   :digests every digest-shaped string the moved rows hold — what an image they name is named by —
   and :runs every run key `from` held before the move, moved or not: the record a run directory
   is its run's by."
  [from to projects]
  (let [form (pr-str `(do (require 'nido.core.store 'next.jdbc)
                          (let [f# ((resolve 'nido.core.store/open) ~(str from "/core/core.db"))
                                t# ((resolve 'nido.core.store/open) ~(str to "/core/core.db"))]
                            (try (let [runs# (mapv (comp val first)
                                                   ((resolve 'next.jdbc/execute!) (:conn f#)
                                                    ["SELECT ws FROM workstreams WHERE ws LIKE 'work:%'"]))
                                       r# ((resolve 'nido.core.store/move-workstreams!) f# t# ~(vec projects))
                                       q# (fn [sql# ws#] ((resolve 'next.jdbc/execute!) (:conn t#) [sql# ws#]))]
                                   (prn (assoc r# :runs runs# :digests
                                               (into (sorted-set)
                                                     (comp (mapcat #(concat (q# "SELECT data FROM events WHERE ws = ?" %)
                                                                            (q# "SELECT content FROM entries WHERE ws = ?" %)))
                                                           (mapcat vals)
                                                           (mapcat #(re-seq #"[0-9a-f]{64}" (str %))))
                                                     (:moved r#)))))
                                 (finally ((resolve 'nido.core.store/close) f#)
                                          ((resolve 'nido.core.store/close) t#))))))
        r    (launch/sh! {:timeout-ms verb-ms :dir (core/nido-source-dir)}
                         "clojure" "-M" "-e" form)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "moving the core store's rows failed: " (str/trim (str (:err r))))
                      {:refused :store-move-failed})))
    (edn/read-string (last (str/split-lines (str/trim (:out r)))))))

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

(defn- recorded-pids
  "The pids file `f` records, whatever its format: a pid file (`*.pid`, a turn's `pid`) holds one;
   any other file small enough to be a record and read as EDN, every value under a key named
   `pid` or `…-pid`, wherever it is nested — a preview's {:pid :port}, a lock's owner, a boot
   placeholder's :boot-pid, a runtime's service states."
  [f]
  (let [n (str (fs/file-name f))]
    (if (or (= "pid" n) (str/ends-with? n ".pid"))
      (keep identity [(some-> (try (slurp (str f)) (catch Exception _ nil)) str/trim str/split-lines first parse-long)])
      (when (< (fs/size f) 65536)
        (let [v (try (edn/read-string (slurp (str f))) (catch Exception _ nil))
              found (atom [])]
          (clojure.walk/postwalk
           (fn [x]
             (when (map-entry? x)
               (let [[k v] x]
                 (when (and (keyword? k) (int? v)
                            (or (= "pid" (name k)) (str/ends-with? (name k) "-pid")))
                   (swap! found conj v))))
             x)
           v)
          @found)))))

(defn- recorded-process-runs?
  "Whether `pid`, which file `f` records, still names the process it was recorded for: alive, and
   started no later than `f` was last written — a process started after its record cannot be the
   one recorded, so a pid the host has since reused for another is not read as the recorded one
   still running."
  [pid f]
  (and (process/process-alive? pid)
       (let [started (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .info .startInstant (.orElse nil))]
         (or (nil? started)
             (<= (.toEpochMilli ^java.time.Instant started)
                 (+ 2000 (.toMillis (fs/last-modified-time f))))))))

(defn- running-in
  "What runs out of `paths` under `home`, each named by its directory relative to `home`: every
   directory holding a record of a process that still runs — any file recording a pid, whatever
   its format (`recorded-pids`), whose process is the recorded one (`recorded-process-runs?`) — and
   every cluster's data directory (`pg-data`) whose postmaster runs or is still stopping, as
   session-postgresql's detect-running-postmaster reads it. Read from the processes alone — never
   from the session registry, a project's key or the projects registered, which a failed start, an
   unregistered project or a stale record leaves saying nothing of a process still running out of
   the files. Each path is walked to the depth a turn's pid lies at under core/turns/, without
   following links (a session home's `worktree` link leads out of the home), and not into a
   repository's working copy (one holding `.jj` or `.git`), which split and adopt remove rather than
   move and nido keeps no record in."
  [home paths]
  (let [found (atom [])
        rel   #(str (fs/relativize home %))]
    (doseq [p paths :when (fs/exists? p)]
      (fs/walk-file-tree p {:max-depth 6
                            :pre-visit-dir (fn [d _]
                                             (cond
                                               (= "pg-data" (str (fs/file-name d)))
                                               (do (when (#{:running :stopping}
                                                          (:status (pg/detect-running-postmaster (str d))))
                                                     (swap! found conj (rel (fs/parent d))))
                                                   :skip-subtree)
                                               (or (fs/exists? (fs/path d ".jj")) (fs/exists? (fs/path d ".git")))
                                               :skip-subtree
                                               :else :continue))
                            ;; a link is never a record — a session home's `.claude/` mirror holds
                            ;; links whose target may be gone, which a size read would throw on
                            :visit-file (fn [f _]
                                          (when (and (fs/regular-file? f {:nofollow-links true})
                                                     (some #(recorded-process-runs? % f) (recorded-pids f)))
                                            (swap! found conj (rel (fs/parent f))))
                                          :continue)
                            :visit-file-failed (fn [_ _] :continue)}))
    (vec (distinct @found))))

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
  "The Slack sources intake would start for `projects` in a home of their own — the mothership's
   when `mothership?` — and the credential services the sources it would start read: every source
   boot-intake's sources-for answers, and Notion's for a project that declares Notion views
   (`notion-views.edn`), which it reads on demand. Every declared trigger counts as enabled — what
   a split hands over — unless `enabled-only?`, which answers only the sources those projects
   would start today."
  ([projects mothership?] (sources-and-secrets projects mothership? false))
  ([projects mothership? enabled-only?]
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
           (intake/sources-for (mapv keyword projects) mothership? enabled-only?))))

(defn- refuse! [why] (throw (ex-info why {:refused :clutch})))

(defn- shared-sources-refusal
  "Why a split of `moved` must not run, or nil: a project it leaves behind (`kept`) would start a
   Slack source the moved projects would, which the split would hand to the new clutch and so
   silence for that project. A trigger the kept project has switched off starts nothing, so it
   shares nothing; every source the moved projects declare is handed over, switched off or not.
   Names each shared source's projects and the two ways out. `mothership?` is whether the projects
   are read in the mothership, as sources-and-secrets takes it."
  [moved kept mothership?]
  (let [handed (:sources (sources-and-secrets moved false))
        shared (for [p kept
                     :let [s (filter handed (:sources (sources-and-secrets [p] mothership? true)))]
                     :when (seq s)]
                 [p s])]
    (when (seq shared)
      (str "a Slack source the moved projects use is used by "
           (str/join ", " (map (fn [[p s]] (str p " (" (str/join ", " (map pr-str s)) ")")) shared))
           ", which the split would leave behind without it — add "
           (str/join ", " (map first shared))
           " to :projects, or disable their trigger on that source, and split again"))))

(defn- units!
  "Run supervisor verb `verb` on each of the current clutch's roles, and refuse — naming each role
   it failed for and why — unless it succeeded for all of them. Removing them (`sup/uninstall!`)
   removes too the separate read model one release ran (`:read`), which nothing starts again;
   removing a unit that is not there succeeds."
  [what verb]
  (let [rs (if (= verb sup/uninstall!) (conj roles :read) roles)
        failed (keep (fn [r] (let [o (sup/with-service r verb)]
                               (when-not (:ok? o) (str (name r) ": " (str/trim (str (:err o)))))))
                     rs)]
    (when (seq failed)
      (refuse! (str what " failed — " (str/join "; " failed))))))

(defn- remove-checkout!
  "session-checkout's remove! of runtime `inst`'s checkout, refusing when its repository's record
   of the workspace could not be forgotten: the checkout must go with it."
  [inst from]
  (when-let [why (checkout/remove! inst from)]
    (refuse! (str "forgetting " inst "'s checkout workspace failed: " why))))

(declare prune-worktrees!)

(defn- canonical [path] (str (fs/canonicalize path)))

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
      (and (= :jj kind) (= "state" a) (= "checkout" c)) (remove-checkout! inst dir)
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
   Links are not followed, and no cluster's data is entered. Refuses on the first that fails."
  [home paths]
  (doseq [p paths :when (fs/directory? p)]
    (fs/walk-file-tree
     p {:pre-visit-dir
        (fn [d _]
          (let [jj  (fs/path d ".jj" "repo")
                git (fs/path d ".git")]
            (cond
              (= "pg-data" (str (fs/file-name d))) :skip-subtree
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

(def ^:private legacy-secrets ["nido-notion" "nido-slack" "nido-slack-app"])

(defn- adopt-secrets!
  "Move the legacy Keychain credentials to the mothership `c`'s items, with platform-secrets'
   adopt-legacy-secrets! in a child acting for it, printing what moved; answers why any did not
   move — its answer's :failed, or its refusal — or nil."
  [c]
  (try
    (let [out (run-child! c (pr-str `(do (require 'nido.platform.secrets)
                                         (prn ((resolve 'nido.platform.secrets/adopt-legacy-secrets!) ~legacy-secrets))))
                          nil)
          [tag v] (some-> out str/trim not-empty str/split-lines last edn/read-string)]
      (case tag
        :moved   (do (when (seq (:moved v))
                       (println "adopt · moved the legacy credentials" (str/join ", " (:moved v))))
                     (when (seq (:failed v))
                       (str "moving the legacy credentials failed for "
                            (str/join "; " (map (fn [[svc why]] (str svc ": " why)) (:failed v)))
                            " — each keeps its legacy item")))
        :refused (:why v)
        (str "moving the legacy credentials answered nothing readable: " (pr-str out))))
    (catch clojure.lang.ExceptionInfo e (ex-message e))))

(defn- adopt-checks
  "Why the legacy home `home` may not be adopted now, or nil."
  [home]
  (let [sessions (running-sessions nil)]
    (when (seq sessions)
      (str "sessions run: " (str/join ", " sessions) " — bring them down first"))))

(defn- remove-runtime-checkouts!
  "Remove every runtime's checkout under `home`'s state/ with session-checkout's remove!, which
   forgets its workspace in the project's repository — every runtime's, its checkout's directory
   gone or not, so a forget an earlier adopt was refused on is made now — and then every other
   checkout a registered project's repository records under `home`
   (remove-recorded-checkouts!), and every other checkout found under `home`
   (remove-found-checkouts!)."
  [home]
  (let [projects (project/list-projects)]
    ;; every runtime's, a project since unregistered included, whose repository is then not known
    (doseq [d (when (fs/directory? (fs/path home "state")) (fs/list-dir (fs/path home "state")))
            :let [inst (str (fs/file-name d))]
            :when (and (fs/directory? d) (str/includes? inst "--"))]
      (remove-checkout! inst (some-> (get projects (first (str/split inst #"--" 2))) :directory)))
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
   at the checkout adopt runs in. Refused once clutches.edn exists, while any session, turn or
   shared cluster of the legacy home runs, and while a first turn queued before specs kept their
   paths waits (`legacy-first-turns`). A legacy credential that could not be moved fails the
   adoption once everything else is done; `:secrets true` on an adopted machine moves the legacy
   credentials to the mothership's again, and does nothing else. Once it has read what it is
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
          (if (and (:secrets opts) (fs/exists? (clutch/clutches-file m)))
            ;; the one step of an adoption that may be run again: the credential move it left undone
            (let [c {:name "mothership" :home home :machine m :mothership? true}]
              (set-up! (release/nido-home))
              (when-let [why (adopt-secrets! c)]
                (refuse! (str why " — run bb nido:clutch:adopt :secrets true again")))
              (println "adopt ok · the legacy credentials moved"))
            (do
              (when (fs/exists? (clutch/clutches-file m))
                (refuse! (str (clutch/clutches-file m) " exists: this machine is already adopted")))
              (let [[_ cur] (clutch/current)]
                (when (not= (str (fs/canonicalize cur)) (str (fs/canonicalize m)))
                  (refuse! (str "NIDO_HOME names " cur ", not the machine directory " m
                                " — adopt moves the machine directory's home; run it without NIDO_HOME"))))
              (when (fs/exists? home) (refuse! (str home " already exists — move it aside first")))
              (if legacy
                (let [_        (set-up! legacy)
                      registry (project/list-projects)
                      srcs     (:sources (sources-and-secrets (keys registry) true))]
                  (when-not (contains? registry "nido")
                    (refuse! (str "the legacy home's registry lacks the nido project — bb nido:project:add nido <checkout> first")))
                  (when-let [why (adopt-checks legacy)] (refuse! why))
                  (when-let [why (legacy-refusal (or (with-store-read legacy #(legacy-first-turns legacy (keys registry))) []))]
                    (refuse! why))
                  ;; what register! would refuse, refused before anything is undone
                  (clutch/check-registration! {:name "mothership" :band band :sources srcs} m)
                  (units! "removing today's units" sup/uninstall!)
                  (println "adopt · today's units removed")
                  ;; uninstall! stops only supervised units: a service run in the foreground still
                  ;; acts on the legacy home, and must not have it moved under it
                  (when-let [running (seq (services-running))]
                    (refuse! (str "services still run on the legacy home outside the supervisor: "
                                  (str/join ", " (map name running))
                                  " — stop them, then run bb nido:clutch:adopt again")))
                  ;; what runs out of the home, read from the processes its records name — after the
                  ;; units are gone, so the home's own services' records name none
                  (when-let [running (seq (running-in legacy [legacy]))]
                    (refuse! (str "processes run out of " (str/join ", " running)
                                  " — bring their sessions down, let their turns end and stop their clusters, then run bb nido:clutch:adopt again")))
                  (remove-runtime-checkouts! legacy)
                  (remove-session-homes! legacy nil)
                  (move-home! legacy home (set (keys registry)))
                  (println "adopt · the legacy home moved to" home)
                  (let [c (clutch/register! {:name "mothership" :band band :sources srcs} m)]
                    (println "adopt · registered the mothership, band" (pr-str band))
                    (let [why (adopt-secrets! c)]
                      (when-not (false? (:install opts)) (install-services! c (install-dir registry)))
                      (when why
                        (refuse! (str why " — everything else is adopted; run bb nido:clutch:adopt :secrets true to move them again"))))))
                (let [dir (str (fs/canonicalize (System/getProperty "user.dir")))
                      _   (clutch/check-registration! {:name "mothership" :band band :sources #{}} m)
                      c   (do (fs/create-dirs home)
                              (clutch/register! {:name "mothership" :band band :sources #{}} m))]
                  (println "adopt · a fresh mothership at" home)
                  ;; Its calls are the new home's: set up once that home exists, and confirmed
                  ;; against its store, never a home the machine directory would then read as legacy.
                  (set-up! home)
                  (binding [launch/*recorder* (store-recorder home)]
                    (print (run-child! c (pr-str `(do (require 'nido.platform.core 'nido.platform.project)
                                                      ((resolve 'nido.platform.core/ensure-nido-home!))
                                                      ((resolve 'nido.platform.project/add!) "nido" ~dir)))
                                       nil))
                    (when-not (false? (:install opts)) (install-services! c dir)))))
              (println "adopt ok"))))
        (catch clojure.lang.ExceptionInfo e
          (if (:refused (ex-data e))
            (do (println (str "adopt REFUSED · " (ex-message e))) (exit! 1))
            (throw e)))))))

;; ── split ────────────────────────────────────────────────────────────────────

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
  "Whether run directory `d` is a moved project's: the project of the core's run of its name
   (`core-runs`, {run-id project}), the record its identity is the core's, where the core has one;
   else the project its run.edn names, as the run's own reader takes it, where it has one; else
   named for it, or its report's target cwd is in one of the projects' `roots`."
  [known projects roots core-runs d]
  (let [n   (str (fs/file-name d))
        run (fs/path d "run.edn")]
    (cond
      (contains? core-runs n)
      (contains? (set projects) (get core-runs n))
      (fs/exists? run)
      (contains? (set projects)
                 (some-> (try (:project (edn/read-string (slurp (str run)))) (catch Exception _ nil)) name))
      :else
      (or (contains? (set projects) (owner-of known "-" n))
          (when-let [cwd (try (get-in (json/parse-string (slurp (str (fs/path d "report.json")))) ["target" "cwd"])
                              (catch Exception _ nil))]
            (in-roots? roots cwd))))))

(defn- split-analyses
  "The open review-loop analysis runs of the store served for `home` (`with-store-served`) that a
   split of `projects` would part from their reviewed run's evidence — its run directory under
   `home`'s runs/ — because one of the two moves and the other stays: an analysis keeps naming the
   evidence in the home it was opened in, so either it could no longer read the report or the new
   clutch would act on a run directory the source keeps. `registry` is every project the source
   registers, `dirs` {project directory}. Answers \"<analysis run> (<project>) reads <run-id>\" for
   each, empty when none; `Unavailable` from the store throws, as a split that cannot read it
   cannot tell."
  [home projects registry dirs]
  (let [ps    (set projects)
        reads (for [p registry
                    :let [r (client/units-of-work p)]]
                (if (client/unavailable? r)
                  (throw (ex-info (str "reading " p "'s runs from " home "'s store failed")
                                  {:refused :store-read-failed}))
                  [p (:units-of-work r)]))
        core-runs (into {} (for [[p runs] reads id (keys runs)] [id p]))
        roots     (project-roots projects dirs)]
    (vec (for [[p runs] reads
               [id {run :unit-of-work closed? :closed?}] runs
               :when (and (not closed?) (= "review-analysis" (some-> (:trigger run) name)))
               :let [reviewed (some-> (get-in run [:payload :run-id]) str)
                     d        (when reviewed (fs/path home "runs" reviewed))]
               :when (and d (fs/directory? d)
                          (not= (contains? ps p) (run-dir-project? registry projects roots core-runs d)))]
           (str id " (" p ") reads " reviewed)))))

(defn- analysis-envelope?
  "Whether queued envelope `v` fires a review-loop analysis — whose payload names its run's evidence
   by paths in the home it was fired in, so it is fired again in the new clutch rather than moved."
  [v]
  (= :review-analysis (get-in v [:target :trigger])))

(defn- take-analyses!
  "Take out of `home`'s queue every review-loop analysis waiting for one of `projects`, or whose
   run's evidence — its run directory under `home`'s runs/ — moves with them, which in the
   mothership waits under the nido project. Each is answered as [project payload], the project the
   run directory moves for where it moves, for the child to fire again in the new clutch, where an
   analysis is filed under the reviewed project's own trigger. A payload names its run's evidence
   home-relatively, so it resolves under the new clutch's home unchanged."
  [home known projects dirs core-runs]
  (let [ps    (set projects)
        root  (fs/path home "coordinator" "queue")
        roots (into {} (for [p projects] [p (project-roots [p] dirs)]))
        owner (fn [run-id]
                (let [d (fs/path home "runs" (str run-id))]
                  (when (and run-id (fs/directory? d))
                    (some #(when (run-dir-project? known [%] (roots %) core-runs d) %) projects))))]
    (vec (for [f (when (fs/directory? root) (doall (fs/glob root "*.edn")))
               :let [v  (try (edn/read-string (slurp (str f))) (catch Exception _ nil))
                     pr (some-> (get-in v [:target :project]) name)
                     to (when (analysis-envelope? v)
                          (or (owner (get-in v [:payload :run-id])) (ps pr)))]
               :when to]
           (do (fs/delete f) [(keyword to) (:payload v)])))))

(defn- whole-moves
  "Every file and directory the source `home` keeps for `projects` alone, which split moves whole: their
   definitions, templates, clusters, chats, caches, per-instance state, links,
   profiles, session MCP files, preview records, run directories (each by its core run where the
   core has one, `core-runs`) and their runs' reading trees, turn and workstream
   directories, source state, waiting and fired envelopes, side chats, session event logs and
   unsettled kept failures. The settled ones stay, kept settled. Their session homes are not
   among them: split removes those first (`remove-session-homes!`), as session:up writes them again.
   Read whole before any of them moves; `known` is every project the source registers."
  [home known projects dirs settled core-runs]
  (let [roots (project-roots projects dirs)
        ps    (set projects)]
    (vec
     (concat
    (for [kind ["projects" "templates" "shared" "test-pg" "sessions" "chats" "archive/projects" "cache"
                "state/bench"]
          p projects
          :let [f (fs/path home kind p)] :when (fs/exists? f)]
      f)
    (for [p projects :let [f (fs/path home "cold-starts" (str p ".edn"))] :when (fs/exists? f)] f)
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
      (for [d (fs/list-dir (fs/path home "runs")) :when (run-dir-project? known projects roots core-runs d)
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
          :when (and (contains? ps pr) (not (analysis-envelope? v)))]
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
  [home to known projects dirs settled core-runs]
  (let [moves (whole-moves home known projects dirs settled core-runs)]
    ;; a checkout under a run directory only the core's runs name, which the store's move answered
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
  (let [{:keys [projects registry breakers casualties secrets images analyses holds report-marks]} (edn/read-string (slurp *in*))]
    (core/ensure-nido-home!)
    (doseq [[root imgs] images img imgs
            :let [r (images/put! (str (core/nido-home) "/" root) img)]]
      (when-not (string? r) (throw (ex-info (str "keeping image " (:digest img) " failed: " (pr-str r)) {}))))
    (doseq [[n e] projects] (project/add! n (:directory e) (dissoc e :directory)))
    ;; a waiting analysis, fired again here at the reviewed project's own trigger; its payload
    ;; names its evidence home-relatively, so it resolves under this home
    (doseq [[p payload] analyses] (control/fire! p :review-analysis payload))
    (doseq [[k e] registry] (sstate/upsert-registry! k e))
    (when (seq breakers) (breakers/put-records! (vec breakers)))
    (when (seq casualties) (casualties/put! (vec casualties)))
    ;; the daily report's cursors of the moved projects' holders, so nothing reported is again
    (when (seq report-marks) (daily-report/put-marks! (vec report-marks)))
    ;; the holds of moved failures whose recovery stayed in the source clutch
    (when (seq holds) (sf/keep-held! (vec holds)))
    (doseq [[svc v] secrets]
      (let [r (secrets/store-secret! svc v)]
        (when-not (zero? (:exit r)) (throw (ex-info (str "storing " svc " failed: " (:err r)) {})))))
    (println "split · the new clutch holds" (count projects) "project(s)")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  split
  "`bb nido:clutch:split :name <clutch> :projects [<p> …]`: move a project group out of the current
   clutch into a new one with a band of its own. Refused for a clutch whose core runs on its
   Murmur log, and before adoption (naming nido:clutch:adopt), for a group holding the nido project or a project the clutch does not
   register, while the source clutch's services run, while any of the group's sessions, turns
   or clusters run, and while an open review-loop analysis and the evidence it reads
   (`split-analyses`), or an open recovery and a failure it owes, would end on different sides, and
   while a moved project's first turn queued before specs kept their paths waits
   (`legacy-first-turns`). With no service serving the source home, its recoveries are read from its own
   store, which a JVM of split's serves read-only meanwhile: kept start failures they settle are
   kept settled there first, and those that stay held by a moved recovery's phone-home kept held
   there — as those that move, held by a recovery that stays, are kept held in the new clutch —
   then its files and rows are moved, the images the moved rows and chats
   name kept again in the new clutch's image stores, the new clutch registered with the group's
   Slack sources and given their credentials, and both clutches started. Exits 1 on a refusal."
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
        ;; before anything is removed or moved: a log's streams are not carried between logs yet
        (when (fs/exists? (fs/path home "core" "murmur.db"))
          (refuse! (str (:name src) "'s core runs on its Murmur log, whose streams are not moved between clutches yet")))
        (when-let [running (seq (services-running))]
          (refuse! (str (:name src) "'s services run: " (str/join ", " (map name running))
                        " — stop them first (bb nido:core:stop, and the intake and dashboard)")))
        ;; what runs out of the files split would move — those it removes first included — read
        ;; from the processes; the run directories are read without the core's runs, which only
        ;; the move of the store answers
        (let [sessions (running-sessions ps)
              dirs0    (into {} (map (fn [[k v]] [(str k) (:directory v)])) registry)
              running  (running-in home (whole-moves home known projects dirs0 #{} {}))]
          (cond
            (seq sessions) (refuse! (str "sessions run: " (str/join ", " sessions) " — bring them down first"))
            (seq running)  (refuse! (str "processes run out of " (str/join ", " running)
                                         " — bring their sessions down, let their turns end and stop their clusters first"))))
        (when-let [why (shared-sources-refusal projects (remove ps (map str (keys registry))) (:mothership? src))]
          (refuse! why))
        ;; what register! would refuse, refused before anything is kept, removed or moved
        (clutch/check-registration! {:name nm :band (or (:band opts) (next-band))
                                     :sources (:sources (sources-and-secrets projects false))})
        ;; Settled failures that stay must read settled from records that stay, so this runs
        ;; before anything moves — read from the source's own store, served read-only here, as no
        ;; core serves the source home now.
        ;; Likewise a failure that stays must stay held under the release the defect it failed on
        ;; was phoned home under, though the recovery that recorded the hold is filed under a
        ;; moved project and moves with it — and a failure that moves stays held in the new
        ;; clutch, though the record holding it stays here (`:holds`, kept there by the child).
        (let [dirs*   (into {} (map (fn [[k v]] [(str k) (:directory v)])) registry)
              [recs parted waiting] (or (with-store-served home
                                          #(vector (sf/recoveries)
                                                   (split-analyses home projects (map str (keys registry)) dirs*)
                                                   (legacy-first-turns home projects)))
                                        [[] [] []])
              _       (when-let [why (legacy-refusal waiting)] (refuse! why))
              _       (when (seq parted)
                        (refuse! (str "review-loop analyses still read evidence the split would part them from: "
                                      (str/join ", " parted) " — let them finish first")))
              settled (sf/discharged-ids recs)
              stays?  (fn [id] (not (ps (some-> (failure/failure id) :project name))))
              moves?  (fn [id] (not (or (stays? id) (contains? settled id))))
              narrow  (fn [keep? rs] (vec (for [r rs
                                                p (get-in r [:entries :session-phoned-home])
                                                :let [fs* (filterv keep? (:failures p))]
                                                :when (seq fs*)]
                                            (assoc p :failures fs*))))
              moving? (fn [r] (ps (some-> (:project r) name)))
              ;; an open recovery reads the failures it owes in the home it runs in, as the
              ;; analysis above reads its evidence: neither may end on the other side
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
          (let [{:keys [sources secrets]} (sources-and-secrets projects false)
                creds   (into {} (keep (fn [s] (some->> (secrets/read-secret s) (vector s)))) secrets)
                entries (into {} (map (fn [p] [p (project/get-project p)])) projects)
                regs    (into {} (filter (fn [[_ e]] (ps (str (:project-name e))))) (sstate/read-registry))
                band    (or (:band opts) (next-band))]
            ;; runtime checkouts, which a session's next start makes again
            (doseq [[_ e] regs :when (:instance-id e)]
              (remove-checkout! (:instance-id e) (some-> (get entries (str (:project-name e))) :directory)))
            (doseq [d (instance-dirs home known projects)
                    :let [inst (str (fs/file-name d))]]
              (remove-checkout! inst (some-> (get entries (owner-of known "--" inst)) :directory)))
            (remove-session-homes! home projects)
            ;; every other checkout the group's repositories record under the home, and every one
            ;; found under what moves, whatever repository records it
            (remove-recorded-checkouts! home (update-vals entries :directory))
            (remove-found-checkouts! home (whole-moves home known projects dirs* (set settled) {}))
            (let [c (clutch/register! {:name nm :band band :sources sources})]
              (println "split · registered" nm "at" (:home c) "band" (pr-str band))
              ;; the rows of shared files, taken here and added in the child
              (let [taken {:projects   entries
                           :registry   regs
                           :breakers   (breakers/take-projects! (map keyword projects))
                           :casualties (casualties/take-projects! projects)
                           :report-marks (daily-report/take-projects! projects)
                           :secrets    creds
                           :holds      carried}]
                (when (seq regs) (sstate/remove-many-from-registry! (vec (keys regs))))
                (doseq [p projects] (project/remove! p))
                (doseq [owner (concat (mapcat (fn [p] [(str "shared-pg:" p) (str "test-pg:" p) (str "template-pg:" p)]) projects)
                                      (keep :instance-id (vals regs)))]
                  (process/release-ports! owner))
                ;; the store first: which run directory moves is read from the core's runs
                (let [chat-named (chat-digests home projects)
                      dirs       (into {} (map (fn [[k v]] [k (:directory v)])) entries)
                      {:keys [digests runs] :as moved} (move-store! home (:home c) projects)
                      core-runs  (into {} (keep #(when-let [p (client/key-project %)]
                                                   [(subs % (+ (count "work:") (count p) 1)) p]))
                                       runs)
                      taken      (assoc taken :analyses (take-analyses! home known projects dirs core-runs))]
                  (move-whole! home (:home c) known projects dirs (set settled) core-runs)
                  (let [imgs (images-named home (into (set digests) chat-named))]
                  (println "split ·" (pr-str (dissoc moved :digests :runs)) "·" (reduce + (map count (vals imgs))) "image(s)")
                  (print (run-child! c "(require 'tasks.nido-clutch) (#'tasks.nido-clutch/apply-child!)"
                                     (pr-str (assoc taken :images imgs)))))))
              (when-not (false? (:install opts))
                (units! (str "starting " (:name src) "'s services again") sup/start!)
                (install-services! c (install-dir registry)))
              (println "split ok ·" (str/join ", " projects) "now in" nm)))))
      (catch clojure.lang.ExceptionInfo e
        (if (:refused (ex-data e))
          (do (println (str "split REFUSED · " (ex-message e))) (exit! 1))
          (throw e))))))

;; ── export / import: carrying a clutch to another machine ────────────────────

(def ^:private dropped-on-export
  "What of a home is machine-local and made again where it runs, relative to the home: export
   leaves it behind. Session homes (session:up writes them), the installed releases (import
   installs one), the core's socket and its record of the release that served and of the host's
   boot, the casualties of this host's boots, locks, the desk's record of where the person sits
   relative to this host, the tab titles and the cd hand-off. Credentials leave the home separately
   (`export`'s secrets/), for the target's own backend."
  ["sessions" "core/releases" "core/current" "core/previous" "core/core.sock" "core/read.sock" "core/release.edn"
   "core/host-boot.edn" "casualties" "locks" "desk" "secrets" "tab-titles.tsv" ".last-cd"])

(defn- export-exclusions
  "Every path under `home` export leaves behind, relative to it: `dropped-on-export`, every
   checkout found under it (a jj workspace's or git worktree's root, which its repository on this
   machine records and none on another would), every cluster's data directory (a cluster's files
   are not portable between hosts), and every pid, lock and socket file. Read by walking the home
   without following links."
  [home]
  (let [found (atom (set dropped-on-export))
        rel   #(str (fs/relativize home %))]
    (fs/walk-file-tree
     home {:pre-visit-dir (fn [d _]
                            (let [r (when (not= (str d) (str home)) (rel d))]
                              (cond
                                (and r (@found r)) :skip-subtree
                                (= "pg-data" (str (fs/file-name d))) (do (swap! found conj r) :skip-subtree)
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

(defn- rsync!
  "Copy directory `from`'s contents into `to` with rsync, leaving out `excludes`, each a path
   relative to `from`. Refuses when rsync fails."
  [from to excludes]
  (let [ex (fs/create-temp-file {:prefix "nido-export-" :suffix ".txt"})]
    (try
      (spit (str ex) (str/join "\n" (map #(str "/" %) excludes)))
      (fs/create-dirs to)
      (let [r (launch/sh! {:timeout-ms copy-ms}
                          "rsync" "-a" (str "--exclude-from=" ex) (str from "/") (str to "/"))]
        (when-not (zero? (:exit r))
          (refuse! (str "copying " from " failed: " (str/trim (str (:err r)))))))
      (finally (fs/delete-if-exists ex)))))

(defn- du [dir]
  (some-> (launch/sh! {:timeout-ms copy-ms} "du" "-sh" (str dir)) :out
          str/trim (str/split #"\s+") first))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  export-cmd
  "`bb nido:clutch:export :to <dir>`, acting for the clutch to carry (NIDO_HOME): write into `dir`,
   which must not exist, everything another machine's `bb nido:clutch:import` needs to run this
   clutch there — `home/`, a copy of the home less what is machine-local and made again where it
   runs (`export-exclusions`); `secrets/`, each credential the clutch keeps, one 0600 file per
   service; and `manifest.edn`, the clutch's name, band, sources and whether it is the mothership,
   where it was (host, user home, machine directory, home) and each project's checkout and
   worktrees directory here. Changes nothing of the clutch itself: it keeps running here until
   another machine's import is verified and `bb nido:clutch:moved-away` records it gone. Refused
   for a clutch whose core runs on its Murmur log, and while the clutch's services, sessions or
   any process recorded under its home run. Exits 1 on a refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (try
      (let [[tag c] (clutch/current)
            _    (case tag
                   :legacy  (refuse! "this machine is not yet adopted — adopt it first (bb nido:clutch:adopt), or set NIDO_HOME to the clutch to carry")
                   :refused (refuse! (:why c))
                   nil)
            to   (some-> (:to opts) str fs/absolutize str)
            home (:home c)]
        (when-not to (refuse! "name where the export goes: :to <dir>"))
        (when (fs/exists? to) (refuse! (str to " exists — name a directory that does not")))
        (when (under-dir? home (fs/parent to)) (refuse! (str to " lies inside the home it would copy")))
        ;; import would refuse it: the log's paths are not relocated between machines yet
        (when (fs/exists? (fs/path home "core" "murmur.db"))
          (refuse! (str (:name c) "'s core runs on its Murmur log, whose paths are not relocated between machines yet")))
        (when-let [running (seq (services-running))]
          (refuse! (str (:name c) "'s services run: " (str/join ", " (map name running))
                        " — bb nido:halt, then stop them (bb nido:core:stop, and the intake and dashboard)")))
        (when-let [sessions (seq (running-sessions nil))]
          (refuse! (str "sessions run: " (str/join ", " sessions) " — bring them down first")))
        (when-let [running (seq (running-in home [home]))]
          (refuse! (str "processes run out of " (str/join ", " running)
                        " — bring their sessions down, let their turns end and stop their clusters first")))
        (let [registry (project/list-projects)
              projects (into (sorted-map)
                             (for [[pn e] registry :let [dir (str (:directory e))]]
                               [(str pn) {:directory dir
                                          :worktrees (str (lifecycle/worktrees-dir (str pn) dir))}]))
              creds    (into (sorted-map) (keep (fn [svc] (some->> (secrets/read-secret svc) (vector svc)))) legacy-secrets)
              excludes (export-exclusions home)
              owned    (vec (for [[src owner] (:sources (edn/read-string (slurp (clutch/clutches-file (:machine c)))))
                                  :when (= owner (:name c))]
                              src))]
          (println "export ·" (:name c) "from" home "→" to)
          (rsync! home (str (fs/path to "home")) excludes)
          (let [sd (fs/path to "secrets")]
            (fs/create-dirs sd {:posix-file-permissions (fs/str->posix "rwx------")})
            (doseq [[svc v] creds]
              (fs/create-file (fs/path sd svc) {:posix-file-permissions (fs/str->posix "rw-------")})
              (spit (str (fs/path sd svc)) v)))
          (spit (str (fs/path to "manifest.edn"))
                (with-out-str
                  (clojure.pprint/pprint
                   {:clutch      (:name c)
                    :band        (:band c)
                    :mothership? (boolean (:mothership? c))
                    :sources     owned
                    :source      {:host      (hostname)
                                  :user-home (System/getProperty "user.home")
                                  :machine   (str (:machine c))
                                  :home      (str home)}
                    :projects    projects
                    :secrets     (vec (keys creds))
                    :left-behind excludes
                    :exported-at (str (java.time.Instant/now))})))
          (println "export ·" (count excludes) "machine-local path(s) left behind ·" (count creds) "credential(s)")
          (println "export ok ·" (du to) "in" to)))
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
   holds other clutches' homes, kept as written."
  [{:keys [source projects]} home dirs]
  (let [{src-home :home src-machine :machine} source]
    (into {(str src-machine "/homes") (str src-machine "/homes")
           src-machine                home
           src-home                   home}
          (for [[pn {:keys [directory worktrees]}] projects
                :let [to (get dirs pn)]
                :when (and directory to)
                [from dst] [[directory to]
                            [worktrees
                             (cond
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
   `relocate-store!` rewrites row by row."
  #{"core/images" "chats/images" "qa/screenshots" "core"})

(defn- relocate-files!
  "Rewrite, in place, every text file under `home` that names a path `moves` relocates, through
   platform-clutch's relocator: a regular file, not under `kept-binary`'s image stores, not the core
   store, holding no NUL in its first 8 KiB. Its modification time is kept. Answers how many it
   rewrote."
  [home moves]
  (let [r     (clutch/relocator moves)
        ks    (keys moves)
        n     (atom 0)
        skip? (fn [f] (let [rel (str (fs/relativize home f))]
                        (or (some #(str/starts-with? rel (str % "/")) (disj kept-binary "core"))
                            (re-find #"^core/(core\.db|murmur\.db|control\.db|blobs/)" rel))))]
    (fs/walk-file-tree
     home {:visit-file
           (fn [f _]
             (when (and (fs/regular-file? f {:nofollow-links true}) (not (skip? f)))
               (let [bs (fs/read-all-bytes f)]
                 (when-not (some zero? (take 8192 bs))
                   (let [s (String. ^bytes bs "UTF-8")]
                     (when (some #(str/includes? s %) ks)
                       (let [s' (r s)]
                         (when (not= s s')
                           (let [t (fs/last-modified-time f)]
                             (spit (str f) s')
                             (fs/set-last-modified-time f t)
                             (swap! n inc)))))))))
             :continue)
           :visit-file-failed (fn [_ _] :continue)})
    @n))

(defn- relocate-store!
  "Rewrite, in a JVM, every text column of the core store under `home` that names a path `moves`
   relocates, through platform-clutch's relocator, in one transaction, and fold the write-ahead log
   back into the store. Answers {table rows rewritten}."
  [home moves]
  (let [db   (str home "/core/core.db")
        form (pr-str
              `(do (require 'nido.platform.clutch 'next.jdbc)
                   (let [r#    ((resolve 'nido.platform.clutch/relocator) ~moves)
                         ks#   ~(vec (keys moves))
                         c#    ((resolve 'next.jdbc/get-connection) {:dbtype "sqlite" :dbname ~db})
                         ex#   (resolve 'next.jdbc/execute!)
                         cols# [["events" "data"] ["commands" "outcome"] ["workstreams" "state"]
                                ["entries" "content"] ["records" "content"] ["summaries" "data"]]
                         done# (atom {})]
                     (try
                       (.setAutoCommit c# false)
                       (doseq [[t# col#] cols#
                               k# ks#
                               row# (ex# c# [(str "SELECT rowid AS id, " col# " AS v FROM " t# " WHERE instr(" col# ", ?) > 0") k#]
                                         {:builder-fn (resolve 'next.jdbc.result-set/as-unqualified-lower-maps)})
                               :let [v# (:v row#) v2# (r# v#)]
                               :when (not= v# v2#)]
                         (ex# c# [(str "UPDATE " t# " SET " col# " = ? WHERE rowid = ?") v2# (:id row#)])
                         (swap! done# update t# (fnil inc 0)))
                       (.commit c#)
                       (ex# c# ["PRAGMA wal_checkpoint(TRUNCATE)"])
                       (prn @done#)
                       (finally (.close c#))))))
        r    (launch/sh! {:timeout-ms verb-ms :dir (core/nido-source-dir)}
                         "clojure" "-M" "-e" form)]
    (when-not (zero? (:exit r))
      (refuse! (str "relocating the core store's rows failed: " (str/trim (str (:err r))))))
    (edn/read-string (last (str/split-lines (str/trim (:out r)))))))

(defn- store-secrets-child!
  "The child's half of an import, acting for the imported clutch: store each credential read from
   stdin ({service value}) through platform-secrets, in this machine's backend."
  []
  (doseq [[svc v] (edn/read-string (slurp *in*))]
    (let [r (secrets/store-secret! svc v)]
      (when-not (zero? (:exit r)) (throw (ex-info (str "storing " svc " failed: " (:err r)) {})))))
  (println "import · stored the clutch's credentials"))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  import-cmd
  "`bb nido:clutch:import :from <dir> [:name <c>] [:band [lo hi]] [:projects {<p> <checkout> …}]
   [:remote-host <ssh host>] [:install false]`: run here a clutch another machine's
   `bb nido:clutch:export` wrote into `dir` (copied here whole). Its home is moved into this machine
   directory's homes/ — under its own name unless given another — every path its files and core
   store name under the source's home or a project's checkout or worktrees relocated to this
   machine's (`moves-for`; each checkout here is given, else the source's under this user's home),
   the clutch registered with its band and sources — as the mothership where it was one and this
   machine has none — its credentials stored in this machine's backend, and its services installed
   from the nido checkout its projects name. With :remote-host, the host this machine reaches the
   source by, an imported mothership lists the source machine as one whose clutches phone it home.
   Refused for an export whose core runs on its Murmur log (its rows are not relocated yet), on a
   machine whose directory still holds a home not yet adopted, where the home or the
   name exists, for a band register! would refuse and for a checkout that does not exist here.
   Once the home is moved here, and before its first bounded call, it records that home's operator
   where its store records none (`set-up!`), its calls confirmed against that store, so they run in
   its operator Enclosure with that Owner durable. Exits 1 on a refusal."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (do
      (try
        (let [from (some-> (:from opts) str fs/absolutize str)
              _    (when-not (and from (fs/exists? (fs/path from "manifest.edn")) (fs/directory? (fs/path from "home")))
                     (refuse! (str "name an export: :from <dir> holding manifest.edn and home/ (bb nido:clutch:export)")))
              man  (edn/read-string (slurp (str (fs/path from "manifest.edn"))))
              m    (machine)
              nm   (or (some-> (:name opts) name) (:clutch man))
              band (or (:band opts) (:band man))
              home (clutch/home-of m nm)
              adopted? (fs/exists? (clutch/clutches-file m))
              given (into {} (map (fn [[k v]] [(name k) (str v)])) (:projects opts))
              dirs  (into (sorted-map) (for [[pn {:keys [directory]}] (:projects man)]
                                         [pn (or (get given pn) (rebased-dir (get-in man [:source :user-home]) directory))]))]
          (when (and (not adopted?) (fs/exists? m) (seq (remove #(= "homes" (str (fs/file-name %))) (fs/list-dir m))))
            (refuse! (str m " holds a home not yet adopted — adopt it (bb nido:clutch:adopt), or move it aside, first")))
          (when (fs/exists? home) (refuse! (str home " exists")))
          ;; the log's rows are never rewritten, so the paths it names outside the home could not
          ;; be relocated here
          (when (fs/exists? (fs/path from "home" "core" "murmur.db"))
            (refuse! (str "the export's core runs on its Murmur log, whose paths are not relocated between machines yet")))
          (when-let [missing (seq (for [[pn d] dirs :when (not (fs/directory? d))] (str pn " (" d ")")))]
            (refuse! (str "no checkout here for " (str/join ", " missing) " — clone it, or name it with :projects {<p> <dir>}")))
          (when (and (:mothership? man) adopted? (clutch/mothership))
            (refuse! (str "this machine already has a mothership (" (pr-str (clutch/mothership)) ")")))
          (clutch/check-registration! {:name nm :band band :sources (set (:sources man))} m)
          (let [moves (moves-for man home dirs)]
            (fs/create-dirs (fs/parent home))
            (fs/move (fs/path from "home") home)
            (println "import ·" (:clutch man) "moved to" home)
            (println "import · relocated" (relocate-files! home moves) "file(s)")
            ;; Its calls are the imported home's: set up once that home is here, and confirmed
            ;; against its store, never the machine directory's.
            (set-up! home)
            (binding [launch/*recorder* (store-recorder home)]
            (when (fs/exists? (fs/path home "core" "core.db"))
              (println "import · relocated store rows" (pr-str (relocate-store! home moves))))
            (let [c (clutch/register! {:name nm :band band :sources (set (:sources man))} m)]
              (println "import · registered" nm "band" (pr-str band) (if (:mothership? c) "as the mothership" ""))
              (when (and (:mothership? man) (not (:mothership? c)))
                (println "import · NOTE" nm "was the mothership where it came from, and is not one here"))
              (let [creds (into {} (for [svc (:secrets man)
                                         :let [f (fs/path from "secrets" svc)] :when (fs/exists? f)]
                                     [svc (str/trim (slurp (str f)))]))]
                (when (seq creds)
                  (print (run-child! c "(require 'tasks.nido-clutch) (#'tasks.nido-clutch/store-secrets-child!)" (pr-str creds)))
                  (fs/delete-tree (fs/path from "secrets"))))
              (when-let [host (some-> (:remote-host opts) str)]
                (if (:mothership? c)
                  (do (clutch/add-remote! {:host host :machine (get-in man [:source :machine])} m)
                      (println "import · the clutches of" host (str "(" (get-in man [:source :machine]) ")") "phone this mothership"))
                  (println "import · :remote-host ignored —" nm "is not this machine's mothership")))
              (when-not (false? (:install opts))
                (install-services! c (or (get dirs "nido") (core/nido-source-dir))))
              (println "import ok ·" nm "at" home)))))
        (catch clojure.lang.ExceptionInfo e
          (if (:refused (ex-data e))
            (do (println (str "import REFUSED · " (ex-message e))) (exit! 1))
            (throw e)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  moved-away-cmd
  "`bb nido:clutch:moved-away :name <c> [:host <ssh host> :home <its home there>]`: record on this
   machine that clutch <c> now runs on another, once its import there is verified — its units here
   are removed and it leaves clutches.edn (platform-clutch's move-away!), and where it was the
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
        (print (run-child! c (str "(require 'tasks.nido-clutch 'nido.coordinator.daemon.supervisor) "
                                  "(#'tasks.nido-clutch/units! \"removing its units\" nido.coordinator.daemon.supervisor/uninstall!) "
                                  "(println \"moved-away · its units removed\")")
                           nil))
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
