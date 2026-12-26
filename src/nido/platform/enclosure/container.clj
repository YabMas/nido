(ns nido.platform.enclosure.container
  "The container Enclosure driver (OrbStack's or Docker's `docker` CLI), offered only to Job types
   that declare it and never to a Session — the port refuses a :session Enclosure here. An
   Enclosure is one container, named by its id and labelled nido.enclosure=<id>; the kernel of the
   container's VM enforces its caps and its membership is exact.

   `wrap` builds the runtime's run argv: the working directory and every path NIDO_CONTAINER_MOUNTS
   names (separated by the path separator) bind-mounted at the same path — the worktree and the jj
   store — the image NIDO_CONTAINER_IMAGE names, and the setup-token credential
   (CLAUDE_CODE_OAUTH_TOKEN) passed from the environment in place of the Keychain, which no
   container can read.

   HIDES the container runtime's CLI, its mounts and credentials. Every runtime command other than
   the run `wrap` builds is made through the bounded call its caller hands it; it starts nothing
   itself. Its one public var is `driver`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private capabilities
  {:enforcement :kernel :measures #{:mem-peak :cpu} :membership :exact})

(def ^:private id-pattern #"nido-ctr-[0-9a-f]{16}")

(def ^:private label "nido.enclosure")

(def ^:private call-ms 30000)

(defn- runtime []
  (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker"))

(defn- on-path? [cmd]
  (boolean (some #(.canExecute (io/file % cmd))
                 (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator)))))

(defn- nonce []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 16))

(defn- new-id [_owner _class]
  (str "nido-ctr-" (nonce)))

;; The id is a nonce, but a container is offered only to a Job type that declares it, so one of this
;; driver's names a :job Enclosure: what runs in it reads its own marker as an Enclosure's.
(defn- class-of [_id] :job)

(defn- default-caps [_class]
  {:memory (* 8 1024 1024 1024) :tasks 4096})

(defn- wrap [{:keys [id caps]} argv]
  (let [cwd    (System/getProperty "user.dir")
        mounts (distinct (cons cwd (remove str/blank? (str/split (or (System/getenv "NIDO_CONTAINER_MOUNTS") "")
                                                                 (re-pattern java.io.File/pathSeparator)))))]
    {:argv (-> [(runtime) "run" "--rm" "-i" "--name" id "--label" (str label "=" id) "-w" cwd]
               (into (mapcat (fn [m] ["-v" (str m ":" m)])) mounts)
               (into (when-let [m (:memory caps)] ["--memory" (str m) "--memory-swap" (str m)]))
               (into (when-let [t (:tasks caps)] ["--pids-limit" (str t)]))
               (into ["-e" "CLAUDE_CODE_OAUTH_TOKEN" (or (System/getenv "NIDO_CONTAINER_IMAGE") "nido-job:latest")])
               (into argv))
     :env {}}))

(defn- why-not [what res]
  (cond
    (:timed-out res) (str what " did not answer within its deadline")
    (:not-started res) (str what " could not be started: " (:message res))
    (not (zero? (:exit res))) (str what " exited " (:exit res) ": " (str/trim (str (:err res))))))

(defn- no-such? [res]
  (and (:exit res) (not (zero? (:exit res))) (re-find #"(?i)no such container" (str (:err res)))))

(defn- members [call id]
  (let [res (call [(runtime) "top" id "-o" "pid"] {:timeout-ms call-ms})]
    (cond
      (no-such? res) {:members []}
      :else (if-let [why (why-not "container top" res)]
              {:unavailable true :why why}
              {:members (vec (keep #(parse-long (str/trim %)) (rest (str/split-lines (:out res)))))}))))

(defn- elsewhere
  "None: a container holds one Enclosure, so whatever a process in it sees is that one's."
  [_call _id _pids]
  {:elsewhere []})

(defn- end! [call id]
  (let [rm (call [(runtime) "rm" "-f" id] {:timeout-ms 60000})]
    (if-let [why (when-not (no-such? rm) (why-not "container rm" rm))]
      {:ended false :why why}
      (let [ps (call [(runtime) "ps" "-aq" "--filter" (str "name=^" id "$")] {:timeout-ms call-ms})]
        (cond
          (why-not "container ps" ps) {:ended false :why (why-not "container ps" ps)}
          (str/blank? (:out ps)) {:ended true}
          :else {:ended false :why (str "container " id " is still listed after rm -f")})))))

(defn- bytes-of
  "A size the runtime prints (\"1.5GiB\", \"512MiB\", \"12kB\") in bytes, or nil."
  [s]
  (when-let [[_ n u] (re-find #"([\d.]+)\s*([KMGT]?i?B)" (str s))]
    (long (* (parse-double n)
             (get {"B" 1 "kB" 1e3 "KB" 1e3 "KiB" 1024 "MB" 1e6 "MiB" 1048576 "GB" 1e9 "GiB" 1073741824
                   "TB" 1e12 "TiB" 1099511627776} u 1)))))

(defn- sample [call id]
  (let [res (call [(runtime) "stats" "--no-stream" "--format" "{{.MemUsage}}|{{.CPUPerc}}" id] {:timeout-ms call-ms})]
    (cond
      (no-such? res) {:usage {}}
      :else (if-let [why (why-not "container stats" res)]
              {:unavailable true :why why}
              (let [[mem cpu] (str/split (str/trim (:out res)) #"\|")]
                {:usage {:mem-bytes {:value (bytes-of mem) :partial false}
                         :cpu-pct   {:value (some-> (re-find #"[\d.]+" (str cpu)) parse-double long) :partial false}}})))))

(defn- live [call]
  (let [res (call [(runtime) "ps" "--filter" (str "label=" label) "--format" (str "{{.Label \"" label "\"}}")]
                  {:timeout-ms call-ms})]
    (if-let [why (why-not "container ps" res)]
      {:unavailable true :why why}
      {:live (into #{} (keep #(re-matches id-pattern (str/trim %))) (str/split-lines (:out res)))})))

(defn- adopt! [_call _enclosure pids]
  {:adopted [] :failed (mapv (fn [p] {:pid p :why "no running process can be moved into a container"}) pids)})

(def driver
  "The operations of this driver, as the Enclosure port dispatches to them."
  {:owns?        #(boolean (re-matches id-pattern (str %)))
   :available?   #(on-path? (runtime))
   ;; Read by `live` only where the container driver is configured — an image named — so a host
   ;; whose runtime is installed but stopped and offered to nothing does not make every listing
   ;; of the machine's enclosures unreadable.
   :present?     #(and (some? (System/getenv "NIDO_CONTAINER_IMAGE")) (on-path? (runtime)))
   :capabilities capabilities
   :new-id       new-id
   :class-of     class-of
   :default-caps default-caps
   :wrap         wrap
   :adopt!       adopt!
   :members      members
   :elsewhere    elsewhere
   :end!         end!
   :sample       sample
   :live         live})
