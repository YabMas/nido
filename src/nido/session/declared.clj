(ns nido.session.declared
  "A project's services as its session.edn declares them, and nido's interpreter of that
   declaration on the runtime. nido knows no service by name — not Postgres, not a document
   converter: every fact about one is the project's, in its `:services`.

   A service is a map with a `:name` and a `:scope`:

     :project  one container per project per clutch, `nido-<c>-<p>-<name>`, reachable on the
               clutch's network as `<name>.<p>`. Declared by its `:image` — or a `:build`
               {:repo :commit :steps} from a repository at a pinned commit, the image a template
               over `{{build.commit}}` — its `:env`, `:command`, `:memory`, `:data` (where its data
               volume, `nido-<c>-<p>-<name>-data`, is mounted), `:port`, `:health` ({:exec argv}
               or {:http path}), `:init` (exec argvs run once it is healthy, on every up: each
               must be idempotent), `:session` — {:provision argv :release argv :exports {k tpl}},
               what a session gets of it — and `:refresh` (shell steps that renew its data, run
               by `nido:service:refresh`).
     :session  a process inside the session's own container (`nido.session.container`): a
               `:command` (run by sh in the worktree) or an `:eval` {:repl <service> :form str}
               sent to another session service's nREPL; its `:port`, `:health` and `:exports`.

   `:config` renders the exports into the project's own files: {path data}, data an EDN map
   written whole under nido's marker, or a string written as it renders. Templates read
   `{{services.<name>.<export>}}`, `{{session.id}}` (the session's name as a database
   identifier), `{{session.name}}`, `{{session.worktree}}`, `{{project.name}}`,
   `{{service.host}}` and `{{build.commit}}`.

   A container running another image than its declaration names is refused, naming the verb that
   advances it; nothing is replaced behind a person's back. A session's copy is provisioned once
   and recorded in the session's state directory, and released when the session is destroyed.

   Every runtime command is made through the bounded call its caller hands it, which reaches the
   runtime: the core's, through nido's gate. A build's steps run as a :service-build Job, opened
   through the job port (`nido.session.service-job/command-runner`), or the `:run-job` its caller
   hands in `where`.

   HIDES the container names, labels, mounts and argv of a project's services, the template
   language, how an image is built from a pinned commit and how health is read."
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.lock :as lock]
            [nido.platform.enclosure.container :as container]
            [nido.platform.runtime :as runtime]
            [nido.session.service-job :as service-job]))

;; ── the declaration, pure ────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :string]]}
  built-in-kinds
  "The names of the services `decl` declares in a built-in kind of the host's (`:type`
   :postgresql, :process, …) rather than with a `:scope`: what the runtime refuses. Pure."
  [decl]
  (vec (for [s (:services decl) :when (and (:type s) (not (:scope s)))]
         (str (some-> (:name s) name) " (" (some-> (:type s) name) ")"))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :keyword] [:vector :map]]}
  of-scope
  "The services `decl` declares with scope `scope`, in their order. Pure."
  [decl scope]
  (filterv #(= scope (:scope %)) (:services decl)))

(defn- hash8 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 8)))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  session-id
  "Session `session`'s name as an identifier a database accepts unquoted, one name to one id: lower
   case, every run of characters outside [a-z0-9_] one underscore, prefixed `s_` where it starts
   with a digit, cut to 40 characters, then `_` and eight hex digits of the name's SHA-256 — so no
   two names share an id however they fold, no id is another's with a suffix a declaration adds
   (`<id>_test` ends in no hash), and that suffix still fits Postgres' 63. Pure."
  [session]
  (let [s (-> (str/lower-case (str session)) (str/replace #"[^a-z0-9_]+" "_") (str/replace #"^_+|_+$" ""))
        s (if (re-find #"^[0-9]" s) (str "s_" s) s)
        s (if (str/blank? s) "s" s)]
    (str (subs s 0 (min 40 (count s))) "_" (hash8 session))))

(defn ^{:malli/schema [:=> [:cat :string [:map-of :string :any]] :string]}
  render
  "Template `s` with every `{{key}}` replaced by its value in `vars`; one `vars` does not bind
   throws, naming it. Pure."
  [s vars]
  (str/replace (str s) #"\{\{([^}]+)\}\}"
               (fn [[m k]]
                 (let [v (get vars (str/trim k))]
                   (if (some? v)
                     (str v)
                     (throw (ex-info (str "the declaration names " m ", which nothing binds")
                                     {:template s :unbound k})))))))

(defn ^{:malli/schema [:=> [:cat :any [:map-of :string :any]] :any]}
  render-all
  "`x` with every string in it rendered (`render`), maps and vectors walked. Pure."
  [x vars]
  (cond (string? x) (render x vars)
        (map? x)    (into (empty x) (map (fn [[k v]] [k (render-all v vars)])) x)
        (vector? x) (mapv #(render-all % vars) x)
        (seq? x)    (map #(render-all % vars) x)
        :else x))

(defn ^{:malli/schema [:=> [:cat :string :string :string] :string]}
  container-name
  "The name of project `project`'s service `svc` in clutch `clutch`."
  [clutch project svc]
  (str "nido-" clutch "-" project "-" svc))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  host-of
  "The name project `project`'s service `svc` answers to on its clutch's network."
  [project svc]
  (str svc "." project))

(defn- svc-name [s] (name (:name s)))

(defn- base-vars [project s]
  (cond-> {"service.host" (host-of project (svc-name s)) "project.name" project}
    (:build s) (assoc "build.commit" (str (get-in s [:build :commit])))))

(defn ^{:malli/schema [:=> [:cat :string :map] :string]}
  image-of
  "The image project `project`'s service `s` runs: its `:image`, rendered. Pure."
  [project s]
  (render (:image s) (base-vars project s)))

(defn ^{:malli/schema [:=> [:cat :map :map :string] [:vector :string]]}
  service-argv
  "The runtime argv that starts project service `s` of `where` ({:clutch :project :cli}) on
   `image`: detached with an init, restarted unless stopped, named and hostnamed for it, on the
   clutch's network under its host name, labelled for the clutch (nido.clutch, nido.role=service,
   nido.service=<p>/<name>, nido.pin=<image>), capped at its :memory without swap, its data
   volume mounted at :data, its env by value, then its command. Pure."
  [{:keys [clutch project cli]} s image]
  (let [n (container-name clutch project (svc-name s))]
    ;; `image` is the content id the service runs (`resolve-image!`); nido.ref names what it was
    ;; resolved from, for a person reading the runtime
    (-> [(or cli "docker") "run" "-d" "--init" "--name" n "--hostname" n
         "--network" (str "nido-" clutch) "--network-alias" (host-of project (svc-name s))
         "--restart" "unless-stopped"
         "--label" (str "nido.clutch=" clutch) "--label" "nido.role=service"
         "--label" (str "nido.service=" project "/" (svc-name s)) "--label" (str "nido.pin=" image)
         "--label" (str "nido.ref=" (image-of project s))]
        (into (when-let [m (:memory s)] ["--memory" (str m) "--memory-swap" (str m)]))
        (into (when-let [d (:data s)] ["--mount" (str "type=volume,src=" (runtime/service-volume clutch project (svc-name s)) ",dst=" d)]))
        (into (mapcat (fn [[k v]] ["-e" (str (name k) "=" v)]) (sort-by (comp str key) (:env s))))
        (conj image)
        (into (map str (:command s))))))

(defn ^{:malli/schema [:=> [:cat :map :string :string :string] [:map-of :string :string]]}
  session-exports
  "What session `session` of project `project` reads of the services `decl` declares, as template
   variables `services.<name>.<export>`: a project service's `:session :exports`, and a session
   service's `:exports` over its `host` — `session-host`, the name its session container answers
   to — and its `port`. Pure."
  [decl project session session-host]
  (let [sid {"session.id" (session-id session) "session.name" session "project.name" project}]
    (into (sorted-map)
          (concat
           (for [s (of-scope decl :project)
                 [k e] (get-in s [:session :exports])]
             [(str "services." (svc-name s) "." (name k)) (render e (merge (base-vars project s) sid))])
           (for [s (of-scope decl :session)
                 [k e] (merge (cond-> {:host "{{service.host}}"} (:port s) (assoc :port (str (:port s))))
                              (:exports s))]
             [(str "services." (svc-name s) "." (name k))
              (render e (merge sid {"service.host" session-host}))])))))

(def ^:private marker ";; AUTO-GENERATED by nido — do not edit\n")

(defn ^{:malli/schema [:=> [:cat :any [:map-of :string :any]] :string]}
  config-text
  "The text config file `data` renders to under `vars`: an EDN map under nido's marker, or a
   string as it renders. Pure."
  [data vars]
  (if (string? data)
    (render data vars)
    (str marker (pr-str (render-all data vars)) "\n")))

(defn- rendered-file
  "Where nido records the text it last rendered to worktree file `f`: under `record-dir`, keyed by
   the file's path. nil without a `record-dir`."
  [record-dir f]
  (when record-dir
    (fs/path record-dir "config-rendered"
             (str (java.util.UUID/nameUUIDFromBytes (.getBytes (str f) "UTF-8"))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:map-of :string :any] :string [:? [:maybe :string]]]
                       [:vector :string]]}
  write-config!
  "Render `decl`'s `:config` under `vars` into the worktree `worktree`, one file per path, each
   relative to it. A file there nido did not write — a person's own `local.edn` — is first moved
   aside to `<path>.nido-backup`, or, where an earlier backup is there already (the person edited
   it again since), to the next free `<path>.nido-backup.<n>` — never over a backup — so no up
   loses any of a person's edits; renaming one back restores it (r6-sessions N3). What nido wrote is known by the marker an EDN file carries, and — a string
   file carries none — by the text nido last rendered there, recorded under `record-dir` (the
   session's state directory) where one is given (r4-sessions N5). Answers the paths written."
  ([decl vars worktree] (write-config! decl vars worktree nil))
  ([decl vars worktree record-dir]
  (vec (for [[path data] (:config decl)
             :let [f   (fs/path worktree (str path))
                   bak (fs/path worktree (str path ".nido-backup"))
                   rec (rendered-file record-dir f)]]
         (do (some-> (fs/parent f) fs/create-dirs)
             (let [text (config-text data vars)
                   was  (when (fs/exists? f) (try (slurp (str f)) (catch Exception _ "")))
                   ours (when (and rec (fs/exists? rec)) (try (slurp (str rec)) (catch Exception _ nil)))]
               (when (and was (not= was text) (not (str/starts-with? was marker)) (not= was ours))
                 (fs/move f (if (fs/exists? bak)
                              (->> (iterate inc 2)
                                   (map #(fs/path worktree (str path ".nido-backup." %)))
                                   (remove fs/exists?)
                                   first)
                              bak)))
               (spit (str f) text)
               (when rec
                 (fs/create-dirs (fs/parent rec))
                 (spit (str rec) text)))
             (str f))))))

;; ── the runtime, through the caller's bounded call ───────────────────────────

(def ^:private call-ms 120000)

(defn- ok? [r] (= 0 (:exit r)))

(defn- why [what r]
  (str what ": " (cond (:timed-out r) "it did not end within its deadline"
                       (:not-started r) (:message r)
                       :else (str "exit " (:exit r) " " (str/trim (str (:err r) " " (:out r)))))))

(defn- must! [call argv & [ms]]
  (let [r (call argv {:timeout-ms (or ms call-ms)})]
    (when-not (ok? r) (throw (ex-info (why (str/join " " (take 4 argv)) r) {:argv argv})))
    r))

(defn- cli [where] (or (:cli where) "docker"))

(def ^:private own-ms
  "The deadline of one of a service's own commands: a step of its init, of a copy's provision or release."
  600000)

(defn- call-own!
  "Run a service's own command `argv` in its container `n`."
  [call where n argv]
  (call (container/own-exec :works (cli where) n argv {}) {:timeout-ms own-ms}))

(defn- must-own!
  "`call-own!`, thrown where it fails."
  [call where n argv]
  (let [r (call-own! call where n argv)]
    (when-not (ok? r)
      (throw (ex-info (why (str (cli where) " exec " n " " (first argv)) r) {:argv (vec argv) :container n})))
    r))

(defn- state-of
  "\"<running> <image>\" of container `n`, or nil where the runtime answered, in its own words, that
   it holds none. Throws, its data's `::unread` saying why, where it could not be read: a service that
   runs is never taken for one that is stopped or gone."
  [call where n]
  (let [r (call [(cli where) "inspect" "--type" "container" "-f" "{{.State.Running}} {{.Config.Image}}" n]
                {:timeout-ms call-ms})]
    (cond (ok? r) (str/trim (str (:out r)))
          (and (not (:timed-out r))
               (re-find #"(?i)no such (container|object)" (str (:err r) " " (:out r)))) nil
          :else (let [w (why (str "inspecting " n) r)]
                  (throw (ex-info (str n " could not be read — " w) {:container n ::unread w}))))))

(defn- image-present? [call where image]
  (ok? (call [(cli where) "image" "inspect" image] {:timeout-ms call-ms})))

(defn- build-dir
  "A fresh directory, on the home volume, a build's Job and the runtime's build both read."
  []
  (let [d (str (core/nido-home) "/runtime/build/"
               (subs (str (random-uuid)) 0 8))]
    (fs/create-dirs d)
    d))

(defn- sq [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- build-image!
  "Build `image` from `build` {:repo :commit :steps}: the repository's tree at the pinned commit,
   exported clean and each step run in it — one :service-build Job, opened through the core, its
   Attempt a capped container of the clutch's release image — then its Dockerfile built with
   BuildKit."
  [call where {:keys [repo commit steps]} image log]
  (let [work (build-dir)
        run  (or (:run-job where) (service-job/command-runner :service-build)
                 (throw (ex-info "no job port is bound: a project's build steps run only as Jobs"
                                 {:reason :no-job-port})))]
    (try
      (log (str "building " image " from " repo " at " commit))
      (let [script (str "set -e; git -C " (sq repo) " cat-file -e " (sq (str commit "^{commit}"))
                        "; git -C " (sq repo) " archive " (sq commit) " | tar -x -C " (sq work)
                        "; cd " (sq work)
                        (apply str (for [st steps]
                                     (str "; " (if (string? st) st (str/join " " (map sq st)))))))
            r (run ["sh" "-c" script] {:dir work :timeout-ms 3600000})]
        (when-not (ok? r)
          (throw (ex-info (why (str "building " image "'s steps") r) {:image image}))))
      (must! call [(cli where) "buildx" "build" "--load" "-q" "--label" "nido.build=service" "-t" image work] 3600000)
      (finally (fs/delete-tree work)))))

(defn- ensure-image! [call where s image log]
  (when-not (image-present? call where image)
    (if (:build s)
      (build-image! call where (:build s) image log)
      (do (log (str "pulling " image))
          (must! call [(cli where) "pull" "-q" image] 1800000)))))

(def ^:private ref-repo
  "The repository nido also tags an image reference's recorded content under (`ref-record`): a name
   that keeps that content named, so never pruned as dangling. Never what is read back: a BuildKit
   build can name its output anything, nido's names included, so the record itself is a file on the
   control volume (`nido.platform.runtime/record-image!`)."
  "nido-ref")

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  ref-record
  "The key — and the tag — that records which content image reference `image` resolved to when
   nido first used it: `nido-ref:<12 hex of its SHA-256>`. Pure."
  [image]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str image) "UTF-8"))]
    (str ref-repo ":" (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 12))))

(defn- id-of [call where image]
  (let [r  (call [(cli where) "image" "inspect" "-f" "{{.Id}}" image] {:timeout-ms call-ms})
        id (str/trim (str (:out r)))]
    (when (and (ok? r) (re-matches #"sha256:[0-9a-f]{64}" id)) id)))

(defn ^{:malli/schema [:=> [:cat fn? :map fn? :string :boolean] :string]}
  resolve-image!
  "The content id (`sha256:<id>`) image reference `image` is run by: the one recorded for it
   (`ref-record`, on the control volume: `nido.platform.runtime/recorded-image`) where the runtime
   still holds it, else — made where missing by `ensure!` — the one it names now, recorded. So the
   reference is resolved once, at the first bring-up that uses it, and a later tag of that name (a
   CI build, which may tag any name) never changes what runs (§7: every container runs from its
   image's content id). `again?` resolves it anew, as a person's advance does."
  [call where ensure! image again?]
  (let [rec (ref-record image)]
    (or (when-not again? (runtime/recorded-image call rec))
        (do (ensure!)
            (let [id (or (id-of call where image)
                         (throw (ex-info (str "the image " image " is not in the runtime") {:image image})))]
              (call [(cli where) "image" "tag" id rec] {:timeout-ms call-ms})
              (runtime/record-image! rec id))))))

(defn- service-image!
  "The content id project service `s` (its rendered :image `image`) runs: `resolve-image!`, pulling
   or building it where missing."
  [call where s image log again?]
  (resolve-image! call where #(ensure-image! call where s image log) image again?))

(defn- http-ok? [url]
  (try (let [^java.net.HttpURLConnection c (.openConnection (java.net.URL. url))]
         (.setConnectTimeout c 3000)
         (.setReadTimeout c 5000)
         (.setInstanceFollowRedirects c false)
         (try (< (.getResponseCode c) 400) (finally (.disconnect c))))
       (catch Exception _ false)))

(defn- tcp-ok? [host port]
  (try (with-open [s (java.net.Socket.)]
         (.connect s (java.net.InetSocketAddress. ^String host (int port)) 2000) true)
       (catch Exception _ false)))

(defn ^{:malli/schema [:=> [:cat fn? :map :string :string [:maybe :map] [:maybe :int]] :boolean]}
  healthy?
  "Whether the service in container `n`, answering as `host`, is healthy by `health`: {:exec
   argv} exits 0 inside it, {:http path} answers below 400 at `host`:`port`, {:tcp true} — or no
   health but a port — accepts a connection there; with neither, it runs — thrown where that could
   not be read."
  [call where n host health port]
  (cond
    (:exec health) (ok? (call (container/own-exec :asks (cli where) n (map str (:exec health)) {:timeout-ms 60000}) {:timeout-ms 60000}))
    (:http health) (http-ok? (str "http://" host ":" port (:http health)))
    port           (tcp-ok? host port)
    :else          (str/starts-with? (str (state-of call where n)) "true")))

(defn- file-end
  "The end of the text file at `path`, up to 16000 bytes; \"\" where it cannot be read."
  [path]
  (try
    (with-open [f (java.io.RandomAccessFile. (str path) "r")]
      (let [start (max 0 (- (.length f) 16000))
            buf   (byte-array (- (.length f) start))]
        (.seek f start)
        (.readFully f buf)
        (String. buf "UTF-8")))
    (catch Exception _ "")))

(defn ^{:malli/schema [:=> [:cat :string :string :int] [:vector :string]]}
  run-lines
  "What session service `svc`'s command printed in the run that says why it is not healthy, read from
   the end of its log `text` between the supervisor's own lines
   (`nido.session.container/supervise-script`): of the runs that ended since `since` (epoch ms) and
   printed anything, the last — a service that keeps exiting; else the run under way, whatever it
   printed. The log is appended to across the container's lives, so an earlier run's error is never
   quoted for this one. Pure."
  [svc text since]
  (let [starts (str "nido: " svc " starting ")
        ended  (str "nido: " svc " exited ")
        at     #(try (.toEpochMilli (java.time.Instant/parse (str/trim (subs % (count starts))))) (catch Exception _ nil))
        runs   (reduce (fn [rs l]
                         (cond (str/starts-with? l starts) (conj rs {:lines [] :at (at l)})
                               (str/starts-with? l ended)  (conj (pop rs) (assoc (peek rs) :ended? true))
                               :else (conj (pop rs) (update (peek rs) :lines conj l))))
                       [{:lines []}]
                       (remove str/blank? (str/split-lines text)))
        ;; a run ended just before the next began; the log's times are whole seconds
        since? (fn [[r nxt]] (and (:ended? r) (or (nil? nxt) (nil? (:at nxt)) (<= (- since 1000) (:at nxt)))))]
    (:lines (or (->> (map vector runs (concat (rest runs) [nil]))
                     (filter #(and (since? %) (seq (:lines (first %)))))
                     last first)
                (peek runs)))))

(defn- complaint
  "The line of `lines` that says what went wrong — the last that names an error — or nil. It is what a
   failure is told from another by, wherever in the quoted end of a log it stands."
  [lines]
  (last (filter #(re-find #"(?i)error|exception|fatal|fail|cannot|could not|unable|refused|denied|not found|no such" %) lines)))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :int] :any]}
  await-healthy!
  "Wait up to `ms` for service `svc` ({:name :container :host :health :port :log-file}) to be
   `healthy?`; throws where it is not, naming the service — never its container, whose name is one
   session's, so one failure of two sessions is one cause — and quoting the end of its own log:
   `:log-file`, which a session service's output goes to (`run-lines`), else what its container
   printed. A container that could not be read is asked again until then, and said to be unread where
   the last look still could not. The exception's data holds the container, the log file as
   :log-path, and :unhealthy, what its cause is keyed by: the service, and the line that says what
   went wrong, where one does."
  [call where {:keys [container host health port log-file] svc :name} ms]
  (let [begun (System/currentTimeMillis)
        end   (+ begun ms)]
    (loop []
      (let [seen   (try (healthy? call where container host health port)
                        (catch clojure.lang.ExceptionInfo e
                          (if (::unread (ex-data e)) e (throw e))))
            unread (::unread (ex-data seen))]
        (cond (true? seen) true
             (< (System/currentTimeMillis) end) (do (Thread/sleep 1000) (recur))
             unread (throw (ex-info (str svc " is not known to be healthy after " (quot ms 1000)
                                         "s: its container could not be read: "
                                         (str/replace unread container "its container"))
                                    {:container container :service svc
                                     :unhealthy {:service svc :line "its container could not be read"}}
                                    seen))
             :else (let [lines (if log-file
                                 (run-lines svc (file-end log-file) begun)
                                 (let [t (call [(cli where) "logs" "--tail" "8" container] {:timeout-ms call-ms})]
                                   (remove str/blank? (str/split-lines (str (:out t) (:err t))))))]
                     (throw (ex-info (str svc " is not healthy after " (quot ms 1000) "s: "
                                          (if (seq lines) (str/join " / " (take-last 8 lines)) "it printed nothing"))
                                     (cond-> {:container container :service svc
                                              :unhealthy (cond-> {:service svc} (complaint lines) (assoc :line (complaint lines)))}
                                       log-file (assoc :log-path (str log-file)))))))))))

(defn- awaited
  "Project service `s` of `project`, in container `n`, as `await-healthy!` waits for it."
  [project s n]
  {:name (svc-name s) :container n :host (host-of project (svc-name s)) :health (:health s) :port (:port s)})

;; ── one bring-up of a project's services at a time ─────────────────────────────

(def ^:private services-wait-ms
  "How long a bring-up of a project's services waits for another one of the same project: long
   enough for a first one to pull or build its images."
  (* 60 60 1000))

(defn- with-services-lock
  "Run `f` holding the lock on `where`'s project's services in its clutch, so two bring-ups — two
   sessions' cold ups, an advance — never race to create one container, nor two ups to build one
   image. An advance builds before it takes the lock, so it and an up may each build the same image;
   what either builds is the same pinned content. Inside the lock an up may build an image, whose Job
   waits to be admitted: a start already admitted that waits here then holds its place until that
   build ends (a cold up of a session has its built services up before it is admitted,
   `nido.session.lifecycle/before-admission!`)."
  [{:keys [clutch project log] :or {log (fn [_])}} f]
  (lock/with-lock* (str "services-" clutch "-" project) (str "services of " project)
    {:wait-ms services-wait-ms
     :on-wait (fn [h] (log (str "waiting for " (:label h) " to bring " project "'s services up")))}
    f))

;; ── releases owed ───────────────────────────────────────────────────────────────

(defn- owed-dir [{:keys [clutch project]}]
  (str (fs/path (core/nido-home) "runtime" "owed-releases" (str clutch) (str project))))

(defn- owe-release!
  "Record that session `sid`'s copy of service `svc` is still to be released by `argvs` in
   container `n`: its service could not be reached when its session was released. The next
   bring-up of that service makes it (`pay-owed-releases!`)."
  [where svc sid n argvs]
  (let [d (owed-dir where)]
    (fs/create-dirs d)
    (spit (str (fs/path d (str svc "--" sid ".edn"))) (pr-str {:service svc :session-id sid :container n :release argvs}))))

(defn- owed-file [where svc sid] (str (fs/path (owed-dir where) (str svc "--" sid ".edn"))))

(defn- pay-owed-release!
  "Make the release owed of session id `sid`'s copy of service `svc`, if one is: true where none
   is owed or it was made now (its record gone), false where it failed (it stays owed)."
  [call where svc sid]
  (let [f (owed-file where svc sid)]
    (or (not (fs/exists? f))
        (let [{:keys [container release]} (try (clojure.edn/read-string (slurp f)) (catch Exception _ nil))]
          (when (and container (every? #(ok? (call-own! call where container %)) release))
            (fs/delete-if-exists f)
            true)))))

(defn- pay-owed-releases!
  "Make every release owed of service `svc` of `where`'s project, now that it answers: answers the
   session ids released; one that fails stays owed."
  [call where svc]
  (let [d (owed-dir where)]
    (vec (for [f (when (fs/exists? d) (fs/list-dir d (str svc "--*.edn")))
               :let [{:keys [container release session-id]} (try (clojure.edn/read-string (slurp (str f)))
                                                                   (catch Exception _ nil))]
               :when (and container
                          (every? #(ok? (call-own! call where container %)) release))]
           (do (fs/delete-if-exists f) session-id)))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map] [:sequential :map]]}
  services-up!
  "Bring every project service `decl` declares up for `where` ({:clutch :project :cli :log}),
   idempotently: its image pulled or built where missing and run by the content id first resolved
   for it (`resolve-image!`), its container started where missing or
   stopped, left where it runs, then awaited healthy and its `:init` run. A container running
   another image than the declaration's is refused, naming `nido:service:advance`. Answers one
   {:name :did} each."
  [call {:keys [clutch project log] :or {log (fn [_])} :as where} decl]
  (with-services-lock where
   #(vec
   (for [s (of-scope decl :project)
         :let [image (image-of project s)
               n     (container-name clutch project (svc-name s))
               t0    (System/currentTimeMillis)]]
     (let [id (service-image! call where s image log false)
           st (state-of call where n)
           did (cond
                 (nil? st) (do (must! call (service-argv where s id)) :started)
                 (not (str/ends-with? st (str " " id)))
                 (throw (ex-info (str (svc-name s) " runs " (subs st (inc (str/index-of st " "))) " but the declaration names "
                                      image " (" id "): advance it with bb nido:service:advance :project " project " "
                                      (svc-name s))
                                 {:container n :declared image :id id}))
                 (str/starts-with? st "false") (do (must! call [(cli where) "start" n]) :restarted)
                 :else :running)]
       (await-healthy! call where (awaited project s n)
                       (or (:ready-timeout-ms s) 300000))
       (doseq [argv (:init s)]
         (must-own! call where n (map str (render-all argv (base-vars project s)))))
       (doseq [r (pay-owed-releases! call where (svc-name s))]
         (log (str (svc-name s) ": the release owed of " r " made")))
       (log (str (svc-name s) ": " (name did) ", healthy as " (host-of project (svc-name s))
                 " in " (- (System/currentTimeMillis) t0) " ms"))
       {:name n :did did})))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :string] :map]}
  advance!
  "Replace project service `svc`'s container with one on the image its declaration names now —
   resolved anew to the content it names (`resolve-image!`) — keeping its data volume, and await it
   healthy. Answers {:name :image :id}."
  [call {:keys [clutch project] :as where} decl svc]
  (let [s (or (first (filter #(= svc (svc-name %)) (of-scope decl :project)))
              (throw (ex-info (str project " declares no project service " svc) {})))
        image (image-of project s)
        n (container-name clutch project svc)]
    ;; made before the lock is taken: a build runs in a Job that waits to be admitted, and a start
    ;; already admitted waits on the lock
    (ensure-image! call where s image (or (:log where) (fn [_])))
    (with-services-lock where
      (fn []
        (let [id (service-image! call where s image (or (:log where) (fn [_])) true)]
          (call [(cli where) "rm" "-f" n] {:timeout-ms call-ms})
          (must! call (service-argv where s id))
          (await-healthy! call where (awaited project s n) (or (:ready-timeout-ms s) 300000))
          {:name n :image image :id id})))))

(defn- marker-file [state-dir svc] (str (fs/path state-dir (str "provisioned-" svc))))

(defn- read-marker
  "Session state `state-dir`'s record of its copy of service `svc`: {:state :started|:done
   :container :release [argv …]}, a marker written by an older nido read as done; nil for none."
  [state-dir svc]
  (let [f (marker-file state-dir svc)]
    (when (fs/exists? f)
      (let [v (try (clojure.edn/read-string (slurp f)) (catch Exception _ nil))]
        (if (map? v) v {:state :done})))))

(defn- steps [x] (if (vector? (first x)) x [x]))

(defn- session-vars [project s session]
  (merge (base-vars project s) {"session.id" (session-id session) "session.name" session}))

(defn- run-release!
  "Run a copy's `release` argvs in container `n`: true where each exited 0."
  [call where n release]
  (every? #(ok? (call-own! call where n %)) release))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :string :string] [:vector :string]]}
  provision!
  "Make session `session` its copy of every project service `decl` declares one of (`:session
   :provision`, run in the service's container), resumably. Before the first step runs the
   session's state directory `state-dir` records the copy as started, with the release that undoes
   it rendered; once every step succeeded, as done, and a later up makes none. A step that fails
   undoes what the steps before it made (the release) and throws; one a kill interrupted is undone
   by the next up before it provisions again — so a provision that failed partway never leaves a
   copy the next one trips on. Answers the services provisioned now."
  [call {:keys [clutch project log] :or {log (fn [_])} :as where} decl session state-dir]
  (fs/create-dirs state-dir)
  (vec (for [s (of-scope decl :project)
             :let [pv (get-in s [:session :provision])
                   svc (svc-name s)
                   m  (read-marker state-dir svc)]
             :when (and pv (not= :done (:state m)))]
         (let [vars (session-vars project s session)
               n    (container-name clutch project svc)
               rel  (mapv #(mapv str (render-all % vars)) (steps (get-in s [:session :release])))
               rel  (if (get-in s [:session :release]) rel [])
               record! (fn [st] (spit (marker-file state-dir svc)
                                      (pr-str {:state st :container n :release rel :at (str (java.time.Instant/now))})))]
           ;; A copy whose release is still owed is undone before it is made again: a new copy
           ;; over an old one's leftovers (its databases, its role) fails, or worse, works on them.
           (when-not (pay-owed-release! call where svc (session-id session))
             (throw (ex-info (str svc ": the release of " session "'s previous copy is owed and failed again — "
                                  "fix what it trips on, then up again")
                             {:service svc :owed (owed-file where svc (session-id session))})))
           (when m
             (log (str svc ": a provision of " session " that did not finish is undone first"))
             (when-not (run-release! call where (:container m n) (or (:release m) rel))
               (throw (ex-info (str svc ": undoing the unfinished provision of " session " failed") {:service svc}))))
           (record! :started)
           (try
             (doseq [argv (steps pv)]
               (must-own! call where n (map str (render-all argv vars))))
             (catch Exception e
               (when (run-release! call where n rel)
                 (fs/delete-if-exists (marker-file state-dir svc)))
               (throw e)))
           (record! :done)
           svc))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :string :string] [:vector :string]]}
  release!
  "Release session `session`'s copy of every project service `decl` declares a `:session
   :release` for, and of every one its state directory `state-dir` records a copy of — a service
   since renamed or dropped is released by the release recorded when its copy was made. Each
   release must be idempotent: it runs whether or not a copy was made, so a session whose
   provision failed partway, or whose record is gone, leaks nothing. A service whose container does
   not run or could not be read, or a release that fails, is owed — made at the service's next bring-up
   (`services-up!`) and before the session's next provision — never thrown; either way the copy's
   record goes, so no later up takes the copy as made.
   Answers the services released or owed."
  [call {:keys [clutch project log] :or {log (fn [_])} :as where} decl session state-dir]
  (let [declared (into {} (for [s (of-scope decl :project)
                                :when (get-in s [:session :release])]
                            [(svc-name s) {:container (container-name clutch project (svc-name s))
                                           :release (mapv #(mapv str (render-all % (session-vars project s session)))
                                                          (steps (get-in s [:session :release])))}]))
        recorded (into {} (for [f (when (and state-dir (fs/exists? state-dir))
                                    (fs/list-dir state-dir "provisioned-*"))
                                :let [svc (subs (str (fs/file-name f)) (count "provisioned-"))
                                      m (read-marker state-dir svc)]
                                :when (seq (:release m))]
                            [svc (select-keys m [:container :release])]))
        all (merge recorded declared)]
    (vec (for [[svc {:keys [container release]}] (sort-by key all)]
           (let [st (try (state-of call where container)
                         (catch clojure.lang.ExceptionInfo e
                           (if (::unread (ex-data e)) e (throw e))))]
             (cond
               ;; not known to be stopped: nothing is run in it, and nothing says it does not run
               (instance? Throwable st)
               (do (owe-release! where svc (session-id session) container release)
                   (log (str "warning: " svc ": " (ex-message st) " — " session "'s release is owed to the next "
                             "bring-up of " svc ", and to " session "'s next provision")))
               (not (str/starts-with? (str st) "true"))
               (do (owe-release! where svc (session-id session) container release)
                   (log (str svc ": " container " does not run — " session "'s release is owed to its next up")))
               ;; A release that fails part-way stays owed, like one whose service did not answer:
               ;; the copy is no longer the session's (its record goes, so the next up provisions
               ;; again, paying the release first), and the verb that released it is not wedged.
               (not (run-release! call where container release))
               (do (owe-release! where svc (session-id session) container release)
                   (log (str "warning: " svc ": releasing " session "'s copy failed — the release is owed "
                             "to the next bring-up of " svc ", and to " session "'s next provision")))
               :else nil)
             (when state-dir (fs/delete-if-exists (marker-file state-dir svc)))
             svc)))))
