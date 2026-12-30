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
            [clojure.set :as set]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.io :as io]
            [nido.platform.lock :as lock]
            [nido.platform.presence :as presence]
            [nido.platform.enclosure.container :as container]
            [nido.platform.runtime :as runtime]
            [nido.platform.sealed :as sealed]
            [nido.session.service-job :as service-job])
  (:import [java.nio.channels FileChannel]
           [java.nio.file OpenOption Path StandardOpenOption]
           [java.util.concurrent.locks ReentrantLock]))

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
   loses any of a person's edits; renaming one back restores it (r6-sessions N3). A Job writes the
   worktree and may choose the text, so no link there is followed (`nido.platform.sealed/write-below!`):
   a path that passes one is refused. What nido wrote is known by the marker an EDN file carries, and — a string
   file carries none — by the text nido last rendered there, recorded under `record-dir` (the
   session's state directory) where one is given (r4-sessions N5). Answers the paths written."
  ([decl vars worktree] (write-config! decl vars worktree nil))
  ([decl vars worktree record-dir]
  (vec (for [[path data] (:config decl)
             :let [f   (fs/path worktree (str path))
                   bak (fs/path worktree (str path ".nido-backup"))
                   rec (rendered-file record-dir f)]]
         (do (sealed/make-parents-below! worktree f)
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
               (sealed/write-below! worktree f text)
               (when rec (sealed/write-below! record-dir rec text)))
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

(defn- time-left
  "How long a call `where` makes may take: `most`, or what is left to `where`'s `:until` (epoch ms) where that is
   less; nil with less than a second left, when none is begun."
  [{:keys [until]} most]
  (let [left (if until (min most (- until (System/currentTimeMillis))) most)]
    (when (<= 1000 left) left)))

(defn- call-within!
  "`call` with `argv`, for `time-left`; not started where there is none."
  [call where argv most]
  (if-let [left (time-left where most)]
    (call argv {:timeout-ms left})
    {:not-started true :message "no time was left for it"}))

(defn- call-own!
  "Run a service's own command `argv` in its container `n`, within `where`'s time (`time-left`)."
  [call where n argv]
  (call-within! call where (container/own-exec :works (cli where) n argv {}) own-ms))

(defn- must-own!
  "`call-own!`, thrown where it fails."
  [call where n argv]
  (let [r (call-own! call where n argv)]
    (when-not (ok? r)
      (throw (ex-info (why (str (cli where) " exec " n " " (first argv)) r) {:argv (vec argv) :container n})))
    r))

(defn- read-of
  "What the runtime's inspect of container `n` answers in `format`, or nil where the runtime answered, in
   its own words, that it holds none. Throws, its data's `::unread` saying why, where it could not be
   read: a service that runs is never taken for one that is stopped or gone."
  [call where n format]
  (let [r (call-within! call where [(cli where) "inspect" "--type" "container" "-f" format n] call-ms)]
    (cond (ok? r) (str/trim (str (:out r)))
          (and (not (:timed-out r))
               (re-find #"(?i)no such (container|object)" (str (:err r) " " (:out r)))) nil
          :else (let [w (why (str "inspecting " n) r)]
                  (throw (ex-info (str n " could not be read — " w) {:container n ::unread w}))))))

(defn- state-of
  "\"<running> <image>\" of container `n`, as `read-of` reads it."
  [call where n]
  (read-of call where n "{{.State.Running}} {{.Config.Image}}"))

(def ^:private owner-format
  "What names a container's own id and whose it is, by the labels nido starts each with."
  (str "{{.Id}}\t" (str/join "\t" (for [l ["clutch" "role" "session" "service"]] (str "{{index .Config.Labels \"nido." l "\"}}")))))

(defn ^{:malli/schema [:=> [:cat fn? :map :string [:enum "session" "service"] :string] [:maybe :string]]}
  own-container
  "The id of container `n` where its labels say it is `role` `of` (`<project>/<name>`) of `where`'s
   clutch; nil where the runtime holds none by that name. A name alone says nothing: project `p`'s
   service `pg` and its session `pg` would be named alike, as would `p-q`/`r` and `p`/`q-r`. Throws, naming both,
   where it is another's (its data's `:another`, who), and where it could not be read."
  [call {:keys [clutch] :as where} n role of]
  (let [r (call-within! call where [(cli where) "inspect" "--type" "container" "-f" owner-format n] call-ms)]
    (cond
      (ok? r)
      (let [[id c r' session service] (map str/trim (str/split (str/trim (str (:out r))) #"\t" -1))
            its (if (= "session" r') session service)]
        (if (= [clutch role of] [c r' its])
          id
          (let [who (if (some str/blank? [c r' its]) "no session's or service's of nido's" (str r' " " its " of clutch " c))]
            (throw (ex-info (str "container " n " is " who ", not " role " " of "'s: the two would have one name, so one of them needs another")
                            {:reason :another-s-container :container n :another who ::unread "it is another's"})))))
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

(def ^:private services-wait-ms
  "How long a bring-up of a project's services waits for another one of the same project, and an
   image build for another one of the clutch: long enough for a first one to pull or build its images."
  (* 60 60 1000))

(defn- build-image!
  "Build `image` from `build` {:repo :commit :steps}: the repository's tree at the pinned commit,
   exported clean and each step run in it — one :service-build Job, opened through the core, its
   Attempt a capped container of the clutch's release image — then its Dockerfile built with
   BuildKit, by the daemon and so in no Job: one such build at a time in `where`'s clutch."
  [call {:keys [clutch] :as where} {:keys [repo commit steps]} image log]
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
      (lock/with-lock* (str "service-image-" clutch) (str "image " image)
        {:wait-ms services-wait-ms :on-wait (fn [h] (log (str "waiting for " (:label h) " to be built")))}
        #(must! call [(cli where) "buildx" "build" "--load" "-q" "--label" "nido.build=service" "-t" image work] 3600000))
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

(defn- owed-file [where svc sid] (str (fs/path (owed-dir where) (str svc "--" sid ".edn"))))

(defonce ^:private owed-locks (atom {}))

(defn- with-owed
  "Run `f` holding the record of what is owed of session `sid`'s copy of service `svc`, from reading it until
   the releases it names were run and it says what is left: so none is made over a copy a provision makes
   meanwhile. Only where there is such a record, since only its own session, one verb at a time, ever makes
   one: with nothing owed nobody else touches that copy. With `:always?` also where there is none, for one
   who writes it and then runs what it names. Held by another process or thread, it is waited
   for, or, `:unless-held?`, left: nil."
  [where svc sid {:keys [unless-held? always?]} f]
  (if-not (or always? (presence/present? (owed-file where svc sid)))
    (f)
    (let [p (fs/path (str (owed-dir where) ".locks") (str svc "--" sid))
          ^ReentrantLock l (get (swap! owed-locks update (str p) #(or % (ReentrantLock.))) (str p))]
      (when (if unless-held? (.tryLock l) (do (.lock l) true))
        (try
          (fs/create-dirs (fs/parent p))
          (with-open [ch (FileChannel/open ^Path p (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
            (loop []
              (cond (.tryLock ch) (f)
                    unless-held? nil
                    :else (do (Thread/sleep 200) (recur)))))
          (finally (.unlock l)))))))

(defn- owed-release
  "The release record `f` holds: {:service :session-id :container :releases [[argv …] …] :held}, nil
   where it does not read as one. `:held` where its session has a copy again."
  [f]
  (try (let [{:keys [container release releases] :as o} (clojure.edn/read-string (slurp (str f)))]
         (when container
           (assoc (dissoc o :release) :releases (or releases (when (seq release) [release])))))
       (catch Exception _ nil)))

(defn- owe-releases!
  "Record that `releases` are what is still to be made for session `sid`'s copy of service `svc` in
   container `n`, in place of what was recorded; none, and nothing is owed. The next bring-up of that
   service makes them (`pay-owed-releases!`), unless they are `held?`: owed of a copy made before the
   one the session has now, which they could take with them, so they wait for that one's release."
  [where svc sid n releases held?]
  (let [f (owed-file where svc sid)]
    (if (empty? releases)
      (fs/delete-if-exists f)
      (do (fs/create-dirs (owed-dir where))
          (io/write-edn! f (cond-> {:service svc :session-id sid :container n :releases (vec releases)}
                             held? (assoc :held true)))))))

(defn- look-at
  "Which run of container `n` this is (`:start`: that it runs, its id and when it was started) and the commands
   the runtime has under way in it (`:execs`, their ids: it lists one from before it starts until it exited; nil
   where the answer is neither a list of ids nor the `null` that stands for none); nil where it holds no such container. Throws as `read-of` does."
  [call where n]
  (when-let [o (read-of call where n "{{.State.Running}} {{.Id}} {{.State.StartedAt}}\t{{json .ExecIDs}}")]
    (let [[start execs] (str/split o #"\t" 2)]
      {:start (str/trim start)
       :execs (when (re-matches #"null|\[\]|\[\"[0-9a-f]{64}\"(,\"[0-9a-f]{64}\")*\]" (str/trim (str execs)))
                (set (re-seq #"[0-9a-f]{64}" execs)))})))

(defn- may-run
  "Why a command run on session `sid`'s copy of service `svc` may still be running, or nil. `run-on-copy!`
   records one before it starts and takes the record away once it saw the end, so a record left is of one
   that outlived its caller: the client's end does not end what it started in the container. It is over once
   that run of the container is, or once none of the commands under way there at the first look since is still."
  [call where svc sid]
  (let [f (str (owed-file where svc sid) ".running")]
    (when (presence/present? f)
      (let [{:keys [container start execs] :as was} (try (clojure.edn/read-string (slurp f)) (catch Exception _ nil))
            now  (when container
                   (try (look-at call where container)
                        (catch clojure.lang.ExceptionInfo e (if (::unread (ex-data e)) e (throw e)))))
            left (when-let [es (:execs now)] (cond->> es execs (set/intersection execs)))]
        (if (and container (not (instance? Throwable now)) (or (not= start (:start now)) (and left (empty? left))))
          (do (fs/delete-if-exists f) nil)
          (do (when left (io/write-edn! f (assoc was :execs left)))
              (str "a command run on that copy before was not seen to end and may still run"
                   (if container (str " in " container ": wait for it, or end it with " (cli where) " restart " container) "")
                   " (" f (when (instance? Throwable now) (str "; " (ex-message now))) ")")))))))

(def ^:private end-unseen
  "What the client says where it lost the runtime, or where the clutch's gate (`nido.platform.docker-gate`)
   answered it instead of a runtime that did not: to the start of a command the client names the status alone,
   to its look at how the command ended the gate's words. The gate says the same words before a command
   starts, so one that never began may be taken for one that did."
  (re-pattern (str "(?i)error during connect|cannot connect to the docker daemon|unexpected eof|connection reset|broken pipe"
                   "|unable to upgrade to \\S+, received 502"
                   "|nido gate: (the runtime closed the connection without an answer"
                   "|(exec|container) \\S+ could not be read"
                   "|the runtime did not say which clutches it holds"
                   ;; it knows its caller by asking the runtime
                   "|the clutch's gate answers only a container of its clutch)")))

(defn- seen-to-end?
  "Whether result `r` of a command says that it ended, or never began: not where its client was ended, by its
   deadline or a signal, or did not hear from the runtime (`end-unseen`)."
  [r]
  (or (:not-started r)
      (and (int? (:exit r)) (<= 0 (:exit r) 127)
           (not (and (pos? (:exit r)) (re-find end-unseen (str (:err r))))))))

(defn- run-on-copy!
  "Run `argvs` in service `svc`'s container `n`, on session `sid`'s copy of it, in order, up to one that fails:
   nil where each exited 0, else the failing one's result with its `:argv`, `:begun` where one was run, and
   `:may-run` where it may run on. Where an earlier one may still run (`may-run`), or the container is not that
   service's by its labels (`own-container`), none is run; they run in the one of the id read with those."
  [call {:keys [project] :as where} svc sid n argvs]
  (when (seq argvs)
    (let [before (may-run call where svc sid)
          id     (when-not before
                   (try (own-container call where n "service" (str project "/" svc))
                        (catch clojure.lang.ExceptionInfo e (if (::unread (ex-data e)) e (throw e)))))
          now    (if (or (nil? id) (instance? Throwable id))
                   id
                   (try (look-at call where id)
                        (catch clojure.lang.ExceptionInfo e (if (::unread (ex-data e)) e (throw e)))))]
      (if-not (:start now)
        {:not-started true :argv (first argvs)
         :message (or before (some-> now ex-message) (str "there is no container " n))}
        (let [f (str (owed-file where svc sid) ".running")]
          (fs/create-dirs (owed-dir where))
          (io/write-edn! f {:container n :start (:start now)})
          (let [bad (some (fn [[i argv]]
                            (let [r (call-own! call where id argv)]
                              (when-not (ok? r)
                                (cond-> (assoc r :argv (vec argv)) (or (pos? i) (not (:not-started r))) (assoc :begun true)))))
                          (map-indexed vector argvs))]
            (if (or (nil? bad) (seen-to-end? bad))
              (do (fs/delete-if-exists f) bad)
              (assoc bad :may-run (may-run call where svc sid)))))))))

(defn- try-releases
  "Run each of `releases` of session `sid`'s copy of `svc` in container `n`, whatever the others did, and
   answer [release result] of each that failed. One is made where each of its argvs exited 0."
  [call where svc sid n releases]
  (vec (for [release releases
             :let [bad (run-on-copy! call where svc sid n release)]
             :when bad]
         [release bad])))

(defn- failed-releases
  "`try-releases`'s failed ones alone."
  [call where svc sid n releases]
  (mapv first (try-releases call where svc sid n releases)))

(defn- if-never [f]
  (str "; if it never can be made, clear by hand what that copy left and remove " f))

(def ^:private pay-ms
  "How long one bring-up of a service may spend on the releases owed of it, which are other sessions', its looks
   at the container included."
  10000)

(defn- pay-owed-releases!
  "Make the releases owed of service `svc` of `where`'s project, now that it answers, for as long as `pay-ms`:
   answers the session ids whose every one was made; one that fails stays owed, and is said, as is a record that
   does not read, which is kept. A record another is at work on is left to it, one there was no time to begin on
   is left owed, neither said, and what outlasts the time is left running and settled at a later look
   (`may-run`): no session's bring-up waits for another's release longer than that."
  [call {:keys [log] :or {log (fn [_])} :as where} svc]
  (let [d     (owed-dir where)
        where (assoc where :until (+ (System/currentTimeMillis) pay-ms))]
    (vec (for [f     (when (fs/exists? d) (fs/list-dir d (str svc "--*.edn")))
               :let  [sid (subs (str (fs/file-name f)) (count (str svc "--")) (- (count (str (fs/file-name f))) 4))]
               :when (with-owed where svc sid {:unless-held? true}
                       #(let [{:keys [container releases session-id held] :as owed} (owed-release f)]
                          (cond
                            (nil? owed)
                            (when (presence/present? (str f))
                              (log (str "warning: " svc ": the release owed of " sid " does not read, and is kept" (if-never f)))
                              nil)
                            (and (= sid session-id) (not held) (time-left where call-ms))
                            (let [failed (try-releases call where svc sid container releases)
                                  ;; none of its commands was run, for want of time
                                  unbegun? (fn [[_ r]] (and (:not-started r) (not (:begun r)) (nil? (time-left where call-ms))))
                                  tell   (first (remove unbegun? failed))
                                  still  (when tell (may-run call where svc sid))]
                              (owe-releases! where svc sid container (map first failed) false)
                              (when-let [[_ r] tell]
                                (log (str "warning: " svc ": a release owed of " sid " was not made and stays owed"
                                          (cond still (str "; " still) (:not-started r) (str "; " (:message r))) (if-never f))))
                              (empty? failed)))))]
           sid))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map] [:sequential :map]]}
  services-up!
  "Bring every project service `decl` declares up for `where` ({:clutch :project :cli :log}),
   idempotently: its image pulled or built where missing and run by the content id first resolved
   for it (`resolve-image!`), its container started where missing or
   stopped, left where it runs, then awaited healthy and its `:init` run. A container running
   another image than the declaration's is refused, naming `nido:service:advance`; so is one that is
   not this service's (`own-container`). Answers one
   {:name :did} each."
  [call {:keys [clutch project log] :or {log (fn [_])} :as where} decl]
  (let [up (with-services-lock where
   #(vec
   (for [s (of-scope decl :project)
         :let [image (image-of project s)
               n     (container-name clutch project (svc-name s))
               t0    (System/currentTimeMillis)]]
     (let [id (service-image! call where s image log false)
           _  (own-container call where n "service" (str project "/" (svc-name s)))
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
       (log (str (svc-name s) ": " (name did) ", healthy as " (host-of project (svc-name s))
                 " in " (- (System/currentTimeMillis) t0) " ms"))
       {:name n :did did}))))]
    ;; outside the lock: a release is one session's, and no other's bring-up waits for it
    (doseq [s (of-scope decl :project)
            r (pay-owed-releases! call where (svc-name s))]
      (log (str (svc-name s) ": the release owed of " r " made")))
    up))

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
    (own-container call where n "service" (str project "/" svc))
    ;; made before the lock is taken: a build runs in a Job that waits to be admitted, and a start
    ;; already admitted waits on the lock
    (ensure-image! call where s image (or (:log where) (fn [_])))
    (with-services-lock where
      (fn []
        (let [id (service-image! call where s image (or (:log where) (fn [_])) true)]
          (when-let [old (own-container call where n "service" (str project "/" svc))]
            (call [(cli where) "rm" "-f" old] {:timeout-ms call-ms}))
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

(defn- undo-previous!
  "Undo what an earlier copy of session `session`'s of service `svc` left in container `n`, before
   one is made over it: each release owed of it, and that of a provision that did not finish, which
   `marker` records. One that fails stays owed. It refuses the new copy, unless it is another than
   `declared`, the release declared now, and that one was made: what the declaration makes is then
   undone, and a release that can no longer run holds no session back. It is then held. One that may still be
   running (`may-run`) holds the new copy back whatever else was made: it could take that copy with it."
  [call {:keys [log] :or {log (fn [_])} :as where} svc n session declared marker state-dir]
  (let [sid    (session-id session)
        f      (owed-file where svc sid)
        owed   (when (presence/present? f)
                 (or (owed-release f)
                     (throw (ex-info (str svc ": the release owed of " session "'s previous copy does not read" (if-never f))
                                     {:service svc :owed f}))))
        before (vec (distinct (concat (:releases owed) (when marker [(or (:release marker) declared)]))))]
    (when marker (log (str svc ": a provision of " session " that did not finish is undone first")))
    (when (seq before)
      (let [tried  (try-releases call where svc sid n before)
            failed (mapv first tried)
            made?  (or (empty? failed)
                       (and (seq declared)
                            (not-any? #{declared} failed)
                            (or (some #{declared} before) (nil? (run-on-copy! call where svc sid n declared)))))
            still  (may-run call where svc sid)
            undone? (and made? (not still))]
        (owe-releases! where svc sid n failed (boolean undone?))
        (when marker (fs/delete-if-exists (marker-file state-dir svc)))
        (when (seq failed)
          (if undone?
            (log (str "warning: " svc ": an earlier release of " session "'s previous copy failed and stays owed, and the "
                      "one declared now was made, so its copy is made again" (if-never f)))
            (throw (ex-info (str svc ": the release of " session "'s previous copy is owed and failed again — "
                                 (or still (some (fn [[_ r]] (when (:not-started r) (:message r))) tried)
                                     "fix what it trips on, then up again") (if-never f))
                            {:service svc :owed f}))))))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :string :string] [:vector :string]]}
  provision!
  "Make session `session` its copy of every project service `decl` declares one of (`:session
   :provision`, run in the service's container), resumably. Before the first step runs the
   session's state directory `state-dir` records the copy as started, with the release that undoes
   it rendered; once every step succeeded, as done, and a later up makes none. A step that fails
   undoes what the steps before it made (the release) and throws; one a kill interrupted is undone
   by the next up before it provisions again (`undo-previous!`) — so a provision that failed partway
   never leaves a copy the next one trips on. A step not seen to end is not undone beside itself: that waits
   until it is over (`may-run`). Answers the services provisioned now."
  [call {:keys [clutch project log] :or {log (fn [_])} :as where} decl session state-dir]
  (fs/create-dirs state-dir)
  (vec (for [s (of-scope decl :project)
             :let [pv (get-in s [:session :provision])
                   svc (svc-name s)
                   sid (session-id session)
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
           (with-owed where svc sid {} #(undo-previous! call where svc n session rel m state-dir))
           (record! :started)
           (when-let [{:keys [argv may-run] :as r}
                      (run-on-copy! call where svc sid n (map #(mapv str (render-all % vars)) (steps pv)))]
             (when-not (run-on-copy! call where svc sid n rel)
               ;; what waited for this copy's own release waits no more
               (with-owed where svc sid {}
                 #(when-let [{:keys [releases held container]} (owed-release (owed-file where svc sid))]
                    (when held (owe-releases! where svc sid container releases false))))
               (fs/delete-if-exists (marker-file state-dir svc)))
             (throw (ex-info (str (why (str (cli where) " exec " n " " (first argv)) r) (when may-run (str "; " may-run)))
                             {:argv argv :container n})))
           (record! :done)
           svc))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :string :string] [:vector :string]]}
  release!
  "Release session `session`'s copy of every project service `decl` declares a `:session
   :release` for, and of every one its state directory `state-dir` records a copy of — a service
   since renamed or dropped is released by the release recorded when its copy was made, and one
   declared otherwise since by both, the recorded first: a copy made as declared then is not undone
   by what is declared now. With them goes what is owed of the session's earlier copies. Each is
   tried whatever the others did, and only one that failed stays owed. Each release must be
   idempotent: it runs whether or not a copy was made, so a session whose provision failed partway,
   or whose record is gone, leaks nothing. A service whose container does not run, could not be read
   or is another's (`own-container`), or a release that fails, is owed — made at the service's next
   bring-up (`services-up!`) and before the session's next provision — never thrown; either way the
   copy's record goes, so no later up takes the copy as made. A record of what is owed that does not read is
   kept as it is, and said, with what else could not be made.
   Answers the services released or owed."
  [call {:keys [clutch project log] :or {log (fn [_])} :as where} decl session state-dir]
  (let [declared (into {} (for [s (of-scope decl :project)
                                :when (get-in s [:session :release])]
                            [(svc-name s) {:container (container-name clutch project (svc-name s))
                                           :releases [(mapv #(mapv str (render-all % (session-vars project s session)))
                                                            (steps (get-in s [:session :release])))]}]))
        recorded (into {} (for [f (when (and state-dir (fs/exists? state-dir))
                                    (fs/list-dir state-dir "provisioned-*"))
                                :let [svc (subs (str (fs/file-name f)) (count "provisioned-"))
                                      m (read-marker state-dir svc)]
                                :when (seq (:release m))]
                            [svc {:container (:container m) :releases [(:release m)]}]))
        sid   (session-id session)
        end   (str "--" sid ".edn")
        owed  (for [f (when (fs/exists? (owed-dir where)) (fs/list-dir (owed-dir where) (str "*" end)))]
                (str/replace (str (fs/file-name f)) end ""))]
    (vec (for [svc (sort (distinct (concat owed (keys recorded) (keys declared))))]
           (with-owed where svc sid {:always? true}
             (fn []
               (let [f    (owed-file where svc sid)
                     was  (owed-release f)
                     lost (and (nil? was) (presence/present? f))
                     ;; one service's container has one name, today's where it is still declared
                     of   (keep #(get % svc) [{svc was} recorded declared])
                     container (:container (last of))
                     releases  (distinct (mapcat :releases of))
                     st (when container
                          (try (some->> (own-container call where container "service" (str project "/" svc))
                                        (state-of call where))
                               (catch clojure.lang.ExceptionInfo e
                                 (if (::unread (ex-data e)) e (throw e)))))
                     owe! #(if lost
                             (log (str "warning: " svc ": the release owed of " session "'s previous copy does not read"
                                       (if-never f)
                                       (when (seq %) (str " — nor is it recorded there that these are still to be made: " (pr-str (vec %))))))
                             (owe-releases! where svc sid container % false))]
                 ;; a copy half released when nido is stopped is one to undo, never one that was made
                 (when-let [m (and state-dir (read-marker state-dir svc))]
                   (spit (marker-file state-dir svc) (pr-str (assoc m :state :started))))
                 (cond
                   (nil? container) (owe! nil)
                   ;; not known to be stopped: nothing is run in it, and nothing says it does not run
                   (instance? Throwable st)
                   (do (owe! releases)
                       (log (str "warning: " svc ": " (ex-message st) " — " session "'s release is owed to the next "
                                 "bring-up of " svc ", and to " session "'s next provision" (if-never f))))
                   (not (str/starts-with? (str st) "true"))
                   (do (owe! releases)
                       (log (str svc ": " container " does not run — " session "'s release is owed to its next up" (if-never f))))
                   ;; A release that fails stays owed, like one whose service did not answer: the copy
                   ;; is no longer the session's (its record goes, so the next up provisions again,
                   ;; paying the release first), and the verb that released it is not wedged.
                   ;; They are recorded owed before the first is run, so nido stopped in between leaves them so;
                   ;; a record that does not read is kept, and its words are said once, below.
                   :else
                   (let [_      (when-not lost (owe! releases))
                         failed (failed-releases call where svc sid container releases)
                         still  (when (seq failed) (may-run call where svc sid))]
                     (owe! failed)
                     (when (seq failed)
                       (log (str "warning: " svc ": releasing " session "'s copy failed — the release is owed "
                                 "to the next bring-up of " svc ", and to " session "'s next provision"
                                 (when still (str "; " still)) (if-never f))))))
                 (when state-dir (fs/delete-if-exists (marker-file state-dir svc)))
                 svc)))))))
